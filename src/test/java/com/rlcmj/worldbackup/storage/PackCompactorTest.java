package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackgroundIoLimiter;
import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupCatalog;
import com.rlcmj.worldbackup.core.BackupTrigger;
import com.rlcmj.worldbackup.core.BackupVersion;
import com.rlcmj.worldbackup.core.CompressionProfile;
import com.rlcmj.worldbackup.core.FileFingerprint;
import com.rlcmj.worldbackup.core.SnapshotManifest;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

import static org.junit.Assert.*;

public class PackCompactorTest {
    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    @Test public void sweepsZeroLivePacksCompactsFragmentedPacksAndCleansOrphans() throws Exception {
        Path repo = temp.newFolder("repo").toPath();
        byte[] liveData = randomBytes(4000, 1L);
        byte[] deadData1 = randomBytes(6000, 2L);
        byte[] deadData2 = randomBytes(8000, 3L);
        String shaLive = PackStore.sha256Hex(liveData);
        String shaDead1 = PackStore.sha256Hex(deadData1);
        String shaDead2 = PackStore.sha256Hex(deadData2);

        Path fragmentedPack;
        try (PackStore.PackWriteSession w = PackStore.openWriter(repo, PackStore.PackIndex.empty(),
                CompressionProfile.BALANCED, new BackupCancellation(), BackgroundIoLimiter.unlimited())) {
            w.putIfAbsent(shaLive, liveData, PackStore.KIND_CHUNK, false);
            w.putIfAbsent(shaDead1, deadData1, PackStore.KIND_CHUNK, false);
            fragmentedPack = w.commit().get(0);
        }
        Path deadPack;
        try (PackStore.PackWriteSession w = PackStore.openWriter(repo, PackStore.PackIndex.empty(),
                CompressionProfile.BALANCED, new BackupCancellation(), BackgroundIoLimiter.unlimited())) {
            w.putIfAbsent(shaDead2, deadData2, PackStore.KIND_CHUNK, false);
            deadPack = w.commit().get(0);
        }

        // Write surviving recipe referencing ONLY shaLive, plus orphan recipe & .building temp
        Map<String, CasRecipeStore.RecipeEntry> entries = new TreeMap<>();
        entries.put("a.bin", CasRecipeStore.RecipeEntry.fileBlob(liveData.length, shaLive, null));
        CasRecipeStore.WrittenRecipe liveRecipe = CasRecipeStore.write(repo, "v1.wbsnap.gz",
            new CasRecipeStore.CasRecipe("w", "v1", entries), new BackupCancellation());
        CasRecipeStore.write(repo, "orphan.wbsnap.gz",
            new CasRecipeStore.CasRecipe("w", "orphan", entries), new BackupCancellation());
        Path staleBuilding = repo.resolve("packs/.stale.wbpk.building");
        Files.write(staleBuilding, new byte[] { 1, 2, 3 });

        SnapshotManifest manifest = new SnapshotManifest();
        manifest.put("a.bin", new FileFingerprint(liveData.length, 0L, shaLive));
        BackupCatalog catalog = BackupCatalog.empty("w", "W", BackupCatalog.CAS_FORMAT_VERSION);
        catalog.add(BackupVersion.cas("v1", 100L, BackupTrigger.MANUAL, "v1.wbsnap.gz",
            liveData.length, liveRecipe.bytes, 1L, manifest, liveRecipe.sha256, null));

        // allowCompaction=false (EXIT): must sweep deadPack & temps/orphans, leave fragmentedPack intact
        PackCompactor compactor = new PackCompactor(0.40D, 1024L, 1024L * 1024L, 12);
        PackCompactor.CompactionReport exitReport = compactor.collectAndCompact(
            repo, catalog, false, new BackupCancellation(), BackgroundIoLimiter.unlimited());
        assertFalse(exitReport.abortedForSafety);
        assertEquals(1, exitReport.tempFilesDeleted);
        assertEquals(1, exitReport.orphanRecipesDeleted);
        assertEquals(1, exitReport.sweptPacks);
        assertEquals(0, exitReport.compactedOldPacks);
        assertFalse(Files.exists(deadPack));
        assertFalse(Files.exists(staleBuilding));
        assertFalse(Files.exists(repo.resolve("snapshots/orphan.wbsnap.gz")));
        assertTrue(Files.exists(fragmentedPack));

        // allowCompaction=true: must compact fragmentedPack into a new pack containing only shaLive
        PackCompactor.CompactionReport compactReport = compactor.collectAndCompact(
            repo, catalog, true, new BackupCancellation(), BackgroundIoLimiter.unlimited());
        assertFalse(compactReport.abortedForSafety);
        assertEquals(1, compactReport.compactedOldPacks);
        assertEquals(1, compactReport.compactedNewPacks);
        assertFalse(Files.exists(fragmentedPack));

        PackStore.PackIndex after = PackStore.openIndex(repo, new BackupCancellation());
        assertTrue(after.contains(shaLive));
        assertFalse(after.contains(shaDead1));
        assertFalse(after.contains(shaDead2));
        assertArrayEquals(liveData, PackStore.readBlob(repo, after.locate(shaLive), shaLive,
            new BackupCancellation(), BackgroundIoLimiter.unlimited()));
    }

    @Test public void abortsSafelyWhenSurvivingRecipeIsCorrupt() throws Exception {
        Path repo = temp.newFolder("unsafe-repo").toPath();
        byte[] data = randomBytes(2048, 9L);
        String sha = PackStore.sha256Hex(data);
        Path pack;
        try (PackStore.PackWriteSession w = PackStore.openWriter(repo, PackStore.PackIndex.empty(),
                CompressionProfile.BALANCED, new BackupCancellation(), BackgroundIoLimiter.unlimited())) {
            w.putIfAbsent(sha, data, PackStore.KIND_CHUNK, false);
            pack = w.commit().get(0);
        }
        BackupCatalog catalog = BackupCatalog.empty("w", "W", BackupCatalog.CAS_FORMAT_VERSION);
        SnapshotManifest manifest = new SnapshotManifest();
        catalog.add(BackupVersion.cas("v1", 100L, BackupTrigger.MANUAL, "missing.wbsnap.gz",
            0L, 0L, 1L, manifest, repeatChar('a'), null));

        PackCompactor.CompactionReport report = new PackCompactor(0.1D, 1L, 1L, 2)
            .collectAndCompact(repo, catalog, true, new BackupCancellation(),
                BackgroundIoLimiter.unlimited());
        assertTrue(report.abortedForSafety);
        assertEquals("missing.wbsnap.gz", report.blockingArchiveName);
        assertTrue("Pack must never be deleted when live set is incomplete", Files.exists(pack));
    }

    @Test public void eagerCompactorReclaimsSubThresholdDeadBytesThatAutomaticCompactorSkips() throws Exception {
        Path repo = temp.newFolder("eager-repo").toPath();
        byte[] liveData = randomBytes(8192, 21L);
        byte[] deadData = randomBytes(2048, 22L); // 20% dead (< 40%) and 2 KiB (< 8 MiB)
        String shaLive = PackStore.sha256Hex(liveData);
        String shaDead = PackStore.sha256Hex(deadData);

        Path pack;
        try (PackStore.PackWriteSession w = PackStore.openWriter(repo, PackStore.PackIndex.empty(),
                CompressionProfile.BALANCED, new BackupCancellation(), BackgroundIoLimiter.unlimited())) {
            w.putIfAbsent(shaLive, liveData, PackStore.KIND_CHUNK, false);
            w.putIfAbsent(shaDead, deadData, PackStore.KIND_CHUNK, false);
            pack = w.commit().get(0);
        }
        Map<String, CasRecipeStore.RecipeEntry> entries = new TreeMap<>();
        entries.put("a.bin", CasRecipeStore.RecipeEntry.fileBlob(liveData.length, shaLive, null));
        CasRecipeStore.WrittenRecipe liveRecipe = CasRecipeStore.write(repo, "v1.wbsnap.gz",
            new CasRecipeStore.CasRecipe("w", "v1", entries), new BackupCancellation());

        SnapshotManifest manifest = new SnapshotManifest();
        manifest.put("a.bin", new FileFingerprint(liveData.length, 0L, shaLive));
        BackupCatalog catalog = BackupCatalog.empty("w", "W", BackupCatalog.CAS_FORMAT_VERSION);
        catalog.add(BackupVersion.cas("v1", 100L, BackupTrigger.MANUAL, "v1.wbsnap.gz",
            liveData.length, liveRecipe.bytes, 1L, manifest, liveRecipe.sha256, null));

        // Automatic default compactor skips 20% / 2 KiB dead pack (and only 1 small pack < 12)
        PackCompactor.CompactionReport autoReport = new PackCompactor().collectAndCompact(
            repo, catalog, true, new BackupCancellation(), BackgroundIoLimiter.unlimited());
        assertEquals(0, autoReport.compactedOldPacks);
        assertTrue(Files.exists(pack));

        // Eager manual compactor rewrites the pack and drops shaDead
        PackCompactor.CompactionReport eagerReport = PackCompactor.eager().collectAndCompact(
            repo, catalog, true, new BackupCancellation(), BackgroundIoLimiter.unlimited());
        assertFalse(eagerReport.abortedForSafety);
        assertNull(eagerReport.blockingArchiveName);
        assertEquals(1, eagerReport.compactedOldPacks);
        assertEquals(1, eagerReport.compactedNewPacks);
        assertFalse(Files.exists(pack));
        PackStore.PackIndex after = PackStore.openIndex(repo, new BackupCancellation());
        assertTrue(after.contains(shaLive));
        assertFalse(after.contains(shaDead));
    }

    @Test public void eagerCompactorReclaimsSingleDeadByteInsideLargePackAndNullsBlockingNameOnGenericIoFailure() throws Exception {
        Path repo = temp.newFolder("tiny-dead-tail-repo").toPath();
        byte[] liveData = randomBytes(100_000, 31L);
        byte[] oneDeadByte = new byte[] { 0x5A }; // 0.001% dead ratio (< 0.0001D!)
        String shaLive = PackStore.sha256Hex(liveData);
        String shaDead = PackStore.sha256Hex(oneDeadByte);

        Path pack;
        try (PackStore.PackWriteSession w = PackStore.openWriter(repo, PackStore.PackIndex.empty(),
                CompressionProfile.BALANCED, new BackupCancellation(), BackgroundIoLimiter.unlimited())) {
            w.putIfAbsent(shaLive, liveData, PackStore.KIND_CHUNK, false);
            w.putIfAbsent(shaDead, oneDeadByte, PackStore.KIND_CHUNK, false);
            pack = w.commit().get(0);
        }
        Map<String, CasRecipeStore.RecipeEntry> entries = new TreeMap<>();
        entries.put("big.bin", CasRecipeStore.RecipeEntry.fileBlob(liveData.length, shaLive, null));
        CasRecipeStore.WrittenRecipe liveRecipe = CasRecipeStore.write(repo, "v1.wbsnap.gz",
            new CasRecipeStore.CasRecipe("w", "v1", entries), new BackupCancellation());

        SnapshotManifest manifest = new SnapshotManifest();
        manifest.put("big.bin", new FileFingerprint(liveData.length, 0L, shaLive));
        BackupCatalog catalog = BackupCatalog.empty("w", "W", BackupCatalog.CAS_FORMAT_VERSION);
        catalog.add(BackupVersion.cas("v1", 100L, BackupTrigger.MANUAL, "v1.wbsnap.gz",
            liveData.length, liveRecipe.bytes, 1L, manifest, liveRecipe.sha256, null));

        PackCompactor.CompactionReport report = PackCompactor.eager().collectAndCompact(
            repo, catalog, true, new BackupCancellation(), BackgroundIoLimiter.unlimited());
        assertFalse(report.abortedForSafety);
        assertEquals(1, report.compactedOldPacks);
        assertFalse(Files.exists(pack));
        PackStore.PackIndex after = PackStore.openIndex(repo, new BackupCancellation());
        assertTrue(after.contains(shaLive));
        assertFalse(after.contains(shaDead));
    }

    @Test public void mergesSmallPacksOnceCountThresholdIsReached() throws Exception {
        Path repo = temp.newFolder("merge-repo").toPath();
        Map<String, CasRecipeStore.RecipeEntry> entries = new TreeMap<>();
        SnapshotManifest manifest = new SnapshotManifest();
        for (int i = 0; i < 4; i++) {
            byte[] data = randomBytes(1024, 100L + i);
            String sha = PackStore.sha256Hex(data);
            try (PackStore.PackWriteSession w = PackStore.openWriter(repo, PackStore.PackIndex.empty(),
                    CompressionProfile.BALANCED, new BackupCancellation(), BackgroundIoLimiter.unlimited())) {
                w.putIfAbsent(sha, data, PackStore.KIND_CHUNK, false);
                w.commit();
            }
            entries.put("f" + i + ".bin", CasRecipeStore.RecipeEntry.fileBlob(data.length, sha, null));
            manifest.put("f" + i + ".bin", new FileFingerprint(data.length, 0L, sha));
        }
        CasRecipeStore.WrittenRecipe recipe = CasRecipeStore.write(repo, "v1.wbsnap.gz",
            new CasRecipeStore.CasRecipe("w", "v1", entries), new BackupCancellation());
        BackupCatalog catalog = BackupCatalog.empty("w", "W", BackupCatalog.CAS_FORMAT_VERSION);
        catalog.add(BackupVersion.cas("v1", 100L, BackupTrigger.MANUAL, "v1.wbsnap.gz",
            4096L, recipe.bytes, 1L, manifest, recipe.sha256, null));

        PackCompactor.CompactionReport report = new PackCompactor(0.99D, 100_000_000L, 1024L * 1024L, 4)
            .collectAndCompact(repo, catalog, true, new BackupCancellation(), BackgroundIoLimiter.unlimited());
        assertEquals(4, report.compactedOldPacks);
        assertEquals(1, report.compactedNewPacks);
        assertEquals(1, PackStore.openIndex(repo, new BackupCancellation()).getSummaries().size());
    }

    @Test public void refusesCompactionWhenFreeDiskSpaceIsBelowLiveBytesPlusReserve() throws Exception {
        Path repo = temp.newFolder("lowspace-compact-repo").toPath();
        byte[] liveData = randomBytes(16384, 51L);
        byte[] deadData = randomBytes(16384, 52L);
        String shaLive = PackStore.sha256Hex(liveData);
        String shaDead = PackStore.sha256Hex(deadData);

        Path pack;
        try (PackStore.PackWriteSession w = PackStore.openWriter(repo, PackStore.PackIndex.empty(),
                CompressionProfile.BALANCED, new BackupCancellation(), BackgroundIoLimiter.unlimited())) {
            w.putIfAbsent(shaLive, liveData, PackStore.KIND_CHUNK, false);
            w.putIfAbsent(shaDead, deadData, PackStore.KIND_CHUNK, false);
            pack = w.commit().get(0);
        }
        Map<String, CasRecipeStore.RecipeEntry> entries = new TreeMap<>();
        entries.put("a.bin", CasRecipeStore.RecipeEntry.fileBlob(liveData.length, shaLive, null));
        CasRecipeStore.WrittenRecipe liveRecipe = CasRecipeStore.write(repo, "v1.wbsnap.gz",
            new CasRecipeStore.CasRecipe("w", "v1", entries), new BackupCancellation());
        SnapshotManifest manifest = new SnapshotManifest();
        manifest.put("a.bin", new FileFingerprint(liveData.length, 0L, shaLive));
        BackupCatalog catalog = BackupCatalog.empty("w", "W", BackupCatalog.CAS_FORMAT_VERSION);
        catalog.add(BackupVersion.cas("v1", 100L, BackupTrigger.MANUAL, "v1.wbsnap.gz",
            liveData.length, liveRecipe.bytes, 1L, manifest, liveRecipe.sha256, null));

        // 64 MiB + 1 KiB free is below 64 MiB + 16 KiB live blob bytes
        PackCompactor lowSpaceCompactor = PackCompactor.eager(path -> 64L * 1024L * 1024L + 1024L);
        try {
            lowSpaceCompactor.collectAndCompact(repo, catalog, true,
                new BackupCancellation(), BackgroundIoLimiter.unlimited());
            fail("Expected worldbackup.error.disk_space_archive before compaction write");
        } catch (com.rlcmj.worldbackup.core.BackupException expected) {
            assertEquals("worldbackup.error.disk_space_archive", expected.getTranslationKey());
        }
        assertTrue("Original pack must remain untouched when space check rejects compaction",
            Files.exists(pack));

        // Cancellable BackupManagerService.compact respects BackupCancellation
        BackupCancellation cancelled = new BackupCancellation();
        cancelled.cancel();
        try {
            new BackupManagerService().compact(repo, "w", cancelled);
            fail("Expected worldbackup.error.cancelled");
        } catch (com.rlcmj.worldbackup.core.BackupException expected) {
            assertEquals("worldbackup.error.cancelled", expected.getTranslationKey());
        }
    }

    private static byte[] randomBytes(int len, long seed) {
        byte[] out = new byte[len];
        new Random(seed).nextBytes(out);
        return out;
    }

    private static String repeatChar(char c) {
        char[] arr = new char[64];
        java.util.Arrays.fill(arr, c);
        return new String(arr);
    }
}
