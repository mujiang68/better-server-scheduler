# Better Server Scheduler · FuyaoScheduler

An open-source **Windows CPU / GPU resource scheduler for Minecraft server clusters**. It isolates non-Minecraft processes into a dedicated logical-CPU pool, dynamically distributes the remaining logical CPUs across Minecraft server instances based on CPU load plus reported TPS/MSPT, and coordinates background GPU worker processes — **without ever changing the Windows power plan**.

- Chinese name: 更好的服务器处理器调配
- Components: **FuyaoScheduler 1.1.3** (Windows desktop service/CLI + local dashboard) and **FuyaoLoadReporter 2.0.1** (single-JAR multi-loader server plugin/mod)
- License: MIT
- Repository: https://github.com/mujiang68/better-server-scheduler

> This is an operating-system-level scheduler. It is **not** a cheat, game-rule modifier, server injector, or JVM/JAR patcher. It does not restart Minecraft instances or modify the Windows power plan.

## Features

### Dynamic logical-CPU scheduling (`scheduleMode: "dynamic"`)

- Scans all processes every second and binds non-Minecraft processes to the highest-numbered logical-CPU pool.
- The non-MC pool scales along the configurable ladder `[2, 4, 6, 8]` logical CPUs with anti-flap debounce.
- **MC pool = all logical CPUs − non-MC pool**, shared exclusively by managed Minecraft instances.
- Each running instance has a guaranteed minimum of 1 logical CPU and a configurable maximum of 8.
- Rebalancing runs every 4 seconds (or immediately when the running instance set changes):
  - desired CPUs = `clamp(ceil(smoothed_cpu_cores × 1.5), min, max)`
  - idle instances stay at 1 CPU; unused CPUs stay free instead of being pushed to idle servers.
- **Automatic lag boost:** when a fresh report shows TPS < 18.5 or MSPT > 45 ms, that instance is raised to its per-instance maximum, subject to the MC pool size and other instances' 1-CPU minimums.
- **Never touches the Windows power plan.** Balanced / Power Saver / High Performance stays exactly as configured by the owner.
- Allocation is measured in **logical CPUs (hardware threads)**, not physical cores: 8 logical CPUs on an SMT CPU may be 4 physical cores.

### GPU coordination

- Reads whole-GPU and per-process utilization from Windows PDH `\GPU Engine(*)\Utilization Percentage`; unavailable counters degrade gracefully and do not break CPU scheduling.
- Background GPU worker processes (default examples: `fuyao-gpu-height`, `lumenwright`; configurable):
  - follow the non-MC pool in dynamic mode, or `gpu.workerPhysicalCores` in fixed-group mode;
  - run at `BelowNormal` priority;
  - are coordinated by `maxConcurrentWorkers` and `timeSliceSeconds`, using suspend/resume for rotation when multiple workers compete.
- Optional Windows Graphics Settings "High performance" preference (`UserGpuPreferences` registry value; **not** a power-plan change). Set `gpu.preferHighPerformance: false` to disable.
- Local GPU lease API (`/api/gpu/acquire`, `/release`, `/renew`, `/lease`) lets server-side plugins or GPU workers reserve the GPU; background workers are suspended while a lease is granted.
- No GPU, or GPU features not needed? Set `gpu.enabled: false`.

### FuyaoLoadReporter — one JAR for all loaders

| Platform | Versions | Notes |
| --- | --- | --- |
| Paper / Spigot / Leaf / Luminol / Folia | 1.20–26.4.1 | Bukkit entry point; Folia marked supported; reads TPS/MSPT reflectively |
| Fabric | 1.20–26.4.1 | Server mod; requires Fabric API |
| Forge | 1.20.1–26.4.1 | Legacy `IEventBus` on 1.20–1.21.x; new EventBus adapter loaded reflectively on 1.21.11+ / 26.x |
| NeoForge | 1.20.2–26.4.1 | Dual metadata for 1.20.2–1.20.4 and 1.20.5–26.4.1 |

Reports `instanceId`, TPS, MSPT and player count every 2 seconds to `POST /api/mc/report` with a shared token. No commands, no permissions, no player data stored. Compatible with Java 17 (core + NeoForge entry) and Java 21 (Forge new EventBus adapter only).

## Quick start

### 1. Run the Windows scheduler

Requirements: Windows 10/11 x64 and .NET 10 Runtime (or build with `scheduler/build.ps1 -SelfContained`).

Download `FuyaoScheduler.exe`, `dashboard.html` and `config.example.json` from the GitHub Releases page into e.g. `C:\FuyaoScheduler`, then:

```powershell
# Inspect CPU topology and running Java processes (read-only)
.\FuyaoScheduler.exe plan

# Edit config.json: set reportToken, instance ids and ports, GPU options
# Read-only self-test (does not bind processes or change the power plan)
.\FuyaoScheduler.exe selftest

# Install as a SYSTEM scheduled task and start (admin shell)
.\FuyaoScheduler.exe install --config C:\FuyaoScheduler\config.json
```

Open the local dashboard at `http://127.0.0.1:18990/`. It binds to loopback only.

```powershell
.\FuyaoScheduler.exe status
.\FuyaoScheduler.exe revert
.\FuyaoScheduler.exe uninstall --config C:\FuyaoScheduler\config.json
```

Start with `mode: "observe"` while validating instance matching and pool behavior, then switch to `"enforce"`.

### 2. Install FuyaoLoadReporter

1. Set a long random `reportToken` and unique instance `id`s (e.g. `lobby`, `survival`) in the scheduler config.
2. Put `FuyaoLoadReporter-2.0.1.jar` into `plugins/` (Bukkit family) or `mods/` (Fabric/Forge/NeoForge).
3. Configure the generated file:
   - Bukkit family: `plugins/FuyaoLoadReporter/config.yml`
   - Fabric/Forge/NeoForge: `config/fuyaoloadreporter.properties`

```yaml
instance-id: "lobby"
endpoint: "http://127.0.0.1:18990/api/mc/report"
token: "same-as-scheduler-reportToken"
interval-seconds: 2
```

4. Restart the Minecraft instance. TPS, MSPT and player count should appear on the dashboard.

## Key configuration

See `scheduler/config.example.json` and the Chinese README for the complete reference.

| Key | Example | Meaning |
| --- | --- | --- |
| `mode` | `enforce` | `enforce` / `observe` / `paused` |
| `scheduleMode` | `dynamic` | `dynamic` all-machine allocation, or `group` fixed groups with core borrowing |
| `webPort` | `18990` | Local dashboard/API port (loopback only) |
| `reportToken` | placeholder | Shared secret between scheduler and reporter; change before deployment |
| `instances[].tcpPorts` / `udpPorts` / `jarRegex` | — | How Java server processes are identified |
| `gpu.enabled` | `true` | Disable for machines without a GPU |
| `gpu.workerProcessNames` | `fuyao-gpu-height`, `lumenwright` | Background GPU worker executable names (without `.exe`) |
| `dynamic.nonMcLogicalLadder` | `[2, 4, 6, 8]` | Non-MC pool size ladder (clamped to the machine's logical CPU count) |
| `dynamic.mcMinLogicalPerInstance` / `mcMaxLogicalPerInstance` | `1` / `8` | Per-instance logical CPU floor/cap |
| `dynamic.mcLagTpsThreshold` / `mcLagMsptThreshold` | `18.5` / `45` | Lag thresholds that trigger immediate boost to the instance cap |

Security note: the HTTP server binds to `127.0.0.1` only and has no remote authentication. Do not port-forward or expose it to untrusted networks.

## Build from source

```powershell
# Scheduler (.NET 10 SDK)
cd scheduler
.\build.ps1

# Reporter (JDK 21+; downloads the 6 Maven dependencies automatically)
cd ..\reporter
.\fetch-deps.ps1
.\build.ps1
```

The reporter build downloads its six compile-time jars from the official PaperMC, FabricMC and Forge Maven repositories, compiles core/Bukkit/Fabric/Forge-legacy/NeoForge entries to Java 17 bytecode and the Forge new-EventBus adapter to Java 21 bytecode. Tiny compile-time `@Mod` annotation stubs keep the Forge 1.20.1 and NeoForge entries at Java 17 without bundling the stub classes.

## Compatibility and validation

- Scheduler validated on Windows with a 12-core / 24-thread CPU, AMD RX 470 and multiple Paper/Leaf/Geyser instances; `selftest` passed 11/11 checks.
- Reporter 2.0.1 JAR contents and bytecode versions verified (Java 17 core entries, Java 21 Forge new-EventBus adapter).
- Scheduler is Windows-only by design (Win32 process affinity, PDH, Task Scheduler). The reporter is plain Java and platform-independent.

## Known limitations

- Loopback-only dashboard/API with no built-in remote auth or TLS.
- Binding "all non-MC processes" may encounter protected system processes; those are skipped and counted. Use `dynamic.leaveUnboundProcessNames` or `dynamic.nonMcIncludeProcessNames`.
- CPU / GPU worker scheduling and GPU lease coordination only; no VRAM partitioning, no memory limit enforcement, no JVM flag edits, no server restarts.
- Power Saver core parking may still limit heavily multithreaded MC performance; the scheduler intentionally does not change the power plan.

## AI disclosure

Requirements, testing and acceptance were done by the author; code and documentation were written in collaboration with an AI coding assistant under the author's direction. The repository icon is a simple geometric graphic drawn with code; it contains no generative-AI imagery.

## License

MIT © 2026 Fuyao (mujiang68). See [LICENSE](LICENSE).
