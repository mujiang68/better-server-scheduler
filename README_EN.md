# FuyaoServerScheduler 3.0.0

A **pure-JAR** Minecraft server scheduler / optimization plugin & mod for **Paper/Spigot/Folia, Fabric, Forge and NeoForge**, supporting **Windows, Linux and macOS**, covering Minecraft **1.20 – 26.4.1**.

No `.exe`, no separate desktop program, never modifies Windows power plans. Drop the same JAR into `plugins/` or `mods/`.

Repository: <https://github.com/mujiang68/better-server-scheduler>

## Multi-threaded / SMT core warning (important)

- **Linux**: the plugin reads `/sys/devices/system/cpu/cpuX/topology/thread_siblings_list` to detect physical cores and SMT sibling threads. Allocation prefers one primary thread per physical core first, then SMT siblings, so two threads of the same physical core are not treated as two physical cores.
- **Windows / macOS**: physical-core / SMT topology detection is **not implemented yet**. With the default `require-topology: true`, CPU affinity is skipped with a warning when topology is unknown, to prevent pinning a multi-threaded CPU onto too few threads.
- **If you cannot confirm whether your CPU uses multi-threaded cores (SMT/hyper-threading), do not use the hard CPU-affinity optimization.** Keep `mode: observe` (record only) or `require-topology: true` so the plugin skips affinity automatically. Only set `require-topology: false` explicitly if you know the CPU has no SMT and accept the risk.

## Scope and honest boundaries

This is a **server JAR plugin/mod**, not an OS-level Windows process scheduler.

| Capability | Status |
| --- | --- |
| Collect per-instance TPS / MSPT / own CPU / memory / heap / GC / player count | Yes |
| Coordinate logical-core allocation across multiple MC instances on the same machine; add cores when TPS/MSPT is low | Yes |
| Remove the old hard 8-core cap (`max-cores-per-instance: 0` = auto) | Yes |
| Detect physical cores / SMT topology (Linux sysfs) and allocate primaries before siblings | Yes (Linux); Windows/macOS topology unknown → affinity skipped by default |
| Set affinity of the **current MC JVM process** (Windows / Linux) | Yes (JNA), subject to `require-topology` |
| macOS | Monitoring/allocation records only, no hard affinity |
| Reserve logical cores for other processes (excluded from the MC pool) | Yes |
| GC / heap metrics and bottleneck diagnosis in `/api/state` and status page | Yes |
| Detect a local GPU; auto-disable GPU flag when none is found | Yes (read-only discovery) |
| Scan or force-bind arbitrary non-MC processes | **No** (pure-JAR permission boundary) |
| Use GPU compute for terrain/map generation (Vulkan/OpenCL) | **No** (no native GPU compute kernel inside a pure-Java JAR) |
| Modify Windows power plans | **Never** |

## Features

- **One JAR, four loaders**: `plugin.yml` (Bukkit family), `fabric.mod.json`, `META-INF/mods.toml` (Forge variant), `META-INF/neoforge.mods.toml`.
- **Multi-instance coordination**: every instance writes heartbeats (TPS, MSPT, CPU, heap, GC, topology, bottleneck, etc.) into a shared coordination directory; a `coordinator.lock` file lock elects one coordinator, which assigns non-overlapping logical-core masks to all live instances.
- **Demand-based allocation with auto max**: `max-cores-per-instance` defaults to `0` (automatic: bounded only by the MC pool after reserving other instances' minimums). Lagging instances ask for the full available target; healthy instances request `ceil(smoothed CPU cores × headroom-factor)`; saturated instances only add one core rather than grabbing the whole pool; spare cores only go to instances actually above 85% utilization.
- **Topology-aware affinity**: Linux detects physical cores and SMT siblings; allocation uses primary threads first across physical cores, then SMT sibling threads. `require-topology: true` skips affinity when topology is unknown.
- **Server diagnostics**: heap used/max, GC pause ms/s, and a `bottleneck` classification (GC pressure / CPU saturation / single-thread-plugin-IO / healthy awaiting more cores / normal) exposed in `/api/state` and the status page.
- **Self affinity**: Windows `SetProcessAffinityMask`; Linux `sched_setaffinity` over `/proc/self/task`; restored to full mask on stop / `paused`.
- **Never touches power plans**.
- **Status page / JSON API**: e.g. `http://127.0.0.1:18990/`, `/api/state`, `/api/health`.
- **GPU discovery**: Windows registry `DriverDesc`, Linux `/sys/class/drm` and `/proc/driver/nvidia/gpus`, macOS `system_profiler`; virtual/remote display adapters are filtered out.

## Supported versions

| Loader / server | Versions | Entry point |
| --- | --- | --- |
| Paper / Spigot / Folia | 1.20 – 26.4.1 | `cn.mcfuyao.scheduler.bukkit.FuyaoServerSchedulerPlugin` |
| Fabric | 1.20 – 26.4.1 | `cn.mcfuyao.scheduler.fabric.FuyaoFabricMod` (Fabric API recommended for tick/player events) |
| Forge | 1.20 – 26.4.1 | `cn.mcfuyao.scheduler.forge.FuyaoForgeMod` (use the `-Forge` JAR) |
| NeoForge | 20.5+ – 26.4.1 | `cn.mcfuyao.scheduler.neoforge.FuyaoNeoForgeMod` |

Logical cores are counted as **logical processors** (e.g. 18 cores / 36 threads = 36 logical cores). Masks are capped at 64 logical cores per processor group.

## Install

- **Bukkit family**: place the JAR in `plugins/`; config is generated at `plugins/FuyaoServerScheduler/config.yml`.
- **Fabric / NeoForge**: place `FuyaoServerScheduler-3.0.0.jar` in `mods/`; config is generated at `config/fuyaoserverscheduler.properties`.
- **Forge**: place `FuyaoServerScheduler-Forge-3.0.0.jar` in `mods/`.
- For multiple instances on one machine: give every instance a unique `instance-id` and point them at the **same** `coordination-dir`.

Example (`config.yml`):

```yaml
instance-id: "survival"
mode: "enforce"
coordination-dir: ""
reserved-logical-cores: 2
min-cores-per-instance: 1
max-cores-per-instance: 0   # 0 = auto (no 8-core cap); >0 = explicit cap
mc-lag-tps-threshold: 18.5
mc-lag-mspt-threshold: 45.0
headroom-factor: 1.5
rebalance-seconds: 4
heartbeat-seconds: 2
stale-seconds: 10
affinity-enabled: true
require-topology: true
gpu:
  enabled: true
http:
  port: 18990
  bind: "127.0.0.1"
```

System-property overrides: `-Dfuyao.scheduler.config`, `.instanceId`, `.mode`, `.coordinationDir`, `.httpPort`.

## Build

Windows (JDK 17+, PowerShell 7+):

```powershell
cd plugin
.\fetch-deps.ps1
.\build.ps1
```

Linux (JDK 17+; defaults to `/usr/lib/jvm/java-21-openjdk-amd64/bin`, override with `JDK_BIN`):

```bash
cd plugin
bash ./build-linux.sh
```

Outputs: `plugin/release/FuyaoServerScheduler-3.0.0.jar`, `plugin/release/FuyaoServerScheduler-Forge-3.0.0.jar`, `config.example.properties`, `config.example.yml`. The build runs `cn.mcfuyao.scheduler.core.SelfTest` automatically.

The GitHub Actions workflow rebuilds and updates the `v3.0.0` Release when `plugin/` changes.

## Limitations

- No control over non-MC processes; `reserved-logical-cores` only keeps MC instances away from those cores.
- Physical-core / SMT topology detection is currently Linux-only; Windows/macOS skip hard affinity by default (`require-topology: true`).
- No real GPU compute acceleration; `gpu.computeSupported` is always `false`.
- macOS has no hard-affinity path; allocation is recorded only.
- Without Fabric API, Fabric falls back to no tick metrics (TPS 20 / MSPT 0) and only CPU-based allocation works.
- Machines with more than 64 logical cores / multiple Windows processor groups need extra group handling.
- The old `v1.1.3` `FuyaoScheduler.exe` is legacy and not part of v3.0.0.

## License

MIT. See `LICENSE`.
