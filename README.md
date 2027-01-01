# FuyaoServerScheduler 3.0.6

纯 JAR 的 Minecraft 服务端 CPU 调度插件/模组：同一台机器上的多个 MC 实例通过共享协调目录互相检测、动态分配逻辑核；支持专属核、跑图高核、少核机器借核与超卖兜底。**没有 exe，没有桌面程序，不修改系统电源计划，不触碰其它进程。**

仓库：<https://github.com/mujiang68/better-server-scheduler>

## 两个 JAR

| 文件 | 适用 | 说明 |
| --- | --- | --- |
| `FuyaoServerScheduler-3.0.6.jar` | Paper / Spigot / Folia、Fabric、NeoForge 20.5+ | 通用版，内嵌 JNA 5.14.0；含 `plugin.yml`、`fabric.mod.json`、`META-INF/neoforge.mods.toml` |
| `FuyaoServerScheduler-Forge-3.0.6.jar` | Forge 1.20 – 26.4.1 | Forge 专版，不含 JNA，使用 Forge 自带 `com.sun.jna` 模块；含 `META-INF/mods.toml` |

> Forge 用户必须下载 `-Forge` 专版：通用版内嵌的 JNA 会与 Forge 的 `com.sun.jna` 模块冲突。

## 3.0.6 核心特性

- **多实例互相检测**：每个实例写心跳到同一个 `coordination-dir`，文件锁选出一个协调者，每 4 秒重算并写回各实例的分配（核心列表、掩码、专属核、原因）。
- **每服最低 2 核、平时最多 8 核**：`min-cores-per-instance=2`（代码强制不小于 2）；`max-cores-per-instance=8`（平时非跑图上限）；机器核不够时保底会自动退化为 1 核，绝不让实例分到 0 核。
- **跑图/新区块生成高核**：自动识别 Chunky 运行中（反射 `ChunkyAPI.isRunning`）或 `ChunkLoadEvent.isNewChunk()` 新区块速率达到 `pregen-chunk-rate-threshold`（默认 1.5/s）；跑图时放开到 `pregen-max-cores-per-instance=0`（自动按 MC 池，可超过平时 8 核），停止后保持 `pregen-hold-seconds=15` 秒再回落。
- **动态专属核归属**：每个实例维护自己的专属核（持久化到 `core-ownership.properties`），不再固定死每服 2 核。普通高负载实例每轮最多 +1 个专属核（上限平时上限 8）；跑图只临时借核，不把借来的核永久变成专属；持续低负载达到缩核延迟才释放回空闲池。
- **动态借核（核紧张时）**：给所有活跃实例留完最低配额后，平均剩余空闲核不足 1 核/服（`pool - n*minCores < n`）才判定核紧张；此时空闲低负载邻居可把超出 1 核的部分临时借给缺核/跑图实例，借出方至少留 1 核，专属归属不变。
- **核心相互挤兜底**：
  - 动态预留：小机器上预留核会自动缩减，保证 MC 池至少能每个活跃实例给 1 核（例：6 逻辑核开 5 服 → 预留 1、池 5、每服 1 核）。
  - 保底优先回收：新服加入满池时先保证所有实例最低配额，旧实例超出保底的专属核会被收回来让位。
  - 极端情况：实例数 > 逻辑核总数时，每个实例至少轮转分到 1 个共享逻辑核分时复用，不留 0 核实例。
- **防抖与稳定**：CPU 用进程 CPU 时间差分 + EWMA 平滑；缩核需每核利用率 < `shrink-utilization-threshold`（0.35）持续 `scale-down-delay-seconds`（60 秒）；绑核/协调分配日志 30 秒限频。
- **拓扑与平台**：Linux 读取 sysfs 识别物理核 / SMT，优先跨物理核分配；Windows 硬绑核（拓扑检测未实现，默认 `require-topology=true` 时跳过硬绑核）；macOS 仅监控记录不硬绑核。
- **本机状态页/API**：`http://127.0.0.1:18990/`、`/api/state`、`/api/health`，显示 TPS/MSPT、CPU、堆/GC、分配核、专属核 `ownedCores/ownedCount`、跑图状态、拓扑、显卡检测和所有活跃实例。
- **显卡**：只做只读发现（Windows 注册表、Linux DRM/NVIDIA、macOS system_profiler），无显卡时自动关闭；当前版本 `computeSupported=false`，不包含 GPU 计算内核，不能给跑图/新区块生成做显卡加速。

## 支持范围

- Paper / Spigot / Folia 1.20 – 26.4.1（`api-version: 1.20`，`folia-supported: true`）
- Fabric 1.20 – 26.4.1（建议安装 Fabric API）
- Forge 1.20 – 26.4.1（旧/新 EventBus 自动探测，必须用 `-Forge` 专版）
- NeoForge 20.5+ – 26.4.1
- 系统：Linux（拓扑识别 + 硬绑核）、Windows（硬绑核，默认等拓扑识别限制）、macOS（仅监控记录）
- 逻辑核按 `availableProcessors` 计数（例如 18 物理核 36 线程 = 36 逻辑核，上限 64）

## 安装

- Paper/Spigot/Folia：把 `FuyaoServerScheduler-3.0.6.jar` 放进 `plugins/`，配置 `plugins/FuyaoServerScheduler/config.yml`
- Fabric/NeoForge：把通用版 `FuyaoServerScheduler-3.0.6.jar` 放进 `mods/`，配置 `config/fuyaoserverscheduler.properties`
- Forge：把 `FuyaoServerScheduler-Forge-3.0.6.jar` 放进 `mods/`，配置 `config/fuyaoserverscheduler.properties`
- 同机多服：每服设置唯一 `instance-id`，并指向同一个 `coordination-dir`（留空默认使用系统临时目录下的 `fuyao-server-scheduler`）；同一目录只能保留当前版本的一个 `FuyaoServerScheduler-*.jar`。

## 配置项

| 键 | 默认 | 说明 |
| --- | --- | --- |
| `instance-id` | 空 → `instance-<PID>` | 实例唯一 ID |
| `mode` | `enforce` | `enforce` / `observe` / `paused` |
| `coordination-dir` | 空 → 临时目录 | 协调目录，同机多服必须一致 |
| `reserved-logical-cores` | `2` | 为系统/非 MC 预留的逻辑核数（小机器/实例多时自动缩减） |
| `min-cores-per-instance` | `2` | 每实例最低配额（强制 ≥2；核不够时自动降级为 1） |
| `max-cores-per-instance` | `8` | 平时（非跑图）单实例最多逻辑核 |
| `pregen-max-cores-per-instance` | `0` | 跑图/新区块生成时单实例上限，`0`=自动按 MC 池 |
| `mc-lag-tps-threshold` | `18.5` | 低 TPS 拉满阈值 |
| `mc-lag-mspt-threshold` | `45.0` | 高 MSPT 拉满阈值 |
| `headroom-factor` | `1.5` | CPU 需求放大系数 |
| `scale-down-delay-seconds` | `60` | 低负载持续多久才缩核/缩专属核 |
| `shrink-utilization-threshold` | `0.35` | 每核利用率低于此值才算低负载 |
| `pregen-boost-enabled` | `true` | 是否启用跑图高核模式 |
| `pregen-chunk-rate-threshold` | `1.5` | 每秒新区块数达到此值视为跑图 |
| `pregen-hold-seconds` | `15` | 跑图信号消失后保持高核的秒数 |
| `rebalance-seconds` | `4` | 重算间隔 |
| `heartbeat-seconds` | `2` | 心跳间隔 |
| `stale-seconds` | `10` | 心跳过期后释放其专属核 |
| `affinity-enabled` | `true` | 是否硬绑核 |
| `require-topology` | `true` | 未识别物理核/SMT 拓扑时拒绝硬绑核（安全默认） |
| `gpu.enabled` | `true` | 是否开启显卡只读检测 |
| `http.port` | `18990` | 状态页端口 |
| `http.bind` | `127.0.0.1` | 状态页监听地址 |

系统属性覆盖：`-Dfuyao.scheduler.config`、`.instanceId`、`.mode`、`.coordinationDir`、`.httpPort`。

## 边界与限制

- 纯 JAR 只控制当前 MC JVM 自身，不扫描/绑定非 MC 进程；不修改电源计划或 CPU governor
- 物理核/SMT 拓扑检测目前仅 Linux 实现；Windows/macOS 默认 `require-topology=true` 会跳过硬绑核
- macOS 仅监控记录，不能硬绑核
- 超过 64 逻辑核 / 多处理器组未做分组处理
- Fabric 未装 Fabric API 时拿不到 tick 事件（TPS 固定 20 / MSPT 0）
- Forge 必须用 `-Forge` 专版
- 当前不含 GPU 计算加速，显卡只读检测

## 构建与自测

Windows（PowerShell 7+）：

```powershell
cd plugin
.\fetch-deps.ps1
.\build.ps1
```

Linux（需要 JDK 17+，默认取 JDK21，可用 `JDK_BIN=...` 覆盖）：

```bash
cd plugin
bash ./build-linux.sh
```

产出 `FuyaoServerScheduler-3.0.6.jar` 与 `FuyaoServerScheduler-Forge-3.0.6.jar`；构建后自动运行 `SelfTest`。

GitHub Actions 在推送 `main`（改动 plugin/ 或 workflow）时自动构建并把双 JAR、配置示例、图标、SHA256SUMS 发布到 `v3.0.6` Release。
