# World Backup 紧凑 HUD 验证记录

## 范围

依据已获用户确认的[设计](../superpowers/specs/2026-10-21-compact-backup-hud-design.md)和[实施计划](../superpowers/plans/2026-10-21-compact-backup-hud.md)，在原目录的 `feat/compact-backup-hud` 分支开发。只调整游戏内备份 HUD 的紧凑默认、位置偏移和较淡背景；不改管理/恢复界面、安全提示或后端事务。

本轮仅交付本地测试构建，不安装、推送、打标签或发布，不打开已有用户世界。原有未跟踪的 1.0.1 发布 JAR 保留。新增三个配置使总配置数由 13 项变为 16 项。

## 自动化证据

- 基线：使用计划中的 Java 8 / 本机缓存命令重新执行 `test --rerun-tasks`，退出 0，`BUILD SUCCESSFUL in 1m 26s`；28 个套件、459 项测试，0 failure、0 error、1 项既有 Windows 非法文件名条件跳过。
- 首个预期失败：新增 HUD 专用视图模型的反射入口断言，在模型存在前执行；1 项测试、1 项 assertion failure、0 error，提示缺少紧凑 HUD 模型，命令退出 1。主代理独立读取 XML 核对了失败原因。
- 配置入口断言在缺少 `backupProgressStyle` 时按预期失败；随后补齐样式、偏移、范围和快照。布局/文字/本地化/下拉选项一组观察到 8 项预期失败，补齐后首轮定向命令退出 0；最终行为测试改为直接使用类型和 API，而非用反射掩盖实现异常。
- HUD 绘制接线与详细 HUD 数值完整性先出现 2 项预期失败，再补齐 HUD 专用绘制入口和文字规则。随后六个相关套件的 78 项测试全部通过（命令退出 0，0 failure、0 error、0 skipped），主代理独立解析 XML 核对。
- 主代理源码复核发现短详细 HUD 省略标题时，成功阶段可能只有 100% 而没有“已完成”。新增中英文、全终态和临界文字宽度用例先观察到 `Visible terminal stage must name Completed` 的 1 项断言失败，主代理读取 XML 复核；修正限制在 HUD 专用终态文字，不改共享管理/恢复面板。
- 功能提交 `447140e` 仅包含 13 个许可的源码/资源/测试文件。修正短详细 HUD 终态后，完整无过滤 `test` 命令退出 0，`BUILD SUCCESSFUL in 1m 24s`；29 个套件、472 项测试，0 failure、0 error、1 项既有 Windows 非法文件名条件跳过。主代理独立解析 XML 并检查受保护路径无差异。
- 最终行为测试直接调用枚举、布局和文字 API；另以编译后调用指令检查绘制入口接线，避免只检查一个未被使用的样式常量。接线检查不是 native GL 运行验证。
- 独立设计核对及随后的独立代码质量/集成复核均通过（`a550487..447140e`），未发现需修正的问题。复查实际 overlay → HUD、管理/恢复 → 原详细绘制入口的调用路径，而不只检查样式常量；原有 GL 保护、普通绘制异常隔离与致命错误传播保持不变。
- 主代理最终干净构建：`clean test build` 退出 0，`BUILD SUCCESSFUL in 2m 20s`，10 个构建任务全部实际执行，包含 `test`、`jar`、`reobfJar`。重新解析最终 XML 为 29 个套件、472 项测试，0 failure、0 error、1 skipped。唯一跳过项为既有 `BackupRestorerTest.unsafeNameDuringOriginalAuthenticationFailsClosedAndPreservesTemporaryRecovery`，未禁用任何新 HUD 用例。

### 最终构建命令

```powershell
$env:JAVA_HOME=(Resolve-Path '.toolchains\jdk8\jdk8u504-b01').Path
$env:Path="$env:JAVA_HOME\bin;$env:Path"
.\gradlew.bat '-Djava.net.preferIPv4Stack=true' '-Dhttps.protocols=TLSv1.2' '-Dnet.minecraftforge.gradle.test_certs=false' '-Dorg.gradle.jvmargs=-Xmx3G -Dfile.encoding=UTF-8 -Dhttp.proxyHost=127.0.0.1 -Dhttp.proxyPort=9 -Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=9' --init-script .gradle/cached-forge-tools.init.gradle clean test build --offline --no-daemon --max-workers=1
```

沿用已有 JDK、Forge/JUnit 依赖和本机缓存补充脚本，没有更改依赖仓库或打包该脚本。Forge 配置时仍有已知元数据连接被拒绝警告；最终退出状态、构建结果和测试 XML 均成功，未把警告本身当作通过证据。

### 成品检查

- 成品：`build/libs/worldbackup-1.2.1.jar`，351727 字节。
- SHA-256：`0490841701BCF0218E5A490CA0FE53DB62ECF7ED7549741EAC6DFC5671891574`。
- 共 217 个 ZIP 条目、198 个 Java 8 class（major version 52）。17 个必需条目逐项检查存在，包括 HUD 专用模型/布局、样式枚举、原管理/恢复类和进度会话。
- `mcmod.info` 为 `worldbackup` / `1.2.1` / MC `1.12.2`；`WorldBackup.class` 版本常量一致。清单保留 `FMLAT: worldbackup_at.cfg`，AT 位于 `META-INF/`。
- 两种语言各 158 个键，键集合一致，无重复；包含三个新增设置的名称/说明、样式选项、紧凑格式，以及未删减的恢复确认和过小窗口提示。
- 条目和解压内容扫描未发现测试/基准类、工具链/缓存/本机构建补充脚本、邮箱、本机绝对路径或常见凭据标记。

### 安装件和范围保全

再次只读核对以下两处安装件，均仍为 `worldbackup-1.0.1.jar`、269821 字节，SHA-256 为 `9C21FA0BF98AC61EF8BCB82248183F5B055BC41FA6041EE23C449AE6840EB340`，与开发前一致：

- `E:\PCL\.minecraft\versions\RLCMJ V4.0 BETA3\mods`
- `E:\PCL\.minecraft\versions\Rlcraft-CEAddons v涛.2.1\mods`

相对 `a550487` 再次检查管理/恢复界面、加载控制器、存储、进度会话、协调器和快照控制器等受保护路径均无差异。本轮未启动客户端、打开已有世界或修改安装目录。原有未跟踪发布 JAR 保留，不纳入提交。

## 必须保持的边界

- 默认紧凑宽 180、高为字体高度加 13，标准字体时高 22；条高 2，字体不缩小，数字字段完整显示或整项省略。
- HUD 背景为 `0x60101820`；原管理/恢复面板仍为 `0xB0101820`，不缩减其文字、安全提示和详细进度。
- 零偏移维持四角原定位；X 正值向屏幕右、Y 正值向屏幕下。先应用偏移再限制整个面板不出屏，异常数值不得影响备份。
- 未知阶段不显示百分比；失败/取消不显示成功 100%；不改计时、F1/当前世界来源过滤、约 3 秒终态显示、备份结果消息。
- 不加入未选中的初始显示延迟、缩短终态停留、拖动编辑器、展开热键或极简模式。

## 真实客户端待验证

只能使用新建临时测试世界。检查紧凑/详细切换、四角正负偏移和贴边、不同 GUI 缩放、中英文长阶段与耗时可读性、较淡背景在明暗场景中的对比、F1 与终态隐藏，以及其他模组 HUD 的实际遮挡。管理/恢复界面应与 1.2.0 相同，恢复目标和安全提示不得减少。

纯布局/字体宽度函数测试和源码复核不等于真实客户端 GL、视觉或 FPS 通过。

## 本地交付记录

集成提交 `18feea6` 仅包含版本、README、计划和验证记录五个许可路径；提交后跟踪文件与暂存区干净，唯一未跟踪项仍为原有 1.0.1 发布 JAR。随后只补记计划完成状态与本交付说明，不再修改已验证源代码。保留当前目录的 `feat/compact-backup-hud` 分支，不合并、推送、打标签或安装。
