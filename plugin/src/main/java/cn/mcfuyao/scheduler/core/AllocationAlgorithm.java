package cn.mcfuyao.scheduler.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 纯算法：把“MC 池”（总逻辑核 - 为系统/非 MC 预留的逻辑核）按实例需求动态划分。
 * 不依赖 OS/加载器，便于跨平台与自测。
 */
public final class AllocationAlgorithm {
    public static final class NodeStats {
        public final String id;
        public final double tps;
        public final double mspt;
        public final double cpuCores;
        public final int currentAssigned;

        public NodeStats(String id, double tps, double mspt, double cpuCores, int currentAssigned) {
            this.id = id == null ? "unknown" : id;
            this.tps = tps;
            this.mspt = mspt;
            this.cpuCores = Math.max(0, cpuCores);
            this.currentAssigned = Math.max(0, currentAssigned);
        }
    }

    public static final class Allocation {
        public final int totalLogical;
        public final int reservedLogical;
        public final int mcPoolSize;
        public final Map<String, Integer> counts = new LinkedHashMap<>();
        public final Map<String, Integer> desired = new LinkedHashMap<>();
        public final Map<String, List<Integer>> cores = new LinkedHashMap<>();
        public final Map<String, Long> masks = new LinkedHashMap<>();
        public final Map<String, Double> smoothed = new LinkedHashMap<>();
        public final Map<String, String> reasons = new LinkedHashMap<>();

        Allocation(int totalLogical, int reservedLogical, int mcPoolSize) {
            this.totalLogical = totalLogical;
            this.reservedLogical = reservedLogical;
            this.mcPoolSize = mcPoolSize;
        }
    }

    private AllocationAlgorithm() {}

    public static Allocation compute(List<NodeStats> rawNodes, int totalLogical, int reservedCfg,
                                     SchedulerConfig cfg, Map<String, Double> smoothedState) {
        return compute(rawNodes, totalLogical, reservedCfg, cfg, smoothedState, null);
    }

    public static Allocation compute(List<NodeStats> rawNodes, int totalLogical, int reservedCfg,
                                     SchedulerConfig cfg, Map<String, Double> smoothedState,
                                     List<Integer> poolOrder) {
        int total = Math.max(1, Math.min(64, totalLogical));
        int reserved = Math.max(0, Math.min(total - 1, reservedCfg));
        int poolSize = total - reserved;
        int minCores = Math.max(1, cfg.minCoresPerInstance);
        // maxCoresPerInstance <= 0 表示自动：不设 8 核等人为上限，由 MC 池大小与其它实例保底自然约束
        int maxCores = cfg.maxCoresPerInstance <= 0 ? poolSize : Math.min(poolSize, Math.max(minCores, cfg.maxCoresPerInstance));
        Allocation out = new Allocation(total, reserved, poolSize);

        List<NodeStats> nodes = new ArrayList<>();
        if (rawNodes != null) {
            for (NodeStats n : rawNodes) if (n != null) nodes.add(n);
        }
        nodes.sort(Comparator.comparing((NodeStats n) -> n.id.toLowerCase(Locale.ROOT)).thenComparing(n -> n.id));
        if (nodes.isEmpty()) return out;

        // 清理过期平滑值
        if (smoothedState != null) {
            List<String> keep = new ArrayList<>();
            for (NodeStats n : nodes) keep.add(n.id);
            smoothedState.keySet().removeIf(k -> !keep.contains(k));
        }

        int n = nodes.size();
        for (NodeStats node : nodes) {
            double prev = smoothedState == null ? 0 : smoothedState.getOrDefault(node.id, 0.0);
            double s = prev <= 0.0001 ? node.cpuCores : 0.55 * prev + 0.45 * node.cpuCores;
            s = Math.max(0.0, s);
            if (smoothedState != null) smoothedState.put(node.id, s);
            out.smoothed.put(node.id, s);
            out.counts.put(node.id, 0);
            out.desired.put(node.id, minCores);
        }

        // 1) 每实例保底
        int base = Math.min(minCores, poolSize / n);
        if (base >= 1) {
            for (NodeStats node : nodes) out.counts.put(node.id, base);
        } else {
            for (int i = 0; i < Math.min(poolSize, n); i++) out.counts.put(nodes.get(i).id, 1);
        }

        // 2) 需求：TPS/MSPT 低 → 直接拉满单实例上限；否则按平滑 CPU × 预留系数
        for (NodeStats node : nodes) {
            double s = out.smoothed.get(node.id);
            boolean lag = node.tps < cfg.lagTpsThreshold || node.mspt > cfg.lagMsptThreshold;
            int desired;
            String reason;
            if (lag) {
                desired = maxCores;
                reason = String.format(Locale.ROOT, "低TPS/MSPT(TPS=%.2f,MSPT=%.1f)", node.tps, node.mspt);
            } else {
                desired = (int) Math.ceil(s * cfg.headroomFactor);
                reason = String.format(Locale.ROOT, "CPU需求(%.2f核)", s);
            }
            boolean saturated = node.currentAssigned > 0 && node.currentAssigned < maxCores
                    && s >= node.currentAssigned * 0.88 - 0.05;
            if (saturated && !lag) {
                // 饱和时只多要一点（至少当前核数+1），不再直接拉满到最大上限，避免自动上限时一口吃光 MC 池
                desired = Math.max(desired, Math.min(maxCores, node.currentAssigned + 1));
                reason = String.format(Locale.ROOT, "CPU饱和(当前%d核)", node.currentAssigned);
            }
            desired = Math.max(minCores, Math.min(maxCores, desired));
            out.desired.put(node.id, desired);
            out.reasons.put(node.id, reason);
        }

        int allocated = 0;
        for (int v : out.counts.values()) allocated += v;
        int spare = Math.max(0, poolSize - allocated);

        // 3) 先按需求缺口轮流补核
        int guard = 0;
        while (spare > 0 && guard++ < 4000) {
            NodeStats best = null;
            int bestDeficit = 0;
            double bestUtil = -1;
            for (NodeStats node : nodes) {
                int alloc = out.counts.get(node.id);
                int target = Math.min(maxCores, out.desired.get(node.id));
                int deficit = target - alloc;
                if (deficit <= 0) continue;
                double util = alloc > 0 ? out.smoothed.get(node.id) / alloc : 0;
                if (best == null || deficit > bestDeficit || (deficit == bestDeficit && util > bestUtil)
                        || (deficit == bestDeficit && util == bestUtil && node.id.compareTo(best.id) < 0)) {
                    best = node;
                    bestDeficit = deficit;
                    bestUtil = util;
                }
            }
            if (best == null) break;
            out.counts.put(best.id, out.counts.get(best.id) + 1);
            spare--;
        }

        // 4) 仍有剩余：只给利用率确实高的实例，空闲实例不硬塞
        int guard2 = 0;
        while (spare > 0 && guard2++ < 2000) {
            NodeStats best = null;
            double bestUtil = -1;
            int bestDesired = -1;
            for (NodeStats node : nodes) {
                int alloc = out.counts.get(node.id);
                if (alloc >= maxCores) continue;
                double util = alloc > 0 ? out.smoothed.get(node.id) / alloc : 0;
                if (best == null || util > bestUtil
                        || (util == bestUtil && out.desired.get(node.id) > bestDesired)
                        || (util == bestUtil && out.desired.get(node.id) == bestDesired && node.id.compareTo(best.id) < 0)) {
                    best = node;
                    bestUtil = util;
                    bestDesired = out.desired.get(node.id);
                }
            }
            // 只有真的接近吃满已分核数（>85%）才加核，避免空闲实例被塞一堆核心
            if (best == null || bestUtil <= 0.85) break;
            out.counts.put(best.id, out.counts.get(best.id) + 1);
            spare--;
        }

        // 5) 按实例 ID 稳定顺序切分 MC 池逻辑核，互不重叠（优先使用拓扑排序：物理核主线程先于 SMT 兄弟线程）
        List<Integer> order = null;
        if (poolOrder != null && poolOrder.size() >= poolSize) {
            boolean[] seen = new boolean[64];
            boolean ok = true;
            for (int i = 0; i < poolSize; i++) {
                Integer cpu = poolOrder.get(i);
                if (cpu == null || cpu < 0 || cpu >= total || seen[cpu]) { ok = false; break; }
                seen[cpu] = true;
            }
            if (ok) order = poolOrder;
        }
        int pos = 0;
        for (NodeStats node : nodes) {
            int cnt = Math.min(out.counts.get(node.id), Math.max(0, poolSize - pos));
            List<Integer> cpus = new ArrayList<>();
            long mask = 0;
            for (int i = 0; i < cnt; i++) {
                int cpu = order != null ? order.get(pos + i) : pos + i;
                cpus.add(cpu);
                mask |= (1L << cpu);
            }
            pos += cnt;
            out.counts.put(node.id, cnt);
            out.cores.put(node.id, Collections.unmodifiableList(cpus));
            out.masks.put(node.id, mask);
        }
        return out;
    }
}
