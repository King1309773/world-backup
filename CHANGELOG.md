# 更新日志

## 1.20.0（2026-12-29）

- **归档发布器、增量依赖快照与深度审计安全/吞吐加固（`ArchivePublisher` + `SnapshotDependency` + `RepositoryIntegrityAuditor` + `BackupManagerService` + `RestoredTreeVerifier`）**：
  - `ArchivePublisher.PublishFileState` 补齐 `isOther()` 与 Windows `0x400` 重解析点（fail-closed）校验；发布目标及回滚暂存探测统一改为共享 `RestoredTreeVerifier.existsFailClosed`（仅捕获 `NoSuchFileException`），避免 `AccessDeniedException` 导致跳过回滚保护或误删目标；归档指纹读取与回滚复制缓冲从 `8 KiB` 提升至 `64 KiB`。
  - `SnapshotDependency` 补齐 `isOther()` 与 Windows `0x400` 重解析点（fail-closed）校验（持久化 `dosReader` 供 `verify` 复用、统一使用规范路径与完整 `FileTime` 精度），使预检与提交期间对 `index.json` 和父归档的身份校验与仓库层完全对齐。
  - `RepositoryIntegrityAuditor`、`RestoredTreeVerifier.validateCatalogFile` 与 `BackupManagerService`（`measureInitialStorage`/`measureCompletedStorage` 探测 `repository`，`compactLocked` 与审计探测 `repository` 和 `index.json`，并向审计透传 `dosReader`）统一采用 `NoSuchFileException` fail-closed 存在性探测，防止不可读/权限受限仓库被静默视作“空健康仓库”，并细分缺失与损坏归档异常分类。
- **安全副本列表文案净化（`GuiBackupManager`）**：`formatSafetyPrimaryLine` 在解析完时间戳后对展示名称执行不截断尾部时间戳的 `BackupErrorFormatter.sanitizePathText` 净化，过滤 `§` 颜色码与控制字符。

## 1.19.0（2026-12-29）

- **全生产模块 DOS 重解析点 Fail-Closed 统一加固**：`RestoredTreeVerifier`、`SafetyCopyStore`、`BackupManagerService`、`WorldSnapshotController` 与 `BackupManagerListLoader` 的 Windows `dos:attributes` 检查统一收紧为 fail-closed——当文件系统支持 DOS 属性视图却返回 `null` 或非 `Number` 值时默认视作高危重解析点拒绝访问（仍仅对不支持 DOS 视图的 `UnsupportedOperationException` 放行）。
- **新世界恢复与原子写入安全/吞吐加固（`NewWorldLevelData` + `NewWorldPublisher` + `ArchiveStore` + `AtomicFiles` + `BackupManagerService`）**：
  - `NewWorldLevelData.rename` 移除会跟随符号链接的 `Files.size(level)`，改为基于 `NOFOLLOW_LINKS` + `isRegularFile` + `!isOther` + Windows `0x400` 重解析点 + 精确 `toRealPath()` 相等性与读取/写入前后文件身份状态校验（附压缩输入受限流与 `TRUNCATE_EXISTING`），将 GZIP/NBT 读取缓冲区提升至 `64 KiB`，并在替换时优先使用 `ATOMIC_MOVE`；
  - `NewWorldPublisher` 将新世界重名探测与暂存根检查改为捕获 `NoSuchFileException` 的 fail-closed 模式，防止 `AccessDeniedException` 等 I/O 异常被误判为路径可用；
  - `ArchiveStore.SourceState`（同时消除叶路径重复属性查询）、`AtomicFiles`（含自愈备份读取后复检与 `64 KiB` 缓冲输出）、`SafetyCopyStore.copySafetyTreeToStaging`（逐级安全建目录与源读取后复检）与 `BackupManagerService`（删除前精确规范路径校验、`NoSuchFileException` 异常分流及盘容统计跳过重解析点）补齐 `isOther()` 与 Windows `0x400` 重解析点防护；
  - `RestoreConfirmationFormatter` 与 `GuiRestoreConfirm` 对覆盖恢复、恢复为新世界及重名冲突提示中的所有世界名执行 `BackupErrorFormatter.sanitizeDisplayText` 净化，防止含 `§` 颜色码或控制字符的存档目录名干扰确认弹窗。
- **文档同步**：补全 `CHANGELOG.md`（`1.13.0`～`1.19.0`）与 `README.md` 的命令、导出、安全副本及维护取消功能说明。

## 1.18.0（2026-12-29）

- **真实 Minecraft 1.12.2 `skipUnchangedBackups` 修复（`ChangeDetector`）**：升级 `stats/*.json` 规范哈希为 `stats-v2`，采用严格流式 `JsonReader`（`setLenient(false)`、强校验 `END_DOCUMENT`、解析期深度上限 `32` 免疫深层嵌套 `StackOverflowError`、`DigestOutputStream`）与严格 UTF-8 解码，正确处理含嵌套对象/数组的原版与模组统计文件（如 `achievement.exploreAllBiomes` 与 `IJsonSerializable`）；将 `level.dat` 读取改为受限流式（消除 64 MiB 整文件堆分配），并为 `ChangeDetector` 与 `AnvilRegionCodec.splitStreaming` 补齐读取前后 `BasicFileAttributes`、直接父目录及 Windows `0x400` 重解析点校验。
- **零临时文件迁移语义哈希（`LegacyToCasMigrator`）**：全量与超大（`> 4 MiB`）传统归档迁移至格式 3 CAS 时直接基于内存字节/流计算 `level.dat` 与 `stats/*.json` 语义哈希，避免额外落盘。
- **`RestoreStagingStore` 与 `PackCompactor` 收敛加固**：`RestoreStagingStore` 改为基于规范 `saves/.worldbackup-restore` 键持 `RepositoryLocks` 读写锁并 fail-closed 处理异常 DOS 标志；`PackCompactor.deleteRegularQuietly` 在删除前强制校验直接父目录 `toRealPath()`、`NOFOLLOW_LINKS` 与 `0x400` 重解析点。

## 1.17.0（2026-12-29）

- **CAS 与旧版迁移 I/O 吞吐升级**：`LegacyToCasMigrator` 引入 LRU 上限为 16 的 `ZipFilePool` 复用已打开 ZIP 句柄并配合 `64 KiB` 缓冲临时提取超大 `.mca`；`PackStore` 将文件通道切片提升至 `64 KiB` 并复用 `16 KiB` 压缩缓冲；`CasRecipeStore` 为 `GZIPInputStream`/`GZIPOutputStream` 与缓冲流统一启用 `64 KiB` 缓冲。
- **子目录校验收拢与详情页校验取消同步**：提取共享 `RestoredTreeVerifier.resolveSubdirectory`（先检 `NOFOLLOW_LINKS` / `isOther()` / Windows `0x400` 再调用 `toRealPath()` 并复核身份）供 `PackStore` 与 `CasRecipeStore` 共用；`GuiBackupDetails` 与外部 `/wb verify` 取消状态同步、自动清理横幅，并使用不截断长路径的 `BackupErrorFormatter.sanitizePathText` 展示差异路径。

## 1.16.0（2026-12-29）

- **单遍安全副本导出与 `64 KiB` 扫描缓冲**：`SnapshotScanner` 读取缓冲由 `8 KiB` 提升至 `64 KiB`；`WorldZipExporter.exportSafetyCopyZip` 合并为单遍扫描写出并附带读取前后 `SafetyFileEntry`（大小、修改时间、文件键）防撕裂复核；`clampExportStem` 同时按完整 Unicode 码点约束 UTF-16（`<= 200`）与 UTF-8（`<= 240`）上限且在保留名回退时保留时间戳后缀。
- **管理器内一键取消维护任务与单锁 CLI 导出**：`BackupCoordinator` 暴露活动维护类型，`GuiBackupManager` 的「整理空间」/「迁移 CAS」按钮在运行期切换为竞态安全的「取消」入口，并对不可读安全副本禁用恢复与导出；`WorldZipExporter` 新增单读锁 `VersionSelector` 重载消除 `/wb export` 重复读索引并扩充 `/wb list`、`/wb export` 的 Tab 补全。

## 1.15.0（2026-12-29）

- **安全副本导出独立 ZIP 与高效 CLI 列表/导出选择器**：新增 `WorldZipExporter.exportSafetyCopyZip` 与 `GuiExportZip.forSafetyCopy`，在备份管理器的「安全副本」页提供「导出存档包」入口；新增 `/wb list [1-20]`（附带 8 位短 ID）及 `/wb export [cancel|#N|<id|shortId|prefix>]` 快捷定位导出。
- **目录与解压安全性能细节**：`CatalogStore` 补齐 `64 KiB` 缓冲摘要读取；`ArchiveExtractor` 补齐 Windows `0x400` 重解析点防护；安全副本导出与删除统一加锁并区分空安全副本错误提示。

## 1.14.0（2026-12-29）

- **低空间安全可取消整理、`/wb export` 与详情页快捷导出**：`PackCompactor` 引入可取消的磁盘空间安全整理，并在配额淘汰触发的低空间场景保留安全边界；新增 `/worldbackup export`（`/wb export`）命令流式导出独立标准 `.zip` 存档包并保护活动临时文件；`GuiBackupDetails` 新增「导出存档包」快捷按钮；`BackupCoordinator` 隔离不同维护任务类型防止状态串扰。

## 1.13.0（2026-12-29）

- **流式 Anvil 分片与 4 MiB 有界 CAS 写缓冲**：`AnvilRegionCodec` 与 `BackupRepository` 改为流式区域分片与 `4 MiB` 堆上限写缓冲，显著降低大世界备份时的峰值内存占用并批量探测可用空间。
- **安全副本时间/体积渐进展示、`/wb list` 与 `/wb compact` 及重解析点加固**：备份管理器「安全副本」页展示解析后的本地时间与异步渐进式体积；新增 `/worldbackup list` 与 `/worldbackup compact [cancel]` 客户端命令；全仓库统一加强 Windows `0x400` 重解析点与 `isOther()` 防护。

## 1.12.0（2026-12-29）

- **一键恢复安全副本（“撤销恢复”，`SafetyCopyStore.restore` + `GuiBackupManager`）**：备份管理界面切入「安全副本」视图后，新增「恢复安全副本」按钮（经二次确认并走单飞恢复通道执行）。系统先完整校验安全副本树（拦截符号链接、特殊文件、Windows 重解析点与缺失 `level.dat`）、扫描生成清单并在 `worldbackup-tmp/` 暂存复检副本（源安全副本本身保持完好不改动），再复用与常规恢复完全一致的 `OverwriteRestoreTransaction` 原子交换事务，将当前世界移入新的安全副本保护后替换生效并自动刷新客户端存档列表缓存，任何异常均自动回滚。
- **全仓库统一重解析点安全加固与详情页时间精化**：为 `PackCompactor.deleteRegularQuietly` 与 `BackupManagerListLoader.hasCatalog` 补齐 Windows `0x400` 重解析点拦截，使存储层与目录加载层安全校验口径 100% 统一；`GuiBackupDetails` 顶部对比按钮时间戳改为包含秒级精度，避免同一分钟内多个无标签恢复点在切换对比时文案重名。

## 1.11.0（2026-12-29）

- **高性能作用域 Pack 读取会话与编解码器复用（`PackStore.PackReadSession` + `PackWriteSession`）**：新增带 LRU 上限（32 句柄）的作用域读取会话，在 CAS 恢复（`BackupRestorer`）、独立 ZIP 导出（`WorldZipExporter`）、空间整理压缩（`PackCompactor`）及深度 SHA-256 审计（`RepositoryIntegrityAuditor`）全程复用已校验的 `.wbpk` `FileChannel`、zlib `Inflater` 与 `MessageDigest`，并在 `PackWriteSession` 中复用 `Deflater`，大幅削减 Windows NTFS 上万次区块读取时的重复打开/关闭文件句柄与原生编解码器分配开销；同时为 `PackStore` 与 `CasRecipeStore` 补齐 Windows 重解析点（`0x400`）安全校验。
- **多包重复块透明故障转移与低内存旧版审计**：`PackStore.PackIndex` 现保留重复数据块的全部跨包副本位置（零额外常驻开销），当主副本包遭遇暗损但其他包中仍存有完好副本时，`BackupRestorer` 与 `WorldZipExporter` 自动切换至已验 SHA-256 的健康副本无感完成恢复与导出，而 `RepositoryIntegrityAuditor` 仍会审计全部副本并精准报告损坏包；同时优化旧版 ZIP 深度审计缓存为轻量元数据，不再在堆内重复留存完整 `SnapshotManifest` 副本。
- **恢复点详情页支持任意历史版本对比与传统依赖链展示（`GuiBackupDetails`）**：详情页右上角新增「对比：上一版本 / 初始基线 / 任意更早版本」切换按钮（并支持 `Left`/`Right` 方向键快速切换），可直接对比任意里程碑与当前恢复点之间的全部文件变动；传统增量恢复点额外展示 `父链 / 基线` 依赖信息；同时调整备份管理页顶部按钮高度与间距，消除与顶部统计行的 2px 边缘紧贴。

## 1.10.0（2026-12-29）

- **全量载荷 SHA-256 深度完整性审计器（`RepositoryIntegrityAuditor` + `/worldbackup verify` + 详情页「深度校验」）**：新增按需只读深度审计引擎，持仓库读锁遍历所有可见恢复点，校验全部 `.wbpk` 包头/索引/包尾、对全部可见 CAS 恢复点引用的数据块载荷去重解压并重新计算 SHA-256（核对配方与索引清单一致性，揪出包头/包尾完好但内部数据静默比特翻转的暗损），并对旧版 ZIP 恢复链逐条目校验 CRC-32、尺寸、SHA-256 与清单/增量元数据一致性；支持单人世界命令行 `/worldbackup verify` / `/worldbackup verify cancel`（别名 `/wb`）与备份详情页「深度校验 (SHA-256)」/「取消校验」一键触发与中止，退出世界时自动优雅取消不阻塞停服，检出损坏时自动刷新列表缓存并在日志与界面中指出受影响恢复点与首个损坏包名。
- **恢复点文件级详情检视器（`GuiBackupDetails` + `VersionDiffSummary.detailedBetween`）**：在备份管理界面双击任意恢复点、按 `Enter` 或点击左上角「详情」按钮，即可打开文件级变动检视页：完整展示时间戳、标签、锁定状态、存储格式（格式 3 CAS / 旧版 ZIP）、逻辑与归档体积、耗时、版本 ID 与语义哈希摘要；按 `|字节增量|` 降序排列所有较上一恢复点的新增/修改/删除文件并附带正负字节变化，支持「全部 / +新增 / ~修改 / -删除」分类筛选与鼠标滚轮/键盘滚动。
- **独立 ZIP 导出损坏包隔离（`WorldZipExporter`）**：与恢复器 `BackupRestorer` 对齐，当 `packs/` 中存在损坏 `.wbpk` 时不再一刀切阻断全部导出，只要所选健康恢复点所需的全部数据块均位于健康包中即可正常流式导出，仅当所需数据块确实缺失于损坏包时才精准报告对应损坏包名。
- **`v1.9.0` 遗留 10 项细节加固清零**：`LegacyToCasMigrator` 前置磁盘空间估算计入单文件最大 `.mca` 临时重建空间、删除旧 `.zip` 前增加 `!retainedArchives.contains(...)` 防御守卫、提交后压缩与体积统计改用非取消句柄；`BackupRepository` 纯 CAS 可见配额模拟改用准确引用计数映射；`PathExclusionMatcher` 大小写无关保护 `Level.dat`；`VersionDiffSummary` 严格限定数值维度目录 `DIM-?<digits>`；`DimensionChangeBackupPolicy` 在同 tick 协调器忙拒时回滚冷却；`GuiBackupMetadata` 复用 `GuiMilestonePrompt.evaluatePasteReplacement` 并门控小窗隐藏态粘贴；`BackupListState` 追踪含隐藏父链在内的全部旧版 ZIP；`GuiBackupManager` 忙态同步禁用搜索框，并统一中英文 diff 文案。

## 1.9.0（2026-12-28）

- **备份管理界面全面升级（搜索/锁定筛选、版本变动摘要与滚轮/键盘导航）**：备份管理界面新增关键词搜索框（匹配标签、版本 ID、触发类型、模式与格式化时间）与「仅锁定」筛选切换；选中任意恢复点时零额外磁盘 I/O 展示较上一历史版本的改动摘要（新增/修改/删除文件数及受影响维度：主世界、下界、末地与模组 `DIM*`）；新增鼠标滚轮翻页与 `Up`/`Down`/`PageUp`/`PageDown` 键盘行选择与翻页。
- **免快捷键游戏内入口（`Esc` 暂停菜单快捷按钮 + `/worldbackup` 客户端命令）**：`Esc` 暂停界面右下角新增「立即备份」与「里程碑」快捷按钮（`showPauseMenuActions = true`，窄窗口自动隐藏并自动避让左下角状态栏）；新增客户端命令 `/worldbackup now`、`/worldbackup milestone [标签...]`、`/worldbackup status`（别名 `/wb`）及 Tab 补全。
- **整合包路径排除规则（`excludedPaths`）**：新增可配置的相对路径 glob 排除列表（支持 `*`、`**`、`?`、`dir/`），同时接入世界暂停暂存阶段（`WorldSnapshotController.NioSnapshotStager`）与扫描阶段（`SnapshotScanner`），既缩小归档体积也缩短主线程暂存时间；硬保护 `level.dat` 永不被排除，对越界路径或非法语法立即报错拒绝。
- **旧版 ZIP → 格式 3 Packfile CAS 一键无损迁移（`LegacyToCasMigrator`）**：当存档仓库存在旧版格式 1/2 `.zip` 且启用块级去重时，备份管理界面显示「迁移 CAS」入口（经二次确认并走单飞维护任务执行）：预先完整校验所有可见旧版恢复链，按时间顺序将全量与多步增量链无损打包进 `.wbpk` + `.wbsnap.gz`（保留原 ID、时间、触发类型、标签、锁定与完整清单，并补算 `semanticHash`），全部新配方校验通过后原子替换 `index.json`、丢弃多余隐藏增量父链并清理旧 `.zip`；任何校验或磁盘空间异常均在修改索引前安全回滚、零数据损失。
- **挂机暂停定时备份 & 切维度冷却备份**：新增 `pauseScheduledWhenAfkMinutes`（默认 `0` 关闭，范围 `0～1440`），玩家长时间静止且无视角转动/交互时自动暂停定时备份倒计时并在暂停状态栏标注“挂机暂停”；新增 `dimensionChangeBackupEnabled`（默认 `false`）与 `dimensionChangeCooldownMinutes`（默认 `10`），切换维度时以全新 `DIMENSION_CHANGE` 触发类型在冷却外自动备份（初始进入世界绝不误触发）。
- **`v1.8.0` 遗留 9 项审查细节清零**：`BackupRepository.enforceQuota` 升级为 `O(V+|B|)` 增量 CAS 块引用计数模拟；`WorldZipExporter` 统一复用 `ConfigSnapshot.EXPORTS_DIR_NAME`、校验仓库身份后再建导出目录、使用短临时前缀避免超长中文世界名溢出、校验跳过 `session.lock` 并加固回读 `toRealPath()`/重解析点检查；修复 `GuiExportZip` 忙态旧进度残留与打开目录报错颜色、`GuiMilestonePrompt` 隐藏态 `Ctrl+V` 门控，并补齐 GFS 边界重叠、跨年 ISO 周与退出触发 CAS 配额清扫单测。

## 1.8.0（2026-12-25）

- **零临时目录流式独立存档包导出（`WorldZipExporter` + `GuiExportZip`）**：备份管理界面翻页栏右侧新增「导出存档包」，可将任意已通过检查的恢复点（无论底层为格式 3 Packfile CAS 还是格式 1/2 全量/多步增量/覆写 ZIP 链）直接流式重建为标准 `.zip` 存档包，输出至独立保留目录 `<游戏目录>/worldbackup-exports/<世界文件夹>-<时间戳>-<短ID>.zip`（重名自动追加 `-2`、`-3` 绝不覆盖，内部以 `<世界文件夹>/` 为根前缀并剔除 `session.lock`，解压到任意 Minecraft `saves/` 目录即可直接游玩）。`<= 16 MiB` 的 `.mca` 区域在内存重建，超大 `.mca` 使用带空间预检的单文件临时流式重建；写出后逐条目回读校验 CRC-32、尺寸与 SHA-256，支持中途取消、发布取消竞态回滚及完成后一键打开导出目录。
- **游戏内快捷里程碑锁定备份（`key.worldbackup.milestone` + `GuiMilestonePrompt`）**：新增默认未绑定的快捷键「创建里程碑备份（命名并锁定）」，在单人世界中按下即弹出可暂停游戏的快捷输入框，默认预填并全选带时间戳名称（如 `里程碑 2026-12-25 09:51`）；支持最多 80 个码点校验与 `Ctrl+V` 安全粘贴，按 `Enter` 单次原子创建并自动锁定（`pinned = true`）该恢复点（若当前配置为 `OVERWRITE` 模式则当次自动提升为 `FULL` 模式以支持锁定，且不受 `skipUnchangedBackups` 跳过）。`HUD_SMART` 通知策略下保留里程碑完成回执，`ERRORS_ONLY` 下仅输出配额/故障告警。
- **GFS 按日/按周分代保留与单存档空间配额（`RetentionPolicy` + `RetentionPlanner` + 按批次内存淘汰）**：新增 `dailyRetentionCount`（默认 `0`，范围 `0～365`）与 `weeklyRetentionCount`（默认 `0`，范围 `0～104`），在 `maxVersions` 最近普通恢复点与锁定恢复点之外按自然日和 ISO 自然周分代保留历史普通恢复点；新增 `maxRepositorySizeMiB`（默认 `0` 不限制，范围 `0～1048576`），超限时先积极回收既有死数据块（非退出路径），再在内存中精确模拟并单批次淘汰最旧的未锁定普通恢复点（绝不删除锁定备份与刚创建的最新备份，也不会为 0 字节收益隐藏仍被存活增量依赖的传统祖先恢复点；遇到损坏配方或损坏包时安全中止淘汰并输出独立告警）。

## 1.7.1（2026-12-24）

- **仓库存储占用可视化与渐进式统计（`RepositoryStorageStats`）**：备份管理界面顶部实时展示当前存档备份仓库的实际磁盘占用、区块级去重/压缩节省比例以及可回收碎片空间（两阶段渐进式度量，并发目录变更时自动门控防竞态）。
- **一键手动空间整理与打开目录**：备份管理界面新增翻页栏左侧「整理空间」（`PackCompactor.eager()` 积极回收任意死数据块、合并 `< 4 MiB` 小包并清理残留 `.building`/孤儿配方，遇到损坏归档时安全跳过并提示具体文件名）与右上角「打开目录」（经重解析点/符号链接安全校验后在系统文件管理器中打开当前存档备份目录或 `restore-safety` 目录）。
- **HUD 编辑器细节打磨与跨时区可重现构建**：缓存 HUD 编辑器预览样本避免每帧分配、按钮文案按像素自适应防溢出、修正暂停栏超长耗时单位与损坏 CAS 链统计防护，并统一构建归档排序与本地锚定 DOS 时间戳，实现跨时区逐字节一致的可重现 JAR 构建。

## 1.7.0（2026-12-19）

- **原生 `SKIPPED` 终态与冻结/后台阶段区分**：自动备份因无实质变动跳过时，HUD 显示柔和灰蓝 `无变动已跳过`（停留 `1.5 s`，不再误报绿色 `100%` 已完成）；运行期自动区分 `[暂停保存]`（琥珀色，服务端短暂冻结保存/扫描/暂存）与 `[后台]`（青蓝色，可正常游玩），失败终态停留延长至 `4.0 s`。
- **HUD 2.0 视觉与平滑动画升级**：紧凑样式升级为 `8 px` 步进（`96 ~ 196 px`）且同阶段单调防抖的自适应胶囊宽度；新增左侧 `2 px` 状态色条、微描边底衬与阴影文字提升雪地/高空可读性；加入 `150 ms` 淡入、`400 ms` 淡出（含低 Alpha 防闪与 `GL_BLEND` 文字混合保护）及帧间平滑进度条。
- **`MINIMAL`（极简）样式与 `Esc` 暂停页状态栏**：新增 `MINIMAL` 样式（后台仅显示 `68×6 px` 细条，仅在世界冻结保存或失败/取消时自动展开文字）；在 `Esc` 暂停界面左下角零磁盘 I/O 低调显示暂停中的定时备份倒计时与本次会话上次备份结果（可通过 `showPauseMenuStatus` 开关）。
- **智能聊天栏免刷屏（`chatNoticeMode`）**：新增 `HUD_SMART`（默认）、`ALL`、`ERRORS_ONLY` 三档策略；默认在开启 HUD 时隐藏自动备份的常规开始/成功/跳过聊天刷屏，仅保留手动备份完成回执与全部失败或告警。
- **可视化拖拽 HUD 位置编辑器**：在 `Mod Options -> World Backup` 配置页右上角内嵌「调整 HUD 位置…」入口（`GuiHudPositionEditor`），支持世界内半透明背景实时透视对齐、鼠标拖拽、四象限自动归算、`6 px` 角落磁吸（按住 `Alt` 自由拖动）、方向键 `1 px`（`Shift` `10 px`）微调、三种样式与五种状态实时预览及一键重置。

## 1.6.0（2026-12-19）

- **格式 3 区块级 Packfile CAS 存储**：新增 `packs/*.wbpk` 自索引包文件与 `snapshots/*.wbsnap.gz` SHA-256 校验快照清单（`AnvilRegionCodec`、`PackStore`、`CasRecipeStore`），对 `.mca` 区域文件进行区块级去重存储；新增 `PackCompactor` 崩溃安全标记-清扫 GC 与冷包合并压缩。新增配置开关 `chunkDeduplicationEnabled`（默认 `true`），保留格式 1/2 ZIP 仓库完全向后兼容。
- **无实质变动自动跳过备份**：新增 `ChangeDetector`，自动备份时忽略 `session.lock`、`level.dat_old`、`level.dat` 易变时钟/天气字段、`.mca` 仅扇区偏移/时间戳变化及 `stats/*.json` 中的 `stat.playOneMinute`/`stat.timeSinceDeath`；解析异常时安全回退（fail-closed），手动备份始终执行。新增配置开关 `skipUnchangedBackups`（默认 `true`）。
- **稳定性、安全性与可用性**：修复 LWJGL 2 下 `ProgressRenderer` 的 `glGetFloat` 缓冲尺寸不足（16 元素下限）问题；在 Esc 暂停界面冻结备份倒计时并限制延迟清理重试次数；备份管理器新增恢复暂存目录清理入口与行日期缓存；加强保留路径拦截、清单与 NBT 解压上限、单仓库读写锁、符号链接校验、大小写重命名回退及 UI 文本净化。
- **性能与架构**：消除热路径逐路径正则编译与 `BigInteger` 百分比分配，引入写时复制 `SnapshotManifest`、可复用散列器/缓冲区与 `fitText` 二分查找；拆分 `ArchiveStore`、`BackupRestorer`、`BackupCoordinator` 模块边界并新增字节码架构边界测试 `ArchitectureBoundaryTest`。

## 1.5.0 — 本地测试版（2026-11-28）

- 退出备份新增可选的「速度优先」。默认沿用普通归档压缩档位，开启后仅退出备份使用快速压缩。
- Windows 单人世界可以将备份恢复为独立的新世界。恢复前完整校验来源，并在发布已校验副本时保护同名存档。
- 空间不足提示增加检查位置、可用空间和需求下界。备份管理器可打开完整错误详情，缺失或损坏归档提示包含可确定的文件名。
- 可命名和锁定全量或增量恢复点。锁定及其依赖独立保留，管理器显示额外占用。首次有效保存名称或锁定升级该世界的索引到格式 2。
- 合入选择性恢复重建、小文件路径查询优化、选中恢复点优先检查，以及取消确认后可继续检查的改动。

## 1.4.0 — 本地测试版，未发布（2026-11-01）

- 新增可选后台逻辑读取限速，默认 0 不限速，范围 0～1024 MiB/s；一个备份任务共享开始时捕获的额度。暂停暂存、退出备份、列表/恢复、提交/回滚与清理不限速，原 30 分钟超时及仓库串行保护保持。
- 索引改为严格流式解析，减少完整文本和 JSON 树中间副本；保留字符/深度限制、未知字段严格遍历、错误分类、取消及最终模型校验。格式、保存和原子发布逻辑不变。
- 恢复增加阶段计时和真实流工作量日志，用于定位来源校验、重建和复检成本。未改变恢复重建算法，未削减完整性校验、安全副本或回滚。
- 生成大清单的堆池峰值和中位数降低约 20%，解析中位耗时降低约 3%；人工填充/未知字段收益更大，部分错误小输入更慢。完整形状、GC、固定堆和冷 JVM 限制见[索引对比](docs/performance/2026-10-31-streaming-catalog-results.md)，不作为客户端或实际恢复提速保证。
- Java 8 干净 `clean test build` 成功：583 项中 549 通过、34 平台条件跳过、0 失败；成品完整性、版本、双语、AT 与 Java 8 检查通过。仅生成本地测试版，未安装、推送、打标签或发布；实机验收待完成，见[验证记录](docs/verification/2026-10-31-storage-performance.md)。

## 1.3.0 — 本地测试版，未发布（2026-10-25）

- 备份管理列表先显示合法目录中的版本信息，再后台逐项检查完整恢复链；最新版本优先，同时间以版本 ID 固定排序。
- 明确区分“检查中”“可恢复”和“不可恢复”，显示已检查恢复点数量。某条目通过后即可进入恢复确认，不必等待其他版本。
- 校验期间保留浏览和翻页；删除仍等待整批检查结束。关闭、切换或重新加载列表会取消旧检查，过期结果不会更新新界面。
- 为检查计数和列表分别留出位置，小窗口不显示或响应被裁切的条目；游戏内 HUD 与恢复确认安全警告不变。
- 保留共享增量链缓存、完整归档校验、恢复前独立预检、安全副本与回滚。不修改备份格式，不优化还原后的世界进入过程。
- 干净构建成功；517 项测试中 483 项通过、34 项因平台/链接权限条件跳过、0 失败。补齐列表检查后归档被改动时实际恢复仍拒绝的回归测试，并修正旧测试在恢复回调内部判断链接能力的夹具问题；恢复实现未改动。
- 仅生成本地测试构建；未安装、打标签、推送或发布。详细结果见[验证记录](docs/verification/2026-10-23-progressive-backup-list.md)和[模拟性能报告](docs/performance/2026-10-24-backup-list-results.md)，真实客户端交互尚未验证。

## 历史版本

既有发布说明保留在 `releases/v1.0.0/` 与 `releases/v1.0.1/`；本轮不改写历史发布包及说明。1.1.0、1.2.0、1.2.1 的本地验证记录见 README 的验证状态部分。
