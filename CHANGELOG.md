# CHANGELOG

## 3.0.6 — 2027-01-01

- **极小机器动态预留**：当 `total - reserved < min(活跃实例数, total)` 时自动减少预留，保证 MC 池至少能给每个活跃实例 1 个核。6 逻辑核开 5 个服：预留自动降为 1，池 5 核，每服 1 核，不再出现 0 核实例。
- **保底优先回收**：专属核分配改为先保证所有实例（含新加入实例）的最低配额，再分配动态超额专属核；新服加入满池时先回收旧实例超过保底的专属核让位。
- **极端共享核心兜底**：实例数 > 逻辑核总数时，每实例至少轮转分到 1 个共享逻辑核分时复用，绝不留 0 核实例。
- **ServerSchedulerCore**：`poolForOrder` 与 `/api/state` 的 `reservedLogicalCores/mcPoolLogical` 同步按活跃实例数动态收敛。
- **SelfTest 新增**：6 logical/5 servers 每服 1 核互不重叠；12 logical/5 servers 高负载服借到 6 核、空闲邻居各 1 核；拥挤池新服拿保底 2 核、旧服超额回收；7 instances > 6 logical 共享轮转每服 1 核。

## 3.0.5 — 2027-01-01

- **专属核配额动态化**：新实例先拿最低配额（默认 2 核）；非跑图实例若持续需要更多且实际分配高于专属数，每轮最多 +1 专属核，直到 CPU 需求值或平时上限 8；跑图只临时借核，不永久扩专属；持续低负载达到缩核延迟后缩回最低配额。
- **借核判定动态化**：去掉固定“平均不足 4 核”阈值，改为 `pool - n*minCores < n`（给所有活跃实例留足最低配额后平均空闲核不足 1 核/服）才算核紧张；活跃实例数或池大小变化自动重判。
- **SelfTest 新增**：dynamic grow（2→3 核专属）、pregen no-permanent-grow（跑图借到 16 核专属仍 2 核）、dynamic shrink（4→2 核）。

## 3.0.4 — 2027-01-01

- **专属核稳定归属**：协调者把每实例专属核持久化到 `core-ownership.properties`，扩核/新服加入不挤走其他实例专属核；状态页与 `assign-*.properties` 增加 `ownedCores/ownedCount`。
- **X99 实机验证**：6 个运行服全部加载，专属核互不重叠；启动高峰临时用空闲核，空闲后保持各自专属核。

## 3.0.3 — 2027-01-01

- **每服最低 2 核、平时最多 8 逻辑核、跑图可超 8 核**：`min-cores-per-instance=2`（代码强制≥2）；`max-cores-per-instance=8`（旧配置 0 也按 8）；新增 `pregen-max-cores-per-instance=0`（自动按 MC 池，跑图不受 8 核限制）。
- 跑图结束后收回超过平时上限的核心；保留 60 秒缩核防抖与日志限频。

## 3.0.2 — 2027-01-01

- **跑图/新区块生成高核模式**：Bukkit 反射 `ChunkyAPI.isRunning(world)`，并监听 `ChunkLoadEvent` 的 `isNewChunk()` 统计新区块速率/EWMA；`pregenActive/pregenSource/chunkyRunning/newChunkRateEwma` 进入心跳、`/api/state` 与状态页。
- 配置新增 `pregen-boost-enabled=true`、`pregen-chunk-rate-threshold=1.5`、`pregen-hold-seconds=15`。

## 3.0.1 — 2027-01-01

- **修复 CPU 假尖峰与反复绑核刷日志**：CPU 改用 `getProcessCpuTime()` 差分，已绑核时上限裁剪到 `assignedCount+0.25`；EWMA 真正平滑 `0.70*prev+0.30*raw` 不重置。
- 新增 `scale-down-delay-seconds=60`、`shrink-utilization-threshold=0.35`；绑核/协调分配日志 30 秒限频。

## 3.0.0 — 2026-12-28

- 纯 JAR 多加载器版本（Paper/Spigot/Folia、Fabric、Forge、NeoForge），支持 Minecraft 1.20–26.4.1。
- 双 JAR：通用版与 Forge 专版（避免 JNA JPMS split-package 冲突）。
- 多实例协调、TPS/MSPT 自适应、物理核/SMT 拓扑识别（Linux）、自身进程亲和性、状态页/API、显卡只读检测。
- 不修改 Windows 电源计划，不控制非 MC 进程。

## 1.1.3 — 2026-12-27（旧方案，历史）

- Windows 专用 `FuyaoScheduler.exe` + `FuyaoLoadReporter-2.0.1.jar`，已被 3.x 纯 JAR 方案取代。
