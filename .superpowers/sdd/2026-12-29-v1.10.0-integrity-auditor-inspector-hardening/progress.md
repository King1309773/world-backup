# SDD ledger — plan: docs/superpowers/plans/2026-12-29-v1.10.0-integrity-auditor-inspector-hardening.md

## Pre-flight interface scan
- Task 1 -> Task 2: `WorldZipExporter` corrupt-pack isolation vs `RepositoryIntegrityAuditor` — independent classes sharing `PackStore.openIndex`. No conflict.
- Task 2 -> Task 3: `BackupManagerService.auditIntegrity(...)` and `RepositoryIntegrityAuditor.AuditReport` produced in Task 2, consumed in Task 3 (`GuiBackupDetails` `[Deep Verify]` button). Consistent.
