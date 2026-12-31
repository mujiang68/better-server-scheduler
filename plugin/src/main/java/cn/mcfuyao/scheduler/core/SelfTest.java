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

            // 2) 显式 max=8 的兼容用例：低 TPS 的实例拉满 8，另一个 CPU 很低的实例保持保底 1 核，核心不重叠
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
            ok &= expect(a.counts.get("alpha") == 1, "idle alpha keeps 1 core");
            ok &= expect(a.counts.get("beta") == 8, "lagging beta gets 8 cores");
            ok &= expect((a.masks.get("alpha") & a.masks.get("beta")) == 0L, "masks do not overlap");
            ok &= expect(a.cores.get("beta").size() == 8 && a.cores.get("beta").get(0) == 1, "beta gets contiguous cores 1..8");

            // 2b) 默认 max=0 自动：不设 8 核上限，lagging 实例吃满 MC 池剩余核（10-1=9）
            Map<String, String> autoProps = new HashMap<>();
            SchedulerConfig autoCfg = SchedulerConfig.fromProperties(autoProps, "selftest");
            smooth.clear();
            nodes.clear();
            nodes.add(new AllocationAlgorithm.NodeStats("alpha", 20.0, 10.0, 0.2, 1));
            nodes.add(new AllocationAlgorithm.NodeStats("beta", 12.0, 20.0, 0.3, 1));
            AllocationAlgorithm.Allocation au = AllocationAlgorithm.compute(nodes, 12, 2, autoCfg, smooth);
            System.out.println("auto-max case: alpha=" + au.counts.get("alpha") + " beta=" + au.counts.get("beta")
                    + " masks=" + AffinityController.hex(au.masks.get("alpha")) + "/" + AffinityController.hex(au.masks.get("beta")));
            ok &= expect(autoCfg.maxCoresPerInstance == 0, "default max is auto(0)");
            ok &= expect(au.counts.get("alpha") == 1, "auto-max idle alpha keeps 1 core");
            ok &= expect(au.counts.get("beta") == 9, "auto-max lagging beta gets pool-minus-min (9) cores");
            ok &= expect((au.masks.get("alpha") & au.masks.get("beta")) == 0L, "auto-max masks do not overlap");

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
            ok &= expect(s.counts.get("idle") == 1, "single idle instance gets 1 core only");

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
