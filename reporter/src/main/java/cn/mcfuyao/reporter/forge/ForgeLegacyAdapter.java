package cn.mcfuyao.reporter.forge;

import cn.mcfuyao.reporter.core.ReporterCore;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.eventbus.api.EventPriority;

import java.util.concurrent.atomic.AtomicInteger;

/** Forge 1.20.1–1.21.x：旧版 IEventBus + TickEvent.ServerTickEvent(phase)。 */
public final class ForgeLegacyAdapter {
    private ForgeLegacyAdapter() {}

    public static void start(ReporterCore core, AtomicInteger players) {
        MinecraftForge.EVENT_BUS.addListener(EventPriority.NORMAL, false, TickEvent.ServerTickEvent.class, event -> {
            if (event.phase == TickEvent.Phase.START) {
                core.onTickStart();
            } else if (event.phase == TickEvent.Phase.END) {
                core.onTickEnd();
            }
        });
        try {
            MinecraftForge.EVENT_BUS.addListener(EventPriority.NORMAL, false,
                    PlayerEvent.PlayerLoggedInEvent.class, event -> players.incrementAndGet());
            MinecraftForge.EVENT_BUS.addListener(EventPriority.NORMAL, false,
                    PlayerEvent.PlayerLoggedOutEvent.class, event -> players.updateAndGet(p -> Math.max(0, p - 1)));
        } catch (Throwable t) {
            System.out.println("[FuyaoLoadReporter] Forge 玩家进出事件注册失败（在线人数将显示 0）：" + t.getClass().getSimpleName());
        }
    }
}
