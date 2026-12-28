# Changelog

## 2026-12-28 — 首次开源发布

### FuyaoScheduler 1.1.3

- 全机动态逻辑核分配：非 MC 进程池按压力在阶梯上自动升降，MC 实例独占其余逻辑核并按 CPU / TPS / MSPT 动态分配。
- TPS < 18.5 或 MSPT > 45ms 时自动把卡顿实例拉满到单实例上限（受 MC 池总量与其他实例保底约束）。
- **永不修改 Windows 电源计划**；只做进程亲和性、优先级、GPU 工作进程协调与本地 GPU 租约。
- 本地面板与 API 仅监听 `127.0.0.1:18990`。
- 开源整理：移除本机路径、实例与密钥；`config.example.json` 使用通用示例；默认配置不再写死 12 核 / 24 线程与 RX 470；自检不再强制 12C/24T，也不再要求自检时必须已有运行中的 Minecraft 实例。
- 动态模式下 `gpu.workerPhysicalCores` 可为空（该字段只用于固定分组模式）。
- 面板标题、副标题与 GPU 副标题改为通用文案，不再写死主机名与显卡型号。

### FuyaoLoadReporter 2.0.1

- 单个 JAR 支持 Paper / Spigot / Leaf / Luminol / Folia、Fabric、Forge、NeoForge，面向 Minecraft 1.20–26.4.1。
- 通过心跳上报 TPS / MSPT / 在线人数到调度器 `/api/mc/report`。
- 许可统一为 MIT；补全英文元数据描述。
- 修复通用构建：NeoForge 入口改用 Java 17 注解桩编译，继续保持 Java 17 字节码；Forge 新 EventBus 适配按 Java 21 编译，无需依赖本机 Java 25 加载器。
