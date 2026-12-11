# Progressive Backup List Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Show validated catalog metadata before archive checking finishes, then enable each verified restore point independently, preserving all restore safeguards.

**Architecture:** Keep one serialized validation worker and all existing per-batch dependency/archive caches. Add immutable cumulative list snapshots and a generation/revision-guarded nonterminal publication path to the existing load controller. Extract backup-list loading/state from the screen, so actual background loading, client acceptance, operation gating, and layout can be tested without starting Minecraft.

**Tech Stack:** Java 8, Minecraft 1.12.2 / Forge 14.23.5.2860, Gradle 4.9, JUnit 4.13.2, existing cached Forge toolchain.

---

## Scope, execution and commands

Approved spec: `docs/superpowers/specs/2026-10-23-progressive-backup-list-design.md` (user confirmed 2026-10-23). Work in the current checkout on `feat/progressive-backup-list`, following the user's established in-place/new-branch preference. No installation, GitHub writes, release tags, world reads, restore algorithm changes or new configuration. Preserve the pre-existing untracked release JAR.

Use apply_patch for edits. Stage only explicit task files. Implement sequentially, with spec review followed by quality review for each task. Reviewers must inspect actual source; fix important findings before advancing. Root independently inspects reports and runs final clean verification.

Execution note: the isolated synthetic tool was prepared in parallel with GUI integration, with disjoint file ownership. All Gradle runs and benchmark measurement windows were serialized. Production tasks retained spec-then-quality review gates.

All commands below run from `E:\PCL\.minecraft\versions\RLCMJ V4.0 BETA3\world-backup-mod`. Each new shell running Gradle sets:

```powershell
$env:JAVA_HOME=(Resolve-Path '.toolchains\jdk8\jdk8u504-b01').Path
$env:Path="$env:JAVA_HOME\bin;$env:Path"
$backupGradleArgs = @('-Djava.net.preferIPv4Stack=true', '-Dhttps.protocols=TLSv1.2', '-Dnet.minecraftforge.gradle.test_certs=false', '-Dorg.gradle.jvmargs=-Xmx3G -Dfile.encoding=UTF-8 -Dhttp.proxyHost=127.0.0.1 -Dhttp.proxyPort=9 -Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=9', '--init-script', '.gradle/cached-forge-tools.init.gradle', '--offline', '--no-daemon', '--max-workers=1')
.\gradlew.bat @backupGradleArgs test --rerun-tasks
```

Fresh baseline: 472 tests expected, 0 failures/errors, one existing Windows-specific skip. Read exit status and XML; Forge's cached metadata probe may emit the known connection-refused warning. Do not run concurrent Gradle tasks in this shared checkout.

## File responsibilities

- `storage/BackupRestorer.java`: expose completed target results from the existing cache-sharing batch, with newest-first ordering for the new entry point only. All actual restore methods stay unchanged.
- `client/BackupManagerLoadController.java`: nonterminal cumulative publication with bounded scheduling, client-only acceptance, generation/revision ownership, cancellation and terminal authority; legacy APIs remain working.
- New `client/BackupListState.java`: immutable repository/visible-version/check-result snapshot, explicit checking/valid/error state, consistent count and order; safety-list snapshot factory for compatibility.
- New `client/BackupManagerListLoader.java`: read and authenticate catalog, publish initial state, feed full batch outcomes into cumulative snapshots, return final state; no Minecraft dependency.
- `client/GuiBackupManager.java`: wire loading, project accepted snapshot into rows, use current-session per-entry restore gating, keep global-completion deletion gating, and reserve header/list space consistently.
- `client/BackupManagerViewState.java`: pagination/hit testing with zero fully visible rows if needed; do not create a clickable clipped row.
- `assets/worldbackup/lang/{en_us,zh_cn}.lang`: checked-count and interrupted-check wording.
- Corresponding `src/test/java/...` classes: real state/loader/storage tests, controlled scheduling, layout and regression tests.
- New `tools/performance/BackupListComparison.java` and `run-backup-list.ps1`: generated fixtures only, old one-shot presentation versus progressive acceptance timing on the same repository.
- `README.md`, new root `CHANGELOG.md`, performance/verification reports, `build.gradle`, `WorldBackup.java`: documentation, matching local 1.3.0 metadata/runtime versions, fresh evidence and artifact audit. Historical release documentation remains untouched.
- A small storage-package bridge under `src/test/java` and a separate one under `tools/performance` may construct the package-private archive-reader dependency for real reads/counting/blocking without widening production API or un-finalizing ArchiveStore.

## Task 1: Progressive storage outcomes and safe controller publication

**Files:** Modify `src/main/java/com/rlcmj/worldbackup/storage/BackupRestorer.java`, `src/main/java/com/rlcmj/worldbackup/client/BackupManagerLoadController.java`; extend `src/test/java/com/rlcmj/worldbackup/storage/BackupRestorerTest.java`, `src/test/java/com/rlcmj/worldbackup/client/BackupManagerLoadControllerTest.java`, `src/test/java/com/rlcmj/worldbackup/client/BackupManagerProgressTest.java`.

- [x] **1. Write failing storage tests before changing production.** Reuse the real temporary archive fixtures in BackupRestorerTest. Introduce the new public entry point with this signature and a nested immutable result type (execution used reflective lookup before converting to direct calls so tests compiled and failed explicitly):

```java
public AvailabilityReport validateAvailabilityProgressively(
    Path repository, String worldId, BackupCatalog catalog,
    BackupCancellation cancellation, ProgressSink progress,
    java.util.function.Consumer<AvailabilityResult> completed) throws BackupException;
// AvailabilityResult exposes getVersionId(), isAvailable(), getErrorKey().
```

The first test invokes it with an ArrayList collector and asserts a real three-version fixture returns IDs newest first, all available, and exactly three inspected archives. Add equal-time ID ordering, hidden-dependency corruption, per-target error propagation, empty catalog, cancellation during callback and legacy-report equivalence tests. Count actual readDescription calls via a narrow package-private functional reader dependency delegating to the real ArchiveStore; ArchiveStore is final and its original constructor seam only covered writing.

```java
List<BackupRestorer.AvailabilityResult> completed = new ArrayList<>();
BackupRestorer.AvailabilityReport report = fixture.restorer()
    .validateAvailabilityProgressively(fixture.repo, "World1", catalog,
        new BackupCancellation(), ProgressSink.NONE, completed::add);
assertEquals(chain.v3.getId(), completed.get(0).getVersionId());
assertTrue(completed.get(0).isAvailable());
assertEquals(3, report.getValidatedArchiveCount());
```

- [x] **2. Verify red:** `.\gradlew.bat @backupGradleArgs test --tests '*BackupRestorerTest'`. Record expected missing API, then implement the entry point by routing through the existing cache-sharing batch loop, sorting only a copied visible-target work list (`createdAt` descending then ID ascending) and invoking completed results after cancellation checks. Preserve all old overloads and their caller-visible behavior. Result construction must reject incoherent valid/error combinations; the existence of a result, not a null error lookup, proves completion.

- [x] **3. Write failing controller tests for this API:**

```java
synchronized void startStreaming(StreamingLoadOperation<T> operation,
    java.util.function.Consumer<T> updated, Completion<T> completion);
@FunctionalInterface interface StreamingLoadOperation<T> {
    T load(BackupCancellation cancellation, ProgressSink progress,
        java.util.function.Consumer<T> cumulative) throws Exception;
}
```

Use latches and a queued fake client scheduler to publish `"metadata"`, block the worker, accept that state on the client thread and assert `isLoading()==true`, `isLoaded()==false`, progress RUNNING and the completion callback untouched. Then release the worker, drain the client queue, and assert terminal success only after client acceptance. Add tests for many cumulative states before a client tick, terminal retention, scheduler rejection retry, execute-then-throw, stale callback after new generation, cancel while blocked, and failure after an accepted intermediate state.

```java
assertEquals("metadata", intermediate.get());
assertTrue(controller.isLoading());
assertFalse(controller.isLoaded());
assertEquals(ProgressStatus.RUNNING, controller.getProgress().getStatus());
assertNull(terminal.get());
```

- [x] **4. Verify red, then implement:** run filtered controller/progress tests; add revision-guarded cumulative publication that coalesces pending state without dropping terminal events or any accumulated result. Keep at most one outstanding scheduled delivery per session and one retained latest snapshot; callbacks must remain client-accepted, never worker fallbacks. Preserve rejected scheduling retry, cancel generation invalidation, exact-once acceptance and old start/startWithProgress behavior. Intermediates must not clear future/cancellation, freeze progress, or mark globally loaded.
- [x] **5. Verify green:** run the storage/controller/progress tests together, inspect XML and run `git diff --check`. Self-review against the approved spec; no actual restore/extract/swap changes. Commit only task files as `feat: stream backup availability with guarded client publication`. Record red/green evidence for the verification report. Completed in `fcbc648`; spec and quality reviews approved before Task 2.

## Task 2: Immutable list state, background loader and screen integration

**Files:** Create `BackupListState.java`, `BackupManagerListLoader.java`, their tests under the same client packages; modify `GuiBackupManager.java`, `BackupManagerViewState.java`, related view/service/progress tests and both language files.

- [x] **1. Write failing model tests.** `BackupListState.backups(Path,List<BackupVersion>)` returns a sorted visible-only immutable view with no checked IDs. `withResult(AvailabilityResult)` returns a new state, refusing unknown IDs and duplicate/conflicting outcomes. Expose getRepository/getVersions/getSafetyCopies/isSafetyMode/getCheckedCount/getTotalCount/isChecked/getErrorKey/isRecoverable; `safety(Path,List<Path>)` preserves one-shot safety listing. The previous state and passed collections must remain unchanged.

```java
BackupListState state = BackupListState.backups(repository, versions);
assertEquals(0, state.getCheckedCount());
assertFalse(state.isRecoverable(newest.getId()));
assertFalse(state.isChecked(newest.getId()));
```

- [x] **2. Write failing real loader tests.** `BackupManagerListLoader.loadBackups(repository,worldId,cancellation,progress,Consumer<BackupListState>)` returns the final cumulative state and publishes initial metadata before calling the storage checker. Inject BackupManagerService and BackupRestorer via a production-use constructor seam; use real temporary indexes/archives and a blocking low-level ArchiveStore reader. Assert metadata is accepted through startStreaming while the first archive reader remains blocked, unverified restoration is disabled, and releasing individual targets changes only the corresponding explicit result. Test invalid/mismatched index, missing repository/index legitimate-empty behavior, index link/nonregular failure, partially completed session failure, zero targets and cancellation. No ConfigSnapshot/filesystem call on the rendering/client acceptance path.
- [x] **3. Run the model/loader tests to observe red. Implement the two focused classes.** Loader begins READ_CATALOG, loads the full catalog using existing identity checks, publishes metadata, then invokes validateAvailabilityProgressively while retaining the full catalog for hidden dependencies. Each callback extends an immutable state and emits it; return the final snapshot. Do not perform separate per-target archive validation or add persistent cache. Scope snapshots to one operation; do not mutate BackupCatalog during sorting.
- [x] **4. Add failing screen-state/gating/layout tests.** Replace the all-loaded restore condition with this explicit predicate (screen uses the same method):

```java
static boolean backupRestoreEnabled(boolean checkedAndValid,
    boolean identityValidated, boolean sessionFailed,
    boolean worldClosed, boolean busy) {
    return checkedAndValid && identityValidated && !sessionFailed
        && worldClosed && !busy;
}
```

Keep backupDestructiveEnabled dependent on full success. Test selection preservation across results, no restore for unknown/failed/cancelled generations, no delete mid-check, pending state after scheduler rejection, confirmation navigation cancelling work and return loading anew. Test header/list/footer/result-banner non-overlap and no clipped clickable rows at widths 200/320/432/854 and heights 100/180/240/480 with multiple font heights. Reconcile pagination safely if zero rows fit.
- [x] **5. Run red, wire the screen, then verify green.** Change the controller generic to BackupListState; remove the old private one-shot LoadResult. Keep ConfigSnapshot.capture inside the worker. For backups, invoke the new loader; for safety copies retain existing list call and final snapshot. Intermediate callback applies only active/mode-matching accepted state; create rows once, update check results by version ID, and preserve page/selection. Terminal callback applies final state and completed maintenance status; failure preserves metadata but disables all recovery/deletion for that session. onGuiClosed/new load/maintenance still invalidate publication. Capture restore target before closing and never change GuiRestoreConfirm or BackupRestorer.restore authority.

After metadata readiness, draw a fixed-height checked-count header above list rows and keep that reservation after completion. Derive row rendering, pagination, hit testing and empty-state placement from one layout computation; a partially fitting row never renders or receives a click. Preserve the independent restore result banner and safety-mode behavior. Add English `Checked %s/%s backups` and Chinese `已检查 %s／%s 个备份`, plus interrupted-check text; do not add a fake byte percent.
- [x] **6. Verify integration and all tests.** Run model/loader/controller/storage/view/progress tests together, then the full test task with no filter. Inspect XML, check language key parity and `git diff --check`. Commit exact task files as `feat: show backup list before background checks complete`. Apply spec and quality reviews before Task 3.

## Task 3: Reproducible performance comparison and local delivery

**Files:** Create `tools/performance/BackupListComparison.java`, a storage-package reader bridge in the same tools folder, `tools/performance/run-backup-list.ps1`, `docs/performance/2026-10-24-backup-list-results.md`; complete `docs/verification/2026-10-23-progressive-backup-list.md`; update `README.md`, new root `CHANGELOG.md`, `build.gradle`, `src/main/java/com/rlcmj/worldbackup/WorldBackup.java` and this plan's checkboxes.

- [x] **1. Add a generated-fixture benchmark.** Use existing performance harnesses' compilation/classpath approach. The Java class belongs to the client package for access to package-private loader/controller; it creates only an explicitly named temporary directory below build/performance. Generate independent full archives and shared incremental chains for few/many targets with smaller/larger deterministic payloads. Use a real client callback queue plus real worker and loader, pump the queue from the benchmark main thread, measure nanoTime from operation start to metadata ready/client acceptance, first available target acceptance and terminal acceptance. Count actual ArchiveStore reads. The baseline uses the preserved old batch API and publishes only at completion, matching the old screen flow. Run both orders or alternate rounds to reduce cache-order bias; never flush user OS caches or claim cold-disk results.
- [x] **2. Validate the harness:** expected equal valid/error results, exact target counts and no archive-read multiplication versus batch mode. Assert initial metadata production precedes archive reads; additionally prove early client acceptance with an untimed blocking-reader check. Normal timed runs allow coalesced intermediate callbacks: tiny fixtures can legitimately reach terminal before a separate metadata tick, so record actual callback times rather than demand early client acceptance on every sample. Include realistic linear increment chains as a primary case: first valid latest target may need all archives, and must not be reported as universally faster. Abort/report invariant failures rather than emit misleading timings. Run at least three measured iterations per case after one warmup. Document machine/cache limitations, fixture sizes, timings and sample variability; report total-work effects separately from first-visible improvement.
- [x] **3. Document the feature and bump only the local build version.** README describes checking/available/error, early per-target restoration, deletion waiting, cooperative cancellation, and restored-world entry not being optimized. New root CHANGELOG adds local 1.3.0 progressive-list notes without inventing a GitHub release. Set `version = '1.3.0'` in build.gradle and matching `WorldBackup.VERSION = "1.3.0"`; no dependency changes. Verification report records baseline, task red/green runs, full suite, reviews, benchmark and no native client proof.
- [x] **4. Root performs fresh final verification:** `.\gradlew.bat @backupGradleArgs clean test build` with no test filters. Inspect all JUnit XML for totals/failures/errors/skips. Inspect JAR ZIP integrity, mcmod.info version/MC compatibility, language keys, Java class major 52, access transformer path and manifest, absence of test/performance/local-toolchain files and unexpected private data. Calculate SHA-256 and size. Audit both previously installed worldbackup JARs by exact path/hash without replacing them.
- [x] **5. Final review, fix, re-run affected and full tests after production fixes, then finish.** Obtain whole-feature spec review followed by quality review and reconcile with actual source. Record native GUI/FPS/gameplay verification as not performed; give a short user test checklist using a disposable test world. Commit exact report/documentation/version files. Keep this development branch for user testing; do not merge/push/install automatically. Final reply links local 1.3.0 JAR, explains list-first behavior and safety retention, reports actual test/benchmark evidence concisely, and clearly states uninstalled/unpublished.

## Self-review and execution status

Coverage: progressive display and explicit check state (Tasks 1–2), sorted target order/shared hidden dependencies (Task 1), bounded lossless client publication and stale cancellation (Task 1), confirmation/maintenance and fail-closed gating (Task 2), layout and localization (Task 2), generated performance evidence and artifact checks (Task 3). The stored spec remains authority; implementation details may be simplified if equivalent behavior is demonstrated by tests and documented in review.

Plan self-review completed: API names align across tasks, source ownership is isolated, baseline and red/green/final commands are defined, no implementation depends on actual user worlds or altered restore trust boundaries. The user has authorized implementation; use the current-session reviewed subagent workflow by default, without further confirmation gates between tasks.

Execution completed 2026-10-25. Task 2 is committed as `89eb358`; synthetic tools as `79e7421`, with reviewed ownership fix `e9b5ad6`. A fresh final review also prompted an explicit progressive-check/tampered-archive/actual-restore regression. Two old test failures under the resumed process's missing symbolic-link privilege were reproduced and traced to assumptions inside injected moves; test-only preflight and independent link cases fix the harness without changing restore code. Root's final clean test build succeeded (517 tests, 483 passed, 34 platform/permission skips, zero failures/errors); artifact and final ownership smoke checks succeeded. See the verification report for exact evidence, checksum, and unperformed native-client checks. Keep the branch and local test artifact; no installation or external publication.
