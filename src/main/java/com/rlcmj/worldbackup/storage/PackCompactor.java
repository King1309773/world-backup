package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackgroundIoLimiter;
import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupCatalog;
import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.BackupVersion;
import com.rlcmj.worldbackup.core.CompressionProfile;
import com.rlcmj.worldbackup.core.DiskSpaceCheck;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Crash-safe garbage collector and packfile compactor for CAS backup repositories.
 *
 * <p>Because snapshots reference blobs solely by SHA-256 content hash, compaction publishes
 * newly compacted packs (and verifies their footer + checksums) before deleting superseded
 * old packs, leaving {@code index.json} and {@code snapshots/*.wbsnap.gz} completely untouched.
 */
final class PackCompactor {
    static final double COMPACT_DEAD_RATIO = 0.40D;
    static final long COMPACT_MIN_DEAD_BYTES = 8L * 1024L * 1024L;
    static final long SMALL_PACK_BYTES = 4L * 1024L * 1024L;
    static final int SMALL_PACK_MERGE_THRESHOLD = 12;
    private static final long SPACE_RESERVE_BYTES = 64L * 1024L * 1024L;
    private static final DiskSpaceCheck.Probe DEFAULT_SPACE_PROBE =
        path -> Files.getFileStore(path).getUsableSpace();

    private final double deadRatioThreshold;
    private final long minDeadBytes;
    private final long smallPackBytes;
    private final int smallPackMergeThreshold;
    private final DiskSpaceCheck.Probe spaceProbe;

    PackCompactor() {
        this(COMPACT_DEAD_RATIO, COMPACT_MIN_DEAD_BYTES, SMALL_PACK_BYTES,
            SMALL_PACK_MERGE_THRESHOLD, DEFAULT_SPACE_PROBE);
    }

    static PackCompactor eager() {
        return eager(DEFAULT_SPACE_PROBE);
    }

    static PackCompactor eager(DiskSpaceCheck.Probe spaceProbe) {
        return new PackCompactor(0.0D, 1L, SMALL_PACK_BYTES, 2, spaceProbe);
    }

    PackCompactor(double deadRatioThreshold, long minDeadBytes,
                  long smallPackBytes, int smallPackMergeThreshold) {
        this(deadRatioThreshold, minDeadBytes, smallPackBytes, smallPackMergeThreshold,
            DEFAULT_SPACE_PROBE);
    }

    PackCompactor(double deadRatioThreshold, long minDeadBytes,
                  long smallPackBytes, int smallPackMergeThreshold,
                  DiskSpaceCheck.Probe spaceProbe) {
        this.deadRatioThreshold = deadRatioThreshold;
        this.minDeadBytes = minDeadBytes;
        this.smallPackBytes = smallPackBytes;
        this.smallPackMergeThreshold = smallPackMergeThreshold;
        this.spaceProbe = Objects.requireNonNull(spaceProbe, "spaceProbe");
    }

    CompactionReport collectAndCompact(Path repository, BackupCatalog catalog,
                                       boolean allowCompaction, BackupCancellation cancellation,
                                       BackgroundIoLimiter limiter) throws BackupException {
        Objects.requireNonNull(repository, "repository");
        Objects.requireNonNull(catalog, "catalog");
        Objects.requireNonNull(cancellation, "cancellation");
        Objects.requireNonNull(limiter, "limiter");

        Path packsDir = PackStore.resolvePacksDir(repository, false);
        Path snapshotsDir = CasRecipeStore.resolveSnapshotsDir(repository, false);
        if (packsDir == null && snapshotsDir == null) {
            return CompactionReport.empty();
        }

        int tempDeleted = 0;
        if (packsDir != null) {
            tempDeleted += deleteBuildingTemps(packsDir);
        }
        if (snapshotsDir != null) {
            tempDeleted += deleteBuildingTemps(snapshotsDir);
        }

        Set<String> retainedRecipes = new HashSet<>();
        List<BackupVersion> casVersions = new ArrayList<>();
        for (BackupVersion version : catalog.getVersions()) {
            if (version.isCas()) {
                retainedRecipes.add(version.getArchiveName());
                casVersions.add(version);
            }
        }

        int orphanRecipesDeleted = 0;
        if (snapshotsDir != null) {
            orphanRecipesDeleted = deleteOrphanRecipes(snapshotsDir, retainedRecipes);
        }

        if (packsDir == null) {
            return new CompactionReport(tempDeleted, orphanRecipesDeleted, 0, 0, 0, false, false, null);
        }

        // Mark phase: collect live blobs across ALL surviving CAS recipes.
        // If ANY surviving recipe cannot be verified, abort pack deletion & compaction safely.
        Set<String> liveBlobs = new HashSet<>();
        String currentArchive = null;
        try {
            for (BackupVersion version : casVersions) {
                cancellation.check();
                currentArchive = version.getArchiveName();
                CasRecipeStore.CasRecipe recipe = CasRecipeStore.readVerified(
                    repository, currentArchive, version.getRecipeSha256(), cancellation);
                liveBlobs.addAll(CasRecipeStore.collectReferencedBlobs(recipe));
            }
        } catch (BackupException failure) {
            if ("worldbackup.error.cancelled".equals(failure.getTranslationKey())) {
                throw failure;
            }
            return new CompactionReport(tempDeleted, orphanRecipesDeleted, 0, 0, 0, true, true, currentArchive);
        } catch (InterruptedIOException interrupted) {
            throw new BackupException("worldbackup.error.cancelled", interrupted);
        }

        PackStore.PackIndex index = PackStore.openIndex(repository, cancellation);
        if (!index.getCorruptPacks().isEmpty()) {
            String corruptPack = index.getCorruptPacks().iterator().next();
            return new CompactionReport(tempDeleted, orphanRecipesDeleted, 0, 0, 0, true, true, corruptPack);
        }
        int sweptPacks = 0;
        List<PackStore.PackSummary> survivors = new ArrayList<>();
        for (PackStore.PackSummary summary : index.getSummaries().values()) {
            long liveBytes = computeLiveBytes(summary, liveBlobs);
            if (liveBytes == 0L) {
                if (deletePackQuietly(packsDir, summary.packName)) {
                    sweptPacks++;
                }
            } else {
                survivors.add(summary);
            }
        }

        if (!allowCompaction || survivors.isEmpty()) {
            return new CompactionReport(tempDeleted, orphanRecipesDeleted, sweptPacks, 0, 0, false, false, null);
        }

        Set<String> compactTargets = new HashSet<>();
        List<PackStore.PackSummary> smallPacks = new ArrayList<>();
        for (PackStore.PackSummary summary : survivors) {
            long liveBytes = computeLiveBytes(summary, liveBlobs);
            long deadBytes = Math.max(0L, summary.totalStoredBytes - liveBytes);
            double deadRatio = summary.totalStoredBytes == 0L ? 0.0D
                : (double) deadBytes / (double) summary.totalStoredBytes;
            if (deadRatio >= deadRatioThreshold && deadBytes >= minDeadBytes) {
                compactTargets.add(summary.packName);
            } else if (summary.fileSize < smallPackBytes) {
                smallPacks.add(summary);
            }
        }
        if (smallPacks.size() >= smallPackMergeThreshold) {
            for (PackStore.PackSummary small : smallPacks) {
                compactTargets.add(small.packName);
            }
        }
        if (compactTargets.isEmpty()) {
            return new CompactionReport(tempDeleted, orphanRecipesDeleted, sweptPacks, 0, 0, false, false, null);
        }

        // Only consider blobs in non-compacted healthy packs as already existing.
        PackStore.PackIndex keptIndex = excludePacks(index, compactTargets);
        long estimatedNewBytes = estimateCompactionWriteBytes(survivors, compactTargets,
            liveBlobs, keptIndex);
        if (estimatedNewBytes > 0L) {
            long requiredBytes = Long.MAX_VALUE - estimatedNewBytes < SPACE_RESERVE_BYTES
                ? Long.MAX_VALUE : estimatedNewBytes + SPACE_RESERVE_BYTES;
            DiskSpaceCheck.require("archive", packsDir, requiredBytes, spaceProbe);
        }

        int compactedOld = 0;
        int compactedNew = 0;
        String activePackName = null;
        try (PackStore.PackReadSession readSession = PackStore.openReadSession(repository);
             PackStore.PackWriteSession writer = PackStore.openWriter(
                repository, keptIndex, CompressionProfile.BALANCED, cancellation, limiter)) {
            for (PackStore.PackSummary summary : survivors) {
                if (!compactTargets.contains(summary.packName)) {
                    continue;
                }
                activePackName = summary.packName;
                for (PackStore.PackEntry entry : summary.entries) {
                    cancellation.check();
                    if (!liveBlobs.contains(entry.sha256) || writer.contains(entry.sha256)) {
                        continue;
                    }
                    byte[] stored = readSession.readRawStored(summary.packName, entry.offset,
                        entry.storedLen, cancellation, limiter);
                    // Verify payload integrity before dropping the source pack.
                    readSession.inflateAndVerifyStored(stored, entry.codec, entry.rawLen,
                        entry.sha256, cancellation);
                    writer.putRawEncoded(entry.sha256, stored, entry.rawLen, entry.codec, entry.kind);
                }
            }
            List<Path> published = writer.commit();
            compactedNew = published.size();
        } catch (BackupException failure) {
            if ("worldbackup.error.cancelled".equals(failure.getTranslationKey())) {
                throw failure;
            }
            boolean isCorrupt = failure.getTranslationKey() != null
                && failure.getTranslationKey().startsWith("worldbackup.error.archive_corrupt");
            return new CompactionReport(tempDeleted, orphanRecipesDeleted, sweptPacks, 0, 0,
                true, isCorrupt, isCorrupt ? activePackName : null);
        } catch (InterruptedIOException interrupted) {
            throw new BackupException("worldbackup.error.cancelled", interrupted);
        } catch (IOException | RuntimeException failure) {
            // Writer rolled back uncommitted packs; keep all old packs untouched.
            return new CompactionReport(tempDeleted, orphanRecipesDeleted, sweptPacks, 0, 0,
                true, false, null);
        }

        // Only delete superseded packs AFTER all new compacted packs are published & verified.
        for (String oldName : compactTargets) {
            if (deletePackQuietly(packsDir, oldName)) {
                compactedOld++;
            }
        }
        return new CompactionReport(tempDeleted, orphanRecipesDeleted, sweptPacks,
            compactedOld, compactedNew, false, false, null);
    }

    private static long estimateCompactionWriteBytes(List<PackStore.PackSummary> survivors,
                                                     Set<String> compactTargets,
                                                     Set<String> liveBlobs,
                                                     PackStore.PackIndex keptIndex) {
        Set<String> planned = new HashSet<>();
        long blobAndIndexBytes = 0L;
        for (PackStore.PackSummary summary : survivors) {
            if (!compactTargets.contains(summary.packName)) {
                continue;
            }
            for (PackStore.PackEntry entry : summary.entries) {
                if (!liveBlobs.contains(entry.sha256) || keptIndex.contains(entry.sha256)
                        || !planned.add(entry.sha256)) {
                    continue;
                }
                long add = (long) entry.storedLen + PackStore.INDEX_ENTRY_BYTES;
                blobAndIndexBytes = Long.MAX_VALUE - blobAndIndexBytes < add
                    ? Long.MAX_VALUE : blobAndIndexBytes + add;
            }
        }
        if (planned.isEmpty()) {
            return 0L;
        }
        long packCountEstimate = Math.max(1L,
            (blobAndIndexBytes / PackStore.SOFT_MAX_PACK_BYTES) + 1L);
        long perPackOverhead = PackStore.HEADER_BYTES + 4L + PackStore.FOOTER_BYTES;
        long overhead = packCountEstimate > Long.MAX_VALUE / perPackOverhead
            ? Long.MAX_VALUE : packCountEstimate * perPackOverhead;
        return Long.MAX_VALUE - blobAndIndexBytes < overhead
            ? Long.MAX_VALUE : blobAndIndexBytes + overhead;
    }

    private static long computeLiveBytes(PackStore.PackSummary summary, Set<String> liveBlobs) {
        long live = 0L;
        for (PackStore.PackEntry entry : summary.entries) {
            if (liveBlobs.contains(entry.sha256)) {
                live += entry.storedLen;
            }
        }
        return live;
    }

    private static PackStore.PackIndex excludePacks(PackStore.PackIndex full, Set<String> excluded) {
        java.util.Map<String, PackStore.PackLocation> keptLocations = new java.util.HashMap<>();
        java.util.Map<String, List<PackStore.PackLocation>> keptAlternates = null;
        java.util.Map<String, PackStore.PackSummary> keptSummaries = new java.util.LinkedHashMap<>();
        for (PackStore.PackSummary summary : full.getSummaries().values()) {
            if (excluded.contains(summary.packName)) {
                continue;
            }
            keptSummaries.put(summary.packName, summary);
            for (PackStore.PackEntry entry : summary.entries) {
                PackStore.PackLocation loc = new PackStore.PackLocation(summary.packName,
                    entry.offset, entry.storedLen, entry.rawLen, entry.codec, entry.kind);
                if (keptLocations.putIfAbsent(entry.sha256, loc) != null) {
                    if (keptAlternates == null) {
                        keptAlternates = new java.util.HashMap<>();
                    }
                    keptAlternates.computeIfAbsent(entry.sha256, ignored -> new ArrayList<>(2))
                        .add(loc);
                }
            }
        }
        return new PackStore.PackIndex(keptLocations, keptAlternates, keptSummaries,
            full.getCorruptPacks());
    }

    private static int deleteBuildingTemps(Path dir) {
        int removed = 0;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (Path entry : stream) {
                String name = entry.getFileName().toString();
                if (name.endsWith(PackStore.BUILDING_SUFFIX)) {
                    if (deleteRegularQuietly(dir, entry)) {
                        removed++;
                    }
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // Best-effort cleanup of stale temp files.
        }
        return removed;
    }

    private static int deleteOrphanRecipes(Path snapshotsDir, Set<String> retainedRecipes) {
        int removed = 0;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(snapshotsDir)) {
            for (Path entry : stream) {
                String name = entry.getFileName().toString();
                if (name.endsWith(CasRecipeStore.RECIPE_EXT) && !retainedRecipes.contains(name)) {
                    if (deleteRegularQuietly(snapshotsDir, entry)) {
                        removed++;
                    }
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // Best-effort cleanup.
        }
        return removed;
    }

    private static boolean deletePackQuietly(Path packsDir, String packName) {
        Path pack = packsDir.resolve(packName).normalize();
        if (!pack.getParent().equals(packsDir)) {
            return false;
        }
        return deleteRegularQuietly(packsDir, pack);
    }

    private static boolean deleteRegularQuietly(Path expectedDir, Path path) {
        try {
            Path normalizedDir = expectedDir.toAbsolutePath().normalize();
            Path normalized = path.toAbsolutePath().normalize();
            if (!normalizedDir.equals(normalized.getParent())) {
                return false;
            }
            BasicFileAttributes attr = Files.readAttributes(normalized,
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attr.isRegularFile() || attr.isOther() || attr.isSymbolicLink()
                    || Files.isSymbolicLink(normalized)
                    || RestoredTreeVerifier.isWindowsReparsePoint(normalized)
                    || !normalized.equals(normalized.toRealPath())) {
                return false;
            }
            return Files.deleteIfExists(normalized);
        } catch (IOException | RuntimeException ignored) {
            return false;
        }
    }

    static final class CompactionReport {
        final int tempFilesDeleted;
        final int orphanRecipesDeleted;
        final int sweptPacks;
        final int compactedOldPacks;
        final int compactedNewPacks;
        final boolean abortedForSafety;
        final boolean corruptArchiveDetected;
        final String blockingArchiveName;

        CompactionReport(int tempFilesDeleted, int orphanRecipesDeleted, int sweptPacks,
                         int compactedOldPacks, int compactedNewPacks, boolean abortedForSafety,
                         String blockingArchiveName) {
            this(tempFilesDeleted, orphanRecipesDeleted, sweptPacks, compactedOldPacks,
                compactedNewPacks, abortedForSafety,
                abortedForSafety && blockingArchiveName != null, blockingArchiveName);
        }

        CompactionReport(int tempFilesDeleted, int orphanRecipesDeleted, int sweptPacks,
                         int compactedOldPacks, int compactedNewPacks, boolean abortedForSafety,
                         boolean corruptArchiveDetected, String blockingArchiveName) {
            this.tempFilesDeleted = tempFilesDeleted;
            this.orphanRecipesDeleted = orphanRecipesDeleted;
            this.sweptPacks = sweptPacks;
            this.compactedOldPacks = compactedOldPacks;
            this.compactedNewPacks = compactedNewPacks;
            this.abortedForSafety = abortedForSafety;
            this.corruptArchiveDetected = corruptArchiveDetected;
            this.blockingArchiveName = blockingArchiveName;
        }

        static CompactionReport empty() {
            return new CompactionReport(0, 0, 0, 0, 0, false, false, null);
        }
    }
}
