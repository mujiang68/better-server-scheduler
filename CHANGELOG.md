# CHANGELOG

## 3.0.0 修订 — 2026-12-31（取消 8 核上限 + SMT 拓扑识别 + 优化诊断）

- **取消单实例 8 核硬上限**：`max-cores-per-instance` 默认改为 `0`（自动，不设人为上限，按 MC 池扣除其它实例保底后的可用核数动态决定）；显式 `>0` 仍可设置上限。
- **修复自动上限下的过度分核**：CPU 饱和时只多要 1 核，不再直接拉满整个 MC 池；剩余核只给利用率确实高于 85% 的实例，空闲实例不会被塞一堆核。
- **物理核 / SMT 超线程拓扑识别**：新增 `CpuTopology`，Linux 读取 `/sys/devices/system/cpu/cpuX/topology/thread_siblings_list`，识别物理核数量、是否启用 SMT；分配时先给每个物理核分主线程，再分 SMT 兄弟线程，避免把同一物理核的两个线程拆给不同实例或误当独立物理核。X99（E5-2696 v3，18 物理核 36 线程）自测识别正确。
- **安全默认 `require-topology=true`**：Windows/macOS 目前未实现拓扑检测（Linux 支持），`require-topology=true` 时未识别拓扑会跳过 CPU 硬绑核并输出警告；README / Release 明确提示：无法确认是否多线程核心时不要使用硬绑核优化，可用 `mode: observe` 仅记录。
- **优化诊断能力**：心跳 / `/api/state` / 状态页新增堆内存（`heapUsedMb` / `heapMaxMb`）、GC 暂停（`gcPauseMsPerSec`）、瓶颈分类（`bottleneck`：GC/内存压力、CPU 饱和、单线程/插件/IO、健康待补核、正常）以及 `topologyDetected` / `physicalCores` / `smtEnabled` / `topologyDetail`。
- **Linux 构建脚本**：新增 `plugin/build-linux.sh`，在无 PowerShell 的 Linux 机器上编译并打包通用版 + Forge 专版双 JAR 并运行 SelfTest。
- **SelfTest 扩展**：覆盖默认 auto-max（低 TPS 实例可拿到 MC 池扣保底后的全部剩余核）、显式 max=8 兼容用例、CPU 拓扑识别与排序。
- **实机验证**：X99 Ubuntu 24.04 上 7 个 Bukkit 服（登录/生电/无规则/空岛/雪峰/创造/国战）在 0 人在线时重启加载，Linux 拓扑识别为 18 物理核 / 36 逻辑核、SMT=true；`/api/state` 已输出 `topologyDetected/physicalCores/smtEnabled/bottleneck`。修正过度分核的最终 JAR 已写入磁盘，运行中实例将在下次重启时加载。

## 3.0.0 修订 — 2026-12-31

- **修复 Forge 26.4.1 启动失败**：通用版内嵌 JNA 会让 Forge 的 JPMS 模块层出现 `Modules fuyaoserverscheduler and com.sun.jna export package com.sun.jna.ptr`。
  - 新增 `FuyaoServerScheduler-Forge-3.0.0.jar`（不含 JNA，使用 Forge 自带 JNA 模块，只含 `META-INF/mods.toml` 与 Forge/core 类）。
  - 通用版 `FuyaoServerScheduler-3.0.0.jar` 移除 `META-INF/mods.toml` 与 Forge 类，供 Paper/Spigot/Folia、Fabric、NeoForge 20.5+ 使用。
- **实机验证**：在 MSLX 三个模组测试实例上通过：
  - Fabric 1.20.1：`fuyaoserverscheduler 3.0.0` 加载，tick 事件注册 `tickStart=true tickEnd=true players=true`。
  - Forge 26.4.1：Forge 专版加载，调度状态显示 `platform=Forge`。
  - NeoForge 26.4.1：通用版加载，调度状态显示 `platform=NeoForge`。
  - 三个实例同时运行时共享协调者，分配核心互不重叠（如 0x1 / 0x6 / 0x8），其他系统进程亲和性保持全核 `0xFFFFFFFFF`。
- **构建**：`build.ps1` 一次产出通用版与 Forge 专版两个 JAR；SelfTest 改为检查通用版不含 `mods.toml`。
- **发布注意**：`v3.0.0` Release 更新为同时上传两个 JAR；Forge 用户必须下载 `-Forge` 文件。

## 3.0.0 — 2026-12-28

### 重大变更（Breaking）

- **产品形态从 Windows `.exe` + 上报插件重写为纯 JAR 服务端插件/模组**。
  - 不再需要 `FuyaoScheduler.exe`、不再需要桌面守护进程。
  - 单一 JAR 同时包含 Paper/Spigot/Folia 插件、Fabric 模组、Forge 模组、NeoForge 模组元数据。
  - 支持 Windows / Linux / macOS，覆盖 Minecraft 1.20 – 26.4.1。
- 旧 `v1.1.3` 的 `scheduler/`（C# 调度器）与 `reporter/` 源码已从当前主方案移除，仅在历史 Release 保留。

### 新增

- **多实例协调**：共享协调目录 + 心跳文件 + `coordinator.lock` 选主；同机多个 MC 实例按实例 ID 连续切分互不重叠的逻辑核掩码。
- **TPS/MSPT 自适应**：TPS < 18.5 或 MSPT > 45 时该实例直接拉满到 `max-cores-per-instance`；健康实例按平滑 CPU 核数 × `headroom-factor` 分配；空闲实例保底 1 核，不霸占全部核心。
- **自身进程亲和性**：Windows JNA `SetProcessAffinityMask`，Linux JNA `sched_setaffinity` 遍历 `/proc/self/task`；`observe` / `paused` 模式；停止时恢复全核。
- **不修改 Windows 电源计划**：继续遵守"节能不打扰"约束。
- **显卡发现与自动开关**：Windows 注册表、Linux DRM/NVIDIA、macOS `system_profiler`；过滤虚拟/远程显示适配器；无显卡时自动关闭 GPU 项；`computeSupported=false`（纯 Java 不含原生 GPU 计算）。
- **本机状态页/API**：`/`、`/api/state`、`/api/health`，默认 `127.0.0.1:18990`。
- **多加载器入口**：
  - Bukkit/Folia：`FuyaoServerSchedulerPlugin`（`api-version: 1.20`, `folia-supported: true`）
  - Fabric：`FuyaoFabricMod`（反射 + 动态代理订阅事件，兼容 1.20–26.x）
  - Forge：`FuyaoForgeMod` + `ForgeLegacyAdapter` + `Forge26Adapter`（旧/新 EventBus 自动探测）
  - NeoForge：`FuyaoNeoForgeMod`（`@Mod` + 反射订阅 `ServerTickEvent`）
- **JNA 5.14.0 内嵌**：JAR 解包打包多平台 `libjnidispatch`，运行时无需再下载。
- **构建自测**：`cn.mcfuyao.scheduler.core.SelfTest` 检查多加载器元数据、分配算法（低 TPS 拉满/健康分配/空闲保底/掩码不重叠）、显卡发现、JNA 自身亲和性。
- **GitHub Actions**：自动构建并发布 `v3.0.0` Release（仅纯 JAR 与配置文件）。

### 已知限制

- 纯 JAR 只能控制当前 MC JVM 自身，不能扫描/控制其它非 MC 进程；`reserved-logical-cores` 只是把预留核排除在 MC 池之外。
- 不包含 Vulkan/OpenCL/CUDA GPU 计算内核，跑图/新区块生成无法由本 JAR 调用显卡加速。
- macOS 仅监控记录，不能硬绑核；超过 64 逻辑核/多处理器组需额外按组处理。
- Fabric 未安装 Fabric API 时拿不到 tick 事件（TPS 固定 20 / MSPT 0）。
- 尚未在各版本真实服务端上逐一实机启动验证；构建与独立自测已通过，但 Forge/NeoForge/Fabric 具体版本组合请结合启动日志确认。

## 1.1.3 — 2026-12-27（旧方案，历史）

- Windows 专用 `FuyaoScheduler.exe`（C#/.NET 10 全机进程调度）+ `FuyaoLoadReporter-2.0.1.jar`（多加载器 TPS/MSPT/CPU 上报）。
- 支持非 MC 进程池与 MC 实例动态核心分配、TPS 过低拉满、不改电源计划、本机 Web 面板、GPU 计数器只读探测。
- 已被 3.0.0 纯 JAR 方案取代。
