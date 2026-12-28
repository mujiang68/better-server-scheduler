# 更好的服务器处理器调配 · FuyaoScheduler

面向 **Windows + Minecraft 群组服务器** 的开源处理器调度方案：把非 MC 进程集中到独立逻辑核池，把剩余逻辑核动态分给各个 MC 实例；结合服务端上报的 TPS / MSPT，谁卡就给谁加核；同时协调后台 GPU 工作进程，**永远不改 Windows 电源计划**。

> 中文名：更好的服务器处理器调配  
> 英文名：FuyaoScheduler / Better Server Scheduler  
> 许可：MIT  
> 版本：FuyaoScheduler `1.1.3` + FuyaoLoadReporter `2.0.1`

## 它是什么，不是什么

- 是 **操作系统级资源调度器**：进程绑核（CPU 亲和性）、优先级、GPU 工作进程绑定 / 时间片挂起、本地 GPU 租约接口。
- 不是外挂：不修改游戏规则、不注入服务端、不读写游戏内存、不改 JVM 参数、不重启 MC 实例。
- 不改电源计划：无论系统当前是「节能」还是「高性能」，调度器都不会切换或恢复它。

## 仓库结构

| 路径 | 内容 |
| --- | --- |
| `scheduler/` | FuyaoScheduler v1.1.3（.NET 10 / Windows）完整源码、离线 Web 面板、通用 `config.example.json`、`build.ps1` |
| `reporter/` | FuyaoLoadReporter v2.0.1 单 JAR 多加载器上报插件源码、`fetch-deps.ps1` 与 `build.ps1` |
| `.github/workflows/build.yml` | 自动构建并发布 GitHub Release 成品（exe、jar、示例配置、面板、SHA256SUMS） |
| `assets/icon.svg` | 项目图标（代码绘制的几何图形，矢量版） |
| `CHANGELOG.md` | 版本记录 |

> 成品二进制不提交进 Git 历史：每次推送 `main` 或手动运行 `Build release artifacts` 工作流，会自动构建并更新 GitHub Release `v1.1.3`。也可按下方“从源码构建”在本机生成。

## 核心能力

### 1. CPU 全机动态逻辑核分配（`scheduleMode: "dynamic"`）

- 每 1 秒扫描全机进程（排除 PID ≤ 4、受管 MC 实例与白名单），把**非 MC 进程**统一绑定到最高编号的逻辑核池。
- 非 MC 池按压力在阶梯 `[2, 4, 6, 8]` 逻辑核之间自动升降：连续 3 tick 需要更高才扩，连续 4 tick 只需要更低才缩；已绑定进程随池掩码变化重新绑定。
- **MC 池 = 全部逻辑核 − 非 MC 池**，由所有受管 MC 实例独占，实例之间互不重叠。
- 每个运行中的 MC 实例保底 1 个逻辑核、最多 8 个逻辑核（均可配置）；每 4 秒或运行实例集合变化时重算一次。
- 实例需求 = `clamp(ceil(CPU 平滑核数 × 1.5), 1, 8)`；空闲实例保持 1 核，剩余核按需分配，不硬塞给空闲服。
- 实例吃满现有核心时直接申请上限；上报的 **TPS < 18.5 或 MSPT > 45ms**（可配置）时，即使 CPU 不高也直接拉满到单实例上限，仍受 MC 池总量和其他实例的 1 核保底约束。
- 实例停止后，其逻辑核立即回到 MC 池空闲。

> 这里的“物理核心 / 逻辑核”：调度器通过 Windows 拓扑识别物理核心，实际绑定到逻辑线程（SMT 线程）；8 个逻辑核在 2 路 SMT 的 CPU 上通常对应 4 个物理核心，并不是 8 个物理核心。分配的是**逻辑核**。

### 2. 显卡（GPU）协同与调度

- 通过 Windows PDH `\GPU Engine(*)\Utilization Percentage` 采集整卡与各 PID 的 GPU 利用率；计数器不可用时不影响 CPU 调度。
- 后台 GPU 工作进程（默认示例名 `fuyao-gpu-height`、`lumenwright`，可配置）：
  - 动态模式下跟随非 MC 池绑核，固定分组模式下绑定 `gpu.workerPhysicalCores`；
  - 使用 `BelowNormal` 优先级；
  - 受 `maxConcurrentWorkers` 与 `timeSliceSeconds` 约束，多工作进程时时间片轮转，未轮到或被租约占位时通过 `NtSuspendProcess` 挂起、`NtResumeProcess` 恢复。
- 可选写入 Windows 图形设置「高性能」偏好（`UserGpuPreferences`，注册表项，不是电源计划）；关闭 `gpu.preferHighPerformance` 即可不写。
- 本地 GPU 租约 API 供外部服务端插件 / GPU worker 提交任务：租约授予期间后台工作进程全部挂起，释放后恢复时间片轮转。
- 没有独立显卡或不需要 GPU 协同时，把 `gpu.enabled` 设为 `false` 即可；示例配置默认 `preferredAdapter: ""`，不写死显卡型号。

### 3. 服务端负载上报插件（FuyaoLoadReporter）

单个 JAR 同时支持：

| 平台 | 版本范围 | 入口 / 说明 |
| --- | --- | --- |
| Paper / Spigot / Leaf / Luminol / Folia | 1.20–26.4.1 | Bukkit 入口；Folia 已标记 `folia-supported: true`；通过反射读取 TPS / MSPT |
| Fabric | 1.20–26.4.1 | 服务端模组；需要 Fabric API |
| Forge | 1.20.1–26.4.1 | 1.20–1.21.x 走旧 `IEventBus`；1.21.11+ / 26.x 通过反射加载新 EventBus 适配 |
| NeoForge | 1.20.2–26.4.1 | 1.20.2–1.20.4 与 1.20.5–26.4.1 双元数据入口 |

- 每 2 秒向调度器 `POST /api/mc/report` 上报 `instanceId`、TPS、MSPT、在线人数，附 `X-Report-Token`（或 body token）。
- 无命令、无权限节点、不保存玩家数据；上报失败只计数，不影响服务端运行。

## 快速开始

### 1. 准备调度器

环境要求：Windows 10/11 x64、[.NET 10 Runtime](https://dotnet.microsoft.com/)（若用 `-SelfContained` 构建则无需预装）。

```powershell
# 从 GitHub Releases 下载并解压到例如 C:\FuyaoScheduler（包含 exe、dashboard.html、config.example.json）
# 先看本机拓扑（只读）
C:\FuyaoScheduler\FuyaoScheduler.exe plan

# 按本机情况编辑 config.json（至少修改 reportToken、instances 的端口/id）
# 只读自检：不改进程绑定，也不改电源计划
C:\FuyaoScheduler\FuyaoScheduler.exe selftest

# 安装为 SYSTEM 计划任务并启动（需要管理员终端）
C:\FuyaoScheduler\FuyaoScheduler.exe install --config C:\FuyaoScheduler\config.json
```

打开本地面板：`http://127.0.0.1:18990/`

```powershell
# 查看状态
C:\FuyaoScheduler\FuyaoScheduler.exe status

# 一键回退并暂停自动调度（不改电源计划）
C:\FuyaoScheduler\FuyaoScheduler.exe revert

# 修改 config.json 后重启后台任务
schtasks /End /TN FuyaoScheduler
schtasks /Run /TN FuyaoScheduler

# 卸载计划任务（会先回退）
C:\FuyaoScheduler\FuyaoScheduler.exe uninstall --config C:\FuyaoScheduler\config.json
```

> 建议先保持 `mode: "observe"` 运行观察，确认实例识别、非 MC 池与 GPU 工作进程都符合预期后，再改为 `"enforce"`。
> 面板右上角也可以随时在 `enforce` / `observe` / `paused` 之间切换；任何模式都不改电源计划。

### 2. 安装上报插件

1. 在调度器 `config.json` 设置一个长随机 `reportToken`，为每个 MC 实例准备唯一 `id`（例如 `lobby`、`survival`）。
2. 把 `FuyaoLoadReporter-2.0.1.jar` 放到服务端对应目录：
   - Bukkit 系：`plugins/`，启动后生成 `plugins/FuyaoLoadReporter/config.yml`
   - Fabric / Forge / NeoForge：`mods/`，启动后生成 `config/fuyaoloadreporter.properties`
3. 填写与调度器一致的 `instance-id` / `token` / `endpoint`：

```yaml
# plugins/FuyaoLoadReporter/config.yml
instance-id: "lobby"
endpoint: "http://127.0.0.1:18990/api/mc/report"
token: "与调度器 reportToken 一致"
interval-seconds: 2
```

```properties
# config/fuyaoloadreporter.properties
instance-id=survival
endpoint=http://127.0.0.1:18990/api/mc/report
token=与调度器 reportToken 一致
interval-seconds=2
```

4. 重启该 MC 实例；调度器面板应显示 TPS / MSPT / 玩家数。

模组加载器也可用系统属性覆盖：`-Dfuyao.reporter.config=...`、`-Dfuyao.reporter.instanceId=...`、`-Dfuyao.reporter.token=...`、`-Dfuyao.reporter.endpoint=...`、`-Dfuyao.reporter.intervalSeconds=...`。

## 配置说明（`scheduler/config.example.json`）

示例配置在任意至少 1 个物理核心的 Windows 机器上都能通过校验并启动：`groups` 里的 `cores: [0]` 在 `dynamic` 模式下只用于校验与回退，实际分配完全由动态池计算，**不会把 MC 限制在核心 0**。若要切换到 `group` 固定分组模式，请按 `plan` 输出的拓扑自行分配 `groups` 和 `gpu.workerPhysicalCores`。

| 字段 | 默认值（示例） | 说明 |
| --- | --- | --- |
| `mode` | `enforce` | `enforce` 自动调度；`observe` 只观察不改进程；`paused` 暂停并回退 |
| `scheduleMode` | `dynamic` | `dynamic` 全机动态逻辑核；`group` 固定分组 + 借核（兼容旧配置） |
| `tickMs` | `1000` | 主循环间隔（毫秒，≥ 250） |
| `webPort` | `18990` | 本地面板与 API 端口，仅监听 `127.0.0.1` |
| `reportToken` | 占位符 | 上报插件与调度器共享的令牌，部署前务必改成随机长字符串 |
| `instances[].id` | `lobby` 等 | 实例唯一 id，需与插件 `instance-id` 一致 |
| `instances[].tcpPorts` / `udpPorts` | `25565` 等 | 用于通过监听端口匹配 Java 进程 |
| `instances[].jarRegex` | 空 | 可选的 JAR 文件名正则兜底 |
| `groups` | `fallback-group` | 固定分组模式/校验用；每个实例必须归属恰好一个分组 |
| `gpu.enabled` | `true` | 是否启用 GPU 协同；没有显卡设为 `false` |
| `gpu.preferredAdapter` | `""` | 仅用于面板高亮与偏好提示，空表示自动 |
| `gpu.preferHighPerformance` | `true` | 是否写入 Windows 图形设置高性能偏好（不改电源计划） |
| `gpu.workerProcessNames` | `fuyao-gpu-height`, `lumenwright` | 需要协调的后台 GPU 工作进程名（不带 `.exe`） |
| `gpu.workerPhysicalCores` | `[]` | 固定分组模式下的 worker 物理核心；动态模式忽略 |
| `dynamic.nonMcLogicalLadder` | `[2, 4, 6, 8]` | 非 MC 池可用逻辑核阶梯，自动按本机逻辑核总数截断 |
| `dynamic.nonMcInitialLogical` | `4` | 初始取最接近该值的阶梯档 |
| `dynamic.nonMcExpandTicks` / `nonMcShrinkTicks` | `3` / `4` | 扩缩容防抖 tick 数 |
| `dynamic.nonMcHeadroomPct` | `25` | 非 MC 需求 = `ceil(平滑 CPU 核数 × 1.25)` |
| `dynamic.mcMinLogicalPerInstance` / `mcMaxLogicalPerInstance` | `1` / `8` | 每个 MC 实例的保底 / 上限逻辑核 |
| `dynamic.mcRebalanceSeconds` | `4` | MC 池重算周期（秒） |
| `dynamic.mcHeadroomFactor` | `1.5` | MC 需求 = `clamp(ceil(平滑 CPU 核数 × 1.5), 最小, 最大)` |
| `dynamic.mcLagTpsThreshold` / `mcLagMsptThreshold` | `18.5` / `45` | 上报超过 8 秒视为新鲜；低于 TPS 或高于 MSPT（ms）直接拉满该实例上限 |
| `dynamic.leaveUnboundProcessNames` | 安全软件进程 | 只统计不绑定的非 MC 进程 |
| `dynamic.nonMcIncludeProcessNames` | `[]` | 空 = 全机非 MC 进程；非空 = 仅这些进程名（隔离测试） |

固定分组模式还有 `dynamicBorrow`、`borrowTriggerTicks`、`maxBorrowCores` 等旧参数，保留在示例中但默认动态模式不使用。

## 主要 API

所有接口只监听 `127.0.0.1:${webPort}`，**没有远程鉴权**，不要把端口转发到公网。

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/` | 离线 Web 面板 |
| GET | `/api/health` | 健康检查 |
| GET | `/api/state` | 完整状态快照（拓扑、分配、TPS、GPU、事件） |
| POST | `/api/control/mode` | `{"mode":"enforce|observe|paused"}` |
| POST | `/api/control/rebalance` | 立即重算分配 |
| POST | `/api/control/revert` | 回退并暂停 |
| POST | `/api/control/shutdown` | 退出调度器 |
| GET | `/api/gpu/lease?id=...` | 查询 GPU 租约 |
| POST | `/api/gpu/acquire` | `{"name":"job","priority":7,"exclusive":true,"ttlSec":300}` |
| POST | `/api/gpu/release` | `{"leaseId":"gpu-xxxxxxxx"}` |
| POST | `/api/gpu/renew` | `{"leaseId":"gpu-xxxxxxxx"}` |
| POST | `/api/mc/report` | 上报插件用，需 `X-Report-Token` 或 body token |

## 从源码构建

### 调度器（需要 .NET 10 SDK）

```powershell
cd scheduler
.\build.ps1                  # 依赖已安装的 .NET 10 Runtime，输出到 scheduler/publish
.\build.ps1 -SelfContained   # 自包含单文件，体积更大但目标机无需安装 .NET
```

`build.ps1` 会把 `config.example.json` 复制为输出目录的 `config.json`（不含任何真实密钥）。

### 上报插件（需要 JDK 21+，已在 JDK 25 验证）

`reporter/fetch-deps.ps1` 会从 PaperMC / FabricMC / Forge 官方 Maven 仓库下载编译所需的 6 个依赖到 `reporter/deps/`（不提交进 Git）；随后直接运行 `reporter/build.ps1` 即可产出单 JAR 多加载器插件：

```powershell
cd reporter
.\fetch-deps.ps1   # 下载 paper-api 1.20.1、fabric-loader、Forge 1.20.1/1.21.11 universal、EventBus 6.x/7.x
.\build.ps1        # 输出 reporter/release/FuyaoLoadReporter-2.0.1.jar
```

构建细节：
- 核心 / Bukkit / Fabric / Forge 旧总线 / NeoForge 入口均编译为 **Java 17 字节码（class 61）**；
- Forge 新 EventBus 适配编译为 **Java 21 字节码（class 65）**，只在检测到新 EventBus 时反射加载；
- NeoForge 与 Forge 1.20.1 的 `@Mod` 注解使用最小注解桩编译，桩类不会打进 JAR，因此同一份 Java 17 字节码可覆盖 NeoForge 1.20.2–1.20.4 与 1.20.5–26.4.1，也无需拉取整包 Forge 服务端依赖；
- Bukkit 入口以反射读取 TPS/MSPT，编译期只依赖 `paper-api-1.20.1.jar`，不链接 Adventure 或特定 Paper 版本内部类。

## 兼容性与验证

- 调度器在 Windows 上实机验证：12 物理核心 / 24 逻辑线程、AMD RX 470、多 Paper/Leaf/Geyser 实例；`selftest` 11 项通过。
- 上报插件 v2.0.0 与 v2.0.1 功能一致；v2.0.1 仅统一 MIT 许可、补全英文元数据并整理通用构建脚本。已校验 JAR 内容与字节码版本（Java 17 / Forge 新总线 Java 21）。
- 未在 Linux 上验证：调度器使用 Windows 进程亲和性、PDH 与计划任务 API，仅支持 Windows；上报插件本身是纯 Java，可在任意支持对应加载器的系统运行。

## 已知限制

- 面板与 API 仅绑定 `127.0.0.1`，默认无远程鉴权与 TLS。
- 全机非 MC 进程绑核会尝试处理系统服务 / 远程桌面等进程，受保护进程会被跳过并计数；需要保护可在 `dynamic.leaveUnboundProcessNames` 追加进程名，或把 `nonMcIncludeProcessNames` 设为白名单。
- 仅做 CPU / GPU 工作进程调度与 GPU 租约协调，不做显存分时、不管理内存上限，不改 JVM 参数，不重启 MC 实例。
- 系统为「节能」电源计划时，核心停泊可能限制重载 MC 的多线程并行度；这是省电取舍，调度器按设计不会修改电源计划。
- 处于 `group` 固定分组模式时，`groups` 中的物理核心序号必须小于本机物理核心数；`dynamic` 模式不受示例 `groups` 核心数影响。

## AI 使用声明

本项目的需求设计、实机测试与验收由作者完成；代码与文档在作者指导下使用 AI 编程助手协作编写。仓库内的图标为代码绘制的简单几何图形，不包含生成式 AI 图片。

## License

[MIT](LICENSE) © 2026 Fuyao (mujiang68)
