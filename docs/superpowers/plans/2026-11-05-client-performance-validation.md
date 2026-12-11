# 客户端测量与最终交付 Implementation Plan

> **For agentic workers** 使用 subagent-driven-development，实机操作由主执行者串行进行。完成前使用 verification-before-completion。

**Goal** 在独立临时世界完成实机对比与六项交互验收，生成可审计的测试包。

**Architecture** 保存原 1.4.0 成品，复用 Snapshot/Restore 日志，必要时添加默认关闭且有界的帧间隔统计。所有客户端操作使用 computer-use，启动命令不打印认证参数。

**Tech Stack** Java 8、Forge 1.12.2、Windows、现有 PCL 本地依赖、PowerShell。

## Task V1 基线

- [x] 保存 1.4.0 JAR 与 SHA-256 到本次唯一 `.gradle/verification/six-improvements-*` 目录。
- [x] 新鲜全量测试完成后核对 XML 数量与跳过原因。
- [ ] 创建独立测试实例，使用新建 `WB_TEST_20261105` 世界，记录加载环境和设置。既有世界不参与。
- [ ] 为旧版运行相同备份、后台负载、退出、列表和恢复场景，记录可观察指标及计量边界。

## Task V2 可选帧间隔观测

现有日志缺少帧间隔，采用测试专用 Forge 陪测模组，源码在 `tools/performance/`，独立编译到本次 `.gradle/verification/` 目录。主模组构建不依赖或包含它，新旧客户端使用散列相同的陪测 JAR。

- [ ] 先写独立 main 自检测试纯 Java 采样器，空样本、首帧、零/负时间戳、零/负间隔、单调时钟跨 signed long 回绕、分桶边界、95 个 1ms 加 5 个 20ms 的 p95/p99/均值、超 10 秒停顿、重置保留前一帧、累计溢出与固定容量。
- [ ] 采样器对正 delta 使用固定 `long[16385]`，桶下标为 `(int)Math.min(16384L, (delta - 1L) / 1_000_000L)`。分位数为 nearest-rank 桶上界，溢出桶以上界最大实测值报告。正间隔不得截断或丢弃，非法间隔另计并重置参照时间。
- [ ] 使用公开 Forge `TickEvent.RenderTickEvent` 的 END，相邻 END 的差值包括渲染前 tick/世界暂停等主线程等待。普通帧仅更新原始计数器。每 10 秒实际经过后在下一帧记录一次汇总，包含窗口 monotonic 起止、epoch_ms、样本数、真实最大值、均值、p95/p99 上界及无效/溢出计数。重置保留上一帧，输出耗时计入下一帧。
- [ ] Forge 陪测入口使用 `@Mod(clientSideOnly=true, acceptableRemoteVersions="*", acceptedMinecraftVersions="[1.12.2]")`，在 init 将实例注册到 `MinecraftForge.EVENT_BUS`，公共 `@SubscribeEvent` 处理器只看 Forge phase 和 System.nanoTime，不引用需混淆映射的 Minecraft/LWJGL API。
- [ ] 手工 Java 8 javac 的两个依赖为本地 `forge-1.12.2-14.23.5.2860_mapped_stable_39-1.12.jar` 和 Log4j API 2.15.0。工具不改 Gradle 构建或发行 JAR，不引入下载依赖。
- [ ] 自检、规格和质量审查通过后，记录 JAR 散列并在两种客户端中使用同一二进制。帧间隔属于 CPU 观测到的 render-loop 节奏，包含帧率限制和等待，不能称为 GPU 呈现时长。菜单/加载/生成世界阶段独立标注。

## Task V3 最终验证

- [ ] 新版重跑相同实机场景，验收六项正常入口及失败路径，保存截图和原始日志并记录局限。
- [ ] 单进程 Java 8 `clean test build --offline --no-daemon --max-workers=1`，沿用缓存 init script 和已验证 JVM 参数。
- [ ] 核对 XML、JAR CRC、Java major 52、运行版本、Forge/Minecraft 元数据、AT、双语键与无测试工具混入。
- [ ] 更新 README、CHANGELOG、性能报告和验证记录，生成相邻 SHA-256 文件。
- [ ] 全实现最终独立审查通过后，报告真实完成项、收益、条件跳过与任何未完成事项，保留分支和本地测试包。
