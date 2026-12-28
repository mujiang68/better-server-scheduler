package cn.mcfuyao.reporter.forge;

import cn.mcfuyao.reporter.core.ModConfigSupport;
import cn.mcfuyao.reporter.core.ReporterConfig;
import cn.mcfuyao.reporter.core.ReporterCore;
import net.minecraftforge.fml.common.Mod;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Forge 1.20–26.4.1 通用入口（@Mod 注解跨版本同名）。
 * 1.20.1–1.21.x（旧事件总线）走 ForgeLegacyAdapter；26.x（新 EventBus）走 Forge26Adapter。
 */
@Mod("fuyaoloadreporter")
public final class ForgeReporterMod {
    private ReporterCore core;
    private final AtomicInteger players = new AtomicInteger();

    public ForgeReporterMod() {
        try {
            ReporterConfig cfg = ModConfigSupport.loadAndEnsure("Forge");
            this.core = new ReporterCore("Forge", cfg,
                    players::get,
                    null,
                    msg -> System.out.println("[FuyaoLoadReporter] " + msg),
                    msg -> System.out.println("[FuyaoLoadReporter][WARN] " + msg));
            this.core.start();
            if (cfg.instanceId.isEmpty()) return;

            if (hasLegacyEventBus()) {
                ForgeLegacyAdapter.start(core, players);
                System.out.println("[FuyaoLoadReporter] Forge 旧事件总线适配已启用（1.20–1.21.x）");
            } else {
                // Forge 26.x 适配类是 Java 25 字节码，仅在新事件总线环境反射加载
                Class<?> adapter = Class.forName("cn.mcfuyao.reporter.forge.Forge26Adapter");
                adapter.getMethod("start", ReporterCore.class, AtomicInteger.class).invoke(null, core, players);
                System.out.println("[FuyaoLoadReporter] Forge 新 EventBus 适配已启用（1.21.11+/26.x）");
            }
        } catch (Throwable t) {
            System.err.println("[FuyaoLoadReporter] Forge 初始化异常（不影响服务端）：" + t);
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
