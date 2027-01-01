package cn.mcfuyao.scheduler.core;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

/**
 * 跨平台纯 Java 配置（Paper/Spigot/Folia、Fabric、Forge、NeoForge 共用）。
 * 不引用任何平台 API。
 */
public final class SchedulerConfig {
    public static final String VERSION = "3.0.6";

    public final String instanceId;
    public final String mode;
    public final String coordinationDir;
    public final int reservedLogicalCores;
    public final int minCoresPerInstance;
    /** 平时（非跑图）单实例最多使用多少逻辑核，默认 8。 */
    public final int maxCoresPerInstance;
    /** 跑图/新区块生成时单实例上限；0=自动（不额外限制，按 MC 池扣掉其它实例保底后的核数）。 */
    public final int pregenMaxCoresPerInstance;
    public final double lagTpsThreshold;
    public final double lagMsptThreshold;
    public final double headroomFactor;
    /** 缩核前要求“每核利用率低于 shrinkUtilizationThreshold”持续多少秒，避免波动反复换核。 */
    public final int scaleDownDelaySeconds;
    /** 每核利用率低于此比例才算低负载（默认 0.35）。 */
    public final double shrinkUtilizationThreshold;
    /** 跑图/新区块生成时是否进入高核模式（默认 true）。 */
    public final boolean pregenBoostEnabled;
    /** 新区块生成速率达到多少 chunks/s 视为正在跑图（默认 1.5）。 */
    public final double pregenChunkRateThreshold;
    /** 跑图信号停止后保持高核模式多少秒（默认 15）。 */
    public final int pregenHoldSeconds;
    public final int rebalanceSeconds;
    public final int heartbeatSeconds;
    public final int staleSeconds;
    public final boolean affinityEnabled;
    /** 未识别 CPU 物理核/SMT 拓扑时是否拒绝硬绑核（默认 true，防止多线程核心被误绑）。 */
    public final boolean requireTopology;
    public final boolean gpuEnabled;
    public final int httpPort;
    public final String httpBind;

    private SchedulerConfig(String instanceId, String mode, String coordinationDir,
                            int reservedLogicalCores, int minCoresPerInstance, int maxCoresPerInstance,
                            int pregenMaxCoresPerInstance,
                            double lagTpsThreshold, double lagMsptThreshold, double headroomFactor,
                            int scaleDownDelaySeconds, double shrinkUtilizationThreshold,
                            boolean pregenBoostEnabled, double pregenChunkRateThreshold, int pregenHoldSeconds,
                            int rebalanceSeconds, int heartbeatSeconds, int staleSeconds,
                            boolean affinityEnabled, boolean requireTopology, boolean gpuEnabled,
                            int httpPort, String httpBind) {
        String id = instanceId == null ? "" : instanceId.trim();
        if (id.isEmpty()) {
            id = "instance-" + ProcessHandle.current().pid();
        }
        this.instanceId = id;
        String m = mode == null ? "enforce" : mode.trim().toLowerCase();
        if (!m.equals("enforce") && !m.equals("observe") && !m.equals("paused")) m = "enforce";
        this.mode = m;
        String dir = coordinationDir == null ? "" : coordinationDir.trim();
        if (dir.isEmpty()) {
            dir = Paths.get(System.getProperty("java.io.tmpdir", "."), "fuyao-server-scheduler").toAbsolutePath().toString();
        }
        this.coordinationDir = dir;
        this.reservedLogicalCores = Math.max(0, reservedLogicalCores);
        // 强制每实例至少 2 个逻辑核；配置只能向上调大
        int min = Math.max(2, minCoresPerInstance);
        // 平时单实例默认最多 8 逻辑核；旧配置里的 0(自动) 也按默认 8 处理，跑图另走 pregen-max
        int max = maxCoresPerInstance <= 0 ? 8 : Math.max(min, maxCoresPerInstance);
        this.minCoresPerInstance = min;
        this.maxCoresPerInstance = max;
        // 跑图上限：0=自动（按 MC 池）；非 0 时不得小于平时上限
        this.pregenMaxCoresPerInstance = pregenMaxCoresPerInstance <= 0 ? 0 : Math.max(max, pregenMaxCoresPerInstance);
        this.lagTpsThreshold = clampDouble(lagTpsThreshold, 0.1, 20.0, 18.5);
        this.lagMsptThreshold = clampDouble(lagMsptThreshold, 1.0, 60000.0, 45.0);
        this.headroomFactor = clampDouble(headroomFactor, 0.5, 8.0, 1.5);
        this.scaleDownDelaySeconds = Math.max(0, Math.min(3600, scaleDownDelaySeconds));
        this.shrinkUtilizationThreshold = clampDouble(shrinkUtilizationThreshold, 0.05, 0.95, 0.35);
        this.pregenBoostEnabled = pregenBoostEnabled;
        this.pregenChunkRateThreshold = clampDouble(pregenChunkRateThreshold, 0.05, 500.0, 1.5);
        this.pregenHoldSeconds = Math.max(0, Math.min(600, pregenHoldSeconds));
        this.rebalanceSeconds = Math.max(1, Math.min(60, rebalanceSeconds));
        this.heartbeatSeconds = Math.max(1, Math.min(10, heartbeatSeconds));
        this.staleSeconds = Math.max(5, Math.min(120, staleSeconds));
        this.affinityEnabled = affinityEnabled;
        this.requireTopology = requireTopology;
        this.gpuEnabled = gpuEnabled;
        this.httpPort = Math.max(0, Math.min(65535, httpPort));
        String bind = httpBind == null ? "" : httpBind.trim();
        if (bind.isEmpty()) bind = "127.0.0.1";
        this.httpBind = bind;
    }

    public static SchedulerConfig fromProperties(Map<String, String> raw, String platform) {
        Map<String, String> map = new LinkedHashMap<>();
        if (raw != null) {
            for (Map.Entry<String, String> e : raw.entrySet()) {
                if (e.getKey() == null) continue;
                map.put(normalizeKey(e.getKey()), e.getValue() == null ? "" : e.getValue().trim());
            }
        }
        String id = map.getOrDefault("instanceid", "");
        String mode = map.getOrDefault("mode", "enforce");
        String dir = map.getOrDefault("coordinationdir", "");
        int reserved = parseInt(map.get("reservedlogicalcores"), parseInt(map.get("reservedcores"), 2));
        int min = parseInt(map.get("mincoresperinstance"), parseInt(map.get("mincores"), 2));
        int max = parseInt(map.get("maxcoresperinstance"), parseInt(map.get("maxcores"), 8));
        int pregenMax = parseInt(map.get("pregenmaxcoresperinstance"), 0);
        double lagTps = parseDouble(map.get("mclagtpsthreshold"), parseDouble(map.get("lagtpsthreshold"), 18.5));
        double lagMspt = parseDouble(map.get("mclagmsptthreshold"), parseDouble(map.get("lagmsptthreshold"), 45.0));
        double headroom = parseDouble(map.get("headroomfactor"), 1.5);
        int scaleDownDelay = parseInt(map.get("scaledowndelayseconds"), 60);
        double shrinkThreshold = parseDouble(map.get("shrinkutilizationthreshold"), 0.35);
        boolean pregenBoost = parseBool(map.get("pregenboostenabled"), true);
        double pregenChunkRate = parseDouble(map.get("pregenchunkratethreshold"), 1.5);
        int pregenHold = parseInt(map.get("pregenholdseconds"), 15);
        int rebalance = parseInt(map.get("rebalanceseconds"), 4);
        int heartbeat = parseInt(map.get("heartbeatseconds"), 2);
        int stale = parseInt(map.get("staleseconds"), 10);
        boolean affinity = parseBool(map.get("affinityenabled"), true);
        boolean requireTopology = parseBool(map.get("requiretopology"), true);
        boolean gpu = parseBool(map.get("gpuenabled"), true);
        int httpPort = parseInt(map.get("httpport"), 18990);
        String httpBind = map.getOrDefault("httpbind", "127.0.0.1");
        return new SchedulerConfig(id, mode, dir, reserved, min, max, pregenMax,
                lagTps, lagMspt, headroom,
                scaleDownDelay, shrinkThreshold, pregenBoost, pregenChunkRate, pregenHold,
                rebalance, heartbeat, stale, affinity, requireTopology, gpu, httpPort, httpBind);
    }

    /** 模组加载器（Fabric/Forge/NeoForge）配置读取；可用系统属性覆盖部分字段。 */
    public static SchedulerConfig loadModConfig(String platform) {
        Path configPath;
        String explicit = System.getProperty("fuyao.scheduler.config");
        if (explicit != null && !explicit.trim().isEmpty()) {
            configPath = Paths.get(explicit.trim());
        } else {
            configPath = Paths.get("config", "fuyaoserverscheduler.properties");
        }
        ensureModConfigFile(configPath, platform);
        Map<String, String> props = readProperties(configPath);
        applyOverride(props, "instance-id", System.getProperty("fuyao.scheduler.instanceId"));
        applyOverride(props, "mode", System.getProperty("fuyao.scheduler.mode"));
        applyOverride(props, "coordination-dir", System.getProperty("fuyao.scheduler.coordinationDir"));
        applyOverride(props, "http.port", System.getProperty("fuyao.scheduler.httpPort"));
        SchedulerConfig cfg = fromProperties(props, platform);
        if (cfg.instanceId.startsWith("instance-") && System.getProperty("fuyao.scheduler.instanceId") != null) {
            // 已在 applyOverride 中生效；这里只保留兼容分支
        }
        return cfg;
    }

    private static void applyOverride(Map<String, String> props, String key, String value) {
        if (value != null && !value.trim().isEmpty()) props.put(key, value.trim());
    }

    public static void ensureModConfigFile(Path configPath, String platform) {
        try {
            if (Files.exists(configPath)) return;
            Path parent = configPath.getParent();
            if (parent != null) Files.createDirectories(parent);
            String content = "# FuyaoServerScheduler " + VERSION + " (" + platform + ")\n"
                    + "# 留空 instance-id 会自动生成 instance-<PID>；群服建议每服填写唯一值\n"
                    + "instance-id=\n"
                    + "mode=enforce\n"
                    + "# 留空使用系统临时目录下的 fuyao-server-scheduler，多个服必须指向同一个目录才能互相协调\n"
                    + "coordination-dir=\n"
                    + "reserved-logical-cores=2\n"
                    + "min-cores-per-instance=2\n"
                    + "# 平时（非跑图）每实例最多逻辑核，默认 8\n"
                    + "max-cores-per-instance=8\n"
                    + "# 跑图/新区块生成时每实例上限，0=自动按 MC 池（可超过 8 核）\n"
                    + "pregen-max-cores-per-instance=0\n"
                    + "mc-lag-tps-threshold=18.5\n"
                    + "mc-lag-mspt-threshold=45.0\n"
                    + "headroom-factor=1.5\n"
                    + "# 低负载持续多少秒才缩核（防抖，0=立刻允许缩核）\n"
                    + "scale-down-delay-seconds=60\n"
                    + "# 每核利用率低于此比例才算低负载\n"
                    + "shrink-utilization-threshold=0.35\n"
                    + "# 跑图/新区块生成时进入高核模式（Chunky 运行中或新区块生成速率达到阈值）\n"
                    + "pregen-boost-enabled=true\n"
                    + "pregen-chunk-rate-threshold=1.5\n"
                    + "pregen-hold-seconds=15\n"
                    + "rebalance-seconds=4\n"
                    + "heartbeat-seconds=2\n"
                    + "stale-seconds=10\n"
                    + "affinity-enabled=true\n"
                    + "# 未识别物理核/SMT 拓扑时拒绝硬绑核（true 安全；仅当你确认不是多线程核心时才改为 false）\n"
                    + "require-topology=true\n"
                    + "gpu.enabled=true\n"
                    + "http.port=18990\n"
                    + "http.bind=127.0.0.1\n";
            Files.write(configPath, content.getBytes(StandardCharsets.UTF_8));
            System.out.println("[FuyaoServerScheduler] 已生成配置文件：" + configPath.toAbsolutePath());
        } catch (Throwable t) {
            System.err.println("[FuyaoServerScheduler] 生成配置文件失败（继续使用默认值）：" + t.getMessage());
        }
    }

    private static Map<String, String> readProperties(Path configPath) {
        Map<String, String> out = new LinkedHashMap<>();
        if (!Files.exists(configPath)) return out;
        Properties p = new Properties();
        try (Reader in = new InputStreamReader(Files.newInputStream(configPath), StandardCharsets.UTF_8)) {
            p.load(in);
        } catch (IOException e) {
            System.err.println("[FuyaoServerScheduler] 读取配置失败（使用默认值）：" + e.getMessage());
            return out;
        }
        for (String name : p.stringPropertyNames()) out.put(name, p.getProperty(name));
        return out;
    }

    public static String normalizeKey(String key) {
        if (key == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            if (c == '-' || c == '_' || c == ' ' || c == '.') continue;
            sb.append(Character.toLowerCase(c));
        }
        return sb.toString();
    }

    private static int parseInt(String s, int def) {
        if (s == null || s.trim().isEmpty()) return def;
        try { return Integer.parseInt(s.trim()); } catch (NumberFormatException e) { return def; }
    }

    private static double parseDouble(String s, double def) {
        if (s == null || s.trim().isEmpty()) return def;
        try { return Double.parseDouble(s.trim()); } catch (NumberFormatException e) { return def; }
    }

    private static boolean parseBool(String s, boolean def) {
        if (s == null || s.trim().isEmpty()) return def;
        String v = s.trim().toLowerCase();
        if (v.equals("true") || v.equals("yes") || v.equals("on") || v.equals("1")) return true;
        if (v.equals("false") || v.equals("no") || v.equals("off") || v.equals("0")) return false;
        return def;
    }

    private static double clampDouble(double v, double min, double max, double def) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return def;
        return Math.max(min, Math.min(max, v));
    }

    public static String safeFileName(String id) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < id.length() && sb.length() < 64; i++) {
            char c = id.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.') {
                sb.append(c);
            } else {
                sb.append('_');
            }
        }
        return sb.length() == 0 ? "instance" : sb.toString();
    }
}