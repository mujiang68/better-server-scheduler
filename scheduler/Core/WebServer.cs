using System.Net;
using System.Text;
using System.Text.Json;

namespace FuyaoScheduler;

public sealed class WebServer : IDisposable
{
    private readonly SchedulerEngine _engine;
    private readonly int _port;
    private readonly string _baseDir;
    private readonly HttpListener _listener = new();
    private readonly CancellationTokenSource _cts = new();
    private string _dashboardHtml = "";
    private Task? _loopTask;

    public bool Started { get; private set; }
    public string LastError { get; private set; } = "";
    public int Port => _port;

    public WebServer(SchedulerEngine engine, int port, string baseDir)
    {
        _engine = engine;
        _port = port;
        _baseDir = baseDir;
    }

    public void Start()
    {
        try
        {
            string htmlPath = Path.Combine(_baseDir, "dashboard.html");
            _dashboardHtml = File.Exists(htmlPath)
                ? File.ReadAllText(htmlPath, Encoding.UTF8)
                : "<!doctype html><meta charset='utf-8'><body style='background:#0b1220;color:#e5e7eb;font-family:sans-serif;padding:40px'><h2>扶摇调度器</h2><p>dashboard.html 未找到，API 仍可使用：<a style='color:#38bdf8' href='/api/state'>/api/state</a></p></body>";
            _listener.Prefixes.Add($"http://127.0.0.1:{_port}/");
            _listener.Start();
            Started = true;
            _loopTask = Task.Run(() => AcceptLoopAsync(_cts.Token));
            Log.Info($"Web 面板已启动: http://127.0.0.1:{_port}/");
        }
        catch (Exception ex)
        {
            LastError = ex.Message;
            Log.Error($"Web 面板启动失败（调度仍继续）: {ex.Message}");
        }
    }

    private async Task AcceptLoopAsync(CancellationToken token)
    {
        while (!token.IsCancellationRequested && _listener.IsListening)
        {
            try
            {
                var ctx = await _listener.GetContextAsync().WaitAsync(token);
                _ = Task.Run(() => HandleAsync(ctx), token);
            }
            catch (OperationCanceledException) { break; }
            catch (HttpListenerException) { break; }
            catch (ObjectDisposedException) { break; }
            catch (Exception ex)
            {
                LastError = ex.Message;
                await Task.Delay(200, token);
            }
        }
    }

    private async Task HandleAsync(HttpListenerContext ctx)
    {
        var req = ctx.Request;
        var resp = ctx.Response;
        try
        {
            resp.Headers["Cache-Control"] = "no-store";
            string path = req.Url?.AbsolutePath ?? "/";
            string method = req.HttpMethod.ToUpperInvariant();

            if (method == "GET" && (path == "/" || path == "/index.html"))
            {
                SendHtml(resp, _dashboardHtml);
                return;
            }
            if (method == "GET" && path == "/favicon.ico")
            {
                resp.StatusCode = 204;
                resp.Close();
                return;
            }
            if (method == "GET" && path == "/api/health")
            {
                SendJson(resp, JsonSerializer.Serialize(new { ok = true, name = "FuyaoScheduler", version = SchedulerEngine.Version, mode = _engine.CurrentMode }, ConfigLoader.ApiJsonOptions));
                return;
            }
            if (method == "GET" && path == "/api/state")
            {
                SendJson(resp, _engine.GetSnapshotJson());
                return;
            }

            if (method == "POST" && path == "/api/control/mode")
            {
                var body = await ReadBodyAsync(req);
                using var doc = JsonDocument.Parse(body);
                string mode = GetString(doc.RootElement, "mode") ?? "";
                _engine.SetMode(mode);
                SendJson(resp, JsonSerializer.Serialize(new { ok = true, mode = _engine.CurrentMode }, ConfigLoader.ApiJsonOptions));
                return;
            }
            if (method == "POST" && path == "/api/control/rebalance")
            {
                _engine.ForceRebalance();
                SendJson(resp, "{\"ok\":true}");
                return;
            }
            if (method == "POST" && path == "/api/control/revert")
            {
                _engine.Revert();
                SendJson(resp, "{\"ok\":true}");
                return;
            }
            if (method == "POST" && path == "/api/control/shutdown")
            {
                SendJson(resp, "{\"ok\":true,\"message\":\"shutting down\"}");
                _ = Task.Run(async () =>
                {
                    await Task.Delay(150);
                    _engine.RequestShutdown();
                });
                return;
            }

            if (method == "POST" && path == "/api/gpu/acquire")
            {
                var body = await ReadBodyAsync(req);
                using var doc = JsonDocument.Parse(body);
                var root = doc.RootElement;
                string name = GetString(root, "name") ?? "unnamed";
                int priority = (int)GetDouble(root, "priority", 0);
                bool exclusive = GetBool(root, "exclusive", true);
                int ttl = (int)GetDouble(root, "ttlSec", 300);
                var lease = _engine.AcquireGpuLease(name, priority, exclusive, ttl);
                SendJson(resp, JsonSerializer.Serialize(lease, ConfigLoader.ApiJsonOptions));
                return;
            }
            if (method == "POST" && path == "/api/gpu/release")
            {
                var body = await ReadBodyAsync(req);
                using var doc = JsonDocument.Parse(body);
                string? id = GetString(doc.RootElement, "leaseId");
                bool ok = !string.IsNullOrEmpty(id) && _engine.ReleaseGpuLease(id);
                SendJson(resp, JsonSerializer.Serialize(new { ok }, ConfigLoader.ApiJsonOptions), ok ? 200 : 404);
                return;
            }
            if (method == "POST" && path == "/api/gpu/renew")
            {
                var body = await ReadBodyAsync(req);
                using var doc = JsonDocument.Parse(body);
                string? id = GetString(doc.RootElement, "leaseId");
                int ttl = (int)GetDouble(doc.RootElement, "ttlSec", 300);
                bool ok = !string.IsNullOrEmpty(id) && _engine.RenewGpuLease(id, ttl);
                SendJson(resp, JsonSerializer.Serialize(new { ok }, ConfigLoader.ApiJsonOptions), ok ? 200 : 404);
                return;
            }
            if (method == "GET" && path == "/api/gpu/lease")
            {
                string? id = req.QueryString["id"];
                var lease = string.IsNullOrEmpty(id) ? null : _engine.GetGpuLease(id);
                if (lease == null) { SendJson(resp, "{\"ok\":false,\"error\":\"not found\"}", 404); return; }
                SendJson(resp, JsonSerializer.Serialize(lease, ConfigLoader.ApiJsonOptions));
                return;
            }

            if (method == "POST" && path == "/api/mc/report")
            {
                var body = await ReadBodyAsync(req);
                using var doc = JsonDocument.Parse(body);
                var root = doc.RootElement;
                string? token = req.Headers["X-Report-Token"] ?? GetString(root, "token");
                string? id = GetString(root, "instance") ?? GetString(root, "instanceId");
                double tps = GetDouble(root, "tps", 20);
                double mspt = GetDouble(root, "mspt", 0);
                int players = (int)GetDouble(root, "players", 0);
                if (string.IsNullOrEmpty(id)) { SendJson(resp, "{\"ok\":false,\"error\":\"missing instance\"}", 400); return; }
                var rep = _engine.SubmitReport(token, id, tps, mspt, players);
                if (rep == null) { SendJson(resp, "{\"ok\":false,\"error\":\"invalid token or instance\"}", 401); return; }
                SendJson(resp, "{\"ok\":true}");
                return;
            }

            SendJson(resp, "{\"ok\":false,\"error\":\"not found\"}", 404);
        }
        catch (Exception ex)
        {
            try { SendJson(resp, JsonSerializer.Serialize(new { ok = false, error = ex.Message })); } catch { }
        }
    }

    private static async Task<string> ReadBodyAsync(HttpListenerRequest req)
    {
        if (!req.HasEntityBody) return "{}";
        using var reader = new StreamReader(req.InputStream, req.ContentEncoding ?? Encoding.UTF8);
        string body = await reader.ReadToEndAsync();
        if (body.Length > 65536) throw new InvalidOperationException("请求体过大");
        return string.IsNullOrWhiteSpace(body) ? "{}" : body;
    }

    private static string? GetString(JsonElement root, string name)
        => root.ValueKind == JsonValueKind.Object && root.TryGetProperty(name, out var v) && v.ValueKind == JsonValueKind.String ? v.GetString() : null;

    private static double GetDouble(JsonElement root, string name, double fallback)
        => root.ValueKind == JsonValueKind.Object && root.TryGetProperty(name, out var v) && v.ValueKind == JsonValueKind.Number && v.TryGetDouble(out double d) ? d : fallback;

    private static bool GetBool(JsonElement root, string name, bool fallback)
    {
        if (root.ValueKind != JsonValueKind.Object || !root.TryGetProperty(name, out var v)) return fallback;
        if (v.ValueKind == JsonValueKind.True) return true;
        if (v.ValueKind == JsonValueKind.False) return false;
        return fallback;
    }

    private static void SendHtml(HttpListenerResponse resp, string html)
    {
        byte[] buf = Encoding.UTF8.GetBytes(html);
        resp.StatusCode = 200;
        resp.ContentType = "text/html; charset=utf-8";
        resp.ContentLength64 = buf.Length;
        resp.OutputStream.Write(buf, 0, buf.Length);
        resp.Close();
    }

    private static void SendJson(HttpListenerResponse resp, string json, int status = 200)
    {
        byte[] buf = Encoding.UTF8.GetBytes(json);
        resp.StatusCode = status;
        resp.ContentType = "application/json; charset=utf-8";
        resp.ContentLength64 = buf.Length;
        resp.OutputStream.Write(buf, 0, buf.Length);
        resp.Close();
    }

    public void Dispose()
    {
        try
        {
            _cts.Cancel();
            _listener.Stop();
            _listener.Close();
        }
        catch { }
        _cts.Dispose();
    }
}
