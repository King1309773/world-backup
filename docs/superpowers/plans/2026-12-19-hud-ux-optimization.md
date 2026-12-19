# World Backup 1.7.0 — HUD & Notification UX Optimization Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Upgrade World Backup's in-game HUD and notification UX with native `SKIPPED` status, freeze-vs-background stage distinction, adaptive anti-jitter capsule layout with fade/bar smoothing, `MINIMAL` style, smart chat de-duplication, an embedded drag-and-drop HUD position editor, and a read-only `Esc` pause-menu timer/status summary.

**Architecture:** Extend `progress` (pure Java) with `ProgressStatus.SKIPPED` and `ProgressStage.isWorldFrozen()`, add `BackupProgressStyle.MINIMAL`, `BackupChatNoticeMode`, and `showPauseMenuStatus` in `config`, and route trigger-aware completion/chat events from `BackupCoordinator` without breaking existing `Runtime` mocks. Keep all layout, opacity, chat-filtering, anchor-math, and pause-status formatting in pure headless classes under `client` (`BackupHudDisplayModel`, `ChatNoticePolicy`, `HudAnimationState`, `HudPositionMath`, `PauseMenuStatusFormatter`), leaving `ProgressRenderer`, `GuiHudPositionEditor`, `WorldBackupGuiFactory`, and `ClientEventHandler` as thin LWJGL/Forge bindings.

**Tech Stack:** Java 8, Minecraft 1.12.2, Minecraft Forge 14.23.5.2860, LWJGL 2, JUnit 4.13.2, ASM 5 (`ArchitectureBoundaryTest` & `ClientEventHandlerTest`).

**Spec:** `docs/superpowers/specs/2026-12-19-hud-ux-optimization-design.md`

## Global Constraints

- Java 8 source and target bytecode (`major == 52`); offline Gradle execution uses JDK 8 with `offline-cache.init.gradle` and `--offline --no-daemon --max-workers=1`.
- Package dependency DAG enforced by `ArchitectureBoundaryTest`: `core` -> `∅`, `progress` -> `∅` (both strictly free of `net.minecraft.*` and `net.minecraftforge.*`), `config` -> `{core}`, `storage` -> `{core, progress, config}`, `runtime` -> `{core, progress, config, storage}` (both free of `net.minecraft.client.*`), `client` -> `{core, progress, config, storage, runtime}`.
- Bytecode guard in `ClientEventHandlerTest`: `ClientEventHandler.onBackupProgressOverlay` must invoke `ProgressRenderer.drawHud`, and must never invoke `ProgressRenderer.draw` or `ConfigSnapshot.capture`.
- Symmetric localization: `en_us.lang` and `zh_cn.lang` must contain identical key sets and matching `%s` / `%d` placeholder counts.
- Never touch real modpack directories (such as `RLCMJ V4.0 BETA3`); any real-client smoke verification runs in an isolated temporary directory and cleans up afterward.

## Review Focus

1. **`System.nanoTime()` signed 64-bit wraparound**: `BackupHudDisplayModel.opacity(...)`, `ProgressDisplayModel.showBackup(...)` (per-status retentions `1.5 s` / `3.0 s` / `4.0 s`), and `PauseMenuStatusFormatter.format(...)` must compute durations solely via signed subtraction (`nowNanos - referenceNanos`), never `nowNanos < referenceNanos` — pinned in Task 3 (`BackupHudDisplayModelTest`) and Task 5 (`PauseMenuStatusFormatterTest`).
2. **MC 1.12.2 `FontRenderer` low-alpha flash (`(color & 0xFC000000) == 0` coerced to opaque `0xFF`)**: During the last frames of the `400 ms` fade-out, any scaled ARGB alpha `< 8` (`opacity < 0.04f`) must suppress HUD drawing completely (`BackupHudDisplayModel.isRenderableOpacity(float)`), preventing a 1-frame full-bright flash — pinned in Task 3 (`BackupHudDisplayModelTest`).
3. **Stage-transition backward bar slide & digit-tick width jitter**: Changing from a finished stage (`100%`, long label) to the next stage (`0%`, short label) must immediately snap `HudAnimationState`'s bar ratio to the new stage's target instead of animating backward, while within the same `(operationId, stage)` the compact capsule width is quantized to `8 px` steps in `[96, 196]` and held monotonically non-decreasing so `9.9 s -> 10.0 s` never twitches — pinned in Task 3 (`HudAnimationStateTest`).
4. **Right-anchored (`TOP_RIGHT` / `BOTTOM_RIGHT`) adaptive width vs editor drag offset consistency**: Both `BackupHudDisplayModel.adaptiveLayout(...)` and `HudPositionMath.resolve(...)` must compute the 0-offset corner anchor using the panel's actual outer dimensions `(panelWidth, panelHeight)`, so `offsetX = 0` on `TOP_RIGHT` always pins the panel's right edge at `viewportWidth - 8` across width changes — pinned in Task 3 (`BackupHudDisplayModelTest`) and Task 4 (`HudPositionMathTest`).
5. **Pending `GuiConfig` edits & stale config list around `GuiHudPositionEditor`**: Clicking `调整 HUD 位置…` in `WorldBackupGuiConfig` must flush `entryList.saveConfigElements()` + `ConfigManager.sync(...)` first, and closing `GuiHudPositionEditor` (save or cancel) must open a freshly built `GuiConfig` from `WorldBackupGuiFactory.createConfigGui(grandParent)` so updated `position / offsetX / offsetY / style` values appear immediately — pinned in Task 4 (`WorldBackupGuiFactoryTest`).

---

### Task 1: Branch Setup, Native `SKIPPED` Progress Model, Config Types, and Bilingual Lang Keys

**Files:**
- Modify: `src/main/java/com/rlcmj/worldbackup/progress/ProgressStatus.java`
- Modify: `src/main/java/com/rlcmj/worldbackup/progress/OperationProgress.java`
- Modify: `src/main/java/com/rlcmj/worldbackup/progress/ProgressSnapshot.java`
- Modify: `src/main/java/com/rlcmj/worldbackup/progress/ProgressStage.java`
- Modify: `src/main/java/com/rlcmj/worldbackup/config/BackupProgressStyle.java`
- Create: `src/main/java/com/rlcmj/worldbackup/config/BackupChatNoticeMode.java`
- Modify: `src/main/java/com/rlcmj/worldbackup/config/WorldBackupConfig.java`
- Modify: `src/main/java/com/rlcmj/worldbackup/config/ConfigSnapshot.java`
- Modify: `src/main/resources/assets/worldbackup/lang/en_us.lang`
- Modify: `src/main/resources/assets/worldbackup/lang/zh_cn.lang`
- Test: `src/test/java/com/rlcmj/worldbackup/progress/OperationProgressTest.java`
- Test: `src/test/java/com/rlcmj/worldbackup/config/ConfigSnapshotTest.java`

**Interfaces:**
- Produces:
  - `ProgressStatus.SKIPPED`
  - `OperationProgress.skip(): void`
  - `ProgressStage.isWorldFrozen(): boolean` (`true` iff `this == SAVE_WORLD || this == SCAN_FILES || this == STAGE_FILES`)
  - `BackupProgressStyle.MINIMAL`
  - `enum BackupChatNoticeMode { HUD_SMART, ALL, ERRORS_ONLY }`
  - `WorldBackupConfig.chatNoticeMode` (`BackupChatNoticeMode.HUD_SMART`), `WorldBackupConfig.showPauseMenuStatus` (`true`)
  - `ConfigSnapshot.getChatNoticeMode(): BackupChatNoticeMode`, `ConfigSnapshot.isShowPauseMenuStatus(): boolean`
  - Bilingual lang keys for `SKIPPED`, `[暂停保存]`/`[后台]`, `MINIMAL`, `BackupChatNoticeMode`, `GuiHudPositionEditor`, and `Esc` pause status.

- [ ] **Step 1: Create feature branch and commit spec & plan**

Run in `e:\PCL\.minecraft\versions\world-backup-dev\world-backup`:
```powershell
git checkout -b feat/1.7.0-hud-ux-optimization
git add docs/superpowers/specs/2026-12-19-hud-ux-optimization-design.md docs/superpowers/plans/2026-12-19-hud-ux-optimization.md
git commit -m "docs: add 1.7.0 HUD and notification UX optimization spec and plan"
```

- [ ] **Step 2: Write failing tests in `OperationProgressTest` and `ConfigSnapshotTest`**

Add to `OperationProgressTest.java`:
- `skipFreezesTerminalSnapshotWithoutExposingOneHundredPercent()`: `progress.begin(ProgressStage.SCAN_FILES, ProgressUnit.FILES, 10)` -> `step.complete()` -> `progress.skip()` -> asserts `status == ProgressStatus.SKIPPED`, `isTerminal() == true`, `getPercent() == -1`, subsequent `succeed()/fail()/cancel()/begin()` are no-ops.
- `worldFrozenFlagMarksOnlyServerPausedSnapshotStages()`: asserts `isWorldFrozen()` is `true` for `SAVE_WORLD`, `SCAN_FILES`, `STAGE_FILES` and `false` for every other `ProgressStage`.

Add to `ConfigSnapshotTest.java`:
- Update `restoreDefaults()` and `capturesExactDefaults()` for `chatNoticeMode = BackupChatNoticeMode.HUD_SMART` and `showPauseMenuStatus = true`.
- `nullChatNoticeModeFallsBackToHudSmartAndCapturesPauseMenuToggle()`: sets `WorldBackupConfig.chatNoticeMode = null`, `WorldBackupConfig.showPauseMenuStatus = false`, captures `ConfigSnapshot`, asserts `BackupChatNoticeMode.HUD_SMART` and `false`.

- [ ] **Step 3: Run targeted tests to verify they fail**

Run offline Gradle `--tests com.rlcmj.worldbackup.progress.OperationProgressTest --tests com.rlcmj.worldbackup.config.ConfigSnapshotTest`.
Expected: FAIL (compile error on missing symbols `SKIPPED`, `skip`, `isWorldFrozen`, `BackupChatNoticeMode`, `showPauseMenuStatus`).

- [ ] **Step 4: Implement `progress`, `config`, and symmetric `.lang` updates**

1. Add `SKIPPED` to `ProgressStatus`, `public void skip() { finish(ProgressStatus.SKIPPED); }` to `OperationProgress`, and keep `ProgressSnapshot.getPercent()` returning `100` only for `SUCCEEDED` and `-1` for all other terminal statuses (`SKIPPED`, `FAILED`, `CANCELLED`).
2. Add `public boolean isWorldFrozen()` on `ProgressStage` (`SAVE_WORLD`, `SCAN_FILES`, `STAGE_FILES` -> `true`, all others -> `false`).
3. Add `MINIMAL` to `BackupProgressStyle`; create `BackupChatNoticeMode` (`HUD_SMART`, `ALL`, `ERRORS_ONLY`); add `@Config.LangKey("worldbackup.config.chat_notice_mode") public static BackupChatNoticeMode chatNoticeMode = BackupChatNoticeMode.HUD_SMART;` and `@Config.LangKey("worldbackup.config.show_pause_menu_status") public static boolean showPauseMenuStatus = true;` to `WorldBackupConfig`; capture both in `ConfigSnapshot` (`chatNoticeMode == null ? BackupChatNoticeMode.HUD_SMART : chatNoticeMode`).
4. Add symmetric keys to both `en_us.lang` and `zh_cn.lang`:
   - `worldbackup.progress.status.skipped` (`Skipped (unchanged)` / `无变动已跳过`)
   - `worldbackup.progress.hud.tag.frozen` (`[Saving]` / `[暂停保存]`)
   - `worldbackup.progress.hud.tag.background` (`[BG]` / `[后台]`)
   - `worldbackup.style.minimal` (`Minimal` / `极简`)
   - `worldbackup.config.chat_notice_mode` & `.tooltip`
   - `worldbackup.chat_notice.hud_smart`, `worldbackup.chat_notice.all`, `worldbackup.chat_notice.errors_only`
   - `worldbackup.config.show_pause_menu_status` & `.tooltip`
   - `gui.worldbackup.hud_editor.open`, `gui.worldbackup.hud_editor.title`, `gui.worldbackup.hud_editor.hint`, `gui.worldbackup.hud_editor.style`, `gui.worldbackup.hud_editor.preview`, `gui.worldbackup.hud_editor.reset`, `gui.worldbackup.hud_editor.save`, `gui.worldbackup.hud_editor.preview.background`, `gui.worldbackup.hud_editor.preview.frozen`, `gui.worldbackup.hud_editor.preview.succeeded`, `gui.worldbackup.hud_editor.preview.skipped`, `gui.worldbackup.hud_editor.preview.failed`
   - `gui.worldbackup.pause_status.line` (`World Backup · %s · %s` / `世界备份 · %s · %s`), `gui.worldbackup.pause_status.next_paused` (`Next in %s (paused)` / `下次定时 %s（已暂停）`), `gui.worldbackup.pause_status.scheduled_off` (`Scheduled off` / `定时备份已关闭`), `gui.worldbackup.pause_status.last_none` (`No backup this session` / `本次会话尚未备份`), `gui.worldbackup.pause_status.last_running` (`Backup running…` / `当前正在备份…`), `gui.worldbackup.pause_status.last_entry` (`Last: %s (%s)` / `上次：%s（%s）`), `gui.worldbackup.pause_status.age_just_now` (`just now` / `刚刚`), `gui.worldbackup.pause_status.age_minutes` (`%s min ago` / `%s 分钟前`), `gui.worldbackup.pause_status.age_hours` (`%s h ago` / `%s 小时前`).

- [ ] **Step 5: Run tests to verify they pass**

Run offline Gradle `--tests com.rlcmj.worldbackup.progress.OperationProgressTest --tests com.rlcmj.worldbackup.config.ConfigSnapshotTest`.
Expected: PASS.

- [ ] **Step 6: Commit**

```powershell
git add src/main/java/com/rlcmj/worldbackup/progress src/main/java/com/rlcmj/worldbackup/config src/main/resources/assets/worldbackup/lang src/test/java/com/rlcmj/worldbackup/progress/OperationProgressTest.java src/test/java/com/rlcmj/worldbackup/config/ConfigSnapshotTest.java
git commit -m "feat(progress,config): add SKIPPED status, stage freeze flag, MINIMAL style, and chat notice config"
```

---

### Task 2: Runtime `SKIPPED` Publication & Trigger-Aware `ChatNoticePolicy` Routing

**Files:**
- Modify: `src/main/java/com/rlcmj/worldbackup/runtime/BackupCoordinator.java`
- Modify: `src/main/java/com/rlcmj/worldbackup/runtime/MinecraftBackupRuntime.java`
- Modify: `src/main/java/com/rlcmj/worldbackup/WorldBackup.java`
- Create: `src/main/java/com/rlcmj/worldbackup/client/ChatNoticePolicy.java`
- Modify: `src/main/java/com/rlcmj/worldbackup/client/ClientMessages.java`
- Test: `src/test/java/com/rlcmj/worldbackup/runtime/BackupProgressTest.java`
- Create: `src/test/java/com/rlcmj/worldbackup/client/ChatNoticePolicyTest.java`

**Interfaces:**
- Consumes: `ProgressStatus.SKIPPED`, `OperationProgress.skip()`, `BackupChatNoticeMode`, `WorldBackupConfig.chatNoticeMode`, `WorldBackupConfig.showBackupProgress`.
- Produces:
  - `BackupCoordinator.Runtime.backupMessage(BackupTrigger trigger, String key, Object... arguments)` (default delegates to `message(key, arguments)`)
  - `BackupCoordinator.ClientBridge.sendBackupMessage(BackupTrigger trigger, String key, Object... arguments)` (default delegates to `sendMessage(key, arguments)`)
  - `ChatNoticePolicy.shouldSendToChat(BackupChatNoticeMode mode, boolean showHud, BackupTrigger trigger, String key): boolean`
  - `ClientMessages.sendBackup(BackupTrigger trigger, String key, Object... arguments): void`

- [ ] **Step 1: Write failing tests in `BackupProgressTest` and `ChatNoticePolicyTest`**

1. In `BackupProgressTest.java`:
   - `skippedAutomaticAndExitBackupsPublishSkippedTerminalStatus()`: configure `RecordingRuntime` to return `BackupResult.skipped("v1", 5L)` for a `SCHEDULED` request and then an `EXIT` `onServerStopping`; assert `coordinator.getBackupProgress(server).getStatus() == ProgressStatus.SKIPPED` and `getPercent() == -1` in both cases, and that `backupMessage` received `BackupTrigger.SCHEDULED` and `BackupTrigger.EXIT`.
2. Create `ChatNoticePolicyTest.java`:
   - Exhaustively test `ChatNoticePolicy.shouldSendToChat(mode, showHud, trigger, key)`:
     - Non-routine keys (`worldbackup.message.failure`, `worldbackup.error.timeout`, `worldbackup.message.busy`, `worldbackup.message.disabled`, `worldbackup.message.exit_skipped_busy`, `worldbackup.message.restore_failure`) -> always `true` across all modes, HUD states, and triggers.
     - `ALL` -> always `true` for routine keys (`start`, `success`, `skipped_unchanged`).
     - `ERRORS_ONLY` -> always `false` for routine keys across all triggers and HUD states.
     - `HUD_SMART` (and `null` mode fallback):
       - `showHud == false` -> `true` for all routine keys and triggers.
       - `showHud == true` + automatic triggers (`WORLD_LOAD`, `SCHEDULED`, `EXIT`) -> `false` for `start`, `success`, `skipped_unchanged`.
       - `showHud == true` + `MANUAL` -> `false` for `start`, `true` for `success` and `skipped_unchanged`.

- [ ] **Step 2: Run targeted tests to verify they fail**

Run offline Gradle `--tests com.rlcmj.worldbackup.runtime.BackupProgressTest --tests com.rlcmj.worldbackup.client.ChatNoticePolicyTest`.
Expected: FAIL.

- [ ] **Step 3: Implement coordinator `skip()` publication and chat notice routing**

1. In `BackupCoordinator.onServerStopping(...)` (around line 307) and `finish(...)` (around line 638): when `failure == null` (and `!timedOut`) and `result != null`, check `result.isSkipped()` first -> `operation.skip()`, else if `result.isSuccess()` -> `operation.succeed()`, else `operation.fail()`.
2. Add default `backupMessage` on `BackupCoordinator.Runtime` and default `sendBackupMessage` on `BackupCoordinator.ClientBridge`; update trigger-scoped `runtime.message(...)` calls in `request(...)`, `onServerStopping(...)`, `finish(...)`, `deferCleanupAndRelease(...)`, and `retryDeferredCleanup(...)` to call `runtime.backupMessage(trigger, ...)`.
3. Forward `MinecraftBackupRuntime.backupMessage` -> `clientBridge.sendBackupMessage`, and `WorldBackup.clientBridge().sendBackupMessage` -> `ClientMessages.sendBackup`.
4. Implement pure `ChatNoticePolicy` and gate `ClientMessages.sendBackup` with `ChatNoticePolicy.shouldSendToChat(WorldBackupConfig.chatNoticeMode, WorldBackupConfig.showBackupProgress, trigger, key)`.

- [ ] **Step 4: Run runtime and policy tests to verify they pass**

Run offline Gradle `--tests com.rlcmj.worldbackup.runtime.* --tests com.rlcmj.worldbackup.client.ChatNoticePolicyTest`.
Expected: PASS (all existing `BackupCoordinatorTest` and `BackupCoordinatorPreflightTest` assertions remain green).

- [ ] **Step 5: Commit**

```powershell
git add src/main/java/com/rlcmj/worldbackup/runtime src/main/java/com/rlcmj/worldbackup/WorldBackup.java src/main/java/com/rlcmj/worldbackup/client/ChatNoticePolicy.java src/main/java/com/rlcmj/worldbackup/client/ClientMessages.java src/test/java/com/rlcmj/worldbackup/runtime/BackupProgressTest.java src/test/java/com/rlcmj/worldbackup/client/ChatNoticePolicyTest.java
git commit -m "feat(runtime,client): publish SKIPPED progress status and filter routine chat notices via ChatNoticePolicy"
```

---

### Task 3: HUD 2.0 Display Models, Adaptive Anti-Jitter Layout, `MINIMAL` Style, Opacity, Animation, and Renderer

**Files:**
- Modify: `src/main/java/com/rlcmj/worldbackup/client/ProgressDisplayModel.java`
- Modify: `src/main/java/com/rlcmj/worldbackup/client/BackupHudDisplayModel.java`
- Create: `src/main/java/com/rlcmj/worldbackup/client/HudAnimationState.java`
- Modify: `src/main/java/com/rlcmj/worldbackup/client/ProgressRenderer.java`
- Modify: `src/test/java/com/rlcmj/worldbackup/client/ProgressDisplayModelTest.java`
- Modify: `src/test/java/com/rlcmj/worldbackup/client/BackupHudDisplayModelTest.java`
- Create: `src/test/java/com/rlcmj/worldbackup/client/HudAnimationStateTest.java`

**Interfaces:**
- Consumes: `ProgressStatus.SKIPPED`, `ProgressStage.isWorldFrozen()`, `BackupProgressStyle.MINIMAL`.
- Produces:
  - `ProgressDisplayModel.retentionNanos(ProgressStatus status): long` (`SKIPPED -> 1_500_000_000L`, `FAILED -> 4_000_000_000L`, others -> `3_000_000_000L`)
  - `BackupHudDisplayModel.MIN_COMPACT_WIDTH = 96`, `MAX_COMPACT_WIDTH = 196`, `MINIMAL_WIDTH = 68`, `MINIMAL_HEIGHT = 6`, `STRIPE_WIDTH = 2`
  - `BackupHudDisplayModel.isMinimalExpanded(ProgressSnapshot snapshot): boolean`
  - `BackupHudDisplayModel.quantizeCompactWidth(int measuredTextWidth): int` (8px grid step in `[96, 196]`)
  - `BackupHudDisplayModel.adaptiveLayout(int viewportWidth, int viewportHeight, int fontHeight, BackupProgressStyle style, BackupProgressPosition position, int offsetX, int offsetY, int compactWidth, boolean minimalExpanded): BackupHudDisplayModel.Layout`
  - `BackupHudDisplayModel.opacity(ProgressSnapshot snapshot, long nowNanos): float` (150ms fade-in from `0.20f`, 400ms fade-out to `0.0f`)
  - `BackupHudDisplayModel.isRenderableOpacity(float opacity): boolean` (`true` iff scaled alpha `>= 8`)
  - `BackupHudDisplayModel.scaleArgb(int argb, float opacity): int`
  - `BackupHudDisplayModel.accentColor(ProgressSnapshot snapshot): int` & `barColor(ProgressSnapshot snapshot): int` (`0x889AAEC4` for `SKIPPED`)
  - `HudAnimationState.step(ProgressSnapshot snapshot, int targetCompactWidth, long nowNanos): HudAnimationState.Frame` (`getSmoothedRatio()`, `getCompactWidth()`)

- [ ] **Step 1: Write failing tests in `ProgressDisplayModelTest`, `BackupHudDisplayModelTest`, and `HudAnimationStateTest`**

1. In `ProgressDisplayModelTest.java`:
   - Update `terminalHudExpiresAtExactlyThreeSecondsForEveryOutcome` (rename or expand) to verify per-status retention boundaries (`1.5s` for `SKIPPED`, `4.0s` for `FAILED`, `3.0s` for `SUCCEEDED`/`CANCELLED`) including `System.nanoTime()` signed wraparound across `Long.MAX_VALUE`.
   - Verify `ProgressDisplayModel.bar(skippedSnapshot, 100, now)` returns full track width `100` while `skippedSnapshot.getPercent() == -1` and `ProgressDisplayModel.text(skippedSnapshot, ...)` contains no `100%`.
2. In `BackupHudDisplayModelTest.java`:
   - Update running `compactLine` expectation to include `[BG]` / `[Saving]` (`[后台]` / `[暂停保存]`) prefix when running, and verify `SKIPPED` terminal line omits `100%` while keeping elapsed time.
   - Verify `accentColor`: `SAVE_WORLD/SCAN_FILES/STAGE_FILES` running -> `0xFFFFB85C`, other running -> `0xFF74C9ED`, `SUCCEEDED` -> `0xFF77D98B`, `SKIPPED` -> `0xFF9AAEC4`, `FAILED` -> `0xFFFF8585`, `CANCELLED` -> `0xFFFFCF77`.
   - Verify `MINIMAL` layout: `68x6` (`textTop == -1`) during background running / `SUCCEEDED` / `SKIPPED`; auto-expands to single-line compact height (`fontHeight + 13`, `textTop >= 0`) when `stage.isWorldFrozen()` or `FAILED` or `CANCELLED`.
   - Verify right-anchored (`TOP_RIGHT` / `BOTTOM_RIGHT`) `adaptiveLayout(..., offsetX = 0, offsetY = 0, ...)` pins `left + width == viewportWidth - 8` across different `compactWidth` values (`96`, `144`, `196`).
   - Verify `opacity(...)` fade-in (`0ms -> 0.20f`, `75ms -> 0.60f`, `>=150ms -> 1.0f`), fade-out over final `400ms` of each status's retention, `nanoTime` wraparound safety, and `isRenderableOpacity` returning `false` when scaled alpha `< 8`.
3. Create `HudAnimationStateTest.java`:
   - Asserts smooth forward bar interpolation within the same `(operationId, stage)`.
   - Asserts immediate snap (no backward slide from `1.0f` toward `0.0f`) when `stage` or `operationId` changes.
   - Asserts monotonic non-decreasing `compactWidth` within the same `(operationId, stage)` when `targetCompactWidth` fluctuates down (`136 -> 128`), and resets cleanly when `stage` changes.
   - Asserts anomalous frame deltas (`dt <= 0` or `dt > 500ms`) snap cleanly without `NaN` or overshoot.

- [ ] **Step 2: Run targeted tests to verify they fail**

Run offline Gradle `--tests com.rlcmj.worldbackup.client.ProgressDisplayModelTest --tests com.rlcmj.worldbackup.client.BackupHudDisplayModelTest --tests com.rlcmj.worldbackup.client.HudAnimationStateTest`.
Expected: FAIL.

- [ ] **Step 3: Implement HUD 2.0 models, `HudAnimationState`, and `ProgressRenderer` polish**

1. Update `ProgressDisplayModel`: add `retentionNanos(ProgressStatus)`, update `showBackup` to compare `age < retentionNanos(snapshot.getStatus())`, and in `bar(...)` return `new Bar(0, width)` when `snapshot.getStatus() == ProgressStatus.SKIPPED`.
2. Update `BackupHudDisplayModel`:
   - Keep 7-arg `layout(...)` intact (`COMPACT` -> `180 x (lineHeight + 13)`, `DETAILED` -> `232 x height(lineHeight)`, `MINIMAL` -> `68 x 6`, `backgroundColor` updated to `0x78101820`; update existing `0x60101820` assertion in `BackupHudDisplayModelTest` to `0x78101820`).
   - Implement `adaptiveLayout(...)` reserving `STRIPE_WIDTH = 2` (`contentLeft = 7`, right padding `5`), `quantizeCompactWidth(...)` (`((raw + 7) / 8) * 8` clamped to `[96, 196]`), `isMinimalExpanded(...)`, `opacity(...)`, `isRenderableOpacity(...)`, `scaleArgb(...)`, `accentColor(...)`, and `barColor(...)`.
   - Prefix running HUD stage captions in `line(...)` and `detailedStage(...)` with `worldbackup.progress.hud.tag.frozen` or `worldbackup.progress.hud.tag.background` + `" "`.
3. Create `HudAnimationState` and wire a `ThreadLocal<HudAnimationState>` (or client-thread field) in `ProgressRenderer.drawHud(...)` (plus an overload `drawHud(..., boolean previewInstant)` or instant mode when `nowNanos` is static in preview if needed):
   - Skip rendering when `!BackupHudDisplayModel.isRenderableOpacity(opacity)`.
   - Draw translucent panel `scaleArgb(layout.getBackgroundColor(), opacity)`, 1px subtle border `scaleArgb(0x22FFFFFF, opacity)`, left `2px` status stripe `scaleArgb(accent, opacity)`, shadowed HUD text `font.drawStringWithShadow(...)`, and smoothed bar fill using `barColor(snapshot)`.
   - Keep `ProgressRenderer.draw(...)` (used by `GuiBackupManager` and `GuiRestoreConfirm`) completely unchanged.

- [ ] **Step 4: Run tests to verify they pass**

Run offline Gradle `--tests com.rlcmj.worldbackup.client.ProgressDisplayModelTest --tests com.rlcmj.worldbackup.client.BackupHudDisplayModelTest --tests com.rlcmj.worldbackup.client.HudAnimationStateTest`.
Expected: PASS.

- [ ] **Step 5: Commit**

```powershell
git add src/main/java/com/rlcmj/worldbackup/client/ProgressDisplayModel.java src/main/java/com/rlcmj/worldbackup/client/BackupHudDisplayModel.java src/main/java/com/rlcmj/worldbackup/client/HudAnimationState.java src/main/java/com/rlcmj/worldbackup/client/ProgressRenderer.java src/test/java/com/rlcmj/worldbackup/client/ProgressDisplayModelTest.java src/test/java/com/rlcmj/worldbackup/client/BackupHudDisplayModelTest.java src/test/java/com/rlcmj/worldbackup/client/HudAnimationStateTest.java
git commit -m "feat(client): upgrade HUD layout, adaptive capsule, MINIMAL style, fade/bar smoothing, and phase colors"
```

---

### Task 4: Visual Drag-and-Drop HUD Position Editor (`HudPositionMath`, `GuiHudPositionEditor`, `WorldBackupGuiFactory`)

**Files:**
- Create: `src/main/java/com/rlcmj/worldbackup/client/HudPositionMath.java`
- Create: `src/main/java/com/rlcmj/worldbackup/client/GuiHudPositionEditor.java`
- Modify: `src/main/java/com/rlcmj/worldbackup/client/WorldBackupGuiFactory.java`
- Create: `src/test/java/com/rlcmj/worldbackup/client/HudPositionMathTest.java`
- Modify: `src/test/java/com/rlcmj/worldbackup/client/WorldBackupGuiFactoryTest.java`

**Interfaces:**
- Consumes: `BackupHudDisplayModel.adaptiveLayout(...)`, `ProgressRenderer.drawHud(...)`, `BackupProgressPosition`, `BackupProgressStyle`, `BackupChatNoticeMode`, `WorldBackupConfig`.
- Produces:
  - `HudPositionMath.Placement` (`getPosition()`, `getOffsetX()`, `getOffsetY()`, `getLeft()`, `getTop()`)
  - `HudPositionMath.resolve(int viewportWidth, int viewportHeight, int dragLeft, int dragTop, int panelWidth, int panelHeight, boolean magneticSnap): HudPositionMath.Placement`
  - `HudPositionMath.nudge(int viewportWidth, int viewportHeight, BackupProgressPosition currentPos, int offsetX, int offsetY, int panelWidth, int panelHeight, int dx, int dy): HudPositionMath.Placement`
  - `HudPositionMath.shouldFlipToolbarToTop(int viewportHeight, int toolbarTop, int toolbarHeight, int hudTop, int hudHeight): boolean`
  - `WorldBackupGuiFactory.chatNoticeTranslationKey(String rawValue): String`
  - `GuiHudPositionEditor extends GuiScreen`

- [ ] **Step 1: Write failing tests in `HudPositionMathTest` and `WorldBackupGuiFactoryTest`**

1. Create `HudPositionMathTest.java`:
   - `resolvesNearestQuadrantAndExactZeroOffsetAtAllFourDefaultMargins()`: dragging a `136x22` (or `232x50` or `68x6`) panel to `(8, 8)`, `(640 - 8 - w, 8)`, `(8, 480 - 8 - h)`, `(640 - 8 - w, 480 - 8 - h)` yields `TOP_LEFT`, `TOP_RIGHT`, `BOTTOM_LEFT`, `BOTTOM_RIGHT` with `offsetX == 0, offsetY == 0`.
   - `roundTripsWithAdaptiveLayoutAcrossRightAndBottomAnchors()`: for arbitrary dragged `(x, y)` in `640x480`, resolving `(position, offsetX, offsetY)` with `magneticSnap = false` and feeding them back into `BackupHudDisplayModel.adaptiveLayout(640, 480, 9, COMPACT, pos, offsetX, offsetY, panelW, false)` reproduces the exact clamped `(left, top)`.
   - `magneticSnapPullsWithinSixPixelsAndBypassesWhenDisabled()`: `offsetX = +5, offsetY = -6` snaps to `(0, 0)` when `magneticSnap == true`, and stays `(+5, -6)` when `magneticSnap == false`.
   - `nudgeMovesByExactDeltaAndClampsAtViewportEdges()`: `1px` and `10px` nudges clamp inside `[0, viewport - panel]` without integer overflow.
   - `toolbarFlipsToTopWhenDraggedHudOverlapsBottomControlZone()`: verifies `shouldFlipToolbarToTop`.
2. In `WorldBackupGuiFactoryTest.java`:
   - Update `decoratesHudStylesWithoutChangingRawOrUnknownValues` to include `"MINIMAL"` -> `"translated:worldbackup.style.minimal"`.
   - Add `decoratesChatNoticeModesWithoutChangingRawOrUnknownValues()` testing `HUD_SMART`, `ALL`, `ERRORS_ONLY`, `FUTURE_NOTICE`.
   - Add `flushAndReopenHelperSyncsPendingChangesAndCreatesFreshConfigScreen()` testing a package-private helper hook on `WorldBackupGuiFactory` so pending entry saves and fresh screen creation on editor return are pinned under unit test.

- [ ] **Step 2: Run targeted tests to verify they fail**

Run offline Gradle `--tests com.rlcmj.worldbackup.client.HudPositionMathTest --tests com.rlcmj.worldbackup.client.WorldBackupGuiFactoryTest`.
Expected: FAIL.

- [ ] **Step 3: Implement `HudPositionMath`, `GuiHudPositionEditor`, and `WorldBackupGuiFactory` integration**

1. Implement pure `HudPositionMath` (`SNAP_RADIUS = 6`).
2. Implement `GuiHudPositionEditor`:
   - Working copies of `position`, `offsetX`, `offsetY`, `style`, and 5 preview presets (`BACKGROUND_RUNNING` 64% `ARCHIVE_WRITE`, `FROZEN_SAVING` 42% `STAGE_FILES`, `SUCCEEDED`, `SKIPPED`, `FAILED`) constructed via `OperationProgress` with synthetic clock so `opacity == 1.0f`.
   - If `mc.world != null`, draw light translucent dim `0x30000000` (keeping hotbar/minimap visible beneath); otherwise `drawDefaultBackground()`. Draw subtle 8px corner anchor ticks.
   - Render live sample HUD via `ProgressRenderer.drawHud(...)`; draw a subtle dashed/highlight outline around the HUD bounds while hovered or dragging.
   - Mouse press/drag updates placement via `HudPositionMath.resolve(..., !GuiScreen.isAltKeyDown())`; arrow keys call `HudPositionMath.nudge` (`GuiScreen.isShiftKeyDown() ? 10 : 1`).
   - Auto-flipping control bar with 5 `GuiButton`s: cycle style, cycle preview state, reset (`TOP_LEFT`, `0`, `0`), save & return (writes `WorldBackupConfig` fields + `ConfigManager.sync(WorldBackup.MOD_ID, Config.Type.INSTANCE)` + opens fresh `WorldBackupGuiFactory.createConfigGui(grandParent)`), cancel / `Esc` (discards working edits and opens fresh `WorldBackupGuiFactory.createConfigGui(grandParent)`).
3. Update `WorldBackupGuiFactory`:
   - Support `MINIMAL` and `worldbackup.config.chat_notice_mode`.
   - Subclass `GuiConfig` (`WorldBackupGuiConfig`) adding top-right button `id = 0x5743` (`gui.worldbackup.hud_editor.open`) at `(width - btnWidth - 8, 6, btnWidth, 20)`; shift `this.title` rendering or clamp button width on narrow viewports so title and button never overlap; flush `this.entryList.saveConfigElements()` + `ConfigManager.sync(...)` before opening `new GuiHudPositionEditor(this.parentScreen)`.

- [ ] **Step 4: Run tests to verify they pass**

Run offline Gradle `--tests com.rlcmj.worldbackup.client.HudPositionMathTest --tests com.rlcmj.worldbackup.client.WorldBackupGuiFactoryTest`.
Expected: PASS.

- [ ] **Step 5: Commit**

```powershell
git add src/main/java/com/rlcmj/worldbackup/client/HudPositionMath.java src/main/java/com/rlcmj/worldbackup/client/GuiHudPositionEditor.java src/main/java/com/rlcmj/worldbackup/client/WorldBackupGuiFactory.java src/test/java/com/rlcmj/worldbackup/client/HudPositionMathTest.java src/test/java/com/rlcmj/worldbackup/client/WorldBackupGuiFactoryTest.java
git commit -m "feat(client): add interactive drag-and-drop HUD position editor and GuiConfig integration"
```

---

### Task 5: `Esc` Pause Menu Status Line, Architecture & Full Suite Verification, and Isolated Forge Smoke Test

**Files:**
- Create: `src/main/java/com/rlcmj/worldbackup/client/PauseMenuStatusFormatter.java`
- Modify: `src/main/java/com/rlcmj/worldbackup/client/ClientEventHandler.java`
- Create: `src/test/java/com/rlcmj/worldbackup/client/PauseMenuStatusFormatterTest.java`
- Modify: `src/test/java/com/rlcmj/worldbackup/client/ClientEventHandlerTest.java`

**Interfaces:**
- Consumes: `ClientEventHandler.BackupTimer`, `BackupCoordinator.getBackupProgress(MinecraftServer)`, `ProgressSnapshot`, `ProgressDisplayModel.statusKey`, `ProgressDisplayModel.fitText`, `WorldBackupConfig.showPauseMenuStatus`.
- Produces:
  - `ClientEventHandler.BackupTimer.remainingNanos(Object server, boolean enabled): long` (returns `-1L` when unarmed/disabled/mismatched server)
  - `ClientEventHandler.AutomaticBackupTickPolicy.remainingScheduledNanos(Object server, boolean scheduledEnabled): long`
  - `PauseMenuStatusFormatter.formatClockMmSs(long remainingNanos): String` (ceiling seconds, e.g. `14:25`, `00:01`, `00:00`)
  - `PauseMenuStatusFormatter.format(boolean scheduledEnabled, long remainingNanos, ProgressSnapshot lastSnapshot, long nowNanos, ProgressDisplayModel.Translator translator): String`

- [ ] **Step 1: Write failing tests in `PauseMenuStatusFormatterTest` and `ClientEventHandlerTest`**

1. Create `PauseMenuStatusFormatterTest.java`:
   - `formatsCountdownWithCeilingSecondsAndPausedLabelInBothLanguages()`: `14m 24.1s` -> `14:25`; `scheduledEnabled = false` or `remainingNanos < 0` -> `定时备份已关闭` / `Scheduled off`.
   - `formatsNoSessionBackupRunningAndRelativeCompletedAgesAcrossWraparound()`:
     - `lastSnapshot == null` -> `本次会话尚未备份`
     - `RUNNING` -> `当前正在备份…`
     - `SUCCEEDED` `15s` ago -> `刚刚（已完成）`
     - `SKIPPED` `6m` ago -> `6 分钟前（无变动已跳过）`
     - `FAILED` `2h` ago -> `2 小时前（失败）`
     - Test with timestamps wrapping across `Long.MAX_VALUE` into negative `long` values.
2. In `ClientEventHandlerTest.java`:
   - `backupTimerExposesReadOnlyRemainingNanosWhilePausedWithoutMutatingState()`: verifies `remainingNanos(server, true)` returns exact remaining countdown during pause, `-1L` when disabled or for a different server, and does not advance or reset the timer.

- [ ] **Step 2: Run targeted tests to verify they fail**

Run offline Gradle `--tests com.rlcmj.worldbackup.client.PauseMenuStatusFormatterTest --tests com.rlcmj.worldbackup.client.ClientEventHandlerTest`.
Expected: FAIL.

- [ ] **Step 3: Implement `PauseMenuStatusFormatter` and `ClientEventHandler.onPauseMenuDraw`**

1. Implement pure `PauseMenuStatusFormatter`.
2. Add read-only `remainingNanos(Object server, boolean enabled)` to `ClientEventHandler.BackupTimer` and `remainingScheduledNanos(Object server, boolean scheduledEnabled)` to `AutomaticBackupTickPolicy`.
3. Add `@SubscribeEvent public void onPauseMenuDraw(GuiScreenEvent.DrawScreenEvent.Post event)` to `ClientEventHandler`:
   - Return immediately unless `event.getGui() instanceof GuiIngameMenu`, `WorldBackupConfig.enabled`, `WorldBackupConfig.showPauseMenuStatus`, `minecraft.world != null`, and `server != null`.
   - Format line via `PauseMenuStatusFormatter.format(...)`, fit to `Math.max(0, screen.width - 16)` with `ProgressDisplayModel.fitText(...)`, and draw at `(8, screen.height - font.FONT_HEIGHT - 6)` with `font.drawStringWithShadow(..., 0xFFB8C2CC)`.
   - Leave `onBackupProgressOverlay` untouched so `ClientEventHandlerTest` bytecode assertions stay intact.

- [ ] **Step 4: Run full offline clean build & test suite**

Run in `e:\PCL\.minecraft\versions\world-backup-dev\world-backup`:
```powershell
$env:JAVA_HOME = 'E:\PCL\.minecraft\versions\RLCMJ V4.0 BETA3\world-backup-mod\.toolchains\jdk8\jdk8u504-b01'
$env:PATH = "$env:JAVA_HOME\bin;$env:PATH"
$env:GRADLE_OPTS = '-Djava.net.preferIPv4Stack=true -Dnet.minecraftforge.gradle.test_certs=false -Dhttp.proxyHost=127.0.0.1 -Dhttp.proxyPort=9 -Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=9'
.\gradlew.bat --init-script 'C:\Users\HP\.gemini\antigravity\brain\5bbbf60e-e327-40f0-8746-1ea3b11235e5\scratch\offline-cache.init.gradle' clean test build --offline --no-daemon --max-workers=1
```
Expected: `BUILD SUCCESSFUL`, 0 failures, 0 errors, `ArchitectureBoundaryTest` and symmetric lang tests green.

- [ ] **Step 5: Commit feature implementation**

```powershell
git add src/main/java/com/rlcmj/worldbackup/client/PauseMenuStatusFormatter.java src/main/java/com/rlcmj/worldbackup/client/ClientEventHandler.java src/test/java/com/rlcmj/worldbackup/client/PauseMenuStatusFormatterTest.java src/test/java/com/rlcmj/worldbackup/client/ClientEventHandlerTest.java
git commit -m "feat(client): display scheduled backup countdown and last backup summary on Esc pause screen"
```

- [ ] **Step 6: Run isolated Forge 1.12.2 real-client HUD smoke verification and clean up temp instance**

Launch an isolated temporary Forge 1.12.2 client instance under `e:\PCL\.minecraft\versions\world-backup-dev\temp-forge-hud-smoke` (never touching any real modpack), exercise:
1. `COMPACT`, `DETAILED`, and `MINIMAL` HUD rendering during live backup & skipped unchanged automatic backup (verifying 0 OpenGL errors/warnings in `ProgressRenderer` and `SKIPPED` status).
2. Opening `WorldBackupGuiFactory.createConfigGui`, clicking `调整 HUD 位置…` -> `GuiHudPositionEditor`, dragging/saving new coordinates, and verifying `WorldBackupConfig` + refreshed `GuiConfig`.
3. Opening `GuiIngameMenu` (`Esc`) while world is loaded and verifying `onPauseMenuDraw` renders cleanly without errors.
Delete `temp-forge-hud-smoke` after capturing smoke markers.
