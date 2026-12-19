# World Backup 1.6.0 — Packfile Chunk-Level CAS & Skip-When-Unchanged Implementation Plan

> **For agentic workers:** Implementing task-by-task on branch `feat/1.6.0-chunk-cas-and-skip-unchanged` created from `main` (`3ec33bf`).

**Goal:** Add pure-Java self-indexed Packfile CAS for byte-exact `.mca` chunk-level deduplication with crash-safe GC/compaction, plus semantic skip-when-unchanged for automatic backups.

**Architecture:** All new CAS, `.mca` codec, compaction, and semantic change detection logic lives in `com.rlcmj.worldbackup.storage` (respecting `ArchitectureBoundaryTest`). Minimal enums, optional catalog metadata fields, and `BackupResult.skipped` live in `core`; config toggles live in `config`; coordinator messaging lives in `runtime`.

**Tech Stack:** JDK 8, Forge 1.12.2 (14.23.5.2860), Gson, Minecraft NBT, JUnit 4.

**Spec:** `docs/superpowers/specs/2026-12-19-chunk-cas-and-skip-unchanged-design.md`

## Tasks
- [x] Task 0: Create feature branch and commit spec & plan docs.
- [ ] Task 1: Core model (`BackupStorageFormat`, format-3 `BackupCatalog`/`BackupVersion`, `BackupResult.skipped`), config toggles, bilingual lang keys.
- [ ] Task 2: Format-3 `StrictCatalogReader`, `CatalogStore`, `RetentionPlanner`, `BackupManagerService`.
- [ ] Task 3: Byte-exact `AnvilRegionCodec` (`.mca` split & reconstruct).
- [ ] Task 4: Self-indexed `PackStore` (`.wbpk`) & verified `CasRecipeStore` (`.wbsnap.gz`).
- [ ] Task 5: Crash-safe `PackCompactor` (GC, fragmentation compaction, small-pack merge).
- [ ] Task 6: Semantic `ChangeDetector` (volatile `level.dat` / `stats/*.json` / `.mca` normalization).
- [ ] Task 7: Wire CAS publishing, sparse staging & skip-unchanged into `SnapshotPlan`, `BackupRepository`, `BackupCoordinator`.
- [ ] Task 8: CAS restore, progressive availability validation & `BackupListState` compatibility.
- [ ] Task 9: Full offline Gradle build & isolated Forge 1.12.2 real-client smoke verification.
