package cn.mcfuyao.reporter.bukkit;

import cn.mcfuyao.reporter.core.ReporterConfig;
import cn.mcfuyao.reporter.core.ReporterCore;
import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.reflect.Method;

/**
 * Paper / Spigot / Leaf / Luminol / Folia 单插件入口（1.20–26.4.1 通用）。
 * 刻意不用 Paper 专有编译期 API：通过反射调用 getTPS/getAverageTickTime，
 * 这样同一份 Java 17 字节码在 1.20.1 与 26.4.1 上都不缺类/不缺方法。
 */
public final class FuyaoLoadReporter extends JavaPlugin {
    private ReporterCore core;
    private boolean warnedNoTpsMethod;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        String instanceId = getConfig().getString("instance-id", "");
        String endpoint = getConfig().getString("endpoint", ReporterConfig.DEFAULT_ENDPOINT);
        String token = getConfig().getString("token", "");
        int interval = getConfig().getInt("interval-seconds", ReporterConfig.DEFAULT_INTERVAL);
        ReporterConfig cfg = new ReporterConfig(instanceId, endpoint, token, interval);
        this.core = new ReporterCore("Bukkit", cfg,
                () -> {
                    try {
                        return Bukkit.getOnlinePlayers().size();
                    } catch (Throwable t) {
                        return 0;
                    }
                },
                this::readServerMetrics,
                s -> getLogger().info(s),
                s -> getLogger().warning(s));
        this.core.start();
    }

    @Override
    public void onDisable() {
        if (core != null) {
            core.stop();
            core = null;
        }
    }

    /** 反射读取 Paper / Spigot 的 TPS 与 MSPT，避免直接链接新版本才有的方法。 */
    private double[] readServerMetrics() {
        double tps = 20.0;
        double mspt = 0.0;
        boolean tpsFound = false;
        boolean msptFound = false;
        try {
            // 用 Object 接收，避免编译期依赖 Paper 新版 Server 接口继承的 Adventure 类型
            Object server = getServer();
            if (server != null) {
                double[] t = invokeTps(server);
                if (t != null && t.length > 0) {
                    tps = Math.max(0.0, Math.min(20.0, t[0]));
                    tpsFound = true;
                }
                Double m = invokeMspt(server);
                if (m != null && !Double.isNaN(m)) {
                    mspt = Math.max(0.0, m);
                    msptFound = true;
                }
                if (!tpsFound) {
                    try {
                        Object spigot = server.getClass().getMethod("spigot").invoke(server);
                        if (spigot != null) {
                            Method gm = spigot.getClass().getMethod("getTPS");
                            Object r = gm.invoke(spigot);
                            if (r instanceof double[] && ((double[]) r).length > 0) {
                                tps = Math.max(0.0, Math.min(20.0, ((double[]) r)[0]));
                                tpsFound = true;
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        if (!tpsFound && !warnedNoTpsMethod) {
            warnedNoTpsMethod = true;
            getLogger().warning("当前服务端未找到 TPS 接口（getTPS/spigot().getTPS），将按 20 TPS / 0 MSPT 兜底上报");
        }
        return new double[]{tps, msptFound ? mspt : 0.0};
    }

    private static double[] invokeTps(Object server) {
        try {
            Method m = server.getClass().getMethod("getTPS");
            Object r = m.invoke(server);
            if (r instanceof double[]) return (double[]) r;
        } catch (Throwable ignored) {
        }
        try {
            // 接口默认方法/父类方法兜底
            for (Class<?> c = server.getClass(); c != null; c = c.getSuperclass()) {
                try {
                    Method m = c.getMethod("getTPS");
                    Object r = m.invoke(server);
                    if (r instanceof double[]) return (double[]) r;
                } catch (NoSuchMethodException ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Double invokeMspt(Object server) {
        try {
            Method m = server.getClass().getMethod("getAverageTickTime");
            Object r = m.invoke(server);
            if (r instanceof Number) return ((Number) r).doubleValue();
        } catch (Throwable ignored) {
        }
        return null;
    }
}
