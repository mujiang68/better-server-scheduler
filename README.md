# FuyaoServerScheduler 3.0.0

> 一个 **纯 JAR** 的 Minecraft 服务端调度插件 / 模组：同时支持 Bukkit 系（Paper / Spigot / Folia）与 Fabric / Forge / NeoForge，支持 Windows / Linux / macOS，覆盖 Minecraft **1.20 – 26.4.1**。

不需要任何 `.exe`，不需要单独安装桌面程序。把同一个 JAR 丢进 `plugins/` 或 `mods/` 就能用。

仓库：<https://github.com/mujiang68/better-server-scheduler>

---

## 先看边界（很重要）

这个项目是**服务端 JAR 插件/模组**，不是 Windows 系统级进程调度器。它能做和不能做的事如下：

| 能力 | 状态 |
| --- | --- |
| 采集每个 MC 实例的 TPS / MSPT / 自身 CPU / 内存 / 在线人数 | 支持 |
| 同机多个 MC 实例互相协调逻辑核分配，TPS/MSPT 过低自动加核 | 支持 |
| 调整**当前 MC 实例自己的 JVM 进程**的逻辑核亲和性（Windows / Linux） | 支持（JNA） |
| macOS 自动识别并记录分配 | 支持（仅监控/记录，不硬绑核） |
| 为本机其它进程预留逻辑核（只是 MC 池不占用这些核） | 支持 |
| 检测本机显卡；检不到自动关闭 GPU 项 | 支持（只读发现） |
| 控制任意非 MC 进程、扫描全机进程并强制绑核 | **不支持**（纯 JAR 权限边界） |
| 调用显卡执行跑图 / 区块生成 / Vulkan / OpenCL 计算 | **不支持**（纯 Java JAR 不含原生 GPU 计算内核） |
| 修改 Windows 电源计划 | **永不修改**（保持系统/用户现有计划，比如节能） |

> 结论：它解决的是"同机多个 MC 服互相抢核、单个服卡顿拉满自己的核、空闲服不霸占核"的问题，而不是接管整台 Windows 的调度器。显卡部分目前只做发现和自动开关，不会假装能跑 GPU 计算。

---

## 功能特性

- **单 JAR 多加载器**：同一份 `FuyaoServerScheduler-3.0.0.jar` 同时包含
  - `plugin.yml`：Paper / Spigot / Folia 插件
  - `fabric.mod.json`：Fabric 模组（服务端）
  - `META-INF/mods.toml`：Forge 模组
  - `META-INF/neoforge.mods.toml`：NeoForge 模组
- **多实例协调**：每个 MC 实例向共享协调目录写心跳（TPS、MSPT、CPU 占用等），通过 `coordinator.lock` 文件锁选出一个协调者，给所有存活实例生成互不重叠的逻辑核掩码。
- **按需分配**：每个实例至少保底 `min-cores-per-instance`；TPS 低于 `18.5` 或 MSPT 高于 `45` 时直接拉满到 `max-cores-per-instance`；健康实例按平滑后的 CPU 核数和 `headroom-factor` 分配。
- **自身亲和性**：Windows 通过 JNA 调用 `SetProcessAffinityMask`，Linux 通过 JNA 调用 `sched_setaffinity` 遍历 `/proc/self/task` 所有线程；停止或 `paused` 时恢复全核。
- **不改电源计划**：代码里没有任何修改 Windows 电源计划的调用。节能计划照常生效。
- **状态页 / JSON API**：协调者在本机 `http://127.0.0.1:18990/` 提供内联 HTML 面板，`/api/state` 和 `/api/health` 返回 JSON。
- **显卡发现**：Windows 注册表 `DriverDesc`、Linux `/sys/class/drm` + `/proc/driver/nvidia/gpus`、macOS `system_profiler SPDisplaysDataType`；自动过滤远程桌面/虚拟显示适配器（如 Microsoft Remote Display、GameViewer、Parsec、VirtualBox 等）。

---

## 支持范围

| 加载器 / 服务端 | 版本 | 入口 | 备注 |
| --- | --- | --- | --- |
| Paper / Spigot / Folia | 1.20 – 26.4.1 | `cn.mcfuyao.scheduler.bukkit.FuyaoServerSchedulerPlugin` | `api-version: 1.20`，Folia 声明支持；TPS/MSPT 用反射读取，读不到或 Folia 上以 1 tick 任务估算兜底 |
| Fabric | 1.20 – 26.4.1 | `cn.mcfuyao.scheduler.fabric.FuyaoFabricMod` | 建议安装 Fabric API 以获取 tick 与玩家进出事件；没有 Fabric API 时仍可运行但 TPS/MSPT 统计不完整 |
| Forge | 1.20 – 26.4.1 | `cn.mcfuyao.scheduler.forge.FuyaoForgeMod` | 1.20–1.21.x 走旧 `EVENT_BUS`；1.21.11+/26.x 走新 EventBus（Java 21 字节码适配，按运行时探测选择） |
| NeoForge | 1.20.2 – 26.4.1 | `cn.mcfuyao.scheduler.neoforge.FuyaoNeoForgeMod` | 使用 `@Mod("fuyaoserverscheduler")` 通用入口并反射订阅 tick 事件 |

操作系统：

- Windows x64 / x86：支持硬绑核（JNA 内置 `libjnidispatch`）
- Linux x64 / arm64 等：支持硬绑核（JNA 内置对应 `.so`）
- macOS x64 / arm64：可运行、可监控、可写心跳，但系统不提供硬绑核 API，自动降级为"仅记录分配"

> 八核是物理八核还是逻辑八核？程序按 **逻辑处理器** 计数，也就是 Windows 任务管理器里的"逻辑处理器"数。例如 8 核 16 线程会看到 16 个逻辑核；本插件按逻辑核切分和设置亲和性掩码。

---

## 安装

### Paper / Spigot / Folia

1. 把 `FuyaoServerScheduler-3.0.0.jar` 放进服务端 `plugins/` 目录。
2. 启动一次服务端，生成 `plugins/FuyaoServerScheduler/config.yml`。
3. 修改配置后重启（或重载插件）。

### Fabric / Forge / NeoForge

1. 把 `FuyaoServerScheduler-3.0.0.jar` 放进服务端 `mods/` 目录。
2. Fabric 建议同时安装 Fabric API（`fabric-api`）。
3. 启动一次服务端，生成 `config/fuyaoserverscheduler.properties`。
4. 修改配置后重启。

> 同一个 JAR 可以同时放在 `plugins/` 和 `mods/`，只会被对应加载器识别。不要把它当客户端模组使用。

---

## 群服配置示例（同机多实例）

同机多个 MC 服要互相协调，必须满足两点：

1. 每个服 `instance-id` 唯一（例如 `survival`、`war`、`creative`）；
2. 所有服指向**同一个** `coordination-dir`（默认是 `java.io.tmpdir/fuyao-server-scheduler`，建议显式指定，避免不同启动用户临时目录不一致）。

Windows 示例（`plugins/FuyaoServerScheduler/config.yml`）：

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

另一个实例只改 `instance-id: "war"`，其余 `coordination-dir` 保持一致。`http.port` 每个实例可以相同（只有协调者会绑定成功，其它实例自动跳过）或分别填写不同端口。

Linux 示例：

```yaml
instance-id: "survival"
coordination-dir: "/opt/fuyao-scheduler"
```

模组配置（`config/fuyaoserverscheduler.properties`）键名相同，只是用 `.` 分层：

```properties
instance-id=survival
coordination-dir=G:/fuyao-scheduler
mode=enforce
reserved-logical-cores=2
min-cores-per-instance=1
max-cores-per-instance=8
mc-lag-tps-threshold=18.5
mc-lag-mspt-threshold=45.0
headroom-factor=1.5
rebalance-seconds=4
heartbeat-seconds=2
stale-seconds=10
affinity-enabled=true
gpu.enabled=true
http.port=18990
http.bind=127.0.0.1
```

支持 JVM 系统属性覆盖：

```text
-Dfuyao.scheduler.config=<配置文件路径>
-Dfuyao.scheduler.instanceId=<实例ID>
-Dfuyao.scheduler.mode=enforce|observe|paused
-Dfuyao.scheduler.coordinationDir=<协调目录>
-Dfuyao.scheduler.httpPort=<端口>
```

---

## 配置项说明

| 键 | 默认值 | 说明 |
| --- | --- | --- |
| `instance-id` | 空（自动 `instance-<PID>`） | 实例唯一名称；同一协调目录里重复会导致心跳覆盖，群服务必手动填写 |
| `mode` | `enforce` | `enforce` 实际设置自身亲和性；`observe` 只计算和记录不绑核；`paused` 恢复全核并暂停绑定 |
| `coordination-dir` | 空（`java.io.tmpdir/fuyao-server-scheduler`） | 同机多实例共享目录，必须一致 |
| `reserved-logical-cores` | `2` | 为系统/非 MC 进程预留的逻辑核数；这些核不进入 MC 池 |
| `min-cores-per-instance` | `1` | 每个 MC 实例至少保留的逻辑核数 |
| `max-cores-per-instance` | `8` | 每个 MC 实例最多可分配的逻辑核数（同时受 MC 池大小限制） |
| `mc-lag-tps-threshold` | `18.5` | TPS 低于该值时该实例直接期望拉满 |
| `mc-lag-mspt-threshold` | `45.0` | MSPT 高于该值时该实例直接期望拉满 |
| `headroom-factor` | `1.5` | 健康实例按 `ceil(平滑CPU核数 × headroom-factor)` 给期望核数 |
| `rebalance-seconds` | `4` | 协调者重算分配的间隔 |
| `heartbeat-seconds` | `2` | 心跳写入间隔（配置保留，实际每秒刷新一次心跳文件） |
| `stale-seconds` | `10` | 超过该时间未更新的心跳视为离线 |
| `affinity-enabled` | `true` | 是否允许设置当前 JVM 亲和性 |
| `gpu.enabled` | `true` | 是否启用显卡发现；没检测到显卡时自动关闭 |
| `http.port` | `18990` | 协调者状态页端口；`0` 关闭 |
| `http.bind` | `127.0.0.1` | 状态页监听地址；对外网开放前请自行评估，默认仅本机可访问 |

---

## 调度算法（直观版）

假设机器有 8 个逻辑核，`reserved-logical-cores=2`：

- MC 池 = 8 − 2 = 6 个逻辑核（编号 2–7 留给 MC，0–1 不分配给 MC）；
- 只有一个空闲服：保底只拿 1 个核，不自私占满 6 个；
- 某个服 TPS < 18.5 或 MSPT > 45：直接期望拿满 `max-cores-per-instance`（同时不超过 MC 池）；
- 两个健康服：按 `ceil(平滑CPU核数 × headroom-factor)` 算需求，协调者先保底、再按缺口轮流补核；
- 所有实例的核心列表按实例 ID 排序后连续切分，掩码互不重叠；
- `observe` 模式只看结果不实际绑定；`paused` 恢复全核；停止插件时恢复全核。

---

## 状态页与 API

协调者启动后（默认仅本机监听）：

- `GET http://127.0.0.1:18990/`：内联 HTML 面板，可直接看各实例 TPS/MSPT/CPU/分配核数/原因/显卡状态；
- `GET http://127.0.0.1:18990/api/state`：完整 JSON；
- `GET http://127.0.0.1:18990/api/health`：存活检查。

JSON 中 `gpu` 字段示例：

```json
{
  "enabled": true,
  "available": true,
  "computeSupported": false,
  "note": "检测到显示适配器；纯 Java 插件仅做显卡发现，不执行 GPU 计算加速",
  "adapters": ["NVIDIA GeForce RTX ..."]
}
```

`computeSupported` 当前恒为 `false`：这个纯 JAR 不包含 Vulkan/OpenCL/CUDA 原生计算内核。显卡存在只影响状态展示；不存在时 `available=false`、`enabled=false`，插件自动关闭 GPU 项。

---

## 从源码构建

要求：JDK 17 或更高（构建脚本使用 `JAVA_HOME` 下的 `javac` / `jar` / `java`），PowerShell 7+。

```powershell
cd plugin
.\fetch-deps.ps1
.\build.ps1
```

产物：

- `plugin/release/FuyaoServerScheduler-3.0.0.jar`
- `plugin/release/config.example.properties`
- `plugin/release/config.example.yml`

构建脚本会：

1. 编译核心 + Bukkit/Folia + Fabric 入口（Java 17 字节码）；
2. 编译 Forge 旧事件总线适配（Java 17）和 NeoForge 入口（Java 17）；
3. 用 Java 21 编译 `Forge26Adapter`；
4. 把 JNA 5.14.0 解包进 JAR（含 Windows/Linux/macOS 原生 `libjnidispatch`）；
5. 复制 `plugin.yml`、`config.yml`、`fabric.mod.json`、`META-INF/mods.toml`、`META-INF/neoforge.mods.toml`；
6. 运行 `cn.mcfuyao.scheduler.core.SelfTest`（算法、JNA 自身亲和性、显卡发现、元数据检查）。

只构建不自测：

```powershell
.\build.ps1 -SkipSelfTest
```

GitHub Actions 工作流：`.github/workflows/build.yml`（推送到 `main` 或手动触发，构建并发布 `v3.0.0` Release）。

---

## 已知限制与注意事项

- **不能控制系统其它进程**：纯 JAR 运行在单个 JVM 里，没有权限把其它程序绑到指定核心；`reserved-logical-cores` 只是让 MC 实例不占这些核。
- **不能做 GPU 计算加速**：玩家探索新区块时的地形生成、跑图等仍在服务端 JVM 内由 CPU 完成；本 JAR 仅检测显卡并自动开关 GPU 状态项。要真正调用显卡需要平台原生库或外部程序，这会超出"纯 JAR 插件/模组"的范围。
- **macOS 无硬绑核**：`affinitySupported=false`，只展示分配结果。
- **Fabric 没有 Fabric API 时**：无法获取 tick 事件，TPS 保持 20、MSPT 保持 0，只能按 CPU 需求分配。
- **多实例必须同机 + 同目录**：跨机器实例不会互相协调；每台机器各自有一个协调者。
- **Windows 处理器组**：超过 64 个逻辑核的机器上 `SetProcessAffinityMask` 只覆盖当前处理器组，分组/超多核机器需额外按组处理（当前最多按 64 逻辑核计算）。
- **Forge 新旧 EventBus**：按运行时是否存在 `net.minecraftforge.common.MinecraftForge.EVENT_BUS` 选择旧适配或新适配；未在真实 26.4.1 服务端逐一实机验证的组合请留意启动日志。
- **不要改电源计划**：无论 CPU 多高，本插件都不会碰 Windows 电源计划。
- 旧版 `v1.1.3` 的 `FuyaoScheduler.exe` 是历史方案，已不再是主方案；v3.0.0 不包含任何 exe。

---

## 版本与许可

- 当前版本：`3.0.0`
- 许可证：MIT（见 `LICENSE`）
- 仓库：<https://github.com/mujiang68/better-server-scheduler>
- 更新记录：见 `CHANGELOG.md`
