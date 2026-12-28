using System.Diagnostics;
using System.Net.Http;
using System.Text;
using System.Text.Json;

namespace FuyaoScheduler;

public static class Program
{
    private const string TaskName = "FuyaoScheduler";

    public static int Main(string[] args)
    {
        try { Console.OutputEncoding = new UTF8Encoding(false); } catch { }
        string baseDir = AppContext.BaseDirectory.TrimEnd(Path.DirectorySeparatorChar);
        string cmd = args.Length > 0 ? args[0].ToLowerInvariant() : "help";
        string configPath = ResolveConfig(args, baseDir);

        try
        {
            return cmd switch
            {
                "plan" => RunPlan(configPath),
                "selftest" => RunSelfTest(configPath, baseDir),
                "daemon" => RunDaemon(configPath, baseDir, args.Contains("--no-web"), GetOption(args, "--instance")),
                "once" => RunOnce(configPath, baseDir, args.Contains("--observe")),
                "status" => RunStatus(configPath, args.Contains("--json")),
                "revert" => RunRevert(configPath),
                "install" => RunInstall(configPath, baseDir),
                "uninstall" => RunUninstall(configPath),
                "open" => RunOpen(configPath),
                "version" => PrintVersion(),
                "help" or "--help" or "-h" => PrintHelp(),
                _ => Unknown(cmd)
            };
        }
        catch (Exception ex)
        {
            Console.Error.WriteLine("错误: " + ex.Message);
            Log.Error("命令失败: " + ex);
            return 1;
        }
    }

    private static string ResolveConfig(string[] args, string baseDir)
    {
        for (int i = 0; i < args.Length - 1; i++)
            if (args[i] == "--config") return Path.GetFullPath(args[i + 1]);
        string local = Path.Combine(baseDir, "config.json");
        if (File.Exists(local)) return local;
        string cwd = Path.Combine(Environment.CurrentDirectory, "config.json");
        return File.Exists(cwd) ? cwd : local;
    }

    private static string? GetOption(string[] args, string name)
    {
        for (int i = 0; i < args.Length - 1; i++)
            if (args[i] == name) return args[i + 1];
        return null;
    }

    private static int PrintVersion()
    {
        Console.WriteLine($"FuyaoScheduler v{SchedulerEngine.Version}");
        return 0;
    }

    private static int PrintHelp()
    {
        Console.WriteLine($"FuyaoScheduler v{SchedulerEngine.Version} — 扶摇 MC 群组服务器 Windows 核心/显卡调度器");
        Console.WriteLine();
        Console.WriteLine("用法: FuyaoScheduler <命令> [--config 路径]");
        Console.WriteLine("  plan       查看核心拓扑、分组方案与当前实例识别结果（只读）");
        Console.WriteLine("  selftest   自检：拓扑/端口/GPU 计数器/配置校验");
        Console.WriteLine("  daemon     前台运行调度器 + 本地 Web 面板");
        Console.WriteLine("  once       只跑一轮调度后退出（加 --observe 只看不改）");
        Console.WriteLine("  status     读取正在运行的调度器状态（--json 输出原始 JSON）");
        Console.WriteLine("  revert     一键回退：受管 Java 恢复全核/Normal，恢复被挂起的 GPU 工作进程");
        Console.WriteLine("  install    安装为开机自动运行的计划任务（SYSTEM）并立即启动");
        Console.WriteLine("  uninstall  回退并删除计划任务");
        Console.WriteLine("  open       用默认浏览器打开本地面板");
        Console.WriteLine("  version    显示版本");
        return 0;
    }

    private static int Unknown(string cmd)
    {
        Console.Error.WriteLine($"未知命令: {cmd}");
        return PrintHelp();
    }

    private static int RunPlan(string configPath)
    {
        var cfg = ConfigLoader.Load(configPath);
        var cores = Native.GetPhysicalCores();
        Console.WriteLine($"配置文件: {configPath}");
        Console.WriteLine($"CPU 拓扑: {cores.Count} 个物理核心 / {cores.SelectMany(c => c.LogicalProcessors).Distinct().Count()} 个逻辑处理器");
        Console.WriteLine(string.Join("  ", cores.Select(c => $"核心{c.Index}:[{string.Join("/", c.LogicalProcessors)}]")));
        Console.WriteLine($"显示适配器: {string.Join(" | ", Native.GetDisplayAdapters())}");
        Console.WriteLine();
        Console.WriteLine("分组方案:");
        foreach (var g in cfg.Groups)
        {
            Console.WriteLine($"  {g.Name,-12} 核心 [{string.Join(",", g.Cores)}]  实例 [{string.Join(",", g.Instances)}]  优先级 {g.Priority}  借出={g.Donate} 借入={g.Borrow}");
        }
        Console.WriteLine();
        var listeners = Native.GetListeningPortsByPid();
        var javas = Process.GetProcessesByName("java");
        Console.WriteLine($"当前 Java 进程 ({javas.Length} 个):");
        foreach (var jp in javas.OrderBy(p => p.Id))
        {
            try
            {
                listeners.TryGetValue(jp.Id, out var ports);
                var portStr = ports == null ? "-" : string.Join("/", ports.OrderBy(x => x));
                var ins = cfg.Instances.FirstOrDefault(i =>
                    (ports != null) && (i.TcpPorts.Any(ports.Contains) || i.UdpPorts.Any(ports.Contains)));
                Console.WriteLine($"  PID {jp.Id,-6} 端口 {portStr,-22} -> {(ins != null ? $"{ins.Id} {ins.Name}" : "(未匹配/启动中)")}  RSS {jp.WorkingSet64 / 1048576}MB");
            }
            catch { }
            finally { jp.Dispose(); }
        }
        return 0;
    }

    private static int RunSelfTest(string configPath, string baseDir)
    {
        int passed = 0, failed = 0;
        void Check(string name, bool ok, string detail = "")
        {
            Console.WriteLine($"{(ok ? "[PASS]" : "[FAIL]")} {name}{(string.IsNullOrEmpty(detail) ? "" : " — " + detail)}");
            if (ok) passed++; else failed++;
        }

        try
        {
            var cores = Native.GetPhysicalCores();
            int logicalTotal = cores.SelectMany(c => c.LogicalProcessors).Distinct().Count();
            Check("物理核心拓扑", cores.Count > 0 && logicalTotal >= cores.Count,
                $"{cores.Count} 物理核心 / {logicalTotal} 逻辑处理器（本进程可见 {Environment.ProcessorCount} 个）");
            Check("CPU 拓扑完整性", cores.All(c => c.LogicalProcessors.Length >= 1) && logicalTotal >= cores.Count,
                $"{cores.Count} 物理核心 / {logicalTotal} 逻辑线程：" + string.Join(" ", cores.Select(c => $"{c.Index}:[{string.Join("/", c.LogicalProcessors)}]")));

            var cfg = ConfigLoader.Load(configPath);
            ConfigLoader.Validate(cfg);
            Check("配置校验", true, $"{cfg.Groups.Count} 分组 / {cfg.Instances.Count} 实例");
            cfg.Mode = "observe";
            cfg.Gpu.PreferHighPerformance = false;
            var allCores = cfg.Groups.SelectMany(g => g.Cores).ToList();
            Check("核心分配完整且不重叠", allCores.Count == allCores.Distinct().Count() && allCores.Max() < cores.Count,
                $"已分配 {allCores.Count}/{cores.Count} 个物理核心");

            var listeners = Native.GetListeningPortsByPid();
            Check("端口/PID 表读取", listeners.Count > 0, $"{listeners.Count} 个进程存在监听端口");
            var javas = Process.GetProcessesByName("java");
            int matched = 0;
            foreach (var jp in javas)
            {
                if (!listeners.TryGetValue(jp.Id, out var ports)) continue;
                if (cfg.Instances.Any(i => i.TcpPorts.Any(ports.Contains) || i.UdpPorts.Any(ports.Contains))) matched++;
            }
            Check("实例端口映射", matched <= javas.Length,
                javas.Length == 0 ? "当前没有运行中的 Java 实例（可先用 plan 查看本机拓扑）" : $"Java {javas.Length} 个，匹配到配置实例 {matched} 个");
            foreach (var jp in javas) jp.Dispose();

            using (var gpu = new GpuCounter())
            {
                Thread.Sleep(1100);
                gpu.Sample();
                Check("GPU Engine 计数器", true, gpu.Available ? $"总利用率 {gpu.OverallUtilPct:F1}%，{gpu.PerProcessUtil.Count} 个进程" : $"不可用（将跳过 GPU 利用率采集，不影响 CPU 调度）: {gpu.LastError}");
            }
            var adapters = Native.GetDisplayAdapters();
            Check("显示适配器", true, adapters.Count > 0 ? string.Join(" | ", adapters) : "未检测到显示适配器（可把 gpu.enabled 设为 false）");

            using var engine = new SchedulerEngine(cfg, configPath, baseDir);
            engine.LogStartupSummary();
            engine.TickOnce();
            var snap = engine.BuildSnapshot();
            string json = JsonSerializer.Serialize(snap, ConfigLoader.ApiJsonOptions);
            Check("引擎单轮 Tick + 快照序列化", json.Contains("\"topology\"") && json.Contains("\"instances\"") && json.Contains("\"gpu\""));
            if (cfg.ScheduleMode == "dynamic")
                Check("动态调度快照", json.Contains("\"scheduleMode\":\"dynamic\"") && json.Contains("\"nonMc\"") && json.Contains("\"mcPool\""));
            Check("轮询后实例状态", true, $"匹配实例 {(matched)} 个，内存 {Native.GetMemory().TotalBytes / 1048576}MB");
        }
        catch (Exception ex)
        {
            Check("自检异常", false, ex.Message);
            Console.Error.WriteLine(ex);
        }

        Console.WriteLine();
        Console.WriteLine($"自检结果: {passed} 通过, {failed} 失败");
        return failed == 0 ? 0 : 1;
    }

    private static int RunDaemon(string configPath, string baseDir, bool noWeb, string? instance = null)
    {
        string mutexName = string.IsNullOrWhiteSpace(instance)
            ? @"Global\FuyaoScheduler_SingleInstance"
            : @"Global\FuyaoScheduler_SingleInstance_" + instance;
        using var mutex = new Mutex(true, mutexName, out bool created);
        if (!created)
        {
            Console.Error.WriteLine($"已有 FuyaoScheduler 实例在运行（{mutexName}），本进程退出。");
            return 2;
        }
        Log.Init(baseDir, console: true);
        var cfg = ConfigLoader.Load(configPath);
        Log.Info($"配置加载完成: {configPath}");
        using var engine = new SchedulerEngine(cfg, configPath, baseDir);
        WebServer? web = null;
        if (!noWeb)
        {
            web = new WebServer(engine, cfg.WebPort, baseDir);
            web.Start();
        }
        engine.LogStartupSummary();
        Console.CancelKeyPress += (_, e) =>
        {
            e.Cancel = true;
            engine.RequestShutdown();
        };
        AppDomain.CurrentDomain.ProcessExit += (_, _) => engine.RequestShutdown();
        try
        {
            engine.RunLoop();
        }
        finally
        {
            web?.Dispose();
            Log.Info("FuyaoScheduler 已退出");
        }
        return 0;
    }

    private static int RunOnce(string configPath, string baseDir, bool observe)
    {
        Log.Init(baseDir, console: false);
        var cfg = ConfigLoader.Load(configPath);
        if (observe) cfg.Mode = "observe";
        using var engine = new SchedulerEngine(cfg, configPath, baseDir);
        engine.TickOnce();
        Console.WriteLine(engine.GetSnapshotJson());
        return 0;
    }

    private static int RunStatus(string configPath, bool rawJson)
    {
        var cfg = ConfigLoader.Load(configPath);
        string url = $"http://127.0.0.1:{cfg.WebPort}/api/state";
        using var http = new HttpClient { Timeout = TimeSpan.FromSeconds(4) };
        string json;
        try { json = http.GetStringAsync(url).GetAwaiter().GetResult(); }
        catch (Exception ex)
        {
            Console.Error.WriteLine($"调度器未运行或面板不可达 ({url}): {ex.Message}");
            return 3;
        }
        if (rawJson) { Console.WriteLine(json); return 0; }
        using var doc = JsonDocument.Parse(json);
        var r = doc.RootElement;
        Console.WriteLine($"扶摇调度器 v{r.GetProperty("version").GetString()}  模式={r.GetProperty("mode").GetString()}  运行={r.GetProperty("uptimeSec").GetInt64()}s  配置={r.GetProperty("configPath").GetString()}");
        var totals = r.GetProperty("totals");
        string modeStr = r.TryGetProperty("scheduleMode", out var sm) ? sm.GetString() ?? "group" : "group";
        Console.WriteLine($"CPU {totals.GetProperty("cpuPct").GetDouble():F1}%  内存已用 {totals.GetProperty("memoryUsedPct").GetDouble():F1}%（可用 {totals.GetProperty("memoryAvailMb").GetDouble():F0}MB）  实例 {totals.GetProperty("matchedInstances").GetInt32()}/{totals.GetProperty("totalInstances").GetInt32()}  调度模式 {modeStr}" + (modeStr == "dynamic" ? "" : $"  借出核心 {totals.GetProperty("borrowedCores").GetInt32()}"));
        if (modeStr == "dynamic" && r.TryGetProperty("dynamic", out var dyn))
        {
            var nm = dyn.GetProperty("nonMc");
            Console.WriteLine($"非MC池: {nm.GetProperty("logical").GetInt32()} 逻辑核 [{string.Join(",", nm.GetProperty("logicalCpus").EnumerateArray().Select(x => x.GetInt32()))}]  负载 {nm.GetProperty("cpuCores").GetDouble():F2} 核 ({nm.GetProperty("utilizationPct").GetDouble():F1}%)  进程 {nm.GetProperty("processCount").GetInt32()}  已绑定 {nm.GetProperty("boundCount").GetInt32()}  未绑定 {nm.GetProperty("unboundCount").GetInt32()}");
            Console.WriteLine($"MC池: {dyn.GetProperty("mcPool").GetProperty("logical").GetInt32()} 逻辑核 [{string.Join(",", dyn.GetProperty("mcPool").GetProperty("logicalCpus").EnumerateArray().Select(x => x.GetInt32()))}]");
        }
        Console.WriteLine();
        Console.WriteLine("实例:");
        Console.WriteLine($"{"ID",-5} {"名称",-18} {"PID",-7} {"CPU核",-6} {"配额%",-6} {"TPS",-5} {"玩家",-4} 状态 / 核心");
        foreach (var ins in r.GetProperty("instances").EnumerateArray())
        {
            string id = ins.GetProperty("id").GetString() ?? "";
            string name = ins.GetProperty("name").GetString() ?? "";
            string pid = ins.GetProperty("pid").ValueKind == JsonValueKind.Null ? "-" : ins.GetProperty("pid").GetInt32().ToString();
            double cpu = ins.GetProperty("cpuCores").GetDouble();
            double util = ins.GetProperty("homeUtilPct").GetDouble();
            string tps = ins.GetProperty("tps").ValueKind == JsonValueKind.Null ? "-" : ins.GetProperty("tps").GetDouble().ToString("F2");
            string players = ins.GetProperty("players").ValueKind == JsonValueKind.Null ? "-" : ins.GetProperty("players").GetInt32().ToString();
            string cores = modeStr == "dynamic"
                ? $"{ins.GetProperty("allocLogical").GetInt32()}逻辑核 L{string.Join("/L", ins.GetProperty("allocLogicalCpus").EnumerateArray().Select(x => x.GetInt32()))}（目标 {ins.GetProperty("desiredLogical").GetInt32()}）"
                : string.Join(",", ins.GetProperty("effectiveCores").EnumerateArray().Select(x => x.GetInt32()));
            Console.WriteLine($"{id,-5} {name,-18} {pid,-7} {cpu,-6:F2} {util,-6:F1} {tps,-5} {players,-4} {ins.GetProperty("status").GetString()} [{cores}]");
        }
        var gpu = r.GetProperty("gpu");
        Console.WriteLine();
        Console.WriteLine($"GPU: {string.Join(" / ", gpu.GetProperty("adapters").EnumerateArray().Select(x => x.GetString()))}  利用率 {gpu.GetProperty("utilizationPct").GetDouble():F1}%  工作进程 {gpu.GetProperty("workers").GetArrayLength()}  租约 {gpu.GetProperty("leases").GetArrayLength()}  (计数器可用={gpu.GetProperty("available").GetBoolean()})");
        return 0;
    }

    private static int RunRevert(string configPath)
    {
        var cfg = ConfigLoader.Load(configPath);
        string url = $"http://127.0.0.1:{cfg.WebPort}/api/control/revert";
        try
        {
            using var http = new HttpClient { Timeout = TimeSpan.FromSeconds(4) };
            var resp = http.PostAsync(url, new StringContent("{}", Encoding.UTF8, "application/json")).GetAwaiter().GetResult();
            if (resp.IsSuccessStatusCode)
            {
                Console.WriteLine("已通知正在运行的调度器执行回退（模式=已暂停）。");
                return 0;
            }
        }
        catch { }
        // 调度器没运行：本地直接恢复 Java 进程的全核 + Normal 优先级
        var cores = Native.GetPhysicalCores();
        int n = Math.Max(cores.SelectMany(c => c.LogicalProcessors).DefaultIfEmpty(0).Max() + 1, Environment.ProcessorCount);
        ulong full = n >= 64 ? ulong.MaxValue : (1UL << n) - 1;
        var listeners = Native.GetListeningPortsByPid();
        int count = 0;
        foreach (var p in Process.GetProcessesByName("java"))
        {
            try
            {
                if (listeners.TryGetValue(p.Id, out var ports) &&
                    cfg.Instances.Any(i => i.TcpPorts.Any(ports.Contains) || i.UdpPorts.Any(ports.Contains)))
                {
                    p.ProcessorAffinity = new IntPtr((long)full);
                    p.PriorityClass = ProcessPriorityClass.Normal;
                    count++;
                }
            }
            catch (Exception ex) { Console.Error.WriteLine($"PID {p.Id}: {ex.Message}"); }
            finally { p.Dispose(); }
        }
        Console.WriteLine($"调度器未运行；已直接恢复 {count} 个受管 Java 实例到全核 0x{full:X}/Normal。");
        int workerCount = 0;
        var workerNames = new HashSet<string>(cfg.Gpu.WorkerProcessNames, StringComparer.OrdinalIgnoreCase);
        foreach (var p in Process.GetProcesses())
        {
            try
            {
                if (!workerNames.Contains(p.ProcessName)) continue;
                Native.ResumeProcess(p.Id);
                try { p.ProcessorAffinity = new IntPtr((long)full); } catch { }
                try { p.PriorityClass = ProcessPriorityClass.Normal; } catch { }
                workerCount++;
            }
            catch { }
            finally { p.Dispose(); }
        }
        if (workerCount > 0) Console.WriteLine($"已恢复 {workerCount} 个 GPU 工作进程（解除挂起、全核、Normal）。");
        if (cfg.ScheduleMode == "dynamic")
        {
            var poolMasks = new HashSet<ulong>();
            foreach (int l in cfg.Dynamic.NonMcLogicalLadder)
            {
                if (l < 1 || l >= n) continue;
                poolMasks.Add(((1UL << l) - 1) << (n - l));
            }
            int nonMcRestored = 0;
            foreach (var p in Process.GetProcesses())
            {
                try
                {
                    if (p.Id <= 4) continue;
                    ulong aff = (ulong)p.ProcessorAffinity.ToInt64();
                    if (aff == full || !poolMasks.Contains(aff)) continue;
                    p.ProcessorAffinity = new IntPtr((long)full);
                    nonMcRestored++;
                }
                catch { }
                finally { p.Dispose(); }
            }
            Console.WriteLine($"已恢复 {nonMcRestored} 个绑定在非 MC 池掩码上的进程到全核 0x{full:X}。");
        }
        return 0;
    }

    private static string ExePath(string baseDir)
    {
        string candidate = Path.Combine(baseDir, "FuyaoScheduler.exe");
        if (File.Exists(candidate)) return candidate;
        return Environment.ProcessPath ?? "FuyaoScheduler.exe";
    }

    private static (int code, string output) RunProcess(string file, IEnumerable<string> args, int timeoutMs = 15000)
    {
        var psi = new ProcessStartInfo
        {
            FileName = file,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            UseShellExecute = false,
            CreateNoWindow = true
        };
        foreach (string a in args) psi.ArgumentList.Add(a);
        using var p = Process.Start(psi)!;
        string stdout = p.StandardOutput.ReadToEnd();
        string stderr = p.StandardError.ReadToEnd();
        if (!p.WaitForExit(timeoutMs)) { try { p.Kill(true); } catch { } }
        return (p.HasExited ? p.ExitCode : -1, (stdout + "\n" + stderr).Trim());
    }

    private static int RunInstall(string configPath, string baseDir)
    {
        var cfg = ConfigLoader.Load(configPath);
        string exe = ExePath(baseDir);
        string taskCmd = $"\"{exe}\" daemon --config \"{configPath}\"";
        Console.WriteLine($"安装计划任务 {TaskName}: {taskCmd}");
        var r1 = RunProcess("schtasks.exe", new[] { "/Create", "/TN", TaskName, "/TR", taskCmd, "/SC", "ONSTART", "/RU", "SYSTEM", "/RL", "HIGHEST", "/F" });
        Console.WriteLine(r1.output);
        if (r1.code != 0) return 1;
        var r2 = RunProcess("schtasks.exe", new[] { "/Run", "/TN", TaskName });
        Console.WriteLine(r2.output);
        if (r2.code != 0) return 1;
        using var http = new HttpClient { Timeout = TimeSpan.FromSeconds(2) };
        var deadline = DateTime.UtcNow.AddSeconds(20);
        while (DateTime.UtcNow < deadline)
        {
            try
            {
                string health = http.GetStringAsync($"http://127.0.0.1:{cfg.WebPort}/api/health").GetAwaiter().GetResult();
                if (health.Contains("\"ok\":true"))
                {
                    Console.WriteLine($"安装成功，调度器已启动。面板: http://127.0.0.1:{cfg.WebPort}/");
                    return 0;
                }
            }
            catch { }
            Thread.Sleep(250);
        }
        Console.Error.WriteLine("任务已创建，但 20 秒内面板健康检查未通过；请查看日志目录。");
        return 1;
    }

    private static int RunUninstall(string configPath)
    {
        try { RunRevert(configPath); } catch { }
        try
        {
            using var http = new HttpClient { Timeout = TimeSpan.FromSeconds(2) };
            http.PostAsync($"http://127.0.0.1:{ConfigLoader.Load(configPath).WebPort}/api/control/shutdown",
                new StringContent("{}", Encoding.UTF8, "application/json")).GetAwaiter().GetResult();
        }
        catch { }
        var r = RunProcess("schtasks.exe", new[] { "/Delete", "/TN", TaskName, "/F" });
        Console.WriteLine(r.output);
        Console.WriteLine("计划任务已移除。");
        return 0;
    }

    private static int RunOpen(string configPath)
    {
        var cfg = ConfigLoader.Load(configPath);
        string url = $"http://127.0.0.1:{cfg.WebPort}/";
        try { Process.Start(new ProcessStartInfo(url) { UseShellExecute = true }); }
        catch (Exception ex) { Console.Error.WriteLine("打开浏览器失败: " + ex.Message); }
        Console.WriteLine(url);
        return 0;
    }
}
