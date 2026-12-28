package cn.mcfuyao.scheduler.core;

/** 跨平台基础环境探测（Linux / Windows / macOS）。 */
public final class PlatformInfo {
    public enum Os { WINDOWS, LINUX, MAC, OTHER }

    private static final Os OS = detectOs();
    private static final int LOGICAL_CORES = Math.max(1, Runtime.getRuntime().availableProcessors());

    private PlatformInfo() {}

    private static Os detectOs() {
        String name = System.getProperty("os.name", "").toLowerCase();
        if (name.contains("win")) return Os.WINDOWS;
        if (name.contains("mac") || name.contains("darwin")) return Os.MAC;
        if (name.contains("linux")) return Os.LINUX;
        return Os.OTHER;
    }

    public static Os os() { return OS; }

    public static String osDisplayName() {
        return System.getProperty("os.name", "unknown") + " " + System.getProperty("os.version", "");
    }

    public static String arch() { return System.getProperty("os.arch", "unknown"); }

    public static String javaVersion() { return System.getProperty("java.version", "unknown"); }

    /** 在设置任何进程亲和性之前捕获的逻辑处理器数量。 */
    public static int logicalCores() { return LOGICAL_CORES; }

    public static String osKey() {
        switch (OS) {
            case WINDOWS: return "windows";
            case LINUX: return "linux";
            case MAC: return "macos";
            default: return "other";
        }
    }
}