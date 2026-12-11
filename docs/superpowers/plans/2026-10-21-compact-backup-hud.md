# Compact Backup HUD Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Reduce only the in-world backup HUD to a default 180-by-22 compact panel, with configurable signed position offsets and a lighter HUD background.

**Architecture:** Keep the existing operation model and all backend/restore behavior unchanged. Add a HUD-only view model and renderer entry while keeping the shared detailed renderer's existing entry points and semantics. Config defaults are COMPACT and zero offsets; the existing detailed in-world layout remains selectable.

**Tech Stack:** Java 8, Forge 1.12.2 / 14.23.5.2860, Gradle 4.9, JUnit 4.

---

## Execution and safety

Approved spec: `docs/superpowers/specs/2026-10-21-compact-backup-hud-design.md`. Continue the user's current-directory preference on `feat/compact-backup-hud`, based on `8bfe892`. Preserve the original untracked `releases/v1.0.1/worldbackup-1.0.1.jar`. No user-world access, client launch, installation, push or release. One implementation/Gradle owner at a time. Root owns docs/version/final audit; the feature implementer owns only the explicitly listed source/resource/tests. Independent spec review must precede quality review. Root performs fresh final integration verification after feature reviews.

Baseline and all subsequent commands use the existing local cache supplement, without dependency/repository edits:

```powershell
$env:JAVA_HOME=(Resolve-Path '.toolchains\jdk8\jdk8u504-b01').Path
$env:Path="$env:JAVA_HOME\bin;$env:Path"
.\gradlew.bat '-Djava.net.preferIPv4Stack=true' '-Dhttps.protocols=TLSv1.2' '-Dnet.minecraftforge.gradle.test_certs=false' '-Dorg.gradle.jvmargs=-Xmx3G -Dfile.encoding=UTF-8 -Dhttp.proxyHost=127.0.0.1 -Dhttp.proxyPort=9 -Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=9' --init-script .gradle/cached-forge-tools.init.gradle test --rerun-tasks --offline --no-daemon --max-workers=1
```

- [x] Confirm the fresh full baseline command exits zero and parse JUnit XML; do not rely on the previous 459-test report. Known Forge metadata connection warning is nonfatal only if the actual command succeeds. Fresh baseline exited 0 (`BUILD SUCCESSFUL in 1m 26s`), 28 suites / 459 tests / zero failures or errors / one existing Windows filename skip.

## Task 1: Isolated compact HUD feature (single implementation owner)

**Create:** `src/main/java/com/rlcmj/worldbackup/config/BackupProgressStyle.java`, `src/main/java/com/rlcmj/worldbackup/client/BackupHudDisplayModel.java`, `src/test/java/com/rlcmj/worldbackup/client/BackupHudDisplayModelTest.java`.

**Modify:** `config/WorldBackupConfig.java`, `config/ConfigSnapshot.java`, `client/WorldBackupGuiFactory.java`, `client/ProgressRenderer.java`, `runtime/ClientEventHandler.java`, both `assets/worldbackup/lang/*.lang`, and relevant config/GUI tests. An additive offset-layout overload in `client/ProgressDisplayModel.java` is allowed if useful; its old methods must retain their old behavior. Do not edit GuiBackupManager, GuiRestoreConfirm, load controller, progress sessions, or storage/snapshot/coordinator code.

- [x] Write a reflective missing-feature assertion before adding new production APIs; run the new test filter to observe an expected assertion RED, not an unrelated compiler failure. Initial test exited 1 with one assertion failure: dedicated compact HUD model missing; root independently inspected the JUnit XML before the model shell was added.

```java
@Test public void hudModelIsAvailable() {
    try { Class.forName("com.rlcmj.worldbackup.client.BackupHudDisplayModel"); }
    catch (ClassNotFoundException missing) { fail("HUD-only display model is missing"); }
}
```

- [x] Add behavioral RED assertions before implementing each group, retaining directly typed behavioral regressions once APIs exist. Missing APIs were initially checked reflectively rather than producing unrelated compilation errors; final layout/config/text tests call the actual types, and the additional short-detailed terminal case had a directly typed assertion RED before its fix. Assert default COMPACT/zero offsets, immutable snapshots and fallback/clamping, localized COMPACT/DETAILED labels, exact standard compact size 180x22 and detailed size 232x50, all four anchors, screen-right/screen-down signed movement, clipping to the whole screen, extreme integers, zero/tiny viewports, and no change to old detailed layouts. Use actual OperationProgress snapshots with a controllable clock for formatting/status tests; font-width functions can model ASCII/CJK/supplementary codepoint widths without OpenGL.

Core configuration and layout contract:

```java
public enum BackupProgressStyle { COMPACT, DETAILED }
// WorldBackupConfig, with @LangKey and integer @RangeInt(min=-10000,max=10000):
public static BackupProgressStyle backupProgressStyle = BackupProgressStyle.COMPACT;
public static int backupProgressOffsetX = 0;
public static int backupProgressOffsetY = 0;
// Pure layout arithmetic after the existing corner anchor:
int x = (int) Math.max(0L, Math.min((long) screenWidth - panelWidth,
    (long) anchorX + Math.max(-10000, Math.min(10000, offsetX))));
int y = (int) Math.max(0L, Math.min((long) screenHeight - panelHeight,
    (long) anchorY + Math.max(-10000, Math.min(10000, offsetY))));
// Standard compact height is fontHeight + 13; bar height is 2.
```

- [x] Implement the enum, config capture/getters (null style falls back, signed offsets clamp rather than fail), and localized dropdown using the existing GUI factory pattern. Live HUD drawing must not call ConfigSnapshot.capture or perform filesystem work.
- [x] Implement pure HUD layout/formatting in the new focused view model. Keep full-font single-line phase/phase-local percentage/elapsed plus thin bar; no title or byte-count row. Unknown remains rolling/no percent; terminal uses explicit success/failure/cancel text, no successful percentage or rolling on failure/cancel. Truncate phase caption codepoint-safely but only display entire numeric metadata fields or omit them. A too-small complete text line may be omitted; all rectangles remain within their reserved bounds.
- [x] Add the HUD-only rendering path. Reuse actual GL state preservation, ordinary-error isolation and throttled diagnostics. Detailed GUI calls continue using `0xB0101820`, three rows and old height; HUD in either style uses `0x60101820`. Use existing glyphs and Gui.drawRect only, no textures/assets or new networking/container APIs. Tests must cover the actual renderer/model choice of background/layout and retain old shared guard tests. Independent code review also traced the actual drawing paths; native GL remains pending.

```java
// Renderer invariant, used by actual drawing paths:
int background = hud ? 0x60101820 : 0xB0101820;
// Compact example at sufficient width: compression phase 42% + elapsed.
// A numeric token such as "42%" or "8.3 s" must never be partially trimmed.
```

- [x] Wire only the existing Post.ALL HUD callback to the HUD-specific model/renderer and live style/offset settings. Retain F1, exact originating-server filtering, showBackupProgress toggle, timing and 3-second terminal retention. Do not edit management/restore callers or their safety messages. Missing event reference rule file is already known; reuse actual existing Forge 1.12.2 APIs instead of introducing modern bus enums.
- [x] Run targeted tests GREEN with `test --tests '*BackupHudDisplayModelTest' --tests '*ProgressDisplayModelTest' --tests '*ConfigSnapshotTest' --tests '*WorldBackupGuiFactoryTest' --tests '*ClientEventHandlerTest' --tests '*BackupManagerProgressTest'`, preserving all other flags above and removing `--rerun-tasks` if not needed. Inspect XML and git diff, commit exact feature-owned paths, report test-first evidence and release build ownership. Six-suite 78-test run passed, then the extra terminal regression was fixed and the full 29-suite / 472-test run passed with one existing Windows skip. Commit `447140e` contains exactly the 13 feature paths.
- [x] Independent specification review, then independent quality review; repair important findings test-first and repeat the relevant review before integration. Both independent reviews passed for `a550487..447140e`, with no actionable findings.

## Task 2: Local integration and artifact (root)

**Modify:** README, `build.gradle` / `WorldBackup.java` version to 1.2.1, this plan; create `docs/verification/2026-10-21-compact-backup-hud.md`.

- [x] Verify the complete feature diff against the approved scope: no manager/restore safety changes, no backend modifications, no additional timing/retention behavior. Have an independent reviewer cover feature integration; the final quality reviewer may include this cross-component gate for this single feature task. Independent final quality review traced overlay-to-HUD and manager/restore-to-legacy-renderer integration and passed; root independently checked protected source paths unchanged.
- [x] Document 16 settings (existing 13 plus style/X/Y), coordinate directions/clamping, GUI-pixel dimensions, HUD-only background, unchanged detailed screens, and manual visual testing limits. Preserve old version records.
- [x] Run fresh `clean test build` with the exact cache flags and no test filter, overlapping the final read-only quality review; accept it only after both reviews pass. Read exit status and all JUnit counts/skips. Command exited 0 (`BUILD SUCCESSFUL in 2m 20s`); 29 suites / 472 tests / zero failures or errors / one existing Windows skip. Both feature review gates passed before artifact acceptance.
- [x] Audit `build/libs/worldbackup-1.2.1.jar` for 1.2.1/MC1.12.2 metadata, Java8 classes, enum/new view model, bilingual resources and AT; scan for test/benchmark/toolchain/cache/credential/local-path contamination. Record size and SHA-256. Artifact is 351727 bytes, SHA-256 `0490841701BCF0218E5A490CA0FE53DB62ECF7ED7549741EAC6DFC5671891574`; 198 Java8 classes, 158 keys per language; no forbidden entries/strings detected.
- [x] Recheck both existing installed 1.0.1 JARs read-only against size 269821 and SHA-256 `9C21FA0BF98AC61EF8BCB82248183F5B055BC41FA6041EE23C449AE6840EB340`; preserve the untracked original release JAR. Verify scoped staging and whitespace, commit only root-owned final files, keep the current branch in place. Hand off the local artifact without installation or remote changes. Both hashes/sizes match; integration commit `18feea6` contains exactly the five final-file allowlisted paths. Post-commit tracked tree and index were clean, with only the original untracked release JAR. Retain `feat/compact-backup-hud` in the original checkout; manual client acceptance is still pending.
