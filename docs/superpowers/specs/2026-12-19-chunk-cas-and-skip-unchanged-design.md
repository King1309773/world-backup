# World Backup 1.6.0 — Packfile Chunk-Level CAS & Skip-When-Unchanged Design

## 1. Intent & Goals
1. **Eliminate `.mca` write amplification**: Deduplicate Minecraft 1.12.2 Anvil `.mca` region files at the chunk/sector level so modifying 1 chunk only stores that chunk (typical 60%–90% size reduction).
2. **Eliminate forced periodic FULL backups & hidden ancestor chains**: Every CAS snapshot references content-addressed blobs independently; removing or pinning any version never pins an entire ancestor chain.
3. **Automatic GC & compaction**: Immediately sweep zero-live packs (including on `EXIT`), compact fragmented packs (`deadRatio >= 0.40 && deadBytes >= 8 MiB`), and merge small packs (`< 4 MiB`, count `>= 12`) to keep `packs/` compact on Windows NTFS.
4. **Skip automatic backups when no substantial change occurred**: Ignore volatile session/clock/weather/idle-timer noise on automatic triggers (`WORLD_LOAD`, `SCHEDULED`, `EXIT`). `MANUAL` backups never skip.
5. **Preserve all existing compatibility & security contracts**:
   - Restored `.mca` and all other files match raw `SnapshotManifest` SHA-256 **byte-for-byte** via `RestoredTreeVerifier`.
   - Format-1 and Format-2 `index.json` catalogs and `.zip` archives remain 100% readable, verifiable, editable, deletable, and restorable.
   - Maintain acyclic package DAG enforced by `ArchitectureBoundaryTest`.

## 2. Non-Goals
- CAS snapshots are not standalone `.zip` files extractable by 7-Zip (restoration runs through the in-game Backup Manager).
- Zero native/JNI/SQLite dependencies; pure JDK 8 + existing Gson and Minecraft NBT.
- No forced migration of historical `.zip` backups; legacy ZIP and new CAS coexist and rotate naturally.

## 3. Repository Layout & Format 3 Catalog
```text
backups/<worldId>/
├── index.json                      # formatVersion = 3 (reads 1 / 2 / 3)
├── <id>-full.zip / <id>-delta.zip  # legacy format 1/2 or ZIP backups
├── snapshots/
│   └── <id>.wbsnap.gz              # GZIP JSON recipe (64 MiB bounded)
└── packs/
    └── <packId>.wbpk               # immutable self-indexed packfile (64 MiB soft max)
```
- Repositories without CAS backups stay format 1/2; first CAS write upgrades to `formatVersion = 3`.
- Metadata edits preserve `Math.max(source.getFormatVersion(), 2)`.
- Optional fields on `BackupVersion` (omitted in ZIP/format 1–2): `storageFormat` (`"CAS_PACK_V1"`), `recipeSha256` (64-hex lowercase), `semanticHash` (64-hex lowercase).
- CAS versions have `mode = INCREMENTAL`, `parentId = null`, `baseId = null`, `archiveName = "<id>.wbsnap.gz"`.
- New config toggles: `chunkDeduplicationEnabled = true`, `skipUnchangedBackups = true`.

## 4. Byte-Exact `.mca` Chunk Deduplication (`AnvilRegionCodec`)
- Applies to `*.mca` files with `size >= 8192`, `size % 4096 == 0`, `size <= 512 MiB`.
- Validates 8192B header (1024 locations + 1024 timestamps): `sectorOffset >= 2`, `sectorCount >= 1`, in-bounds, no overlapping sector ranges. Any failure falls back to `FILE_BLOB`.
- Trims trailing all-zero padding inside each chunk sector run (`[0 .. 4 + payloadLen)`); non-zero trailing bytes stay intact verbatim.
- All-zero unallocated gap sectors are omitted; non-zero unallocated gap sectors are stored in bounded (`<= 1 MiB`) `GAP_BLOB` slices.
- Non-`.mca` files `<= 4 MiB` stored as `FILE_BLOB` (`STORED` if already compressed/GZIP magic, else `DEFLATE`); `> 4 MiB` split into `1 MiB` `BLOB_LIST`.

## 5. Self-Indexed Packfile (`.wbpk`) & Crash-Safe Compaction
```text
[Header 8B]   "WBPK" | formatVer=1 (u16) | flags=0 (u16)
[Records...]  concatenated raw/deflated blob payloads
[IndexTable]  entryCount (u32) + entryCount * 50B:
              sha256 (32B) | offset (u64) | storedLen (u32) | rawLen (u32) | codec (u8) | kind (u8)
[Footer 48B]  indexOffset (u64) | indexLen (u32) | indexSha256 (32B) | "KPBW"
```
- Written to `.wbpk.building`, footer verified, then atomically renamed to `<packId>.wbpk`.
- Corrupt packs are excluded from dedup index during `preflight` (self-healing) and rejected on restore/availability validation (`worldbackup.error.archive_corrupt`).
- GC (`PackCompactor`): clean stale `*.building` and orphan `*.wbsnap.gz` -> mark live blobs across all retained CAS recipes (abort if any surviving recipe fails verification) -> sweep zero-live packs (including on `EXIT`) -> on non-`EXIT` backups and manager deletes, compact fragmented (`deadRatio >= 0.40 && deadBytes >= 8 MiB`) and merge small (`< 4 MiB`, count `>= 12`) packs by writing & verifying new packs before deleting old packs.

## 6. Skip-When-Unchanged (`ChangeDetector`)
- Applies only to automatic triggers (`WORLD_LOAD`, `SCHEDULED`, `EXIT`) when `skipUnchangedBackups = true`.
- Ignores `session.lock` and `level.dat_old`.
- Strips `level.dat` volatile `Data` tags (`LastPlayed`, `Time`, `DayTime`, `rainTime`, `thunderTime`, `clearWeatherTime`) while preserving `Data.Player`, `GameRules`, border, and all mod NBT.
- Compares `.mca` by position/timestamp-independent `chunkContentHash`.
- Strips `stats/*.json` `stat.playOneMinute` and `stat.timeSinceDeath` only for flat JSON objects of primitives.
- Any parse error falls back conservatively to raw file SHA-256 (never falsely skips).
- Returns `BackupResult.skipped(...)` without modifying `index.json`, writing packs, or rotating versions.

## 7. Approaches Considered
1. **Pure-Java Self-Indexed Packfile CAS (Chosen)**: Best NTFS behavior, zero native dependencies, byte-exact chunk dedup, eliminates periodic FULLs and ancestor chains.
2. **Loose one-blob-per-file CAS**: Rejected due to severe NTFS directory scan / Windows Defender overhead with tens of thousands of small files.
3. **Embedded SQLite blob store**: Rejected due to native JNI risks in Forge 1.12.2 and 2× free space requirement during `VACUUM`.
