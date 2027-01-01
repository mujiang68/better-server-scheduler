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
 *
 * 稳定性规则（3.0.1）：
 * - CPU 平滑使用真正的 EWMA（之前的 prev<=0.0001 重置会让单次采样尖峰直接打满）。
 * - 非低 TPS 情况下，缩核只在“每核利用率持续低于阈值达到 scaleDownDelaySeconds”后发生，
 *   避免短暂波动导致 1→N→1 的反复绑核/换核。
 * - 低 TPS/MSPT 仍然可以按原规则快速拉满。
 */
public final class AllocationAlgorithm {
    public static final class NodeStats {
        public final String id;
        public final double tps;
        public final double mspt;
        public final double cpuCores;
        public final int currentAssigned;
        /** 是否正在跑图/大规模生成新区块（Chunky 任务运行中或新区块生成速率高）。 */
        public final boolean pregen;

        public NodeStats(String id, double tps, double mspt, double cpuCores, int currentAssigned) {
            this(id, tps, mspt, cpuCores, currentAssigned, false);
        }

        public NodeStats(String id, double tps, double mspt, double cpuCores, int currentAssigned, boolean pregen) {
            this.id = id == null ? "unknown" : id;
            this.tps = tps;
            this.mspt = mspt;
            this.cpuCores = Math.max(0, cpuCores);
            this.currentAssigned = Math.max(0, currentAssigned);
            this.pregen = pregen;
        }
    }

    public static final class Allocation {
        public final int totalLogical;
        public final int reservedLogical;
        public final int mcPoolSize;
        public final Map<String, Integer> counts = new LinkedHashMap<>();
        public final Map<String, Integer> desired = new LinkedHashMap<>();
        public final Map<String, List<Integer>> cores = new LinkedHashMap<>();
        /** 每实例的专属归属核（跑图/扩核借用的核不算归属，只会临时出现在 cores 里）。 */
        public final Map<String, List<Integer>> owned = new LinkedHashMap<>();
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
        return compute(rawNodes, totalLogical, reservedCfg, cfg, smoothedState, null, null, 0L);
    }

    public static Allocation compute(List<NodeStats> rawNodes, int totalLogical, int reservedCfg,
                                     SchedulerConfig cfg, Map<String, Double> smoothedState,
                                     List<Integer> poolOrder) {
        return compute(rawNodes, totalLogical, reservedCfg, cfg, smoothedState, poolOrder, null, 0L);
    }

    /**
     * @param lowUtilSince 每实例“开始持续低利用率”的时间戳（毫秒）；传入后会据此做缩核迟滞。
     *                     传 null 时保持旧的无状态行为（仅用于旧调用/单测兼容）。
     * @param nowMs        当前时间毫秒（低负载迟滞判定用）。
     */
    public static Allocation compute(List<NodeStats> rawNodes, int totalLogical, int reservedCfg,
                                     SchedulerConfig cfg, Map<String, Double> smoothedState,
                                     List<Integer> poolOrder, Map<String, Long> lowUtilSince, long nowMs) {
        return compute(rawNodes, totalLogical, reservedCfg, cfg, smoothedState, poolOrder, lowUtilSince, nowMs, null);
    }

    /**
     * @param previousOwned 上一次协调得到的“每实例专属核归属”。传入后会在自身专属核不动的前提下分配/借核，
     *                      避免某个实例扩核或重排时把其它实例整段核心挤走。null 表示首次分配。
     */
    public static Allocation compute(List<NodeStats> rawNodes, int totalLogical, int reservedCfg,
                                     SchedulerConfig cfg, Map<String, Double> smoothedState,
                                     List<Integer> poolOrder, Map<String, Long> lowUtilSince, long nowMs,
                                     Map<String, List<Integer>> previousOwned) {
        int total = Math.max(1, Math.min(64, totalLogical));
        int reserved = Math.max(0, Math.min(total - 1, reservedCfg));
        int poolSize = total - reserved;

        List<NodeStats> nodes = new ArrayList<>();
        if (rawNodes != null) {
            for (NodeStats n : rawNodes) if (n != null) nodes.add(n);
        }
        nodes.sort(Comparator.comparing((NodeStats n) -> n.id.toLowerCase(Locale.ROOT)).thenComparing(n -> n.id));
        int n = nodes.size();
        // 动态预留：小机器上"为系统预留"不能把 MC 池挤到比活跃实例数还少；
        // 实例多/核少时自动少预留，至少让每个活跃实例都能分到 1 个核（除非实例数本身超过总逻辑核，走下面的共享兜底）。
        if (n > 0) {
            int minPool = Math.min(n, total);
            if (poolSize < minPool) {
                poolSize = Math.max(1, minPool);
                reserved = total - poolSize;
            }
        }
        int minCores = Math.max(2, cfg.minCoresPerInstance);
        // 平时（非跑图）单实例上限默认 8 逻辑核；跑图单独用 pregenMax（0=自动按 MC 池，不受 8 核限制）
        int normalMax = cfg.maxCoresPerInstance <= 0
                ? Math.min(poolSize, 8)
                : Math.min(poolSize, Math.max(minCores, cfg.maxCoresPerInstance));
        int pregenMax = cfg.pregenMaxCoresPerInstance <= 0
                ? poolSize
                : Math.min(poolSize, Math.max(Math.max(minCores, normalMax), cfg.pregenMaxCoresPerInstance));
        Allocation out = new Allocation(total, reserved, poolSize);
        if (nodes.isEmpty()) return out;

        // 清理过期平滑值/迟滞状态
        if (smoothedState != null) {
            List<String> keep = new ArrayList<>();
            for (NodeStats nd : nodes) keep.add(nd.id);
            smoothedState.keySet().removeIf(k -> !keep.contains(k));
        }
        if (lowUtilSince != null) {
            List<String> keep = new ArrayList<>();
            for (NodeStats nd : nodes) keep.add(nd.id);
            lowUtilSince.keySet().removeIf(k -> !keep.contains(k));
        }

        for (NodeStats node : nodes) {
            double rawCpu = Double.isFinite(node.cpuCores) ? node.cpuCores : 0.0;
            double s;
            if (smoothedState == null) {
                s = rawCpu;
            } else {
                Double prev = smoothedState.get(node.id);
                // 真正的 EWMA：只有第一次（没有历史值）才直接采用当前值；prev 很小时也不能重置成尖峰值
                s = prev == null ? rawCpu : 0.70 * prev + 0.30 * rawCpu;
                s = Math.max(0.0, s);
                smoothedState.put(node.id, s);
            }
            out.smoothed.put(node.id, s);
            out.counts.put(node.id, 0);
            out.desired.put(node.id, minCores);
        }

        // 0) 极端挤压兜底：活跃实例数 > 逻辑核总数时，不可能做到核心互不重叠；
        //    退化为每个实例至少 1 个共享逻辑核轮转（多个实例分时共用），绝不让某个服分到 0 核。
        if (n > poolSize) {
            for (int i = 0; i < n; i++) {
                NodeStats node = nodes.get(i);
                int cpu = i % Math.max(1, poolSize);
                out.counts.put(node.id, 1);
                out.desired.put(node.id, 1);
                out.cores.put(node.id, Collections.singletonList(cpu));
                out.owned.put(node.id, Collections.singletonList(cpu));
                out.masks.put(node.id, 1L << cpu);
                out.reasons.put(node.id, "实例数超过逻辑核数，共享核心轮转（每服至少1核）");
            }
            return out;
        }

        // 1) 每实例保底（动态预留后 n <= poolSize，base 至少为 1；核很少时自动从 2 核保底退化为 1 核保底）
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
            boolean pregen = cfg.pregenBoostEnabled && node.pregen;
            int nodeLimit = pregen ? pregenMax : normalMax;
            int desired;
            String reason;
            if (pregen) {
                // 跑图/大量新区块生成：立刻放开到跑图上限（默认按 MC 池，可超过平时 8 核），
                // 不经过缩核迟滞；否则被绑在 1~2 核时 Chunky/Moonrise 生成线程再多也跑不起来。
                desired = pregenMax;
                reason = "跑图/新区块生成(高核模式)";
                if (lowUtilSince != null) lowUtilSince.remove(node.id);
            } else if (lag) {
                desired = normalMax;
                reason = String.format(Locale.ROOT, "低TPS/MSPT(TPS=%.2f,MSPT=%.1f)", node.tps, node.mspt);
                if (lowUtilSince != null) lowUtilSince.remove(node.id);
            } else {
                desired = (int) Math.ceil(s * cfg.headroomFactor);
                reason = String.format(Locale.ROOT, "CPU需求(%.2f核)", s);
                boolean saturated = node.currentAssigned > 0 && node.currentAssigned < nodeLimit
                        && s >= node.currentAssigned * 0.88 - 0.05;
                if (saturated) {
                    // 饱和时只多要一点（至少当前核数+1），不一口吃光
                    desired = Math.max(desired, Math.min(nodeLimit, node.currentAssigned + 1));
                    reason = String.format(Locale.ROOT, "CPU饱和(当前%d核)", node.currentAssigned);
                }
                desired = Math.max(minCores, Math.min(nodeLimit, desired));

                // 缩核迟滞：只有每核利用率持续低于阈值达到 scaleDownDelaySeconds 才允许缩核，
                // 否则保持当前分配，避免短暂尖峰/回落造成反复绑核。
                if (lowUtilSince != null && node.currentAssigned > 0) {
                    if (node.currentAssigned > nodeLimit) {
                        // 跑图结束/上限调低：超过平时上限的部分直接收回，回到平时上限以内
                        lowUtilSince.remove(node.id);
                        desired = Math.min(desired, nodeLimit);
                        reason = String.format(Locale.ROOT, "平时上限%d核", nodeLimit);
                    } else if (desired >= node.currentAssigned) {
                        lowUtilSince.remove(node.id);
                    } else {
                        double perCoreUtil = s / Math.max(1, node.currentAssigned);
                        if (perCoreUtil < cfg.shrinkUtilizationThreshold) {
                            long since = lowUtilSince.computeIfAbsent(node.id, k -> nowMs);
                            long elapsed = nowMs - since;
                            long delayMs = Math.max(0, cfg.scaleDownDelaySeconds) * 1000L;
                            if (elapsed < delayMs) {
                                desired = node.currentAssigned;
                                reason = String.format(Locale.ROOT, "CPU需求(%.2f核)，低负载暂不缩核", s);
                            } else {
                                desired = Math.max(minCores, Math.min(nodeLimit, desired));
                                reason = String.format(Locale.ROOT, "稳定低负载(%.2f核)，缩至%d核", s, desired);
                            }
                        } else {
                            // 每核利用率未低于缩核阈值，但按余量公式又不需要当前这么多核 → 保持，防止临界抖动
                            lowUtilSince.remove(node.id);
                            desired = node.currentAssigned;
                            reason = String.format(Locale.ROOT, "CPU需求(%.2f核)，保持%d核", s, node.currentAssigned);
                        }
                    }
                }
            }
            desired = Math.max(minCores, Math.min(nodeLimit, desired));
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
                int target = out.desired.get(node.id);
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
                int lim = (cfg.pregenBoostEnabled && node.pregen) ? pregenMax : normalMax;
                if (alloc >= lim) continue;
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

        // 4b) 动态核紧张借核：不再用固定核数阈值，而是看当前机器实际余量——
        //     给每个活跃实例留足最低配额后，平均剩下的空闲核不足 1 核/服（spareBase < n）才算核紧张，
        //     此时空闲/低负载实例可把超出 1 核的部分临时借给缺核实例；借出只是使用权，专属归属不变，
        //     负载恢复/实例数变化后下一轮自动重新判定并拿回。
        int spareBase = poolSize - n * minCores;
        if (n > 1 && spareBase < n) {
            java.util.LinkedHashSet<String> borrowers = new java.util.LinkedHashSet<>();
            java.util.LinkedHashSet<String> lenders = new java.util.LinkedHashSet<>();
            int guardB = 0;
            while (guardB++ < 4000) {
                NodeStats taker = null;
                int bestDeficit = 0;
                double bestTakerUtil = -1;
                for (NodeStats node : nodes) {
                    int alloc = out.counts.get(node.id);
                    int deficit = out.desired.get(node.id) - alloc;
                    if (deficit <= 0) continue;
                    double util = alloc > 0 ? out.smoothed.get(node.id) / alloc : 0;
                    if (taker == null || deficit > bestDeficit
                            || (deficit == bestDeficit && util > bestTakerUtil)
                            || (deficit == bestDeficit && util == bestTakerUtil && node.id.compareTo(taker.id) < 0)) {
                        taker = node;
                        bestDeficit = deficit;
                        bestTakerUtil = util;
                    }
                }
                if (taker == null) break;
                NodeStats donor = null;
                double bestDonorUtil = Double.MAX_VALUE;
                for (NodeStats node : nodes) {
                    if (node == taker) continue;
                    int alloc = out.counts.get(node.id);
                    if (alloc <= 1) continue;
                    // 自己都缺核的实例不借出
                    if (out.desired.get(node.id) > alloc) continue;
                    if (cfg.pregenBoostEnabled && node.pregen) continue;
                    boolean donorLag = node.tps < cfg.lagTpsThreshold || node.mspt > cfg.lagMsptThreshold;
                    if (donorLag) continue;
                    double perCore = out.smoothed.get(node.id) / Math.max(1, alloc);
                    if (perCore >= cfg.shrinkUtilizationThreshold) continue;
                    if (donor == null || perCore < bestDonorUtil - 1e-9
                            || (Math.abs(perCore - bestDonorUtil) <= 1e-9 && alloc > out.counts.get(donor.id))
                            || (Math.abs(perCore - bestDonorUtil) <= 1e-9 && alloc == out.counts.get(donor.id)
                                && node.id.compareTo(donor.id) < 0)) {
                        donor = node;
                        bestDonorUtil = perCore;
                    }
                }
                if (donor == null) break;
                out.counts.put(donor.id, out.counts.get(donor.id) - 1);
                out.counts.put(taker.id, out.counts.get(taker.id) + 1);
                borrowers.add(taker.id);
                lenders.add(donor.id);
            }
            for (String id : borrowers) {
                out.reasons.put(id, out.reasons.getOrDefault(id, "") + "，少核机器向空闲实例借核");
            }
            for (String id : lenders) {
                out.reasons.put(id, out.reasons.getOrDefault(id, "") + "，少核机器空闲核借出");
            }
        }

        // 5) 专属核归属：每个实例固定拥有自己的专属核（默认最低 2 核，核特别少时按均分/前 N 个实例 1 核）。
        //    旧专属核原样保留；新实例从空闲核按拓扑顺序补；实例退出后其核回流空闲池。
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
        if (order == null) {
            order = new ArrayList<>();
            for (int i = 0; i < poolSize; i++) order.add(i);
        }
        boolean[] inPool = new boolean[total];
        for (int i = 0; i < poolSize; i++) inPool[order.get(i)] = true;

        Map<String, List<Integer>> newOwned = new LinkedHashMap<>();
        boolean[] ownedUsed = new boolean[total];
        // 5a) 动态专属配额：每服专属核不再固定死，而是跟着各实例自己的持续负载增长/收缩：
        //     - 新实例先拿最低配额（默认 2 核）；
        //     - 非跑图实例若实际分配持续高于当前专属数且按 CPU 需求确实想要更多，每轮最多 +1 核（上限 max-cores-per-instance）；
        //     - 只有每核利用率持续低于阈值达到 scale-down-delay-seconds 才缩回最低配额；
        //     - 跑图期间只临时借核，不把借来的核永久变成专属。
        int[] floors = new int[n];
        int[] targets = new int[n];
        List<List<Integer>> prevLists = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            NodeStats node = nodes.get(i);
            floors[i] = base; // 经过动态预留/共享兜底后 base>=1；核紧张时 base 自动退化为1核保底
            List<Integer> pv = new ArrayList<>();
            List<Integer> prev = previousOwned == null ? null : previousOwned.get(node.id);
            if (prev != null) {
                for (Integer c : prev) {
                    if (c != null && c >= 0 && c < total && inPool[c] && !pv.contains(c)) pv.add(c);
                }
            }
            prevLists.add(pv);
            int floorQuota = floors[i];
            int cap = Math.max(floorQuota, Math.min(normalMax, poolSize));
            int curOwned = prev == null ? floorQuota : Math.min(pv.size(), cap);
            int target = Math.max(floorQuota, curOwned);
            double s = out.smoothed.get(node.id);
            boolean pregen = cfg.pregenBoostEnabled && node.pregen;
            int cpuWanted = (int) Math.ceil(s * cfg.headroomFactor);
            cpuWanted = Math.max(minCores, Math.min(normalMax, cpuWanted));
            if (prev == null) {
                target = floorQuota;
            } else if (pregen) {
                target = Math.max(floorQuota, Math.min(curOwned, cap));
            } else {
                boolean stableLow = false;
                if (lowUtilSince != null) {
                    Long since = lowUtilSince.get(node.id);
                    if (since != null) {
                        long delayMs = Math.max(0, cfg.scaleDownDelaySeconds) * 1000L;
                        double perCore = s / Math.max(1, curOwned);
                        stableLow = nowMs - since >= delayMs && perCore < cfg.shrinkUtilizationThreshold;
                    }
                }
                if (stableLow) {
                    target = floorQuota;
                } else if (out.counts.get(node.id) > curOwned && cpuWanted > curOwned) {
                    target = Math.min(cap, curOwned + 1);
                }
            }
            targets[i] = target;
        }
        // 5b) 先按保底配额保留旧专属核（所有实例一视同仁，新实例也能拿到自己的保底）
        for (int i = 0; i < n; i++) {
            NodeStats node = nodes.get(i);
            List<Integer> keep = new ArrayList<>();
            for (Integer c : prevLists.get(i)) {
                if (keep.size() >= floors[i]) break;
                if (!ownedUsed[c]) {
                    keep.add(c);
                    ownedUsed[c] = true;
                }
            }
            newOwned.put(node.id, keep);
        }
        // 5c) 保底缺口从空闲池按拓扑顺序补；拥挤时旧实例超出保底的专属核会在这里被先收回来给新实例保底
        for (int i = 0; i < n; i++) {
            NodeStats node = nodes.get(i);
            List<Integer> list = newOwned.get(node.id);
            int floorQuota = floors[i];
            for (int k = 0; k < poolSize && list.size() < floorQuota; k++) {
                int cpu = order.get(k);
                if (ownedUsed[cpu]) continue;
                list.add(cpu);
                ownedUsed[cpu] = true;
            }
        }
        // 5d) 保底满足后，再按动态目标配额分配超额专属核：先保留自己上一轮的旧专属核，不够再从空闲池按拓扑顺序拿
        for (int i = 0; i < n; i++) {
            NodeStats node = nodes.get(i);
            List<Integer> list = newOwned.get(node.id);
            int target = targets[i];
            for (Integer c : prevLists.get(i)) {
                if (list.size() >= target) break;
                if (!ownedUsed[c]) {
                    list.add(c);
                    ownedUsed[c] = true;
                }
            }
            for (int k = 0; k < poolSize && list.size() < target; k++) {
                int cpu = order.get(k);
                if (ownedUsed[cpu]) continue;
                list.add(cpu);
                ownedUsed[cpu] = true;
            }
            out.owned.put(node.id, Collections.unmodifiableList(new ArrayList<>(list)));
        }

        // 5e) 实际核：先拿自己的专属核（分配数少于专属数时只取前 N 个，其余专属核空出来可以借给别人）；
        //     额外需要的核先从未归属空闲核里按拓扑顺序拿，不够再借其它实例当前空闲的专属核。
        Map<String, List<Integer>> assigned = new LinkedHashMap<>();
        boolean[] used = new boolean[total];
        for (NodeStats node : nodes) {
            int cnt = Math.min(out.counts.get(node.id), poolSize);
            List<Integer> list = new ArrayList<>();
            List<Integer> owned = newOwned.get(node.id);
            if (owned != null) {
                for (Integer c : owned) {
                    if (list.size() >= cnt) break;
                    if (!used[c]) {
                        list.add(c);
                        used[c] = true;
                    }
                }
            }
            assigned.put(node.id, list);
        }
        List<Integer> spareCpus = new ArrayList<>();
        for (int k = 0; k < poolSize; k++) {
            int cpu = order.get(k);
            if (!ownedUsed[cpu]) spareCpus.add(cpu);
        }
        for (int k = 0; k < poolSize; k++) {
            int cpu = order.get(k);
            if (ownedUsed[cpu] && !used[cpu]) spareCpus.add(cpu);
        }
        int sp = 0;
        for (NodeStats node : nodes) {
            int cnt = Math.min(out.counts.get(node.id), poolSize);
            List<Integer> list = assigned.get(node.id);
            while (list.size() < cnt && sp < spareCpus.size()) {
                int cpu = spareCpus.get(sp++);
                if (used[cpu]) continue;
                list.add(cpu);
                used[cpu] = true;
            }
            long mask = 0;
            for (int cpu : list) mask |= (1L << cpu);
            out.cores.put(node.id, Collections.unmodifiableList(list));
            out.masks.put(node.id, mask);
            out.counts.put(node.id, list.size());
        }
        return out;
    }
}
