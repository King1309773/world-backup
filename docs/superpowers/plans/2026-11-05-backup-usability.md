# 备份管理使用体验 Implementation Plan

> **For agentic workers** REQUIRED SUB-SKILL 为 subagent-driven-development，任务分别通过规格与质量审查，遵循 test-driven-development。

**Goal** 提供可处理的错误、恢复副本、备注和受保护恢复点。

**Architecture** 复用现有异常翻译、恢复事务、原子索引和仓库串行锁。格式 2 的元数据在索引里一并提交，格式 1 继续兼容。

**Tech Stack** Java 8、Forge GUI、Minecraft NBT、JUnit 4。

## Task U1 可操作的失败提示

涉及 `core/BackupException.java`、`storage/BackupRepository.java`、`runtime/WorldSnapshotController.java`、`storage/BackupRestorer.java`、`client/BackupErrorFormatter.java`，及 `assets/worldbackup/lang/{zh_cn,en_us}.lang`。测试扩展现有相应 test 类。

- [ ] 空间探针回归断言位置、可用空间及所需下界真实进入异常参数，未知空间不伪造数值。
- [ ] 缺失与损坏来源回归断言可定位的安全归档名、旧灾难恢复路径参数保持。
- [ ] 观察旧提示缺少参数导致的断言失败，再实现明确的错误键和双语翻译。
- [ ] 通过 formatter 和管理器正常入口验证长文本可完整阅读，其他已通过项按既有规则可用。
- [ ] 专项测试与两轮审查后提交。

## Task U2 新世界恢复

涉及 `storage/BackupRestorer.java`、`runtime/BackupCoordinator.java`、`client/GuiBackupManager.java`、`client/GuiRestoreConfirm.java`。新目标命名与 NBT 重命名单独封装为小型专责类型，保持可测试依赖入口。

- [ ] 创建真实来源和原世界哨兵，回归从备份恢复副本并比较原世界未改变、新世界内容及显示名称、进度和临时目录清理。
- [ ] 增加重名、并发目标出现、无效名、路径穿越、链接、来源损坏、NBT 失败、发布失败回归，确保仅清理自有内容。
- [ ] 观察旧入口缺少新目标行为的失败，再实现共用来源验证与重建、源验证后 NBT 名称调整、调整后的预期清单和发布前后复检。
- [ ] GUI 增加独立入口与可编辑名称，保留现有覆盖恢复确认文字，恢复活动期保持禁止离开。
- [ ] 专项和跨模块测试，通过规格及质量审查后提交。

## Task U3 索引格式和保护元数据

涉及 `core/BackupCatalog.java`、`core/BackupVersion.java`、`storage/StrictCatalogReader.java`、`storage/CatalogStore.java`、`storage/RetentionPlanner.java`、`storage/BackupRepository.java`、`client/BackupManagerService.java`。测试扩展 catalog、reader、retention、repository、service 各 test 类。

- [ ] 格式 1 读取默认空备注和 false 锁定，普通备份写回仍为格式 1。首次元数据编辑升级格式 2，后续不降级。
- [ ] 回归格式 2 严格可选字段类型、80 码点和控制字符限制、格式 1 中新元数据拒绝、旧版读取器拒绝格式 2。
- [ ] 回归 N 个普通版本加锁定版本独立保留，隐藏依赖保留，删除锁定拒绝、解锁后按常规删除，OVERWRITE 锁定拒绝。
- [ ] 观察失败后扩展模型、流式读取与写入，所有模型复制路径保留元数据与格式。
- [ ] 原子提交与失败回滚回归证明旧索引和原可恢复归档保持，修改走同一 BACKUP_LOCK。
- [ ] 专项测试与两轮审查后提交。

## Task U4 元数据界面

涉及 `client/GuiBackupManager.java`、小型备注编辑界面、`client/BackupManagerViewState.java`、双语资源和 client 测试。

- [ ] 回归锁定标记、备注编辑/清空、80 码点、锁定后删除不可用、覆写不可锁定、索引升级解释文字。
- [ ] 显示普通/锁定数量和按归档名去重的存储量，更新成功后失效并重载列表，失败保留错误与已有状态。
- [ ] 小窗口、中文英文长文本、键盘返回与恢复活动锁定通过测试和客户端检查。
- [ ] 两轮审查后提交。
