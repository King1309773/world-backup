# Compression and incremental staging measurements

## Scope

Measured on 2026-10-19 using the project's Temurin Java 8u504, Windows and local E: storage. This report covers generated data only. Tools create a fresh sandbox below `build/performance`, do not open user worlds, and print cleanup results. Three rounds rotate the profile execution order. Cache, background activity, antivirus and CPU contention are not isolated, so timings are descriptive samples, not statistically established guarantees. No actual Minecraft/FPS verification is claimed.

## Compression profiles

`tools/performance/run-compression.ps1` generates 64 files totaling 64 MiB per case. Mixed entropy contains 22 random files and 42 files made of repeating random 4 KiB blocks; the second case is random-only. Neither is a real region/NBT dataset. Source manifest hashing is outside the timer. The timed production `ArchiveStore.write` includes compression, archive read-back validation, authenticated publication, and related I/O, rather than compression CPU alone. Each output is then independently read and validated again outside the timer.

| Case | FAST median ms | BALANCED median ms | SMALL median ms | FAST bytes | BALANCED bytes | SMALL bytes |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| mixed entropy / 64 MiB | 2256.742 | 2449.410 | 2445.656 | 23660705 | 23538644 | 23538634 |
| random / 64 MiB | 4266.534 | 4522.828 | 4375.755 | 67141530 | 67141352 | 67141342 |

FAST's median total write/verify/publish time was 7.9% lower for mixed entropy and 5.7% lower for random data in these three samples. Individual sample ranges overlap; do not promise that every backup will be faster. For the mixed input FAST used about 0.52% more bytes than BALANCED. SMALL saved only 10 bytes compared with BALANCED in these fixtures; stronger compression is not guaranteed to offer meaningful savings or take longer on every run. BALANCED preserves the previous Java ZIP default and remains the default setting.

### Raw compression times (ms)

| Case | Round | FAST | BALANCED | SMALL |
| --- | ---: | ---: | ---: | ---: |
| mixed | 1 | 1550.527 | 2449.410 | 2438.699 |
| mixed | 2 | 2256.742 | 2451.527 | 2513.272 |
| mixed | 3 | 2330.324 | 2424.809 | 2445.656 |
| random | 1 | 4266.534 | 4522.828 | 4375.755 |
| random | 2 | 3136.160 | 4388.324 | 4386.530 |
| random | 3 | 4524.975 | 4611.199 | 3749.287 |

All 18 outputs reported `verified=true`, and final cleanup reported `compression_cleaned=true`.

## Sparse incremental staging

`tools/performance/run-incremental.ps1` uses a fresh 72 MiB world per scenario: 64 files of 1 MiB and 512 files of 16 KiB (576 files total). A valid full base is created before changing 0, 5, or 576 files. Selected files keep their size but have one byte flipped and their modification time advanced. Five files are 0.87% of the file count; all five selected files happen to be small (80 KiB total), not 1% of the world bytes.

These compare **full versus sparse staging in the same final 1.1.0 snapshot implementation**, not historical 1.0.1 binary timings. Measurements below were repeated after the cached Windows attribute correction. The later duplicate-ID rejection at the legacy EXIT/full entry point does not affect these timed staging/planned-transaction paths; full baseline creation is untimed. Three rounds alternate full→sparse, sparse→full, full→sparse against the same source data. Generation, base creation, parent-chain preflight, cleanup, archive creation and restore are excluded from the stage timer. A fake server performs no real Minecraft save/flush, so stage time cannot be equated with the complete real-world pause. Physical staged file counts and sizes are asserted, not inferred from log metrics.

| Changed files | Full stage median ms | Sparse stage median ms | Sparse preflight median ms | Full staged bytes | Sparse staged bytes |
| --- | ---: | ---: | ---: | ---: | ---: |
| 0 / 576 | 2252.650 | 862.257 | 1819.002 | 75497472 | 0 |
| 5 / 576 | 2053.948 | 851.190 | 1742.036 | 75497472 | 81920 |
| 576 / 576 | 1993.196 | 1935.254 | 1708.121 | 75497472 | 75497472 |

The low-change sample's stage median was 58.6% lower; no-change was 61.7% lower. All-change has **no reduction in copied bytes**; its small timing difference is not treated as reliable benefit because sample ranges overlap and filesystem caching/background work are uncontrolled. Every scenario still scans all source files. Preflight also has substantial cost outside the pause; the table does not establish a lower end-to-end backup duration. Full-reference preflight is not timed and must not be interpreted as a zero-cost full backup.

### Raw stage and preflight times (ms)

| Changed files | Round | Full stage | Sparse stage | Sparse preflight |
| --- | ---: | ---: | ---: | ---: |
| 0 | 1 | 1978.887 | 974.749 | 1771.421 |
| 0 | 2 | 2252.650 | 862.257 | 1829.286 |
| 0 | 3 | 2408.604 | 795.024 | 1819.002 |
| 5 | 1 | 1998.189 | 824.818 | 1780.166 |
| 5 | 2 | 2223.911 | 854.275 | 1742.036 |
| 5 | 3 | 2053.948 | 851.190 | 1723.770 |
| 576 | 1 | 1932.629 | 1935.254 | 1708.121 |
| 576 | 2 | 2061.571 | 1919.236 | 1684.498 |
| 576 | 3 | 1993.196 | 2012.295 | 1886.894 |

### Actual sparse transaction and restore

After the staging rounds, each case runs one additional real sparse transaction and restores the resulting version into its own generated game directory. This exercises exact originating-plan binding, candidate hashing, manifest merge, normal archive publication, the final catalog publication guard, and the existing restorer. The archived complete manifest is compared exactly, including stored modification times; restored file names, sizes and SHA-256 hashes are compared separately. These one-shot timings are not medians or a full-versus-sparse transaction comparison.

| Changed files | Preflight ms | Archive/commit ms | Restore + content check ms | Verification |
| --- | ---: | ---: | ---: | --- |
| 0 | 1754.790 | 1261.799 | 15368.500 | metadata + content match |
| 5 | 1705.507 | 1210.183 | 14519.794 | metadata + content match |
| 576 | 1820.274 | 14039.744 | 19147.655 | metadata + content match |

An initial diagnostic incorrectly compared restored `FileFingerprint.equals`, which includes modification time, and failed. Inspection confirmed the pre-existing extractor verifies payload bytes but does not reapply source mtimes. The harness therefore asserts exact **archived metadata** and **restored content** separately and explicitly logs `restore_mtime_differences=576` in every case; source-time restoration is not claimed or changed by this optimization. Final runs reported `archived_metadata_verified=true content_verified=true` for all three cases and `incremental_cleaned=true`. No user world, installed mod, or existing backup was touched.

## Safety review findings addressed

- Sparse input is tied to the exact originating plan; different or unbound plans are rejected before repository I/O. Inventory coverage and detached candidate bytes are checked explicitly.
- Preflight and commit-time catalog parsing receive cancellation. Watchdog/shutdown ownership waits for actual preflight/capture completion, not just a cancelled Future.
- Duplicate version IDs are a globally corrupt catalog and reject before freezing; isolated broken chains select an independent full plan without silently rebasing later.
- Final compatibility review found that the legacy EXIT/full writer lacked the same duplicate-ID rejection. A regression first demonstrated that it accepted the corrupt catalog; the writer now rejects duplicate IDs after world-identity validation and before any orphan cleanup or publication. The regression covers every mode and checks the original index, referenced archive, orphan archive and repository file count remain unchanged.
- Strict parent-chain inspection is enclosed by content/identity stamps. Transaction entry and the **actual final catalog publication guard** recheck those validated bytes, without redundant decompression.
- Guard rejection before a target move cleans only task-owned temporary/rollback artifacts; it does not overwrite or delete an externally current index. Attempted moves retain rollback. Original error causes and cleanup diagnostics survive.
- A clean-suite run exposed two intermittent first-directory verification failures. The bundled JDK sources confirmed that tree walking can supply cached Windows enumeration metadata. Capture now refreshes NOFOLLOW attributes while preserving expected type/containment and enumeration identity (usable file key, or creation-time fallback); inventory totals use the fresh captured size. Four deterministic stale-metadata/replaced-identity regressions were observed RED before their respective corrections, then the 32 affected snapshot tests passed without skips. Later source directory/file checks remain in place.
- Independent specification and code-quality reviews rechecked the corrections and reported no remaining actionable finding. Real-client gameplay testing is still pending.

## Final local artifact verification

After the corrections, a fresh Java 8 `clean test build` completed successfully, including `reobfJar`: 22 suites, 364 tests, zero failures/errors, one pre-existing Windows illegal-filename skip. JAR audit checked 183 entries, version 1.1.0 / Minecraft 1.12.2, bilingual resources, the access-transformer manifest/resource and new compression/snapshot classes. No test/benchmark classes, email address or local absolute paths were found.

- Artifact: `build/libs/worldbackup-1.1.0.jar`
- Size: 295609 bytes
- SHA-256: `4A4E13EA765E5101358296F8AEBB3FDAA3856A21E55280CF3AD6F5327B93191A`
- Both existing 1.0.1 installations remain SHA-256 `9C21FA0BF98AC61EF8BCB82248183F5B055BC41FA6041EE23C449AE6840EB340`.

The generated benchmark worlds were removed (`incremental_cleaned=true`); they were reproducible fixtures only. No user world or configuration was edited, and this iteration does not install the JAR, push the branch, create a tag, or publish a GitHub release.
