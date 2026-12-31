# FuyaoServerScheduler 3.0.0

纯 JAR 的 Minecraft 服务端调度与优化插件/模组：让同一台机器上的多个 MC 实例互相协调自己 JVM 的逻辑核占用，TPS/MSPT 低时多给核，空闲时少占核，并识别物理核 / SMT 超线程拓扑。**没有 exe，没有桌面程序，不修改系统电源计划，不触碰其它进程。**

仓库：<https://github.com/mujiang68/better-server-scheduler>

## 两个 JAR

| 文件 | 适用 | 说明 |
| --- | --- | --- |
| `FuyaoServerScheduler-3.0.0.jar` | Paper / Spigot / Folia、Fabric、NeoForge 20.5+ | 通用版，内嵌 JNA 5.14.0；含 `plugin.yml`、`fabric.mod.json`、`META-INF/neoforge.mods.toml` |
| `FuyaoServerScheduler-Forge-3.0.0.jar` | Forge 1.20 – 26.4.1 | Forge 专版，不含 JNA，使用 Forge 自带 `com.sun.jna` 模块；含 `META-INF/mods.toml` |

> Forge 26.4.1 必须使用 `-Forge` 专版：通用版内嵌的 JNA 会与 Forge 的 `com.sun.jna` 模块冲突（`Modules fuyaoserverscheduler and com.sun.jna export package com.sun.jna.ptr`）。

## 多线程核心 / SMT 警告（重要）

- **Linux**：插件会读取 `/sys/devices/system/cpu/cpuX/topology/thread_siblings_list` 自动识别物理核与 SMT 兄弟线程，分配时**优先每个物理核分一个主线程，再把超线程兄弟作为额外核**，避免把同一物理核的两个线程误当成两个物理核。
- **Windows / macOS**：当前版本尚未实现物理核/SMT 拓扑检测。默认 `require-topology: true` 会在无法识别拓扑时**跳过 CPU 硬绑核**并输出警告，避免把多线程核心错误绑到少数线程上导致卡死。
- **如果无法确认你的 CPU 是不是多线程核心（SMT/超线程），请不要使用本插件的硬绑核优化**；可保持 `mode: observe` 只记录分配，或使用 `require-topology: true` 让插件自动跳过。仅在确认不是多线程核心且自行承担风险时，才显式设置 `require-topology: false`。

## 支持范围

- Paper / Spigot / Folia 1.20 – 26.4.1（`api-version: 1.20`，`folia-supported: true`）
- Fabric 1.20 – 26.4.1（建议安装 Fabric API）
- Forge 1.20 – 26.4.1（1.20–1.21.x 旧 `EVENT_BUS`；1.21.11+/26.x 新 EventBus，自动探测）
- NeoForge 20.5+ – 26.4.1（`ServerTickEvent.Pre/Post` 或旧 phase 反射订阅）
- 系统：Linux 支持物理核/SMT 识别 + 硬绑核；Windows 硬绑核（拓扑检测尚未实现，默认自动跳过）；macOS 仅监控记录
- 逻辑核按 `availableProcessors` 计数（18 物理核 36 线程 = 36 逻辑核，最多 64 逻辑核）

## 工作方式

1. 每个实例每秒采集 TPS/MSPT/自身 CPU/内存/堆/GC/在线人数，写心跳 `instance-<id>.properties` 到共享协调目录（默认 `java.io.tmpdir/fuyao-server-scheduler`，Linux `/tmp/fuyao-server-scheduler`）。
2. 启动时检测 CPU 拓扑：Linux 读取 sysfs 得到物理核数量、是否启用 SMT、逻辑核排序（物理核主线程在前，SMT 兄弟线程在后）；无法检测时标记 `topologyDetected=false`。
3. 通过 `coordinator.lock` 文件锁选出一个协调者；协调者按实例 ID 排序，每 4 秒重算一次分配，写 `assign-<id>.properties`。
4. 每个实例只调整**自己这个 JVM** 的 CPU 亲和性：
   - Windows：`SetProcessAffinityMask(GetCurrentProcess(), mask)`
   - Linux：`sched_setaffinity` 遍历 `/proc/self/task` 的所有线程
   - macOS：只记录分配，不硬绑核
   - 若 `require-topology=true` 且拓扑未识别：跳过硬绑核并提示
5. 不扫描/不绑定其他 MC 或非 MC 进程；`reserved-logical-cores` 只是 MC 池不占用的逻辑核，系统进程仍可使用全部核心。

### 分配规则

- 总逻辑核 = 启动时逻辑核数（限制 1–64）；MC 池 = 总逻辑核 − `reserved-logical-cores`（默认 2）
- 每实例保底 `min-cores-per-instance`（默认 1）；上限 `max-cores-per-instance` **默认 `0` = 自动**（不设 8 核上限，由 MC 池扣掉其它实例保底后的可用核数动态决定）；显式 `>0` 才限制
- `TPS < 18.5` 或 `MSPT > 45`：该实例直接申请拉满到可用上限
- 否则目标 = `ceil(平滑 CPU 核数 × headroom-factor)`；CPU 饱和时只多要 1 核，不会一口吃光整个 MC 池
- 剩余核只给利用率超过 85% 的实例，空闲实例不硬塞；高核数 / 多线程核心机器不会被人为卡在 8 核
- 按实例 ID 稳定切分 MC 池逻辑核，掩码互不重叠；Linux 使用拓扑排序，优先把不同物理核分给不同实例，再使用 SMT 兄弟线程
- `mode`：`enforce` 实际绑核 / `observe` 仅记录 / `paused` 暂停并恢复全核；停止时恢复自身全核

## 安装

- Paper/Spigot/Folia：`FuyaoServerScheduler-3.0.0.jar` 放入 `plugins/`，配置 `plugins/FuyaoServerScheduler/config.yml`
- Fabric/NeoForge：`FuyaoServerScheduler-3.0.0.jar` 放入 `mods/`，配置 `config/fuyaoserverscheduler.properties`
- Forge：`FuyaoServerScheduler-Forge-3.0.0.jar` 放入 `mods/`，配置 `config/fuyaoserverscheduler.properties`
- 同机多服：每服设置唯一 `instance-id`，并指向同一个 `coordination-dir`（留空即默认临时目录）

### 配置项（Bukkit YAML / 模组 properties 同名）

| 键 | 默认 | 说明 |
| --- | --- | --- |
| `instance-id` | 空 → `instance-<PID>` | 实例唯一 ID |
| `mode` | `enforce` | `enforce` / `observe` / `paused` |
| `coordination-dir` | 空 → 临时目录 | 协调目录，同机多服必须一致 |
| `reserved-logical-cores` | `2` | MC 池不占用的逻辑核数（留给系统/非 MC） |
| `min-cores-per-instance` | `1` | 每实例保底 |
| `max-cores-per-instance` | `0` | `0`=自动（不设上限，按 MC 池与其它实例保底动态决定）；`>0`=显式上限 |
| `mc-lag-tps-threshold` | `18.5` | 低 TPS 拉满阈值 |
| `mc-lag-mspt-threshold` | `45.0` | 高 MSPT 拉满阈值 |
| `headroom-factor` | `1.5` | CPU 需求放大系数 |
| `rebalance-seconds` | `4` | 重算间隔 |
| `heartbeat-seconds` | `2` | 心跳间隔 |
| `stale-seconds` | `10` | 心跳过期 |
| `affinity-enabled` | `true` | 是否硬绑核 |
| `require-topology` | `true` | 未识别物理核/SMT 拓扑时拒绝硬绑核（安全默认） |
| `gpu.enabled` | `true` | 是否开启显卡只读检测 |
| `http.port` | `18990` | 状态页端口（先绑成功的实例监听） |
| `http.bind` | `127.0.0.1` | 状态页监听地址 |

系统属性覆盖：`-Dfuyao.scheduler.config`、`.instanceId`、`.mode`、`.coordinationDir`、`.httpPort`。

## 状态页 / API

在 `http://127.0.0.1:18990/` 提供：

- `/`：内联 HTML 状态面板（TPS/MSPT、自身 CPU、堆/GC、分配核、拓扑、瓶颈诊断、实例表、显卡）
- `/api/health`：健康检查
- `/api/state`：JSON，包含平台、实例 ID、模式、逻辑核/物理核/SMT/拓扑检测结果/预留核/MC 池、堆内存/GC 暂停/瓶颈诊断、当前亲和性、分配核/掩码/原因、TPS/MSPT/在线人数/CPU/内存、显卡信息及所有活跃实例列表

### 瓶颈诊断

`/api/state` 的 `bottleneck` 字段与状态页会给出简单分类：

- 低 TPS/MSPT 且 GC 暂停高：`GC/内存压力（GC x ms/s，堆 used/max MB）`
- 低 TPS/MSPT 且已分核 CPU 利用率 ≥85%：`CPU 饱和（已占 xx%）`
- 低 TPS/MSPT 但 CPU/GC 都不高：`单线程/插件/IO 或尚未吃满已分配核`
- 健康但需求大于已分配：`健康，等待协调者补核`
- 否则：`正常`

## 显卡部分

仅做只读发现：Windows 注册表 `DriverDesc`、Linux `/sys/class/drm` + `/proc/driver/nvidia/gpus`、macOS `system_profiler`；过滤虚拟/远程显示适配器；检测不到显卡自动关闭 GPU 项。**`computeSupported=false`：不包含 Vulkan/OpenCL/CUDA GPU 计算内核，不能给跑图/新区块生成做显卡加速。**

## 边界与限制

- 纯 JAR 只能控制当前 MC JVM 自身；不能扫描全机进程并强制绑定非 MC 进程
- 不修改 Windows 电源计划；Linux 下不修改 CPU governor
- 物理核/SMT 拓扑检测目前仅 Linux 实现；Windows/macOS 默认 `require-topology=true` 会跳过硬绑核
- macOS 仅监控记录，不能硬绑核
- 超过 64 逻辑核/多处理器组未做分组处理
- Fabric 未装 Fabric API 时拿不到 tick 事件（TPS 固定 20 / MSPT 0）
- Forge 必须用 `-Forge` 专版 JAR；NeoForge 当前围绕 `neoforge.mods.toml`（20.5+/26.x），20.2–20.4 旧版未单独适配
- 已实测：Paper/Leaf 多个 26.x 服务（Linux X99 7 个 Bukkit 服）、Fabric 1.20.1、Forge 26.4.1、NeoForge 26.4.1；1.20–26.4.1 其余小版本未逐一实机验证

## 构建与自测

Windows（PowerShell 7+）：

```powershell
cd plugin
.\fetch-deps.ps1
.\build.ps1
```

Linux（需要 JDK 17+，默认取 `/usr/lib/jvm/java-21-openjdk-amd64/bin`，可用 `JDK_BIN=...` 覆盖）：

```bash
cd plugin
bash ./build-linux.sh
```

产出 `plugin/release/FuyaoServerScheduler-3.0.0.jar` 与 `plugin/release/FuyaoServerScheduler-Forge-3.0.0.jar`；构建后会自动运行 `SelfTest`（多加载器元数据、分配算法含 auto-max、CPU 拓扑识别、显卡检测、JNA 自身亲和性）。

GitHub Actions 在推送 `main`（改动 plugin/ 或 workflow）时自动重构并更新 `v3.0.0` Release（两个 JAR、配置示例、图标、SHA256SUMS）。
