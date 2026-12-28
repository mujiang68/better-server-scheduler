package cn.mcfuyao.scheduler.forge;

import cn.mcfuyao.scheduler.core.ModBootstrap;
import cn.mcfuyao.scheduler.core.ServerSchedulerCore;
import net.minecraftforge.fml.common.Mod;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Forge 1.20–26.4.1 通用入口（@Mod 注解跨版本同名）。
 * 1.20–1.21.x 旧事件总线走 ForgeLegacyAdapter；1.21.11+/26.x 新 EventBus 走 Forge26Adapter（Java 21 字节码）。
 */
@Mod("fuyaoserverscheduler")
public final class FuyaoForgeMod {
    private ServerSchedulerCore core;
    private final AtomicInteger players = new AtomicInteger();

    public FuyaoForgeMod() {
        try {
            this.core = ModBootstrap.start("Forge", players);
            if (hasLegacyEventBus()) {
                ForgeLegacyAdapter.start(core, players);
                System.out.println("[FuyaoServerScheduler] Forge 旧事件总线适配已启用（1.20–1.21.x）");
            } else {
                Class<?> adapter = Class.forName("cn.mcfuyao.scheduler.forge.Forge26Adapter");
                adapter.getMethod("start", ServerSchedulerCore.class, AtomicInteger.class).invoke(null, core, players);
                System.out.println("[FuyaoServerScheduler] Forge 新 EventBus 适配已启用（1.21.11+/26.x）");
            }
        } catch (Throwable t) {
            System.err.println("[FuyaoServerScheduler] Forge 初始化异常（不影响服务端）：" + t);
        }
    }

    private static boolean hasLegacyEventBus() {
        try {
            Class.forName("net.minecraftforge.common.MinecraftForge").getField("EVENT_BUS");
            return true;
        } catch (Throwable t) {
            return false;
        }
    }
}