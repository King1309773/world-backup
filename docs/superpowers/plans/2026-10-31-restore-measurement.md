# Restore Measurement Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Measure real restore phases and observed I/O without changing recovery authority or algorithms, then publish reproducible generated-world baselines.

**Architecture:** Add an operation-local storage measurement component with immutable terminal reports, a monotonic clock and failure-isolated observers. Instrument existing boundaries and real payload streams without replacing checks or changing transaction order. A separate tool restores generated fixtures and verifies both the restored tree and original safety copy before reporting timing.

**Tech Stack:** Java 8, Forge 1.12.2/14.23.5.2860, Gradle 4.9, JUnit 4.13.2, existing cached Gson/Log4j; no new dependencies.

---

## Execution and scope

Approved umbrella design: `docs/superpowers/specs/2026-10-31-restore-io-catalog-performance-design.md`. This is package A. Package B (explicit per-task background limiter) and package C (strict streaming catalogs) receive separate implementation plans after A, and remain in scope. Continue the previously chosen current-session reviewed workflow, not a new chat or worktree.

Working directory: `E:\PCL\.minecraft\versions\RLCMJ V4.0 BETA3\world-backup-mod`, branch `feat/restore-io-catalog-performance`. Baseline `0790097`, approved-design commit `9878fa9`. Fresh preimplementation test evidence: 517 tests/31 suites, 0 failures/errors, 34 platform/permission skips, Gradle exit 0 in 1m35s. Preserve the unrelated untracked release JAR. No installed JAR/world reads or mutations other than exact read-only artifact hashes; no push/tag/release/merge.

Use `apply_patch`, stage exact owned paths, never concurrent Gradle/builds or timed benchmarks. Every Gradle shell sets:

```powershell
$env:JAVA_HOME=(Resolve-Path '.toolchains\jdk8\jdk8u504-b01').Path
$env:Path="$env:JAVA_HOME\bin;$env:Path"
$restoreGradleArgs=@('-Djava.net.preferIPv4Stack=true','-Dhttps.protocols=TLSv1.2','-Dnet.minecraftforge.gradle.test_certs=false','-Dorg.gradle.jvmargs=-Xmx3G -Dfile.encoding=UTF-8 -Dhttp.proxyHost=127.0.0.1 -Dhttp.proxyPort=9 -Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=9','--init-script','.gradle/cached-forge-tools.init.gradle','--offline','--no-daemon','--max-workers=1')
.\gradlew.bat @restoreGradleArgs test --tests '*RestoreMetricsTest' --tests '*BackupRestorerTest' --tests '*RestoreProgressTest' --tests '*ArchiveStoreSecurityTest'
```

Read exit codes and XML, not just console warnings. Known Forge metadata probe connection refusal is nonfatal when the command ultimately succeeds. Implementation workers report RED/GREEN evidence; root verifies source and XML. Spec review precedes quality review for each task.

## Responsibilities

- New `src/main/java/com/rlcmj/worldbackup/storage/RestoreMetrics.java`: operation-local phases/status/timing/observed counters, immutable report, safe observer/logging; package-private implementation and constructor seams, not global state.
- Modify `storage/BackupRestorer.java`: create one measurement per restore, instrument existing prepare/validate/rebuild/verify/protect/promote/rollback/cleanup boundaries, finalize once. Existing public overloads remain. Package-private constructor injection may accept metrics factory/clock/observer for real production-use dependency testing.
- Modify `storage/ArchiveStore.java` only as needed for per-call, failure-isolated payload read/write observers used by actual restore measurement; existing callers delegate to no-observation defaults. No retained sessions, descriptor caches, or validation/extraction algorithm changes.
- Tests: new `storage/RestoreMetricsTest.java`; extend `BackupRestorerTest.java`, `RestoreProgressTest.java`, optionally `ArchiveProgressTest.java`/`ArchiveStoreSecurityTest.java` for observed payload accounting. No test-only lifecycle methods in production.
- New `tools/performance/RestoreMeasurementBenchmark.java` (storage package to access package-private seams), `run-restore-measurement.ps1`; generated fixtures only.
- Root owns verification/performance reports and plan checkboxes; version/HUD/configuration not touched in A.

## Task A1: Failure-isolated phase metrics and real restore wiring

- [x] **1. Write failing metric and restore integration tests.** Use deterministic nano clock and immutable report collector. Establish a production-used package-private seam rather than widening restore public API. The metrics component must support the equivalent of this contract (nested names may be adapted together, not silently drift between callers):

```java
enum Phase { PREPARE, SOURCE_VALIDATE, REBUILD, VERIFY_TEMP,
    PROTECT_ORIGINAL, PROMOTE, VERIFY_FINAL, ROLLBACK, RECOVERY_DISCOVERY, CLEANUP }
enum Status { NOT_RUN, SUCCEEDED, FAILED }
// Each sample: elapsedNanos, status, archive/file/read/write counters;
// counters not observed use explicit unknown, never fabricated zero.
// One immutable terminal report per restore, total monotonic elapsed time.
```

```java
// Extend the real Fixture/InjectedMoves patterns in BackupRestorerTest.
Fixture fixture = fixture();
Chain chain = fixture.chain(true);
List<RestoreMetrics.Report> reports = new ArrayList<>();
// Construct the real restorer using the added package-private metrics dependency.
restorer.restore(fixture.gameDir, fixture.savesDir, "World1", fixture.repo, chain.v3.getId());
assertEquals(1, reports.size());
assertEquals(Status.SUCCEEDED, reports.get(0).phase(Phase.SOURCE_VALIDATE).status());
assertEquals(Status.NOT_RUN, reports.get(0).phase(Phase.ROLLBACK).status());
```

Also test observer failure before/during/after publication cannot change successful return or failure translation key/recovery arguments; malformed source never reaches protection; injected promotion failure runs original rollback checks; skipped phases are NOT_RUN, interrupted stages FAILED, cleanup recorded when attempted. Existing availability calls must not create restore metrics.

`RECOVERY_DISCOVERY` measures only the existing search for a verified manual recovery candidate, distinct from an actual rollback move. Finding a valid temporary/safety directory must not report ROLLBACK succeeded when no rollback was attempted. Successful restore with its temporary world already promoted has no outer deleteTree cleanup, so CLEANUP remains NOT_RUN rather than inventing a no-op stage.
- [x] **2. Observe RED** using the filtered command above, record missing functionality failures before implementation. Already-correct regression assertions may pass and are not counted as new red evidence.
- [x] **3. Implement the metrics component and wire existing boundaries.** Clock uses `System.nanoTime`; wall clock safety names unchanged. Prefer focused instrumentation helpers/decorator over duplicating transaction code. Safe accounting observers cannot become security authorities. Freeze report collections and finalize once even on source failure or rollback preservation. Include partial stages, report unknown work explicitly, and avoid reporting guessed byte counts from catalog sizes as actual I/O.
- [x] **4. Wire actual payload accounting where observed.** Per-call observer for `readDescription`/`extract` reports actual uncompressed input reads, writes and completed files; repeated extraction validation is counted as repeated reading, not collapsed. Archive completion is counted after real checks. File-tree hash reads may use existing actual progress increments; unavailable counters remain unknown. Never skip CRC/hash checks or alter unsafe-path/attribute validation. Preserve default ArchiveStore behavior for backup/list callers.
- [x] **5. Verify GREEN** with metrics/restorer/progress/security tests, parse XML, inspect no config/runtime/GUI/restore authority changes, `git diff --check`; commit exact runtime/test paths as `feat: measure restore phases without changing recovery semantics`. Obtain spec then quality approval before Task A2; fix important findings and re-run affected tests.

## Task A2: Reproducible generated restore benchmark

- [x] **1. Add a storage-package harness and runner.** Runner follows `run-backup-list.ps1` JDK/cache classpath compilation, no Gradle invocation and no Minecraft imports. Java main accepts only a dedicated output root below repository `build/performance`; creates its own `restore-measurement-*` directory and never discovers user worlds. Fixture generation and verification are excluded from measured restore interval.

```java
long started = System.nanoTime();
Path restored = restorer.restore(game, saves, "World1", repository, targetId);
long elapsed = System.nanoTime() - started;
// Outside timing: assert final paths and SHA-256, original safety contents,
// report exactly once, phase statuses, no unintended temp tree retained.
```

- [x] **2. Cover six generated cases:** independent full; base plus two deltas; base plus ten deltas; one 8 MiB random file rewritten through five deltas; 2048 small 1 KiB files; deletion then reappearance through two deltas. Fixed random seed, valid real CatalogStore/ArchiveStore fixtures, same original-world content each run. Print archive/final sizes, chain/file counts and correctness digest. Use small bounded heaps and release per-run reports/trees.
- [x] **3. Validate untimed failure cases:** corrupt hidden dependency rejected with original preserved; injected promotion failure exercises safe rollback with expected recovery status. Assert error keys and actual preserved content, not just thrown exceptions. A harness failure aborts timings with nonzero exit. No JUnit assumptions swallowed inside callbacks.
- [x] **4. Run one warmup and three measured restores per case.** Print raw per-phase durations/status/work counters, outer elapsed, report total, and median/min/max. NOT_RUN/unknown use explicit labels. Normal baseline does not claim old/new speedup: only the current unchanged algorithm is measured. No concurrent build/client/benchmark, no cache flush.
- [x] **5. Exact owned-path cleanup.** Validate canonical absolute root and target containment, no symlink/junction traversal, no recursive deletion of shared roots. Synchronous harness is preferred; if workers exist prove termination before cleanup. Cleanup failure reports exact retained fixture and exits nonzero. Commit exact tool paths as `perf: benchmark generated restore stages and IO` after self-check and spec/quality reviews.

## Task A3: Evidence and next-package handoff

- [x] **1. Root independently reads raw results, measured row counts, source changes and XML.** Archive full raw output outside `build` using apply_patch; create `docs/performance/2026-10-31-restore-measurement-results.md` and `docs/verification/2026-10-31-storage-performance.md`. Report baseline phases and observed rereads, warm-cache/generated limitations, failures and skips truthfully.
- [x] **2. Record no unapproved recovery rewrite.** Identify measured optimization candidates with evidence; if they change source checks/selective extraction/reconstruction/transactions, hold them for user-confirmed separate design. This gate does not block packages B/C, which are already approved.
- [x] **3. Plan B independently.** Map explicit per-task limiter through `BackupCoordinator.BackupContext`, `BackupRepository`, per-call ArchiveStore bulk I/O, config and languages. Keep publication/rollback/paused-world/EXIT/list/actual restore unlimited; default 0, integer MiB/s 0..1024, 64 KiB max burst, 50 ms cancellation checks. Then plan C for direct strict streaming model parsing, raw lexical boundary checks, unknown-field strict skipping, same decoded-character/depth limits and differential error tests. Each package independently reviewed/measured; final full suite and clean audited local JAR only after all approved changes.
- [x] **4. Keep branch/local checkout; no installation/publication.** Continue B/C in the same session using the reviewed workflow; do not ask for a redundant execution choice because the user already selected it in this conversation. If external authority or a genuinely different recovery algorithm is needed, stop only that extra change and ask.

## Self-review

Spec A covered by A1/A2/A3; B/C explicitly separate next plans, not marked implemented. Counter unknown/status distinctions, monotonic timing, observer isolation, real integrity verification, repeat work counts, safe ownership, raw evidence and cache limitations all have test/tool steps. No config/version change or recovery optimization is hidden in measurement. Plan execution status remains unchecked until verified.
