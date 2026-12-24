package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackgroundIoLimiter;
import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupCatalog;
import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.BackupMode;
import com.rlcmj.worldbackup.core.BackupTrigger;
import com.rlcmj.worldbackup.core.BackupVersion;
import com.rlcmj.worldbackup.core.CompressionProfile;
import com.rlcmj.worldbackup.core.FileFingerprint;
import com.rlcmj.worldbackup.core.SnapshotManifest;
import com.rlcmj.worldbackup.progress.ProgressSink;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

import static org.junit.Assert.*;

public class RepositoryStorageMaintenanceTest {
    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void measuresInitialAndCompletedCasStorageStatsAndReclaimsViaManualCompact() throws Exception {
        Path repo = temp.newFolder("cas-stats-repo").toPath();
        byte[] sharedChunk = randomBytes(10_000, 1L);
        byte[] deadChunk = randomBytes(6_000, 2L);
        String shaShared = PackStore.sha256Hex(sharedChunk);
        String shaDead = PackStore.sha256Hex(deadChunk);

        try (PackStore.PackWriteSession w = PackStore.openWriter(repo, PackStore.PackIndex.empty(),
                CompressionProfile.BALANCED, new BackupCancellation(), BackgroundIoLimiter.unlimited())) {
            w.putIfAbsent(shaShared, sharedChunk, PackStore.KIND_CHUNK, false);
            w.putIfAbsent(shaDead, deadChunk, PackStore.KIND_CHUNK, false);
            w.commit();
        }

        Map<String, CasRecipeStore.RecipeEntry> entries = new TreeMap<>();
        entries.put("region/r.0.0.mca", CasRecipeStore.RecipeEntry.fileBlob(sharedChunk.length, shaShared, null));
        CasRecipeStore.WrittenRecipe r1 = CasRecipeStore.write(repo, "v1.wbsnap.gz",
            new CasRecipeStore.CasRecipe("w", "v1", entries), new BackupCancellation());
        CasRecipeStore.WrittenRecipe r2 = CasRecipeStore.write(repo, "v2.wbsnap.gz",
            new CasRecipeStore.CasRecipe("w", "v2", entries), new BackupCancellation());
        CasRecipeStore.WrittenRecipe orphan = CasRecipeStore.write(repo, "orphan.wbsnap.gz",
            new CasRecipeStore.CasRecipe("w", "orphan", entries), new BackupCancellation());
        Path tempBuilding = Files.write(repo.resolve("packs/.stale.wbpk.building"), new byte[512]);

        SnapshotManifest manifest = new SnapshotManifest();
        manifest.put("region/r.0.0.mca", new FileFingerprint(sharedChunk.length, 0L, shaShared));
        BackupCatalog catalog = BackupCatalog.empty("w", "W", BackupCatalog.CAS_FORMAT_VERSION);
        catalog.add(BackupVersion.cas("v1", 100L, BackupTrigger.MANUAL, "v1.wbsnap.gz",
            sharedChunk.length, r1.bytes, 1L, manifest, r1.sha256, null));
        catalog.add(BackupVersion.cas("v2", 200L, BackupTrigger.SCHEDULED, "v2.wbsnap.gz",
            sharedChunk.length, r2.bytes, 1L, manifest, r2.sha256, null));
        new CatalogStore().save(repo, catalog);

        BackupManagerService service = new BackupManagerService();
        RepositoryStorageStats initial = service.measureInitialStorage(repo, catalog, new BackupCancellation());
        assertTrue(initial.getDiskBytes() > 16_000L);
        assertEquals(20_000L, initial.getLogicalBytes());
        assertFalse("CAS reclaimable bytes must not block initial scan", initial.isReclaimableKnown());
        assertEquals(0L, initial.getReclaimableBytes());
        assertTrue(initial.getSavedPercent() > 0);

        BackupRestorer.AvailabilitySession session = new BackupRestorer.AvailabilitySession();
        new BackupRestorer().validateAvailabilityProgressively(repo, "w", catalog,
            new BackupCancellation(), ProgressSink.NONE, res -> { }, session, () -> null);
        assertTrue(session.getReferencedCasBlobs().contains(shaShared));
        assertNull(session.getFirstFailedCasArchive());

        RepositoryStorageStats completed = service.measureCompletedStorage(repo, catalog,
            session.getReferencedCasBlobs(), session.getFirstFailedCasArchive(), new BackupCancellation());
        assertTrue(completed.isReclaimableKnown());
        long expectedReclaimable = deadChunk.length + orphan.bytes + Files.size(tempBuilding);
        assertEquals(expectedReclaimable, completed.getReclaimableBytes());
        assertNull(completed.getBlockingArchiveName());

        BackupManagerService.CompactResult compact = service.compact(repo, "w");
        assertFalse(compact.isAbortedForSafety());
        assertNull(compact.getBlockingArchiveName());
        assertTrue("Expected positive reclaimed bytes, got " + compact.getReclaimedBytes(),
            compact.getReclaimedBytes() >= deadChunk.length);
        assertFalse(Files.exists(tempBuilding));
        assertFalse(Files.exists(repo.resolve("snapshots/orphan.wbsnap.gz")));

        RepositoryStorageStats afterCompact = service.measureCompletedStorage(repo, catalog,
            Collections.singleton(shaShared), null, new BackupCancellation());
        assertTrue(afterCompact.isReclaimableKnown());
        assertEquals(0L, afterCompact.getReclaimableBytes());
    }

    @Test
    public void corruptSurvivingCasRecipeBlocksReclaimableEstimateAndManualCompactWithArchiveName() throws Exception {
        Path repo = temp.newFolder("blocked-repo").toPath();
        byte[] chunk = randomBytes(4096, 7L);
        String sha = PackStore.sha256Hex(chunk);
        Path pack;
        try (PackStore.PackWriteSession w = PackStore.openWriter(repo, PackStore.PackIndex.empty(),
                CompressionProfile.BALANCED, new BackupCancellation(), BackgroundIoLimiter.unlimited())) {
            w.putIfAbsent(sha, chunk, PackStore.KIND_CHUNK, false);
            pack = w.commit().get(0);
        }

        SnapshotManifest manifest = new SnapshotManifest();
        manifest.put("a.dat", new FileFingerprint(chunk.length, 0L, sha));
        BackupCatalog catalog = BackupCatalog.empty("w", "W", BackupCatalog.CAS_FORMAT_VERSION);
        catalog.add(BackupVersion.cas("broken", 100L, BackupTrigger.MANUAL, "broken.wbsnap.gz",
            chunk.length, 100L, 1L, manifest, repeatChar('f'), null));
        new CatalogStore().save(repo, catalog);

        BackupRestorer.AvailabilitySession session = new BackupRestorer.AvailabilitySession();
        new BackupRestorer().validateAvailabilityProgressively(repo, "w", catalog,
            new BackupCancellation(), ProgressSink.NONE, res -> { }, session, () -> null);
        assertEquals("broken.wbsnap.gz", session.getFirstFailedCasArchive());

        BackupManagerService service = new BackupManagerService();
        RepositoryStorageStats completed = service.measureCompletedStorage(repo, catalog,
            session.getReferencedCasBlobs(), session.getFirstFailedCasArchive(), new BackupCancellation());
        assertFalse("Must never estimate reclaimable pack bytes when a recipe is corrupt",
            completed.isReclaimableKnown());
        assertEquals(0L, completed.getReclaimableBytes());
        assertEquals("broken.wbsnap.gz", completed.getBlockingArchiveName());

        BackupManagerService.CompactResult compact = service.compact(repo, "w");
        assertTrue(compact.isAbortedForSafety());
        assertEquals("broken.wbsnap.gz", compact.getBlockingArchiveName());
        assertTrue(Files.exists(pack));
    }

    @Test
    public void pureZipRepositoryKnowsZeroReclaimableImmediatelyAndUnreferencedManagedZipIsSweptOnCompact() throws Exception {
        Path repo = temp.newFolder("zip-repo").toPath();
        Files.write(repo.resolve("20261224-100000-000-00000001-full.zip"), new byte[2000]);
        Path orphanZip = Files.write(repo.resolve("20261224-090000-000-00000002-full.zip"), new byte[3000]);
        BackupCatalog catalog = BackupCatalog.empty("w", "W");
        catalog.add(new BackupVersion("v1", 100L, BackupTrigger.MANUAL, BackupMode.FULL,
            "20261224-100000-000-00000001-full.zip", null, null, true, 10_000L, 2000L, 5L,
            new SnapshotManifest(), Collections.emptyList(), Collections.emptyList()));
        new CatalogStore().save(repo, catalog);

        BackupManagerService service = new BackupManagerService();
        RepositoryStorageStats initial = service.measureInitialStorage(repo, catalog, new BackupCancellation());
        assertTrue(initial.isReclaimableKnown());
        assertEquals(3000L, initial.getReclaimableBytes());
        assertTrue(initial.getSavedPercent() >= 45);

        BackupManagerService.CompactResult compact = service.compact(repo, "w");
        assertFalse(compact.isAbortedForSafety());
        assertEquals(3000L, compact.getReclaimedBytes());
        assertFalse(Files.exists(orphanZip));
    }

    @Test
    public void prepareDirectoryToOpenCreatesMissingFolderAndRejectsFilesOrSymlinks() throws Exception {
        Path root = temp.newFolder("open-test").toPath();
        Path backupRoot = Files.createDirectory(root.resolve("backups"));
        Path missingRepo = backupRoot.resolve("NewWorld");

        BackupManagerService service = new BackupManagerService();
        Path openedRepo = service.prepareDirectoryToOpen(missingRepo);
        assertTrue(Files.isDirectory(openedRepo));
        assertEquals(missingRepo.toRealPath(), openedRepo);

        Path gameDir = Files.createDirectory(root.resolve("game"));
        SafetyCopyStore safetyStore = new SafetyCopyStore();
        Path openedSafety = safetyStore.prepareDirectoryToOpen(gameDir);
        assertTrue(Files.isDirectory(openedSafety));
        assertEquals(gameDir.resolve("restore-safety").toRealPath(), openedSafety);

        Path fileTarget = Files.write(backupRoot.resolve("FileNotDir"), new byte[] { 1 });
        BackupException fileErr = assertThrows(BackupException.class,
            () -> service.prepareDirectoryToOpen(fileTarget));
        assertEquals("worldbackup.error.path_escape", fileErr.getTranslationKey());

        Path outside = Files.createDirectory(root.resolve("outside"));
        Path symlinkRepo = backupRoot.resolve("LinkedWorld");
        try {
            Files.createSymbolicLink(symlinkRepo, outside);
        } catch (IOException | UnsupportedOperationException | SecurityException unavailable) {
            Assume.assumeNoException("Symbolic links unavailable", unavailable);
        }
        BackupException linkErr = assertThrows(BackupException.class,
            () -> service.prepareDirectoryToOpen(symlinkRepo));
        assertEquals("worldbackup.error.path_escape", linkErr.getTranslationKey());

        // Symlinked gameDir must also be rejected before creating restore-safety
        Path symlinkGame = root.resolve("linked-game");
        try {
            Files.createSymbolicLink(symlinkGame, gameDir);
        } catch (IOException | UnsupportedOperationException | SecurityException unavailable) {
            Assume.assumeNoException("Symbolic links unavailable", unavailable);
        }
        BackupException symlinkGameErr = assertThrows(BackupException.class,
            () -> safetyStore.prepareDirectoryToOpen(symlinkGame));
        assertEquals("worldbackup.error.path_escape", symlinkGameErr.getTranslationKey());
    }

    @Test
    public void tamperedCasChainMetadataRecordsFirstFailedCasArchiveAndBlocksReclaimableEstimate() throws Exception {
        Path repo = temp.newFolder("tampered-chain-cas").toPath();
        byte[] chunk = randomBytes(4096, 88L);
        String sha = PackStore.sha256Hex(chunk);
        try (PackStore.PackWriteSession w = PackStore.openWriter(repo, PackStore.PackIndex.empty(),
                CompressionProfile.BALANCED, new BackupCancellation(), BackgroundIoLimiter.unlimited())) {
            w.putIfAbsent(sha, chunk, PackStore.KIND_CHUNK, false);
            w.commit();
        }
        Map<String, CasRecipeStore.RecipeEntry> entries = new TreeMap<>();
        entries.put("a.dat", CasRecipeStore.RecipeEntry.fileBlob(chunk.length, sha, null));
        CasRecipeStore.WrittenRecipe written = CasRecipeStore.write(repo, "badchain.wbsnap.gz",
            new CasRecipeStore.CasRecipe("w", "badchain", entries), new BackupCancellation());
        SnapshotManifest manifest = new SnapshotManifest();
        manifest.put("a.dat", new FileFingerprint(chunk.length, 0L, sha));
        // Write a valid catalog file on disk so RestoredTreeVerifier.validateCatalogFile passes,
        // then pass an in-memory catalog carrying a CAS version with illegal parentId/baseId directly to BackupRestorer!
        BackupCatalog validOnDisk = BackupCatalog.empty("w", "W", BackupCatalog.CAS_FORMAT_VERSION);
        new CatalogStore().save(repo, validOnDisk);

        BackupVersion tampered = new BackupVersion("badchain", 100L, BackupTrigger.MANUAL,
            BackupMode.INCREMENTAL, "badchain.wbsnap.gz", "nonexistent-parent", "nonexistent-base",
            true, chunk.length, written.bytes, 1L, manifest, Collections.emptyList(),
            Collections.emptyList())
            .withCasMetadata(com.rlcmj.worldbackup.core.BackupStorageFormat.CAS_PACK_V1, written.sha256, null);
        BackupCatalog catalog = BackupCatalog.empty("w", "W", BackupCatalog.CAS_FORMAT_VERSION);
        catalog.add(tampered);

        BackupRestorer.AvailabilitySession session = new BackupRestorer.AvailabilitySession();
        new BackupRestorer().validateAvailabilityProgressively(repo, "w", catalog,
            new BackupCancellation(), ProgressSink.NONE, res -> { }, session, () -> null);
        assertEquals("badchain.wbsnap.gz", session.getFirstFailedCasArchive());
        RepositoryStorageStats stats = new BackupManagerService().measureCompletedStorage(repo, catalog,
            session.getReferencedCasBlobs(), session.getFirstFailedCasArchive(), new BackupCancellation());
        assertFalse(stats.isReclaimableKnown());
        assertEquals("badchain.wbsnap.gz", stats.getBlockingArchiveName());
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
