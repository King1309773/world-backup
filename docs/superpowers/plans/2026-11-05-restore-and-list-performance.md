# 恢复与列表性能 Implementation Plan

> **For agentic workers** REQUIRED SUB-SKILL 为 subagent-driven-development。每个任务使用新实施者，依次完成规格和质量审查。构建和性能运行由主执行者串行协调。

**Goal** 在完整校验语义下减少恢复写入和列表选中项等待。

**Architecture** 来源链验证之后生成最终文件到归档的映射。ArchiveStore 增加包内选择性提取接口，保留原完整提取。列表采用批内优先队列和管理器会话续传。

**Tech Stack** Java 8、Forge 1.12.2、JUnit 4、现有离线 Gradle。

## Task P1 选择性重建

涉及 `storage/ArchiveStore.java`、`storage/BackupRestorer.java`，必要时新增单职责 `storage/RestorePlan.java`。测试扩展 `ArchiveStoreSecurityTest.java`、`BackupRestorerTest.java`、`RestoreMetricsTest.java`、`RestoreProgressTest.java`。

- [x] 编写回归，使用真实全量加多次变化增量，最终树一致，PayloadObserver 记录最终内容仅写一次。覆盖删除后重现、文件目录互换、空文件、无最终选择的归档。
- [x] 运行专项并观察旧实现对重复写入断言失败，记录结果。
- [x] 增加选择性提取。打开任何归档均完整验证所有条目，再根据已验证的目标来源选择写入。反向映射时核对目标指纹和来源清单，缺少来源返回原恢复链错误。
- [x] 运行专项并核对来源损坏、验证后替换、链接、回滚和最终复检回归。不得降低对未选中损坏载荷的拒绝能力。
- [x] 独立规格与质量审查，提交本任务文件。

## Task P2 列表检查优先级与续传

涉及 `storage/BackupRestorer.java` 中 `validateAvailabilityProgressively` 批检查接口、`client/BackupManagerListLoader.java`、`client/BackupManagerLoadController.java`、`client/GuiBackupManager.java`、`client/GuiRestoreConfirm.java`。优先复用已有列表状态与 load generation，不新增持久缓存。

- [ ] 编写真实列表读取顺序回归，用户在首个检查阻塞时选择后面的版本，释放后该版本优先，共享链只检查一次。
- [ ] 编写取消确认返回后保留已完成结果、继续未完成任务，及切换世界、仓库、删除、恢复、元数据更新、索引变化、失败会话失效回归。
- [ ] 观察旧实现对上述顺序或重读数量断言失败。
- [ ] 接入当前选中版本请求，保持客户端更新和取消所有权，禁止过期回调跨会话。
- [ ] 运行 client 列表与 repository 专项，规格审查后质量审查并提交。

## Task P3 对比恢复基准

扩展 `tools/performance/RestoreMeasurementBenchmark.java` 和 runner，结果存入 `docs/performance/2026-11-05-selective-restore-results.md` 与原始日志。

- [ ] 相同夹具分别运行已保存 1.4.0 与当前实现，各自预热一次并测三次，记录来源校验、重建、复检、总时长与真实载荷字节。
- [ ] 全量、长链、同一大文件反复变化、多小文件和删除重现全部验证最终树与安全副本。
- [ ] 隐藏依赖损坏及注入发布失败证明一致，精确清理已确认退出的自有夹具。
- [ ] 保存完整原始日志、二进制及依赖指纹，报告中位数与范围并进行独立审查。
