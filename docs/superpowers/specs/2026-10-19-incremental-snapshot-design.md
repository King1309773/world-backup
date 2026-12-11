# Configurable compression and sparse incremental snapshots

User approved the design on 2026-10-19 and chose a new branch in the existing checkout. Baseline: v1.0.1 / 68a22bd. Existing untracked release JAR is preserved. No installation, remote push, or GitHub release is authorized by this implementation request.

## Compression

Add `compressionProfile`: FAST (Deflater.BEST_SPEED), BALANCED (Deflater.DEFAULT_COMPRESSION; default, preserves 1.0.1), SMALL (Deflater.BEST_COMPRESSION). Capture it once per backup. Apply the selected level only to new ZIP writes; no schema change or recompression of old archives. Add Chinese and English configuration labels/help. No throttling or concurrency controls in this iteration.

## Sparse incremental staging

Add `incrementalSnapshotEnabled`, default true. Disabled, FULL, OVERWRITE, missing parent, incompatible chain and scheduled baseline rotation retain full staging. When eligible, validate the existing parent chain in the background before the server save/freeze interval, and bind the validated parent/catalog/repository identity to one backup plan.

Once the server has saved/flushed and is waiting, enumerate the complete source tree under existing path/junction rules. Compare each file's size and millisecond mtime with the validated parent manifest, as in the existing metadata reuse policy. Stage only new/changed files. Keep an explicit manifest of inherited files and the complete observed path set; absent inherited files are real deletions, not missing staged data. Check identity/size/mtime before and after copying and for inherited source entries before releasing the world. No hard links, live-source reads after release, native snapshots, or persistent full-world cache.

Tree enumeration may return cached Windows metadata. Establish each captured entry using fresh NOFOLLOW attributes, preserving the enumerated type and checking any usable file key across the refresh; when keys are unavailable, reject a changed creation time. Aggregate inventory sizes from the same fresh capture. Later directory mtime and file metadata checks remain mandatory; refreshing observations must not silently adopt an entry replacement after enumeration opened an older directory stream.

The repository must accept an explicitly typed sparse input, merge inherited fingerprints with freshly hashed staged candidates, and ensure any archive payload requested by diff planning is actually staged. It must never pass the sparse root through the old full-scan entry point or silently choose a different parent/full archive after release. Revalidate plan/catalog/dependency identity and validity before publishing; a stale or damaged sparse plan fails closed, leaving old recovery points intact. A later request can obtain a fresh full plan. Missing/broken parents discovered before staging fall back to full staging. A globally corrupt catalog (including duplicate version IDs) must instead be rejected before freezing: appending a fresh full version does not repair an invalid catalog and could publish an unrestorable point. Cancellation must propagate through chain validation, not be swallowed as a reason to fall back.

The preparation phase is owned by the existing backup arbitration/watchdog before any worker submission. A timeout or shutdown must prevent late scheduling, concurrent EXIT access, or worker access to a deleted snapshot. Normal backup preflight runs off the server thread; EXIT is already stopping the world and can conservatively use full staging without a new async preflight. Capture config once and use the same config for preflight, staging, job creation, and compression.

Each planned `SnapshotInput` must carry its exact originating plan identity. Equivalent fresh plans are not interchangeable after staging. Both preflight and commit-time catalog parsing must receive the cancellation token. After writing the temporary catalog and preparing rollback material, revalidate the selected catalog/dependency content stamps in the actual final publication guard, before replacing the target index; a check before serialization alone is insufficient. Rejecting the guard before a move must not restore a stale `.bak` over an externally changed index or delete an index that appeared externally. Rollback remains required after an actual move attempt. Preserve the original `BackupException` and any cleanup diagnostics.

## Compatibility and observability

Keep catalog/archive format version and normal parent/retention semantics unchanged; 1.0.1 restore remains able to read new ZIPs. Preserve all original APIs where useful to old tests/callers. Add log metrics for copied/reused files and bytes and preflight duration. Do not claim FPS or complete game-pause improvement from synthetic staging measurements. The size/mtime collision limitation remains documented.

## Acceptance

- All compression modes produce validated, restorable archives with identical file bytes; default matches old compression behavior.
- Initial/full/overwrite/baseline rotation/broken chain and disabled optimization do not use sparse staging.
- Add/change/delete/rename/empty-file/no-change sequences reconstruct exactly; metadata-only changes, source mutation, stale plans, path swaps, missing dependencies, cancellation and space checks fail safely.
- No sparse publication can silently rebase or lose inherited files. Retention keeps needed hidden dependencies.
- Existing prepare/stage/archive cancellation, watchdog, shutdown and EXIT arbitration tests remain passing, with preflight-specific races tested.
- Compare full versus sparse staging on the same generated dataset for low-change and high-change workloads, separately report preflight/staging/archive cost, and provide raw durations and bytes. Generate no data inside user worlds.
- Fresh Java 8 test/build, JAR version/resources/content audit, and independent spec/security reviews before handoff. Build as local 1.1.0; do not alter installed 1.0.1 or public releases.
