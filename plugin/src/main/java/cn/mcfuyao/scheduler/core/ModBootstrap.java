package cn.mcfuyao.scheduler.core;

import java.util.concurrent.atomic.AtomicInteger;

/** 模组加载器共用启动助手。 */
public final class ModBootstrap {
    private ModBootstrap() {}

    public static ServerSchedulerCore start(String platform, AtomicInteger players) {
        SchedulerConfig cfg = SchedulerConfig.loadModConfig(platform);
        ServerSchedulerCore core = new ServerSchedulerCore(cfg, platform,
                players == null ? () -> 0 : players::get,
                null,
                msg -> System.out.println("[FuyaoServerScheduler] " + msg),
                msg -> System.out.println("[FuyaoServerScheduler][WARN] " + msg));
        core.start();
        return core;
    }
}