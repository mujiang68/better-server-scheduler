package cn.mcfuyao.scheduler.core;

/** 显卡检测结果缓存/占位类（检测实现见 GpuDetector）。 */
public final class GpuStatus {
    private GpuStatus() {}
    public static String summary(GpuDetector.Result gpu) {
        if (gpu == null) return "unknown";
        if (!gpu.enabled) return "disabled";
        if (!gpu.available) return "not-detected";
        return "detected:" + String.join(" | ", gpu.adapters);
    }
}