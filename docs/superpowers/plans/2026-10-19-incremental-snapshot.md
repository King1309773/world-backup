# Compression and Sparse Snapshot Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Configure archive compression and avoid copying unchanged files during eligible incremental snapshot pauses without weakening restore correctness.

**Architecture:** Immutable per-backup configuration and preflight plan; explicitly sparse staging produces inherited fingerprints plus copied candidates. Repository validates the bound parent and merges the staged manifest before using existing ZIP/retention transactions. No on-disk format change.

**Tech Stack:** Java 8, Forge 1.12.2 / 14.23.5.2860, Gradle 4.9, JUnit 4.13.2, Java NIO and ZIP.

## Build/test command

Use the existing `.toolchains/jdk8/jdk8u504-b01`, and the ignored `.gradle/cached-forge-tools.init.gradle` local cache shim. Do not modify build repositories. For each test filter replace `--tests '*NameTest'` below; for final verification use `clean test build` with no filter.

```powershell
$env:JAVA_HOME=(Resolve-Path '.toolchains/jdk8/jdk8u504-b01').Path
$env:Path="$env:JAVA_HOME/bin;$env:Path"
.\gradlew.bat '-Djava.net.preferIPv4Stack=true' '-Dhttps.protocols=TLSv1.2' '-Dnet.minecraftforge.gradle.test_certs=false' '-Dorg.gradle.jvmargs=-Xmx3G -Dfile.encoding=UTF-8 -Dhttp.proxyHost=127.0.0.1 -Dhttp.proxyPort=9 -Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=9' --init-script .gradle/cached-forge-tools.init.gradle test --tests '*NameTest' --offline --no-daemon --max-workers=1
```

### Task 1: Compression and configuration (isolated implementation)

Files: new `src/main/java/com/rlcmj/worldbackup/core/CompressionProfile.java`; modify `config/WorldBackupConfig.java`, `config/ConfigSnapshot.java`, `storage/ArchiveStore.java`, dual `assets/worldbackup/lang/*.lang`; new `storage/CompressionProfileTest.java`, update `config/ConfigSnapshotTest.java` and configuration GUI test when needed.

- [x] Write tests asserting new fields/defaults and snapshot immutability, and archive roundtrips at every profile. Observe missing-feature RED before implementing.
- [x] Add FAST/BALANCED/SMALL mapping with `getLevel()` returning `Deflater.BEST_SPEED`, `DEFAULT_COMPRESSION`, and `BEST_COMPRESSION`. Config defaults: `compressionProfile = BALANCED`, `incrementalSnapshotEnabled = true`.
- [x] Retain old `ArchiveStore.write(..., BackupCancellation)` behavior and delegate to a new overload ending `(BackupCancellation cancellation, CompressionProfile profile)`. Set ZIP level once before entries; do not alter existing publication/checking code.
- [x] Capture both fields in `ConfigSnapshot`; getters `getCompressionProfile()` and `isIncrementalSnapshotEnabled()`. Provide bilingual help that compression affects background archive cost, not save/freeze duration.
- [x] Run new and affected tests GREEN, self-review diff, commit only owned files. Review spec first, then quality before Task 2.

### Task 2: Bound repository plan and sparse stager

Files: `storage/BackupRepository.java`, new focused plan/input classes as needed; `runtime/WorldSnapshotController.java`, `runtime/SnapshotMetrics.java`, `runtime/SnapshotTimings.java`; new storage/runtime tests.

- [x] Write RED tests: full backup then sparse changes to one file, new file and deletion; restored manifest must retain untouched parent file, exclude deletion, and include changed bytes. Sparse root must physically omit inherited file. Also test no-change, metadata-only, empty file and rename.
- [x] Add immutable, defensively copied preflight plan carrying selected parent manifest/identity and effective mode; bind to canonical repo/world/config and one observed catalog state. Chain validation must accept and check cancellation.
- [x] Extend staging with optional plan/inherited manifest; preserve legacy full-stage overload. Inspect all entries and validate inherited source entries before/after staging. Stage only candidates; metrics count total/copied/reused bytes separately; disk space uses actual copied bytes plus headroom. Do not hash all unchanged live bytes inside the pause.
- [x] Repository sparse entry point receives complete inherited fingerprints + freshly scanned staged candidates and verifies coverage; build `new SnapshotManifest(inherited.getFiles())`, then `put` every scanned candidate. Deleted files are excluded from inherited by the live inventory. Enforce same selected parent/catalog and no missing required payload before calling existing ZIP write/retention.
- [x] Full fallback before sparse stage is allowed; stale/corrupt dependency after sparse stage must fail with a clear error and preserve the old index. No implicit full scan or rebase of partial input.
- [x] Test malformed sparse input, stale catalog/parent mutation, cancellation during chain reads, missing archives, junction swaps, source mutation, disk-space and partial cleanup. Run affected tests GREEN and commit. Review spec then quality.

### Task 3: Runtime preflight and lifecycle integration

Files: `runtime/BackupCoordinator.java`, `runtime/WorldSnapshotController.java` only for handles needed; `runtime/BackupCoordinatorTest.java` plus focused integration tests.

- [x] Write RED tests proving preflight runs before prepare without blocking server task; watchdog/preflight failure prevents prepare; late preflight cannot schedule after timeout/shutdown; EXIT waits/declines if preparation still owns work.
- [x] Add default no-op runtime preflight hooks to preserve old test runtimes. Attach immutable context to active backup and count preflight worker completion in shutdown/cleanup barriers. A safe state transition claims ownership before submission and completes barriers on submission failure or queued cancellation.
- [x] Minecraft runtime captures config, world identity and path safely; validates repository chain on worker; server prepare continues only after preflight, then sparse stage on staging worker, then release, archive on worker. Job receives the same config/profile/plan used by stage. Legacy EXIT conservatively full-stages and uses selected compression.
- [x] Test toggle OFF, all modes and baseline rotation, no-change incremental, config edit mid-backup, cancellation before/during/after prepare and stage. Preserve all existing coordinator tests.
- [x] Run complete suite GREEN and commit runtime changes. Independent final spec then security/quality review, addressing all important findings.

### Task 4: Measured acceptance and local artifact

Files: new `tools/performance` benchmark and runner if needed, `docs/performance/2026-10-19-incremental-results.md`, README, `build.gradle`, `WorldBackup.java` version only.

- [x] Generate deterministic datasets only in a fresh task-owned temporary subdirectory below `build/performance`; record cleanup result. Alternately measure full and sparse stage on the same dataset with 0%, low and high file changes, recording copied/reused bytes and raw stage timings. Report preflight validation separately rather than hiding it.
- [x] Benchmark FAST/BALANCED/SMALL write cost and output bytes on the same representative generated input, verifying archive content at each setting; do not promise real-client FPS or exact game-pause gain.
- [x] Set local development version to 1.1.0, update config/default/limitation documentation and measured results. Do not change v1.0.0/v1.0.1 release assets, tags, installed mods or user worlds.
- [x] Fresh `clean test build`; read XML totals and every failure. Audit JAR metadata, language strings, access transformer, no tests or local paths. Hash final JAR, confirm clean tracked diff, commit and hand off artifact path with honest manual-test limits. No GitHub publication without a later request.

### Review correction: final index publication boundary

Files: `storage/CatalogStore.java`, `storage/AtomicFiles.java`, `storage/BackupRepository.java`, new `storage/SnapshotPublicationTest.java`.

- [x] Observe RED with real `AtomicFiles` when a parent archive changes after index serialization, and when an external index changes after rollback-copy creation but before publication.
- [x] Add a planned-save validation hook invoked by the final publication guard, after serialization and before the target move. Keep old save overloads unchanged, preserve original backup error semantics and cleanup diagnostics, and retain responsive cancellation during validation.
- [x] Mark whether the actual target move has started. Guard rejection before that point cleans only task-owned temporary/backup files, never overwrites or deletes an externally current target. Actual move attempts still retain cancellation rollback.
- [x] Verify both existing-target and initially-absent-target rejection, real parent/index changes, late cancellation, and all prior atomic/rollback tests. Recheck independent specification and quality review before final clean build.

### Final-build correction: cached Windows enumeration attributes

Files: `runtime/WorldSnapshotController.java`, `runtime/WorldSnapshotControllerTest.java`.

- [x] Investigate two intermittent first-directory verification failures from the clean suite; confirm the cached `FindData` attribute path in the bundled JDK sources and observe the focused rerun passing.
- [x] Add deterministic real-filesystem stale-directory/file attribute tests and observe both fail before the fix.
- [x] Refresh NOFOLLOW attributes at capture, retain expected type/realpath validation and cross-query identity checks, and aggregate bytes from the captured fresh size. Keep later directory/file verification unchanged.
- [x] Observe replacement-identity tests RED, then pass the complete affected suites and independent narrow quality review. Repeat sparse measurements after the scan change and run a fresh complete build.

### Final compatibility correction: duplicate IDs at the EXIT/full entry point

- [x] Observe RED for duplicate version IDs through the legacy EXIT writer in every archive mode, asserting unchanged index, referenced archive, unreferenced archive and repository file count.
- [x] Require unique catalog IDs after identity validation and before any cleanup or publication, matching normal preflight. Verify the new regression and existing repository tests, then recheck the narrow specification finding before final build.
