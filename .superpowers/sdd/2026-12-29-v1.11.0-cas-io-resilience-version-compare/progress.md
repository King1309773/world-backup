# SDD ledger — plan: docs/superpowers/plans/2026-12-29-v1.11.0-cas-io-resilience-version-compare.md

## Pre-flight interface scan
- Task 1 -> Task 2: `PackStore.PackReadSession` (`readBlob`, `readBlobWithFailover`, `readRawStored`), `PackStore.PackIndex.locateAll(sha256)` produced in Task 1, consumed in Task 2 across `BackupRestorer`, `WorldZipExporter`, `PackCompactor`, and `RepositoryIntegrityAuditor`. Consistent.
- Task 2 -> Task 3: Storage layer and client UI layer strictly decoupled; `GuiBackupDetails` consumes `List<BackupVersion>` from `GuiBackupManager` without touching storage internals. Consistent.

- Task 1: verified full offline suite (`PackStore.PackReadSession` LRU-bounded channels, reusable `Deflater`/`Inflater`/`MessageDigest`, `PackIndex.locateAll` failover, Windows `0x400` reparse-point checks, and version bump to `1.11.0`).
- Task 2: verified full offline suite (`PackReadSession` + failover wired into `BackupRestorer`, `WorldZipExporter`, `PackCompactor`, and memory-bounded `RepositoryIntegrityAuditor`).
- Task 3: verified full offline `clean test build` (`GuiBackupDetails` any-version baseline comparison + `Left`/`Right` keys + legacy parent/base chain metadata, `GuiBackupManager` top-button clearance, symmetric lang keys, `README.md`, `CHANGELOG.md`).
