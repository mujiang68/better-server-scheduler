package cn.mcfuyao.scheduler.core;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 仅监听 127.0.0.1 的轻量状态页与 JSON API（JDK 自带 HttpServer，无外部依赖）。 */
public final class StatusHttpServer {
    private final String bind;
    private final int port;
    private final ServerSchedulerCore core;
    private HttpServer server;
    private ExecutorService executor;
    private volatile boolean running;

    public StatusHttpServer(String bind, int port, ServerSchedulerCore core) {
        this.bind = bind;
        this.port = port;
        this.core = core;
    }

    public boolean isRunning() { return running; }

    public void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(bind, port), 0);
        executor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "FuyaoServerScheduler-http");
            t.setDaemon(true);
            return t;
        });
        server.setExecutor(executor);
        server.createContext("/api/health", ex -> respond(ex, 200, "application/json; charset=utf-8",
                "{\"ok\":true,\"version\":\"" + SchedulerConfig.VERSION + "\"}"));
        server.createContext("/api/state", ex -> respond(ex, 200, "application/json; charset=utf-8",
                core.buildStateJson()));
        server.createContext("/", this::handleRoot);
        server.start();
        running = true;
    }

    public void stop() {
        running = false;
        if (server != null) {
            try { server.stop(0); } catch (Throwable ignored) {}
            server = null;
        }
        if (executor != null) {
            try { executor.shutdownNow(); } catch (Throwable ignored) {}
            executor = null;
        }
    }

    private void handleRoot(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        if (!path.equals("/") && !path.equals("/index.html")) {
            respond(ex, 404, "application/json; charset=utf-8", "{\"ok\":false,\"error\":\"not found\"}");
            return;
        }
        respond(ex, 200, "text/html; charset=utf-8", HTML);
    }

    private static void respond(HttpExchange ex, int status, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", contentType);
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static final String HTML = "<!doctype html>\n"
            + "<html lang=\"zh-CN\"><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">\n"
            + "<title>扶摇服务端调度器 · 纯 JAR 跨平台插件</title>\n"
            + "<style>\n"
            + ":root{--bg:#070b14;--card:rgba(18,27,45,.88);--line:rgba(148,163,184,.18);--txt:#e6edf7;--muted:#93a4bd;--cyan:#38bdf8;--green:#34d399;--amber:#f59e0b;--violet:#a78bfa}\n"
            + "*{box-sizing:border-box}body{margin:0;background:radial-gradient(900px 480px at 8% -10%,rgba(56,189,248,.12),transparent 60%),#070b14;color:var(--txt);font-family:'Segoe UI','Microsoft YaHei',system-ui,sans-serif;font-size:13px;line-height:1.5}\n"
            + ".wrap{max-width:1160px;margin:0 auto;padding:20px}.card{background:var(--card);border:1px solid var(--line);border-radius:14px;padding:14px 16px;margin-bottom:12px}\n"
            + "h1{font-size:18px;margin:0 0 4px}.sub{color:var(--muted);font-size:12px}.grid{display:grid;grid-template-columns:repeat(4,1fr);gap:10px;margin-bottom:12px}\n"
            + ".kpi{background:var(--card);border:1px solid var(--line);border-radius:12px;padding:10px 12px}.k{font-size:11px;color:var(--muted)}.v{font-size:21px;font-weight:700;margin-top:2px}\n"
            + "table{width:100%;border-collapse:collapse}th,td{text-align:left;padding:7px 8px;border-bottom:1px solid rgba(148,163,184,.1);font-size:12px}th{color:var(--muted);font-weight:600}\n"
            + ".pill{display:inline-block;padding:2px 7px;border-radius:6px;border:1px solid rgba(56,189,248,.35);background:rgba(14,165,233,.12);color:#bae6fd;font-size:11px;margin:1px 3px 1px 0}\n"
            + ".pill.v{color:#c4b5fd;border-color:rgba(167,139,250,.35);background:rgba(139,92,246,.12)}.mini{font-size:11px;color:var(--muted)}.err{color:#fda4af}\n"
            + "@media(max-width:800px){.grid{grid-template-columns:repeat(2,1fr)}}\n"
            + "</style></head><body><div class=\"wrap\">\n"
            + "<div class=\"card\"><h1>扶摇服务端调度器 <span id=\"ver\" class=\"mini\"></span></h1><div class=\"sub\" id=\"sub\">跨平台纯 JAR · 插件/模组 · Windows / Linux / macOS</div></div>\n"
            + "<div class=\"grid\">\n"
            + "<div class=\"kpi\"><div class=\"k\">本实例 TPS / MSPT</div><div class=\"v\" id=\"tps\">--</div><div class=\"mini\" id=\"players\"></div></div>\n"
            + "<div class=\"kpi\"><div class=\"k\">自身 CPU</div><div class=\"v\" id=\"cpu\">--</div><div class=\"mini\" id=\"cpuSub\"></div></div>\n"
            + "<div class=\"kpi\"><div class=\"k\">分配逻辑核</div><div class=\"v\" id=\"cores\">--</div><div class=\"mini\" id=\"aff\"></div></div>\n"
            + "<div class=\"kpi\"><div class=\"k\">角色 / 协调目录</div><div class=\"v\" id=\"role\">--</div><div class=\"mini\" id=\"dir\"></div></div>\n"
            + "</div>\n"
            + "<div class=\"card\"><b>实例分配</b><div class=\"mini\" id=\"pool\"></div><div style=\"overflow-x:auto;margin-top:8px\"><table><thead><tr><th>实例</th><th>平台/系统</th><th>TPS/MSPT</th><th>CPU 核</th><th>分配</th><th>需求</th><th>原因</th></tr></thead><tbody id=\"rows\"></tbody></table></div></div>\n"
            + "<div class=\"card\"><b>显卡检测</b><div class=\"mini\" id=\"gpu\"></div></div>\n"
            + "<div class=\"mini\" id=\"off\"></div></div>\n"
            + "<script>\n"
            + "const $=id=>document.getElementById(id);const esc=s=>String(s??'').replace(/[&<>\"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','\"':'&quot;',\"'\":'&#39;'}[c]));\n"
            + "async function refresh(){try{const r=await fetch('/api/state',{cache:'no-store'});if(!r.ok)throw new Error('HTTP '+r.status);const s=await r.json();\n"
            + "$('ver').textContent='v'+s.version;$('sub').textContent=s.instanceId+' · '+s.platform+' · '+s.osName+' ('+s.arch+') · Java '+s.javaVersion;\n"
            + "$('tps').textContent=s.tps.toFixed(2)+' / '+s.mspt.toFixed(1)+'ms';$('players').textContent='在线 '+s.players+' 人 · 模式 '+s.mode;\n"
            + "$('cpu').textContent=s.processCpuCores.toFixed(2)+' 核';$('cpuSub').textContent='整机 '+s.systemCpuLoadPct.toFixed(0)+'% · 内存 '+s.memoryUsedMb+'/'+s.memoryTotalMb+' MB · 堆 '+s.heapUsedMb+'/'+s.heapMaxMb+' MB · GC '+s.gcPauseMsPerSec.toFixed(1)+'ms/s';\n"
            + "$('cores').textContent=s.assignedCount+' 核';$('aff').textContent='掩码 '+s.assignedMaskHex+' · 亲和 '+(s.affinitySupported?s.currentAffinityHex:'不支持');\n"
            + "$('role').textContent=s.coordinator?'协调者':'成员';$('dir').textContent=s.coordinationDir;\n"
            + "$('pool').textContent='总逻辑核 '+s.logicalCores+' · 物理核 '+(s.physicalCores||'?')+' · SMT '+(s.smtEnabled?'是':'否')+' · 预留系统/非MC '+s.reservedLogicalCores+' · MC池 '+s.mcPoolLogical+' · 跑图='+(s.pregenActive?('是('+(s.pregenSource||'')+')'):'否')+' · 新区块/s '+(s.newChunkRate||0).toFixed(2)+' · 诊断：'+(s.bottleneck||'')+'；'+(s.allocationReason||'');\n"
            + "$('rows').innerHTML=s.instances.map(i=>'<tr><td><b>'+esc(i.id)+'</b></td><td>'+esc(i.platform)+' <span class=\"mini\">'+esc(i.os)+'</span></td><td>'+i.tps.toFixed(2)+' / '+i.mspt.toFixed(1)+'</td><td>'+i.cpuCores.toFixed(2)+'</td><td>'+i.coreCount+' 核 <span class=\"pill v\">'+esc(i.cores||'--')+'</span></td><td>'+i.desiredCount+' 核</td><td class=\"mini\">'+esc(i.reason)+'</td></tr>').join('');\n"
            + "$('gpu').textContent=s.gpu.enabled?(s.gpu.available?('已检测到：'+(s.gpu.adapters||[]).join(' | ')+'；'+s.gpu.note):s.gpu.note):'配置已关闭显卡检测';\n"
            + "$('off').textContent='最后刷新 '+new Date().toLocaleTimeString();}catch(e){$('off').innerHTML='<span class=\"err\">无法连接：'+esc(e.message)+'</span>';}}\n"
            + "refresh();setInterval(refresh,2000);\n"
            + "</script></body></html>";
}