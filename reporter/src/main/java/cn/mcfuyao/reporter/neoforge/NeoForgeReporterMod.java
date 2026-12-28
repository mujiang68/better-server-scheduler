package cn.mcfuyao.reporter.neoforge;

import cn.mcfuyao.reporter.core.ModConfigSupport;
import cn.mcfuyao.reporter.core.ReporterConfig;
import cn.mcfuyao.reporter.core.ReporterCore;
import net.neoforged.fml.common.Mod;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * NeoForge 1.20.2–26.4.1 通用入口。
 * 用 @Mod 注解 + 反射调用 NeoForge.EVENT_BUS.addListener(Class, Consumer)，
 * 兼容 20.2–20.4 的 TickEvent.ServerTickEvent(phase) 与 1.21+ 的 ServerTickEvent.Pre/Post。
 */
@Mod("fuyaoloadreporter")
public final class NeoForgeReporterMod {
    private ReporterCore core;
    private final AtomicInteger players = new AtomicInteger();

    public NeoForgeReporterMod() {
        try {
            ReporterConfig cfg = ModConfigSupport.loadAndEnsure("NeoForge");
            this.core = new ReporterCore("NeoForge", cfg,
                    players::get,
                    null,
                    msg -> System.out.println("[FuyaoLoadReporter] " + msg),
                    msg -> System.out.println("[FuyaoLoadReporter][WARN] " + msg));
            this.core.start();
            if (cfg.instanceId.isEmpty()) return;

            Object bus = findGameBus();
            if (bus == null) {
                System.out.println("[FuyaoLoadReporter][WARN] 未找到 NeoForge.EVENT_BUS，无法统计 TPS/MSPT");
                return;
            }
            boolean newStyle;
            try {
                Class<?> pre = Class.forName("net.neoforged.neoforge.event.tick.ServerTickEvent$Pre");
                Class<?> post = Class.forName("net.neoforged.neoforge.event.tick.ServerTickEvent$Post");
                add(bus, pre, e -> core.onTickStart());
                add(bus, post, e -> core.onTickEnd());
                newStyle = true;
            } catch (Throwable t) {
                newStyle = false;
                addLegacyTickListener(bus);
            }
            registerPlayers(bus);
            System.out.println("[FuyaoLoadReporter] NeoForge 事件注册完成：" + (newStyle ? "ServerTickEvent.Pre/Post" : "TickEvent.ServerTickEvent(phase)"));
        } catch (Throwable t) {
            System.err.println("[FuyaoLoadReporter] NeoForge 初始化异常（不影响服务端）：" + t);
        }
    }

    private static Object findGameBus() {
        try {
            Class<?> nf = Class.forName("net.neoforged.neoforge.common.NeoForge");
            Field f = nf.getField("EVENT_BUS");
            return f.get(null);
        } catch (Throwable t) {
            return null;
        }
    }

    private void addLegacyTickListener(Object bus) {
        try {
            Class<?> old = Class.forName("net.neoforged.neoforge.event.TickEvent$ServerTickEvent");
            add(bus, old, e -> {
                try {
                    Field f = e.getClass().getField("phase");
                    Object phase = f.get(e);
                    String name = String.valueOf(phase);
                    if (name.endsWith("START")) core.onTickStart();
                    else if (name.endsWith("END")) core.onTickEnd();
                } catch (Throwable ignored) {
                }
            });
        } catch (Throwable t) {
            System.out.println("[FuyaoLoadReporter][WARN] 注册 NeoForge tick 事件失败：" + t.getClass().getSimpleName() + " " + t.getMessage());
        }
    }

    private void registerPlayers(Object bus) {
        try {
            Class<?> in = Class.forName("net.neoforged.neoforge.event.entity.player.PlayerEvent$PlayerLoggedInEvent");
            Class<?> out = Class.forName("net.neoforged.neoforge.event.entity.player.PlayerEvent$PlayerLoggedOutEvent");
            add(bus, in, e -> players.incrementAndGet());
            add(bus, out, e -> players.updateAndGet(p -> Math.max(0, p - 1)));
        } catch (Throwable t) {
            System.out.println("[FuyaoLoadReporter] NeoForge 玩家进出事件不可用（在线人数将显示 0）");
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void add(Object bus, Class<?> eventClass, Consumer<Object> consumer) {
        try {
            Method m = bus.getClass().getMethod("addListener", Class.class, Consumer.class);
            m.invoke(bus, eventClass, consumer);
        } catch (Throwable t) {
            throw new RuntimeException("addListener(" + eventClass.getName() + ") 失败: " + t, t);
        }
    }
}
