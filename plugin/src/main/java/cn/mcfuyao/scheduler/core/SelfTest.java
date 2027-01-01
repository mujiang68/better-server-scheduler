package cn.mcfuyao.scheduler.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 无 MC 服务端也可运行的构建自测：算法、JNA 自身亲和性、显卡检测、JAR 多加载器元数据。 */
public final class SelfTest {
    private SelfTest() {}

    public static void main(String[] args) {
        boolean ok = true;
        try {
            System.out.println("== FuyaoServerScheduler " + SchedulerConfig.VERSION + " SelfTest ==");
            System.out.println("OS=" + PlatformInfo.osKey() + " (" + PlatformInfo.osDisplayName() + ", " + PlatformInfo.arch()
                    + ") logicalCores=" + PlatformInfo.logicalCores() + " java=" + PlatformInfo.javaVersion());

            // 1) 多加载器元数据（通用版不含 Forge 的 mods.toml，Forge 用单独的不含 JNA 的专版 JAR）
            for (String res : new String[]{"plugin.yml", "fabric.mod.json", "META-INF/neoforge.mods.toml", "config.yml"}) {
                boolean present = SelfTest.class.getClassLoader().getResource(res) != null;
                System.out.println("resource " + res + " = " + present);
                if (!present) ok = false;
            }
            System.out.println("resource META-INF/mods.toml (Forge 专版独立发布) = "
                    + (SelfTest.class.getClassLoader().getResource("META-INF/mods.toml") != null));

            // 2) 显式 max=8 的兼容用例：每实例保底 2 核，低 TPS 的实例拉满 8，另一个空闲实例保底 2 核，核心不重叠
            Map<String, String> capProps = new HashMap<>();
            capProps.put("max-cores-per-instance", "8");
            SchedulerConfig cfg = SchedulerConfig.fromProperties(capProps, "selftest");
            Map<String, Double> smooth = new HashMap<>();
            List<AllocationAlgorithm.NodeStats> nodes = new ArrayList<>();
            nodes.add(new AllocationAlgorithm.NodeStats("alpha", 20.0, 10.0, 0.2, 1));
            nodes.add(new AllocationAlgorithm.NodeStats("beta", 12.0, 20.0, 0.3, 1));
            AllocationAlgorithm.Allocation a = AllocationAlgorithm.compute(nodes, 12, 2, cfg, smooth);
            System.out.println("lag case: alpha=" + a.counts.get("alpha") + a.cores.get("alpha")
                    + " beta=" + a.counts.get("beta") + a.cores.get("beta")
                    + " pool=" + a.mcPoolSize + " masks=" + AffinityController.hex(a.masks.get("alpha"))
                    + "/" + AffinityController.hex(a.masks.get("beta")));
            ok &= expect(a.mcPoolSize == 10, "mc pool = total-reserved");
            ok &= expect(a.counts.get("alpha") == 2, "idle alpha keeps min 2 cores");
            ok &= expect(a.counts.get("beta") == 8, "lagging beta gets 8 cores");
            ok &= expect((a.masks.get("alpha") & a.masks.get("beta")) == 0L, "masks do not overlap");
            ok &= expect(a.cores.get("beta").size() == 8 && a.cores.get("beta").get(0) == 2, "beta gets contiguous cores 2..9");

            // 2b) 默认值：min=2、平时 max=8、跑图 max=自动(0)；lagging 实例平时最多吃 8 核
            Map<String, String> autoProps = new HashMap<>();
            SchedulerConfig autoCfg = SchedulerConfig.fromProperties(autoProps, "selftest");
            smooth.clear();
            nodes.clear();
            nodes.add(new AllocationAlgorithm.NodeStats("alpha", 20.0, 10.0, 0.2, 1));
            nodes.add(new AllocationAlgorithm.NodeStats("beta", 12.0, 20.0, 0.3, 1));
            AllocationAlgorithm.Allocation au = AllocationAlgorithm.compute(nodes, 12, 2, autoCfg, smooth);
            System.out.println("default-minmax case: alpha=" + au.counts.get("alpha") + " beta=" + au.counts.get("beta")
                    + " masks=" + AffinityController.hex(au.masks.get("alpha")) + "/" + AffinityController.hex(au.masks.get("beta")));
            ok &= expect(autoCfg.minCoresPerInstance == 2, "default min is 2");
            ok &= expect(autoCfg.maxCoresPerInstance == 8, "default normal max is 8");
            ok &= expect(autoCfg.pregenMaxCoresPerInstance == 0, "default pregen max is auto(0)");
            ok &= expect(au.counts.get("alpha") == 2, "default idle alpha keeps min 2 cores");
            ok &= expect(au.counts.get("beta") == 8, "default lagging beta gets normal max 8 cores");
            ok &= expect((au.masks.get("alpha") & au.masks.get("beta")) == 0L, "default masks do not overlap");

            // 2c) CPU 拓扑识别（Linux 读 sysfs；其它平台应标记未识别并退化为顺序）
            CpuTopology topo = CpuTopology.detect(PlatformInfo.os(), PlatformInfo.logicalCores());
            java.util.List<Integer> order = topo.orderedPoolCpus(Math.max(1, Math.min(16, PlatformInfo.logicalCores())));
            System.out.println("topology: detected=" + topo.detected + " physical=" + topo.physicalCores
                    + " smt=" + topo.smt + " order=" + order + " detail=" + topo.detail);
            ok &= expect(order.size() == Math.max(1, Math.min(16, PlatformInfo.logicalCores())), "topology order size matches pool");

            // 3) 两个健康实例按 CPU 需求分配，总和不超池，核心不重叠
            smooth.clear();
            nodes.clear();
            nodes.add(new AllocationAlgorithm.NodeStats("a", 20.0, 10.0, 2.0, 1));
            nodes.add(new AllocationAlgorithm.NodeStats("b", 20.0, 10.0, 3.0, 1));
            AllocationAlgorithm.Allocation h = AllocationAlgorithm.compute(nodes, 12, 2, cfg, smooth);
            int sum = h.counts.get("a") + h.counts.get("b");
            System.out.println("healthy case: a=" + h.counts.get("a") + h.cores.get("a")
                    + " b=" + h.counts.get("b") + h.cores.get("b") + " sum=" + sum);
            ok &= expect(sum <= 10, "sum <= mc pool");
            ok &= expect(h.counts.get("a") >= 3 && h.counts.get("b") >= 5, "cpu demand respected");
            ok &= expect((h.masks.get("a") & h.masks.get("b")) == 0L, "healthy masks do not overlap");
            ok &= expect(h.counts.get("a") <= 8 && h.counts.get("b") <= 8, "per-instance max respected");

            // 4) 单实例空闲不硬塞
            smooth.clear();
            nodes.clear();
            nodes.add(new AllocationAlgorithm.NodeStats("idle", 20.0, 10.0, 0.1, 0));
            AllocationAlgorithm.Allocation s = AllocationAlgorithm.compute(nodes, 8, 2, cfg, smooth);
            System.out.println("single idle: count=" + s.counts.get("idle") + " cores=" + s.cores.get("idle"));
            ok &= expect(s.counts.get("idle") == 2, "single idle instance gets min 2 cores");

            // 4b) 缩核迟滞：分配了 4 核但每核利用率很低时，默认 60 秒内保持 4 核不抖动；满 60 秒后才缩回最低 2 核
            smooth.clear();
            Map<String, Long> lowSince = new HashMap<>();
            nodes.clear();
            nodes.add(new AllocationAlgorithm.NodeStats("steady", 20.0, 10.0, 0.2, 4));
            AllocationAlgorithm.Allocation hs1 = AllocationAlgorithm.compute(nodes, 12, 2, cfg, smooth, null, lowSince, 1000L);
            System.out.println("hysteresis hold: count=" + hs1.counts.get("steady") + " desired=" + hs1.desired.get("steady")
                    + " reason=" + hs1.reasons.get("steady"));
            ok &= expect(hs1.counts.get("steady") == 4, "low-util instance holds current cores during delay");
            AllocationAlgorithm.Allocation hs2 = AllocationAlgorithm.compute(nodes, 12, 2, cfg, smooth, null, lowSince, 62_000L);
            System.out.println("hysteresis shrink: count=" + hs2.counts.get("steady") + " desired=" + hs2.desired.get("steady")
                    + " reason=" + hs2.reasons.get("steady"));
            ok &= expect(hs2.counts.get("steady") == 2, "low-util instance shrinks to min 2 after delay");

            // 4c) EWMA 不能因 prev 很小就重置：prev=0.1、sample=18 时平滑值应远小于 18
            smooth.clear();
            smooth.put("spike", 0.1);
            nodes.clear();
            nodes.add(new AllocationAlgorithm.NodeStats("spike", 20.0, 10.0, 18.0, 1));
            AllocationAlgorithm.Allocation sp = AllocationAlgorithm.compute(nodes, 12, 2, cfg, smooth, null, new HashMap<>(), 1000L);
            System.out.println("ewma spike: smoothed=" + sp.smoothed.get("spike") + " (raw 18.0)");
            ok &= expect(sp.smoothed.get("spike") < 10.0, "EWMA does not reset to raw spike");

            // 4d) 跑图/新区块生成：即使当前 CPU 很低也立刻放开到跑图上限（默认按 MC 池，可超过平时 8 核）
            smooth.clear();
            nodes.clear();
            nodes.add(new AllocationAlgorithm.NodeStats("mapgen", 20.0, 10.0, 0.1, 2, true));
            nodes.add(new AllocationAlgorithm.NodeStats("normal", 20.0, 10.0, 0.1, 2, false));
            AllocationAlgorithm.Allocation pg = AllocationAlgorithm.compute(nodes, 20, 4, cfg, smooth, null, new HashMap<>(), 1000L);
            System.out.println("pregen case: mapgen=" + pg.counts.get("mapgen") + " cores=" + pg.cores.get("mapgen")
                    + " reason=" + pg.reasons.get("mapgen") + " normal=" + pg.counts.get("normal"));
            ok &= expect(autoCfg.pregenBoostEnabled && autoCfg.pregenChunkRateThreshold == 1.5 && autoCfg.pregenHoldSeconds == 15,
                    "pregen defaults enabled/1.5/15");
            ok &= expect(pg.counts.get("mapgen") == 14 && pg.counts.get("mapgen") > 8,
                    "pregen instance exceeds normal 8-core cap up to MC pool minus other mins (14)");
            ok &= expect(pg.counts.get("normal") == 2, "normal idle instance keeps min 2 cores during pregen");
            ok &= expect(pg.reasons.get("mapgen").contains("跑图"), "pregen reason shown");
            ok &= expect((pg.masks.get("mapgen") & pg.masks.get("normal")) == 0L, "pregen masks do not overlap");

            // 4e) 平时（非跑图）即使 CPU 很高也最多 8 逻辑核
            smooth.clear();
            nodes.clear();
            nodes.add(new AllocationAlgorithm.NodeStats("busy", 20.0, 10.0, 20.0, 2, false));
            AllocationAlgorithm.Allocation cap = AllocationAlgorithm.compute(nodes, 20, 4, cfg, smooth, null, new HashMap<>(), 1000L);
            System.out.println("normal cap case: busy=" + cap.counts.get("busy") + " reason=" + cap.reasons.get("busy"));
            ok &= expect(cap.counts.get("busy") == 8, "normal play capped at 8 logical cores");

            // 4f) 专属核：稳定归属，某实例扩核/新实例加入都不挤走其它实例原有的专属核
            smooth.clear();
            nodes.clear();
            nodes.add(new AllocationAlgorithm.NodeStats("s1", 20.0, 10.0, 0.1, 0));
            nodes.add(new AllocationAlgorithm.NodeStats("s2", 20.0, 10.0, 0.1, 0));
            nodes.add(new AllocationAlgorithm.NodeStats("s3", 20.0, 10.0, 0.1, 0));
            AllocationAlgorithm.Allocation d1 = AllocationAlgorithm.compute(nodes, 20, 4, autoCfg, smooth, null, new HashMap<>(), 1000L);
            System.out.println("dedicated init: s1=" + d1.owned.get("s1") + " s2=" + d1.owned.get("s2") + " s3=" + d1.owned.get("s3"));
            ok &= expect(d1.owned.get("s1").equals(java.util.Arrays.asList(0, 1))
                    && d1.owned.get("s2").equals(java.util.Arrays.asList(2, 3))
                    && d1.owned.get("s3").equals(java.util.Arrays.asList(4, 5)), "initial dedicated cores contiguous per instance");
            smooth.clear();
            nodes.clear();
            nodes.add(new AllocationAlgorithm.NodeStats("s1", 20.0, 10.0, 0.1, 2));
            nodes.add(new AllocationAlgorithm.NodeStats("s2", 20.0, 10.0, 0.1, 2, true));
            nodes.add(new AllocationAlgorithm.NodeStats("s3", 20.0, 10.0, 0.1, 2));
            AllocationAlgorithm.Allocation d2 = AllocationAlgorithm.compute(nodes, 20, 4, autoCfg, smooth, null, new HashMap<>(), 2000L, d1.owned);
            System.out.println("dedicated grow: s1=" + d2.cores.get("s1") + " s2=" + d2.cores.get("s2") + " s3=" + d2.cores.get("s3"));
            ok &= expect(d2.cores.get("s1").equals(d1.cores.get("s1")), "s1 keeps dedicated cores when s2 grows");
            ok &= expect(d2.cores.get("s3").equals(d1.cores.get("s3")), "s3 keeps dedicated cores when s2 grows");
            ok &= expect(d2.cores.get("s2").containsAll(java.util.Arrays.asList(2, 3)) && d2.counts.get("s2") == 12,
                    "growing s2 keeps its own dedicated cores and borrows free ones");
            ok &= expect((d2.masks.get("s1") & d2.masks.get("s2")) == 0L
                    && (d2.masks.get("s2") & d2.masks.get("s3")) == 0L
                    && (d2.masks.get("s1") & d2.masks.get("s3")) == 0L, "grown dedicated masks stay disjoint");
            smooth.clear();
            nodes.add(new AllocationAlgorithm.NodeStats("s4", 20.0, 10.0, 0.1, 0));
            AllocationAlgorithm.Allocation d3 = AllocationAlgorithm.compute(nodes, 20, 4, autoCfg, smooth, null, new HashMap<>(), 3000L, d2.owned);
            System.out.println("dedicated join: s4=" + d3.owned.get("s4") + " s1=" + d3.cores.get("s1")
                    + " s2=" + d3.cores.get("s2") + " s3=" + d3.cores.get("s3"));
            ok &= expect(d3.owned.get("s1").equals(d1.owned.get("s1"))
                    && d3.owned.get("s2").equals(d1.owned.get("s2"))
                    && d3.owned.get("s3").equals(d1.owned.get("s3")), "existing dedicated ownership unchanged when new instance joins");
            ok &= expect(d3.owned.get("s4").equals(java.util.Arrays.asList(6, 7)),
                    "new instance gets free dedicated cores without stealing others");

            // 4g) 少核机器：空闲邻居把超出 1 核的部分借给跑图实例，专属归属仍保留
            smooth.clear();
            nodes.clear();
            nodes.add(new AllocationAlgorithm.NodeStats("heavy", 20.0, 10.0, 0.1, 2, true));
            nodes.add(new AllocationAlgorithm.NodeStats("idle1", 20.0, 10.0, 0.1, 2, false));
            nodes.add(new AllocationAlgorithm.NodeStats("idle2", 20.0, 10.0, 0.1, 2, false));
            AllocationAlgorithm.Allocation sm = AllocationAlgorithm.compute(nodes, 12, 4, autoCfg, smooth, null, new HashMap<>(), 1000L);
            System.out.println("small machine borrow: heavy=" + sm.counts.get("heavy") + sm.cores.get("heavy")
                    + " idle1=" + sm.counts.get("idle1") + " idle2=" + sm.counts.get("idle2"));
            ok &= expect(sm.counts.get("heavy") == 6 && sm.counts.get("idle1") == 1 && sm.counts.get("idle2") == 1,
                    "small machine: idle neighbors lend down to 1 core so heavy gets 6/8");
            ok &= expect(sm.owned.get("idle1").equals(java.util.Arrays.asList(2, 3))
                    && sm.owned.get("idle2").equals(java.util.Arrays.asList(4, 5)),
                    "lenders keep dedicated ownership for later reclaim");
            ok &= expect((sm.masks.get("heavy") & sm.masks.get("idle1")) == 0L
                    && (sm.masks.get("heavy") & sm.masks.get("idle2")) == 0L
                    && (sm.masks.get("idle1") & sm.masks.get("idle2")) == 0L, "small-machine masks do not overlap");

            // 4h) 动态专属配额：普通高负载实例每轮最多 +1 个专属核；空闲实例专属不变；持续低负载后才缩回
            smooth.clear();
            nodes.clear();
            nodes.add(new AllocationAlgorithm.NodeStats("grow", 20.0, 10.0, 4.0, 2, false));
            nodes.add(new AllocationAlgorithm.NodeStats("idle", 20.0, 10.0, 0.1, 2, false));
            AllocationAlgorithm.Allocation g1 = AllocationAlgorithm.compute(nodes, 20, 4, autoCfg, smooth, null, new HashMap<>(), 1000L);
            AllocationAlgorithm.Allocation g2 = AllocationAlgorithm.compute(nodes, 20, 4, autoCfg, smooth, null, new HashMap<>(), 5000L, g1.owned);
            System.out.println("dynamic grow: g1=" + g1.owned.get("grow") + " g2=" + g2.owned.get("grow")
                    + " idle=" + g2.owned.get("idle") + " growCores=" + g2.cores.get("grow"));
            ok &= expect(g1.owned.get("grow").size() == 2 && g1.counts.get("grow") == 6,
                    "first round: busy normal instance starts with min dedicated 2 and uses 6");
            ok &= expect(g2.owned.get("grow").size() == 3 && g2.owned.get("grow").containsAll(java.util.Arrays.asList(0, 1)),
                    "dynamic dedicated ownership grows +1 per round for sustained busy normal instance");
            ok &= expect(g2.owned.get("idle").equals(java.util.Arrays.asList(2, 3)),
                    "idle instance dedicated ownership unchanged during other instance growth");

            // 4i) 跑图只临时借核，不把借来的核永久变成专属
            smooth.clear();
            nodes.clear();
            nodes.add(new AllocationAlgorithm.NodeStats("pgrow", 20.0, 10.0, 4.0, 2, true));
            AllocationAlgorithm.Allocation pg1 = AllocationAlgorithm.compute(nodes, 20, 4, autoCfg, smooth, null, new HashMap<>(), 1000L);
            AllocationAlgorithm.Allocation pg2 = AllocationAlgorithm.compute(nodes, 20, 4, autoCfg, smooth, null, new HashMap<>(), 5000L, pg1.owned);
            System.out.println("pregen no-permanent-grow: owned=" + pg2.owned.get("pgrow") + " count=" + pg2.counts.get("pgrow"));
            ok &= expect(pg2.owned.get("pgrow").size() == 2 && pg2.counts.get("pgrow") > 8,
                    "pregen borrows many cores but dedicated ownership stays at 2");

            // 4j) 持续低负载（达到缩核迟滞）后，多占的专属核释放回空闲池
            smooth.clear();
            nodes.clear();
            nodes.add(new AllocationAlgorithm.NodeStats("idlebig", 20.0, 10.0, 0.1, 4, false));
            Map<String, List<Integer>> prevIdle = new HashMap<>();
            prevIdle.put("idlebig", java.util.Arrays.asList(0, 1, 2, 3));
            Map<String, Long> lowSinceIdle = new HashMap<>();
            lowSinceIdle.put("idlebig", 1000L);
            AllocationAlgorithm.Allocation sh = AllocationAlgorithm.compute(nodes, 20, 4, autoCfg, smooth, null, lowSinceIdle, 70_000L, prevIdle);
            System.out.println("dynamic shrink: owned=" + sh.owned.get("idlebig") + " cores=" + sh.cores.get("idlebig") + " count=" + sh.counts.get("idlebig"));
            ok &= expect(sh.owned.get("idlebig").equals(java.util.Arrays.asList(0, 1)) && sh.counts.get("idlebig") == 2,
                    "sustained idle releases extra dedicated cores back to pool");

            // 4k) 6 逻辑核（无超线程）开 5 个服：动态预留从 2 降到 1，MC 池 5 核，每服至少 1 核不饿死
            smooth.clear();
            nodes.clear();
            for (int i = 0; i < 5; i++) nodes.add(new AllocationAlgorithm.NodeStats("c" + i, 20.0, 10.0, 0.1, 0));
            AllocationAlgorithm.Allocation tiny = AllocationAlgorithm.compute(nodes, 6, 2, autoCfg, smooth, null, new HashMap<>(), 1000L);
            System.out.println("6 logical / 5 servers: reserved=" + tiny.reservedLogical + " pool=" + tiny.mcPoolSize
                    + " cores=" + tiny.cores.values());
            ok &= expect(tiny.reservedLogical == 1 && tiny.mcPoolSize == 5, "dynamic reserve shrinks so pool >= active instances");
            ok &= expect(tiny.counts.values().stream().allMatch(v -> v == 1), "6 logical / 5 servers: every instance gets at least 1 core");
            ok &= expect((tiny.masks.get("c0") & tiny.masks.get("c1")) == 0L
                    && (tiny.masks.get("c1") & tiny.masks.get("c2")) == 0L
                    && (tiny.masks.get("c2") & tiny.masks.get("c3")) == 0L
                    && (tiny.masks.get("c3") & tiny.masks.get("c4")) == 0L, "tiny machine cores are distinct");

            // 4l) 6 物理核开超线程=12 逻辑核、开 5 个服：每服 2 核刚好占满，紧张的机器上跑图服可向空闲邻居借核
            smooth.clear();
            nodes.clear();
            nodes.add(new AllocationAlgorithm.NodeStats("heavy", 20.0, 10.0, 0.1, 2, true));
            for (int i = 1; i <= 4; i++) nodes.add(new AllocationAlgorithm.NodeStats("n" + i, 20.0, 10.0, 0.1, 2, false));
            AllocationAlgorithm.Allocation ht = AllocationAlgorithm.compute(nodes, 12, 2, autoCfg, smooth, null, new HashMap<>(), 1000L);
            int htSum = 0;
            for (int v : ht.counts.values()) htSum += v;
            System.out.println("12 logical / 5 servers: heavy=" + ht.counts.get("heavy") + ht.cores.get("heavy")
                    + " donors=" + java.util.Arrays.asList(ht.counts.get("n1"), ht.counts.get("n2"), ht.counts.get("n3"), ht.counts.get("n4")));
            ok &= expect(ht.counts.get("heavy") == 6, "12 logical / 5 servers: heavy borrows idle cores to reach 6");
            ok &= expect(ht.counts.get("n1") == 1 && ht.counts.get("n2") == 1 && ht.counts.get("n3") == 1 && ht.counts.get("n4") == 1,
                    "12 logical / 5 servers: idle neighbors lend down to 1 core each");
            ok &= expect(htSum == 10, "12 logical / 5 servers: all 10 pool cores are used without overlap");
            ok &= expect((ht.masks.get("heavy") & ht.masks.get("n1")) == 0L && (ht.masks.get("n1") & ht.masks.get("n2")) == 0L,
                    "12 logical / 5 servers: masks stay disjoint");

            // 4m) 新服加入拥挤池：先保证所有实例的保底配额，旧实例超额专属核让位，新服不会分到 0 核
            smooth.clear();
            nodes.clear();
            nodes.add(new AllocationAlgorithm.NodeStats("A", 20.0, 10.0, 0.1, 5));
            nodes.add(new AllocationAlgorithm.NodeStats("B", 20.0, 10.0, 0.1, 5));
            nodes.add(new AllocationAlgorithm.NodeStats("C", 20.0, 10.0, 0.1, 0));
            Map<String, List<Integer>> prevCrowd = new HashMap<>();
            prevCrowd.put("A", java.util.Arrays.asList(0, 1, 2, 3, 4));
            prevCrowd.put("B", java.util.Arrays.asList(5, 6, 7, 8, 9));
            AllocationAlgorithm.Allocation cj = AllocationAlgorithm.compute(nodes, 12, 2, autoCfg, smooth, null, new HashMap<>(), 1000L, prevCrowd);
            System.out.println("crowded join: A=" + cj.owned.get("A") + " B=" + cj.owned.get("B") + " C=" + cj.owned.get("C"));
            ok &= expect(cj.owned.get("C").size() == 2 && cj.cores.get("C").size() == 2,
                    "new instance in crowded pool still gets its full floor 2 cores");
            ok &= expect(cj.owned.get("A").size() >= 2 && cj.owned.get("B").size() >= 2
                    && (cj.masks.get("A") & cj.masks.get("B")) == 0L && (cj.masks.get("A") & cj.masks.get("C")) == 0L
                    && (cj.masks.get("B") & cj.masks.get("C")) == 0L, "crowded join squeezes surplus without overlap or starvation");

            // 4n) 极端兜底：实例数 7 > 逻辑核 6，每个实例仍有 1 个共享轮转核，不会出现 0 核实例
            smooth.clear();
            nodes.clear();
            for (int i = 0; i < 7; i++) nodes.add(new AllocationAlgorithm.NodeStats("x" + i, 20.0, 10.0, 0.1, 0));
            AllocationAlgorithm.Allocation ov = AllocationAlgorithm.compute(nodes, 6, 0, autoCfg, smooth, null, new HashMap<>(), 1000L);
            ok &= expect(ov.counts.values().stream().allMatch(v -> v == 1)
                    && ov.cores.values().stream().allMatch(l -> l.size() == 1), "7 instances > 6 logical cores: shared-core round robin gives each 1 core");
            ok &= expect(ov.cores.get("x0").equals(java.util.Collections.singletonList(0))
                    && ov.cores.get("x6").equals(java.util.Collections.singletonList(0)), "shared-core fallback reuses cores round-robin");

            // 5) 显卡检测
            GpuDetector.Result gpu = GpuDetector.detect(true);
            System.out.println("gpu: enabled=" + gpu.enabled + " available=" + gpu.available
                    + " adapters=" + gpu.adapters + " note=" + gpu.note);

            // 6) JNA 自身亲和性（不支持的平台/权限失败不判构建失败，但会打印）
            AffinityController affinity = new AffinityController(PlatformInfo.os(), PlatformInfo.logicalCores());
            System.out.println("affinity: supported=" + affinity.isSupported() + " detail=" + affinity.detail()
                    + " fullMask=" + affinity.fullMaskHex());
            if (affinity.isSupported()) {
                long testMask = PlatformInfo.logicalCores() >= 2 ? 3L : 1L;
                boolean applied = affinity.applyMask(testMask);
                System.out.println("affinity test apply " + AffinityController.hex(testMask) + " => " + applied);
                affinity.restore();
                System.out.println("affinity restored => " + affinity.fullMaskHex());
            }

            System.out.println(ok ? "RESULT: PASS" : "RESULT: FAIL");
        } catch (Throwable t) {
            t.printStackTrace();
            ok = false;
            System.out.println("RESULT: FAIL");
        }
        if (!ok) System.exit(1);
    }

    private static boolean expect(boolean cond, String what) {
        if (!cond) System.out.println("ASSERT FAILED: " + what);
        return cond;
    }
}