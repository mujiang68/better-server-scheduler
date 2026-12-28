package cn.mcfuyao.reporter.forge;

import cn.mcfuyao.reporter.core.ReporterCore;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Forge 新 EventBus（1.21.11+ / 26.x）适配：Pre/Post 记录事件各自带静态 BUS。
 * 编译为 Java 21 字节码（1.21.11 与 26.x 运行时均满足）。
 */
public final class Forge26Adapter {
    private Forge26Adapter() {}

    public static void start(ReporterCore core, AtomicInteger players) {
        TickEvent.ServerTickEvent.Pre.BUS.addListener(event -> core.onTickStart());
        TickEvent.ServerTickEvent.Post.BUS.addListener(event -> core.onTickEnd());
        try {
            PlayerEvent.PlayerLoggedInEvent.BUS.addListener(event -> players.incrementAndGet());
            PlayerEvent.PlayerLoggedOutEvent.BUS.addListener(event -> players.updateAndGet(p -> Math.max(0, p - 1)));
        } catch (Throwable t) {
            System.out.println("[FuyaoLoadReporter] Forge 玩家进出事件注册失败（在线人数将显示 0）：" + t.getClass().getSimpleName());
        }
    }
}
