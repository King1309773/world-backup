# Task-Scoped Background IO Limit Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Offer optional bounded background backup throughput without delaying paused-world staging, EXIT backup, active restores or transaction-critical publication/recovery.

**Architecture:** A pure Java task-owned limiter is captured with configuration and explicitly passed through non-EXIT preflight and detached backup work. Bulk payload and fingerprint loops consume one shared logical-byte budget; existing overloads delegate to unlimited defaults. The existing repository serialization mutex remains held during background work by explicit user approval; commit/rollback/coordination critical sections remain unthrottled.

**Tech Stack:** Java 8, existing Forge config annotations and bilingual resources, JUnit4, existing cached build; no dependencies.

---

## Context and scope

Package B of confirmed umbrella design `2026-10-31-restore-io-catalog-performance-design.md`. User additionally accepted keeping repository serialization during waits after root found `BACKUP_LOCK` encloses preflight/create. This is not permission to weaken locking or reorder backup transactions. Use current directory/branch, no worlds/install/push/tag/merge. Root owns docs; preserve pre-existing release JAR.

Run Gradle serially with Java8 and exact cached/offline arguments from `2026-10-31-restore-measurement.md` (`$restoreGradleArgs`). No benchmark timing overlaps builds. Preserve package A metrics APIs and observed read/write counts while adding per-call limiter parameters; neither observer failure nor missing metrics may bypass throttling/security.

## File responsibilities

- New `core/BackgroundIoLimiter.java`: unlimited or bounded token/time budget, 64KiB max burst, 50ms max individual waits, monotonic clock and injectable waiter for deterministic tests. Independent of Minecraft/logging/transactions.
- Config `config/WorldBackupConfig.java`, `ConfigSnapshot.java`: integer `backgroundIoLimitMiBPerSecond` default0, clamp0..1024 in snapshot and annotate config range; immutable per-task capture/getter. No other config default changes.
- `runtime/BackupCoordinator.java`: explicit limiter in BackupContext/BackupJob; create at capture once based on trigger+captured config, share from background preflight to detached backup, EXIT unlimited. Existing constructors and fake-runtime paths retain unlimited defaults. No staging/freezing/release/shutdown ownership rewrite.
- `storage/BackupRepository.java`, `SnapshotChain.java`, `SnapshotDependency.java`, `SnapshotScanner.java`, `ArchiveStore.java`: explicit overload propagation to actual background bulk reads/hashes/archive inputs/verification. Default existing callers unlimited. Preserve `BACKUP_LOCK` and public compatibility.
- `assets/worldbackup/lang/en_us.lang`, `zh_cn.lang`: config label/comment describing logical MiB/s/default0/critical exclusions and timeout tradeoff; no HUD changes.
- Tests new `core/BackgroundIoLimiterTest.java`, extend config/runtime/storage tests plus new integration-focused `storage/BackgroundIoIntegrationTest.java` as useful. Root reports behavior/evidence in verification/README.

## Task B1: Deterministic limiter and config

- [x] **1. Write RED tests for API and config capture.** Define these production APIs, with package-private clock/wait seams:

```java
public static BackgroundIoLimiter unlimited();
public static BackgroundIoLimiter fromMiBPerSecond(int rate);
public void acquire(long logicalBytes, BackupCancellation cancellation)
    throws java.io.InterruptedIOException;
```

```java
// Fake monotonic clock advances only in fake waiter, real limiter algorithm.
limiter.acquire(1024L * 1024L, cancellation);
assertTrue(clock.elapsedNanos() >= 937_500_000L); // <=64KiB initial burst at 1MiB/s
assertTrue(waiter.maxWaitNanos() <= 50_000_000L);
```

Test default0 no waits, clamp negatives/above1024, zero work, large byte requests broken into bounded chunks/no overflow, idle credit bounded, cancellation during wait, thread interrupt retained, task budgets independent, single task phase sharing. Assert config capture remains unchanged when static config later mutates; old config files default0. Restore all static config after tests.
- [x] **2. Run RED:** `test --tests '*BackgroundIoLimiterTest' --tests '*ConfigSnapshotTest'`; record new missing capability failures.
- [x] **3. Implement one explicit budget.** Use System.nanoTime/short sleeps in production, no busy loop. Limited path checks cancellation before/after every wait and charge; interrupted waiter reasserts interrupt before InterruptedIOException. Unlimited default avoids voluntary waits and preserves legacy callers' cancellation policy. Budget math uses bounded chunks and long arithmetic, no unbounded idle credit. If invalid direct factory rate is normalized, document same clamp as snapshot.
- [x] **4. Add captured setting + bilingual text.** Use existing Forge annotations:

```java
@Config.RangeInt(min = 0, max = 1024)
@Config.LangKey("worldbackup.config.background_io_limit")
public static int backgroundIoLimitMiBPerSecond = 0;
```

Snapshot stores `Math.max(0, Math.min(1024, value))`; expose getter, preserve existing constructors/callers through default0 overloads as required by tests. Labels/comments make clear logical stream throughput, not aggregate physical disk or CPU/FPS cap. Full low rate may hit existing30min timeout, which remains unchanged.
- [x] **5. GREEN + commit exact files** `feat: add captured background IO budget configuration`; inspect XML/language parity and whitespace. Spec then quality review before B2.

## Task B2: Explicit background wiring and protected exclusions

- [x] **1. Write failing integration tests before wiring.** Inject deterministic limited budget through actual repository/ArchiveStore pipeline. Generate real full+incremental backups and record waiter calls/charged amounts. Verify actual read/hash loops consume it in non-EXIT preflight, detached scan/hash, compression input, archive readback and prepublication archive fingerprint. Default old overloads/list/restore/EXIT remain unlimited. Config changes after context capture do not change active task's budget.

```java
// Use existing runtime fake scheduling and real repository fixtures.
assertSame(capturedBudget, preflightBudget);
assertSame(capturedBudget, jobBudget);
assertEquals(0, waitsDuringPausedStage);
assertEquals(0, waitsDuringPublicationAndRollback);
```

Tests must exercise production-used seams, not assertions on disconnected fake Runtime fields alone. Include cancellation during limited hashing/archive write and assert old index/restore points remain, temporary output cleanup occurs, shutdown joins active worker before EXIT. No JUnit assumptions in injected move callbacks.
- [x] **2. Propagate budget explicitly.** Add overloads with budget last, default wrappers delegate unlimited. BackupContext/BackupJob own shared object; ensure EXIT uses unlimited even if reusing a snapshot from a cancelled non-EXIT task. Never put limiter in global ArchiveStore state or ThreadLocal. Do not throttle list availability or user restore via common default helpers.
- [x] **3. Charge logical streaming work exactly once per pass.** Archive input compression reads, verification payload reads, detached file hash reads and dependency fingerprint reads charge actual processed chunks. Compression output is not charged again for the same transfer; a distinct verification pass charges again. Catalog/manifest metadata, attributes/paths and small JSON writes remain unmetered. Document total physical disk work may differ.
- [x] **4. Exclude publication and critical areas structurally.** Preserve repository serialization while waiting (user-approved), but pass unlimited to `publishVerified`/rollback copies/index publication guards and cleanup. Do not accidentally throttle `revalidatePlan` invoked INSIDE CatalogStore publication guard: it must use unlimited there, even when the same helper is limited during ordinary background preflight/revalidation. ArchiveBaseline checks before publication may be limited; publication/rollback checks/copies are not. Paused snapshot scanner/copy/release never receive a limited budget.
- [x] **5. Run focused config/core/runtime/repository/archive tests then full test**, parse XML and inspect no restore algorithm/HUD changes. Commit exact files `feat: limit background backup IO without throttling critical stages`; spec then quality reviews, fix issues/re-run. Record unthrottled publication may temporarily exceed configured logical rate.

## Task B3: Evidence and next package

- [x] Use generated data to compare unlimited versus a positive rate without concurrent Gradle, prove output/catalog equality and observed elapsed/charged bytes. Deterministic tests are primary rate evidence; wall-clock samples are illustrations, not CPU/FPS guarantees. Include cancellation ownership/cleanup checks.
- [x] Root records exact limits, config count/key parity, default0, excluded stages, fixed-task capture, repository queue tradeoff and unchanged timeout in README/verification. Do not claim pause or actual restore got faster due to a limiter that intentionally does not affect them.
- [x] Proceed to approved package C plan `2026-10-31-streaming-catalogs.md`, then final combined fresh clean build/audit/local artifact. No extra user gate unless requirements expand or a real blocker emerges.

## Self-review

Configuration/default/range, logical units, bounded waits/bursts, cancellation, operation ownership, real IO propagation and every exclusion in the design matrix have explicit tests/steps. Repository mutex waiting is deliberately retained by confirmed exception, not a silent weakening of the original design. Publication guard revalidation is explicitly excluded to prevent an indirect wait. No scheduler/timeout/restore trust boundary change is hidden in this package.
