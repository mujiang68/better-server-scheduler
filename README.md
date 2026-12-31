# FuyaoServerScheduler 3.0.0

纯 JAR 的 Minecraft 服务端调度插件/模组：让同一台机器上的多个 MC 实例互相协调自己 JVM 的逻辑核占用，TPS/MSPT 低时多给核，空闲时少占核。**没有 exe，没有桌面程序，不修改系统电源计划，不触碰其它进程。**

仓库：<https://github.com/mujiang68/better-server-scheduler>

## 两个 JAR

| 文件 | 适用 | 说明 |
| --- | --- | --- |
| `FuyaoServerScheduler-3.0.0.jar` | Paper / Spigot / Folia、Fabric、NeoForge 20.5+ | 通用版，内嵌 JNA 5.14.0；含 `plugin.yml`、`fabric.mod.json`、`META-INF/neoforge.mods.toml` |
| `FuyaoServerScheduler-Forge-3.0.0.jar` | Forge 1.20 – 26.4.1 | Forge 专版，不含 JNA，使用 Forge 自带 `com.sun.jna` 模块；含 `META-INF/mods.toml` |

> Forge 26.4.1 必须使用 `-Forge` 专版：通用版内嵌的 JNA 会与 Forge 的 `com.sun.jna` 模块冲突（`Modules fuyaoserverscheduler and com.sun.jna export package com.sun.jna.ptr`）。

## 支持范围

- Paper / Spigot / Folia 1.20 – 26.4.1（`api-version: 1.20`，`folia-supported: true`）
- Fabric 1.20 – 26.4.1（建议安装 Fabric API）
- Forge 1.20 – 26.4.1（1.20–1.21.x 旧 `EVENT_BUS`；1.21.11+/26.x 新 EventBus，自动探测）
- NeoForge 20.5+ – 26.4.1（`ServerTickEvent.Pre/Post` 或旧 phase 反射订阅）
- 系统：Windows / Linux 硬绑核；macOS 仅监控记录（无硬绑核 API）
- 逻辑核按 `availableProcessors` 计数（18 物理核 36 线程 = 36 逻辑核）

## 工作方式

1. 每个实例每秒采集 TPS/MSPT/自身 CPU/内存/在线人数，写心跳 `instance-<id>.properties` 到共享协调目录（默认 `java.io.tmpdir/fuyao-server-scheduler`，Linux `/tmp/fuyao-server-scheduler`）。
2. 通过 `coordinator.lock` 文件锁选出一个协调者；协调者按实例 ID 排序，每 4 秒重算一次分配，写 `assign-<id>.properties`。
3. 每个实例只调整**自己这个 JVM** 的 CPU 亲和性：
   - Windows：`SetProcessAffinityMask(GetCurrentProcess(), mask)`
   - Linux：`sched_setaffinity` 遍历 `/proc/self/task` 的所有线程
   - macOS：只记录分配，不硬绑核
4. 不扫描/不绑定其他 MC 或非 MC 进程；`reserved-logical-cores` 只是 MC 池不占用的逻辑核，系统进程仍可使用全部核心。

### 分配规则

- 总逻辑核 = 启动时逻辑核数（限制 1–64）；MC 池 = 总逻辑核 − `reserved-logical-cores`（默认 2）
- 每实例保底 `min-cores-per-instance`（默认 1），上限 `max-cores-per-instance`（默认 8）
- `TPS < 18.5` 或 `MSPT > 45`：该实例直接拉满到上限
- 否则目标 = `ceil(平滑 CPU 核数 × headroom-factor)`，限制在 1–8；再按需求缺口轮流分配剩余核
- 按实例 ID 连续切分逻辑核，掩码互不重叠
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
| `reserved-logical-cores` | `2` | MC 池不占用的逻辑核数 |
| `min-cores-per-instance` | `1` | 每实例保底 |
| `max-cores-per-instance` | `8` | 每实例上限 |
| `mc-lag-tps-threshold` | `18.5` | 低 TPS 拉满阈值 |
| `mc-lag-mspt-threshold` | `45.0` | 高 MSPT 拉满阈值 |
| `headroom-factor` | `1.5` | CPU 需求放大系数 |
| `rebalance-seconds` | `4` | 重算间隔 |
| `heartbeat-seconds` | `2` | 心跳间隔配置 |
| `stale-seconds` | `10` | 心跳过期 |
| `affinity-enabled` | `true` | 是否硬绑核 |
| `gpu.enabled` | `true` | 是否开启显卡检测 |
| `http.port` | `18990` | 状态页端口（仅协调者监听） |
| `http.bind` | `127.0.0.1` | 状态页监听地址 |

系统属性覆盖：`-Dfuyao.scheduler.config`、`.instanceId`、`.mode`、`.coordinationDir`、`.httpPort`。

## 状态页 / API

协调者在 `http://127.0.0.1:18990/` 提供：

- `/`：内联 HTML 状态面板
- `/api/health`：健康检查
- `/api/state`：JSON，包含平台、实例 ID、模式、逻辑核/预留核/MC 池、当前亲和性、分配核/掩码/原因、TPS/MSPT/在线人数/CPU/内存、显卡信息及所有活跃实例列表

## 显卡部分

仅做只读发现：Windows 注册表 `DriverDesc`、Linux `/sys/class/drm` + `/proc/driver/nvidia/gpus`、macOS `system_profiler`；过滤虚拟/远程显示适配器；检测不到显卡自动关闭 GPU 项。**`computeSupported=false`：不包含 Vulkan/OpenCL/CUDA GPU 计算内核，不能给跑图/新区块生成做显卡加速。**

## 边界与限制

- 纯 JAR 只能控制当前 MC JVM 自身；不能扫描全机进程并强制绑定非 MC 进程
- 不修改 Windows 电源计划；Linux 下不修改 CPU governor
- macOS 仅监控记录，不能硬绑核
- 超过 64 逻辑核/多处理器组未做分组处理
- Fabric 未装 Fabric API 时拿不到 tick 事件（TPS 固定 20 / MSPT 0）
- Forge 必须用 `-Forge` 专版 JAR；NeoForge 当前围绕 `neoforge.mods.toml`（20.5+/26.x），20.2–20.4 旧版未单独适配
- 已实测：Paper/Leaf 多个 26.x 服务（Linux X99 7 个 Bukkit 服）、Fabric 1.20.1、Forge 26.4.1、NeoForge 26.4.1；1.20–26.4.1 其余小版本未逐一实机验证

## 构建与自测

需要 JDK 17+（推荐 JDK 21）与 PowerShell 7+：

```powershell
cd plugin
.\fetch-deps.ps1
.\build.ps1
```

产出 `plugin/release/FuyaoServerScheduler-3.0.0.jar` 与 `plugin/release/FuyaoServerScheduler-Forge-3.0.0.jar`；`build.ps1` 会自动运行 `SelfTest`（多加载器元数据、分配算法、显卡检测、JNA 自身亲和性）。

GitHub Actions 在推送 `main`（改动 plugin/ 或 workflow）时自动重构并更新 `v3.0.0` Release（两个 JAR、配置示例、图标、SHA256SUMS）。
