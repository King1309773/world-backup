# World Backup 1.7.0 HUD 与通知体验优化设计文档

- **日期**：2026-12-19
- **目标版本**：1.7.0（基于 `v1.6.0` / `6902d50` 基线）
- **适用范围**：Minecraft 1.12.2 Forge 单人世界客户端层（`progress`、`config`、`runtime`、`client`）

---

## 1. 背景与设计意图（Intent & Why）

在 1.6.0 引入区块级 Packfile CAS 去重存储与“无实质变动跳过自动备份”后，后台存储效率显著提升，但现有游戏内 HUD 与通知交互仍停留在 1.2.1 的早期形态，存在五项影响日常游玩体验的痛点：

1. **状态表达失真**：1.6.0 无变动跳过备份时，协调器仍调用 `OperationProgress.succeed()`，导致 HUD 显示绿色 `已完成 · 100% · 0.2 秒` 并停留 3 秒，与真正写入新备份混淆；同时运行期未区分**世界短暂冻结阶段**（服务端暂停保存/扫描/复制快照）与**后台归档阶段**（可正常游玩）。
2. **视觉粗糙与生硬跳变**：紧凑样式固定 `180px` 宽，短文案右侧留大片空白框；约 38% 透明黑底搭配无阴影文字在雪地、高空等高亮环境下对比度不足；面板出现/消失为瞬时硬切，进度条跳变。
3. **聊天栏重复刷屏**：HUD 已开启时，每次进入世界与定时备份仍在聊天栏输出两行（`开始备份…` 与 `备份成功…` / `已跳过…`），长时间游玩冲刷正常聊天记录。
4. **定位靠盲填像素**：为避让小地图、药水图标或第三方状态栏，玩家必须在配置页盲填 `-10000 ~ 10000` 的 `offsetX / offsetY` 整数，再回游戏触发备份试错。
5. **缺少极简档位与定时状态可见性**：HUD 仅有 `COMPACT` / `DETAILED` 两档；且玩家在游戏内无法查看距离下次定时备份还剩多久、上次备份何时完成。

本次升级旨在不触碰任何底层备份格式、CAS 存储与恢复安全事务的前提下，打造一套**状态诚实、视觉精致、平时零打扰、定位可视化**的 HUD 2.0 与通知体验。

---

## 2. 目标、非目标与反目标（Goals, Non-Goals & Anti-Goals）

### 2.1 目标（Goals）
1. 原生支持 `SKIPPED` 进度终态与 `ProgressStage.isWorldFrozen()` 阶段属性，精确区分世界冻结期、后台运行期与五种状态配色/停留时长。
2. 升级 HUD 视觉表现：`COMPACT` 自适应胶囊宽度、左侧 `2px` 状态色条 + 细微描边底衬 + 文字阴影、150ms 淡入 / 400ms 淡出透明度曲线、帧间平滑插值进度条。
3. 新增 `MINIMAL`（极简）HUD 样式：后台阶段仅显示 `68×6 px` 胶囊细条，仅在世界冻结阶段或失败/取消时自动展开为单行紧凑文字。
4. 新增聊天栏通知策略 `BackupChatNoticeMode`（默认 `HUD_SMART` 智能静默），开启 HUD 时自动备份免刷聊天栏，手动备份完成与所有错误/告警仍保留在聊天栏。
5. 在 Forge `Mod Options -> World Backup` 配置页内嵌 **「调整 HUD 位置…」** 按钮，打开 `GuiHudPositionEditor` 支持实时背景透视、鼠标拖拽、四角自动归算与磁吸、方向键微调、样式/状态实时预览及一键重置。
6. 在 `Esc` 暂停菜单（`GuiIngameMenu`）左下角低调展示只读的下次定时倒计时与本次会话上次备份摘要（零磁盘 I/O，可配置开关）。

### 2.2 非目标（Non-Goals）
- 不改动备份索引（格式 1/2/3）、`.wbpk` / `.wbsnap.gz` / `.zip` 读写、保留清理或恢复事务代码。
- 不改变备份管理界面（`GuiBackupManager`）列表加载面板与恢复确认界面（`GuiRestoreConfirm`）的 `ProgressRenderer.draw(...)` 三行详细面板布局。
- 不重写或替换 Forge 原生 `GuiConfig` 的 20+ 项配置列表控件。

### 2.3 反目标（Anti-Goals）
- **绝不引入跨层依赖污染**：`core` 与 `progress` 必须保持 100% 纯 Java（零 `net.minecraft.*` / `net.minecraftforge.*` 依赖），`runtime` 与 `storage` 绝不引用 `net.minecraft.client.*`，必须通过 `ArchitectureBoundaryTest`。
- **绝不在渲染帧或客户端 Tick 做磁盘 I/O 或配置路径解析**：`ClientEventHandler.onBackupProgressOverlay` 必须继续只调用 `ProgressRenderer.drawHud`，不调用 `ProgressRenderer.draw` 或 `ConfigSnapshot.capture`（遵守 `ClientEventHandlerTest` 字节码守卫）。
- **绝不在淡出末尾出现 1 帧闪烁**：妥善处理 Minecraft 1.12.2 `FontRenderer` 将 `alpha < 4` 视为不透明 `0xFF` 的经典缺陷。
- **绝不让自适应宽度随毫秒数字跳动抽搐**：避免 `0.9s -> 1.0s` 或 `9% -> 10%` 导致胶囊框每帧左右抖动。

---

## 3. 架构方案与选型（Approaches）

在讨论阶段评估了三种方案：

1. **方案 A（已选定）：原生状态扩展 + 纯排版/轻量动画分离 + 内嵌拖拽编辑器**
   - `progress` 层原生扩展 `ProgressStatus.SKIPPED` 与 `ProgressStage.isWorldFrozen()`；`BackupHudDisplayModel` 保持无状态纯函数（输出尺寸、文案、目标透明度、配色）；客户端渲染侧用轻量 `HudAnimationState` 做帧间进度与宽度平滑；`WorldBackupGuiFactory` 子类化 `GuiConfig` 注入顶部「调整 HUD 位置…」按钮跳转 `GuiHudPositionEditor`。
   - **优势**：无跨线程状态竞态，全部排版/算术/通知策略均可无头 JUnit 单元测试，与 Forge 原生配置体验无缝融合。
2. **方案 B（放弃）：仅 `client` 层旁路拦截翻译键推断 `SKIPPED` + 仅快捷键呼出拖拽页**
   - **放弃原因**：聊天线程与 `ProgressSnapshot` 存在时序竞态，易出现先闪一帧绿色“已完成”再变“已跳过”；且玩家未绑快捷键时无法发现位置编辑器。
3. **方案 C（放弃）：自绘全屏配置中心完全替代 Forge `GuiConfig`**
   - **放弃原因**：自行维护 20+ 项配置的控件、校验与长 Tooltip 成本高且易引入配置同步回归。

---

## 4. 详细设计（Detailed Design）

### 4.1 `progress` 包：原生 `SKIPPED` 终态与阶段冻结元数据

1. **`ProgressStatus`**：
   - 枚举值扩展为：`RUNNING, SUCCEEDED, SKIPPED, FAILED, CANCELLED`。
   - `OperationProgress` 新增 `public void skip() { finish(ProgressStatus.SKIPPED); }`。
   - `ProgressSnapshot.getPercent()`：
     - `status == SUCCEEDED` 返回 `100`。
     - `status == SKIPPED`、`FAILED`、`CANCELLED`（即 `status != RUNNING && status != SUCCEEDED`）一律返回 `-1`，确保未写入新备份的跳过状态绝不显示虚假的 `100%`。
2. **`ProgressStage.isWorldFrozen()`**：
   - 新增布尔方法 `public boolean isWorldFrozen()`：
     - 仅在服务端主线程等待一致性快照的阶段返回 `true`：`SAVE_WORLD`、`SCAN_FILES`、`STAGE_FILES`。
     - 其余所有阶段（`QUEUED`、`PREFLIGHT`、`RESUME_WORLD`、`HASH_FILES`、`ARCHIVE_WRITE`、`ARCHIVE_VERIFY`、`PUBLISH`、`CLEANUP` 及所有 `LOAD` / `RESTORE_*` 阶段）返回 `false`。

### 4.2 `config` 包：新增样式、聊天通知策略与暂停页状态开关

1. **`BackupProgressStyle`**：
   - 扩展为：`COMPACT, DETAILED, MINIMAL`（默认保持 `COMPACT`）。
   - 语言键：`worldbackup.style.minimal`（中：`极简` / 英：`Minimal`）。
2. **`BackupChatNoticeMode`（新枚举）**：
   - `HUD_SMART`（默认，中：`智能精简（HUD 开启时免刷屏）` / 英：`Smart (quiet when HUD is on)`）
   - `ALL`（中：`全部显示` / 英：`Show all`）
   - `ERRORS_ONLY`（中：`仅失败与告警` / 英：`Failures & warnings only`）
   - 语言键：`worldbackup.chat_notice.hud_smart`、`worldbackup.chat_notice.all`、`worldbackup.chat_notice.errors_only`。
3. **`WorldBackupConfig` & `ConfigSnapshot`**：
   - `WorldBackupConfig.chatNoticeMode = BackupChatNoticeMode.HUD_SMART`（`@Config.LangKey("worldbackup.config.chat_notice_mode")`）。
   - `WorldBackupConfig.showPauseMenuStatus = true`（`@Config.LangKey("worldbackup.config.show_pause_menu_status")`）。
   - `ConfigSnapshot` 同步捕获这两个字段（空值回退为 `HUD_SMART` 和 `true`）；`WorldBackupGuiFactory` 为 `BackupProgressStyle.MINIMAL` 与 `BackupChatNoticeMode` 提供本地化下拉/循环按钮显示名。

### 4.3 `runtime` 与聊天分流：零破坏传递 `BackupTrigger`

1. **`BackupCoordinator` 终态发布**：
   - 在正常备份 `finish(...)` 与同步退出 `onServerStopping(...)` 中：
     - 当 `!timedOut && failure == null && result != null`：
       - 若 `result.isSkipped()`：调用 `operation.skip()`；
       - 否则若 `result.isSuccess()`：调用 `operation.succeed()`；
       - 否则：调用 `operation.fail()`。
2. **触发源感知的通知接口（向后兼容既有测试桩）**：
   - `BackupCoordinator.Runtime` 新增默认方法：
     ```java
     default void backupMessage(BackupTrigger trigger, String key, Object... arguments) {
         message(key, arguments);
     }
     ```
   - `BackupCoordinator.ClientBridge` 新增默认方法：
     ```java
     default void sendBackupMessage(BackupTrigger trigger, String key, Object... arguments) {
         sendMessage(key, arguments);
     }
     ```
   - `BackupCoordinator` 在发送备份生命周期消息（`worldbackup.message.start`、`worldbackup.message.success`、`worldbackup.message.skipped_unchanged`、`worldbackup.message.failure`、`worldbackup.error.timeout`、`worldbackup.message.busy`）时调用 `runtime.backupMessage(trigger, key, ...)`。既有单测中的 `RecordingRuntime` 因默认方法委托到 `message(...)`，行为与断言 100% 保持兼容。
   - `MinecraftBackupRuntime` 转发至 `clientBridge.sendBackupMessage(...)`，最终进入客户端 `ClientMessages.sendBackup(BackupTrigger trigger, String key, Object... arguments)`。
3. **`ChatNoticePolicy`（纯函数策略类，位于 `client` 包，无 MC 类依赖，可独立单测）**：
   - 定义“常规进度消息集合”：`ROUTINE_KEYS = {"worldbackup.message.start", "worldbackup.message.success", "worldbackup.message.skipped_unchanged"}`。其余所有键（`failure`、`timeout`、`busy`、`disabled`、`exit_skipped_busy`、`restore_*`）均为“重要/告警消息”，在任何模式下**始终放行**。
   - 判定规则 `shouldSendToChat(BackupChatNoticeMode mode, boolean showHud, BackupTrigger trigger, String key)`：
     - 若 `key` 不属于 `ROUTINE_KEYS` -> 返回 `true`。
     - `ALL`（或 `mode == null` 时按 `HUD_SMART` 处理）：返回 `true`。
     - `ERRORS_ONLY`：返回 `false`。
     - `HUD_SMART`：
       - 若 `!showHud` -> 返回 `true`（HUD 关闭时自动回退为全部聊天提示，确保玩家不丢失反馈）。
       - 若 `trigger == BackupTrigger.MANUAL` -> `"worldbackup.message.start".equals(key)` 返回 `false`（按键瞬间 HUD 已弹出，省去多余的“开始备份…”刷屏），而完成结果（`success` / `skipped_unchanged`）返回 `true`（保留手动操作回执）。
       - 若 `trigger` 为自动触发（`WORLD_LOAD`、`SCHEDULED`、`EXIT`）-> 返回 `false`（常规开始/成功/跳过全部静默交给 HUD）。

### 4.4 `client` HUD 排版、配色、自适应宽度与动效

#### 4.4.1 状态配色与终态停留时长

| 状态 / 阶段 | 标识色（`ARGB`） | 说明 | 终态停留时长 (`retentionNanos`) |
| --- | --- | --- | --- |
| `RUNNING` + `stage.isWorldFrozen()` | `0xFFFFB85C`（柔和琥珀色） | 存档短暂冻结阶段（保存/扫描/复制快照） | 运行中常驻 |
| `RUNNING` + `!stage.isWorldFrozen()` | `0xFF74C9ED`（清爽青蓝色） | 后台运行阶段（预检/散列/写包/校验/发布/清理） | 运行中常驻 |
| `SUCCEEDED` | `0xFF77D98B`（翠绿色） | 已创建并校验新备份 | `3.0 s` |
| `SKIPPED` | `0xFF9AAEC4`（柔和灰蓝） | 无实质变动已跳过（文案不写 `100%`；设计师决策：进度条显示满轨柔和半透明灰蓝 `0x889AAEC4`，与失败的空轨直观区分） | `1.5 s` |
| `FAILED` | `0xFFFF8585`（珊瑚红） | 备份失败（进度条为空轨） | `4.0 s` |
| `CANCELLED` | `0xFFFFCF77`（暖黄色） | 已取消（进度条为空轨） | `3.0 s` |

- `ProgressDisplayModel.retentionNanos(ProgressStatus status)` 统一返回上述停留时长；`ProgressDisplayModel.showBackup(...)` 按 `snapshot.getStatus()` 动态读取该时长。

#### 4.4.2 冻结/后台阶段标签与文案

- 新增语言键：
  - `worldbackup.progress.status.skipped`：中 `无变动已跳过` / 英 `Skipped (unchanged)`
  - `worldbackup.progress.hud.tag.frozen`：中 `[暂停保存]` / 英 `[Saving]`
  - `worldbackup.progress.hud.tag.background`：中 `[后台]` / 英 `[BG]`
- 在游戏内 HUD（`BackupHudDisplayModel`）：
  - 当 `snapshot.getStatus() == RUNNING` 时，阶段名前置对应标签，例如：`[暂停保存] 复制快照文件 · 42% · 0.4 秒`、`[后台] 写入备份归档 · 64% · 1.2 秒`。
  - 当宽度受限时，严格保持百分比与秒数字段原子完整，仅裁剪标签+阶段文本。
  - 备份管理加载页与恢复确认页使用的 `ProgressDisplayModel.text(...)` **不加** `[后台]` / `[暂停保存]` 前缀（仅扩展 `SKIPPED` 状态文本支持）。

#### 4.4.3 三种 HUD 样式与防抖自适应胶囊宽度

1. **既有 7 参数 `BackupHudDisplayModel.layout(...)` 兼容保留**：
   - 作为无测量文本时的基准包围盒计算：`DETAILED` 首选 `232 × 50`（`fontHeight=9`），`COMPACT` 首选上限 `180 × (fontHeight + 13)`，`MINIMAL` 未展开首选 `68 × 6`。
2. **新增自适应排版方法 `BackupHudDisplayModel.adaptiveLayout(...)`（供 `ProgressRenderer.drawHud` 调用）**：
   - 面板左缘预留 `2px` 状态色条 + `5px` 左内边距（`contentLeft = 7`），右内边距 `5px`（总水平内边距 `12px`）。
   - **`COMPACT` 自适应胶囊宽度与防抖（Anti-Jitter）**：
     - 测量当前行渲染文本宽度 `textWidth`；为消除 `0.9 -> 1.0`、`9% -> 10%` 等数字变化引起的每帧 1～2px 抽动，将 `rawWidth = textWidth + 12 + 4` **向上对齐到 `8px` 步进网格**，并限制在 `[MIN_COMPACT_WIDTH = 96, MAX_COMPACT_WIDTH = 196]` 区间内；同时在 `HudAnimationState` 中对同一次操作同一阶段的显示宽度采用“只增不瞬缩、跨阶段平滑收敛”策略，彻底杜绝跳字抖动。
     - 面板先以基准角落锚点定位（右上/右下锚定右边缘，左上/左下锚定左边缘），再叠加 `offsetX / offsetY` 并钳制在屏幕 `[0, viewportWidth - width]` 内。
   - **`DETAILED` 样式**：保持三行布局（`232px` 基准宽，左侧加 `2px` 状态色条 + 文字阴影 + 淡入淡出）。
   - **`MINIMAL` 样式**：
     - 判断是否需展开：`boolean expanded = (status == RUNNING && stage.isWorldFrozen()) || status == FAILED || status == CANCELLED;`
     - **未展开时**（后台运行、`SUCCEEDED`、`SKIPPED`）：绘制 `68 × 6 px` 极简胶囊（左侧 `2px` 状态色条，内部 `60 × 2 px` 进度轨道与填充条，`textTop = -1` 不画文字）。
     - **展开时**：自动复用 `COMPACT` 单行自适应胶囊布局，清晰展示 `[暂停保存] …` 或 `失败 · …`。

#### 4.4.4 透明度曲线、进度平滑与 OpenGL 渲染细节

1. **纯函数透明度 `BackupHudDisplayModel.opacity(ProgressSnapshot snapshot, long nowNanos)`**：
   - **淡入**：依据 `elapsed = max(0, nowNanos - snapshot.getStartedNanos())`，前 `150 ms` 从 `0.20f` 线性过渡至 `1.0f`。
   - **淡出**：当 `snapshot.isTerminal()` 时，依据剩余停留时间 `remaining = retentionNanos(status) - (nowNanos - snapshot.getFinishedNanos())`，最后 `400 ms` 从 `1.0f` 线性衰减至 `0.0f`。
   - **MC 1.12.2 `FontRenderer` 低 Alpha 保护**：当合成后文字或色块的 `alpha < 8`（即 `opacity < 0.04f`）时直接跳过绘制，防止 `FontRenderer` 将 `0x00~0x03` 透明度强制改写为 `0xFF` 造成消失前闪亮一帧。
2. **帧间动画状态 `HudAnimationState`（仅客户端渲染线程持有单实例）**：
   - 记录 `lastOperationId`、`lastStage`、`lastFrameNanos`、`smoothedBarRatio`、`smoothedCompactWidth`。
   - 当 `operationId` 变化时重置动画；当 `stage` 变化且新阶段 `percent >= 0` 时，将 `smoothedBarRatio` 重置为当前 `percent / 100f`（防止上一阶段 `100%` 倒退回 `0%`）；同一阶段内按 `alpha = 1 - exp(-dtSeconds * 14.0)`（约 70ms 时间常数）平滑逼近目标进度比。
3. **视觉层次**：
   - 底板颜色由 `0x60101820` 微调为 `0x78101820`（约 47% 不透明度，兼顾通透与雪地对比度），外加 `1px` 极淡内描边 `0x22FFFFFF` 与左侧 `2px` 全高状态色条。
   - HUD 文字改用 `font.drawStringWithShadow(...)` 绘制，大幅提升浅色天空/雪地背景下的可读性；备份管理与恢复确认界面的 `ProgressRenderer.draw(...)` 保持原有行为不变。

### 4.5 可视化拖拽定位编辑器（`GuiHudPositionEditor` + `HudPositionMath`）

1. **入口（`WorldBackupGuiFactory`）**：
   - `WorldBackupGuiFactory.createConfigGui` 返回自定义的 `WorldBackupGuiConfig extends GuiConfig`。
   - 在 `initGui()` 顶部右侧（`x = width - btnWidth - 8, y = 6, height = 20`）添加按钮 `gui.worldbackup.hud_editor.open`（`调整 HUD 位置…` / `Adjust HUD Position...`）；若窗口较窄导致居中标题与按钮间距不足，自动将标题左移避让。
   - 点击按钮时：先调用 `this.entryList.saveConfigElements()` 与 `ConfigManager.sync(...)` 保存玩家在列表里刚修改的未提交项，再打开 `new GuiHudPositionEditor(this.parentScreen)`。
   - 从 `GuiHudPositionEditor` 点击「保存并返回」或「取消」返回时，重新通过 `WorldBackupGuiFactory` 构建刷新的 `WorldBackupGuiConfig(grandParentScreen)`，确保列表中的 `position / offsetX / offsetY / style` 显示值与刚拖拽的结果实时一致。
2. **纯算术锚点归算器 `HudPositionMath`（纯 Java，100% 单测覆盖）**：
   - **拖拽坐标 -> 最近角落锚点 + 偏移量**：
     - 输入：视口 `(viewportW, viewportH)`、面板当前左上角 `(dragLeft, dragTop)`、面板尺寸 `(panelW, panelH)`、参考样式锚点尺寸 `(refW, refH)`、是否启用磁吸 `snap`。
     - 先将 `(dragLeft, dragTop)` 钳制在 `[0, max(0, viewportW - panelW)] × [0, max(0, viewportH - panelH)]`。
     - 取面板中心 `(cx, cy)` 与视口中心 `(viewportW / 2.0, viewportH / 2.0)` 比较，自动选定最近象限：`TOP_LEFT`、`TOP_RIGHT`、`BOTTOM_LEFT`、`BOTTOM_RIGHT`。
     - 计算该象限零偏移基准框 `anchor = ProgressDisplayModel.layout(viewportW, viewportH, panelW, panelH, corner)`，得出 `offsetX = dragLeft - anchor.getLeft()`、`offsetY = dragTop - anchor.getTop()`。
     - **磁吸对齐**：当 `snap == true`（未按住 `Shift`/`Alt` 自由拖拽）且 `|offsetX| <= 6` 时吸附 `offsetX = 0`；`|offsetY| <= 6` 时吸附 `offsetY = 0`（方便一键贴回标准 8px 角落边距）。
3. **`GuiHudPositionEditor` 交互**：
   - **背景**：若当前已加载世界（`mc.world != null`），仅绘制极淡遮罩 `0x30000000`，让玩家直接透视看到游戏内血条、快捷栏、小地图和药水图标；若从主菜单打开，绘制标准暗色网格背景；四角绘制低调的 `8px` 默认锚点十字准星虚线框。
   - **拖拽与键盘微调**：
     - 鼠标左键按住示例 HUD（或点击屏幕任意非按钮区域拖动 HUD）实时更新 `(position, offsetX, offsetY)`；按住 `Alt` 拖拽可临时关闭 6px 角落磁吸。
     - 键盘方向键：每次移动 `1px`；`Shift + 方向键`：每次移动 `10px`。
   - **浮动控制条**（默认居中偏下，若示例 HUD 被拖入控制条区域则自动翻转到屏幕上半部避让）：
     - `[样式：紧凑 / 详细 / 极简]`：实时切换 `workingStyle`
     - `[预览：后台运行 / 暂停保存 / 已完成 / 无变动跳过 / 失败]`：实时切换示例 `ProgressSnapshot`
     - `[重置位置]`：恢复 `TOP_LEFT` + `(0, 0)`
     - `[保存并返回]`：写回 `WorldBackupConfig`（`backupProgressPosition`、`backupProgressOffsetX`、`backupProgressOffsetY`、`backupProgressStyle`）并调用 `ConfigManager.sync(WorldBackup.MOD_ID, Config.Type.INSTANCE)`
     - `[取消]`（或按 `Esc`）：放弃本次拖拽修改，返回配置页

### 4.6 `Esc` 暂停菜单状态栏（`GuiIngameMenu` + `PauseMenuStatusFormatter`）

1. **只读数据源（零磁盘 I/O）**：
   - `ClientEventHandler.BackupTimer` / `AutomaticBackupTickPolicy` 增加只读查询方法 `long remainingScheduledNanos(Object server, boolean scheduledEnabled)`（未武装或关闭时返回 `-1L`）。
   - 上次备份状态直接复用 `coordinator.getBackupProgress(server)`（已有 `WeakReference` 绑定当前 `IntegratedServer`，不会跨存档串数据，也不访问文件系统）。
2. **`PauseMenuStatusFormatter`（纯函数格式化器，100% 单测覆盖）**：
   - 输入：`boolean scheduledEnabled`、`long remainingNanos`、`ProgressSnapshot lastSnapshot`、`long nowNanos`、`Translator translator`。
   - 定时段：
     - 开启且 `remainingNanos >= 0`：`下次定时 MM:SS（已暂停）`（向上取整到秒，如 `14:25`）
     - 未开启：`定时备份已关闭`
   - 上次备份段：
     - `lastSnapshot == null`：`本次会话尚未备份`
     - `!lastSnapshot.isTerminal()`：`当前正在备份…`
     - `lastSnapshot.isTerminal()`：计算 `ageSeconds = max(0, (nowNanos - lastSnapshot.getFinishedNanos()) / 1_000_000_000L)`：
       - `< 60s`：`刚刚`（`<1 分钟前`）
       - `< 3600s`：`X 分钟前`
       - `>= 3600s`：`X 小时前`
       - 拼接状态名：`上次：6 分钟前（已完成）` / `上次：刚刚（无变动已跳过）`
   - 完整行示例：`世界备份 · 下次定时 14:25（已暂停） · 上次：6 分钟前（已完成）`。
3. **渲染挂载**：
   - 在 `ClientEventHandler` 新增 `@SubscribeEvent public void onPauseMenuDraw(GuiScreenEvent.DrawScreenEvent.Post event)`：
     - 仅当 `event.getGui() instanceof GuiIngameMenu`、`WorldBackupConfig.enabled`、`WorldBackupConfig.showPauseMenuStatus`、`mc.world != null`、`server != null` 时绘制。
     - 坐标：左下角 `x = 8, y = screen.height - font.FONT_HEIGHT - 6`，使用 `ProgressDisplayModel.fitText(..., screen.width - 16, font::getStringWidth)` 防超宽裁切，`font.drawStringWithShadow(..., 0xFFB8C2CC)` 绘制。

---

## 5. 留给实现者的工程自由度（Left to the Builder）

- `HudAnimationState` 的内部字段组织与帧时间差异常保护（如 `dt <= 0` 或 `dt > 0.5s` 时直接吸附目标值）。
- `GuiHudPositionEditor` 控制条按钮的具体像素排布、锚点辅助线长度与提示文案排版细节。
- 新增中英文语言键（`en_us.lang` / `zh_cn.lang`）的精确英文措辞（需保证占位符数量与键集合 100% 对称）。
- 既有单元测试（如 `ProgressDisplayModelTest` 中硬编码了旧 3 秒固定停留时长或旧枚举元素个数的断言）随新规格的同步更新与新增测试套件拆分。

---

## 6. 验证标准（Verification Criteria）

1. **架构与字节码守卫**：`ArchitectureBoundaryTest` 与 `ClientEventHandlerTest.overlayRoutesOnlyToHudEntryWithoutCapturingFilesystemConfiguration` 全部通过。
2. **全量离线构建与单测**：JDK 8 执行 `clean test build --offline` 零失败通过；覆盖：
   - `ProgressStatus.SKIPPED` 百分比为 `-1`、`OperationProgress.skip()` 终态冻结与 `BackupCoordinator` 跳过路径发布；
   - `ProgressStage.isWorldFrozen()` 精确分类；
   - `ChatNoticePolicy` 在 `HUD_SMART / ALL / ERRORS_ONLY` × `HUD 开/关` × `自动/手动触发` × `常规/错误消息` 全矩阵；
   - `BackupHudDisplayModel` 三种样式（`COMPACT` 防抖胶囊宽、`DETAILED`、`MINIMAL` 自动展开）、各状态停留时长（`3.0s / 1.5s / 4.0s`）与淡入淡出透明度曲线（含低 Alpha 阈值保护）；
   - `HudPositionMath` 四象限归算、磁吸与极端小视口边界钳制；
   - `PauseMenuStatusFormatter` 各种倒计时与历史状态组合；
   - 中英文 `.lang` 键值对称性与占位符一致性。
3. **独立临时 Forge 1.12.2 实例实机冒烟验证**：验证三种 HUD 样式渲染无 OpenGL 状态污染、无变动跳过灰蓝提示、`GuiConfig` 跳转 `GuiHudPositionEditor` 拖拽保存闭环及 `Esc` 暂停菜单左下角状态渲染。
