package cn.mcfuyao.scheduler.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Reader;
import java.io.Writer;
import java.lang.management.ManagementFactory;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntSupplier;

/**
 * 跨平台服务端调度核心：
 * 1. 采集本服务端 TPS/MSPT/CPU/内存/在线人数，写入本机共享协调目录心跳；
 * 2. 通过文件锁选出一个协调者，按 TPS/MSPT/CPU 给同机各 MC 实例分配互不重叠的逻辑核；
 * 3. 每个实例只调整自己 JVM 的亲和性（Windows/Linux；macOS 降级为仅记录分配）；
 * 4. 可选的只读本机状态页 /api/state。
 * 不扫描/控制其它非 MC 进程，不修改系统电源计划。
 */
public final class ServerSchedulerCore {
    private static final String LOG_PREFIX = "[FuyaoServerScheduler] ";

    private final SchedulerConfig cfg;
    private final String platform;
    private final String instanceId;
    private final String safeId;
    private final IntSupplier playersSupplier;
    private final BooleanSupplier chunkyRunningSupplier;
    private final MetricsCore metrics;
    private final Consumer<String> infoLog;
    private final Consumer<String> warnLog;
    private final Path dataDir;
    private final Path heartbeatFile;
    private final Path assignmentFile;
    private final Path coordLockFile;
    private final AffinityController affinity;
    private final GpuDetector.Result gpu;
    private final CpuTopology topology;
    private final ScheduledExecutorService executor;
    private final Map<String, Double> smoothed = new HashMap<>();
    /** 每实例开始持续低负载的时间，用于缩核防抖。 */
    private final Map<String, Long> lowUtilSince = new HashMap<>();
    /** 每实例的专属核归属（协调者维护并落盘，重启/换协调者后继承，保证各服尽量固定跑自己的核）。 */
    private final Map<String, List<Integer>> coreOwnership = new LinkedHashMap<>();
    private String lastOwnershipSignature = "";
    private final long startedAtMs = System.currentTimeMillis();

    private volatile boolean running;
    private FileChannel lockChannel;
    private FileLock coordinatorLock;
    private long lastLockAttemptMs;
    private long lastRebalanceMs;
    private long lastStatusLogMs;
    private int lastAppliedGeneration;
    private String lastAllocSignature = "";
    private long lastAllocationLogMs;
    private long lastBindLogMs;
    private StatusHttpServer httpServer;
    private long lastHttpAttemptMs;
    private boolean warnedApplyFail;
    private boolean warnedUnsupportedAffinity;
    private boolean warnedTopology;
    private boolean warnedLockFail;
    private long lastTickErrorMs;

    private volatile double tps = 20.0;
    private volatile double mspt = 0.0;
    private volatile int players;
    private volatile double processCpuLoad;
    private volatile double processCpuCores;
    private volatile double systemCpuLoad;
    private volatile long memoryUsedMb;
    private volatile long memoryTotalMb;
    private volatile long heapUsedMb;
    private volatile long heapMaxMb;
    private volatile double gcPauseMsPerSec;
    private long lastGcTimeMs = -1L;
    private long lastGcSampleMs = -1L;
    private volatile String assignedCoresText = "";
    private volatile String assignedMaskHex = "0x0";
    private volatile int assignedCount;
    private volatile int desiredCount;
    private volatile String allocationReason = "";
    private volatile String currentAffinityHex = "";
    private long lastProcCpuNs = -1L;
    private long lastCpuSampleMs = -1L;

    // 跑图/新区块生成检测状态（Chunky 运行中 或 ChunkLoadEvent(isNewChunk) 速率达到阈值）
    private final AtomicLong chunkEvents = new AtomicLong();
    private long lastChunkCount;
    private long lastChunkSampleMs;
    private double newChunkRate;
    private double newChunkRateEwma;
    private long lastChunkActivityMs;
    private volatile boolean chunkyRunning;
    private volatile boolean pregenActive;
    private volatile String pregenSource = "off";

    public ServerSchedulerCore(SchedulerConfig cfg, String platform,
                               IntSupplier playersSupplier, MetricsCore.ExternalMetrics externalMetrics,
                               Consumer<String> infoLog, Consumer<String> warnLog) {
        this(cfg, platform, playersSupplier, externalMetrics, infoLog, warnLog, null);
    }

    public ServerSchedulerCore(SchedulerConfig cfg, String platform,
                               IntSupplier playersSupplier, MetricsCore.ExternalMetrics externalMetrics,
                               Consumer<String> infoLog, Consumer<String> warnLog,
                               BooleanSupplier chunkyRunningSupplier) {
        this.cfg = cfg;
        this.platform = platform == null ? "unknown" : platform;
        this.instanceId = cfg.instanceId;
        this.safeId = SchedulerConfig.safeFileName(instanceId);
        this.playersSupplier = playersSupplier == null ? () -> 0 : playersSupplier;
        this.chunkyRunningSupplier = chunkyRunningSupplier;
        this.infoLog = infoLog == null ? s -> {} : infoLog;
        this.warnLog = warnLog == null ? s -> {} : warnLog;
        this.metrics = new MetricsCore(externalMetrics);
        this.dataDir = Paths.get(cfg.coordinationDir).toAbsolutePath().normalize();
        this.heartbeatFile = dataDir.resolve("instance-" + safeId + ".properties");
        this.assignmentFile = dataDir.resolve("assign-" + safeId + ".properties");
        this.coordLockFile = dataDir.resolve("coordinator.lock");
        this.affinity = new AffinityController(PlatformInfo.os(), PlatformInfo.logicalCores());
        this.gpu = GpuDetector.detect(cfg.gpuEnabled);
        this.topology = CpuTopology.detect(PlatformInfo.os(), PlatformInfo.logicalCores());
        this.executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "FuyaoServerScheduler-" + safeId);
            t.setDaemon(true);
            return t;
        });
    }

    public SchedulerConfig config() { return cfg; }
    public String version() { return SchedulerConfig.VERSION; }
    public String instanceId() { return instanceId; }
    public boolean isRunning() { return running; }
    public MetricsCore metrics() { return metrics; }
    public void onTickStart() { metrics.onTickStart(); }
    public void onTickEnd() { metrics.onTickEnd(); }
    public void onTickEndOnly() { metrics.onTickEndOnly(); }

    /** 服务端加载到新生成的区块时由平台监听器调用；只做原子计数，开销可忽略。 */
    public void noteNewChunk() { chunkEvents.incrementAndGet(); }

    private void info(String msg) { infoLog.accept(LOG_PREFIX + msg); }
    private void warn(String msg) { warnLog.accept(LOG_PREFIX + "[WARN] " + msg); }

    public void start() {
        if (running) return;
        running = true;
        try {
            Files.createDirectories(dataDir);
        } catch (Throwable t) {
            warn("无法创建协调目录 " + dataDir + "：" + t.getMessage());
        }
        info("v" + SchedulerConfig.VERSION + " 启动：实例=" + instanceId + " 平台=" + platform + " 模式=" + cfg.mode);
        info("系统=" + PlatformInfo.osDisplayName() + " (" + PlatformInfo.arch() + ") 逻辑核=" + PlatformInfo.logicalCores()
                + " Java=" + PlatformInfo.javaVersion());
        info("CPU 拓扑：" + topology.detail + "；物理核=" + topology.physicalCores
                + " SMT=" + (topology.smt ? "是" : "否") + " 检测=" + (topology.detected ? "成功" : "未识别"));
        info("亲和性=" + (affinity.isSupported() ? affinity.detail() : "不支持/降级: " + affinity.detail())
                + "；协调目录=" + dataDir);
        if (!cfg.gpuEnabled) {
            info("显卡检测：配置已关闭");
        } else if (gpu.available) {
            info("显卡检测：检测到 " + String.join(" | ", gpu.adapters) + "；" + gpu.note);
        } else {
            info("显卡检测：" + gpu.note);
        }
        updateSelfMetrics();
        updatePregenState(System.currentTimeMillis());
        writeHeartbeat();
        executor.scheduleAtFixedRate(this::safeTick, 1L, 1L, TimeUnit.SECONDS);
    }

    public void stop() {
        if (!running) return;
        running = false;
        releaseCoordinatorIfHeld("停止");
        affinity.restore();
        executor.shutdownNow();
        info("已停止" + (affinity.wasApplied() ? "" : "（自身亲和性已恢复为全核）"));
    }

    private void safeTick() {
        try {
            tick();
        } catch (Throwable t) {
            long now = System.currentTimeMillis();
            if (now - lastTickErrorMs > 10_000) {
                lastTickErrorMs = now;
                warn("调度 tick 异常：" + t.getClass().getSimpleName() + " " + t.getMessage());
            }
        }
    }

    private void tick() {
        long now = System.currentTimeMillis();
        updateSelfMetrics();
        updatePregenState(now);
        writeHeartbeat();
        boolean isCoordinator = tryBecomeCoordinator(now);
        if (isCoordinator) {
            if (lastRebalanceMs == 0 || now - lastRebalanceMs >= cfg.rebalanceSeconds * 1000L) {
                rebalance(now);
                lastRebalanceMs = now;
            }
            ensureHttpServer(now);
        } else if (httpServer != null) {
            httpServer.stop();
            httpServer = null;
        }
        applyOwnAssignment();
        if (now - lastStatusLogMs >= 60_000L) {
            lastStatusLogMs = now;
            info("状态: TPS=" + String.format(Locale.ROOT, "%.2f", tps)
                    + " MSPT=" + String.format(Locale.ROOT, "%.1f", mspt)
                    + " 自身CPU=" + String.format(Locale.ROOT, "%.2f", processCpuCores) + "核"
                    + " 分配=" + (assignedCoresText.isEmpty() ? "待分配" : assignedCount + "核[" + assignedCoresText + "]")
                    + (pregenActive ? " 跑图=高核模式" : "")
                    + (coordinatorLock != null ? " 角色=协调者" : " 角色=成员"));
        }
    }

    private synchronized void updateSelfMetrics() {
        double[] tm = metrics.snapshot();
        tps = tm[0];
        mspt = tm[1];
        try {
            players = Math.max(0, playersSupplier.getAsInt());
        } catch (Throwable t) {
            players = 0;
        }
        double pcLoad = -1.0;
        double scLoad = -1.0;
        long procCpuNs = -1L;
        long totalBytes = -1L;
        long freeBytes = -1L;
        try {
            java.lang.management.OperatingSystemMXBean raw = ManagementFactory.getOperatingSystemMXBean();
            if (raw instanceof com.sun.management.OperatingSystemMXBean) {
                com.sun.management.OperatingSystemMXBean os = (com.sun.management.OperatingSystemMXBean) raw;
                try { pcLoad = os.getProcessCpuLoad(); } catch (Throwable ignored) {}
                try { scLoad = os.getCpuLoad(); } catch (Throwable ignored) {}
                try { procCpuNs = os.getProcessCpuTime(); } catch (Throwable ignored) {}
                try { totalBytes = os.getTotalMemorySize(); } catch (Throwable ignored) {}
                try { freeBytes = os.getFreeMemorySize(); } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {
        }
        long now = System.currentTimeMillis();
        double cores = -1.0;
        // 只使用进程 CPU 时间的差分（Linux 上/Java 25 实测 getProcessCpuLoad() 会偶发报出 12/18/36 核这类离奇尖峰）。
        if (procCpuNs >= 0 && lastProcCpuNs >= 0 && lastCpuSampleMs > 0 && now > lastCpuSampleMs) {
            double deltaSec = (now - lastCpuSampleMs) / 1000.0;
            long deltaNs = procCpuNs - lastProcCpuNs;
            if (deltaSec >= 0.25 && deltaNs >= 0) {
                cores = (deltaNs / 1_000_000_000.0) / deltaSec;
            }
        }
        if (procCpuNs >= 0) {
            lastProcCpuNs = procCpuNs;
            lastCpuSampleMs = now;
        }
        // 只有拿不到进程 CPU 时间（例如极端平台）才退回 getProcessCpuLoad
        if (cores < 0 && procCpuNs < 0 && pcLoad >= 0 && !Double.isNaN(pcLoad)) {
            cores = pcLoad * PlatformInfo.logicalCores();
        }
        if (cores < 0) cores = 0;
        if (cores > PlatformInfo.logicalCores()) cores = PlatformInfo.logicalCores();
        // 已经绑核时，进程的 CPU 物理上不可能长期超过已分配逻辑核；再兜底压掉异常单次尖峰
        if (affinity.wasApplied() && assignedCount > 0) {
            double cap = Math.min(PlatformInfo.logicalCores(), assignedCount + 0.25);
            if (cores > cap) cores = cap;
        }
        processCpuCores = cores;
        processCpuLoad = cores / Math.max(1, PlatformInfo.logicalCores());
        systemCpuLoad = (scLoad >= 0 && !Double.isNaN(scLoad)) ? Math.max(0, Math.min(1, scLoad)) : 0;
        if (totalBytes > 0) {
            memoryTotalMb = totalBytes / 1048576L;
            memoryUsedMb = freeBytes >= 0 ? Math.max(0, totalBytes - freeBytes) / 1048576L : 0;
        } else {
            Runtime rt = Runtime.getRuntime();
            long total = rt.totalMemory();
            long free = rt.freeMemory();
            memoryTotalMb = total / 1048576L;
            memoryUsedMb = Math.max(0, total - free) / 1048576L;
        }
        try {
            java.lang.management.MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
            heapUsedMb = Math.max(0, heap.getUsed()) / 1048576L;
            heapMaxMb = Math.max(0, heap.getMax()) / 1048576L;
            long gcTime = 0L;
            for (java.lang.management.GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
                long t = gc.getCollectionTime();
                if (t > 0) gcTime += t;
            }
            long sampleNow = System.currentTimeMillis();
            if (lastGcTimeMs >= 0 && lastGcSampleMs > 0 && sampleNow > lastGcSampleMs) {
                long deltaMs = Math.max(0L, gcTime - lastGcTimeMs);
                double seconds = (sampleNow - lastGcSampleMs) / 1000.0;
                if (seconds > 0.1) gcPauseMsPerSec = Math.max(0.0, Math.min(60000.0, deltaMs / seconds));
            }
            if (gcTime >= 0) lastGcTimeMs = gcTime;
            lastGcSampleMs = sampleNow;
        } catch (Throwable ignored) {
        }
    }

    /**
     * 判定当前实例是否正在“跑图/大量生成新区块”：
     * - Bukkit 平台通过反射询问 ChunkyAPI.isRunning(世界名)；
     * - 所有平台只要平台入口把 ChunkLoadEvent(isNewChunk) 计数喂给 noteNewChunk()，
     *   这里按每秒新区块速率判断（含短时保持，避免刚生成几块就来回切换）。
     */
    private synchronized void updatePregenState(long now) {
        long cnt = chunkEvents.get();
        if (lastChunkSampleMs <= 0) {
            lastChunkSampleMs = now;
            lastChunkCount = cnt;
        }
        double instRate = 0.0;
        long dtMs = now - lastChunkSampleMs;
        if (dtMs >= 200) {
            long delta = Math.max(0L, cnt - lastChunkCount);
            double dt = dtMs / 1000.0;
            if (dt > 0.05) instRate = delta / dt;
            newChunkRateEwma = newChunkRateEwma * 0.65 + instRate * 0.35;
            if (delta > 0) lastChunkActivityMs = now;
            lastChunkCount = cnt;
            lastChunkSampleMs = now;
        }
        newChunkRate = instRate;
        boolean chunky = false;
        try {
            chunky = chunkyRunningSupplier != null && chunkyRunningSupplier.getAsBoolean();
        } catch (Throwable ignored) {
        }
        chunkyRunning = chunky;
        if (chunky) lastChunkActivityMs = now;
        boolean rateHit = instRate >= cfg.pregenChunkRateThreshold
                || newChunkRateEwma >= cfg.pregenChunkRateThreshold;
        boolean hold = lastChunkActivityMs > 0
                && (now - lastChunkActivityMs) <= cfg.pregenHoldSeconds * 1000L;
        boolean active = cfg.pregenBoostEnabled && (chunky || rateHit || (pregenActive && hold));
        pregenSource = active ? (chunky ? "Chunky" : "新区块生成") : "off";
        if (active != pregenActive) {
            pregenActive = active;
            if (active) {
                info("检测到跑图/新区块生成（" + pregenSource + "，速率 "
                        + String.format(Locale.ROOT, "%.2f", newChunkRate) + " 区块/秒）：切换高核模式");
            } else {
                info("跑图/新区块生成结束：恢复普通按需分配");
            }
        }
    }

    private String bottleneck() {
        if (pregenActive) return "跑图/新区块生成中（高核模式）";
        boolean lag = tps < cfg.lagTpsThreshold || mspt > cfg.lagMsptThreshold;
        double cpuPerCore = assignedCount > 0 ? processCpuCores / assignedCount : 0;
        if (lag) {
            if (gcPauseMsPerSec >= 50.0) {
                return String.format(Locale.ROOT, "GC/内存压力（GC %.0fms/s，堆 %d/%dMB）", gcPauseMsPerSec, heapUsedMb, heapMaxMb);
            }
            if (assignedCount > 0 && cpuPerCore >= 0.85) {
                return String.format(Locale.ROOT, "CPU 饱和（已占 %.0f%% 分配核）", Math.min(100.0, cpuPerCore * 100.0));
            }
            return "单线程/插件/IO 或尚未吃满已分配核";
        }
        if (desiredCount > assignedCount) {
            return "健康，等待协调者补核";
        }
        return "正常";
    }

    private void writeHeartbeat() {
        Properties p = new Properties();
        p.setProperty("version", SchedulerConfig.VERSION);
        p.setProperty("instanceId", instanceId);
        p.setProperty("platform", platform);
        p.setProperty("mode", cfg.mode);
        p.setProperty("pid", String.valueOf(ProcessHandle.current().pid()));
        p.setProperty("os", PlatformInfo.osKey());
        p.setProperty("osName", PlatformInfo.osDisplayName());
        p.setProperty("arch", PlatformInfo.arch());
        p.setProperty("javaVersion", PlatformInfo.javaVersion());
        p.setProperty("logicalCores", String.valueOf(PlatformInfo.logicalCores()));
        p.setProperty("tps", format(tps, 3));
        p.setProperty("mspt", format(mspt, 3));
        p.setProperty("players", String.valueOf(players));
        p.setProperty("cpuCores", format(processCpuCores, 3));
        p.setProperty("processCpuLoad", format(processCpuLoad, 4));
        p.setProperty("systemCpuLoad", format(systemCpuLoad, 4));
        p.setProperty("memoryUsedMb", String.valueOf(memoryUsedMb));
        p.setProperty("memoryTotalMb", String.valueOf(memoryTotalMb));
        p.setProperty("assignedCores", assignedCoresText);
        p.setProperty("assignedMaskHex", assignedMaskHex);
        p.setProperty("assignedCount", String.valueOf(assignedCount));
        p.setProperty("desiredCount", String.valueOf(desiredCount));
        p.setProperty("reason", allocationReason == null ? "" : allocationReason);
        p.setProperty("currentAffinityHex", currentAffinityHex == null ? "" : currentAffinityHex);
        p.setProperty("affinitySupported", String.valueOf(affinity.isSupported()));
        p.setProperty("gpuAvailable", String.valueOf(gpu.available));
        p.setProperty("gpuAdapters", String.join(" | ", gpu.adapters));
        p.setProperty("gpuComputeSupported", "false");
        p.setProperty("topologyDetected", String.valueOf(topology.detected));
        p.setProperty("physicalCores", String.valueOf(topology.physicalCores));
        p.setProperty("smtEnabled", String.valueOf(topology.smt));
        p.setProperty("heapUsedMb", String.valueOf(heapUsedMb));
        p.setProperty("heapMaxMb", String.valueOf(heapMaxMb));
        p.setProperty("gcPauseMsPerSec", format(gcPauseMsPerSec, 2));
        p.setProperty("bottleneck", bottleneck());
        p.setProperty("pregenActive", String.valueOf(pregenActive));
        p.setProperty("pregenSource", pregenSource == null ? "off" : pregenSource);
        p.setProperty("chunkyRunning", String.valueOf(chunkyRunning));
        p.setProperty("newChunkRate", format(newChunkRate, 3));
        p.setProperty("newChunkRateEwma", format(newChunkRateEwma, 3));
        p.setProperty("coordinator", String.valueOf(coordinatorLock != null));
        p.setProperty("updatedAt", String.valueOf(System.currentTimeMillis()));
        writePropertiesAtomic(heartbeatFile, p);
    }

    private boolean tryBecomeCoordinator(long now) {
        if (coordinatorLock != null && coordinatorLock.isValid()) return true;
        if (now - lastLockAttemptMs < 1500L) return false;
        lastLockAttemptMs = now;
        try {
            Files.createDirectories(dataDir);
            if (lockChannel == null || !lockChannel.isOpen()) {
                lockChannel = FileChannel.open(coordLockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            }
            FileLock lock = lockChannel.tryLock();
            if (lock != null) {
                coordinatorLock = lock;
                lastRebalanceMs = 0;
                lastAllocSignature = "";
                loadCoreOwnership();
                info("成为本机协调者（协调目录：" + dataDir + "）");
                return true;
            }
        } catch (OverlappingFileLockException ignored) {
        } catch (Throwable t) {
            if (!warnedLockFail) {
                warnedLockFail = true;
                warn("协调锁不可用（继续尝试）：" + t.getMessage());
            }
        }
        return false;
    }

    private void releaseCoordinatorIfHeld(String reason) {
        if (httpServer != null) {
            httpServer.stop();
            httpServer = null;
        }
        if (coordinatorLock != null) {
            try { coordinatorLock.release(); } catch (Throwable ignored) {}
            coordinatorLock = null;
            info("释放协调者锁（" + reason + "）");
        }
        if (lockChannel != null) {
            try { lockChannel.close(); } catch (Throwable ignored) {}
            lockChannel = null;
        }
    }

    private void rebalance(long now) {
        List<NodeSnapshot> active = readActiveHeartbeats(now);
        if (active.isEmpty()) return;
        int total = PlatformInfo.logicalCores();
        for (NodeSnapshot n : active) total = Math.max(total, n.logicalCores);
        total = Math.max(1, Math.min(64, total));

        List<AllocationAlgorithm.NodeStats> raw = new ArrayList<>();
        for (NodeSnapshot n : active) {
            raw.add(new AllocationAlgorithm.NodeStats(n.id, n.tps, n.mspt, n.cpuCores, n.assignedCount, n.pregenActive));
        }
        // 动态预留：小机器/实例多时不能把 MC 池挤到比活跃实例还少，至少每个实例留 1 个逻辑核
        int activeCount = active.size();
        int maxReserved = Math.max(0, total - Math.max(1, Math.min(activeCount, total)));
        int cfgReserved = Math.max(0, Math.min(total - 1, cfg.reservedLogicalCores));
        int effReserved = Math.min(cfgReserved, maxReserved);
        int poolForOrder = Math.max(1, total - effReserved);
        List<Integer> poolOrder = topology.orderedPoolCpus(poolForOrder);
        AllocationAlgorithm.Allocation alloc = AllocationAlgorithm.compute(raw, total, cfg.reservedLogicalCores, cfg, smoothed, poolOrder, lowUtilSince, now, coreOwnership);
        // 更新专属核归属（只保留当前活跃实例；退出的实例其专属核自动回收到空闲池）
        coreOwnership.clear();
        for (NodeSnapshot n : active) {
            List<Integer> owned = alloc.owned.get(n.id);
            coreOwnership.put(n.id, owned == null ? new ArrayList<>() : new ArrayList<>(owned));
        }
        saveCoreOwnership(now);

        long gen = Math.max(now, lastAppliedGeneration + 1);
        StringBuilder sig = new StringBuilder();
        for (NodeSnapshot n : active) {
            List<Integer> cpus = alloc.cores.getOrDefault(n.id, Collections.emptyList());
            int count = alloc.counts.getOrDefault(n.id, 0);
            long mask = alloc.masks.getOrDefault(n.id, 0L);
            Properties p = new Properties();
            p.setProperty("instanceId", n.id);
            p.setProperty("generation", String.valueOf(gen));
            p.setProperty("updatedAt", String.valueOf(now));
            p.setProperty("totalLogical", String.valueOf(alloc.totalLogical));
            p.setProperty("reservedLogical", String.valueOf(alloc.reservedLogical));
            p.setProperty("mcPoolSize", String.valueOf(alloc.mcPoolSize));
            p.setProperty("cores", joinInts(cpus));
            List<Integer> ownedCpus = alloc.owned.getOrDefault(n.id, Collections.emptyList());
            p.setProperty("ownedCores", joinInts(ownedCpus));
            p.setProperty("ownedCount", String.valueOf(ownedCpus.size()));
            p.setProperty("maskHex", AffinityController.hex(mask));
            p.setProperty("coreCount", String.valueOf(count));
            p.setProperty("desiredCount", String.valueOf(alloc.desired.getOrDefault(n.id, 0)));
            p.setProperty("reason", alloc.reasons.getOrDefault(n.id, ""));
            writePropertiesAtomic(assignmentFile(n.id), p);
            sig.append(n.id).append('x').append(count).append('[').append(joinInts(cpus)).append("] ");
        }
        String s = sig.toString().trim();
        if (!s.equals(lastAllocSignature)) {
            lastAllocSignature = s;
            if (now - lastAllocationLogMs >= 30_000L) {
                lastAllocationLogMs = now;
                info("协调分配: " + s + "（MC池 " + alloc.mcPoolSize + "/" + alloc.totalLogical
                        + " 逻辑核，为系统/非MC预留 " + alloc.reservedLogical + " 逻辑核）");
            }
        }
    }

    private void applyOwnAssignment() {
        Properties p = readProperties(assignmentFile);
        if (p == null) return;
        int gen = parseInt(p.getProperty("generation"), 0);
        String cores = p.getProperty("cores", "");
        String maskHex = p.getProperty("maskHex", "0x0");
        int count = parseInt(p.getProperty("coreCount"), 0);
        int desired = parseInt(p.getProperty("desiredCount"), count);
        String reason = p.getProperty("reason", "");
        if (gen == lastAppliedGeneration && cores.equals(assignedCoresText)
                && count == assignedCount && maskHex.equals(assignedMaskHex)) {
            return;
        }
        lastAppliedGeneration = gen;
        assignedCoresText = cores;
        assignedMaskHex = maskHex;
        assignedCount = count;
        desiredCount = desired;
        allocationReason = reason;

        if (cfg.mode.equals("paused")) {
            if (affinity.wasApplied()) affinity.restore();
            currentAffinityHex = AffinityController.hex(affinity.fullMask());
            return;
        }
        if (!cfg.affinityEnabled) {
            currentAffinityHex = "disabled";
            return;
        }
        if (cfg.requireTopology && !topology.detected) {
            if (affinity.wasApplied()) affinity.restore();
            currentAffinityHex = "topology-unknown";
            if (!warnedTopology) {
                warnedTopology = true;
                warn("CPU 物理核/SMT 拓扑未识别（" + topology.detail + "），为防多线程核心被错误绑核已跳过硬绑核；"
                        + "若确认不是多线程核心可设 require-topology=false");
            }
            return;
        }
        if (!affinity.isSupported()) {
            currentAffinityHex = "unsupported";
            if (!warnedUnsupportedAffinity) {
                warnedUnsupportedAffinity = true;
                info("当前平台不支持硬性绑核：" + affinity.detail() + "；仅记录调度分配结果");
            }
            return;
        }
        if (!cfg.mode.equals("enforce")) {
            return; // observe：只记录，不真正改亲和性
        }
        long mask = parseHex(maskHex);
        if (mask == 0 || count <= 0) return;
        long already = affinity.wasApplied() ? affinity.appliedMask() : 0L;
        if (already == mask) {
            currentAffinityHex = maskHex;
            return;
        }
        boolean ok = affinity.applyMask(mask);
        if (ok) {
            warnedApplyFail = false;
            currentAffinityHex = maskHex;
            if (System.currentTimeMillis() - lastBindLogMs >= 30_000L) {
                lastBindLogMs = System.currentTimeMillis();
                info("绑核: " + instanceId + " -> " + count + " 逻辑核 [" + cores + "] (" + maskHex + ")");
            }
        } else if (!warnedApplyFail) {
            warnedApplyFail = true;
            warn("设置自身进程亲和性失败（可能无权限或平台限制），继续运行");
        }
    }

    private void ensureHttpServer(long now) {
        if (cfg.httpPort <= 0) return;
        if (httpServer != null && httpServer.isRunning()) return;
        if (now - lastHttpAttemptMs < 30_000L) return;
        lastHttpAttemptMs = now;
        try {
            StatusHttpServer s = new StatusHttpServer(cfg.httpBind, cfg.httpPort, this);
            s.start();
            httpServer = s;
            info("本机状态页: http://" + cfg.httpBind + ":" + cfg.httpPort + "/  (API: /api/state)");
        } catch (Throwable t) {
            warn("状态页端口 " + cfg.httpPort + " 绑定失败（" + t.getMessage() + "），30 秒后重试");
        }
    }

    // ---------------- 心跳/分配文件 ----------------

    private Path assignmentFile(String id) {
        return dataDir.resolve("assign-" + SchedulerConfig.safeFileName(id) + ".properties");
    }

    private Path ownershipFile() {
        return dataDir.resolve("core-ownership.properties");
    }

    private void loadCoreOwnership() {
        coreOwnership.clear();
        Properties p = readProperties(ownershipFile());
        if (p != null) {
            for (String key : p.stringPropertyNames()) {
                if (!key.startsWith("owner.")) continue;
                String id = key.substring("owner.".length());
                if (id.isEmpty()) continue;
                List<Integer> cpus = parseIntList(p.getProperty(key, ""));
                if (!cpus.isEmpty()) coreOwnership.put(id, cpus);
            }
        }
        lastOwnershipSignature = ownershipSignature();
    }

    private void saveCoreOwnership(long now) {
        String sig = ownershipSignature();
        if (sig.equals(lastOwnershipSignature)) return;
        Properties p = new Properties();
        p.setProperty("version", "1");
        p.setProperty("updatedAt", String.valueOf(now));
        List<String> ids = new ArrayList<>(coreOwnership.keySet());
        Collections.sort(ids);
        for (String id : ids) {
            List<Integer> cpus = coreOwnership.get(id);
            if (cpus != null && !cpus.isEmpty()) p.setProperty("owner." + id, joinInts(cpus));
        }
        writePropertiesAtomic(ownershipFile(), p);
        lastOwnershipSignature = sig;
    }

    private String ownershipSignature() {
        StringBuilder sb = new StringBuilder();
        List<String> ids = new ArrayList<>(coreOwnership.keySet());
        Collections.sort(ids);
        for (String id : ids) {
            sb.append(id).append('=').append(joinInts(coreOwnership.get(id))).append(';');
        }
        return sb.toString();
    }

    private static List<Integer> parseIntList(String s) {
        List<Integer> list = new ArrayList<>();
        if (s == null) return list;
        for (String part : s.split(",")) {
            try {
                list.add(Integer.parseInt(part.trim()));
            } catch (Throwable ignored) {
            }
        }
        return list;
    }

    private List<NodeSnapshot> readActiveHeartbeats(long now) {
        return readHeartbeats(now, cfg.staleSeconds * 1000L, true);
    }

    private List<NodeSnapshot> readHeartbeats(long now, long maxAgeMs, boolean activeOnly) {
        Map<String, NodeSnapshot> map = new LinkedHashMap<>();
        if (!Files.isDirectory(dataDir)) return new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dataDir, "instance-*.properties")) {
            for (Path f : ds) {
                Properties p = readProperties(f);
                if (p == null) continue;
                NodeSnapshot n = NodeSnapshot.from(p);
                if (n.id.isEmpty()) continue;
                if (maxAgeMs > 0 && now - n.updatedAt > maxAgeMs) {
                    if (activeOnly) continue;
                }
                NodeSnapshot old = map.get(n.id);
                if (old == null || n.updatedAt >= old.updatedAt) map.put(n.id, n);
            }
        } catch (Throwable ignored) {
        }
        List<NodeSnapshot> list = new ArrayList<>(map.values());
        list.sort((a, b) -> a.id.compareToIgnoreCase(b.id));
        return list;
    }

    private static void writePropertiesAtomic(Path target, Properties p) {
        Path tmp = target.resolveSibling(target.getFileName().toString() + ".tmp." + ProcessHandle.current().pid());
        try {
            try (Writer w = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
                p.store(w, "FuyaoServerScheduler");
            }
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                try {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        } finally {
            try { Files.deleteIfExists(tmp); } catch (Throwable ignored) {}
        }
    }

    private static Properties readProperties(Path file) {
        if (!Files.isRegularFile(file)) return null;
        Properties p = new Properties();
        try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            p.load(r);
            return p;
        } catch (Throwable t) {
            return null;
        }
    }

    public static final class NodeSnapshot {
        public String id = "";
        public String platform = "";
        public String mode = "enforce";
        public long pid;
        public String os = "";
        public int logicalCores = 1;
        public double tps = 20;
        public double mspt;
        public int players;
        public double cpuCores;
        public int assignedCount;
        public boolean affinitySupported;
        public boolean gpuAvailable;
        public String gpuAdapters = "";
        public boolean coordinator;
        public boolean pregenActive;
        public String pregenSource = "off";
        public double newChunkRate;
        public long updatedAt;

        static NodeSnapshot from(Properties p) {
            NodeSnapshot n = new NodeSnapshot();
            n.id = p.getProperty("instanceId", "").trim();
            n.platform = p.getProperty("platform", "");
            n.mode = p.getProperty("mode", "enforce");
            n.pid = parseLong(p.getProperty("pid"), 0);
            n.os = p.getProperty("os", "");
            n.logicalCores = Math.max(1, parseInt(p.getProperty("logicalCores"), 1));
            n.tps = parseDouble(p.getProperty("tps"), 20);
            n.mspt = parseDouble(p.getProperty("mspt"), 0);
            n.players = parseInt(p.getProperty("players"), 0);
            n.cpuCores = Math.max(0, parseDouble(p.getProperty("cpuCores"), 0));
            n.assignedCount = parseInt(p.getProperty("assignedCount"), 0);
            n.affinitySupported = Boolean.parseBoolean(p.getProperty("affinitySupported", "false"));
            n.gpuAvailable = Boolean.parseBoolean(p.getProperty("gpuAvailable", "false"));
            n.gpuAdapters = p.getProperty("gpuAdapters", "");
            n.coordinator = Boolean.parseBoolean(p.getProperty("coordinator", "false"));
            n.pregenActive = Boolean.parseBoolean(p.getProperty("pregenActive", "false"));
            n.pregenSource = p.getProperty("pregenSource", "off");
            n.newChunkRate = parseDouble(p.getProperty("newChunkRate"), 0);
            n.updatedAt = parseLong(p.getProperty("updatedAt"), 0);
            return n;
        }
    }

    // ---------------- 状态 JSON（状态页/API 用） ----------------

    public String buildStateJson() {
        long now = System.currentTimeMillis();
        List<NodeSnapshot> active = readActiveHeartbeats(now);
        int total = PlatformInfo.logicalCores();
        for (NodeSnapshot n : active) total = Math.max(total, n.logicalCores);
        total = Math.max(1, Math.min(64, total));
        int reserved = Math.max(0, Math.min(total - 1, cfg.reservedLogicalCores));
        if (!active.isEmpty()) {
            int minPool = Math.min(active.size(), total);
            if (total - reserved < minPool) reserved = Math.max(0, total - minPool);
        }
        StringBuilder sb = new StringBuilder(2048);
        sb.append("{");
        field(sb, "ok", true).append(",");
        field(sb, "version", SchedulerConfig.VERSION).append(",");
        field(sb, "platform", platform).append(",");
        field(sb, "instanceId", instanceId).append(",");
        field(sb, "mode", cfg.mode).append(",");
        field(sb, "os", PlatformInfo.osKey()).append(",");
        field(sb, "osName", PlatformInfo.osDisplayName()).append(",");
        field(sb, "arch", PlatformInfo.arch()).append(",");
        field(sb, "javaVersion", PlatformInfo.javaVersion()).append(",");
        num(sb, "logicalCores", total).append(",");
        num(sb, "reservedLogicalCores", reserved).append(",");
        num(sb, "mcPoolLogical", total - reserved).append(",");
        field(sb, "topologyDetected", topology.detected).append(",");
        num(sb, "physicalCores", topology.physicalCores).append(",");
        field(sb, "smtEnabled", topology.smt).append(",");
        field(sb, "topologyDetail", topology.detail).append(",");
        field(sb, "affinitySupported", affinity.isSupported()).append(",");
        field(sb, "affinityDetail", affinity.detail()).append(",");
        field(sb, "currentAffinityHex", currentAffinityHex).append(",");
        field(sb, "assignedCores", assignedCoresText).append(",");
        field(sb, "assignedMaskHex", assignedMaskHex).append(",");
        num(sb, "assignedCount", assignedCount).append(",");
        num(sb, "desiredCount", desiredCount).append(",");
        field(sb, "allocationReason", allocationReason).append(",");
        num(sb, "tps", round(tps, 2)).append(",");
        num(sb, "mspt", round(mspt, 2)).append(",");
        num(sb, "players", players).append(",");
        num(sb, "processCpuCores", round(processCpuCores, 2)).append(",");
        num(sb, "processCpuLoadPct", round(processCpuLoad * 100.0, 1)).append(",");
        num(sb, "systemCpuLoadPct", round(systemCpuLoad * 100.0, 1)).append(",");
        num(sb, "memoryUsedMb", memoryUsedMb).append(",");
        num(sb, "memoryTotalMb", memoryTotalMb).append(",");
        num(sb, "heapUsedMb", heapUsedMb).append(",");
        num(sb, "heapMaxMb", heapMaxMb).append(",");
        num(sb, "gcPauseMsPerSec", round(gcPauseMsPerSec, 2)).append(",");
        field(sb, "bottleneck", bottleneck()).append(",");
        field(sb, "pregenActive", pregenActive).append(",");
        field(sb, "pregenSource", pregenSource == null ? "off" : pregenSource).append(",");
        field(sb, "chunkyRunning", chunkyRunning).append(",");
        num(sb, "newChunkRate", round(newChunkRate, 2)).append(",");
        num(sb, "newChunkRateEwma", round(newChunkRateEwma, 2)).append(",");
        field(sb, "coordinator", coordinatorLock != null).append(",");
        field(sb, "coordinationDir", dataDir.toString()).append(",");
        sb.append("\"gpu\":{");
        field(sb, "enabled", gpu.enabled).append(",");
        field(sb, "available", gpu.available).append(",");
        field(sb, "computeSupported", gpu.computeSupported).append(",");
        field(sb, "note", gpu.note).append(",");
        sb.append("\"adapters\":[");
        for (int i = 0; i < gpu.adapters.size(); i++) {
            if (i > 0) sb.append(",");
            sb.append(quote(gpu.adapters.get(i)));
        }
        sb.append("]},\"instances\":[");
        for (int i = 0; i < active.size(); i++) {
            NodeSnapshot n = active.get(i);
            if (i > 0) sb.append(",");
            Properties ap = readProperties(assignmentFile(n.id));
            String cores = ap == null ? "" : ap.getProperty("cores", "");
            String maskHex = ap == null ? "0x0" : ap.getProperty("maskHex", "0x0");
            int cnt = ap == null ? n.assignedCount : parseInt(ap.getProperty("coreCount"), n.assignedCount);
            int des = ap == null ? n.assignedCount : parseInt(ap.getProperty("desiredCount"), cnt);
            String reason = ap == null ? "" : ap.getProperty("reason", "");
            sb.append("{");
            field(sb, "id", n.id).append(",");
            field(sb, "platform", n.platform).append(",");
            num(sb, "pid", n.pid).append(",");
            field(sb, "os", n.os).append(",");
            num(sb, "logicalCores", n.logicalCores).append(",");
            num(sb, "tps", round(n.tps, 2)).append(",");
            num(sb, "mspt", round(n.mspt, 2)).append(",");
            num(sb, "players", n.players).append(",");
            num(sb, "cpuCores", round(n.cpuCores, 2)).append(",");
            field(sb, "cores", cores).append(",");
            String owned = ap == null ? "" : ap.getProperty("ownedCores", "");
            field(sb, "ownedCores", owned).append(",");
            num(sb, "ownedCount", ap == null ? 0 : parseInt(ap.getProperty("ownedCount"), 0)).append(",");
            field(sb, "maskHex", maskHex).append(",");
            num(sb, "coreCount", cnt).append(",");
            num(sb, "desiredCount", des).append(",");
            field(sb, "reason", reason).append(",");
            field(sb, "pregenActive", n.pregenActive).append(",");
            field(sb, "pregenSource", n.pregenSource).append(",");
            num(sb, "newChunkRate", round(n.newChunkRate, 2)).append(",");
            num(sb, "ageSec", Math.max(0, (now - n.updatedAt) / 1000.0)).append(",");
            field(sb, "coordinator", n.coordinator).append(",");
            field(sb, "affinitySupported", n.affinitySupported).append(",");
            field(sb, "gpuAvailable", n.gpuAvailable).append(",");
            field(sb, "gpuAdapters", n.gpuAdapters);
            sb.append("}");
        }
        sb.append("]}");
        return sb.toString();
    }

    private static StringBuilder field(StringBuilder sb, String key, String value) {
        sb.append(quote(key)).append(":").append(quote(value == null ? "" : value));
        return sb;
    }

    private static StringBuilder field(StringBuilder sb, String key, boolean value) {
        sb.append(quote(key)).append(":").append(value);
        return sb;
    }

    private static StringBuilder num(StringBuilder sb, String key, long value) {
        sb.append(quote(key)).append(":").append(value);
        return sb;
    }

    private static StringBuilder num(StringBuilder sb, String key, double value) {
        if (Double.isNaN(value) || Double.isInfinite(value)) value = 0;
        sb.append(quote(key)).append(":").append(String.format(Locale.ROOT, "%.3f", value));
        return sb;
    }

    private static String quote(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.append("\"").toString();
    }

    // ---------------- 小工具 ----------------

    private static String format(double v, int decimals) {
        if (Double.isNaN(v) || Double.isInfinite(v)) v = 0;
        return String.format(Locale.ROOT, "%." + decimals + "f", v);
    }

    private static double round(double v, int decimals) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return 0;
        double p = Math.pow(10, decimals);
        return Math.round(v * p) / p;
    }

    private static String joinInts(List<Integer> list) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(list.get(i));
        }
        return sb.toString();
    }

    private static int parseInt(String s, int def) {
        if (s == null) return def;
        try { return Integer.parseInt(s.trim()); } catch (Throwable t) { return def; }
    }

    private static long parseLong(String s, long def) {
        if (s == null) return def;
        try { return Long.parseLong(s.trim()); } catch (Throwable t) { return def; }
    }

    private static double parseDouble(String s, double def) {
        if (s == null) return def;
        try { return Double.parseDouble(s.trim()); } catch (Throwable t) { return def; }
    }

    private static long parseHex(String s) {
        if (s == null) return 0;
        String v = s.trim();
        try {
            if (v.startsWith("0x") || v.startsWith("0X")) v = v.substring(2);
            return Long.parseUnsignedLong(v, 16);
        } catch (Throwable t) {
            return 0;
        }
    }
}