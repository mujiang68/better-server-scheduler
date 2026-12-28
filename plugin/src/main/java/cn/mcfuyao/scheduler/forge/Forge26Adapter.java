package cn.mcfuyao.scheduler.forge;

import cn.mcfuyao.scheduler.core.ServerSchedulerCore;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;

import java.util.concurrent.atomic.AtomicInteger;

/** Forge 新 EventBus（1.21.11+ / 26.x）：Pre/Post 事件独立 BUS。按 Java 21 编译。 */
public final class Forge26Adapter {
    private Forge26Adapter() {}

    public static void start(ServerSchedulerCore core, AtomicInteger players) {
        TickEvent.ServerTickEvent.Pre.BUS.addListener(event -> core.onTickStart());
        TickEvent.ServerTickEvent.Post.BUS.addListener(event -> core.onTickEnd());
        try {
            PlayerEvent.PlayerLoggedInEvent.BUS.addListener(event -> players.incrementAndGet());
            PlayerEvent.PlayerLoggedOutEvent.BUS.addListener(event -> players.updateAndGet(p -> Math.max(0, p - 1)));
        } catch (Throwable t) {
            System.out.println("[FuyaoServerScheduler] Forge 玩家进出事件注册失败（在线人数将显示 0）："
                    + t.getClass().getSimpleName());
        }
    }
}