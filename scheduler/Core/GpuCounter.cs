using System.Runtime.InteropServices;
using System.Text.RegularExpressions;

namespace FuyaoScheduler;

/// <summary>通过 PDH 读取 Windows 的 \GPU Engine(*)\Utilization Percentage 计数器。</summary>
public sealed class GpuCounter : IDisposable
{
    [StructLayout(LayoutKind.Sequential)]
    private struct PDH_FMT_COUNTERVALUE
    {
        public uint CStatus;
        public uint Pad;
        public double DoubleValue;
        public long LargeValue;
    }

    [DllImport("pdh.dll", CharSet = CharSet.Unicode)]
    private static extern uint PdhOpenQuery(string? dataSource, IntPtr userData, out IntPtr query);

    [DllImport("pdh.dll", CharSet = CharSet.Unicode)]
    private static extern uint PdhAddEnglishCounter(IntPtr query, string fullCounterPath, IntPtr userData, out IntPtr counter);

    [DllImport("pdh.dll")]
    private static extern uint PdhCollectQueryData(IntPtr query);

    // 必须显式使用 Unicode 版本（W）：默认 CharSet.Ansi 会绑定 ...ArrayA，
    // 返回的 szName 是单字节 ANSI 字符串，按 UTF-16 读取会越界并触发 AccessViolation 崩溃。
    [DllImport("pdh.dll", CharSet = CharSet.Unicode, ExactSpelling = true, EntryPoint = "PdhGetFormattedCounterArrayW")]
    private static extern uint PdhGetFormattedCounterArray(IntPtr counter, uint format, ref uint bufferSize, out uint itemCount, IntPtr buffer);

    [DllImport("pdh.dll")]
    private static extern uint PdhCloseQuery(IntPtr query);

    private const uint PDH_FMT_DOUBLE = 0x00000200;
    private const uint PDH_MORE_DATA = 0x800007D2;

    private static readonly Regex InstanceRegex = new(@"^pid_(\d+)_.*_engtype_(.+)$", RegexOptions.Compiled);

    private IntPtr _query = IntPtr.Zero;
    private IntPtr _counter = IntPtr.Zero;
    private bool _initialized;
    private long _lastCollectTicks;

    public bool Available { get; private set; }
    public string LastError { get; private set; } = "";
    public Dictionary<int, double> PerProcessUtil { get; private set; } = new();
    public Dictionary<int, string> ProcessTopEngine { get; private set; } = new();
    public double OverallUtilPct { get; private set; }

    public GpuCounter()
    {
        try
        {
            uint rc = PdhOpenQuery(null, IntPtr.Zero, out _query);
            if (rc != 0) { LastError = $"PdhOpenQuery=0x{rc:X8}"; return; }
            rc = PdhAddEnglishCounter(_query, @"\GPU Engine(*)\Utilization Percentage", IntPtr.Zero, out _counter);
            if (rc != 0) { LastError = $"PdhAddEnglishCounter=0x{rc:X8}"; return; }
            PdhCollectQueryData(_query);
            _initialized = true;
            _lastCollectTicks = Environment.TickCount64;
            // 第一次采集后等一个 tick 才形成可用差值
            Available = true;
        }
        catch (Exception ex)
        {
            LastError = ex.Message;
        }
    }

    public void Sample()
    {
        if (!_initialized) return;
        try
        {
            uint rc = PdhCollectQueryData(_query);
            if (rc != 0) { LastError = $"PdhCollectQueryData=0x{rc:X8}"; return; }
            _lastCollectTicks = Environment.TickCount64;

            uint size = 0;
            uint itemCount = 0;
            rc = PdhGetFormattedCounterArray(_counter, PDH_FMT_DOUBLE, ref size, out itemCount, IntPtr.Zero);
            if (rc != PDH_MORE_DATA) { LastError = $"PdhGetFormattedCounterArray(size)=0x{rc:X8}"; return; }
            IntPtr buf = Marshal.AllocHGlobal((int)size);
            try
            {
                rc = PdhGetFormattedCounterArray(_counter, PDH_FMT_DOUBLE, ref size, out itemCount, buf);
                if (rc != 0) { LastError = $"PdhGetFormattedCounterArray=0x{rc:X8}"; return; }

                var perPid = new Dictionary<int, double>();
                var perPidEngine = new Dictionary<int, string>();
                double overall = 0;
                // x64: PDH_FMT_COUNTERVALUE_ITEM_W { LPWSTR szName; PDH_FMT_COUNTERVALUE FmtValue; }
                // szName @0(8), FmtValue.CStatus @8(4), padding @12(4), union double @16(8), 合计 24 字节。
                int itemSize = IntPtr.Size * 3;
                long bufStart = buf.ToInt64();
                long bufEnd = bufStart + size;
                if (itemCount > 0 && (ulong)itemCount * (ulong)itemSize > size)
                {
                    LastError = $"PdhGetFormattedCounterArray 返回大小异常：size={size}, items={itemCount}";
                    return;
                }
                for (int i = 0; i < itemCount; i++)
                {
                    IntPtr item = buf + i * itemSize;
                    IntPtr namePtr = Marshal.ReadIntPtr(item);
                    long np = namePtr.ToInt64();
                    if (np < bufStart || np + 2 > bufEnd) continue;
                    // 在缓冲区内有界读取 UTF-16 名称，避免异常指针/未终止字符串导致进程崩溃
                    int maxChars = (int)Math.Min(4096, (bufEnd - np) / 2);
                    int nameLen = 0;
                    while (nameLen < maxChars && Marshal.ReadInt16(namePtr, nameLen * 2) != 0) nameLen++;
                    if (nameLen == 0) continue;
                    string name = Marshal.PtrToStringUni(namePtr, nameLen) ?? "";
                    uint status = (uint)Marshal.ReadInt32(item, 8);
                    if (status != 0 && status != 1) continue; // VALID_DATA / NEW_DATA
                    double value = Marshal.PtrToStructure<double>(item + 16);
                    if (double.IsNaN(value) || value <= 0) continue;
                    var m = InstanceRegex.Match(name);
                    if (!m.Success) continue;
                    if (!int.TryParse(m.Groups[1].Value, out int pid)) continue;
                    string engType = m.Groups[2].Value;
                    if (value > overall) overall = value;
                    if (!perPid.TryGetValue(pid, out double prev) || value > prev)
                    {
                        perPid[pid] = value;
                        perPidEngine[pid] = engType;
                    }
                }
                PerProcessUtil = perPid;
                ProcessTopEngine = perPidEngine;
                OverallUtilPct = Math.Clamp(overall, 0, 100);
                Available = true;
                LastError = "";
            }
            finally
            {
                Marshal.FreeHGlobal(buf);
            }
        }
        catch (Exception ex)
        {
            LastError = ex.Message;
        }
    }

    public void Dispose()
    {
        try
        {
            if (_query != IntPtr.Zero) PdhCloseQuery(_query);
        }
        catch { }
        _query = IntPtr.Zero;
        _counter = IntPtr.Zero;
        _initialized = false;
    }
}
