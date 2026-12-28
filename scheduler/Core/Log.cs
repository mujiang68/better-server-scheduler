using System.Text;

namespace FuyaoScheduler;

public static class Log
{
    private static readonly object LockObj = new();
    private static string? _logDir;
    private static StreamWriter? _writer;
    private static string _currentFile = "";
    private static bool _console = true;

    public static void Init(string baseDir, bool console = true)
    {
        _logDir = Path.Combine(baseDir, "logs");
        Directory.CreateDirectory(_logDir);
        _console = console;
    }

    public static void Info(string msg) => Write("INFO", msg);
    public static void Warn(string msg) => Write("WARN", msg);
    public static void Error(string msg) => Write("ERROR", msg);

    public static void Write(string level, string msg)
    {
        string line = $"{DateTime.Now:yyyy-MM-dd HH:mm:ss.fff} [{level}] {msg}";
        lock (LockObj)
        {
            if (_console) Console.WriteLine(line);
            if (_logDir == null) return;
            try
            {
                string file = Path.Combine(_logDir, $"scheduler-{DateTime.Now:yyyyMMdd}.log");
                if (file != _currentFile || _writer == null)
                {
                    _writer?.Dispose();
                    _writer = new StreamWriter(new FileStream(file, FileMode.Append, FileAccess.Write, FileShare.ReadWrite), new UTF8Encoding(false)) { AutoFlush = true };
                    _currentFile = file;
                }
                _writer.WriteLine(line);
            }
            catch { }
        }
    }

    public static void Close()
    {
        lock (LockObj)
        {
            _writer?.Dispose();
            _writer = null;
            _currentFile = "";
        }
    }
}
