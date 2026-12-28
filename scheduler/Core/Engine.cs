using System.Diagnostics;
using System.Numerics;
using System.Text.Json;
using Microsoft.Win32;

namespace FuyaoScheduler;

public sealed class InstanceRuntime
{
    public InstanceConfig Cfg { get; init; } = new();
    public GroupRuntime Group { get; set; } = null!;
    public int? Pid { get; set; }
    public HashSet<int> Ports { get; set; } = new();
    public double CpuCores { get; set; }
    public double HomeUtilPct { get; set; }
    public double EffectiveUtilPct { get; set; }
    public double MemMb { get; set; }
    public int Threads { get; set; }
    public int LastPid { get; set; }
    public double LastCpuSeconds { get; set; }
    public DateTime LastSampleAt { get; set; }
    public DateTime? StartedAt { get; set; }
    public string? LastError { get; set; }
    public ReportData? Report { get; set; }
    // 动态调度（scheduleMode=dynamic）：按需求分配的逻辑核
    public int AllocLogical { get; set; }
    public int DesiredLogical { get; set; }
    public ulong AllocMask { get; set; }
    public List<int> AllocLogicalCpus { get; set; } = new();
    public double SmoothedCpuCores { get; set; }
}

public sealed class NonMcProcInfo
{
    public int Pid { get; init; }
    public string Name { get; init; } = "";
    public double CpuCores { get; init; }
    public double MemMb { get; init; }
    public bool LeaveUnbound { get; init; }
    public bool Bound { get; set; }
}

public sealed class GroupRuntime
{
    public GroupConfig Cfg { get; init; } = new();
    public ulong HomeMask { get; set; }
    public int CapacityLogical { get; set; }
    public List<InstanceRuntime> Members { get; } = new();
    public int RunningCount { get; set; }
    public double CpuCores { get; set; }
    public double UtilPct { get; set; }
    public double MaxMemberHomeUtil { get; set; }
    public int IdleTicks { get; set; }
    public int BusyTicks { get; set; }
    public int OverloadTicks { get; set; }
}

public sealed class BorrowEdge
{
    public string Borrower { get; init; } = "";
    public string Donor { get; init; } = "";
    public int Core { get; init; }
    public DateTime Since { get; init; }
}

public sealed class EventEntry
{
    public DateTime Time { get; init; }
    public string Level { get; init; } = "INFO";
    public string Text { get; init; } = "";
}

public sealed class ReportData
{
    public string InstanceId { get; set; } = "";
    public double Tps { get; set; } = 20;
    public double Mspt { get; set; }
    public int Players { get; set; }
    public DateTime ReceivedAt { get; set; }
}

public sealed class WorkerInfo
{
    public int Pid { get; init; }
    public string Name { get; init; } = "";
    public DateTime StartedAt { get; init; }
    public bool SuspendedByUs { get; set; }
    public DateTime AddedAt { get; init; }
}

public sealed class GpuLease
{
    public string Id { get; init; } = "";
    public string Name { get; init; } = "";
    public int Priority { get; init; }
    public bool Exclusive { get; init; }
    public int TtlSeconds { get; set; }
    public string State { get; set; } = "queued"; // queued | granted | released | expired
    public DateTime CreatedAt { get; init; }
    public DateTime? GrantedAt { get; set; }
    public DateTime ExpiresAt { get; set; }
}

public sealed class SchedulerEngine : IDisposable
{
    public const string Version = "1.1.3";

    private readonly SchedulerConfig _cfg;
    private readonly string _configPath;
    private readonly string _baseDir;
    private readonly List<PhysicalCore> _cores;
    private readonly Dictionary<int, int> _logicalToPhysical = new();
    private readonly int _logicalCount;
    private readonly ulong _fullMask;
    private readonly ulong _workerMask;
    private readonly bool _dynamicMode;
    private readonly List<int> _allLogical = new();
    private readonly List<int> _nonMcLadder = new();
    private readonly object _lock = new();

    private readonly List<InstanceRuntime> _instances = new();
    private readonly List<GroupRuntime> _groups = new();
    private readonly List<BorrowEdge> _borrows = new();
    private readonly List<EventEntry> _events = new();
    private readonly Dictionary<string, ReportData> _reports = new();
    private readonly GpuCounter _gpuCounter = new();
    private readonly List<WorkerInfo> _workers = new();
    private readonly List<GpuLease> _leases = new();
    private readonly List<string> _unmatchedJava = new();
    private readonly List<string> _adapters;

    // 全机动态分配状态
    private int _nonMcLogical;
    private ulong _nonMcMask;
    private int _nonMcExpandTicks;
    private int _nonMcShrinkTicks;
    private double _nonMcCpuCores;
    private double _nonMcCpuCoresEwma;
    private double _nonMcUtilPct;
    private int _nonMcProcessCount;
    private int _nonMcBoundCount;
    private int _nonMcUnboundCount;
    private ulong _lastLoggedNonMcMask = ulong.MaxValue;
    private bool _firstNonMcBindLogged;
    private readonly Dictionary<int, (double CpuSec, DateTime At)> _procSamples = new();
    private readonly Dictionary<int, ulong> _nonMcApplied = new();
    private List<(int Pid, string Name, bool LeaveUnbound)> _nonMcCandidates = new();
    private List<NonMcProcInfo> _nonMcTop = new();
    private DateTime _lastDynamicRebalance = DateTime.MinValue;
    private string _lastAllocSignature = "";
    private string _lastRunningSignature = "";

    // 注意：调度器永不修改 Windows 电源计划，始终尊重用户当前的节能/高性能设置。
    private string _mode;
    private readonly DateTime _startedAt = DateTime.Now;
    private volatile bool _shutdownRequested;
    private DateTime _lastTick = DateTime.MinValue;
    private DateTime _lastGpuPrefApply = DateTime.MinValue;
    private int _gpuPrefHives;
    private int _gpuHighTicks;

    private long[] _prevIdle = Array.Empty<long>();
    private long[] _prevTotal = Array.Empty<long>();
    private bool _cpuInit;
    private double[] _logicalUtil;
    private double _cpuTotalPct;
    private ulong _memoryTotal;
    private ulong _memoryAvail;

    private int _rotationOffset;
    private DateTime _lastRotation = DateTime.MinValue;

    public SchedulerConfig Config => _cfg;
    public bool ShutdownRequested => _shutdownRequested;
    public string CurrentMode { get { lock (_lock) return _mode; } }

    public SchedulerEngine(SchedulerConfig cfg, string configPath, string baseDir)
    {
        _cfg = cfg;
        _configPath = configPath;
        _baseDir = baseDir;
        _mode = cfg.Mode;
        _cores = Native.GetPhysicalCores();
        if (_cores.Count == 0) throw new InvalidOperationException("无法读取物理核心拓扑");

        int maxLogical = _cores.SelectMany(c => c.LogicalProcessors).DefaultIfEmpty(0).Max();
        _logicalCount = Math.Max(Environment.ProcessorCount, maxLogical + 1);
        _fullMask = _logicalCount >= 64 ? ulong.MaxValue : ((1UL << _logicalCount) - 1);
        _logicalUtil = new double[_logicalCount];
        foreach (var core in _cores)
            foreach (int l in core.LogicalProcessors)
                _logicalToPhysical[l] = core.Index;
        _allLogical = _cores.SelectMany(c => c.LogicalProcessors).Distinct().OrderBy(x => x).ToList();
        if (_allLogical.Count == 0) _allLogical = Enumerable.Range(0, _logicalCount).ToList();
        _dynamicMode = string.Equals(cfg.ScheduleMode, "dynamic", StringComparison.OrdinalIgnoreCase);
        if (_dynamicMode)
        {
            _nonMcLadder = _cfg.Dynamic.NonMcLogicalLadder
                .Select(n => Math.Clamp(n, 1, _allLogical.Count))
                .Distinct().OrderBy(n => n).ToList();
            if (_nonMcLadder.Count == 0) _nonMcLadder.Add(Math.Min(2, _allLogical.Count));
            _nonMcLogical = _nonMcLadder.OrderBy(n => Math.Abs(n - _cfg.Dynamic.NonMcInitialLogical)).First();
            _nonMcMask = BuildNonMcMask(_nonMcLogical);
            _lastLoggedNonMcMask = ulong.MaxValue;
        }

        // 校验配置引用的物理核心范围
        foreach (var g in cfg.Groups)
            foreach (int c in g.Cores)
                if (c >= _cores.Count)
                    throw new InvalidOperationException($"分组 {g.Name} 引用了物理核心 {c}，但本机只有 {_cores.Count} 个物理核心");

        // 建立分组
        var instancesById = cfg.Instances.ToDictionary(i => i.Id, StringComparer.OrdinalIgnoreCase);
        foreach (var g in cfg.Groups)
        {
            var gr = new GroupRuntime
            {
                Cfg = g,
                HomeMask = LogicalMaskForCores(g.Cores),
                CapacityLogical = (int)Math.Max(1, PopCount(LogicalMaskForCores(g.Cores)))
            };
            foreach (string id in g.Instances)
            {
                var insCfg = instancesById[id];
                var ir = new InstanceRuntime { Cfg = insCfg, Group = gr };
                gr.Members.Add(ir);
                _instances.Add(ir);
            }
            _groups.Add(gr);
        }

        // GPU 工作进程的核心掩码
        foreach (int c in cfg.Gpu.WorkerPhysicalCores)
            if (c < 0 || c >= _cores.Count)
                throw new InvalidOperationException($"gpu.workerPhysicalCores 引用了不存在的物理核心 {c}");
        _workerMask = LogicalMaskForCores(cfg.Gpu.WorkerPhysicalCores);
        _adapters = Native.GetDisplayAdapters();
    }

    private ulong LogicalMaskForCores(IEnumerable<int> cores)
    {
        ulong mask = 0;
        foreach (int ci in cores)
        {
            if (ci < 0 || ci >= _cores.Count) continue;
            foreach (int l in _cores[ci].LogicalProcessors)
                if (l >= 0 && l < 64) mask |= 1UL << l;
        }
        return mask;
    }

    private static int PopCount(ulong mask) => BitOperations.PopCount(mask);
    private static string Hex(ulong mask) => "0x" + mask.ToString("X");

    private ulong CurrentWorkerMask => _dynamicMode ? _nonMcMask : _workerMask;

    private ulong BuildNonMcMask(int logicalCount)
    {
        logicalCount = Math.Clamp(logicalCount, 1, _allLogical.Count);
        ulong mask = 0;
        for (int i = _allLogical.Count - logicalCount; i < _allLogical.Count; i++)
            mask |= 1UL << _allLogical[i];
        return mask;
    }

    private List<int> LogicalIds(ulong mask)
    {
        var list = new List<int>();
        foreach (int l in _allLogical)
            if (l >= 0 && l < 64 && (mask & (1UL << l)) != 0) list.Add(l);
        return list;
    }

    private List<int> PhysicalCoresFromMask(ulong mask)
    {
        var set = new SortedSet<int>();
        foreach (int l in LogicalIds(mask))
            if (_logicalToPhysical.TryGetValue(l, out int pc)) set.Add(pc);
        return set.ToList();
    }

    private static ProcessPriorityClass ParsePriority(string s) => s.Trim().ToLowerInvariant() switch
    {
        "idle" => ProcessPriorityClass.Idle,
        "below_normal" => ProcessPriorityClass.BelowNormal,
        "above_normal" => ProcessPriorityClass.AboveNormal,
        "high" => ProcessPriorityClass.High,
        _ => ProcessPriorityClass.Normal
    };

    private void AddEvent(string level, string text, bool logFile = true)
    {
        _events.Add(new EventEntry { Time = DateTime.Now, Level = level, Text = text });
        if (_events.Count > 200) _events.RemoveRange(0, _events.Count - 200);
        if (logFile)
        {
            if (level == "ERROR") Log.Error(text);
            else if (level == "WARN") Log.Warn(text);
            else Log.Info(text);
        }
    }

    public void LogStartupSummary()
    {
        lock (_lock)
        {
            Log.Info($"FuyaoScheduler v{Version} 启动，配置: {_configPath}，模式: {_mode}");
            Log.Info($"物理核心 {_cores.Count} 个 / 逻辑处理器 {_logicalCount} 个，物理核心={string.Join(", ", _cores.Select(c => $"{c.Index}[{string.Join("/", c.LogicalProcessors)}]"))}");
            Log.Info($"调度模式: {(_dynamicMode ? "dynamic（全机动态逻辑核分配）" : "group（固定分组+借核）")}");
            if (_dynamicMode)
                Log.Info($"非MC池初始: {_nonMcLogical} 逻辑核 [{string.Join(",", LogicalIds(_nonMcMask))}]，阶梯 [{string.Join("/", _nonMcLadder)}]");
            Log.Info($"检测到显示适配器: {string.Join(" | ", _adapters)}");
            foreach (var g in _groups)
                AddEvent("INFO", $"分组 {g.Cfg.Name}: 核心 [{string.Join(",", g.Cfg.Cores)}] 实例 [{string.Join(",", g.Cfg.Instances)}] 优先级 {g.Cfg.Priority} 可借出={g.Cfg.Donate} 可借入={g.Cfg.Borrow}", false);
        }
    }

    public void RequestShutdown() => _shutdownRequested = true;

    public void RunLoop()
    {
        while (!_shutdownRequested)
        {
            var sw = Stopwatch.StartNew();
            try
            {
                Tick();
            }
            catch (Exception ex)
            {
                Log.Error("调度 Tick 异常: " + ex);
            }
            int remain = Math.Max(100, _cfg.TickMs - (int)sw.ElapsedMilliseconds);
            int slept = 0;
            while (slept < remain && !_shutdownRequested)
            {
                Thread.Sleep(Math.Min(50, remain - slept));
                slept += 50;
            }
        }
        Log.Info("调度器主循环结束");
    }

    public void TickOnce()
    {
        lock (_lock) Tick();
    }

    private void Tick()
    {
        var now = DateTime.Now;
        double wall = _lastTick == DateTime.MinValue ? 1.0 : Math.Max(0.2, (now - _lastTick).TotalSeconds);
        _lastTick = now;

        var mem = Native.GetMemory();
        _memoryTotal = mem.TotalBytes;
        _memoryAvail = mem.AvailBytes;

        SampleCoreCpu(wall);
        RefreshProcesses();
        SampleInstances(now, wall);
        PruneReports(now);
        ComputeGroupStats();
        if (_dynamicMode)
        {
            SampleNonMcProcesses(now, wall);
            if (_mode != "paused") UpdateDynamicAllocation(now);
            _borrows.Clear();
        }
        else if (_mode != "paused" && _cfg.DynamicBorrow)
        {
            UpdateBorrowing(now);
        }
        ApplyProcessSettings(now);
        if (_cfg.Gpu.Enabled) TickGpu(now);
        if (_cfg.Gpu.Enabled && _cfg.Gpu.PreferHighPerformance &&
            (now - _lastGpuPrefApply).TotalSeconds >= 60)
        {
            ApplyGpuPreferences(now);
        }
    }

    // ---------------- CPU 采样的核心热力图 ----------------
    private void SampleCoreCpu(double wall)
    {
        if (!Native.TryGetProcessorTimes(out var idle, out var total) || idle.Length == 0)
        {
            _cpuTotalPct = 0;
            return;
        }
        int n = Math.Min(idle.Length, _logicalCount);
        if (_cpuInit && _prevIdle.Length == idle.Length && _prevTotal.Length == total.Length)
        {
            long sumIdle = 0, sumTotal = 0;
            for (int i = 0; i < n; i++)
            {
                long di = idle[i] - _prevIdle[i];
                long dt = total[i] - _prevTotal[i];
                if (dt > 0)
                {
                    double util = 100.0 * (1.0 - (double)di / dt);
                    _logicalUtil[i] = Math.Clamp(util, 0, 100);
                }
                sumIdle += Math.Max(0, di);
                sumTotal += Math.Max(0, dt);
            }
            _cpuTotalPct = sumTotal > 0 ? Math.Clamp(100.0 * (1.0 - (double)sumIdle / sumTotal), 0, 100) : 0;
        }
        _prevIdle = idle;
        _prevTotal = total;
        _cpuInit = true;
    }

    // ---------------- 进程发现：通过监听端口映射到 MSLX 实例 ----------------
    private void RefreshProcesses()
    {
        var listeners = Native.GetListeningPortsByPid();
        var javaProcs = Process.GetProcessesByName("java");
        var byPid = new Dictionary<int, HashSet<int>>();
        try
        {
            foreach (var p in javaProcs)
            {
                try
                {
                    if (listeners.TryGetValue(p.Id, out var ports))
                        byPid[p.Id] = ports;
                }
                catch { }
            }
        }
        finally
        {
            foreach (var p in javaProcs) p.Dispose();
        }

        foreach (var ins in _instances)
        {
            ins.Pid = null;
            ins.Ports = new HashSet<int>();
        }
        _unmatchedJava.Clear();

        var pidToInstance = new Dictionary<int, InstanceRuntime>();
        // 优先按配置端口匹配
        foreach (var kv in byPid)
        {
            InstanceRuntime? found = null;
            foreach (var ins in _instances)
            {
                bool match = ins.Cfg.TcpPorts.Any(kv.Value.Contains) || ins.Cfg.UdpPorts.Any(kv.Value.Contains);
                if (match) { found = ins; break; }
            }
            if (found != null && found.Pid == null)
            {
                found.Pid = kv.Key;
                found.Ports = kv.Value;
                pidToInstance[kv.Key] = found;
            }
        }
        // 未匹配到端口的 Java 进程（可能启动中或无关 Java 程序）
        foreach (var kv in byPid)
            if (!pidToInstance.ContainsKey(kv.Key))
                _unmatchedJava.Add($"{kv.Key}:{string.Join("/", kv.Value.OrderBy(x => x))}");
    }

    private void SampleInstances(DateTime now, double wall)
    {
        foreach (var ins in _instances)
        {
            if (ins.Pid is not int pid)
            {
                ins.CpuCores = 0;
                ins.HomeUtilPct = 0;
                ins.EffectiveUtilPct = 0;
                ins.MemMb = 0;
                ins.Threads = 0;
                ins.LastPid = 0;
                ins.LastSampleAt = default;
                continue;
            }
            try
            {
                using var p = Process.GetProcessById(pid);
                if (p.HasExited) continue;
                double cpuSec = p.TotalProcessorTime.TotalSeconds;
                if (ins.LastPid == pid && ins.LastSampleAt != default && wall > 0.05)
                {
                    double dc = Math.Max(0, cpuSec - ins.LastCpuSeconds);
                    ins.CpuCores = dc / wall;
                    if (_dynamicMode)
                    {
                        int allocLogical = Math.Max(1, ins.AllocLogical);
                        ins.HomeUtilPct = Math.Clamp(ins.CpuCores / allocLogical * 100.0, 0, 999);
                        ins.EffectiveUtilPct = ins.HomeUtilPct;
                    }
                    else
                    {
                        int homeLogical = Math.Max(1, PopCount(ins.Group.HomeMask));
                        int effLogical = Math.Max(1, PopCount(GetEffectiveMask(ins.Group)));
                        ins.HomeUtilPct = Math.Clamp(ins.CpuCores / homeLogical * 100.0, 0, 999);
                        ins.EffectiveUtilPct = Math.Clamp(ins.CpuCores / effLogical * 100.0, 0, 999);
                    }
                }
                else
                {
                    ins.CpuCores = 0;
                    ins.HomeUtilPct = 0;
                    ins.EffectiveUtilPct = 0;
                }
                ins.LastPid = pid;
                ins.LastCpuSeconds = cpuSec;
                ins.LastSampleAt = now;
                ins.MemMb = p.WorkingSet64 / 1048576.0;
                ins.Threads = p.Threads.Count;
                if (ins.StartedAt == null)
                {
                    try { ins.StartedAt = p.StartTime; } catch { }
                }
            }
            catch (ArgumentException)
            {
                ins.Pid = null;
            }
            catch (Exception ex)
            {
                if (ins.LastError != ex.Message)
                {
                    ins.LastError = ex.Message;
                    AddEvent("WARN", $"读取实例 {ins.Cfg.Name} 状态失败: {ex.Message}");
                }
            }
        }
    }

    private void PruneReports(DateTime now)
    {
        foreach (var key in _reports.Keys.ToList())
            if ((now - _reports[key].ReceivedAt).TotalSeconds > 15)
                _reports.Remove(key);
        foreach (var ins in _instances)
            if (ins.Report != null && (now - ins.Report.ReceivedAt).TotalSeconds > 15)
                ins.Report = null;
    }

    private void ComputeGroupStats()
    {
        foreach (var g in _groups)
        {
            g.RunningCount = 0;
            g.CpuCores = 0;
            g.MaxMemberHomeUtil = 0;
            foreach (var m in g.Members)
            {
                if (m.Pid is int pid && _reports.TryGetValue(m.Cfg.Id, out var rep))
                    m.Report = rep;
                if (m.Pid == null) continue;
                g.RunningCount++;
                g.CpuCores += m.CpuCores;
                if (m.HomeUtilPct > g.MaxMemberHomeUtil) g.MaxMemberHomeUtil = m.HomeUtilPct;
            }
            g.UtilPct = g.CapacityLogical > 0 ? g.CpuCores / g.CapacityLogical * 100.0 : 0;
        }
    }

    // ---------------- 全机动态分配（scheduleMode=dynamic） ----------------
    private void SampleNonMcProcesses(DateTime now, double wall)
    {
        var managedPids = new HashSet<int>();
        foreach (var ins in _instances)
            if (ins.Pid is int mpid) managedPids.Add(mpid);

        var includeList = _cfg.Dynamic.NonMcIncludeProcessNames ?? new();
        HashSet<string>? include = includeList.Count > 0
            ? new HashSet<string>(includeList, StringComparer.OrdinalIgnoreCase) : null;
        var leave = new HashSet<string>(_cfg.Dynamic.LeaveUnboundProcessNames ?? new(), StringComparer.OrdinalIgnoreCase);

        var seen = new HashSet<int>();
        var candidates = new List<(int Pid, string Name, bool LeaveUnbound)>();
        var top = new List<NonMcProcInfo>();
        double totalCpu = 0;
        int procCount = 0;

        foreach (var p in Process.GetProcesses())
        {
            try
            {
                int pid = p.Id;
                if (pid <= 4) continue;                 // Idle / System 内核进程不动
                if (managedPids.Contains(pid)) continue; // 受管 MC 实例单独分配
                string name;
                try { name = p.ProcessName; } catch { continue; }
                if (include != null && !include.Contains(name)) continue;

                bool leaveUnbound = leave.Contains(name);
                seen.Add(pid);
                candidates.Add((pid, name, leaveUnbound));
                procCount++;

                double memMb = 0;
                try { memMb = p.WorkingSet64 / 1048576.0; } catch { }
                double cpuCores = 0;
                try
                {
                    double cpuSec = p.TotalProcessorTime.TotalSeconds;
                    if (_procSamples.TryGetValue(pid, out var prev) && wall > 0.05)
                        cpuCores = Math.Max(0, cpuSec - prev.CpuSec) / wall;
                    _procSamples[pid] = (cpuSec, now);
                }
                catch { }

                totalCpu += cpuCores;
                top.Add(new NonMcProcInfo
                {
                    Pid = pid,
                    Name = name,
                    CpuCores = Math.Round(cpuCores, 2),
                    MemMb = Math.Round(memMb, 0),
                    LeaveUnbound = leaveUnbound
                });
            }
            catch { }
            finally { p.Dispose(); }
        }

        foreach (int oldPid in _procSamples.Keys.ToList())
            if (!seen.Contains(oldPid)) _procSamples.Remove(oldPid);
        foreach (int oldPid in _nonMcApplied.Keys.ToList())
            if (!seen.Contains(oldPid)) _nonMcApplied.Remove(oldPid);

        _nonMcCandidates = candidates;
        _nonMcProcessCount = procCount;
        _nonMcCpuCores = totalCpu;
        _nonMcCpuCoresEwma = _nonMcCpuCoresEwma <= 0.0001
            ? totalCpu
            : 0.55 * _nonMcCpuCoresEwma + 0.45 * totalCpu;
        _nonMcUtilPct = Math.Clamp(totalCpu / Math.Max(1, _nonMcLogical) * 100.0, 0, 999);
        _nonMcTop = top.OrderByDescending(t => t.CpuCores).ThenBy(t => t.Name).Take(12).ToList();
    }

    private void SetNonMcLadder(int index, DateTime now, string reason)
    {
        index = Math.Clamp(index, 0, _nonMcLadder.Count - 1);
        int newLogical = _nonMcLadder[index];
        if (newLogical == _nonMcLogical) return;
        _nonMcLogical = newLogical;
        _nonMcMask = BuildNonMcMask(newLogical);
        _nonMcExpandTicks = 0;
        _nonMcShrinkTicks = 0;
        _lastDynamicRebalance = DateTime.MinValue; // 立即重算 MC 池
        foreach (int key in _nonMcApplied.Keys.ToList()) _nonMcApplied[key] = 0;
        AddEvent("INFO", $"非 MC 池 -> {newLogical} 逻辑核 [{string.Join(",", LogicalIds(_nonMcMask))}]（{reason}）");
    }

    private void UpdateDynamicAllocation(DateTime now)
    {
        var d = _cfg.Dynamic;
        var running = _instances.Where(i => i.Pid != null).ToList();
        int minPer = Math.Max(1, d.McMinLogicalPerInstance);
        int maxPer = Math.Max(minPer, d.McMaxLogicalPerInstance);
        int totalLogical = _allLogical.Count;
        int allowedNonMcMax = Math.Max(1, totalLogical - running.Count * minPer);

        // 1) 非 MC 池按压力在阶梯上扩缩
        int ladderMaxIndex = 0;
        for (int i = 0; i < _nonMcLadder.Count; i++)
            if (_nonMcLadder[i] <= allowedNonMcMax) ladderMaxIndex = i;
        int currentIdx = _nonMcLadder.IndexOf(_nonMcLogical);
        if (currentIdx < 0) currentIdx = 0;
        if (currentIdx > ladderMaxIndex)
            SetNonMcLadder(ladderMaxIndex, now, "运行实例增多，缩小非 MC 池");
        currentIdx = Math.Max(0, _nonMcLadder.IndexOf(_nonMcLogical));

        int needLogical = (int)Math.Ceiling(_nonMcCpuCoresEwma * (1.0 + Math.Max(0, d.NonMcHeadroomPct) / 100.0));
        int desiredIdx = 0;
        while (desiredIdx < _nonMcLadder.Count && _nonMcLadder[desiredIdx] < needLogical) desiredIdx++;
        if (desiredIdx >= _nonMcLadder.Count) desiredIdx = _nonMcLadder.Count - 1;
        if (desiredIdx > ladderMaxIndex) desiredIdx = ladderMaxIndex;

        if (desiredIdx > currentIdx)
        {
            _nonMcExpandTicks++; _nonMcShrinkTicks = 0;
            if (_nonMcExpandTicks >= Math.Max(1, d.NonMcExpandTicks))
            {
                _nonMcExpandTicks = 0;
                SetNonMcLadder(currentIdx + 1, now, $"非 MC 负载升高（{_nonMcCpuCoresEwma:F2} CPU 核）");
            }
        }
        else if (desiredIdx < currentIdx)
        {
            _nonMcShrinkTicks++; _nonMcExpandTicks = 0;
            if (_nonMcShrinkTicks >= Math.Max(1, d.NonMcShrinkTicks))
            {
                _nonMcShrinkTicks = 0;
                SetNonMcLadder(currentIdx - 1, now, $"非 MC 负载下降（{_nonMcCpuCoresEwma:F2} CPU 核）");
            }
        }
        else
        {
            _nonMcExpandTicks = _nonMcShrinkTicks = 0;
        }

        // 2) 更新每个实例的平滑 CPU 与目标逻辑核
        int minPerNow = minPer;
        foreach (var ins in _instances)
        {
            if (ins.Pid == null)
            {
                ins.SmoothedCpuCores = 0;
                ins.DesiredLogical = 0;
                continue;
            }
            double s = ins.SmoothedCpuCores <= 0.0001
                ? ins.CpuCores
                : 0.55 * ins.SmoothedCpuCores + 0.45 * ins.CpuCores;
            ins.SmoothedCpuCores = Math.Max(0, s);
            double need = ins.SmoothedCpuCores * d.McHeadroomFactor;
            int desired = (int)Math.Ceiling(need);
            // 1) 被现有逻辑核卡住（CPU 利用率贴顶）：说明有更多可运行线程，直接申请上限。
            // 2) TPS/MSPT 上报过低或过高：不管 CPU 高不高，都直接拉满到单实例上限；
            //    分配仍受 MC 池总核数和多实例缺口轮流分配约束，不会抢占其他实例的保底核。
            // 恢复后下一轮按真实 CPU 回落。
            bool lagging = IsReportLagging(ins, now);
            bool saturated = ins.AllocLogical > 0 && ins.AllocLogical < maxPer &&
                             ins.CpuCores >= ins.AllocLogical * 0.88 - 0.05;
            if (lagging || saturated) desired = maxPer;
            desired = Math.Clamp(desired, minPerNow, maxPer);
            ins.DesiredLogical = desired;
        }

        // 3) 每 mcRebalanceSeconds 或运行实例集合变化时重算分配
        string runSig = string.Join(",", running.Select(i => i.Pid + ":" + i.Cfg.Id).OrderBy(x => x));
        bool force = _lastDynamicRebalance == DateTime.MinValue || runSig != _lastRunningSignature;
        if (!force && (now - _lastDynamicRebalance).TotalSeconds < Math.Max(1, d.McRebalanceSeconds)) return;
        _lastDynamicRebalance = now;
        _lastRunningSignature = runSig;

        foreach (var ins in _instances.Where(i => i.Pid == null))
        {
            ins.AllocLogical = 0;
            ins.AllocMask = 0;
            ins.AllocLogicalCpus.Clear();
        }
        var mcPoolLogical = _allLogical.Where(l => ((_nonMcMask >> l) & 1) == 0).ToList();
        if (running.Count == 0 || mcPoolLogical.Count == 0)
        {
            if (_lastAllocSignature != "")
            {
                _lastAllocSignature = "";
                AddEvent("INFO", "动态分配: 当前没有运行中的 MC 实例");
            }
            return;
        }

        int basePer = minPerNow;
        if (mcPoolLogical.Count < running.Count * basePer)
            basePer = Math.Max(1, mcPoolLogical.Count / running.Count);
        var alloc = new Dictionary<InstanceRuntime, int>();
        foreach (var ins in running) alloc[ins] = Math.Min(basePer, maxPer);
        int spare = Math.Max(0, mcPoolLogical.Count - alloc.Values.Sum());

        // 先按需求缺口轮流给（缺口大的优先），多个重载实例同时抢核时不会被第一个吃光
        int fillGuard = 0;
        while (spare > 0 && fillGuard++ < 4000)
        {
            var cand = running.Where(i => alloc[i] < Math.Min(maxPer, insTarget(i)))
                .Select(i => new { I = i, Deficit = Math.Min(maxPer, insTarget(i)) - alloc[i], Util = alloc[i] > 0 ? i.SmoothedCpuCores / alloc[i] : 0 })
                .OrderByDescending(x => x.Deficit).ThenByDescending(x => x.Util)
                .ThenBy(x => x.I.Cfg.Id, StringComparer.OrdinalIgnoreCase).FirstOrDefault();
            if (cand == null) break;
            alloc[cand.I]++;
            spare--;
        }
        static int insTarget(InstanceRuntime i) => Math.Max(1, i.DesiredLogical);

        // 剩余逻辑核：只给利用率确实高的实例；空闲实例保持最少核，没人用的核留空（下次重算再分）
        int guard = 0;
        while (spare > 0 && guard++ < 2000)
        {
            var cand = running.Where(i => alloc[i] < maxPer)
                .Select(i => new { I = i, Util = alloc[i] > 0 ? i.SmoothedCpuCores / alloc[i] : 0 })
                .OrderByDescending(x => x.Util).ThenByDescending(x => x.I.DesiredLogical)
                .ThenBy(x => x.I.Cfg.Id, StringComparer.OrdinalIgnoreCase).FirstOrDefault();
            if (cand == null || cand.Util <= 0.25) break;
            alloc[cand.I]++;
            spare--;
        }

        // 4) 按实例 ID 稳定顺序切分 MC 池逻辑核，掩码互不重叠
        var ordered = running.OrderBy(i => i.Cfg.Id, StringComparer.OrdinalIgnoreCase).ToList();
        int pos = 0;
        foreach (var ins in ordered)
        {
            int cnt = Math.Min(alloc[ins], Math.Max(0, mcPoolLogical.Count - pos));
            var cpus = mcPoolLogical.Skip(pos).Take(cnt).ToList();
            pos += cnt;
            ulong mask = 0;
            foreach (int l in cpus) mask |= 1UL << l;
            ins.AllocLogical = cpus.Count;
            ins.AllocLogicalCpus = cpus;
            ins.AllocMask = mask;
        }

        string sig = string.Join(" ", ordered.Select(i => $"{i.Cfg.Id}:{i.AllocLogical}"));
        if (sig != _lastAllocSignature)
        {
            _lastAllocSignature = sig;
            AddEvent("INFO", $"动态分配: {string.Join(" ", ordered.Select(i => $"{i.Cfg.Id}×{i.AllocLogical}"))}（MC池 {mcPoolLogical.Count} 逻辑核 / 非MC池 {_nonMcLogical} 逻辑核）");
        }
    }

    private bool IsReportLagging(InstanceRuntime ins, DateTime now)
    {
        if (ins.Report == null || (now - ins.Report.ReceivedAt).TotalSeconds > 8) return false;
        var d = _cfg.Dynamic;
        return ins.Report.Tps < d.McLagTpsThreshold || ins.Report.Mspt > d.McLagMsptThreshold;
    }

    private ulong GetEffectiveMask(GroupRuntime group)
    {
        ulong mask = group.HomeMask;
        foreach (var b in _borrows)
            if (b.Borrower == group.Cfg.Name) mask |= LogicalMaskForCores(new[] { b.Core });
        return mask;
    }

    private List<int> GetBorrowedCores(GroupRuntime group)
        => _borrows.Where(b => b.Borrower == group.Cfg.Name).Select(b => b.Core).Distinct().OrderBy(x => x).ToList();

    // ---------------- 动态借核 / 归还 ----------------
    private void UpdateBorrowing(DateTime now)
    {
        foreach (var g in _groups)
        {
            if (g.Cfg.Donate)
            {
                bool idle = g.RunningCount == 0 || (g.UtilPct <= _cfg.DonateIdlePct && g.MaxMemberHomeUtil <= Math.Max(25, _cfg.DonateIdlePct * 2));
                if (idle)
                {
                    g.IdleTicks++;
                    g.BusyTicks = 0;
                }
                else
                {
                    g.IdleTicks = 0;
                    if (g.UtilPct >= _cfg.DonateBusyPct) g.BusyTicks++;
                    else g.BusyTicks = 0;
                }
            }

            bool overload = false;
            if (g.Cfg.Borrow && g.RunningCount > 0)
            {
                foreach (var m in g.Members)
                {
                    if (m.Pid == null) continue;
                    if (m.HomeUtilPct >= _cfg.BorrowOverloadPct || IsReportLagging(m, now))
                    {
                        overload = true;
                        break;
                    }
                }
            }
            if (overload) g.OverloadTicks++;
            else g.OverloadTicks = 0;
        }

        // 先归还
        for (int i = _borrows.Count - 1; i >= 0; i--)
        {
            var edge = _borrows[i];
            var borrower = _groups.FirstOrDefault(g => g.Cfg.Name == edge.Borrower);
            var donor = _groups.FirstOrDefault(g => g.Cfg.Name == edge.Donor);
            if (borrower == null || donor == null)
            {
                _borrows.RemoveAt(i);
                continue;
            }
            double elapsed = (now - edge.Since).TotalSeconds;
            bool donorBusy = donor.BusyTicks >= _cfg.ReclaimBusyTicks && donor.UtilPct >= _cfg.DonateBusyPct;
            bool noRun = borrower.RunningCount == 0;
            bool lowUse = borrower.MaxMemberHomeUtil < _cfg.MinBorrowUtilPct &&
                          elapsed >= Math.Max(5, _cfg.BorrowHoldSeconds);
            if (donorBusy || noRun || lowUse)
            {
                _borrows.RemoveAt(i);
                string reason = noRun ? "借入方已无运行实例" : donorBusy ? "借出方开始繁忙，收回" : "借入方负载已下降，归还";
                AddEvent("INFO", $"归还核心: {borrower.Cfg.Name} 归还 {donor.Cfg.Name} 的物理核心 {edge.Core}（{reason}）");
            }
        }

        // 再借入
        if (!_cfg.DynamicBorrow) return;
        foreach (var g in _groups)
        {
            if (!g.Cfg.Borrow || g.RunningCount == 0) continue;
            if (g.OverloadTicks < _cfg.BorrowTriggerTicks) continue;
            int borrowed = _borrows.Count(b => b.Borrower == g.Cfg.Name);
            if (borrowed >= _cfg.MaxBorrowCores) continue;

            var candidate = _groups
                .Where(d => d.Cfg.Donate && d.Cfg.Name != g.Cfg.Name && d.IdleTicks >= _cfg.DonateIdleTicks)
                .Select(d => new { Group = d, Free = d.Cfg.Cores.Where(c => !_borrows.Any(b => b.Core == c)).OrderBy(c => c).ToList() })
                .Where(x => x.Free.Count > 0)
                .OrderBy(x => x.Group.UtilPct)
                .ThenByDescending(x => x.Free.Count)
                .FirstOrDefault();
            if (candidate == null) continue;

            int core = candidate.Free[0];
            _borrows.Add(new BorrowEdge
            {
                Borrower = g.Cfg.Name,
                Donor = candidate.Group.Cfg.Name,
                Core = core,
                Since = now
            });
            AddEvent("INFO", $"借核: {g.Cfg.Name} 借用 {candidate.Group.Cfg.Name} 的空闲物理核心 {core}（负载 {g.MaxMemberHomeUtil:F0}%，已借 {borrowed + 1}/{_cfg.MaxBorrowCores}）");
        }
    }

    // ---------------- 应用亲和性 / 优先级 ----------------
    private void ApplyProcessSettings(DateTime now)
    {
        if (_mode != "enforce")
        {
            ApplyWorkerSettingsOnly(false);
            return;
        }
        foreach (var ins in _instances)
        {
            if (ins.Pid is not int pid) continue;
            try
            {
                using var p = Process.GetProcessById(pid);
                if (p.HasExited) continue;
                ulong desired = _dynamicMode ? ins.AllocMask : GetEffectiveMask(ins.Group);
                if (desired == 0) continue; // 动态模式首轮尚未分配
                ulong actual = (ulong)p.ProcessorAffinity.ToInt64();
                if (actual != desired)
                {
                    p.ProcessorAffinity = new IntPtr((long)desired);
                    if (_dynamicMode)
                        AddEvent("INFO", $"绑核: {ins.Cfg.Name} (PID {pid}) -> {ins.AllocLogical} 逻辑核 [{string.Join(",", ins.AllocLogicalCpus)}] [{Hex(desired)}]");
                    else
                        AddEvent("INFO", $"绑核: {ins.Cfg.Name} (PID {pid}) -> {string.Join(",", ins.Group.Cfg.Cores.Concat(GetBorrowedCores(ins.Group)).Distinct().OrderBy(x => x))} [{Hex(desired)}]");
                }
                var wantPrio = ParsePriority(ins.Group.Cfg.Priority);
                if (p.PriorityClass != wantPrio)
                {
                    p.PriorityClass = wantPrio;
                    AddEvent("INFO", $"优先级: {ins.Cfg.Name} (PID {pid}) -> {ins.Group.Cfg.Priority}");
                }
                ins.LastError = null;
            }
            catch (Exception ex)
            {
                if (ins.LastError != ex.Message)
                {
                    ins.LastError = ex.Message;
                    AddEvent("WARN", $"设置实例 {ins.Cfg.Name} (PID {pid}) 亲和性失败: {ex.Message}");
                }
            }
        }
        if (_dynamicMode) ApplyNonMcBindings();
    }

    private void ApplyNonMcBindings()
    {
        if (_nonMcMask == 0) return;
        int attempted = 0;
        foreach (var c in _nonMcCandidates)
        {
            if (c.LeaveUnbound) { _nonMcApplied[c.Pid] = 0; continue; }
            if (_nonMcApplied.TryGetValue(c.Pid, out ulong prev) && prev == _nonMcMask) continue;
            attempted++;
            try
            {
                using var p = Process.GetProcessById(c.Pid);
                if (p.HasExited) { _nonMcApplied.Remove(c.Pid); continue; }
                p.ProcessorAffinity = new IntPtr((long)_nonMcMask);
                _nonMcApplied[c.Pid] = _nonMcMask;
            }
            catch
            {
                _nonMcApplied[c.Pid] = 0; // 无权限/受保护进程，下一轮池变化前不再重试
            }
        }
        _nonMcBoundCount = _nonMcCandidates.Count(c => !c.LeaveUnbound &&
            _nonMcApplied.TryGetValue(c.Pid, out ulong m) && m == _nonMcMask);
        _nonMcUnboundCount = _nonMcCandidates.Count(c => !c.LeaveUnbound) - _nonMcBoundCount;
        if (_lastLoggedNonMcMask != _nonMcMask || !_firstNonMcBindLogged)
        {
            _lastLoggedNonMcMask = _nonMcMask;
            _firstNonMcBindLogged = true;
            AddEvent("INFO", $"非 MC 池绑定: 已绑定 {_nonMcBoundCount}/{_nonMcCandidates.Count} 个进程到 {_nonMcLogical} 逻辑核 [{string.Join(",", LogicalIds(_nonMcMask))}]（跳过/无权限 {_nonMcUnboundCount}）");
        }
    }

    private void ApplyWorkerSettingsOnly(bool enforce)
    {
        if (!enforce) return;
        ulong workerMask = CurrentWorkerMask;
        if (workerMask == 0) return;
        foreach (var w in _workers)
        {
            try
            {
                using var p = Process.GetProcessById(w.Pid);
                if (p.HasExited) continue;
                if ((ulong)p.ProcessorAffinity.ToInt64() != workerMask)
                    p.ProcessorAffinity = new IntPtr((long)workerMask);
                var want = ParsePriority(_cfg.Gpu.WorkerPriority);
                if (p.PriorityClass != want) p.PriorityClass = want;
            }
            catch { }
        }
    }

    // ---------------- GPU 调度：后台工作进程时间片 + 租约排队 ----------------
    private void TickGpu(DateTime now)
    {
        _gpuCounter.Sample();
        bool enforce = _mode == "enforce";

        // 1. 发现 GPU 工作进程
        var names = new HashSet<string>(_cfg.Gpu.WorkerProcessNames, StringComparer.OrdinalIgnoreCase);
        var current = new Dictionary<int, Process>();
        foreach (var p in Process.GetProcesses())
        {
            try
            {
                if (names.Contains(p.ProcessName)) current[p.Id] = p;
                else p.Dispose();
            }
            catch { try { p.Dispose(); } catch { } }
        }

        foreach (var w in _workers.ToList())
        {
            if (!current.ContainsKey(w.Pid))
            {
                if (w.SuspendedByUs)
                    AddEvent("WARN", $"GPU 工作进程 {w.Name} (PID {w.Pid}) 已退出，原本由调度器挂起");
                else
                    AddEvent("INFO", $"GPU 工作进程 {w.Name} (PID {w.Pid}) 已结束");
                _workers.Remove(w);
            }
        }
        foreach (var kv in current)
        {
            if (_workers.Any(w => w.Pid == kv.Key)) continue;
            DateTime started = now;
            try { started = kv.Value.StartTime; } catch { }
            var w = new WorkerInfo { Pid = kv.Key, Name = kv.Value.ProcessName, StartedAt = started, AddedAt = now };
            _workers.Add(w);
            AddEvent("INFO", $"发现 GPU 工作进程 {w.Name} (PID {w.Pid})");
            // 接管前先确保进程处于可运行状态：若上次调度器异常退出时把它挂起了，这里会恢复，
            // 随后本轮的时间片/租约逻辑再决定继续运行还是重新挂起。
            if (enforce && _cfg.Gpu.SuspendWaiting)
            {
                try
                {
                    using var p = Process.GetProcessById(w.Pid);
                    if (!p.HasExited && Native.ResumeProcess(w.Pid))
                        AddEvent("INFO", $"接管 GPU 工作进程 {w.Name} (PID {w.Pid})，已清除残留挂起状态");
                }
                catch { }
            }
        }
        foreach (var p in current.Values) p.Dispose();

        // 2. 应用工作进程绑核 & 优先级（即使处于排队也先绑到后台核心）
        if (enforce && CurrentWorkerMask != 0)
        {
            ulong workerMask = CurrentWorkerMask;
            foreach (var w in _workers)
            {
                try
                {
                    using var p = Process.GetProcessById(w.Pid);
                    if (p.HasExited) continue;
                    if ((ulong)p.ProcessorAffinity.ToInt64() != workerMask)
                        p.ProcessorAffinity = new IntPtr((long)workerMask);
                    var want = ParsePriority(_cfg.Gpu.WorkerPriority);
                    if (p.PriorityClass != want) p.PriorityClass = want;
                }
                catch { }
            }
        }

        // 3. 租约：过期 / 授予
        foreach (var l in _leases)
        {
            if ((l.State == "queued" || l.State == "granted") && now >= l.ExpiresAt)
            {
                l.State = "expired";
                AddEvent("INFO", $"GPU 租约过期: {l.Name} ({l.Id})");
            }
        }
        int capacity = Math.Max(1, _cfg.Gpu.MaxConcurrentWorkers);
        int granted = _leases.Count(l => l.State == "granted");
        foreach (var l in _leases.Where(l => l.State == "queued")
                     .OrderByDescending(l => l.Priority).ThenBy(l => l.CreatedAt).ToList())
        {
            if (granted >= capacity) break;
            l.State = "granted";
            l.GrantedAt = now;
            granted++;
            AddEvent("INFO", $"GPU 租约授予: {l.Name} ({l.Id})，优先级 {l.Priority}");
        }
        _leases.RemoveAll(l => (l.State == "released" || l.State == "expired") && (now - l.ExpiresAt).TotalSeconds > 60);

        // 4. 工作进程时间片
        int slots = Math.Max(0, capacity - granted);
        if (!enforce)
        {
            // 仅观察/已暂停：不改挂起状态
            return;
        }
        if (_workers.Count == 0)
        {
            _rotationOffset = 0;
            return;
        }
        if (!_cfg.Gpu.SuspendWaiting)
        {
            foreach (var w in _workers)
                if (w.SuspendedByUs) { if (Native.ResumeProcess(w.Pid)) w.SuspendedByUs = false; }
            return;
        }

        if (slots <= 0)
        {
            foreach (var w in _workers)
            {
                if (!w.SuspendedByUs && Native.SuspendProcess(w.Pid))
                {
                    w.SuspendedByUs = true;
                    AddEvent("INFO", $"GPU 排队: 挂起 {w.Name} (PID {w.Pid})，等待 GPU 租约释放");
                }
            }
            return;
        }

        if (_workers.Count <= slots)
        {
            if (_rotationOffset != 0) _rotationOffset = 0;
            foreach (var w in _workers)
            {
                if (w.SuspendedByUs && Native.ResumeProcess(w.Pid))
                {
                    w.SuspendedByUs = false;
                    AddEvent("INFO", $"GPU 恢复: {w.Name} (PID {w.Pid})");
                }
            }
            return;
        }

        // 多个工作进程：按时间片轮转
        double elapsed = (now - _lastRotation).TotalSeconds;
        double slice = Math.Max(1, _cfg.Gpu.TimeSliceSeconds);
        if (_lastRotation == DateTime.MinValue || elapsed >= slice ||
            (_gpuCounter.OverallUtilPct >= _cfg.Gpu.HighUtilPct && elapsed >= Math.Max(1, slice / 2)))
        {
            _rotationOffset = (_rotationOffset + slots) % _workers.Count;
            _lastRotation = now;
            _gpuHighTicks = _gpuCounter.OverallUtilPct >= _cfg.Gpu.HighUtilPct ? _gpuHighTicks + 1 : 0;
        }

        var ordered = _workers.OrderBy(w => w.StartedAt).ThenBy(w => w.Pid).ToList();
        var runPids = new HashSet<int>();
        for (int k = 0; k < slots; k++)
            runPids.Add(ordered[(_rotationOffset + k) % ordered.Count].Pid);

        foreach (var w in ordered)
        {
            bool shouldRun = runPids.Contains(w.Pid);
            if (shouldRun && w.SuspendedByUs)
            {
                if (Native.ResumeProcess(w.Pid))
                {
                    w.SuspendedByUs = false;
                    AddEvent("INFO", $"GPU 时间片: 恢复 {w.Name} (PID {w.Pid})");
                }
            }
            else if (!shouldRun && !w.SuspendedByUs)
            {
                if (Native.SuspendProcess(w.Pid))
                {
                    w.SuspendedByUs = true;
                    AddEvent("INFO", $"GPU 时间片: 挂起 {w.Name} (PID {w.Pid})，等待下一轮");
                }
            }
        }
    }

    // ---------------- GPU 偏好（Windows 图形设置：高性能 RX 470） ----------------
    private void ApplyGpuPreferences(DateTime now)
    {
        _lastGpuPrefApply = now;
        var targets = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        foreach (var exe in _cfg.Gpu.PreferExecutables)
            if (!string.IsNullOrWhiteSpace(exe)) targets.Add(exe);
        foreach (var ins in _instances)
        {
            if (ins.Pid is not int pid) continue;
            try
            {
                using var p = Process.GetProcessById(pid);
                string? file = p.MainModule?.FileName;
                if (!string.IsNullOrEmpty(file)) targets.Add(file);
            }
            catch { }
        }
        foreach (var w in _workers)
        {
            try
            {
                using var p = Process.GetProcessById(w.Pid);
                string? file = p.MainModule?.FileName;
                if (!string.IsNullOrEmpty(file)) targets.Add(file);
            }
            catch { }
        }
        if (targets.Count == 0) return;

        int hives = 0;
        // 当前用户
        try
        {
            using var key = Registry.CurrentUser.CreateSubKey(@"Software\Microsoft\DirectX\UserGpuPreferences");
            if (key != null)
            {
                foreach (string exe in targets) key.SetValue(exe, "GpuPreference=2;", RegistryValueKind.String);
                hives++;
            }
        }
        catch { }

        // 当前已加载的其他用户 Hive（Administrator 在控制台登录时也能命中）
        try
        {
            var users = Registry.Users;
            foreach (string sid in users.GetSubKeyNames())
            {
                if (!sid.StartsWith("S-1-5-21", StringComparison.OrdinalIgnoreCase) ||
                    sid.EndsWith("_Classes", StringComparison.OrdinalIgnoreCase)) continue;
                try
                {
                    using var key = users.CreateSubKey($@"{sid}\Software\Microsoft\DirectX\UserGpuPreferences");
                    if (key == null) continue;
                    bool wrote = false;
                    foreach (string exe in targets) { key.SetValue(exe, "GpuPreference=2;", RegistryValueKind.String); wrote = true; }
                    if (wrote) hives++;
                }
                catch { }
            }
        }
        catch { }
        if (hives != _gpuPrefHives)
        {
            _gpuPrefHives = hives;
            AddEvent("INFO", $"GPU 高性能偏好已写入 {hives} 个用户配置（{targets.Count} 个可执行文件，目标 {_cfg.Gpu.PreferredAdapter}）");
        }
    }

    // 电源计划：调度器永不修改 Windows 电源计划（尊重用户的节能设置）。

    // ---------------- 对外 API 操作 ----------------
    public void SetMode(string mode)
    {
        lock (_lock)
        {
            mode = mode.Trim().ToLowerInvariant();
            if (mode is not ("enforce" or "observe" or "paused")) return;
            if (mode == _mode) return;
            if (mode is "observe" or "paused") RevertInternal(mode == "observe" ? "切换为仅观察，已回退系统设置" : "手动暂停并回退");
            else
            {
                _mode = "enforce";
                _lastDynamicRebalance = DateTime.MinValue;
                _nonMcExpandTicks = _nonMcShrinkTicks = 0;
                _firstNonMcBindLogged = false;
                _lastLoggedNonMcMask = ulong.MaxValue;
                AddEvent("INFO", "已恢复自动调度");
            }
            _mode = mode;
        }
    }

    public void Revert()
    {
        lock (_lock) RevertInternal("手动回退");
    }

    private void RevertInternal(string reason)
    {
        foreach (var ins in _instances)
        {
            if (ins.Pid is not int pid) continue;
            try
            {
                using var p = Process.GetProcessById(pid);
                if (p.HasExited) continue;
                if ((ulong)p.ProcessorAffinity.ToInt64() != _fullMask)
                    p.ProcessorAffinity = new IntPtr((long)_fullMask);
                if (p.PriorityClass != ProcessPriorityClass.Normal)
                    p.PriorityClass = ProcessPriorityClass.Normal;
                ins.LastError = null;
            }
            catch { }
        }
        foreach (var w in _workers)
        {
            try
            {
                using var p = Process.GetProcessById(w.Pid);
                if (p.HasExited) continue;
                if (Native.ResumeProcess(w.Pid)) w.SuspendedByUs = false;
                if (CurrentWorkerMask != 0 && (ulong)p.ProcessorAffinity.ToInt64() != _fullMask)
                    p.ProcessorAffinity = new IntPtr((long)_fullMask);
                if (p.PriorityClass != ProcessPriorityClass.Normal) p.PriorityClass = ProcessPriorityClass.Normal;
            }
            catch { }
        }
        if (_dynamicMode)
        {
            int restoredNonMc = 0;
            foreach (var kv in _nonMcApplied.ToList())
            {
                if (kv.Value == 0) continue;
                try
                {
                    using var p = Process.GetProcessById(kv.Key);
                    if (p.HasExited) continue;
                    if ((ulong)p.ProcessorAffinity.ToInt64() != _fullMask)
                    {
                        p.ProcessorAffinity = new IntPtr((long)_fullMask);
                        restoredNonMc++;
                    }
                }
                catch { }
            }
            _nonMcApplied.Clear();
            _nonMcBoundCount = 0;
            _nonMcUnboundCount = 0;
            _nonMcExpandTicks = _nonMcShrinkTicks = 0;
            _nonMcCpuCoresEwma = 0;
            _lastDynamicRebalance = DateTime.MinValue;
            _lastAllocSignature = "";
            _lastRunningSignature = "";
            _firstNonMcBindLogged = false;
            _lastLoggedNonMcMask = ulong.MaxValue;
            AddEvent("INFO", $"动态模式回退: 已恢复 {restoredNonMc} 个非 MC 进程到全核");
        }
        _borrows.Clear();
        foreach (var g in _groups) { g.IdleTicks = g.BusyTicks = g.OverloadTicks = 0; }
        _mode = "paused";
        AddEvent("INFO", $"已回退: {reason}（全部受管 Java 恢复 0x{_fullMask:X}/Normal，GPU 工作进程恢复）");
    }

    public void ForceRebalance()
    {
        lock (_lock)
        {
            foreach (var g in _groups) { g.IdleTicks = g.BusyTicks = g.OverloadTicks = 0; }
            _lastDynamicRebalance = DateTime.MinValue;
            _nonMcExpandTicks = _nonMcShrinkTicks = 0;
            _lastRunningSignature = "";
            AddEvent("INFO", _dynamicMode ? "已重置动态分配计数，下一轮重新分配逻辑核" : "已重置借核计数，下一轮重新计算调度");
        }
    }

    public ReportData? SubmitReport(string? token, string instanceId, double tps, double mspt, int players)
    {
        lock (_lock)
        {
            if (!string.IsNullOrEmpty(_cfg.ReportToken) && !string.Equals(token, _cfg.ReportToken, StringComparison.Ordinal))
                return null;
            var ins = _instances.FirstOrDefault(i => i.Cfg.Id.Equals(instanceId, StringComparison.OrdinalIgnoreCase));
            if (ins == null) return null;
            var rep = new ReportData
            {
                InstanceId = ins.Cfg.Id,
                Tps = Math.Round(Math.Clamp(tps, 0, 20), 2),
                Mspt = Math.Round(Math.Max(0, mspt), 2),
                Players = Math.Max(0, players),
                ReceivedAt = DateTime.Now
            };
            _reports[ins.Cfg.Id] = rep;
            ins.Report = rep;
            return rep;
        }
    }

    public GpuLease AcquireGpuLease(string name, int priority, bool exclusive, int ttlSeconds)
    {
        lock (_lock)
        {
            ttlSeconds = Math.Clamp(ttlSeconds, 5, 3600);
            var lease = new GpuLease
            {
                Id = "gpu-" + Guid.NewGuid().ToString("N")[..8],
                Name = string.IsNullOrWhiteSpace(name) ? "unnamed" : name.Trim(),
                Priority = priority,
                Exclusive = exclusive,
                TtlSeconds = ttlSeconds,
                State = "queued",
                CreatedAt = DateTime.Now,
                ExpiresAt = DateTime.Now.AddSeconds(ttlSeconds)
            };
            _leases.Add(lease);
            AddEvent("INFO", $"GPU 租约申请: {lease.Name} ({lease.Id})，优先级 {lease.Priority}");
            if (_cfg.Gpu.Enabled) TickGpu(DateTime.Now);
            return lease;
        }
    }

    public GpuLease? GetGpuLease(string id)
    {
        lock (_lock) return _leases.FirstOrDefault(l => l.Id == id);
    }

    public bool ReleaseGpuLease(string id)
    {
        lock (_lock)
        {
            var l = _leases.FirstOrDefault(x => x.Id == id);
            if (l == null) return false;
            if (l.State is "queued" or "granted")
            {
                l.State = "released";
                AddEvent("INFO", $"GPU 租约释放: {l.Name} ({l.Id})");
                if (_cfg.Gpu.Enabled) TickGpu(DateTime.Now);
            }
            return true;
        }
    }

    public bool RenewGpuLease(string id, int ttlSeconds)
    {
        lock (_lock)
        {
            var l = _leases.FirstOrDefault(x => x.Id == id);
            if (l == null || l.State is not ("queued" or "granted")) return false;
            ttlSeconds = Math.Clamp(ttlSeconds, 5, 3600);
            l.TtlSeconds = ttlSeconds;
            l.ExpiresAt = DateTime.Now.AddSeconds(ttlSeconds);
            return true;
        }
    }

    // ---------------- 快照（给 Web 面板/API） ----------------
    public string GetSnapshotJson()
    {
        object snap;
        lock (_lock) snap = BuildSnapshot();
        return JsonSerializer.Serialize(snap, ConfigLoader.ApiJsonOptions);
    }

    public object BuildSnapshot()
    {
        var now = DateTime.Now;
        var nonMcBitMask = _nonMcMask;
        var ownerByLogical = new Dictionary<int, string>();
        if (_dynamicMode)
        {
            foreach (int l in _allLogical)
                if (l >= 0 && l < 64 && (nonMcBitMask & (1UL << l)) != 0) ownerByLogical[l] = "非MC池";
            foreach (var ins in _instances.Where(i => i.Pid != null))
                foreach (int l in ins.AllocLogicalCpus) ownerByLogical[l] = ins.Cfg.Id;
        }
        var topoCores = _cores.Select(c =>
        {
            var utils = c.LogicalProcessors.Select(l => l < _logicalUtil.Length ? Math.Round(_logicalUtil[l], 1) : 0).ToArray();
            string[]? owners = _dynamicMode
                ? c.LogicalProcessors.Select(l => ownerByLogical.TryGetValue(l, out var o) ? o : "空闲").ToArray()
                : null;
            var assigned = _dynamicMode
                ? string.Join(" / ", owners!.Distinct())
                : string.Join(" / ", _groups.Where(g => g.Cfg.Cores.Contains(c.Index)).Select(g => g.Cfg.Name));
            var lender = _dynamicMode ? null : _borrows.FirstOrDefault(b => b.Core == c.Index)?.Borrower;
            string pool = "mc";
            if (_dynamicMode)
            {
                int nonMcCount = c.LogicalProcessors.Count(l => l >= 0 && l < 64 && (nonMcBitMask & (1UL << l)) != 0);
                pool = nonMcCount == 0 ? "mc" : nonMcCount == c.LogicalProcessors.Length ? "nonmc" : "mixed";
            }
            return new
            {
                index = c.Index,
                logical = c.LogicalProcessors,
                utilization = utils,
                maxUtil = utils.Length > 0 ? utils.Max() : 0.0,
                assigned,
                owners,
                pool,
                borrowedBy = lender ?? ""
            };
        }).ToList();

        var instanceList = _instances.Select(ins =>
        {
            var borrowed = _dynamicMode ? new List<int>() : GetBorrowedCores(ins.Group);
            int allocLogical = _dynamicMode ? ins.AllocLogical : PopCount(GetEffectiveMask(ins.Group));
            var effective = _dynamicMode
                ? PhysicalCoresFromMask(ins.AllocMask)
                : ins.Group.Cfg.Cores.Concat(borrowed).Distinct().OrderBy(x => x).ToList();
            ulong mask = _dynamicMode ? ins.AllocMask : GetEffectiveMask(ins.Group);
            string status = ins.Pid == null ? "未运行" :
                _mode == "observe" ? "运行中（仅观察）" :
                _mode == "paused" ? "运行中（已暂停）" :
                ins.LastError != null ? "异常" :
                _dynamicMode ? (ins.AllocLogical > 0 ? $"运行中 · {ins.AllocLogical} 逻辑核" : "运行中 · 待分配") :
                borrowed.Count > 0 ? "运行中 · 借核" : "运行中";
            return new
            {
                id = ins.Cfg.Id,
                name = ins.Cfg.Name,
                pid = ins.Pid,
                ports = string.Join(",", ins.Ports.OrderBy(x => x)),
                group = ins.Group.Cfg.Name,
                homeCores = ins.Group.Cfg.Cores,
                borrowedCores = borrowed,
                effectiveCores = effective,
                allocLogical,
                desiredLogical = ins.DesiredLogical,
                allocLogicalCpus = ins.AllocLogicalCpus,
                allocMaskHex = Hex(mask),
                affinityHex = Hex(mask),
                cpuCores = Math.Round(ins.CpuCores, 2),
                homeUtilPct = Math.Round(ins.HomeUtilPct, 1),
                effectiveUtilPct = Math.Round(ins.EffectiveUtilPct, 1),
                priority = ins.Group.Cfg.Priority,
                memMb = Math.Round(ins.MemMb, 0),
                threads = ins.Threads,
                tps = ins.Report != null ? ins.Report.Tps : (double?)null,
                mspt = ins.Report != null ? ins.Report.Mspt : (double?)null,
                players = ins.Report?.Players,
                reportAgeSec = ins.Report != null ? Math.Round((now - ins.Report.ReceivedAt).TotalSeconds, 1) : (double?)null,
                status,
                error = ins.LastError
            };
        }).ToList();

        var groupList = _groups.Select(g => new
        {
            name = g.Cfg.Name,
            cores = g.Cfg.Cores,
            instances = g.Cfg.Instances,
            donate = g.Cfg.Donate,
            borrow = g.Cfg.Borrow,
            priority = g.Cfg.Priority,
            capacityLogical = g.CapacityLogical,
            cpuCores = Math.Round(g.CpuCores, 2),
            utilizationPct = Math.Round(g.UtilPct, 1),
            running = g.RunningCount,
            idleTicks = g.IdleTicks,
            busyTicks = g.BusyTicks,
            overloadTicks = g.OverloadTicks,
            homeMaskHex = Hex(g.HomeMask)
        }).ToList();

        var borrowList = _borrows.Select(b => new
        {
            borrower = b.Borrower,
            donor = b.Donor,
            core = b.Core,
            sinceSec = Math.Round((now - b.Since).TotalSeconds, 1)
        }).ToList();

        var gpuPerProc = _gpuCounter.PerProcessUtil
            .OrderByDescending(kv => kv.Value)
            .Take(8)
            .Select(kv => new
            {
                pid = kv.Key,
                name = SafeProcessName(kv.Key),
                utilPct = Math.Round(kv.Value, 1),
                engine = _gpuCounter.ProcessTopEngine.TryGetValue(kv.Key, out var eng) ? eng : ""
            }).ToList();

        var workerCoreList = PhysicalCoresFromMask(CurrentWorkerMask);
        var gpuWorkers = _workers.OrderBy(w => w.StartedAt).ThenBy(w => w.Pid).Select(w => new
        {
            pid = w.Pid,
            name = w.Name,
            state = w.SuspendedByUs ? "已挂起" : "运行中",
            cores = workerCoreList,
            priority = _cfg.Gpu.WorkerPriority,
            memMb = SafeMemMb(w.Pid),
            startedAt = w.StartedAt.ToString("HH:mm:ss")
        }).ToList();

        var leases = _leases.Where(l => l.State is "queued" or "granted").Select(l => new
        {
            id = l.Id,
            name = l.Name,
            priority = l.Priority,
            exclusive = l.Exclusive,
            state = l.State,
            ttlSec = l.TtlSeconds,
            ageSec = Math.Round((now - l.CreatedAt).TotalSeconds, 1),
            remainSec = Math.Max(0, (int)Math.Round((l.ExpiresAt - now).TotalSeconds))
        }).ToList();

        var events = _events.Skip(Math.Max(0, _events.Count - 80)).Select(e => new
        {
            time = e.Time.ToString("HH:mm:ss"),
            level = e.Level,
            text = e.Text
        }).ToList();

        return new
        {
            now = now.ToString("yyyy-MM-dd HH:mm:ss"),
            version = Version,
            mode = _mode,
            uptimeSec = (long)(now - _startedAt).TotalSeconds,
            tickMs = _cfg.TickMs,
            configPath = _configPath,
            scheduleMode = _cfg.ScheduleMode,
            powerPlan = new
            {
                policy = "keep",
                managed = false,
                activeGuid = "",
                originalGuid = "",
                lastError = ""
            },
            dynamicBorrow = _cfg.DynamicBorrow,
            dynamic = new
            {
                enabled = _dynamicMode,
                ladder = _nonMcLadder,
                nonMc = new
                {
                    logical = _nonMcLogical,
                    logicalCpus = LogicalIds(_nonMcMask),
                    maskHex = Hex(_nonMcMask),
                    cpuCores = Math.Round(_nonMcCpuCores, 2),
                    cpuCoresEwma = Math.Round(_nonMcCpuCoresEwma, 2),
                    utilizationPct = Math.Round(_nonMcUtilPct, 1),
                    processCount = _nonMcProcessCount,
                    boundCount = _nonMcBoundCount,
                    unboundCount = _nonMcUnboundCount,
                    expandTicks = _nonMcExpandTicks,
                    shrinkTicks = _nonMcShrinkTicks,
                    top = _nonMcTop.Select(t => new
                    {
                        pid = t.Pid,
                        name = t.Name,
                        cpuCores = t.CpuCores,
                        memMb = t.MemMb,
                        leaveUnbound = t.LeaveUnbound,
                        bound = !t.LeaveUnbound && _nonMcApplied.TryGetValue(t.Pid, out ulong bm) && bm == _nonMcMask && bm != 0
                    }).ToList()
                },
                mcPool = new
                {
                    logical = _allLogical.Count(l => ((_nonMcMask >> l) & 1) == 0),
                    logicalCpus = _allLogical.Where(l => ((_nonMcMask >> l) & 1) == 0).ToList()
                },
                minPerInstance = _cfg.Dynamic.McMinLogicalPerInstance,
                maxPerInstance = _cfg.Dynamic.McMaxLogicalPerInstance,
                rebalanceSeconds = _cfg.Dynamic.McRebalanceSeconds,
                includeProcessNames = _cfg.Dynamic.NonMcIncludeProcessNames,
                leaveUnboundProcessNames = _cfg.Dynamic.LeaveUnboundProcessNames
            },
            borrowLimits = new
            {
                maxBorrowCores = _cfg.MaxBorrowCores,
                triggerTicks = _cfg.BorrowTriggerTicks,
                overloadPct = _cfg.BorrowOverloadPct,
                idlePct = _cfg.DonateIdlePct,
                busyPct = _cfg.DonateBusyPct,
                minUtilPct = _cfg.MinBorrowUtilPct,
                holdSec = _cfg.BorrowHoldSeconds
            },
            topology = new
            {
                physicalCoreCount = _cores.Count,
                logicalProcessorCount = _logicalCount,
                fullMaskHex = Hex(_fullMask),
                cores = topoCores
            },
            totals = new
            {
                cpuPct = Math.Round(_cpuTotalPct, 1),
                memoryTotalMb = Math.Round(_memoryTotal / 1048576.0, 0),
                memoryAvailMb = Math.Round(_memoryAvail / 1048576.0, 0),
                memoryUsedPct = _memoryTotal > 0 ? Math.Round(100.0 * (1 - (double)_memoryAvail / _memoryTotal), 1) : 0,
                matchedInstances = _instances.Count(i => i.Pid != null),
                totalInstances = _instances.Count,
                borrowedCores = _borrows.Count,
                unmatchedJava = _unmatchedJava,
                nonMcLogical = _nonMcLogical,
                mcPoolLogical = _allLogical.Count(l => ((_nonMcMask >> l) & 1) == 0)
            },
            groups = groupList,
            instances = instanceList,
            borrows = borrowList,
            gpu = new
            {
                enabled = _cfg.Gpu.Enabled,
                available = _gpuCounter.Available,
                adapters = _adapters,
                preferredAdapter = _cfg.Gpu.PreferredAdapter,
                utilizationPct = Math.Round(_gpuCounter.OverallUtilPct, 1),
                highUtilPct = _cfg.Gpu.HighUtilPct,
                maxConcurrent = _cfg.Gpu.MaxConcurrentWorkers,
                timeSliceSeconds = _cfg.Gpu.TimeSliceSeconds,
                suspendWaiting = _cfg.Gpu.SuspendWaiting,
                workerCores = workerCoreList,
                workerPriority = _cfg.Gpu.WorkerPriority,
                gpuPreferenceHives = _gpuPrefHives,
                lastError = _gpuCounter.LastError,
                perProcess = gpuPerProc,
                workers = gpuWorkers,
                leases
            },
            events = events
        };
    }

    private static string SafeProcessName(int pid)
    {
        try { using var p = Process.GetProcessById(pid); return p.ProcessName; }
        catch { return "pid-" + pid; }
    }

    private static double SafeMemMb(int pid)
    {
        try { using var p = Process.GetProcessById(pid); return Math.Round(p.WorkingSet64 / 1048576.0, 0); }
        catch { return 0; }
    }

    public void Dispose()
    {
        _gpuCounter.Dispose();
    }
}
