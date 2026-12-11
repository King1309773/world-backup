# World Backup 开发交接

源码基线为 World Backup **1.5.0**，分支 `feat/restore-and-backup-usability`，提交 `75756b413452f6263dea1c02010edee56df96a50`。工程是 Minecraft 1.12.2 Forge 的单人世界备份模组。历史发布见 [GitHub 仓库](https://github.com/King1309773/world-backup)。

## 构建和验证

需要 **JDK 8**。工程使用 Forge 14.23.5.2860、ForgeGradle 3.0.197、Gradle Wrapper 4.9 和 stable 39-1.12 映射。用接收方本机的 JDK 8 设置 `JAVA_HOME`，确认 `java -version` 后在本目录运行以下命令。

```powershell
.\gradlew.bat test build --no-daemon --max-workers=1
```

首次构建需要下载 Gradle 和 Forge 依赖。若已有完整依赖缓存，可以加 `--offline`。如果 ForgeGradle 找不到缓存中的工具，可再加 `--init-script .\handoff\cached-forge-tools.init.gradle` 读取本地 ForgeGradle 缓存。项目 README 中的 `.toolchains` 路径属于原开发机的 JDK 布局，本机可直接使用自己的 JDK 8。成品为 `build/libs/worldbackup-1.5.0.jar`，检查构建的 `reobfJar` 任务与 `build/test-results/test` 的测试结果。

2026-11-28 的基线是 628 项测试通过、1 项因 Windows 文件名限制跳过。独立的 Forge 整合包验证了手动和退出备份、恢复副本实际进入、同名重试、命名及锁定。性能报告中的样本来自生成数据。历史记录中的 `.gradle/verification` 和 `run/` 路径指原机测试产物。 [1.5.0 验证记录](docs/verification/2026-11-28-backup-usability-and-exit.md)

## 代码入口

下列 Java 类位于 `src/main/java/com/rlcmj/worldbackup/`。回归测试在 `src/test/java/`，中英文文本在 `src/main/resources/assets/worldbackup/lang/`。

| 范围 | 入口 |
| --- | --- |
| Forge 注册、配置 | `WorldBackup.java`、`config/WorldBackupConfig.java`、`config/ConfigSnapshot.java` |
| 定时、手动、进出世界触发及快照 | `runtime/BackupCoordinator.java`、`runtime/WorldSnapshotController.java` |
| 全量、增量、覆写及保留策略 | `storage/BackupRepository.java`、`storage/RetentionPlanner.java` |
| 备份索引、校验及恢复 | `storage/CatalogStore.java`、`storage/StrictCatalogReader.java`、`storage/BackupRestorer.java` |
| 备份管理、恢复确认和恢复点编辑 | `client/GuiBackupManager.java`、`client/GuiRestoreConfirm.java`、`client/GuiBackupMetadata.java` |

## 继续改动时的兼容边界

- 普通备份使用配置的压缩档位。默认关闭的退出加速开关只影响退出备份。64 MiB 样本的成品复测中，混合样本快 7.1%，高熵样本耗时增加 1.5%。
- 格式 1 的索引仍可读取。首次有效保存名称或锁定升级该世界的索引到格式 2。锁定的恢复点及其增量依赖须在普通版本轮换中保留。
- 恢复为新世界目前使用 Windows 同盘无覆盖目录移动。覆盖恢复使用现有的完整性校验、安全副本和回滚流程。开发验证使用临时世界。
- 备份列表可优先校验选中版本。实际恢复时重新校验目标备份及其依赖。仓库写入仍串行执行。
- 本包是已提交文件的完整源码快照，另附此说明和本地缓存辅助脚本。运行环境、游戏存档、构建产物和 Git 历史需要从各自的来源取得。
