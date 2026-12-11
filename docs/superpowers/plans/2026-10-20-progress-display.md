# World Backup Progress Display Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add honest, stage-local progress to backup creation, manager loading and restore, using a configurable corner HUD for in-world backups.

**Architecture:** One Minecraft-independent immutable snapshot/session model feeds three independent operations. Backend code reports only real work into generation-bound stage handles; the client polls snapshots to render. Existing operations retain no-progress overloads and all original validation, arbitration and rollback rules.

**Tech Stack:** Java 8, Forge 1.12.2 / 14.23.5.2860, Gradle 4.9, JUnit 4.13.2, existing NIO/ZIP storage.

---

## Approved scope and execution

Use the approved `docs/superpowers/specs/2026-10-20-progress-display-design.md`. User chose the existing checkout rather than a worktree previously; continue that preference on new local branch `feat/progress-display`, starting at `6b386f8`. Only pre-existing untracked file is `releases/v1.0.1/worldbackup-1.0.1.jar`; preserve it without staging it. No installation, remote push, release or existing user-world access.

Tasks execute in this session with subagents, each with test-first RED/GREEN and specification review followed by quality review. Only one implementation owner/Gradle run at a time; independent read-only investigation can overlap. Main agent owns plan/status, integration verification, final documentation and artifact audit. Do not edit another owner's files or amend earlier commits.

## Build/test command

```powershell
$env:JAVA_HOME=(Resolve-Path '.toolchains/jdk8/jdk8u504-b01').Path
$env:Path="$env:JAVA_HOME/bin;$env:Path"
.\gradlew.bat '-Djava.net.preferIPv4Stack=true' '-Dhttps.protocols=TLSv1.2' '-Dnet.minecraftforge.gradle.test_certs=false' '-Dorg.gradle.jvmargs=-Xmx3G -Dfile.encoding=UTF-8 -Dhttp.proxyHost=127.0.0.1 -Dhttp.proxyPort=9 -Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=9' --init-script .gradle/cached-forge-tools.init.gradle test --tests '*OperationProgressTest' --offline --no-daemon --max-workers=1
```

Replace the test filter for each task. Expected RED is a missing-feature assertion, not an unrelated compilation error; an initial reflective API-presence assertion can establish RED before typed behavioral tests are added. Final verification uses `clean test build` without a test filter. The known cached Forge metadata connection warning is not a build outcome; read final exit status and JUnit XML.

- [x] Create in-place feature branch; rerun baseline suite before changing source. Baseline command `test --rerun-tasks` succeeded on 2026-10-20.

## Task 1: Independent progress model

**Create:** `src/main/java/com/rlcmj/worldbackup/progress/ProgressKind.java`, `ProgressStage.java`, `ProgressUnit.java`, `ProgressStatus.java`, `ProgressSnapshot.java`, `ProgressStep.java`, `ProgressSink.java`, `SafeProgressSink.java`, `OperationProgress.java`.
**Test:** `src/test/java/com/rlcmj/worldbackup/progress/OperationProgressTest.java`.

Core contract (keep these names and signatures stable for later tasks):

```java
public interface ProgressStep {
    void advance(long amount);
    void set(long processed);
    void complete();
}
public interface ProgressSink {
    ProgressSink NONE = (stage, unit, total) -> ProgressStep.NONE;
    ProgressStep begin(ProgressStage stage, ProgressUnit unit, long total);
    static ProgressSink safe(ProgressSink sink) { return SafeProgressSink.wrap(sink); }
}
// ProgressStep also defines its no-op NONE instance.
public final class OperationProgress implements ProgressSink {
    public OperationProgress(ProgressKind kind);
    public OperationProgress(ProgressKind kind, java.util.function.LongSupplier clock);
    public ProgressStep begin(ProgressStage stage, ProgressUnit unit, long total);
    public ProgressSnapshot snapshot();
    public void succeed();
    public void fail();
    public void cancel();
}
```

`ProgressKind`: BACKUP, LOAD, RESTORE. `ProgressUnit`: NONE, FILES, BYTES, ARCHIVES, BACKUPS. `ProgressStatus`: RUNNING, SUCCEEDED, FAILED, CANCELLED.
`ProgressStage`: QUEUED, PREFLIGHT, SAVE_WORLD, SCAN_FILES, STAGE_FILES, RESUME_WORLD, HASH_FILES, ARCHIVE_WRITE, ARCHIVE_VERIFY, PUBLISH, CLEANUP, READ_CATALOG, CHECK_BACKUPS, READ_SAFETY_COPIES, RESTORE_VALIDATE, RESTORE_REBUILD, RESTORE_VERIFY_TEMP, RESTORE_PROTECT_CURRENT, RESTORE_REPLACE, RESTORE_VERIFY_FINAL, RESTORE_VERIFY_SAFETY, RESTORE_ROLLBACK.
Snapshot getters: `getOperationId()` (long), `getKind()`, `getStage()`, `getUnit()`, `getProcessed()` (long), `getTotal()` (long; -1 unknown), `getStatus()`, `getStartedNanos()`, `getUpdatedNanos()`, `getFinishedNanos()`, `getSequence()`, `isTerminal()`, `getPercent()` (int; -1 unknown/failure/cancel, success 100).

- [x] Write an initial reflection-based missing-model assertion and observe expected RED with the Task 1 filter.
- [x] Write typed behavior tests before implementing each behavior. Use an AtomicLong clock to assert: unknown total has no percentage; known zero has no division error; Long.MAX_VALUE remains bounded; counters never decrease within one stage; stale stage handles cannot update a later stage; ordinary updates publish at most every 200ms; phase transitions/completion milestones and terminal status publish immediately; success/failure/cancel reject later writes; operation IDs differ; elapsed start survives stage changes. A stage-local 100% is still RUNNING until explicit succeed.
- [x] Implement an immutable published snapshot and synchronized or atomic session with a unique stage token, monotonic raw counters and throttled publication. Terminal snapshots record finished time, failure/cancel never render successful 100%. Negative/dynamic invalid work must not cause backend correctness errors; reject or sanitize telemetry safely without changing storage work. Snapshot elapsed is derived from the injected clock, never wall time.
- [x] Implement no-op and safe wrappers. Ordinary RuntimeExceptions from supplied sinks/steps are swallowed and diagnosed at most once per wrapper, not per chunk; do not swallow VM errors or alter cancellation exceptions from storage itself. No global mutable listener or Minecraft dependency.
- [x] Run new tests GREEN, self-review, commit only Task 1 files as `feat: add stage-local operation progress model`. Independently review specification first, then quality before dependent tasks. Commit `9f5dcbe`; 26 targeted tests passed; independent spec and quality reviews passed. Test-only follow-up `d9476a5` strengthens deterministic concurrency-test scheduling and also passed the 26 tests and independent quality re-review.

## Task 2: Backup stages and coordinator lifecycle

**Modify:** `runtime/BackupCoordinator.java`, `runtime/WorldSnapshotController.java`, `runtime/SnapshotFileCopier.java`, `storage/BackupRepository.java`, `storage/ArchiveStore.java`, `storage/SnapshotScanner.java`.
**Test:** new `runtime/BackupProgressTest.java`, `storage/ArchiveProgressTest.java`; extend copier/controller tests only where required. Also adapt three `runtime/BackupCoordinatorTest.java` fixtures to an explicitly advanced monotonic clock: their former read-count-driven clock values change when telemetry samples time, while original 3/4/5-second expectations and ordering assertions must remain unchanged.

Extend rather than replace existing APIs. New backend overloads end with `ProgressSink progress`, including `BackupRepository.preflight(..., ConfigSnapshot, BackupCancellation, ProgressSink)`, typed and legacy `createBackup`, `ArchiveStore.write(..., BackupCancellation, CompressionProfile, ProgressSink)`, `SnapshotScanner.scan(..., BackupCancellation, ProgressSink)`, and the planned snapshot-stage entry. Existing overloads delegate to NONE. Production passes one operation through every stage without storing it as shared repository state.

Coordinator public client contracts:

```java
public ProgressSnapshot getBackupProgress(net.minecraft.server.MinecraftServer server);
public ProgressSnapshot getRestoreProgress();
public interface ProgressRestoreOperation {
    java.nio.file.Path run(ProgressSink progress) throws Exception;
}
public boolean requestRestore(ProgressRestoreOperation operation, RestoreCallback callback);
// Keep requestRestore(RestoreOperation, RestoreCallback) unchanged for old callers.
```

- [x] Write missing-progress RED and behavioral tests using existing fake runtimes/controlled executors: no success before worker plus release/cleanup; scheduler failure, watchdog, queued cancellation and cleanup failure are non-success; next operation cannot receive old updates; wrong/replaced server cannot see a prior world's HUD. Run the Task 2 tests before new behavior.
- [x] Allocate a backup session only after request acceptance; bind it to the exact originating server using a weak last-result reference so completed progress cannot retain an old integrated server/world. The accepted active task owns its session. Public getter must return only the matching server's active/last snapshot; GUI handles 3s terminal expiry, and stale results may be discarded lazily. EXIT uses the same explicit session on its existing synchronous path without waiting for a client frame.
- [x] Thread the sink through capture/preflight/prepare/staging/resume/job/archive/cleanup. Preserve default Runtime hooks for existing fake runtimes. Do not change ownership barriers, watchdog scheduling or success/failure ordering. Final succeed/fail happens only in the existing accepted completion path after actual work/cleanup, not in ArchiveStore or stager.
- [x] Report unknown PREFLIGHT, SAVE_WORLD, source SCAN_FILES and candidate hashing. Count observed files from existing traversal only. After inventory selects sparse candidates, STAGE_FILES uses their bytes, not whole-world bytes. Add per-chunk copier reporting with a compatibility default for custom FileCopier implementations; preserve transfer/cancellation/path validation behavior and existing copier tests.
- [x] ARCHIVE_WRITE counts included source bytes, including every streaming chunk; actual count cannot be confused with ZIP length. ARCHIVE_VERIFY remains an honest rolling stage if no trusted denominator exists. Mark final archive/index/retention publication and snapshot cleanup as PUBLISH/CLEANUP, preserving all existing revalidation guards. No additional pre-count scan/hash and no skipped authentication to make progress faster.
- [x] Add restore-progress overload to coordinator: create/retain separate RESTORE session, pass a safe sink to operation.run, mark terminal only inside accepted client completion. Submission failure and retried client callbacks retain original arbitration behavior; restore active lock still blocks world entry. Old zero-argument restore operations adapt to this overload without ambiguity.
- [x] Run new plus coordinator/preflight/snapshot/copier/repository/publication tests GREEN. Independently review spec, then quality. Commit owned files as `feat: report backup stages without changing transactions`. Commit `e3e75c6`; 215 targeted tests and a resumed full run (417 tests, one existing platform skip) passed. Independent specification and quality reviews both passed before Task 3.

## Task 3: Shared renderer, configurable corner HUD and localization

**Create:** `client/ProgressDisplayModel.java`, `client/ProgressRenderer.java`, `config/BackupProgressPosition.java`.
**Modify:** `runtime/ClientEventHandler.java`, `config/WorldBackupConfig.java`, `config/ConfigSnapshot.java`, `client/WorldBackupGuiFactory.java`, both `assets/worldbackup/lang/*.lang`.
**Test:** new `client/ProgressDisplayModelTest.java`, extend `config/ConfigSnapshotTest.java` and GUI/localization tests.

Shared rendering contract for Task 4:

```java
public final class ProgressRenderer {
    public static int getHeight(net.minecraft.client.gui.FontRenderer font);
    public static void draw(net.minecraft.client.gui.FontRenderer font,
        ProgressSnapshot snapshot, int left, int top, int width, long nowNanos);
    public static void draw(net.minecraft.client.gui.FontRenderer font,
        ProgressSnapshot snapshot, int left, int top, int width, int height, long nowNanos);
}
```

- [x] Write RED tests for settings defaults, immutable captures, all four anchor layouts, narrow/small windows, long bilingual text width policy, F1 visibility, origin-server filtering and 3s terminal expiry. Test pure layout/format state without launching OpenGL. Run targeted tests to observe missing-feature failure.
- [x] Add `showBackupProgress=true` and `backupProgressPosition=TOP_LEFT`; enum TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT. Include both in ConfigSnapshot without modifying backup data decisions. Localized enum labels must follow the existing compression dropdown approach, not raw enum English in Chinese UI.
- [x] Implement Minecraft-independent view rules and one client-only renderer. Render a translucent compact panel with current-stage text, phase bar, quantity/percentage when known, operation elapsed seconds. Running unknown uses time-based rolling segment; FAILED/CANCELLED show terminal label and no successful percent; status colors must not be the sole information channel. Clip/truncate text and clamp panel inside scaled screen even at small dimensions.
- [x] Subscribe to the actual Forge 1.12.2 overlay event once, respecting event type and Minecraft hidden-HUD state; do not draw once per overlay element. Use coordinator getter with current integrated server, do not introduce Container/IGuiHandler or network messages. Prevent ordinary rendering exceptions from failing a backup and throttle diagnostics. No new interactive/cancel controls.
- [x] Define bilingual keys for every ProgressStage/ProgressUnit/ProgressStatus, current-stage caption, quantity, elapsed and both config fields/position options. Tests ensure no stage falls through to an untranslated key.
- [x] Run new/config/GUI tests GREEN, inspect diff. Spec review then quality review; commit as `feat: show configurable corner backup progress`. Commit `c714717`; 84 targeted tests and a fresh full run (436 tests, one existing platform skip) passed. Independent specification and quality reviews passed; the quality reviewer also checked mapped Minecraft bytecode for the renderer's touched GL states. Native visual/FPS testing remains pending.

## Task 4: Manager loading and restore progress

**Modify:** `client/BackupManagerLoadController.java`, `client/GuiBackupManager.java`, `client/GuiRestoreConfirm.java`, `storage/BackupRestorer.java`, plus `client/SafetyCopyStore.java` for counters/cancellation in the existing enumeration. Both language resources may add the small-window confirmation guidance.
**Test:** new `client/BackupManagerProgressTest.java`, `storage/RestoreProgressTest.java`, extend load-controller and safety-list tests where useful. The existing stale-generation fixture must assert the new result and use an executor barrier rather than assume a stale result must still be queued on the client.

Compatibility APIs:

```java
public java.nio.file.Path restore(java.nio.file.Path gameDir,
    java.nio.file.Path savesDir, String worldId, java.nio.file.Path repository,
    String targetVersionId, ProgressSink progress) throws BackupException;
// Existing five-argument restore delegates to NONE.
// LoadController keeps old start(LoadOperation<T>, Completion<T>) and adds
// startWithProgress(ProgressLoadOperation<T>, Completion<T>), whose operation
// receives (BackupCancellation cancellation, ProgressSink progress).
```

- [x] Write RED tests for stale progress after cancel/restart, generation filtering, success only after client publish, empty catalogs, shared dependency validation, failure, resize restart and separate restore-success/list-reload state.
- [x] Add a per-generation LOAD session; unknown READ_CATALOG, then CHECK_BACKUPS i/N for visible recovery points. Extend batch availability validation with an overload ending ProgressSink so actual completed targets update one step while shared archive-description caching remains intact. Safety-copy enumeration is unknown READ_SAFETY_COPIES unless its existing walk already yields a reliable count. Keep Done/Esc/mode-switch and old overload behavior. If client scheduling rejects publication, retain a generation-bound pending publication for a real GUI-thread retry rather than reporting success or invoking GUI completion on the worker; an already-executed callback followed by a scheduler exception must not deliver twice.
- [x] Draw loading progress with shared renderer inside manager content area without covering navigation; clear loading state promptly on actual client publication. Keep completed-status text (e.g. restored successfully) separate from the new loading bar.
- [x] Add safe progress overload to BackupRestorer. Report RESTORE_VALIDATE for index/chain/archive authentication; RESTORE_REBUILD with actual chain-archive count; RESTORE_VERIFY_TEMP and RESTORE_VERIFY_FINAL from real verification work; RESTORE_PROTECT_CURRENT and RESTORE_VERIFY_SAFETY across current-world/safety identity walks. Unknown work stays rolling; do not perform extra filesystem reads to create a denominator and do not truncate or ignore unexpected files.
- [x] Emit RESTORE_REPLACE around the real protected swaps and RESTORE_ROLLBACK/RESTORE_VERIFY_SAFETY around existing recovery branches. Preserve safety paths, errors, diagnostics, path/authentication rules, cleanup, no restore cancellation and original world-entry lock. No success from restorer itself; coordinator client callback is terminal authority.
- [x] Wire GuiRestoreConfirm's one-argument sink lambda to the new coordinator operation; draw shared progress instead of a static restoring line. Keep confirm/cancel/Esc restrictions. Wrap the complete confirmation/warning instead of trimming away the target world name. When a tiny viewport cannot show all confirmation text, keep Confirm disabled at both button state and action dispatch, clip before the button area and show localized resize guidance; do not add a restore cancellation path. Return success to manager with independent reload progress; failures remain non-success and retain recovery-path feedback.
- [x] Run new plus all load/manager/restorer/restore arbitration tests GREEN; inspect original rollback/junction tests, then independent spec review and quality review. Commit as `feat: display loading and restore progress safely`. Commit `d8ca9d0`; 12 affected suites / 176 tests / zero failures or errors / one existing Windows filename skip. Independent specification and quality reviews both passed before final integration.

## Task 5: Final integration, documentation and local artifact

**Modify:** README, `build.gradle`, `WorldBackup.java` version only, this plan; create `docs/verification/2026-10-20-progress-display.md`.

- [x] Independently review full feature against approved spec (Task 1-4); fix important findings with failing regressions before re-review. Check ordinary sink failures, terminal authority, stale generations, partial-copy cancellation and replacement/rollback branches specifically. No unrelated fixes/features. Final independent review passed for `c7f60ed..d8ca9d0`, with no actionable findings; interrupted review attempts were not counted as passes.
- [x] Set local feature version 1.2.0, document 13 settings, phase-local percentages, unknown rolling bars, 3s HUD retention, HUD-only toggle, four positions, EXIT rendering limitation and manual UI verification pending. Record user's prior 1.1.0 feedback separately, not as new UI acceptance.
- [x] Run fresh `clean test build` with all tests; parse XML suites/tests/failures/errors/skips and read every failure. Audit reobfuscated JAR metadata, bilingual resources, AT and progress classes, no tests/benchmarks/credentials/local paths; record SHA-256 and size. Final command exited 0 on 2026-10-21; 28 suites / 459 tests / zero failures or errors / one existing Windows skip. Artifact is 343612 bytes, SHA-256 `2BE124243BBCB830260044D6BA9E1FDB191BD78C2FFDA73BFBB69EC0BE3D35C5`.
- [x] Recheck existing 1.0.1 installed JAR hashes read-only and preserve user files. Inspect `git diff --check`, commit only owned final files and confirm tracked tree clean (old untracked release JAR remains). Hand off local 1.2.0 artifact and exact verification limits; no tag/push/install. Both installed JARs retained their original 269821-byte size and SHA-256. Integration commit `e06f17f` contains only the five final-file allowlisted paths; post-commit tracked tree and whitespace checks were clean. Keep `feat/progress-display` in the original checkout; manual client verification remains explicitly pending.
