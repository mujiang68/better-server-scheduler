package cn.mcfuyao.reporter.core;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.DoubleSupplier;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * 通用负载上报核心：不引用任何 Bukkit / Fabric / Forge / NeoForge 类型。
 * 负责：滚动统计 tick 间隔与 tick 耗时 → 计算 TPS/MSPT → 定时 HTTP POST 到调度器。
 */
public final class ReporterCore {
    public static final String VERSION = "2.0.1";

    /** 外部直接提供 {tps, mspt} 时用此接口（例如 Paper 的 getTPS/getAverageTickTime）。 */
    public interface MetricsProvider {
        double[] getTpsMspt();
    }

    private final ReporterConfig config;
    private final IntSupplier playersSupplier;
    private final MetricsProvider externalMetrics;
    private final Consumer<String> infoLog;
    private final Consumer<String> warnLog;
    private final String platform;

    private final ScheduledExecutorService executor;
    private final String threadName;

    // 内部 tick 统计（最近 100 tick）
    private static final int WINDOW = 100;
    private final long[] intervalsNs = new long[WINDOW];
    private final long[] durationsNs = new long[WINDOW];
    private int intervalCount = 0;
    private int intervalPos = 0;
    private int durationCount = 0;
    private int durationPos = 0;
    private long lastTickStartNs = 0L;
    private long tickStartNs = 0L;

    private int consecutiveFailures = 0;
    private int totalSent = 0;
    private int totalFailed = 0;

    public ReporterCore(String platform, ReporterConfig config,
                        IntSupplier playersSupplier, MetricsProvider externalMetrics,
                        Consumer<String> infoLog, Consumer<String> warnLog) {
        this.platform = platform == null ? "unknown" : platform;
        this.config = config;
        this.playersSupplier = playersSupplier == null ? () -> 0 : playersSupplier;
        this.externalMetrics = externalMetrics;
        this.infoLog = infoLog == null ? s -> {} : infoLog;
        this.warnLog = warnLog == null ? s -> {} : warnLog;
        this.threadName = "FuyaoLoadReporter-" + sanitizeThreadName(this.config.instanceId);
        this.executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, threadName);
            t.setDaemon(true);
            return t;
        });
    }

    public ReporterConfig getConfig() {
        return config;
    }

    public void start() {
        if (config.instanceId.isEmpty()) {
            warnLog.accept("未配置 instance-id，上报未启动。请在配置文件中填写与调度器一致的实例 id（例如 id5）。");
            return;
        }
        infoLog.accept("v" + VERSION + " (" + platform + ") 启动：instance=" + config.instanceId
                + " interval=" + config.intervalSeconds + "s endpoint=" + config.endpoint
                + (externalMetrics == null ? " 统计=tick事件滚动" : " 统计=服务端TPS接口"));
        executor.scheduleAtFixedRate(this::safeSend, 1L, config.intervalSeconds, TimeUnit.SECONDS);
    }

    public void stop() {
        executor.shutdownNow();
    }

    public void onTickStart() {
        long now = System.nanoTime();
        long prev = lastTickStartNs;
        if (prev != 0L) {
            long delta = now - prev;
            if (delta > 0L && delta < TimeUnit.SECONDS.toNanos(60)) {
                synchronized (this) {
                    intervalsNs[intervalPos] = delta;
                    intervalPos = (intervalPos + 1) % WINDOW;
                    if (intervalCount < WINDOW) intervalCount++;
                }
            }
        }
        lastTickStartNs = now;
        tickStartNs = now;
    }

    public void onTickEnd() {
        long start = tickStartNs;
        if (start == 0L) return;
        tickStartNs = 0L;
        long duration = System.nanoTime() - start;
        if (duration < 0L) duration = 0L;
        if (duration > TimeUnit.SECONDS.toNanos(60)) duration = TimeUnit.SECONDS.toNanos(60);
        synchronized (this) {
            durationsNs[durationPos] = duration;
            durationPos = (durationPos + 1) % WINDOW;
            if (durationCount < WINDOW) durationCount++;
        }
    }

    /** 用于无法接入 tick 开始事件、只有单次 tick 回调的平台：把两次 tick 的间隔当作 MSPT+睡眠。 */
    public void onTickEndOnly() {
        long now = System.nanoTime();
        long prev = lastTickStartNs;
        if (prev != 0L) {
            long delta = now - prev;
            if (delta > 0L && delta < TimeUnit.SECONDS.toNanos(60)) {
                synchronized (this) {
                    intervalsNs[intervalPos] = delta;
                    intervalPos = (intervalPos + 1) % WINDOW;
                    if (intervalCount < WINDOW) intervalCount++;
                    // 单事件平台无法精确测 MSPT：以超过 50ms 的部分估算，避免空闲 50ms 被误判为 45ms+
                    durationsNs[durationPos] = Math.max(0L, delta - TimeUnit.MILLISECONDS.toNanos(50));
                    durationPos = (durationPos + 1) % WINDOW;
                    if (durationCount < WINDOW) durationCount++;
                }
            }
        }
        lastTickStartNs = now;
    }

    /** 返回 {tps, mspt}。 */
    public double[] snapshotTpsMspt() {
        if (externalMetrics != null) {
            try {
                double[] res = externalMetrics.getTpsMspt();
                if (res != null && res.length >= 2 && !Double.isNaN(res[0]) && !Double.isNaN(res[1])) {
                    return new double[]{clampTps(res[0]), clampMspt(res[1])};
                }
            } catch (Throwable ignored) {
                // 外部接口失败则回退到内部统计
            }
        }
        long[] ints;
        long[] durs;
        int ic;
        int dc;
        synchronized (this) {
            ints = Arrays.copyOf(intervalsNs, WINDOW);
            durs = Arrays.copyOf(durationsNs, WINDOW);
            ic = intervalCount;
            dc = durationCount;
        }
        double tps = 20.0;
        if (ic >= 5) {
            double sum = 0;
            for (int i = 0; i < ic; i++) sum += ints[i];
            double avgIntervalMs = (sum / ic) / 1_000_000.0;
            if (avgIntervalMs > 0) {
                tps = Math.min(20.0, 1000.0 / avgIntervalMs);
            }
        }
        double mspt = 0.0;
        if (dc >= 5) {
            double sum = 0;
            for (int i = 0; i < dc; i++) sum += durs[i];
            mspt = (sum / dc) / 1_000_000.0;
        }
        return new double[]{clampTps(tps), clampMspt(mspt)};
    }

    private static double clampTps(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return 20.0;
        return Math.max(0.0, Math.min(20.0, v));
    }

    private static double clampMspt(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v) || v < 0) return 0.0;
        return Math.min(60000.0, v);
    }

    private void safeSend() {
        try {
            sendOnce();
        } catch (Throwable t) {
            onFailure("上报线程异常：" + t.getClass().getSimpleName() + " " + t.getMessage());
        }
    }

    private void sendOnce() {
        if (config.instanceId.isEmpty()) return;
        double[] metrics = snapshotTpsMspt();
        int players = 0;
        try {
            players = Math.max(0, playersSupplier.getAsInt());
        } catch (Throwable ignored) {
            players = 0;
        }
        String json = "{\"instance\":\"" + jsonEscape(config.instanceId) + "\",\"tps\":"
                + format2(metrics[0]) + ",\"mspt\":" + format2(metrics[1])
                + ",\"players\":" + players + ",\"v\":\"" + VERSION + "\",\"platform\":\"" + jsonEscape(platform) + "\"}";
        HttpURLConnection conn = null;
        try {
            URL url = new URL(config.endpoint);
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(1200);
            conn.setReadTimeout(1500);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("User-Agent", "FuyaoLoadReporter/" + VERSION);
            if (!config.token.isEmpty()) {
                conn.setRequestProperty("X-Report-Token", config.token);
            }
            byte[] body = json.getBytes(StandardCharsets.UTF_8);
            conn.setFixedLengthStreamingMode(body.length);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(body);
            }
            int code = conn.getResponseCode();
            InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String resp = "";
            if (in != null) {
                try (InputStream is = in) {
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    byte[] buf = new byte[512];
                    int n;
                    while ((n = is.read(buf)) > 0 && bos.size() < 4096) bos.write(buf, 0, n);
                    resp = bos.toString("UTF-8");
                }
            }
            if (code >= 200 && code < 300) {
                totalSent++;
                if (consecutiveFailures > 0) {
                    infoLog.accept("上报已恢复（此前连续失败 " + consecutiveFailures + " 次）");
                }
                consecutiveFailures = 0;
                if (totalSent == 1) {
                    infoLog.accept("首条上报已送达：" + json);
                }
            } else {
                onFailure("HTTP " + code + (resp.isEmpty() ? "" : " " + trim(resp, 160)));
            }
        } catch (Throwable t) {
            onFailure(t.getClass().getSimpleName() + ": " + trim(String.valueOf(t.getMessage()), 180));
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private void onFailure(String reason) {
        totalFailed++;
        consecutiveFailures++;
        if (consecutiveFailures == 1 || consecutiveFailures % 30 == 0) {
            warnLog.accept("上报失败（连续 " + consecutiveFailures + " 次，累计 " + totalFailed + " 次）：" + reason);
        }
    }

    private static String format2(double v) {
        return String.format(java.util.Locale.ROOT, "%.2f", v);
    }

    private static String trim(String s, int max) {
        if (s == null) return "";
        s = s.replace('\n', ' ').replace('\r', ' ');
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    private static String sanitizeThreadName(String id) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < id.length() && sb.length() < 24; i++) {
            char c = id.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-' || c == '_') sb.append(c);
        }
        return sb.length() == 0 ? "mod" : sb.toString();
    }

    private static String jsonEscape(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.toString();
    }
}
