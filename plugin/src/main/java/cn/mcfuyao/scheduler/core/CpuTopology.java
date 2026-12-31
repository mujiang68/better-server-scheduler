package cn.mcfuyao.scheduler.core;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * CPU 物理核 / SMT 拓扑检测与逻辑核排序。
 * Linux：读取 /sys/devices/system/cpu/cpuX/topology/thread_siblings_list，识别每个物理核的兄弟线程。
 * 排序规则：先列出所有物理核的主线程（0..physical-1），再列 SMT 兄弟线程；分配时优先把不同物理核给不同实例。
 * 其它平台或检测失败：detected=false，orderedPoolCpus 退化为 0..N-1；require-topology=true 时不执行硬绑核。
 */
public final class CpuTopology {
    public final boolean detected;
    public final int logicalCores;
    public final int physicalCores;
    public final boolean smt;
    public final String detail;
    private final List<Integer> orderedAll;

    private CpuTopology(boolean detected, int logicalCores, int physicalCores, boolean smt,
                        List<Integer> orderedAll, String detail) {
        this.detected = detected;
        this.logicalCores = logicalCores;
        this.physicalCores = physicalCores;
        this.smt = smt;
        this.orderedAll = orderedAll;
        this.detail = detail;
    }

    public static CpuTopology detect(PlatformInfo.Os os, int logicalCores) {
        int logical = Math.max(1, Math.min(64, logicalCores));
        if (os == PlatformInfo.Os.LINUX) {
            try {
                Map<Integer, List<Integer>> groups = new TreeMap<>();
                for (int cpu = 0; cpu < logical; cpu++) {
                    Path p = Paths.get("/sys/devices/system/cpu/cpu" + cpu + "/topology/thread_siblings_list");
                    if (!Files.isReadable(p)) continue;
                    String s = new String(Files.readAllBytes(p), StandardCharsets.US_ASCII).trim();
                    List<Integer> sibs = parseCpuList(s);
                    if (sibs.isEmpty()) continue;
                    int key = Integer.MAX_VALUE;
                    for (int x : sibs) {
                        if (x >= 0 && x < logical) key = Math.min(key, x);
                    }
                    if (key == Integer.MAX_VALUE) key = cpu;
                    List<Integer> g = groups.get(key);
                    if (g == null) {
                        g = new ArrayList<>();
                        groups.put(key, g);
                    }
                    g.add(cpu);
                }
                if (!groups.isEmpty()) {
                    Set<Integer> seen = new HashSet<>();
                    for (List<Integer> g : groups.values()) seen.addAll(g);
                    for (int cpu = 0; cpu < logical; cpu++) {
                        if (!seen.contains(cpu)) {
                            List<Integer> g = new ArrayList<>();
                            g.add(cpu);
                            groups.put(cpu, g);
                        }
                    }
                    List<Integer> primaries = new ArrayList<>();
                    List<Integer> siblings = new ArrayList<>();
                    int physical = 0;
                    for (List<Integer> g : groups.values()) {
                        Collections.sort(g);
                        primaries.add(g.get(0));
                        physical++;
                        for (int i = 1; i < g.size(); i++) siblings.add(g.get(i));
                    }
                    Collections.sort(primaries);
                    Collections.sort(siblings);
                    List<Integer> order = new ArrayList<>(primaries);
                    order.addAll(siblings);
                    boolean smt = physical < logical;
                    String detail = "Linux sysfs 拓扑：物理核 " + physical + " / 逻辑核 " + logical
                            + (smt ? "（启用 SMT/超线程，优先跨物理核分配）" : "（未启用 SMT）");
                    return new CpuTopology(true, logical, physical, smt, order, detail);
                }
                return new CpuTopology(false, logical, logical, false, sequence(logical),
                        "Linux sysfs 缺少 thread_siblings_list，无法识别多线程核心拓扑");
            } catch (Throwable t) {
                return new CpuTopology(false, logical, logical, false, sequence(logical),
                        "Linux CPU 拓扑检测失败：" + t.getClass().getSimpleName());
            }
        }
        return new CpuTopology(false, logical, logical, false, sequence(logical),
                "当前平台未实现物理核/SMT 拓扑检测（目前仅 Linux 自动识别）");
    }

    private static List<Integer> sequence(int n) {
        List<Integer> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) out.add(i);
        return out;
    }

    static List<Integer> parseCpuList(String s) {
        List<Integer> out = new ArrayList<>();
        if (s == null) return out;
        for (String part : s.split(",")) {
            String p = part.trim();
            if (p.isEmpty()) continue;
            int dash = p.indexOf('-');
            try {
                if (dash > 0) {
                    int a = Integer.parseInt(p.substring(0, dash).trim());
                    int b = Integer.parseInt(p.substring(dash + 1).trim());
                    if (a > b) { int t = a; a = b; b = t; }
                    for (int v = a; v <= b && out.size() < 64; v++) out.add(v);
                } else {
                    out.add(Integer.parseInt(p));
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return out;
    }

    /** 返回 MC 池实际可用的逻辑核 ID 顺序（优先物理核主线程，再 SMT 兄弟线程）。 */
    public List<Integer> orderedPoolCpus(int poolSize) {
        int n = Math.max(1, Math.min(poolSize, logicalCores));
        List<Integer> out = new ArrayList<>();
        boolean[] used = new boolean[n];
        for (int cpu : orderedAll) {
            if (cpu >= 0 && cpu < n && !used[cpu]) {
                used[cpu] = true;
                out.add(cpu);
            }
        }
        for (int cpu = 0; cpu < n; cpu++) {
            if (!used[cpu]) out.add(cpu);
        }
        return out.size() == n ? out : new ArrayList<>(out.subList(0, n));
    }
}
