package cn.mcfuyao.scheduler.fabric;

import cn.mcfuyao.scheduler.core.ModBootstrap;
import cn.mcfuyao.scheduler.core.ServerSchedulerCore;
import net.fabricmc.api.DedicatedServerModInitializer;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Proxy;
import java.lang.reflect.Type;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Fabric 1.20–26.4.1 服务端入口。事件通过反射 + 动态代理订阅，兼容不同版本 Fabric API；
 * 未安装 Fabric API 时仍在后台运行基础监控，但无法统计 tick 事件。
 */
public final class FuyaoFabricMod implements DedicatedServerModInitializer {
    private ServerSchedulerCore core;
    private final AtomicInteger players = new AtomicInteger();

    @Override
    public void onInitializeServer() {
        try {
            this.core = ModBootstrap.start("Fabric", players);
            boolean tickStart = register("net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents",
                    "START_SERVER_TICK", () -> core.onTickStart(), true);
            boolean tickEnd;
            if (tickStart) {
                tickEnd = register("net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents",
                        "END_SERVER_TICK", () -> core.onTickEnd(), true);
            } else {
                tickEnd = register("net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents",
                        "END_SERVER_TICK", () -> core.onTickEndOnly(), true);
            }
            if (!tickStart && !tickEnd) {
                System.out.println("[FuyaoServerScheduler][WARN] 未找到 Fabric API ServerTickEvents，请确认已安装 Fabric API；TPS 统计保持 20");
            }
            register("net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents",
                    "SERVER_STOPPING", () -> {
                        if (core != null) core.stop();
                    }, false);
            boolean join = register("net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents",
                    "JOIN", players::incrementAndGet, false);
            boolean quit = register("net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents",
                    "DISCONNECT", () -> players.updateAndGet(p -> Math.max(0, p - 1)), false);
            System.out.println("[FuyaoServerScheduler] Fabric 事件注册完成：tickStart=" + tickStart
                    + " tickEnd=" + tickEnd + " players=" + (join && quit));
        } catch (Throwable t) {
            System.err.println("[FuyaoServerScheduler] Fabric 初始化异常（不影响服务端）：" + t);
        }
    }

    private static boolean register(String className, String fieldName, Runnable action, boolean logWarn) {
        try {
            Class<?> eventsClass = Class.forName(className);
            Field field = eventsClass.getField(fieldName);
            Object event = field.get(null);
            if (event == null) return false;
            Type genericType = field.getGenericType();
            if (!(genericType instanceof ParameterizedType)) return false;
            Type arg = ((ParameterizedType) genericType).getActualTypeArguments()[0];
            if (arg instanceof ParameterizedType) arg = ((ParameterizedType) arg).getRawType();
            if (!(arg instanceof Class<?>)) return false;
            Class<?> listenerIface = (Class<?>) arg;
            Object listener = Proxy.newProxyInstance(listenerIface.getClassLoader(),
                    new Class<?>[]{listenerIface},
                    (proxy, method, args) -> {
                        if (method.getDeclaringClass() == Object.class) {
                            switch (method.getName()) {
                                case "toString": return "FuyaoServerSchedulerListener";
                                case "hashCode": return System.identityHashCode(proxy);
                                case "equals": return proxy == args[0];
                                default: return null;
                            }
                        }
                        try {
                            action.run();
                        } catch (Throwable t) {
                            System.err.println("[FuyaoServerScheduler] 事件回调异常：" + t);
                        }
                        return null;
                    });
            Method registerMethod = findRegisterMethod(event.getClass(), listenerIface);
            if (registerMethod == null) return false;
            registerMethod.setAccessible(true);
            registerMethod.invoke(event, listener);
            return true;
        } catch (Throwable t) {
            if (logWarn) {
                System.out.println("[FuyaoServerScheduler][WARN] 注册 Fabric 事件失败 " + className + "." + fieldName
                        + "：" + t.getClass().getSimpleName() + " " + t.getMessage());
            }
            return false;
        }
    }

    private static Method findRegisterMethod(Class<?> eventImplClass, Class<?> listenerIface) {
        Method fallback = null;
        for (Method m : eventImplClass.getMethods()) {
            if (!m.getName().equals("register")) continue;
            Class<?>[] p = m.getParameterTypes();
            if (p.length == 1 && !m.isVarArgs()) {
                if (p[0].isAssignableFrom(listenerIface)) return m;
                if (fallback == null && p[0] == Object.class) fallback = m;
            }
        }
        if (fallback == null) {
            for (Method m : eventImplClass.getMethods()) {
                if (m.getName().equals("register") && m.getParameterCount() == 1 && !m.isVarArgs()) {
                    fallback = m;
                    break;
                }
            }
        }
        return fallback;
    }
}