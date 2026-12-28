# FuyaoServerScheduler 3.0.0

A **pure-JAR** Minecraft server scheduler plugin / mod for **Paper/Spigot/Folia, Fabric, Forge and NeoForge**, supporting **Windows, Linux and macOS**, covering Minecraft **1.20 – 26.4.1**.

No `.exe`, no separate desktop program. Drop the same JAR into `plugins/` or `mods/`.

Repository: <https://github.com/mujiang68/better-server-scheduler>

---

## Scope and honest boundaries

This is a **server JAR plugin/mod**, not an OS-level Windows process scheduler.

| Capability | Status |
| --- | --- |
| Collect per-instance TPS / MSPT / own CPU / memory / player count | Yes |
| Coordinate logical-core allocation across multiple MC instances on the same machine; add cores when TPS/MSPT is low | Yes |
| Set affinity of the **current MC JVM process** (Windows / Linux) | Yes (JNA) |
| macOS | Monitoring/allocation records only, no hard affinity |
| Reserve logical cores for other processes (excluded from the MC pool) | Yes |
| Detect a local GPU; auto-disable GPU flag when none is found | Yes (read-only discovery) |
| Scan or force-bind arbitrary non-MC processes | **No** (pure-JAR permission boundary) |
| Use GPU compute for terrain/map generation (Vulkan/OpenCL) | **No** (no native GPU compute kernel inside a pure-Java JAR) |
| Modify Windows power plans | **Never** |

> It solves: multiple MC servers on one machine competing for cores, a lagging server getting more of its own cores, and idle servers not hoarding cores. GPU support is discovery + auto on/off only; it does not pretend to run GPU compute.

---

## Features

- **One JAR, four loaders**: `plugin.yml` (Bukkit family), `fabric.mod.json`, `META-INF/mods.toml`, `META-INF/neoforge.mods.toml`.
- **Multi-instance coordination**: every instance writes heartbeats (TPS, MSPT, CPU, etc.) into a shared coordination directory; a `coordinator.lock` file lock elects one coordinator, which assigns non-overlapping logical-core masks to all live instances.
- **Demand-based allocation**: every instance keeps at least `min-cores-per-instance`; if TPS < 18.5 or MSPT > 45 an instance asks for `max-cores-per-instance`; healthy instances request `ceil(smoothed CPU cores × headroom-factor)`.
- **Self affinity**: Windows `SetProcessAffinityMask`; Linux `sched_setaffinity` over `/proc/self/task`; restored to full mask on stop / `paused`.
- **Never touches power plans**.
- **Status page / JSON API**: coordinator serves `http://127.0.0.1:18990/`, `/api/state`, `/api/health`.
- **GPU discovery**: Windows registry `DriverDesc`, Linux `/sys/class/drm` and `/proc/driver/nvidia/gpus`, macOS `system_profiler`; virtual/remote display adapters are filtered out.

---

## Supported versions

| Loader / server | Versions | Entry point |
| --- | --- | --- |
| Paper / Spigot / Folia | 1.20 – 26.4.1 | `cn.mcfuyao.scheduler.bukkit.FuyaoServerSchedulerPlugin` |
| Fabric | 1.20 – 26.4.1 | `cn.mcfuyao.scheduler.fabric.FuyaoFabricMod` (Fabric API recommended for tick/player events) |
| Forge | 1.20 – 26.4.1 | `cn.mcfuyao.scheduler.forge.FuyaoForgeMod` (legacy `EVENT_BUS` for 1.20–1.21.x, new EventBus adapter compiled for Java 21 for 1.21.11+/26.x) |
| NeoForge | 1.20.2 – 26.4.1 | `cn.mcfuyao.scheduler.neoforge.FuyaoNeoForgeMod` |

Logical cores are counted as **logical processors** (e.g. 4 cores / 8 threads = 8 logical cores). Masks are capped at 64 logical cores per processor group.

---

## Install

- **Bukkit family**: place the JAR in `plugins/`; config is generated at `plugins/FuyaoServerScheduler/config.yml`.
- **Fabric / Forge / NeoForge**: place the JAR in `mods/`; config is generated at `config/fuyaoserverscheduler.properties`.
- For multiple instances on one machine: give every instance a unique `instance-id` and point them at the **same** `coordination-dir`.

Example (`config.yml`):

```yaml
instance-id: "survival"
mode: "enforce"
coordination-dir: "G:/fuyao-scheduler"
reserved-logical-cores: 2
min-cores-per-instance: 1
max-cores-per-instance: 8
mc-lag-tps-threshold: 18.5
mc-lag-mspt-threshold: 45.0
headroom-factor: 1.5
rebalance-seconds: 4
heartbeat-seconds: 2
stale-seconds: 10
affinity-enabled: true
gpu:
  enabled: true
http:
  port: 18990
  bind: "127.0.0.1"
```

System-property overrides: `-Dfuyao.scheduler.config`, `.instanceId`, `.mode`, `.coordinationDir`, `.httpPort`.

---

## Build

Requires JDK 17+ (`JAVA_HOME`) and PowerShell 7+:

```powershell
cd plugin
.\fetch-deps.ps1
.\build.ps1
```

Outputs: `plugin/release/FuyaoServerScheduler-3.0.0.jar`, `config.example.properties`, `config.example.yml`.

The build compiles core + Bukkit/Fabric with `--release 17`, Forge legacy adapter + NeoForge entry with `--release 17`, `Forge26Adapter` with `--release 21`, embeds JNA 5.14.0 with native libraries for Windows/Linux/macOS, then runs `cn.mcfuyao.scheduler.core.SelfTest`.

---

## Limitations

- No control over non-MC processes; `reserved-logical-cores` only keeps MC instances away from those cores.
- No real GPU compute acceleration; `gpu.computeSupported` is always `false`.
- macOS has no hard-affinity path; allocation is recorded only.
- Without Fabric API, Fabric falls back to no tick metrics (TPS 20 / MSPT 0) and only CPU-based allocation works.
- Machines with more than 64 logical cores / multiple Windows processor groups need extra group handling.
- The old `v1.1.3` `FuyaoScheduler.exe` is legacy and not part of v3.0.0.

## License

MIT. See `LICENSE`.
