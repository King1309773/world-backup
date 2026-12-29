# SDD ledger — plan: docs/superpowers/plans/2026-12-29-v1.10.0-integrity-auditor-inspector-hardening.md

## Pre-flight interface scan
- Task 1 -> Task 2: `WorldZipExporter` corrupt-pack isolation vs `RepositoryIntegrityAuditor` — independent classes sharing `PackStore.openIndex`. No conflict.
- Task 2 -> Task 3: `BackupManagerService.auditIntegrity(...)` and `RepositoryIntegrityAuditor.AuditReport` produced in Task 2, consumed in Task 3 (`GuiBackupDetails` `[Deep Verify]` button). Consistent.

- Task 1 (`cbb7c05`): verified full offline suite (`62` suites, `752` tests, `714` passed, `38` skipped, `0` failures, `0` errors). Completed corrupt-pack isolation in `WorldZipExporter`, all 10 `v1.9.0` deferred hardening fixes, and version bump to `1.10.0`.
- Task 2 (`8eef78c`): verified full offline suite (`63` suites, `755` tests, `717` passed, `38` skipped, `0` failures, `0` errors). Added `RepositoryIntegrityAuditor`, `BackupManagerService.auditIntegrity`, `/worldbackup verify`, and symmetric lang keys.
