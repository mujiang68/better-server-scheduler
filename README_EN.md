# FuyaoServerScheduler 3.0.6

Pure-JAR Minecraft server CPU scheduler plugin/mod for Paper/Spigot/Folia, Fabric, Forge and NeoForge. Multiple server instances on one machine coordinate through a shared directory and dynamically allocate logical CPU cores (dedicated cores, chunk-generation boost, tight-machine borrowing and oversubscription fallback). No executable, no desktop app, no power-plan changes, and no control over non-MC processes.

Repository: <https://github.com/mujiang68/better-server-scheduler>

## Two JARs

- `FuyaoServerScheduler-3.0.6.jar` — Paper/Spigot/Folia, Fabric, NeoForge 20.5+ (universal build with embedded JNA 5.14.0)
- `FuyaoServerScheduler-Forge-3.0.6.jar` — Forge 1.20–26.4.1 (Forge-specific build without embedded JNA)

Forge users must use the `-Forge` JAR to avoid a JPMS split-package conflict with Forge's bundled JNA.

## Key behavior

- **Minimum 2 logical cores per instance, normal cap 8**: `min-cores-per-instance=2` is enforced; `max-cores-per-instance=8` caps normal play. On tiny machines the floor degrades to 1 core per instance instead of starving an instance.
- **Pre-generation boost**: detects Chunky via reflection (`ChunkyAPI.isRunning`) or new-chunk rate from `ChunkLoadEvent.isNewChunk()` (default threshold 1.5 chunks/s). While pre-generating the instance may use up to `pregen-max-cores-per-instance=0` (auto: whole MC pool minus other instances' floors); after the signal stops it keeps boosted cores for 15 s.
- **Dynamic dedicated cores**: ownership is persisted in `core-ownership.properties`. Busy normal-play instances grow by at most +1 dedicated core per rebalance (capped at the normal maximum); pre-generation borrows temporarily and never permanently claims cores; sustained low utilization shrinks ownership back to the floor.
- **Dynamic borrowing**: borrowing is considered only when `pool - activeInstances * minCores < activeInstances` (less than one spare core per instance after floors). Idle low-utilization neighbors may lend cores above 1, keeping their dedicated ownership.
- **Oversubscription fallback**: reserved cores shrink dynamically so every active instance gets at least 1 core; when a new instance joins a full pool, floors are protected first and surplus dedicated cores are reclaimed; if instances outnumber logical cores, each gets at least 1 shared core in round-robin.
- **Stability**: CPU usage uses process CPU-time delta + EWMA; scale-down requires low per-core utilization (<0.35) for 60 s; bind/rebalance logs are rate-limited to 30 s.
- **Status page/API**: `http://127.0.0.1:18990/`, `/api/state`, `/api/health`; includes `ownedCores/ownedCount`, pre-generation state, topology and bottleneck diagnostics.
- **GPU**: read-only detection only (`computeSupported=false`). No GPU compute kernels are bundled yet.

## Supported platforms

- Paper / Spigot / Folia 1.20–26.4.1
- Fabric 1.20–26.4.1 (Fabric API recommended)
- Forge 1.20–26.4.1 (use `-Forge` JAR)
- NeoForge 20.5+–26.4.1
- Linux: topology detection + hard affinity; Windows: hard affinity (topology detection not implemented, default `require-topology=true` skips binding); macOS: monitoring/allocation records only
- Up to 64 logical cores

## Install

- Paper/Spigot/Folia: put `FuyaoServerScheduler-3.0.6.jar` into `plugins/`
- Fabric/NeoForge: put the universal JAR into `mods/`
- Forge: put `FuyaoServerScheduler-Forge-3.0.6.jar` into `mods/`
- For multi-instance hosts: set a unique `instance-id` per server and point every server at the same `coordination-dir`.

## Configuration

See `config.yml` / `config.example.properties` for the full annotated list. Main keys: `reserved-logical-cores=2`, `min-cores-per-instance=2`, `max-cores-per-instance=8`, `pregen-max-cores-per-instance=0`, `pregen-boost-enabled=true`, `pregen-chunk-rate-threshold=1.5`, `pregen-hold-seconds=15`, `scale-down-delay-seconds=60`, `shrink-utilization-threshold=0.35`, `rebalance-seconds=4`, `heartbeat-seconds=2`, `stale-seconds=10`, `affinity-enabled=true`, `require-topology=true`.

## Limitations

- Only controls the current MC JVM's own affinity.
- CPU topology detection is implemented on Linux only.
- macOS cannot hard-bind CPU affinity.
- GPU section is detection-only; no GPU acceleration for world/chunk generation yet.
- Fabric without Fabric API cannot read tick events (TPS stays 20 / MSPT 0).

## Build & self-test

```powershell
cd plugin
.\fetch-deps.ps1
.\build.ps1
```

```bash
cd plugin
bash ./build-linux.sh
```

Outputs `FuyaoServerScheduler-3.0.6.jar` and `FuyaoServerScheduler-Forge-3.0.6.jar` and runs `SelfTest`. Pushing changes under `plugin/` or the workflow to `main` builds and publishes the `v3.0.6` GitHub Release.
