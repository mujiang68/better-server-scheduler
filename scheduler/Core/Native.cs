using System.ComponentModel;
using System.Net;
using System.Runtime.InteropServices;

namespace FuyaoScheduler;

public sealed record PhysicalCore(int Index, int[] LogicalProcessors);

public static class Native
{
    // ---------- 拓扑：物理核心 + SMT 兄弟线程 ----------
    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool GetLogicalProcessorInformationEx(int relationshipType, IntPtr buffer, ref uint returnedLength);

    public static List<PhysicalCore> GetPhysicalCores()
    {
        uint len = 0;
        GetLogicalProcessorInformationEx(0, IntPtr.Zero, ref len);
        if (len == 0) throw new Win32Exception(Marshal.GetLastWin32Error());
        IntPtr buf = Marshal.AllocHGlobal((int)len);
        try
        {
            if (!GetLogicalProcessorInformationEx(0, buf, ref len))
                throw new Win32Exception(Marshal.GetLastWin32Error());

            var cores = new List<int[]>();
            int off = 0;
            while (off + 8 <= len)
            {
                int rel = Marshal.ReadInt32(buf, off);
                int size = Marshal.ReadInt32(buf, off + 4);
                if (size <= 0) break;
                // RelationProcessorCore = 0
                if (rel == 0)
                {
                    // PROCESSOR_RELATIONSHIP: Flags(1) Efficiency(1) Reserved(20) GroupCount(2) GroupMask[]
                    int groupCount = Marshal.ReadInt16(buf, off + 30) & 0xFFFF;
                    var logical = new List<int>();
                    for (int g = 0; g < groupCount; g++)
                    {
                        int gp = off + 32 + g * 16;
                        ulong mask = (ulong)Marshal.ReadInt64(buf, gp);
                        ushort group = (ushort)Marshal.ReadInt16(buf, gp + 8);
                        for (int bit = 0; bit < 64; bit++)
                            if ((mask & (1UL << bit)) != 0)
                                logical.Add(group * 64 + bit);
                    }
                    if (logical.Count > 0) cores.Add(logical.ToArray());
                }
                off += size;
            }
            cores.Sort((a, b) => a.Min().CompareTo(b.Min()));
            return cores.Select((logical, index) => new PhysicalCore(index, logical)).ToList();
        }
        finally
        {
            Marshal.FreeHGlobal(buf);
        }
    }

    // ---------- 每个逻辑处理器的 CPU 时间（用于核心热力图） ----------
    [StructLayout(LayoutKind.Sequential)]
    private struct PROCESSOR_PERFORMANCE_INFORMATION
    {
        public long IdleTime;
        public long KernelTime;
        public long UserTime;
        public long DpcTime;
        public long InterruptTime;
        public uint InterruptCount;
        public uint Pad;
    }

    [DllImport("ntdll.dll")]
    private static extern int NtQuerySystemInformation(int infoClass, IntPtr info, int length, out int returnLength);

    public static bool TryGetProcessorTimes(out long[] idle, out long[] total)
    {
        idle = Array.Empty<long>();
        total = Array.Empty<long>();
        int count = Math.Max(1024, Environment.ProcessorCount); // 不能依赖进程亲和性：调度器自身可能被绑到非 MC 池，Environment.ProcessorCount 只反映可用核
        int structSize = Marshal.SizeOf<PROCESSOR_PERFORMANCE_INFORMATION>();
        int bufferSize = count * structSize;
        IntPtr buf = Marshal.AllocHGlobal(bufferSize);
        try
        {
            int status = NtQuerySystemInformation(8 /* SystemProcessorPerformanceInformation */, buf, bufferSize, out int ret);
            if (status != 0) return false;
            int maxByBuffer = bufferSize / structSize;
            int n = Math.Min(maxByBuffer, Math.Max(1, ret / structSize));
            idle = new long[n];
            total = new long[n];
            for (int i = 0; i < n; i++)
            {
                var info = Marshal.PtrToStructure<PROCESSOR_PERFORMANCE_INFORMATION>(buf + i * structSize);
                idle[i] = info.IdleTime;
                total[i] = info.KernelTime + info.UserTime;
            }
            return true;
        }
        finally
        {
            Marshal.FreeHGlobal(buf);
        }
    }

    // ---------- 内存 ----------
    [StructLayout(LayoutKind.Sequential)]
    private struct MEMORYSTATUSEX
    {
        public uint dwLength;
        public uint dwMemoryLoad;
        public ulong ullTotalPhys;
        public ulong ullAvailPhys;
        public ulong ullTotalPageFile;
        public ulong ullAvailPageFile;
        public ulong ullTotalVirtual;
        public ulong ullAvailVirtual;
        public ulong ullAvailExtendedVirtual;
    }

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool GlobalMemoryStatusEx(ref MEMORYSTATUSEX lpBuffer);

    public static (ulong TotalBytes, ulong AvailBytes) GetMemory()
    {
        var m = new MEMORYSTATUSEX { dwLength = (uint)Marshal.SizeOf<MEMORYSTATUSEX>() };
        if (!GlobalMemoryStatusEx(ref m)) return (0, 0);
        return (m.ullTotalPhys, m.ullAvailPhys);
    }

    // ---------- TCP / UDP 监听端口与 PID ----------
    [DllImport("iphlpapi.dll", SetLastError = true)]
    private static extern uint GetExtendedTcpTable(IntPtr pTcpTable, ref int pdwSize, bool bOrder, int ulAf, int tableClass, int reserved);

    [DllImport("iphlpapi.dll", SetLastError = true)]
    private static extern uint GetExtendedUdpTable(IntPtr pUdpTable, ref int pdwSize, bool bOrder, int ulAf, int tableClass, int reserved);

    private const int AF_INET = 2;
    private const int AF_INET6 = 23;
    private const int TCP_TABLE_OWNER_PID_LISTENER = 3;
    private const int UDP_TABLE_OWNER_PID = 1;
    private const uint ERROR_INSUFFICIENT_BUFFER = 122;

    public static Dictionary<int, HashSet<int>> GetListeningPortsByPid()
    {
        var map = new Dictionary<int, HashSet<int>>();
        AddTcpTable(AF_INET, 24, 8, 20, map);
        AddTcpTable(AF_INET6, 56, 20, 52, map);
        AddUdpTable(AF_INET, 12, 4, 8, map);
        AddUdpTable(AF_INET6, 28, 20, 24, map);
        return map;
    }

    private static void AddTcpTable(int af, int rowSize, int portOffset, int pidOffset, Dictionary<int, HashSet<int>> map)
    {
        int size = 0;
        uint ret = GetExtendedTcpTable(IntPtr.Zero, ref size, false, af, TCP_TABLE_OWNER_PID_LISTENER, 0);
        if (ret != ERROR_INSUFFICIENT_BUFFER || size <= 0) return;
        IntPtr buf = Marshal.AllocHGlobal(size);
        try
        {
            ret = GetExtendedTcpTable(buf, ref size, false, af, TCP_TABLE_OWNER_PID_LISTENER, 0);
            if (ret != 0) return;
            int count = Marshal.ReadInt32(buf);
            for (int i = 0; i < count; i++)
            {
                int row = 4 + i * rowSize;
                int port = PortFromDword(Marshal.ReadInt32(buf, row + portOffset));
                int pid = Marshal.ReadInt32(buf, row + pidOffset);
                Add(map, pid, port);
            }
        }
        finally
        {
            Marshal.FreeHGlobal(buf);
        }
    }

    private static void AddUdpTable(int af, int rowSize, int portOffset, int pidOffset, Dictionary<int, HashSet<int>> map)
    {
        int size = 0;
        uint ret = GetExtendedUdpTable(IntPtr.Zero, ref size, false, af, UDP_TABLE_OWNER_PID, 0);
        if (ret != ERROR_INSUFFICIENT_BUFFER || size <= 0) return;
        IntPtr buf = Marshal.AllocHGlobal(size);
        try
        {
            ret = GetExtendedUdpTable(buf, ref size, false, af, UDP_TABLE_OWNER_PID, 0);
            if (ret != 0) return;
            int count = Marshal.ReadInt32(buf);
            for (int i = 0; i < count; i++)
            {
                int row = 4 + i * rowSize;
                int port = PortFromDword(Marshal.ReadInt32(buf, row + portOffset));
                int pid = Marshal.ReadInt32(buf, row + pidOffset);
                if (port <= 0) continue;
                Add(map, pid, port);
            }
        }
        finally
        {
            Marshal.FreeHGlobal(buf);
        }
    }

    private static void Add(Dictionary<int, HashSet<int>> map, int pid, int port)
    {
        if (pid <= 0 || port <= 0) return;
        if (!map.TryGetValue(pid, out var set)) map[pid] = set = new HashSet<int>();
        set.Add(port);
    }

    private static int PortFromDword(int dword)
    {
        int low = dword & 0xFFFF;
        return ((low & 0xFF) << 8) | ((low >> 8) & 0xFF);
    }

    // ---------- 挂起 / 恢复后台 GPU 工作进程 ----------
    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern IntPtr OpenProcess(uint access, bool inheritHandle, int processId);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool CloseHandle(IntPtr handle);

    [DllImport("ntdll.dll")]
    private static extern uint NtSuspendProcess(IntPtr processHandle);

    [DllImport("ntdll.dll")]
    private static extern uint NtResumeProcess(IntPtr processHandle);

    public static bool SuspendProcess(int pid)
    {
        IntPtr h = OpenProcess(0x0800 /* PROCESS_SUSPEND_RESUME */, false, pid);
        if (h == IntPtr.Zero) return false;
        try
        {
            return NtSuspendProcess(h) == 0;
        }
        finally
        {
            CloseHandle(h);
        }
    }

    public static bool ResumeProcess(int pid)
    {
        IntPtr h = OpenProcess(0x0800 /* PROCESS_SUSPEND_RESUME */, false, pid);
        if (h == IntPtr.Zero) return false;
        try
        {
            return NtResumeProcess(h) == 0;
        }
        finally
        {
            CloseHandle(h);
        }
    }

    // ---------- 显卡列表（注册表读取，避免额外 NuGet） ----------
    public static List<string> GetDisplayAdapters()
    {
        var list = new List<string>();
        try
        {
            using var cls = Microsoft.Win32.Registry.LocalMachine.OpenSubKey(
                @"SYSTEM\CurrentControlSet\Control\Class\{4d36e968-e325-11ce-bfc1-08002be10318}");
            if (cls == null) return list;
            foreach (string name in cls.GetSubKeyNames())
            {
                if (name.Length != 4 || !name.All(char.IsDigit)) continue;
                try
                {
                    using var sub = cls.OpenSubKey(name);
                    string? desc = sub?.GetValue("DriverDesc") as string;
                    if (!string.IsNullOrWhiteSpace(desc) && !list.Contains(desc)) list.Add(desc);
                }
                catch { }
            }
        }
        catch { }
        return list;
    }
}
