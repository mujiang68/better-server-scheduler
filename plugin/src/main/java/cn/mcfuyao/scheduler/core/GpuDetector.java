package cn.mcfuyao.scheduler.core;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 跨平台显卡检测（纯 Java）：
 * - Windows：注册表显示适配器 DriverDesc
 * - Linux：/sys/class/drm 与 /proc/driver/nvidia/gpus
 * - macOS：system_profiler SPDisplaysDataType
 * 仅做显卡发现；纯 Java JAR 不包含 Vulkan/OpenCL 原生计算内核，因此不声称 GPU 计算加速。
 */
public final class GpuDetector {
    public static final class Result {
        public final boolean enabled;
        public final boolean available;
        public final List<String> adapters;
        public final boolean computeSupported;
        public final String note;

        Result(boolean enabled, boolean available, List<String> adapters, boolean computeSupported, String note) {
            this.enabled = enabled;
            this.available = available;
            this.adapters = adapters;
            this.computeSupported = computeSupported;
            this.note = note;
        }
    }

    private GpuDetector() {}

    public static Result disabled() {
        return new Result(false, false, new ArrayList<>(), false, "配置已关闭显卡检测");
    }

    public static Result detect(boolean enabled) {
        if (!enabled) return disabled();
        List<String> adapters = new ArrayList<>();
        try {
            switch (PlatformInfo.os()) {
                case WINDOWS:
                    adapters = detectWindows();
                    break;
                case LINUX:
                    adapters = detectLinux();
                    break;
                case MAC:
                    adapters = detectMac();
                    break;
                default:
                    break;
            }
        } catch (Throwable ignored) {
        }
        // 去空、去重、过滤远程桌面/虚拟显示适配器
        Set<String> unique = new LinkedHashSet<>();
        for (String a : adapters) {
            if (a == null) continue;
            String s = a.trim();
            if (!s.isEmpty() && !isVirtualAdapter(s)) unique.add(s);
        }
        List<String> list = new ArrayList<>(unique);
        boolean available = !list.isEmpty();
        String note = available
                ? "检测到显示适配器；纯 Java 插件仅做显卡发现，不执行 GPU 计算加速"
                : "未检测到可用显卡，GPU 相关功能自动关闭";
        return new Result(enabled && available, available, list, false, note);
    }

    private static boolean isVirtualAdapter(String name) {
        String low = name.toLowerCase(Locale.ROOT);
        return low.contains("remote display") || low.contains("virtual display") || low.contains("gameviewer")
                || low.contains("parsec") || low.contains("virtualbox") || low.contains("vmware")
                || low.contains("hyper-v") || low.contains("basic display") || low.contains("citrix")
                || low.contains("indirect display") || low.contains("virtual adapter") || low.contains("vdd")
                || low.contains("meta virtual") || low.contains("sunshine") || low.contains("spacedesk");
    }

    private static List<String> detectWindows() {
        List<String> out = new ArrayList<>();
        List<String> lines = run(6, "reg", "query",
                "HKLM\\SYSTEM\\CurrentControlSet\\Control\\Class\\{4d36e968-e325-11ce-bfc1-08002be10318}",
                "/s", "/v", "DriverDesc");
        for (String line : lines) {
            int idx = line.indexOf("REG_SZ");
            if (idx < 0) continue;
            String value = line.substring(idx + "REG_SZ".length()).trim();
            if (!value.isEmpty()) out.add(value);
        }
        if (out.isEmpty()) {
            lines = run(6, "wmic", "path", "win32_VideoController", "get", "name");
            for (String line : lines) {
                String s = line.trim();
                if (s.isEmpty() || s.equalsIgnoreCase("Name")) continue;
                out.add(s);
            }
        }
        return out;
    }

    private static List<String> detectLinux() {
        List<String> out = new ArrayList<>();
        Path drm = Paths.get("/sys/class/drm");
        if (Files.isDirectory(drm)) {
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(drm, "card[0-9]*")) {
                for (Path card : ds) {
                    Path device = card.resolve("device");
                    if (!Files.isDirectory(device)) continue;
                    String driver = "";
                    String pci = "";
                    Path uevent = device.resolve("uevent");
                    if (Files.isRegularFile(uevent)) {
                        for (String line : Files.readAllLines(uevent, StandardCharsets.UTF_8)) {
                            if (line.startsWith("DRIVER=")) driver = line.substring("DRIVER=".length()).trim();
                            else if (line.startsWith("PCI_ID=")) pci = line.substring("PCI_ID=".length()).trim();
                        }
                    }
                    String low = driver.toLowerCase(Locale.ROOT);
                    if (low.contains("virtio") || low.contains("vmwgfx") || low.contains("hyperv")
                            || low.contains("qxl") || low.contains("bochs") || low.contains("cirrus")
                            || low.contains("simpledrm") || low.contains("vbox")) {
                        continue;
                    }
                    String name = driver.isEmpty() ? (pci.isEmpty() ? card.getFileName().toString() : pci) : driver;
                    if (!pci.isEmpty()) name += " [" + pci + "]";
                    out.add(name);
                }
            } catch (Throwable ignored) {
            }
        }
        Path nv = Paths.get("/proc/driver/nvidia/gpus");
        if (Files.isDirectory(nv)) {
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(nv)) {
                for (Path gpu : ds) {
                    String name = "NVIDIA GPU";
                    Path info = gpu.resolve("information");
                    if (Files.isRegularFile(info)) {
                        for (String line : Files.readAllLines(info, StandardCharsets.UTF_8)) {
                            if (line.startsWith("Model:")) {
                                name = line.substring("Model:".length()).trim();
                                break;
                            }
                        }
                    }
                    out.add(name);
                }
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    private static List<String> detectMac() {
        List<String> out = new ArrayList<>();
        for (String line : run(8, "system_profiler", "SPDisplaysDataType")) {
            String s = line.trim();
            if (s.startsWith("Chipset Model:")) {
                String v = s.substring("Chipset Model:".length()).trim();
                if (!v.isEmpty()) out.add(v);
            }
        }
        return out;
    }

    private static List<String> run(long timeoutSeconds, String... command) {
        List<String> lines = new ArrayList<>();
        Process proc = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.redirectErrorStream(true);
            proc = pb.start();
            boolean finished = proc.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!finished) {
                proc.destroyForcibly();
                return lines;
            }
            Charset cs = PlatformInfo.os() == PlatformInfo.Os.WINDOWS
                    ? Charset.defaultCharset() : StandardCharsets.UTF_8;
            try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), cs))) {
                String line;
                while ((line = br.readLine()) != null) lines.add(line);
            }
        } catch (Throwable ignored) {
        } finally {
            if (proc != null && proc.isAlive()) proc.destroyForcibly();
        }
        return lines;
    }
}