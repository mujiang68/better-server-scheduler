package cn.mcfuyao.scheduler.core;

import com.sun.jna.Library;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.NativeLong;
import com.sun.jna.Platform;
import com.sun.jna.Pointer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * 仅调整“当前 JVM 自己这个进程”的 CPU 亲和性：
 * - Windows：SetProcessAffinityMask
 * - Linux：对 /proc/self/task 下所有线程调用 sched_setaffinity（Linux 亲和性是线程级）
 * - macOS：没有硬性进程绑核 API，自动降级为仅监控/不绑核
 * 不触碰其它进程，不修改系统电源计划。
 */
public final class AffinityController {
    public interface WinKernel32 extends Library {
        Pointer GetCurrentProcess();
        boolean SetProcessAffinityMask(Pointer hProcess, long dwProcessAffinityMask);
    }

    public interface LinuxLibC extends Library {
        int sched_setaffinity(int pid, NativeLong cpusetsize, Pointer mask);
    }

    private final PlatformInfo.Os os;
    private final int logicalCores;
    private final long fullMask;
    private final boolean supported;
    private final String detail;
    private WinKernel32 win;
    private LinuxLibC libc;
    private boolean applied;
    private long appliedMask;

    public AffinityController(PlatformInfo.Os os, int logicalCores) {
        this.os = os == null ? PlatformInfo.Os.OTHER : os;
        this.logicalCores = Math.max(1, Math.min(64, logicalCores));
        this.fullMask = this.logicalCores >= 64 ? -1L : ((1L << this.logicalCores) - 1L);
        boolean ok = false;
        String why;
        try {
            if (this.os == PlatformInfo.Os.WINDOWS) {
                this.win = Native.load("kernel32", WinKernel32.class);
                ok = true;
                why = "Windows SetProcessAffinityMask（仅当前 JVM 进程）";
            } else if (this.os == PlatformInfo.Os.LINUX) {
                this.libc = Native.load("c", LinuxLibC.class);
                ok = true;
                why = "Linux sched_setaffinity（当前 JVM 全部线程）";
            } else if (this.os == PlatformInfo.Os.MAC) {
                why = "macOS 不支持硬性进程 CPU 亲和性，自动降级为仅监控/分配建议";
            } else {
                why = "当前操作系统不支持进程亲和性";
            }
        } catch (Throwable t) {
            ok = false;
            why = "原生亲和性接口初始化失败：" + t.getClass().getSimpleName() + " " + t.getMessage();
        }
        this.supported = ok;
        this.detail = why;
    }

    public boolean isSupported() { return supported; }
    public String detail() { return detail; }
    public int logicalCores() { return logicalCores; }
    public long fullMask() { return fullMask; }
    public boolean wasApplied() { return applied; }
    public long appliedMask() { return appliedMask; }

    public String fullMaskHex() { return hex(fullMask); }

    /** 应用当前 JVM 进程的逻辑核掩码；返回是否成功。 */
    public synchronized boolean applyMask(long mask) {
        if (!supported) return false;
        long effective = mask & fullMask;
        if (effective == 0) return false;
        try {
            boolean ok;
            if (os == PlatformInfo.Os.WINDOWS) {
                ok = win.SetProcessAffinityMask(win.GetCurrentProcess(), effective);
            } else if (os == PlatformInfo.Os.LINUX) {
                ok = applyLinux(effective);
            } else {
                ok = false;
            }
            if (ok) {
                applied = true;
                appliedMask = effective;
            }
            return ok;
        } catch (Throwable t) {
            return false;
        }
    }

    private boolean applyLinux(long mask) {
        Memory bits = new Memory(128);
        bits.clear();
        for (int i = 0; i < 64; i++) {
            if ((mask & (1L << i)) == 0) continue;
            int byteIndex = i / 8;
            int bit = 1 << (i % 8);
            byte old = bits.getByte(byteIndex);
            bits.setByte(byteIndex, (byte) (old | bit));
        }
        List<Integer> tids = new ArrayList<>();
        try (Stream<Path> stream = Files.list(Paths.get("/proc/self/task"))) {
            stream.forEach(p -> {
                String name = p.getFileName().toString();
                try {
                    tids.add(Integer.parseInt(name));
                } catch (NumberFormatException ignored) {
                }
            });
        } catch (Throwable t) {
            return false;
        }
        if (tids.isEmpty()) return false;
        NativeLong size = new NativeLong(128);
        int okCount = 0;
        for (int tid : tids) {
            try {
                int rc = libc.sched_setaffinity(tid, size, bits);
                if (rc == 0) okCount++;
            } catch (Throwable ignored) {
            }
        }
        return okCount > 0;
    }

    /** 恢复当前进程到启动时看到的全部逻辑核。 */
    public synchronized void restore() {
        if (!supported || !applied) return;
        try {
            if (os == PlatformInfo.Os.WINDOWS) {
                win.SetProcessAffinityMask(win.GetCurrentProcess(), fullMask);
            } else if (os == PlatformInfo.Os.LINUX) {
                applyLinux(fullMask);
            }
        } catch (Throwable ignored) {
        }
        applied = false;
        appliedMask = fullMask;
    }

    public static String hex(long mask) {
        return "0x" + Long.toHexString(mask).toUpperCase();
    }
}