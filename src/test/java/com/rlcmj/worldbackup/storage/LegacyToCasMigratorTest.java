package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackgroundIoLimiter;
import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupCatalog;
import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.BackupMetadataRequest;
import com.rlcmj.worldbackup.core.BackupMode;
import com.rlcmj.worldbackup.core.BackupResult;
import com.rlcmj.worldbackup.core.BackupTrigger;
import com.rlcmj.worldbackup.core.BackupVersion;
import com.rlcmj.worldbackup.core.CompressionProfile;
import com.rlcmj.worldbackup.core.RetentionPolicy;
import com.rlcmj.worldbackup.progress.ProgressSink;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.junit.Assert.*;

public class LegacyToCasMigratorTest {
    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void migratesLegacyFullAndIncrementalChainWithHiddenParentAndMilestoneToVerifiedCas()
            throws Exception {
        Path gameDir = temp.newFolder("game-migrate").toPath();
        Path savesDir = Files.createDirectories(gameDir.resolve("saves"));
        Path world = Files.createDirectories(savesDir.resolve("LegacyWorld"));
        Path repo = Files.createDirectories(gameDir.resolve("backups/LegacyWorld"));
        BackupRepository backups = new BackupRepository();

        byte[] regionV1 = buildSyntheticAnvilRegion(20, 501L);
        byte[] regionV2 = regionV1.clone();
        // Modify 1 chunk sector inside regionV2 so chunk dedup reuses the other 19 chunks!
        Arrays.fill(regionV2, 8192, 8192 + 64, (byte) 0x5A);
        byte[] levelV1 = randomBytes(1024, 502L);
        byte[] levelV2 = randomBytes(1024, 503L);
        byte[] levelV3 = randomBytes(1024, 504L);

        // v1: legacy FULL base
        Files.write(world.resolve("level.dat"), levelV1);
        Files.createDirectories(world.resolve("region"));
        Files.write(world.resolve("region/r.0.0.mca"), regionV1);
        BackupResult r1 = backups.createBackup(world, repo, "LegacyWorld", "Legacy",
            BackupMode.INCREMENTAL, BackupTrigger.MANUAL, RetentionPolicy.recentOnly(10), 5,
            10_000L, new BackupCancellation(), CompressionProfile.BALANCED, false, false,
            BackupMetadataRequest.none(), ProgressSink.NONE, BackgroundIoLimiter.unlimited());
        assertTrue(r1.isSuccess());

        // v2: legacy INCREMENTAL pinned milestone
        Files.write(world.resolve("level.dat"), levelV2);
        Files.write(world.resolve("region/r.0.0.mca"), regionV2);
        BackupResult r2 = backups.createBackup(world, repo, "LegacyWorld", "Legacy",
            BackupMode.INCREMENTAL, BackupTrigger.MANUAL, RetentionPolicy.recentOnly(10), 5,
            20_000L, new BackupCancellation(), CompressionProfile.BALANCED, false, false,
            BackupMetadataRequest.milestone("打末影龙前"), ProgressSink.NONE, BackgroundIoLimiter.unlimited());
        assertTrue(r2.isSuccess());

        // v3: legacy INCREMENTAL ordinary
        Files.write(world.resolve("level.dat"), levelV3);
        BackupResult r3 = backups.createBackup(world, repo, "LegacyWorld", "Legacy",
            BackupMode.INCREMENTAL, BackupTrigger.SCHEDULED, RetentionPolicy.recentOnly(10), 5,
            30_000L, new BackupCancellation(), CompressionProfile.BALANCED, false, false,
            BackupMetadataRequest.none(), ProgressSink.NONE, BackgroundIoLimiter.unlimited());
        assertTrue(r3.isSuccess());

        // Delete v1 via BackupManagerService -> v1 stays in catalog as hidden (visible=false) legacy parent!
        BackupManagerService service = new BackupManagerService();
        service.delete(repo, "LegacyWorld", r1.getVersionId());
        BackupCatalog before = service.load(repo, "LegacyWorld");
        assertEquals(3, before.getVersions().size());
        assertFalse(before.getVersions().get(0).isVisible());
        assertTrue(BackupManagerService.hasLegacyVersions(before));

        // Run lossless migration
        BackupManagerService.MigrationResult result = service.migrateLegacyToCas(
            repo, "LegacyWorld", new BackupCancellation(), ProgressSink.NONE);

        assertEquals(2, result.getMigratedVersions());
        assertEquals(3, result.getRemovedLegacyArchives());
        assertTrue(result.getWarnings().isEmpty());

        BackupCatalog after = service.load(repo, "LegacyWorld");
        assertEquals(BackupCatalog.CAS_FORMAT_VERSION, after.getFormatVersion());
        assertFalse(BackupManagerService.hasLegacyVersions(after));
        assertEquals("Hidden legacy parent v1 should be dropped after visible versions become CAS",
            2, after.getVersions().size());

        BackupVersion migratedV2 = after.getVersions().get(0);
        BackupVersion migratedV3 = after.getVersions().get(1);
        assertEquals(r2.getVersionId(), migratedV2.getId());
        assertTrue(migratedV2.isCas());
        assertTrue(migratedV2.isPinned());
        assertEquals("打末影龙前", migratedV2.getLabel());
        assertNotNull(migratedV2.getSemanticHash());

        assertEquals(r3.getVersionId(), migratedV3.getId());
        assertTrue(migratedV3.isCas());
        assertFalse(migratedV3.isPinned());
        assertEquals(BackupTrigger.SCHEDULED, migratedV3.getTrigger());
        assertNotNull(migratedV3.getSemanticHash());

        // Verify zero legacy .zip archives remain on disk
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(repo, "*.zip")) {
            assertFalse("Superseded legacy .zip files must be removed", stream.iterator().hasNext());
        }

        // Verify both migrated versions pass full availability check and restore byte-for-byte identically!
        BackupRestorer restorer = new BackupRestorer();
        restorer.validateAvailability(repo, "LegacyWorld", r2.getVersionId());
        restorer.validateAvailability(repo, "LegacyWorld", r3.getVersionId());

        // Restore v2 and verify exact byte match
        Files.write(world.resolve("level.dat"), "corrupted".getBytes(StandardCharsets.UTF_8));
        restorer.restore(gameDir, savesDir, "LegacyWorld", repo, r2.getVersionId());
        assertArrayEquals(levelV2, Files.readAllBytes(world.resolve("level.dat")));
        assertArrayEquals(regionV2, Files.readAllBytes(world.resolve("region/r.0.0.mca")));
    }

    @Test
    public void preservesExistingCasVersionsInMixedRepositoryAndNoOpsWhenAlreadyCas()
            throws Exception {
        Path world = temp.newFolder("world-mixed-mig").toPath();
        Path repo = temp.newFolder("repo-mixed-mig").toPath();
        BackupRepository backups = new BackupRepository();

        byte[] v1Bytes = randomBytes(2048, 601L);
        byte[] v2Bytes = randomBytes(2048, 602L);

        // v1: legacy FULL
        Files.write(world.resolve("level.dat"), v1Bytes);
        BackupResult r1 = backups.createBackup(world, repo, "w", "W", BackupMode.FULL,
            BackupTrigger.MANUAL, RetentionPolicy.recentOnly(10), 5, 1000L,
            new BackupCancellation(), CompressionProfile.BALANCED, false, false,
            BackupMetadataRequest.none(), ProgressSink.NONE, BackgroundIoLimiter.unlimited());

        // v2: already Format 3 CAS
        Files.write(world.resolve("level.dat"), v2Bytes);
        BackupResult r2 = backups.createBackup(world, repo, "w", "W", BackupMode.INCREMENTAL,
            BackupTrigger.MANUAL, RetentionPolicy.recentOnly(10), 5, 2000L,
            new BackupCancellation(), CompressionProfile.BALANCED, true, false,
            BackupMetadataRequest.milestone("Already CAS"), ProgressSink.NONE, BackgroundIoLimiter.unlimited());

        BackupManagerService service = new BackupManagerService();
        BackupCatalog before = service.load(repo, "w");
        String existingCasRecipeSha = before.getVersions().get(1).getRecipeSha256();
        assertTrue(BackupManagerService.hasLegacyVersions(before));

        BackupManagerService.MigrationResult first = service.migrateLegacyToCas(
            repo, "w", new BackupCancellation(), ProgressSink.NONE);
        assertEquals(1, first.getMigratedVersions());
        assertEquals(1, first.getRemovedLegacyArchives());

        BackupCatalog after = service.load(repo, "w");
        assertEquals(2, after.getVersions().size());
        assertTrue(after.getVersions().get(0).isCas());
        assertEquals(r1.getVersionId(), after.getVersions().get(0).getId());
        assertEquals(r2.getVersionId(), after.getVersions().get(1).getId());
        assertEquals("Existing CAS recipe SHA must stay untouched",
            existingCasRecipeSha, after.getVersions().get(1).getRecipeSha256());

        // Re-running migration on CAS-only repo is a clean no-op
        BackupManagerService.MigrationResult second = service.migrateLegacyToCas(
            repo, "w", new BackupCancellation(), ProgressSink.NONE);
        assertEquals(0, second.getMigratedVersions());
        assertEquals(0, second.getRemovedLegacyArchives());
    }

    @Test
    public void abortsWithZeroDataLossWhenLegacyArchiveIsCorruptOrDiskSpaceInsufficient()
            throws Exception {
        Path world = temp.newFolder("world-corrupt-mig").toPath();
        Path repo = temp.newFolder("repo-corrupt-mig").toPath();
        BackupRepository backups = new BackupRepository();

        Files.write(world.resolve("level.dat"), randomBytes(4096, 701L));
        backups.createBackup(world, repo, "w", "W", BackupMode.FULL, BackupTrigger.MANUAL,
            RetentionPolicy.recentOnly(10), 5, 1000L, new BackupCancellation(),
            CompressionProfile.BALANCED, false, false, BackupMetadataRequest.none(),
            ProgressSink.NONE, BackgroundIoLimiter.unlimited());

        byte[] originalIndex = Files.readAllBytes(repo.resolve("index.json"));
        String zipName = new CatalogStore().load(repo).getVersions().get(0).getArchiveName();
        Path zipPath = repo.resolve(zipName);

        // 1) Insufficient disk space aborts upfront
        LegacyToCasMigrator tightDisk = new LegacyToCasMigrator(
            new ArchiveStore(), new CatalogStore(), path -> 1024L);
        try {
            tightDisk.migrate(repo, "w", new BackupCancellation(), ProgressSink.NONE);
            fail("Expected disk_space_archive");
        } catch (BackupException expected) {
            assertEquals("worldbackup.error.disk_space_archive", expected.getTranslationKey());
        }
        assertArrayEquals(originalIndex, Files.readAllBytes(repo.resolve("index.json")));
        assertTrue(Files.exists(zipPath));

        // 2) Corrupt legacy ZIP aborts before touching index.json or existing ZIP, leaving no new packs/recipes
        Files.write(zipPath, new byte[] { 1, 2, 3, 4 });
        try {
            new BackupManagerService().migrateLegacyToCas(
                repo, "w", new BackupCancellation(), ProgressSink.NONE);
            fail("Expected archive_corrupt");
        } catch (BackupException expected) {
            assertTrue(expected.getTranslationKey().startsWith("worldbackup.error.archive_corrupt"));
        }
        assertArrayEquals(originalIndex, Files.readAllBytes(repo.resolve("index.json")));
        assertTrue(Files.exists(zipPath));
        assertFalse(Files.exists(repo.resolve(PackStore.PACKS_DIR)));
        assertFalse(Files.exists(repo.resolve(CasRecipeStore.SNAPSHOTS_DIR)));
    }

    @Test
    public void rejectsPreexistingCollidingRecipeWithoutOverwritingOrDeletingItAndRollsBackPostPublishFailure()
            throws Exception {
        Path world = temp.newFolder("world-collide-mig").toPath();
        Path repo = temp.newFolder("repo-collide-mig").toPath();
        BackupRepository backups = new BackupRepository();

        Files.write(world.resolve("level.dat"), randomBytes(2048, 801L));
        BackupResult r1 = backups.createBackup(world, repo, "w", "W", BackupMode.FULL,
            BackupTrigger.MANUAL, RetentionPolicy.recentOnly(10), 5, 1000L,
            new BackupCancellation(), CompressionProfile.BALANCED, false, false,
            BackupMetadataRequest.none(), ProgressSink.NONE, BackgroundIoLimiter.unlimited());

        // Pre-place a colliding snapshots/<id>.wbsnap.gz file on disk (e.g. from prior state)
        Path snapshotsDir = Files.createDirectories(repo.resolve(CasRecipeStore.SNAPSHOTS_DIR));
        Path colliding = snapshotsDir.resolve(r1.getVersionId() + CasRecipeStore.RECIPE_EXT);
        byte[] sentinel = "DO-NOT-DESTROY".getBytes(StandardCharsets.UTF_8);
        Files.write(colliding, sentinel);

        try {
            new BackupManagerService().migrateLegacyToCas(
                repo, "w", new BackupCancellation(), ProgressSink.NONE);
            fail("Expected restore_chain failure on pre-existing colliding recipe");
        } catch (BackupException expected) {
            assertEquals("worldbackup.error.restore_chain", expected.getTranslationKey());
        }
        assertArrayEquals("Pre-existing colliding recipe must NOT be overwritten or deleted",
            sentinel, Files.readAllBytes(colliding));

        // Remove colliding sentinel and test post-publish failure inside recipe writer (e.g. readVerified throws)
        Files.delete(colliding);
        Files.delete(snapshotsDir);
        LegacyToCasMigrator failingAfterWrite = new LegacyToCasMigrator(
            new ArchiveStore(), new CatalogStore(), path -> Long.MAX_VALUE,
            (repository, archiveName, recipe, cancellation) -> {
                Path dir = CasRecipeStore.resolveSnapshotsDir(repository, true);
                try {
                    Files.write(dir.resolve(archiveName), "published-before-verify-fail".getBytes(StandardCharsets.UTF_8));
                } catch (java.io.IOException e) {
                    throw new RuntimeException(e);
                }
                throw new BackupException("worldbackup.error.archive_write");
            });
        try {
            failingAfterWrite.migrate(repo, "w", new BackupCancellation(), ProgressSink.NONE);
            fail("Expected archive_write");
        } catch (BackupException expected) {
            assertEquals("worldbackup.error.archive_write", expected.getTranslationKey());
        }
        assertFalse("Orphan recipe published before throw must be rolled back",
            Files.exists(repo.resolve(CasRecipeStore.SNAPSHOTS_DIR).resolve(
                r1.getVersionId() + CasRecipeStore.RECIPE_EXT)));
        assertFalse("Newly created snapshots/ dir must be removed on rollback",
            Files.exists(repo.resolve(CasRecipeStore.SNAPSHOTS_DIR)));
    }

    @Test
    public void migratesLegacyVersionContainingSessionLockInManifestAndRejectsOversizedZipStream()
            throws Exception {
        Path world = temp.newFolder("world-lock-mig").toPath();
        Path repo = temp.newFolder("repo-lock-mig").toPath();
        BackupRepository backups = new BackupRepository();

        byte[] levelBytes = randomBytes(1024, 810L);
        Files.write(world.resolve("level.dat"), levelBytes);
        BackupResult r1 = backups.createBackup(world, repo, "w", "W", BackupMode.FULL,
            BackupTrigger.MANUAL, RetentionPolicy.recentOnly(10), 5, 1000L,
            new BackupCancellation(), CompressionProfile.BALANCED, false, false,
            BackupMetadataRequest.none(), ProgressSink.NONE, BackgroundIoLimiter.unlimited());

        // Inject session.lock into the legacy manifest (simulating older format 1/2 snapshots)
        byte[] lockBytes = new byte[] { 1, 2, 3, 4, 5, 6, 7, 8 };
        Path lockFile = world.resolve("session.lock");
        Files.write(lockFile, lockBytes);
        long lockMtime = Files.getLastModifiedTime(lockFile).toMillis();
        String lockSha = PackStore.sha256Hex(lockBytes);
        CatalogStore store = new CatalogStore();
        BackupCatalog loaded = store.load(repo);
        BackupVersion v = loaded.getVersions().get(0);
        com.rlcmj.worldbackup.core.SnapshotManifest withLock =
            new com.rlcmj.worldbackup.core.SnapshotManifest(v.getManifest());
        withLock.put("session.lock", new com.rlcmj.worldbackup.core.FileFingerprint(
            lockBytes.length, lockMtime, lockSha));
        BackupVersion patched = new BackupVersion(v.getId(), v.getCreatedAt(), v.getTrigger(),
            v.getMode(), v.getArchiveName(), v.getParentId(), v.getBaseId(), v.isVisible(),
            v.getOriginalBytes() + lockBytes.length, v.getArchiveBytes(), v.getDurationMillis(), withLock,
            v.getChangedPaths(), v.getDeletedPaths());
        BackupCatalog patchedCat = BackupCatalog.empty(loaded.getWorldId(),
            loaded.getDisplayName(), loaded.getFormatVersion());
        patchedCat.add(patched);
        store.save(repo, patchedCat);

        // Rebuild legacy zip via ArchiveStore.write so metadata.json + data/session.lock are authentic
        Files.deleteIfExists(repo.resolve(v.getArchiveName()));
        new ArchiveStore().write(repo, v.getArchiveName(), world, withLock,
            Arrays.asList("level.dat", "session.lock"), java.util.Collections.emptyList(),
            new BackupCancellation(), CompressionProfile.BALANCED, ProgressSink.NONE,
            BackgroundIoLimiter.unlimited());

        BackupManagerService.MigrationResult mig = new BackupManagerService().migrateLegacyToCas(
            repo, "w", new BackupCancellation(), ProgressSink.NONE);
        assertEquals(1, mig.getMigratedVersions());
        BackupCatalog after = store.load(repo);
        assertFalse("Migrated CAS manifest must omit session.lock",
            after.getVersions().get(0).getManifest().getFiles().containsKey("session.lock"));
        new BackupRestorer().validateAvailability(repo, "w", r1.getVersionId());

        // Also verify extractAndVerifyToFile aborts as soon as bytes exceed expected.getSize()
        Path oversizedZip = temp.newFile("oversized.zip").toPath();
        try (java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(
                Files.newOutputStream(oversizedZip), StandardCharsets.UTF_8)) {
            zos.putNextEntry(new java.util.zip.ZipEntry("data/region/r.0.0.mca"));
            zos.write(new byte[128 * 1024]); // 128 KiB actual stream
            zos.closeEntry();
        }
        Path outTemp = temp.newFolder("extract-cap").toPath().resolve("out.mca");
        try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(oversizedZip.toFile(), StandardCharsets.UTF_8)) {
            com.rlcmj.worldbackup.core.FileFingerprint tinyExpected =
                new com.rlcmj.worldbackup.core.FileFingerprint(1024L, 0L,
                    "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc");
            try {
                LegacyToCasMigrator.extractAndVerifyToFile(zf, zf.getEntry("data/region/r.0.0.mca"),
                    outTemp, tinyExpected, "oversized.zip",
                    com.rlcmj.worldbackup.progress.ProgressStep.NONE, new BackupCancellation());
                fail("Expected archive_corrupt on oversized stream");
            } catch (BackupException expected) {
                assertTrue(expected.getTranslationKey().startsWith("worldbackup.error.archive_corrupt"));
                assertTrue("Must stop writing before streaming full 128 KiB", Files.size(outTemp) < 128 * 1024);
            }
        }
    }

    @Test
    public void zipFilePoolReusesOpenHandlesEvictsLruAndClosesCleanly() throws Exception {
        Path z1 = temp.newFile("pool-1.zip").toPath();
        Path z2 = temp.newFile("pool-2.zip").toPath();
        Path z3 = temp.newFile("pool-3.zip").toPath();
        for (Path z : Arrays.asList(z1, z2, z3)) {
            try (java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(
                    Files.newOutputStream(z), StandardCharsets.UTF_8)) {
                zos.putNextEntry(new java.util.zip.ZipEntry("data/test.txt"));
                zos.write("hello".getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }

        LegacyToCasMigrator.ZipFilePool pool = new LegacyToCasMigrator.ZipFilePool(2);
        java.util.zip.ZipFile h1;
        java.util.zip.ZipFile h2;
        java.util.zip.ZipFile h3;
        try {
            h1 = pool.get(z1);
            java.util.zip.ZipFile h1Again = pool.get(z1);
            assertSame("Repeated access must reuse cached ZipFile handle", h1, h1Again);
            assertEquals(1, pool.getOpenCount());

            h2 = pool.get(z2);
            assertNotNull(h2);
            assertEquals(2, pool.getOpenCount());

            // Touch z1 so z2 becomes least-recently-used; opening z3 must evict & close z2 while keeping z1
            assertSame(h1, pool.get(z1));
            h3 = pool.get(z3);
            assertNotNull(h3);
            assertEquals(2, pool.getOpenCount());
            assertSame("Recently used z1 must remain cached", h1, pool.get(z1));
            try {
                h2.getEntry("data/test.txt");
                fail("Evicted ZipFile handle must be closed");
            } catch (IllegalStateException expected) {
                // expected on closed ZipFile
            }
        } finally {
            pool.close();
        }
        assertEquals(0, pool.getOpenCount());
        try {
            h1.getEntry("data/test.txt");
            fail("Closed pool must close cached handle h1");
        } catch (IllegalStateException expected) { }
        try {
            h3.getEntry("data/test.txt");
            fail("Closed pool must close cached handle h3");
        } catch (IllegalStateException expected) { }
        try {
            pool.get(z1);
            fail("Closed pool must reject further get() calls");
        } catch (java.io.IOException expected) { }
    }

    private static byte[] randomBytes(int len, long seed) {
        byte[] out = new byte[len];
        new Random(seed).nextBytes(out);
        return out;
    }

    private static byte[] buildSyntheticAnvilRegion(int chunkCount, long seed) {
        Random rnd = new Random(seed);
        int totalSectors = 2 + chunkCount;
        byte[] out = new byte[totalSectors * 4096];
        ByteBuffer buf = ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN);
        for (int i = 0; i < chunkCount; i++) {
            int sectorOffset = 2 + i;
            buf.putInt(i * 4, (sectorOffset << 8) | 1);
            buf.putInt(4096 + i * 4, 1_700_000_000 + i);
            int base = sectorOffset * 4096;
            int payloadLen = 2048;
            buf.putInt(base, payloadLen + 1);
            out[base + 4] = 2; // zlib marker
            byte[] payload = new byte[payloadLen];
            rnd.nextBytes(payload);
            System.arraycopy(payload, 0, out, base + 5, payloadLen);
        }
        return out;
    }
}
