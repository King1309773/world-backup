# 性能与使用体验验证记录

## 已确认范围

2026-11-05 用户确认六项全部执行，并同意选择性恢复重建及首次元数据编辑升级索引。设计见 `docs/superpowers/specs/2026-11-05-performance-and-usability-design.md`，三份同日计划分别覆盖恢复与列表性能、使用体验、实机验收。当前目录新分支为 `feat/restore-and-backup-usability`。

## 新鲜基线

修改运行源码前执行 Java 8 离线 `test --rerun-tasks`，复用 `.gradle/cached-forge-tools.init.gradle`、IPv4/TLS、关闭 Forge 在线证书检查、3 GiB 构建堆、单 worker 及本机端口 9 的离线代理设置。退出 0，1 分 35 秒。解析 36 份 XML 得到 583 项，582 通过、1 条件跳过、0 failure、0 error。跳过项为 Windows 无法创建相应非法名称的 `BackupRestorerTest.unsafeNameDuringOriginalAuthenticationFailsClosedAndPreservesTemporaryRecovery`。当前环境实际运行了以前因链接权限跳过的测试。

原 1.4.0 JAR 及校验文件、编译类、测试 XML 和日志存入本次唯一目录 `.gradle/verification/six-improvements-33b84eb4817c46f884029b33702960f3/`。原 JAR SHA-256 为 `877165DA7B7D4910B9AD1BAB90E16D9B1A4ED3C3A9299C212311CD737A30C8B3`。

原实现恢复基准再次执行成功，6 类、6 次预热、18 次正式测量、隐藏来源损坏和真实发布回滚两项证明、24 次逐样本清理，残留 0。原始日志 SHA-256 为 `F36930A17C1A9C8E8C381E89DDDF509F204434E50F1720362C6DDC45A06FF819`，已归档为同目录 `baseline-restore-raw.log`。这次结果将与同机新版比较，不能直接与十月的数字混用。

| 基线场景 | 总耗时中位数 ms | 重建耗时中位数 ms | 重建载荷读取字节 | 重建写入字节 |
| --- | --- | --- | --- | --- |
| 独立全量 | 75.872401 | 28.824199 | 4202496 | 2101248 |
| 基底加 2 个增量 | 79.720100 | 38.906700 | 3678208 | 1839104 |
| 基底加 10 个增量 | 151.254500 | 93.096200 | 7872512 | 3936256 |
| 8 MiB 文件连续变化 5 次 | 1329.130400 | 841.570800 | 100671488 | 50335744 |
| 2048 个 1 KiB 文件 | 9718.357499 | 7245.234800 | 4194304 | 2097152 |
| 删除后重现 | 62.949200 | 30.330700 | 794624 | 397312 |

字节为真实载荷逻辑流计数。缓存未清空，JIT、杀毒和其他应用负载未隔离，数字是生成夹具的本机三样本中位数。最终树、原世界安全副本及失败保护在计时外核对。

## 独立客户端准备

新测试实例为 `run/qa-20261105-33b84eb4/`，已复制 BETA3 的 mods、config、scripts、resources、resourcepacks、bendspacks、structures、CustomSkinLoader 和本地 natives。测试实例中使用保存的 1.4.0 JAR，顶层为 296 个模组 JAR，准备时没有 saves。原有实例目录和世界未纳入测试。

测试启动器使用本地 Java 8 和 50 个已缓存的 Windows 运行依赖，Log4j 等重复 Maven 坐标按版本描述中最后一项选择。缺少普通 lwjgl-platform 占位 JAR 时已核对本地 Windows natives 归档并使用单独 natives 目录。启动器仅使用离线 QA 名称、固定测试 UUID 和无效占位 accessToken，没有读取启动器账户凭据。

预设窗口 1100×720、中文、8 区块视距、60 FPS 上限、关闭垂直同步、GUI 缩放 2。准备完成尚不计为客户端启动或实机验收通过。

首次启动进程 51092 停在汉化自动更新器的在线下载。线程转储显示主线程在 `I18nUpdateMod.init` 的 `ResourcePack.downloadFull` 中等待 SocketInputStream，并未进入游戏窗口或打开世界。已终止本次自有测试进程，只在独立实例将 `[自动汉化更新] I18nUpdateMod-3.7.0-all.jar` 改为 `.jar.disabled`，原实例保持。该 JAR SHA-256 为 `66FC7F6DEBCA5BFE6D7C6AA392F6E23A712DC018AE71CBB6E0B214FF6A28142D`。新旧测量采用相同的测试实例设置，报告须披露这项环境调整。

## P1 过程

首次实现提交 `4e70fcc` 的专项为 129 项，128 通过、1 平台条件跳过。原实现写入 21 字节而最终内容仅 11 字节的回归先失败，再通过。实施者还用直接提取入口回归发现并修复目录被替换后的临时载荷清理问题。

独立规格审查进一步指出外层 restoreMeasured 的最终清理仍可能删除替换后的普通目录。已要求实施者补上外层带哨兵的失败回归、保存红阶段证据，并把最初创建目录的身份传递给最终清理。该发现解决和复审完成前，P1 不标记通过。

修正提交 `42a4b46` 将创建后的原始目录身份传入重建和最终清理。外层目录替换回归先失败，再通过；清理拒绝删除替换目录，清理异常作为 suppressed 保留在原始错误下。最新专项仍为 129 项、128 通过、1 条件跳过、0 failure/error。规格复审及随后独立质量审查均批准，无遗留项。证据在 `.gradle/verification/p1-selective-rebuild/outer-cleanup-*`，P1 完成。尚未用新实现跑性能对比，不宣称耗时改善。

## 实施进度

- [x] 已确认方案、保存基线包、新鲜全量测试和原恢复测量。
- [x] P1 选择性恢复重建及两轮审查。
- [x] P2 列表优先级与会话续传及审查。见[后续验证](2026-11-27-restore-list-client-performance.md)。
- [x] U1 可操作的错误信息，涵盖空间、归档和依赖错误的回归。见[1.5.0 验证](2026-11-28-backup-usability-and-exit.md)。
- [x] U2 恢复为新世界，使用 Windows 同盘无覆盖发布。见[1.5.0 验证](2026-11-28-backup-usability-and-exit.md)。
- [x] U3/U4 格式升级、命名锁定与界面及复审。见[1.5.0 验证](2026-11-28-backup-usability-and-exit.md)。
- [x] 恢复前后对比与备份实机采样。见[后续验证](2026-11-27-restore-list-client-performance.md)。
- [x] 恢复副本提交、同名重试、进入副本，以及命名和锁定的客户端验收。见[1.5.0 验证](2026-11-28-backup-usability-and-exit.md)。
- [x] Java 8 全量构建、成品核对和验证记录。见[1.5.0 验证](2026-11-28-backup-usability-and-exit.md)。
