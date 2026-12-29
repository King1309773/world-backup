# SDD ledger — plan: docs/superpowers/plans/2026-12-29-v1.12.0-safety-copy-restore-and-hardening.md

## Pre-flight interface scan
- Task 1 -> Task 2: `SafetyCopyStore.restore(Path gameDir, Path savesDir, String worldId, Path repository, String copyName, ProgressSink progress)` produced in Task 1, consumed in Task 2 by `GuiBackupManager` via `coordinator.requestRestore(...)`. Consistent.

- Task 1: verified full offline suite (`SafetyCopyStore.restore` transactional staging + swap, uniform Windows `0x400` reparse-point checks in `PackCompactor` and `BackupManagerListLoader`, version bump to `1.12.0`).
- Task 2: verified full offline `clean test build` (`GuiBackupManager` `[Restore Safety Copy]` side-by-side button + `GuiYesNo` + `requestRestore`, `GuiBackupDetails` seconds disambiguation, symmetric lang keys, `README.md`, `CHANGELOG.md`).
