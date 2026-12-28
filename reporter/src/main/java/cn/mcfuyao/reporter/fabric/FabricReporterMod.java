package cn.mcfuyao.reporter.fabric;

import cn.mcfuyao.reporter.core.ModConfigSupport;
import cn.mcfuyao.reporter.core.ReporterConfig;
import cn.mcfuyao.reporter.core.ReporterCore;
import net.fabricmc.api.DedicatedServerModInitializer;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Proxy;
import java.lang.reflect.Type;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Fabric 1.20–26.4.1 专用服务端入口（fabric.mod.json 的 server 入口要求 DedicatedServerModInitializer）。
 * 只链接 fabric-loader 的 DedicatedServerModInitializer；Fabric API 的事件通过反射 + 动态代理订阅，
 * 避免 Minecraft 映射名/各版本 Fabric API 方法描述符变化导致类加载失败。
 */
public final class FabricReporterMod implements DedicatedServerModInitializer {
    private ReporterCore core;
    private final AtomicInteger players = new AtomicInteger();

    @Override
    public void onInitializeServer() {
        try {
            ReporterConfig cfg = ModConfigSupport.loadAndEnsure("Fabric");
            this.core = new ReporterCore("Fabric", cfg,
                    players::get,
                    null,
                    msg -> System.out.println("[FuyaoLoadReporter] " + msg),
                    msg -> System.out.println("[FuyaoLoadReporter][WARN] " + msg));
            this.core.start();
            if (cfg.instanceId.isEmpty()) return;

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
            if (!tickEnd) {
                System.out.println("[FuyaoLoadReporter][WARN] 未找到 Fabric API ServerTickEvents，请确认已安装 Fabric API；上报仍运行但 TPS 保持 20");
            }
            register("net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents",
                    "SERVER_STARTED", () -> players.set(0), true);
            register("net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents",
                    "SERVER_STOPPING", () -> players.set(0), true);
            boolean join = register("net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents",
                    "JOIN", players::incrementAndGet, false);
            boolean quit = register("net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents",
                    "DISCONNECT", () -> players.updateAndGet(p -> Math.max(0, p - 1)), false);
            if (!join || !quit) {
                System.out.println("[FuyaoLoadReporter] 未注册玩家进出事件（Fabric Networking API 缺失），在线人数将显示 0");
            }
            System.out.println("[FuyaoLoadReporter] Fabric 事件注册完成：tickStart=" + tickStart + " tickEnd=" + tickEnd + " players=" + (join && quit));
        } catch (Throwable t) {
            System.err.println("[FuyaoLoadReporter] Fabric 初始化异常（不影响服务端）：" + t);
        }
    }

    /**
     * 反射订阅 Fabric API 事件。事件字段类型为 Event&lt;T&gt;，T 是只有一个回调方法的接口；
     * 用动态代理实现该接口，回调里执行 runnable。
     */
    private static boolean register(String className, String fieldName, Runnable action, boolean required) {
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
            Object listener = Proxy.newProxyInstance(
                    listenerIface.getClassLoader(),
                    new Class<?>[]{listenerIface},
                    (proxy, method, args) -> {
                        if (method.getDeclaringClass() == Object.class) {
                            switch (method.getName()) {
                                case "toString": return "FuyaoLoadReporterListener";
                                case "hashCode": return System.identityHashCode(proxy);
                                case "equals": return proxy == args[0];
                                default: return null;
                            }
                        }
                        try {
                            action.run();
                        } catch (Throwable t) {
                            System.err.println("[FuyaoLoadReporter] 事件回调异常：" + t);
                        }
                        return null;
                    });
            Method registerMethod = findRegisterMethod(event.getClass(), listenerIface);
            if (registerMethod == null) {
                System.out.println("[FuyaoLoadReporter][WARN] 找不到事件注册方法：" + className + "." + fieldName);
                return false;
            }
            registerMethod.setAccessible(true);
            registerMethod.invoke(event, listener);
            return true;
        } catch (Throwable t) {
            if (required) {
                System.out.println("[FuyaoLoadReporter][WARN] 注册 Fabric 事件失败 " + className + "." + fieldName + "：" + t.getClass().getSimpleName() + " " + t.getMessage());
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
        // 接口 Event<T>.register(T) 擦除后为 register(Object)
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
