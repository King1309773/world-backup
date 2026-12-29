package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackgroundIoLimiter;
import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupCatalog;
import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.BackupMetadataRequest;
import com.rlcmj.worldbackup.core.BackupMode;
import com.rlcmj.worldbackup.core.BackupResult;
import com.rlcmj.worldbackup.core.BackupTrigger;
import com.rlcmj.worldbackup.core.CompressionProfile;
import com.rlcmj.worldbackup.core.RetentionPolicy;
import com.rlcmj.worldbackup.progress.OperationProgress;
import com.rlcmj.worldbackup.progress.ProgressKind;
import com.rlcmj.worldbackup.progress.ProgressSink;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeNoException;

public class WorldZipExporterTest {
    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void exportsCasSnapshotWithFileBlobBlobListInMemoryAndTempFileMcaRegionsOmittingSessionLock()
            throws Exception {
        Path gameDir = temp.newFolder("game-cas-export").toPath();
        Path world = Files.createDirectories(gameDir.resolve("saves/CasExportWorld"));
        Path repo = Files.createDirectories(gameDir.resolve("backups/CasExportWorld"));

        byte[] levelDat = randomBytes(2048, 101L);
        levelDat[0] = 0x1F;
        levelDat[1] = (byte) 0x8B;
        byte[] largeBlobList = randomBytes(PackStore.LARGE_FILE_THRESHOLD + 300 * 1024, 102L);
        byte[] mcaSmall = buildSyntheticAnvilRegion(16, 103L); // 64 KiB
        byte[] mcaLarge = buildSyntheticAnvilRegion(32, 104L); // 128 KiB

        Files.write(world.resolve("level.dat"), levelDat);
        Files.createDirectories(world.resolve("data"));
        Files.write(world.resolve("data/huge.bin"), largeBlobList);
        Files.createDirectories(world.resolve("region"));
        Files.write(world.resolve("region/r.0.0.mca"), mcaSmall);
        Files.createDirectories(world.resolve("DIM-1/region"));
        Files.write(world.resolve("DIM-1/region/r.1.-1.mca"), mcaLarge);
        Files.write(world.resolve("session.lock"), new byte[] { 0, 1, 2, 3, 4, 5, 6, 7 });

        BackupRepository backupRepo = new BackupRepository();
        BackupResult backup = backupRepo.createBackup(world, repo, "CasExportWorld", "CAS World",
            BackupMode.INCREMENTAL, BackupTrigger.MANUAL, RetentionPolicy.recentOnly(10), 5,
            1_700_000_000_000L, new BackupCancellation(), CompressionProfile.BALANCED,
            true, false, BackupMetadataRequest.none(), ProgressSink.NONE,
            BackgroundIoLimiter.unlimited());
        assertTrue(backup.isSuccess());

        // 1) Default exporter (<= 16 MiB threshold -> in-memory MCA reconstruction)
        OperationProgress exportProgress = new OperationProgress(ProgressKind.EXPORT);
        WorldZipExporter defaultExporter = new WorldZipExporter();
        WorldZipExporter.ExportResult first = defaultExporter.exportWorldZip(
            gameDir, "CasExportWorld", repo, backup.getVersionId(),
            new BackupCancellation(), exportProgress);
        exportProgress.succeed();

        assertEquals(gameDir.resolve(WorldZipExporter.EXPORTS_DIR_NAME).toRealPath(),
            first.getZipPath().getParent().toRealPath());
        assertTrue(first.getFileName().startsWith("CasExportWorld-"));
        assertTrue(first.getFileName().endsWith(".zip"));
        assertEquals(Files.size(first.getZipPath()), first.getZipBytes());
        assertEquals(4, first.getExportedFiles());
        assertZipMatchesExpectedFiles(first.getZipPath(), "CasExportWorld", expectedMap(
            "level.dat", levelDat,
            "data/huge.bin", largeBlobList,
            "region/r.0.0.mca", mcaSmall,
            "DIM-1/region/r.1.-1.mca", mcaLarge));

        // 2) Low in-memory MCA threshold (96 KiB) -> r.0.0.mca (64 KiB) in-memory, r.1.-1.mca (128 KiB) via temp file,
        // and same targetVersionId must append -2.zip without overwriting first export!
        WorldZipExporter splitThresholdExporter = new WorldZipExporter(96L * 1024L);
        WorldZipExporter.ExportResult second = splitThresholdExporter.exportWorldZip(
            gameDir, "CasExportWorld", repo, backup.getVersionId(),
            new BackupCancellation(), ProgressSink.NONE);
        assertNotEquals(first.getZipPath(), second.getZipPath());
        assertTrue("Expected -2.zip collision suffix, got " + second.getFileName(),
            second.getFileName().endsWith("-2.zip"));
        assertTrue(Files.exists(first.getZipPath()));
        assertZipMatchesExpectedFiles(second.getZipPath(), "CasExportWorld", expectedMap(
            "level.dat", levelDat,
            "data/huge.bin", largeBlobList,
            "region/r.0.0.mca", mcaSmall,
            "DIM-1/region/r.1.-1.mca", mcaLarge));
        assertNoBuildingTempFiles(gameDir.resolve(WorldZipExporter.EXPORTS_DIR_NAME));
    }

    @Test
    public void exportsLegacyMultiStepIncrementalZipChainExcludingDeletedFilesAndSessionLock()
            throws Exception {
        Path gameDir = temp.newFolder("game-legacy-export").toPath();
        Path world = Files.createDirectories(gameDir.resolve("saves/LegacyWorld"));
        Path repo = Files.createDirectories(gameDir.resolve("backups/LegacyWorld"));
        BackupRepository backupRepo = new BackupRepository();

        byte[] keepBytes = "keep across chain".getBytes(StandardCharsets.UTF_8);
        byte[] modV1 = "mod-v1".getBytes(StandardCharsets.UTF_8);
        byte[] modV2 = "mod-v2-updated".getBytes(StandardCharsets.UTF_8);
        byte[] levelV1 = randomBytes(512, 201L);
        byte[] levelV2 = randomBytes(768, 202L);
        byte[] addedIn2 = "added in delta 1".getBytes(StandardCharsets.UTF_8);
        byte[] finalBin = randomBytes(4096, 203L);

        // Link 1: FULL base
        Files.write(world.resolve("level.dat"), levelV1);
        Files.write(world.resolve("keep.txt"), keepBytes);
        Files.write(world.resolve("delete-me.txt"), "gone soon".getBytes(StandardCharsets.UTF_8));
        Files.write(world.resolve("modify-me.txt"), modV1);
        Files.write(world.resolve("session.lock"), new byte[] { 9, 9, 9, 9 });
        backupRepo.createBackup(world, repo, "LegacyWorld", "Legacy", BackupMode.INCREMENTAL,
            BackupTrigger.MANUAL, 10, 5, 10_000L, new BackupCancellation(),
            CompressionProfile.BALANCED, false, false, ProgressSink.NONE,
            BackgroundIoLimiter.unlimited());

        // Link 2: INCREMENTAL #1
        Files.delete(world.resolve("delete-me.txt"));
        Files.write(world.resolve("modify-me.txt"), modV2);
        Files.write(world.resolve("added-in-2.txt"), addedIn2);
        backupRepo.createBackup(world, repo, "LegacyWorld", "Legacy", BackupMode.INCREMENTAL,
            BackupTrigger.MANUAL, 10, 5, 20_000L, new BackupCancellation(),
            CompressionProfile.BALANCED, false, false, ProgressSink.NONE,
            BackgroundIoLimiter.unlimited());

        // Link 3: INCREMENTAL #2
        Files.write(world.resolve("level.dat"), levelV2);
        Files.createDirectories(world.resolve("sub"));
        Files.write(world.resolve("sub/final.bin"), finalBin);
        BackupResult link3 = backupRepo.createBackup(world, repo, "LegacyWorld", "Legacy",
            BackupMode.INCREMENTAL, BackupTrigger.MANUAL, 10, 5, 30_000L,
            new BackupCancellation(), CompressionProfile.BALANCED, false, false,
            ProgressSink.NONE, BackgroundIoLimiter.unlimited());

        BackupCatalog catalog = new CatalogStore().load(repo);
        assertEquals(BackupMode.INCREMENTAL,
            catalog.getVersions().get(catalog.getVersions().size() - 1).getMode());

        WorldZipExporter.ExportResult exported = new WorldZipExporter().exportWorldZip(
            gameDir, "LegacyWorld", repo, link3.getVersionId(),
            new BackupCancellation(), ProgressSink.NONE);

        assertEquals(5, exported.getExportedFiles());
        assertZipMatchesExpectedFiles(exported.getZipPath(), "LegacyWorld", expectedMap(
            "level.dat", levelV2,
            "keep.txt", keepBytes,
            "modify-me.txt", modV2,
            "added-in-2.txt", addedIn2,
            "sub/final.bin", finalBin));
        assertNoBuildingTempFiles(gameDir.resolve(WorldZipExporter.EXPORTS_DIR_NAME));
    }

    @Test
    public void corruptSourceCancellationAndSymlinkExportsDirLeaveZeroPartialFiles() throws Exception {
        Path gameDir = temp.newFolder("game-export-safety").toPath();
        Path world = Files.createDirectories(gameDir.resolve("saves/SafeWorld"));
        Path repo = Files.createDirectories(gameDir.resolve("backups/SafeWorld"));
        Files.write(world.resolve("level.dat"), randomBytes(64 * 1024, 301L));
        Files.write(world.resolve("extra.bin"), randomBytes(64 * 1024, 302L));

        BackupRepository backupRepo = new BackupRepository();
        BackupResult backup = backupRepo.createBackup(world, repo, "SafeWorld", "Safe",
            BackupMode.INCREMENTAL, BackupTrigger.MANUAL, RetentionPolicy.recentOnly(10), 5,
            50_000L, new BackupCancellation(), CompressionProfile.BALANCED, true, false,
            BackupMetadataRequest.none(), ProgressSink.NONE, BackgroundIoLimiter.unlimited());

        // 1) Mid-stream cancellation cleans up .building file
        BackupCancellation cancelMidStream = new BackupCancellation();
        AtomicInteger advances = new AtomicInteger();
        ProgressSink cancellingProgress = (stage, unit, total) -> new com.rlcmj.worldbackup.progress.ProgressStep() {
            @Override public void advance(long delta) {
                if (advances.incrementAndGet() >= 1) {
                    cancelMidStream.cancel();
                }
            }
            @Override public void set(long processed) { }
            @Override public void complete() { }
        };
        try {
            new WorldZipExporter().exportWorldZip(gameDir, "SafeWorld", repo,
                backup.getVersionId(), cancelMidStream, cancellingProgress);
            fail("Expected cancellation BackupException");
        } catch (BackupException expected) {
            assertEquals("worldbackup.error.cancelled", expected.getTranslationKey());
        }
        Path exportsDir = gameDir.resolve(WorldZipExporter.EXPORTS_DIR_NAME);
        if (Files.exists(exportsDir)) {
            assertNoFilesAtAll(exportsDir);
        }

        // 2) Corrupt CAS recipe aborts cleanly with zero output files
        String archiveName = new CatalogStore().load(repo).getVersions().get(0).getArchiveName();
        Path recipePath = repo.resolve("snapshots").resolve(archiveName);
        byte[] validRecipe = Files.readAllBytes(recipePath);
        Files.write(recipePath, new byte[] { 0x01, 0x02, 0x03 });
        try {
            new WorldZipExporter().exportWorldZip(gameDir, "SafeWorld", repo,
                backup.getVersionId(), new BackupCancellation(), ProgressSink.NONE);
            fail("Expected corrupt archive BackupException");
        } catch (BackupException expected) {
            assertTrue(expected.getTranslationKey().startsWith("worldbackup.error.archive_corrupt"));
        }
        if (Files.exists(exportsDir)) {
            assertNoFilesAtAll(exportsDir);
        }
        Files.write(recipePath, validRecipe);

        // 3) Symlinked worldbackup-exports directory is rejected
        Files.deleteIfExists(exportsDir);
        Path outside = temp.newFolder("outside-exports").toPath();
        try {
            Files.createSymbolicLink(exportsDir, outside);
        } catch (UnsupportedOperationException | IOException | SecurityException unavailable) {
            assumeNoException(unavailable);
        }
        try {
            new WorldZipExporter().prepareExportsDirectoryToOpen(gameDir);
            fail("Expected symlinked worldbackup-exports to be rejected");
        } catch (BackupException expected) {
            assertEquals("worldbackup.error.path_escape", expected.getTranslationKey());
        }
        try {
            new WorldZipExporter().exportWorldZip(gameDir, "SafeWorld", repo,
                backup.getVersionId(), new BackupCancellation(), ProgressSink.NONE);
            fail("Expected symlinked worldbackup-exports export to be rejected");
        } catch (BackupException expected) {
            assertEquals("worldbackup.error.path_escape", expected.getTranslationKey());
        }
    }

    @Test
    public void publishCancellationRaceRollsBackMovedExportAndTempMcaOverheadIsCheckedUpfront()
            throws Exception {
        Path gameDir = temp.newFolder("game-export-race-and-space").toPath();
        Path world = Files.createDirectories(gameDir.resolve("saves/RaceWorld"));
        Path repo = Files.createDirectories(gameDir.resolve("backups/RaceWorld"));
        byte[] mca128k = buildSyntheticAnvilRegion(32, 901L); // 128 KiB
        Files.write(world.resolve("level.dat"), randomBytes(4096, 902L));
        Files.createDirectories(world.resolve("region"));
        Files.write(world.resolve("region/r.0.0.mca"), mca128k);

        BackupResult backup = new BackupRepository().createBackup(world, repo, "RaceWorld", "Race",
            BackupMode.INCREMENTAL, BackupTrigger.MANUAL, RetentionPolicy.recentOnly(10), 5,
            60_000L, new BackupCancellation(), CompressionProfile.BALANCED, true, false,
            BackupMetadataRequest.none(), ProgressSink.NONE, BackgroundIoLimiter.unlimited());

        // 1) Disk-space check must account for expectedBytes (132 KiB) + temp >32KiB MCA region (128 KiB) = 260 KiB.
        // Providing 160 KiB (> expectedBytes, < expectedBytes + tempMca) must fail upfront with disk_space_archive!
        WorldZipExporter tightDiskExporter = new WorldZipExporter(
            new ArchiveStore(), new CatalogStore(), 32L * 1024L,
            location -> 160L * 1024L, Files::move);
        try {
            tightDiskExporter.exportWorldZip(gameDir, "RaceWorld", repo,
                backup.getVersionId(), new BackupCancellation(), ProgressSink.NONE);
            fail("Expected disk_space_archive when usable space lacks >threshold temp MCA headroom");
        } catch (BackupException expected) {
            assertEquals("worldbackup.error.disk_space_archive", expected.getTranslationKey());
        }
        Path exportsDir = gameDir.resolve(WorldZipExporter.EXPORTS_DIR_NAME);
        assertNoFilesAtAll(exportsDir);

        // 2) Cancellation racing immediately AFTER Files.move inside publishWithoutOverwriting must roll back target .zip!
        BackupCancellation raceCancel = new BackupCancellation();
        WorldZipExporter raceExporter = new WorldZipExporter(
            new ArchiveStore(), new CatalogStore(), 32L * 1024L,
            location -> Long.MAX_VALUE,
            (src, dst) -> {
                Files.move(src, dst);
                raceCancel.cancel();
            });
        try {
            raceExporter.exportWorldZip(gameDir, "RaceWorld", repo,
                backup.getVersionId(), raceCancel, ProgressSink.NONE);
            fail("Expected cancellation BackupException when cancel races during publish");
        } catch (BackupException expected) {
            assertEquals("worldbackup.error.cancelled", expected.getTranslationKey());
        }
        assertNoFilesAtAll(exportsDir);
    }

    @Test
    public void exportValidatesIdentityBeforeCreatingExportsDirAndUsesShortTempPrefixAndSkipsSessionLock()
            throws Exception {
        // 1) Shared constant with ConfigSnapshot
        assertEquals(com.rlcmj.worldbackup.config.ConfigSnapshot.EXPORTS_DIR_NAME,
            WorldZipExporter.EXPORTS_DIR_NAME);
        assertTrue(WorldZipExporter.STAGING_TEMP_PREFIX.length() <= 16);

        // 2) Mismatched worldId must fail BEFORE creating worldbackup-exports/
        Path gameDir = temp.newFolder("game-export-order").toPath();
        Path world = Files.createDirectories(gameDir.resolve("saves/RealWorld"));
        Path repo = Files.createDirectories(gameDir.resolve("backups/RealWorld"));
        Files.write(world.resolve("level.dat"), randomBytes(1024, 910L));
        BackupResult backup = new BackupRepository().createBackup(world, repo, "RealWorld", "Real",
            BackupMode.INCREMENTAL, BackupTrigger.MANUAL, RetentionPolicy.recentOnly(10), 5,
            70_000L, new BackupCancellation(), CompressionProfile.BALANCED, true, false,
            BackupMetadataRequest.none(), ProgressSink.NONE, BackgroundIoLimiter.unlimited());
        try {
            new WorldZipExporter().exportWorldZip(gameDir, "WrongWorld", repo,
                backup.getVersionId(), new BackupCancellation(), ProgressSink.NONE);
            fail("Expected catalog_mismatch");
        } catch (BackupException expected) {
            assertEquals("worldbackup.error.catalog_mismatch", expected.getTranslationKey());
        }
        assertFalse("worldbackup-exports/ must not be created when catalog identity check fails",
            Files.exists(gameDir.resolve(WorldZipExporter.EXPORTS_DIR_NAME)));

        // 3) CAS recipe/manifest containing session.lock pointing to an unstored SHA still exports cleanly
        BackupCatalog catalog = new CatalogStore().load(repo);
        com.rlcmj.worldbackup.core.BackupVersion v = catalog.getVersions().get(0);
        CasRecipeStore.CasRecipe oldRecipe = CasRecipeStore.readVerified(
            repo, v.getArchiveName(), v.getRecipeSha256(), new BackupCancellation());
        Map<String, CasRecipeStore.RecipeEntry> entriesWithLock = new java.util.TreeMap<>(oldRecipe.entries);
        String missingLockSha = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        entriesWithLock.put("session.lock", CasRecipeStore.RecipeEntry.fileBlob(8L, missingLockSha, null));
        CasRecipeStore.CasRecipe patchedRecipe = new CasRecipeStore.CasRecipe(
            oldRecipe.worldId, oldRecipe.versionId, entriesWithLock);
        CasRecipeStore.WrittenRecipe written = CasRecipeStore.write(
            repo, v.getArchiveName(), patchedRecipe, new BackupCancellation());
        com.rlcmj.worldbackup.core.SnapshotManifest patchedManifest =
            new com.rlcmj.worldbackup.core.SnapshotManifest(v.getManifest());
        patchedManifest.put("session.lock",
            new com.rlcmj.worldbackup.core.FileFingerprint(8L, 0L, missingLockSha));
        com.rlcmj.worldbackup.core.BackupVersion patchedVersion =
            com.rlcmj.worldbackup.core.BackupVersion.cas(v.getId(), v.getCreatedAt(), v.getTrigger(),
                v.getArchiveName(), v.getOriginalBytes() + 8L, v.getArchiveBytes(),
                v.getDurationMillis(), patchedManifest, written.sha256, v.getSemanticHash());
        BackupCatalog patchedCatalog = BackupCatalog.empty(catalog.getWorldId(),
            catalog.getDisplayName(), catalog.getFormatVersion());
        patchedCatalog.add(patchedVersion);
        new CatalogStore().save(repo, patchedCatalog);

        WorldZipExporter.ExportResult lockExport = new WorldZipExporter().exportWorldZip(
            gameDir, "RealWorld", repo, v.getId(), new BackupCancellation(), ProgressSink.NONE);
        assertEquals(1, lockExport.getExportedFiles());
        assertTrue(Files.exists(lockExport.getZipPath()));

        // 4) Stale .export-*.building and .region-*.building temps respect grace window and ACTIVE_STAGING
        Path exportsDir = gameDir.resolve(WorldZipExporter.EXPORTS_DIR_NAME);
        Path recentBuilding = Files.write(exportsDir.resolve(".export-recent.building"),
            new byte[] { 1, 2, 3 });
        Path oldBuilding = Files.write(exportsDir.resolve(".export-stale-crash.building"),
            new byte[] { 1, 2, 3 });
        Path oldRegion = Files.write(exportsDir.resolve(".region-stale-crash.building"),
            new byte[] { 1, 2, 3 });
        Path activeBuilding = Files.write(exportsDir.resolve(".export-in-flight.building"),
            new byte[] { 1, 2, 3 }).toAbsolutePath().normalize();
        java.nio.file.attribute.FileTime twoHoursAgo = java.nio.file.attribute.FileTime.fromMillis(
            System.currentTimeMillis() - 2L * 60L * 60L * 1000L);
        Files.setLastModifiedTime(oldBuilding, twoHoursAgo);
        Files.setLastModifiedTime(oldRegion, twoHoursAgo);
        Files.setLastModifiedTime(activeBuilding, twoHoursAgo);
        Path userZip = Files.write(exportsDir.resolve("keep-me.zip"), new byte[] { 4, 5 });
        WorldZipExporter.ACTIVE_STAGING.add(activeBuilding);
        try {
            WorldZipExporter.ExportResult secondExport = new WorldZipExporter().exportWorldZip(
                gameDir, "RealWorld", repo, v.getId(), new BackupCancellation(), ProgressSink.NONE);
            assertTrue(Files.exists(secondExport.getZipPath()));
            assertFalse("Old .export-*.building must be cleaned", Files.exists(oldBuilding));
            assertFalse("Old .region-*.building must be cleaned", Files.exists(oldRegion));
            assertTrue("Recent (< 1h) .export-*.building must be preserved", Files.exists(recentBuilding));
            assertTrue("Active in-flight staging temp must NEVER be deleted", Files.exists(activeBuilding));
            assertTrue("Unrelated user .zip must never be touched", Files.exists(userZip));
            assertTrue("Previous export .zip must remain intact", Files.exists(lockExport.getZipPath()));
        } finally {
            WorldZipExporter.ACTIVE_STAGING.remove(activeBuilding);
        }

        // 4) Long CJK worldId exports cleanly without staging temp filename overflow
        StringBuilder longWorldBuilder = new StringBuilder();
        for (int i = 0; i < 40; i++) longWorldBuilder.append("存档测试");
        String longWorldId = longWorldBuilder.toString();
        Path longGame = temp.newFolder("game-long-cjk").toPath();
        Path longWorld = Files.createDirectories(longGame.resolve("saves").resolve(longWorldId));
        Path longRepo = Files.createDirectories(longGame.resolve("backups").resolve(longWorldId));
        byte[] longLevel = randomBytes(512, 911L);
        Files.write(longWorld.resolve("level.dat"), longLevel);
        BackupResult longBackup = new BackupRepository().createBackup(longWorld, longRepo,
            longWorldId, longWorldId, BackupMode.INCREMENTAL, BackupTrigger.MANUAL,
            RetentionPolicy.recentOnly(10), 5, 80_000L, new BackupCancellation(),
            CompressionProfile.BALANCED, true, false, BackupMetadataRequest.none(),
            ProgressSink.NONE, BackgroundIoLimiter.unlimited());
        WorldZipExporter.ExportResult longExport = new WorldZipExporter().exportWorldZip(
            longGame, longWorldId, longRepo, longBackup.getVersionId(),
            new BackupCancellation(), ProgressSink.NONE);
        assertEquals(1, longExport.getExportedFiles());
        assertZipMatchesExpectedFiles(longExport.getZipPath(), longWorldId,
            expectedMap("level.dat", longLevel));
    }

    @Test
    public void exportsHealthyCasVersionEvenWhenUnrelatedPackIsCorruptWhileFailingAffectedVersion()
            throws Exception {
        Path gameDir = temp.newFolder("game-corrupt-pack-isolation").toPath();
        Path world = Files.createDirectories(gameDir.resolve("saves/IsoWorld"));
        Path repo = Files.createDirectories(gameDir.resolve("backups/IsoWorld"));
        BackupRepository backups = new BackupRepository();

        // v1 -> pack 1 (unique file1)
        byte[] v1Level = randomBytes(1024, 951L);
        Files.write(world.resolve("level.dat"), v1Level);
        BackupResult r1 = backups.createBackup(world, repo, "IsoWorld", "Iso",
            BackupMode.INCREMENTAL, BackupTrigger.MANUAL, RetentionPolicy.recentOnly(10), 5,
            10_000L, new BackupCancellation(), CompressionProfile.BALANCED, true, false,
            BackupMetadataRequest.none(), ProgressSink.NONE, BackgroundIoLimiter.unlimited());
        Path pack1 = null;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(repo.resolve(PackStore.PACKS_DIR), "*.wbpk")) {
            for (Path p : ds) pack1 = p;
        }
        assertNotNull(pack1);

        // v2 -> pack 2 (completely distinct content, zero dependency on pack 1)
        byte[] v2Level = randomBytes(1024, 952L);
        Files.write(world.resolve("level.dat"), v2Level);
        BackupResult r2 = backups.createBackup(world, repo, "IsoWorld", "Iso",
            BackupMode.INCREMENTAL, BackupTrigger.MANUAL, RetentionPolicy.recentOnly(10), 5,
            20_000L, new BackupCancellation(), CompressionProfile.BALANCED, true, false,
            BackupMetadataRequest.none(), ProgressSink.NONE, BackgroundIoLimiter.unlimited());

        // Corrupt pack 1 on disk!
        Files.write(pack1, new byte[] { 0x00, 0x01, 0x02, 0x03 });

        // Exporting healthy v2 MUST succeed despite corrupt pack 1!
        WorldZipExporter exporter = new WorldZipExporter();
        WorldZipExporter.ExportResult healthyExport = exporter.exportWorldZip(
            gameDir, "IsoWorld", repo, r2.getVersionId(),
            new BackupCancellation(), ProgressSink.NONE);
        assertEquals(1, healthyExport.getExportedFiles());
        assertZipMatchesExpectedFiles(healthyExport.getZipPath(), "IsoWorld",
            expectedMap("level.dat", v2Level));

        // Exporting affected v1 MUST fail naming the corrupt pack!
        try {
            exporter.exportWorldZip(gameDir, "IsoWorld", repo, r1.getVersionId(),
                new BackupCancellation(), ProgressSink.NONE);
            fail("Expected corrupt pack error when exporting affected v1");
        } catch (BackupException expected) {
            assertEquals("worldbackup.error.archive_corrupt_named", expected.getTranslationKey());
            assertEquals(pack1.getFileName().toString(), expected.getArguments()[0]);
        }
    }

    private static void assertZipMatchesExpectedFiles(Path zipPath, String worldFolder,
            Map<String, byte[]> expectedRelativeFiles) throws IOException {
        Map<String, byte[]> actual = new HashMap<>();
        String prefix = worldFolder + "/";
        try (ZipFile zip = new ZipFile(zipPath.toFile(), StandardCharsets.UTF_8)) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                assertFalse("Unexpected directory entry: " + entry.getName(), entry.isDirectory());
                assertTrue("Entry must start with " + prefix + ", got " + entry.getName(),
                    entry.getName().startsWith(prefix));
                String rel = entry.getName().substring(prefix.length());
                assertNotEquals("session.lock must never be exported", "session.lock", rel);
                assertFalse("Duplicate entry " + rel, actual.containsKey(rel));
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                try (InputStream in = zip.getInputStream(entry)) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) >= 0) {
                        out.write(buf, 0, n);
                    }
                }
                actual.put(rel, out.toByteArray());
            }
        }
        assertEquals(expectedRelativeFiles.keySet(), actual.keySet());
        for (Map.Entry<String, byte[]> pair : expectedRelativeFiles.entrySet()) {
            assertArrayEquals("Mismatch for " + pair.getKey(),
                pair.getValue(), actual.get(pair.getKey()));
        }
    }

    private static void assertNoBuildingTempFiles(Path dir) throws IOException {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (Path p : stream) {
                assertFalse("Stale temp file left behind: " + p.getFileName(),
                    p.getFileName().toString().endsWith(".building"));
            }
        }
    }

    private static void assertNoFilesAtAll(Path dir) throws IOException {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (Path p : stream) {
                fail("Unexpected file left behind after failed export: " + p.getFileName());
            }
        }
    }

    private static Map<String, byte[]> expectedMap(Object... pairs) {
        Map<String, byte[]> map = new HashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            map.put((String) pairs[i], (byte[]) pairs[i + 1]);
        }
        return map;
    }

    private static byte[] buildSyntheticAnvilRegion(int totalSectors, long seed) {
        byte[] region = new byte[totalSectors * AnvilRegionCodec.SECTOR_BYTES];
        Random rng = new Random(seed);
        ByteBuffer header = ByteBuffer.wrap(region, 0, AnvilRegionCodec.SECTOR_BYTES)
            .order(ByteOrder.BIG_ENDIAN);
        // Chunk 0 at sector 2 (2 sectors)
        header.putInt(0, (2 << 8) | 2);
        writeChunkPayload(region, 2, 5000, rng);
        // Non-zero gap at sector 5
        if (totalSectors > 6) {
            byte[] gap = new byte[AnvilRegionCodec.SECTOR_BYTES];
            rng.nextBytes(gap);
            System.arraycopy(gap, 0, region, 5 * AnvilRegionCodec.SECTOR_BYTES, gap.length);
        }
        // Chunk 7 at sector (totalSectors - 3) (3 sectors)
        if (totalSectors >= 10) {
            int offset = totalSectors - 3;
            header.putInt(7 * 4, (offset << 8) | 3);
            writeChunkPayload(region, offset, 9000, rng);
        }
        return region;
    }

    private static void writeChunkPayload(byte[] region, int sectorOffset, int payloadLen, Random rng) {
        int bytePos = sectorOffset * AnvilRegionCodec.SECTOR_BYTES;
        ByteBuffer buf = ByteBuffer.wrap(region, bytePos, 4 + payloadLen).order(ByteOrder.BIG_ENDIAN);
        buf.putInt(payloadLen);
        byte[] payload = new byte[payloadLen];
        rng.nextBytes(payload);
        payload[0] = 2; // zlib compression type marker
        System.arraycopy(payload, 0, region, bytePos + 4, payloadLen);
    }

    private static byte[] randomBytes(int len, long seed) {
        byte[] out = new byte[len];
        new Random(seed).nextBytes(out);
        return Arrays.copyOf(out, len);
    }

    @Test
    public void exportsSafetyCopyToVerifiedStandaloneZipWithoutMutatingSourceOrOverwriting()
            throws Exception {
        Path gameDir = temp.newFolder("game-safety-export").toPath().toRealPath();
        Path safetyRoot = Files.createDirectories(gameDir.resolve("restore-safety"));
        String copyName = "MyWorld-20261229-120000-000";
        Path safetyCopy = Files.createDirectories(safetyRoot.resolve(copyName));
        byte[] levelBytes = randomBytes(1500, 31L);
        byte[] regionBytes = randomBytes(8192, 32L);
        Files.write(safetyCopy.resolve("level.dat"), levelBytes);
        Files.createDirectories(safetyCopy.resolve("region"));
        Files.write(safetyCopy.resolve("region/r.0.0.mca"), regionBytes);
        Files.write(safetyCopy.resolve("session.lock"), "ignore-me".getBytes(StandardCharsets.UTF_8));

        WorldZipExporter exporter = new WorldZipExporter();
        WorldZipExporter.ExportResult first = exporter.exportSafetyCopyZip(
            gameDir, "MyWorld", copyName, new BackupCancellation(), ProgressSink.NONE);
        assertEquals(copyName + ".zip", first.getFileName());
        assertEquals(2, first.getExportedFiles());
        assertTrue(Files.exists(first.getZipPath()));

        try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(
                first.getZipPath().toFile(), StandardCharsets.UTF_8)) {
            assertNotNull(zf.getEntry("MyWorld/level.dat"));
            assertNotNull(zf.getEntry("MyWorld/region/r.0.0.mca"));
            assertNull("session.lock must not be exported", zf.getEntry("MyWorld/session.lock"));
        }

        // Second export publishes without overwriting first
        WorldZipExporter.ExportResult second = exporter.exportSafetyCopyZip(
            gameDir, "MyWorld", copyName, new BackupCancellation(), ProgressSink.NONE);
        assertEquals(copyName + "-2.zip", second.getFileName());
        assertTrue(Files.exists(first.getZipPath()));
        assertTrue(Files.exists(second.getZipPath()));
        // Source safety copy untouched
        assertArrayEquals(levelBytes, Files.readAllBytes(safetyCopy.resolve("level.dat")));

        // Rejects wrong-world / invalid safety copy names
        try {
            exporter.exportSafetyCopyZip(gameDir, "OtherWorld", copyName,
                new BackupCancellation(), ProgressSink.NONE);
            fail("Expected path_escape for mismatched worldId");
        } catch (BackupException expected) {
            assertEquals("worldbackup.error.path_escape", expected.getTranslationKey());
        }

        // Honors cancellation
        BackupCancellation cancelled = new BackupCancellation();
        cancelled.cancel();
        try {
            exporter.exportSafetyCopyZip(gameDir, "MyWorld", copyName, cancelled, ProgressSink.NONE);
            fail("Expected cancellation");
        } catch (BackupException expected) {
            assertEquals("worldbackup.error.cancelled", expected.getTranslationKey());
        }

        // Empty or session.lock-only safety copy fails cleanly with worldbackup.error.safety_empty
        String emptyCopyName = "MyWorld-20261229-120100-000";
        Path emptyCopy = Files.createDirectories(safetyRoot.resolve(emptyCopyName));
        Files.write(emptyCopy.resolve("session.lock"), "lock".getBytes(StandardCharsets.UTF_8));
        try {
            exporter.exportSafetyCopyZip(gameDir, "MyWorld", emptyCopyName,
                new BackupCancellation(), ProgressSink.NONE);
            fail("Expected worldbackup.error.safety_empty for session.lock-only copy");
        } catch (BackupException expected) {
            assertEquals("worldbackup.error.safety_empty", expected.getTranslationKey());
        }

        // DiskSpaceCheck enforces ZIP framing reserve above raw expectedBytes
        WorldZipExporter tightExporter = new WorldZipExporter(
            new ArchiveStore(), new CatalogStore(),
            WorldZipExporter.DEFAULT_IN_MEMORY_MCA_THRESHOLD_BYTES,
            path -> levelBytes.length + regionBytes.length + 100L, // below 64 KiB framing reserve
            Files::move);
        try {
            tightExporter.exportSafetyCopyZip(gameDir, "MyWorld", copyName,
                new BackupCancellation(), ProgressSink.NONE);
            fail("Expected worldbackup.error.disk_space_archive when usable space lacks framing reserve");
        } catch (BackupException expected) {
            assertEquals("worldbackup.error.disk_space_archive", expected.getTranslationKey());
        }

        // Single-pass safety export streams directly without running a redundant HASH_FILES pre-scan
        final java.util.List<com.rlcmj.worldbackup.progress.ProgressStage> stages = new java.util.ArrayList<>();
        ProgressSink recordingSink = (stage, unit, total) -> {
            stages.add(stage);
            return com.rlcmj.worldbackup.progress.ProgressStep.NONE;
        };
        WorldZipExporter.ExportResult tracked = exporter.exportSafetyCopyZip(
            gameDir, "MyWorld", copyName, new BackupCancellation(), recordingSink);
        assertEquals(2, tracked.getExportedFiles());
        assertFalse("Safety export should not run a separate HASH_FILES pre-scan pass",
            stages.contains(com.rlcmj.worldbackup.progress.ProgressStage.HASH_FILES));
        assertTrue(stages.contains(com.rlcmj.worldbackup.progress.ProgressStage.ARCHIVE_WRITE));
        assertTrue(stages.contains(com.rlcmj.worldbackup.progress.ProgressStage.ARCHIVE_VERIFY));
    }

    @Test
    public void clampsOverlongExportFilenameStemsSafelyAndPreservesSuffix() throws Exception {
        assertEquals("ShortWorld-20261229-120000-abcd1234",
            WorldZipExporter.clampExportStem("ShortWorld-20261229-120000-abcd1234"));

        StringBuilder longWorld = new StringBuilder();
        for (int i = 0; i < 210; i++) {
            longWorld.append('w');
        }
        String rawStem = longWorld.toString() + "-20261229-120000-abcd1234";
        String clamped = WorldZipExporter.clampExportStem(rawStem);
        assertTrue("Clamped stem must be <= 200 chars, got " + clamped.length(),
            clamped.length() <= 200);
        assertTrue("Clamped stem should preserve trailing timestamp/shortId suffix",
            clamped.endsWith("-20261229-120000-abcd1234"));
        assertEquals(clamped, com.rlcmj.worldbackup.core.PortablePaths.requireSafeBasename(clamped));

        // Edge case: stem with dots/spaces right before the truncation boundary
        StringBuilder dotted = new StringBuilder();
        for (int i = 0; i < 220; i++) {
            dotted.append(i % 5 == 0 ? '.' : 'a');
        }
        String clampedDotted = WorldZipExporter.clampExportStem(dotted.toString());
        assertTrue(clampedDotted.length() <= 200);
        assertFalse("Clamped stem must not end with dot or space",
            clampedDotted.endsWith(".") || clampedDotted.endsWith(" "));
        assertEquals(clampedDotted,
            com.rlcmj.worldbackup.core.PortablePaths.requireSafeBasename(clampedDotted));

        // Edge case: multi-byte CJK world name bounded by UTF-8 byte budget (<= 240 bytes)
        StringBuilder cjk = new StringBuilder();
        for (int i = 0; i < 100; i++) {
            cjk.append('\u4E16'); // '世' = 3 UTF-8 bytes
        }
        String cjkRaw = cjk.toString() + "-20261229-120000-abcd1234";
        String cjkClamped = WorldZipExporter.clampExportStem(cjkRaw);
        assertTrue("CJK clamped stem must be <= 240 UTF-8 bytes, got "
            + cjkClamped.getBytes(StandardCharsets.UTF_8).length,
            cjkClamped.getBytes(StandardCharsets.UTF_8).length <= 240);
        assertTrue("CJK clamped stem should preserve suffix",
            cjkClamped.endsWith("-20261229-120000-abcd1234"));

        // Edge case: supplementary Unicode surrogate pairs must never be split in half
        StringBuilder emoji = new StringBuilder();
        for (int i = 0; i < 80; i++) {
            emoji.append("\uD83D\uDE80"); // rocket emoji: 2 UTF-16 chars, 4 UTF-8 bytes
        }
        String emojiClamped = WorldZipExporter.clampExportStem(emoji.toString());
        assertTrue(emojiClamped.getBytes(StandardCharsets.UTF_8).length <= 240);
        for (int i = 0; i < emojiClamped.length(); i++) {
            char c = emojiClamped.charAt(i);
            if (Character.isHighSurrogate(c)) {
                assertTrue("Lone high surrogate at index " + i,
                    i + 1 < emojiClamped.length() && Character.isLowSurrogate(emojiClamped.charAt(i + 1)));
                i++;
            } else {
                assertFalse("Lone low surrogate at index " + i, Character.isLowSurrogate(c));
            }
        }

        // Edge case: Windows reserved name after truncation falls back while preserving suffix
        StringBuilder reserved = new StringBuilder("CON");
        for (int i = 0; i < 210; i++) reserved.append('.');
        String reservedClamped = WorldZipExporter.clampExportStem(
            reserved.toString() + "-20261229-120000-abcd1234");
        assertTrue(reservedClamped.endsWith("-20261229-120000-abcd1234"));
        assertEquals(reservedClamped,
            com.rlcmj.worldbackup.core.PortablePaths.requireSafeBasename(reservedClamped));
    }

    @Test
    public void exportsWorldZipViaCatalogSelectorInSingleLockAndPropagatesSelectorFailure()
            throws Exception {
        Path gameDir = temp.newFolder("game-selector-export").toPath().toRealPath();
        Path world = temp.newFolder("world-selector").toPath().toRealPath();
        Path repo = temp.newFolder("repo-selector").toPath().toRealPath();
        byte[] levelData = randomBytes(1024, 701L);
        Files.write(world.resolve("level.dat"), levelData);

        BackupRepository backups = new BackupRepository();
        BackupResult r1 = backups.createBackup(world, repo, "SelWorld", "Sel",
            BackupMode.INCREMENTAL, BackupTrigger.MANUAL, RetentionPolicy.recentOnly(10), 5,
            10_000L, new BackupCancellation(), CompressionProfile.BALANCED, true, false,
            BackupMetadataRequest.none(), ProgressSink.NONE, BackgroundIoLimiter.unlimited());

        final int[] selectorCalls = { 0 };
        WorldZipExporter exporter = new WorldZipExporter();
        WorldZipExporter.ExportResult exported = exporter.exportWorldZip(
            gameDir, "SelWorld", repo,
            catalog -> {
                selectorCalls[0]++;
                assertEquals("SelWorld", catalog.getWorldId());
                return r1.getVersionId();
            },
            new BackupCancellation(), ProgressSink.NONE);
        assertEquals(1, selectorCalls[0]);
        assertEquals(1, exported.getExportedFiles());
        assertZipMatchesExpectedFiles(exported.getZipPath(), "SelWorld",
            expectedMap("level.dat", levelData));

        try {
            exporter.exportWorldZip(gameDir, "SelWorld", repo,
                catalog -> { throw new BackupException("worldbackup.command.export.unknown_version", "missing"); },
                new BackupCancellation(), ProgressSink.NONE);
            fail("Expected selector BackupException to propagate");
        } catch (BackupException expected) {
            assertEquals("worldbackup.command.export.unknown_version", expected.getTranslationKey());
        }

        // Missing repository notifies selector(null) cleanly without swallowing other errors
        Path absentRepo = gameDir.resolve("never-created-repo");
        try {
            exporter.exportWorldZip(gameDir, "SelWorld", absentRepo,
                catalog -> {
                    assertNull(catalog);
                    throw new BackupException("worldbackup.command.list.empty");
                },
                new BackupCancellation(), ProgressSink.NONE);
            fail("Expected selector(null) exception for missing repo");
        } catch (BackupException expected) {
            assertEquals("worldbackup.command.list.empty", expected.getTranslationKey());
        }

        // Blank selector return throws IllegalArgumentException directly (not wrapped as archive_write)
        try {
            exporter.exportWorldZip(gameDir, "SelWorld", repo, catalog -> "   ",
                new BackupCancellation(), ProgressSink.NONE);
            fail("Expected IllegalArgumentException for blank selector result");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }
}
