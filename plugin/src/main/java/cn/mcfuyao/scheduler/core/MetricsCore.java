package cn.mcfuyao.scheduler.core;

import java.util.Arrays;

/**
 * 服务端自身 tick 统计 → TPS / MSPT。不依赖任何加载器 API。
 * 可接入外部 TPS/MSPT（Paper/Folia 接口），接不上时回退到自身 tick 事件滚动统计。
 */
public final class MetricsCore {
    public interface ExternalMetrics {
        /** 返回 {tps, mspt}；不可用时返回 null。 */
        double[] getTpsMspt();
    }

    private static final int WINDOW = 100;
    private final double[] tpsWindow = new double[WINDOW];
    private final double[] msptWindow = new double[WINDOW];
    private int tpsCount;
    private int tpsPos;
    private int msptCount;
    private int msptPos;
    private long lastTickStartNs;
    private long tickStartNs;
    private final ExternalMetrics external;

    public MetricsCore(ExternalMetrics external) {
        this.external = external;
    }

    public synchronized void onTickStart() {
        long now = System.nanoTime();
        long prev = lastTickStartNs;
        if (prev != 0L) {
            long delta = now - prev;
            if (delta > 0L && delta < 60_000_000_000L) {
                double tps = Math.min(20.0, 20.0 * 50_000_000.0 / (double) delta);
                tpsWindow[tpsPos] = tps;
                tpsPos = (tpsPos + 1) % WINDOW;
                if (tpsCount < WINDOW) tpsCount++;
            }
        }
        lastTickStartNs = now;
        tickStartNs = now;
    }

    public synchronized void onTickEnd() {
        long start = tickStartNs;
        if (start == 0L) return;
        tickStartNs = 0L;
        double mspt = (System.nanoTime() - start) / 1_000_000.0;
        addMspt(mspt);
    }

    public synchronized void onTickEndOnly() {
        long now = System.nanoTime();
        long prev = lastTickStartNs;
        if (prev != 0L) {
            long delta = now - prev;
            if (delta > 0L && delta < 60_000_000_000L) {
                double tps = Math.min(20.0, 20.0 * 50_000_000.0 / (double) delta);
                tpsWindow[tpsPos] = tps;
                tpsPos = (tpsPos + 1) % WINDOW;
                if (tpsCount < WINDOW) tpsCount++;
                double estMspt = Math.max(0.0, delta / 1_000_000.0 - 50.0);
                addMspt(estMspt);
            }
        }
        lastTickStartNs = now;
    }

    private void addMspt(double mspt) {
        if (Double.isNaN(mspt) || mspt < 0) mspt = 0;
        if (mspt > 60000) mspt = 60000;
        msptWindow[msptPos] = mspt;
        msptPos = (msptPos + 1) % WINDOW;
        if (msptCount < WINDOW) msptCount++;
    }

    public double[] snapshot() {
        if (external != null) {
            try {
                double[] r = external.getTpsMspt();
                if (r != null && r.length >= 2 && !Double.isNaN(r[0]) && !Double.isNaN(r[1])
                        && !Double.isInfinite(r[0]) && !Double.isInfinite(r[1])) {
                    return new double[]{
                            Math.max(0.0, Math.min(20.0, r[0])),
                            Math.max(0.0, Math.min(60000.0, r[1]))
                    };
                }
            } catch (Throwable ignored) {
            }
        }
        double tps = 20.0;
        double mspt = 0.0;
        double[] tw;
        double[] mw;
        int tc;
        int mc;
        synchronized (this) {
            tw = Arrays.copyOf(tpsWindow, WINDOW);
            mw = Arrays.copyOf(msptWindow, WINDOW);
            tc = tpsCount;
            mc = msptCount;
        }
        if (tc >= 5) {
            double sum = 0;
            for (int i = 0; i < tc; i++) sum += tw[i];
            tps = Math.max(0.0, Math.min(20.0, sum / tc));
        }
        if (mc >= 5) {
            double sum = 0;
            for (int i = 0; i < mc; i++) sum += mw[i];
            mspt = Math.max(0.0, Math.min(60000.0, sum / mc));
        }
        return new double[]{tps, mspt};
    }
}