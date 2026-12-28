using System.Text.Json;
using System.Text.Json.Serialization;

namespace FuyaoScheduler;

public sealed class SchedulerConfig
{
    public string Mode { get; set; } = "enforce";            // enforce | observe | paused
    public string ScheduleMode { get; set; } = "group";      // group（固定分组+借核）| dynamic（全机动态逻辑核分配）
    public int TickMs { get; set; } = 1000;
    public int WebPort { get; set; } = 18990;
    public bool DynamicBorrow { get; set; } = true;
    public int BorrowTriggerTicks { get; set; } = 3;
    public int BorrowHoldSeconds { get; set; } = 20;
    public int DonateIdleTicks { get; set; } = 4;
    public int ReclaimBusyTicks { get; set; } = 1;
    public double BorrowOverloadPct { get; set; } = 80;
    public double DonateIdlePct { get; set; } = 12;
    public double DonateBusyPct { get; set; } = 25;
    public double MinBorrowUtilPct { get; set; } = 45;
    public int MaxBorrowCores { get; set; } = 2;
    public string ReportToken { get; set; } = "";
    public List<GroupConfig> Groups { get; set; } = new();
    public List<InstanceConfig> Instances { get; set; } = new();
    public GpuConfig Gpu { get; set; } = new();
    public DynamicScheduleConfig Dynamic { get; set; } = new();
}

public sealed class DynamicScheduleConfig
{
    // 非 MC 进程池逻辑核阶梯（从最高编号逻辑核开始取，自动适配任意物理核心数）
    public List<int> NonMcLogicalLadder { get; set; } = new() { 2, 4, 6, 8 };
    public int NonMcInitialLogical { get; set; } = 4;
    public int NonMcExpandTicks { get; set; } = 3;
    public int NonMcShrinkTicks { get; set; } = 4;
    public double NonMcHeadroomPct { get; set; } = 25;      // 非 MC 目标核数 = 实测 CPU 核数 × (1+25%)
    // MC 实例动态逻辑核分配
    public int McMinLogicalPerInstance { get; set; } = 1;
    public int McMaxLogicalPerInstance { get; set; } = 8;
    public int McRebalanceSeconds { get; set; } = 4;
    public double McHeadroomFactor { get; set; } = 1.5;    // 需求核数 = 平滑 CPU 核数 × 1.5
    public double McLagTpsThreshold { get; set; } = 18.5;  // 上报 TPS 低于此值视为卡顿，直接拉满到上限（受 MC 池约束）
    public double McLagMsptThreshold { get; set; } = 45;   // 上报 MSPT 高于此值（ms）视为卡顿，直接拉满到上限
    // 受保护/不绑定的非 MC 进程名（仍然计入非 MC 负载）
    public List<string> LeaveUnboundProcessNames { get; set; } = new() { "MsMpEng", "NisSrv", "SecurityHealthService", "SgrmBroker" };
    // 空 = 绑定全部非 MC 进程；非空 = 只处理这些进程名（用于隔离测试）
    public List<string> NonMcIncludeProcessNames { get; set; } = new();
}

public sealed class GroupConfig
{
    public string Name { get; set; } = "";
    public List<int> Cores { get; set; } = new();            // 物理核心序号（按逻辑线程最小值排序，从 0 开始）
    public List<string> Instances { get; set; } = new();
    public bool Donate { get; set; } = false;
    public bool Borrow { get; set; } = false;
    public string Priority { get; set; } = "normal";         // idle | below_normal | normal | above_normal | high
}

public sealed class InstanceConfig
{
    public string Id { get; set; } = "";
    public string Name { get; set; } = "";
    public List<int> TcpPorts { get; set; } = new();
    public List<int> UdpPorts { get; set; } = new();
    public string JarRegex { get; set; } = "";
    public int Weight { get; set; } = 1;
}

public sealed class GpuConfig
{
    public bool Enabled { get; set; } = true;
    public string PreferredAdapter { get; set; } = "";
    public bool PreferHighPerformance { get; set; } = true;
    public int MaxConcurrentWorkers { get; set; } = 1;
    public int TimeSliceSeconds { get; set; } = 4;
    public double HighUtilPct { get; set; } = 85;
    public bool SuspendWaiting { get; set; } = true;
    public string WorkerPriority { get; set; } = "below_normal";
    public List<int> WorkerPhysicalCores { get; set; } = new();
    public List<string> WorkerProcessNames { get; set; } = new() { "fuyao-gpu-height", "lumenwright" };
    public List<string> PreferExecutables { get; set; } = new();
}

public static class ConfigLoader
{
    public static readonly JsonSerializerOptions JsonOptions = new()
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        PropertyNameCaseInsensitive = true,
        ReadCommentHandling = JsonCommentHandling.Skip,
        AllowTrailingCommas = true,
        WriteIndented = true,
        Encoder = System.Text.Encodings.Web.JavaScriptEncoder.UnsafeRelaxedJsonEscaping
    };

    public static readonly JsonSerializerOptions ApiJsonOptions = new()
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        PropertyNameCaseInsensitive = true,
        WriteIndented = false,
        Encoder = System.Text.Encodings.Web.JavaScriptEncoder.UnsafeRelaxedJsonEscaping
    };

    public static SchedulerConfig Load(string path)
    {
        string raw = File.ReadAllText(path);
        var cfg = JsonSerializer.Deserialize<SchedulerConfig>(raw, JsonOptions)
                  ?? throw new InvalidOperationException("配置文件为空或格式不正确");
        Validate(cfg);
        return cfg;
    }

    public static void Validate(SchedulerConfig cfg)
    {
        if (cfg.TickMs < 250) throw new InvalidOperationException("tickMs 不能低于 250");
        if (cfg.WebPort < 1024 || cfg.WebPort > 65535) throw new InvalidOperationException("webPort 超出范围");
        if (cfg.Mode is not ("enforce" or "observe" or "paused"))
            throw new InvalidOperationException("mode 只能是 enforce / observe / paused");
        if (string.IsNullOrWhiteSpace(cfg.Groups.Count > 0 ? cfg.Groups[0].Name : null))
            throw new InvalidOperationException("至少需要一个分组");

        var instanceIds = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        var tcpPorts = new HashSet<int>();
        var udpPorts = new HashSet<int>();
        foreach (var ins in cfg.Instances)
        {
            if (string.IsNullOrWhiteSpace(ins.Id)) throw new InvalidOperationException("实例缺少 id");
            if (!instanceIds.Add(ins.Id)) throw new InvalidOperationException($"实例 id 重复: {ins.Id}");
            foreach (int p in ins.TcpPorts) if (!tcpPorts.Add(p)) throw new InvalidOperationException($"TCP 端口重复: {p}");
            foreach (int p in ins.UdpPorts) if (!udpPorts.Add(p)) throw new InvalidOperationException($"UDP 端口重复: {p}");
            if (ins.TcpPorts.Count == 0 && ins.UdpPorts.Count == 0 && string.IsNullOrWhiteSpace(ins.JarRegex))
                throw new InvalidOperationException($"实例 {ins.Id} 没有任何识别条件（端口/JAR）");
        }

        var usedCores = new HashSet<int>();
        var assigned = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        var validPriorities = new[] { "idle", "below_normal", "normal", "above_normal", "high" };
        foreach (var g in cfg.Groups)
        {
            if (string.IsNullOrWhiteSpace(g.Name)) throw new InvalidOperationException("分组缺少名称");
            if (g.Cores.Count == 0) throw new InvalidOperationException($"分组 {g.Name} 没有分配核心");
            foreach (int c in g.Cores)
            {
                if (c < 0) throw new InvalidOperationException($"分组 {g.Name} 核心序号不能为负");
                if (!usedCores.Add(c)) throw new InvalidOperationException($"物理核心 {c} 被多个分组占用");
            }
            if (!validPriorities.Contains(g.Priority)) throw new InvalidOperationException($"分组 {g.Name} 优先级无效: {g.Priority}");
            foreach (string id in g.Instances)
            {
                if (!instanceIds.Contains(id)) throw new InvalidOperationException($"分组 {g.Name} 引用了不存在的实例 {id}");
                if (!assigned.Add(id)) throw new InvalidOperationException($"实例 {id} 被分到多个分组");
            }
        }
        foreach (string id in instanceIds)
            if (!assigned.Contains(id))
                throw new InvalidOperationException($"实例 {id} 没有分配到任何分组");

        cfg.ScheduleMode = string.IsNullOrWhiteSpace(cfg.ScheduleMode) ? "group" : cfg.ScheduleMode.Trim().ToLowerInvariant();
        if (cfg.ScheduleMode is not ("group" or "dynamic"))
            throw new InvalidOperationException("scheduleMode 只能是 group / dynamic");
        // 调度器永不修改 Windows 电源计划（旧配置里的 powerPlan 字段会被忽略）
        if (cfg.Dynamic == null) cfg.Dynamic = new DynamicScheduleConfig();
        if (cfg.ScheduleMode == "dynamic")
        {
            var d = cfg.Dynamic;
            d.NonMcLogicalLadder = (d.NonMcLogicalLadder ?? new()).Where(x => x >= 1).Distinct().OrderBy(x => x).ToList();
            if (d.NonMcLogicalLadder.Count == 0) throw new InvalidOperationException("dynamic.nonMcLogicalLadder 不能为空");
            if (d.NonMcInitialLogical < 1) throw new InvalidOperationException("dynamic.nonMcInitialLogical 至少为 1");
            if (d.NonMcExpandTicks < 1 || d.NonMcShrinkTicks < 1) throw new InvalidOperationException("dynamic.nonMcExpandTicks / nonMcShrinkTicks 至少为 1");
            if (d.McMinLogicalPerInstance < 1) throw new InvalidOperationException("dynamic.mcMinLogicalPerInstance 至少为 1");
            if (d.McMaxLogicalPerInstance < d.McMinLogicalPerInstance) throw new InvalidOperationException("dynamic.mcMaxLogicalPerInstance 不能小于 mcMinLogicalPerInstance");
            if (d.McRebalanceSeconds < 1) throw new InvalidOperationException("dynamic.mcRebalanceSeconds 至少为 1");
            if (d.McHeadroomFactor <= 0) throw new InvalidOperationException("dynamic.mcHeadroomFactor 必须大于 0");
            if (d.McLagTpsThreshold <= 0 || d.McLagTpsThreshold > 20) throw new InvalidOperationException("dynamic.mcLagTpsThreshold 必须在 (0, 20] 之间");
            if (d.McLagMsptThreshold <= 0) throw new InvalidOperationException("dynamic.mcLagMsptThreshold 必须大于 0");
        }

        if (cfg.Gpu.MaxConcurrentWorkers < 1) throw new InvalidOperationException("gpu.maxConcurrentWorkers 至少为 1");
        if (cfg.Gpu.TimeSliceSeconds < 1) throw new InvalidOperationException("gpu.timeSliceSeconds 至少为 1");
        if (!cfg.Gpu.Enabled || cfg.ScheduleMode == "dynamic") { /* workerPhysicalCores 仅固定分组模式使用，可为空 */ }
        else if (cfg.Gpu.WorkerPhysicalCores.Count == 0)
            throw new InvalidOperationException("固定分组模式下 gpu.workerPhysicalCores 不能为空");
    }

    public static string ToJson(SchedulerConfig cfg) => JsonSerializer.Serialize(cfg, JsonOptions);
}
