package cn.mcfuyao.scheduler.bukkit;

import cn.mcfuyao.scheduler.core.SchedulerConfig;
import cn.mcfuyao.scheduler.core.ServerSchedulerCore;
import org.bukkit.Bukkit;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Paper / Spigot / Leaf / Luminol / Folia 入口（1.20–26.4.1 通用，单 JAR）。
 * 不引用 Paper 专有编译期类型：TPS/MSPT 接口通过反射读取。
 */
public final class FuyaoServerSchedulerPlugin extends JavaPlugin {
    private ServerSchedulerCore core;

    @Override
    public void onEnable() {
        try {
            saveDefaultConfig();
            Map<String, String> raw = new LinkedHashMap<>();
            for (String key : getConfig().getKeys(true)) {
                if (getConfig().isConfigurationSection(key)) continue;
                Object v = getConfig().get(key);
                if (v != null) raw.put(key, String.valueOf(v));
            }
            SchedulerConfig cfg = SchedulerConfig.fromProperties(raw, "Bukkit");
            this.core = new ServerSchedulerCore(cfg, "Bukkit",
                    () -> {
                        try { return Bukkit.getOnlinePlayers().size(); } catch (Throwable t) { return 0; }
                    },
                    this::readServerMetrics,
                    msg -> getLogger().info(msg),
                    msg -> getLogger().warning(msg),
                    createChunkySupplier());
            this.core.start();
            registerChunkListener();
            // Folia 用全局区域调度器；Spigot/Paper 用主线程 1 tick 任务估算；Paper 可走外部 TPS 接口。
            if (!scheduleFoliaTickEstimator()) {
                try {
                    Bukkit.getScheduler().runTaskTimer(this, () -> {
                        try { if (core != null) core.onTickEndOnly(); } catch (Throwable ignored) {}
                    }, 1L, 1L);
                } catch (Throwable t) {
                    getLogger().fine("无法注册 tick 估算任务（将依赖服务端 TPS 接口）：" + t.getMessage());
                }
            }
        } catch (Throwable t) {
            getLogger().warning("初始化异常（不影响服务端）：" + t);
        }
    }

    private boolean scheduleFoliaTickEstimator() {
        try {
            Object scheduler = Bukkit.class.getMethod("getGlobalRegionScheduler").invoke(null);
            if (scheduler == null) return false;
            for (Method m : scheduler.getClass().getMethods()) {
                if (!m.getName().equals("runAtFixedRate") || m.getParameterCount() != 4) continue;
                Class<?>[] p = m.getParameterTypes();
                if (p[0].isInstance(this) && p[1].isAssignableFrom(java.util.function.Consumer.class)) {
                    java.util.function.Consumer<Object> task = ignored -> {
                        try { if (core != null) core.onTickEndOnly(); } catch (Throwable ignored2) {}
                    };
                    m.invoke(scheduler, this, task, 1L, 1L);
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    @Override
    public void onDisable() {
        if (core != null) {
            try { core.stop(); } catch (Throwable ignored) {}
            core = null;
        }
    }

    /** 监听新区块生成（玩家探索新地形 / Chunky 预生成都会触发 isNewChunk）。 */
    private void registerChunkListener() {
        try {
            Bukkit.getPluginManager().registerEvents(new org.bukkit.event.Listener() {
                @org.bukkit.event.EventHandler
                public void onChunkLoad(org.bukkit.event.world.ChunkLoadEvent event) {
                    try {
                        if (event.isNewChunk() && core != null) core.noteNewChunk();
                    } catch (Throwable ignored) {
                    }
                }
            }, this);
        } catch (Throwable t) {
            getLogger().fine("无法注册 ChunkLoadEvent 跑图检测监听器：" + t.getMessage());
        }
    }

    /** 反射接入 ChunkyAPI（Chunky 作为 Bukkit 服务注册）；延迟解析，防止本插件比 Chunky 先启用时永远拿不到。 */
    private java.util.function.BooleanSupplier createChunkySupplier() {
        final Object[] apiRef = new Object[1];
        final Method[] isRunningRef = new Method[1];
        final boolean[] logged = new boolean[1];
        return () -> {
            try {
                if (apiRef[0] == null) {
                    Class<?> apiClass = Class.forName("org.popcraft.chunky.api.ChunkyAPI");
                    Object services = Bukkit.getServicesManager();
                    Object api = null;
                    try {
                        Class<?> servicesClass = Class.forName("org.bukkit.plugin.ServicesManager");
                        Method load = servicesClass.getMethod("load", Class.class);
                        api = load.invoke(services, apiClass);
                    } catch (Throwable ignored) {
                    }
                    if (api == null) {
                        try {
                            Class<?> servicesClass = Class.forName("org.bukkit.plugin.ServicesManager");
                            Method getRegistration = servicesClass.getMethod("getRegistration", Class.class);
                            Object reg = getRegistration.invoke(services, apiClass);
                            if (reg != null) api = reg.getClass().getMethod("getProvider").invoke(reg);
                        } catch (Throwable ignored) {
                        }
                    }
                    if (api == null) return false;
                    apiRef[0] = api;
                    isRunningRef[0] = apiClass.getMethod("isRunning", String.class);
                    if (!logged[0]) {
                        logged[0] = true;
                        getLogger().info("已接入 ChunkyAPI：跑图任务运行时会自动切换高核模式");
                    }
                }
                Object worlds = Bukkit.class.getMethod("getWorlds").invoke(null);
                if (worlds instanceof java.util.List) {
                    for (Object world : (java.util.List<?>) worlds) {
                        Object worldName = world.getClass().getMethod("getName").invoke(world);
                        Object r = isRunningRef[0].invoke(apiRef[0], worldName);
                        if (r instanceof Boolean && (Boolean) r) return true;
                    }
                }
            } catch (Throwable ignored) {
            }
            return false;
        };
    }

    /** 返回 {tps, mspt}，接口不存在时返回 null，让核心回退到内部 tick 统计。 */
    private double[] readServerMetrics() {
        double tps = 20.0;
        double mspt = 0.0;
        boolean tpsFound = false;
        boolean msptFound = false;
        try {
            Object server = getServer();
            if (server != null) {
                try {
                    Method m = server.getClass().getMethod("getTPS");
                    Object r = m.invoke(server);
                    if (r instanceof double[] && ((double[]) r).length > 0) {
                        tps = Math.max(0.0, Math.min(20.0, ((double[]) r)[0]));
                        tpsFound = true;
                    }
                } catch (Throwable ignored) {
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
                try {
                    Method m = server.getClass().getMethod("getAverageTickTime");
                    Object r = m.invoke(server);
                    if (r instanceof Number) {
                        mspt = Math.max(0.0, ((Number) r).doubleValue());
                        msptFound = true;
                    }
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        if (!tpsFound && !msptFound) return null;
        return new double[]{tpsFound ? tps : 20.0, msptFound ? mspt : 0.0};
    }
}