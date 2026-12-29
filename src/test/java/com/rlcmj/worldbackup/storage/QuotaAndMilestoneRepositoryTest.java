package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.config.ConfigSnapshot;
import com.rlcmj.worldbackup.config.WorldBackupConfig;
import com.rlcmj.worldbackup.core.BackgroundIoLimiter;
import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupCatalog;
import com.rlcmj.worldbackup.core.BackupMetadataRequest;
import com.rlcmj.worldbackup.core.BackupMode;
import com.rlcmj.worldbackup.core.BackupQuotaWarning;
import com.rlcmj.worldbackup.core.BackupResult;
import com.rlcmj.worldbackup.core.BackupTrigger;
import com.rlcmj.worldbackup.core.BackupVersion;
import com.rlcmj.worldbackup.core.CompressionProfile;
import com.rlcmj.worldbackup.core.RetentionPolicy;
import com.rlcmj.worldbackup.core.SnapshotManifest;
import com.rlcmj.worldbackup.progress.ProgressSink;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Random;

import static org.junit.Assert.*;

public class QuotaAndMilestoneRepositoryTest {
    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    @After
    public void resetConfig() {
        WorldBackupConfig.mode = BackupMode.INCREMENTAL;
        WorldBackupConfig.chunkDeduplicationEnabled = true;
        WorldBackupConfig.skipUnchangedBackups = true;
        WorldBackupConfig.maxVersions = 10;
        WorldBackupConfig.dailyRetentionCount = 0;
        WorldBackupConfig.weeklyRetentionCount = 0;
        WorldBackupConfig.maxRepositorySizeMiB = 0;
    }

    @Test
    public void milestoneRequestAtomicallySavesPinnedLabelAndPromotesOverwriteMode() throws Exception {
        Path gameDir = temp.newFolder("game-ms").toPath();
        Path world = Files.createDirectories(gameDir.resolve("saves/WorldMs"));
        Files.write(world.resolve("level.dat"), randomBytes(4096, 1L));
        Path repo = gameDir.resolve("backups/WorldMs");

        // Configure OVERWRITE mode; milestone must promote to FULL so pinning is legal and upgrades Format 1 -> 2!
        WorldBackupConfig.mode = BackupMode.OVERWRITE;
        WorldBackupConfig.chunkDeduplicationEnabled = false;
        ConfigSnapshot cfg = ConfigSnapshot.capture(gameDir, world);

        BackupRepository repository = new BackupRepository();
        BackupMetadataRequest milestone = BackupMetadataRequest.milestone("打末影龙前");
        SnapshotPlan plan = repository.preflight(world, repo, "WorldMs", "WorldMs", cfg,
            milestone, new BackupCancellation(), ProgressSink.NONE, BackgroundIoLimiter.unlimited());
        Path stagedDir = Files.createDirectories(temp.newFolder("staged-ms").toPath().resolve("WorldMs"));
        Files.copy(world.resolve("level.dat"), stagedDir.resolve("level.dat"));
        SnapshotInput input = new SnapshotInput(stagedDir, new SnapshotManifest(),
            java.util.Collections.singleton("level.dat"),
            java.util.Collections.singleton("level.dat"), plan);

        BackupResult res = repository.createBackup(input, plan, BackupTrigger.MANUAL, 1000L,
            new BackupCancellation(), ProgressSink.NONE, BackgroundIoLimiter.unlimited());
        assertTrue(res.isSuccess());
        assertTrue(res.isPinned());
        assertEquals("打末影龙前", res.getLabel());
        assertEquals(BackupQuotaWarning.NONE, res.getQuotaWarning());

        BackupCatalog saved = new CatalogStore().load(repo);
        assertEquals(BackupCatalog.METADATA_FORMAT_VERSION, saved.getFormatVersion());
        assertEquals(1, saved.getVersions().size());
        BackupVersion v = saved.getVersions().get(0);
        assertEquals(BackupMode.FULL, v.getMode());
        assertTrue(v.isPinned());
        assertEquals("打末影龙前", v.getLabel());
    }

    @Test
    public void casQuotaEvictsOldestOrdinaryBackupsInOneBatchWhileKeepingPinnedAndNewest() throws Exception {
        Path world = temp.newFolder("world-cas-quota").toPath();
        Path repo = temp.newFolder("repo-cas-quota").toPath();
        BackupRepository repository = new BackupRepository();

        // Create 1 pinned milestone (~350 KiB) + 3 ordinary CAS backups (~350 KiB unique each -> > 1.3 MiB total)
        Files.write(world.resolve("pin.bin"), randomBytes(350 * 1024, 10L));
        BackupResult pinRes = repository.createBackup(world, repo, "w", "W", BackupMode.INCREMENTAL,
            BackupTrigger.MANUAL, RetentionPolicy.recentOnly(10), 5, 1000L, new BackupCancellation(),
            CompressionProfile.BALANCED, true, false, BackupMetadataRequest.milestone("Locked Base"),
            ProgressSink.NONE, BackgroundIoLimiter.unlimited());
        assertTrue(pinRes.isPinned());
        Files.delete(world.resolve("pin.bin"));

        for (int i = 1; i <= 2; i++) {
            Path f = world.resolve("ord-" + i + ".bin");
            Files.write(f, randomBytes(350 * 1024, 20L + i));
            repository.createBackup(world, repo, "w", "W", BackupMode.INCREMENTAL,
                BackupTrigger.SCHEDULED, RetentionPolicy.recentOnly(10), 5, 1000L + i * 1000L,
                new BackupCancellation(), CompressionProfile.BALANCED, true, false,
                BackupMetadataRequest.none(), ProgressSink.NONE, BackgroundIoLimiter.unlimited());
            Files.delete(f);
        }

        // Now create ordinary #3 with a 900 KiB quota (enough for pinned 350 KiB + newest 350 KiB = ~700 KiB,
        // forcing eviction of ord-1 and ord-2 + eager pack compaction!)
        Files.write(world.resolve("ord-3.bin"), randomBytes(350 * 1024, 99L));
        RetentionPolicy quotaPolicy = RetentionPolicy.of(10, 0, 0, 900L * 1024L, ZoneOffset.UTC);
        BackupResult res3 = repository.createBackup(world, repo, "w", "W", BackupMode.INCREMENTAL,
            BackupTrigger.SCHEDULED, quotaPolicy, 5, 5000L, new BackupCancellation(),
            CompressionProfile.BALANCED, true, false, BackupMetadataRequest.none(),
            ProgressSink.NONE, BackgroundIoLimiter.unlimited());

        assertTrue(res3.isSuccess());
        assertEquals(BackupQuotaWarning.NONE, res3.getQuotaWarning());
        BackupCatalog after = new CatalogStore().load(repo);
        List<BackupVersion> versions = after.getVersions();
        assertEquals("Only pinned + newest backup should remain", 2, versions.size());
        assertTrue(versions.get(0).isPinned());
        assertEquals(res3.getVersionId(), versions.get(1).getId());

        RepositoryStorageStats diskStats = new BackupManagerService()
            .measureInitialStorage(repo, after, new BackupCancellation());
        assertTrue("Disk bytes should drop under 900 KiB after batched compaction, got "
            + diskStats.getDiskBytes(), diskStats.getDiskBytes() <= 900L * 1024L);
    }

    @Test
    public void quotaNeverDeletesPinnedOrNewestBackupAndWarnsWhenProtectedExceedsOrCorruptBlocks() throws Exception {
        Path world = temp.newFolder("world-protected").toPath();
        Path repo = temp.newFolder("repo-protected").toPath();
        BackupRepository repository = new BackupRepository();

        // Pinned backup alone is 400 KiB; set tiny 100 KiB quota -> must keep both pinned and newest, and emit EXCEEDED_BY_PROTECTED_BACKUPS!
        Files.write(world.resolve("pin.bin"), randomBytes(400 * 1024, 41L));
        repository.createBackup(world, repo, "w", "W", BackupMode.INCREMENTAL,
            BackupTrigger.MANUAL, RetentionPolicy.recentOnly(10), 5, 1000L, new BackupCancellation(),
            CompressionProfile.BALANCED, true, false, BackupMetadataRequest.milestone("KeepMe"),
            ProgressSink.NONE, BackgroundIoLimiter.unlimited());

        Files.write(world.resolve("new.bin"), randomBytes(200 * 1024, 42L));
        RetentionPolicy tinyQuota = RetentionPolicy.of(10, 0, 0, 100L * 1024L, ZoneOffset.UTC);
        BackupResult res = repository.createBackup(world, repo, "w", "W", BackupMode.INCREMENTAL,
            BackupTrigger.MANUAL, tinyQuota, 5, 2000L, new BackupCancellation(),
            CompressionProfile.BALANCED, true, false, BackupMetadataRequest.none(),
            ProgressSink.NONE, BackgroundIoLimiter.unlimited());
        assertTrue(res.isSuccess());
        assertEquals(BackupQuotaWarning.EXCEEDED_BY_PROTECTED_BACKUPS, res.getQuotaWarning());
        assertEquals(2, new CatalogStore().load(repo).getVersions().size());

        // Now corrupt the pinned recipe on disk and run another backup under quota:
        // must NOT evict the healthy previous ordinary backup, and must return BLOCKED_BY_CORRUPT_ARCHIVE!
        BackupVersion firstPinned = new CatalogStore().load(repo).getVersions().get(0);
        Files.write(repo.resolve("snapshots").resolve(firstPinned.getArchiveName()), new byte[] { 1, 2, 3 });
        Files.write(world.resolve("third.bin"), randomBytes(64 * 1024, 43L));
        BackupResult blockedRes = repository.createBackup(world, repo, "w", "W", BackupMode.INCREMENTAL,
            BackupTrigger.MANUAL, tinyQuota, 5, 3000L, new BackupCancellation(),
            CompressionProfile.BALANCED, true, false, BackupMetadataRequest.none(),
            ProgressSink.NONE, BackgroundIoLimiter.unlimited());
        assertTrue(blockedRes.isSuccess());
        assertEquals(BackupQuotaWarning.BLOCKED_BY_CORRUPT_ARCHIVE, blockedRes.getQuotaWarning());
        assertEquals("Corrupt recipe must abort quota eviction before deleting healthy ordinary backup",
            3, new CatalogStore().load(repo).getVersions().size());
    }

    @Test
    public void legacyIncrementalZipQuotaNeverHidesAncestorsOfProtectedTipForZeroDiskSavings()
            throws Exception {
        Path world = temp.newFolder("world-legacy-inc-quota").toPath();
        Path repo = temp.newFolder("repo-legacy-inc-quota").toPath();
        BackupRepository repository = new BackupRepository();

        // Link 1: FULL base (~120 KiB)
        Files.write(world.resolve("base.bin"), randomBytes(120 * 1024, 701L));
        repository.createBackup(world, repo, "w", "W", BackupMode.INCREMENTAL,
            BackupTrigger.MANUAL, RetentionPolicy.recentOnly(10), 5, 1000L,
            new BackupCancellation(), CompressionProfile.BALANCED, false, false,
            BackupMetadataRequest.none(), ProgressSink.NONE, BackgroundIoLimiter.unlimited());

        // Link 2: INCREMENTAL delta1 (~120 KiB)
        Files.write(world.resolve("delta1.bin"), randomBytes(120 * 1024, 702L));
        repository.createBackup(world, repo, "w", "W", BackupMode.INCREMENTAL,
            BackupTrigger.SCHEDULED, RetentionPolicy.recentOnly(10), 5, 2000L,
            new BackupCancellation(), CompressionProfile.BALANCED, false, false,
            BackupMetadataRequest.none(), ProgressSink.NONE, BackgroundIoLimiter.unlimited());

        // Link 3: INCREMENTAL delta2 (~120 KiB) with 100 KiB quota.
        // Because delta2 (newest) depends on full + delta1, zero .zip files can be deleted;
        // full and delta1 MUST stay visible instead of being hidden for 0 bytes reclaimed!
        Files.write(world.resolve("delta2.bin"), randomBytes(120 * 1024, 703L));
        RetentionPolicy tightQuota = RetentionPolicy.of(10, 0, 0, 100L * 1024L, ZoneOffset.UTC);
        BackupResult res3 = repository.createBackup(world, repo, "w", "W", BackupMode.INCREMENTAL,
            BackupTrigger.SCHEDULED, tightQuota, 5, 3000L,
            new BackupCancellation(), CompressionProfile.BALANCED, false, false,
            BackupMetadataRequest.none(), ProgressSink.NONE, BackgroundIoLimiter.unlimited());

        assertTrue(res3.isSuccess());
        assertEquals(BackupQuotaWarning.EXCEEDED_BY_PROTECTED_BACKUPS, res3.getQuotaWarning());
        BackupCatalog saved = new CatalogStore().load(repo);
        assertEquals(3, saved.getVersions().size());
        for (BackupVersion v : saved.getVersions()) {
            assertTrue("Ancestor " + v.getId() + " of protected tip must remain visible when 0 bytes are freed",
                v.isVisible());
        }
    }

    @Test
    public void quotaMapsPackIndexExceptionToCorruptWarningAndDoesNotMislabelIoCompactionAbort() {
        PackCompactor.CompactionReport corruptReport =
            new PackCompactor.CompactionReport(0, 0, 0, 0, 0, true, true, "pack-bad.wbpk");
        PackCompactor.CompactionReport transientIoReport =
            new PackCompactor.CompactionReport(0, 0, 0, 0, 0, true, false, null);
        assertEquals(BackupQuotaWarning.BLOCKED_BY_CORRUPT_ARCHIVE,
            BackupRepository.classifyCompactionAbort(corruptReport));
        assertEquals(BackupQuotaWarning.NONE,
            BackupRepository.classifyCompactionAbort(transientIoReport));
    }

    @Test
    public void exitTriggerCasQuotaEvictionSweepsZeroLivePacksWithoutRewritingPartialPacks()
            throws Exception {
        Path world = temp.newFolder("world-exit-cas-quota").toPath();
        Path repo = temp.newFolder("repo-exit-cas-quota").toPath();
        BackupRepository repository = new BackupRepository();

        // v1: unique 300 KiB file -> pack 1 (will become 0-live when v1 is evicted)
        Files.write(world.resolve("v1-only.bin"), randomBytes(300 * 1024, 801L));
        repository.createBackup(world, repo, "w", "W", BackupMode.INCREMENTAL,
            BackupTrigger.SCHEDULED, RetentionPolicy.recentOnly(10), 5, 1000L,
            new BackupCancellation(), CompressionProfile.BALANCED, true, false,
            BackupMetadataRequest.none(), ProgressSink.NONE, BackgroundIoLimiter.unlimited());
        Path pack1 = singlePackIn(repo.resolve(PackStore.PACKS_DIR), null);
        Files.delete(world.resolve("v1-only.bin"));

        // v2: shared 120 KiB file + unique 260 KiB file -> pack 2 (partially live when v2 evicted but v3 keeps shared)
        Files.write(world.resolve("shared.bin"), randomBytes(120 * 1024, 802L));
        Files.write(world.resolve("v2-only.bin"), randomBytes(260 * 1024, 803L));
        repository.createBackup(world, repo, "w", "W", BackupMode.INCREMENTAL,
            BackupTrigger.SCHEDULED, RetentionPolicy.recentOnly(10), 5, 2000L,
            new BackupCancellation(), CompressionProfile.BALANCED, true, false,
            BackupMetadataRequest.none(), ProgressSink.NONE, BackgroundIoLimiter.unlimited());
        Path pack2 = singlePackIn(repo.resolve(PackStore.PACKS_DIR), pack1);
        long pack2OriginalSize = Files.size(pack2);
        Files.delete(world.resolve("v2-only.bin"));

        // v3 (EXIT trigger): keeps shared.bin + adds small 40 KiB file, quota = 300 KiB.
        // Evicts v1 and v2; EXIT must sweep 0-live pack1, while NOT rewriting partially-live pack2!
        Files.write(world.resolve("v3-small.bin"), randomBytes(40 * 1024, 804L));
        RetentionPolicy exitQuota = RetentionPolicy.of(10, 0, 0, 300L * 1024L, ZoneOffset.UTC);
        BackupResult exitRes = repository.createBackup(world, repo, "w", "W", BackupMode.INCREMENTAL,
            BackupTrigger.EXIT, exitQuota, 5, 3000L, new BackupCancellation(),
            CompressionProfile.BALANCED, true, false, BackupMetadataRequest.none(),
            ProgressSink.NONE, BackgroundIoLimiter.unlimited());

        assertTrue(exitRes.isSuccess());
        assertEquals(BackupQuotaWarning.NONE, exitRes.getQuotaWarning());
        BackupCatalog after = new CatalogStore().load(repo);
        assertEquals(1, after.getVersions().size());
        assertEquals(exitRes.getVersionId(), after.getVersions().get(0).getId());
        assertFalse("Zero-live pack1 must be swept even on EXIT trigger", Files.exists(pack1));
        assertTrue("Partially-live pack2 must NOT be rewritten on EXIT trigger", Files.exists(pack2));
        assertEquals("Partially-live pack2 size must remain untouched on EXIT trigger",
            pack2OriginalSize, Files.size(pack2));
    }

    @Test
    public void quotaEvictionStillEvictsOldBackupsWhenLowDiskSpaceDefersPackCompaction()
            throws Exception {
        Path world = temp.newFolder("world-lowspace-quota").toPath();
        Path repo = temp.newFolder("repo-lowspace-quota").toPath();
        java.util.concurrent.atomic.AtomicLong usableSpace = new java.util.concurrent.atomic.AtomicLong(
            512L * 1024L * 1024L);
        java.util.Random rng = new java.util.Random(42L);
        BackupRepository repository = new BackupRepository(
            new ArchiveStore(), new CatalogStore(), new SnapshotScanner(), new RetentionPlanner(),
            path -> usableSpace.get(), System::currentTimeMillis,
            () -> String.format(java.util.Locale.ROOT, "%08x", rng.nextInt()));

        // v1: 200 KiB unique file in pack1
        Files.write(world.resolve("v1.bin"), randomBytes(200 * 1024, 901L));
        repository.createBackup(world, repo, "w", "W", BackupMode.INCREMENTAL,
            BackupTrigger.SCHEDULED, RetentionPolicy.recentOnly(10), 5, 1000L,
            new BackupCancellation(), CompressionProfile.BALANCED, true, false,
            BackupMetadataRequest.none(), ProgressSink.NONE, BackgroundIoLimiter.unlimited());
        Path pack1 = singlePackIn(repo.resolve(PackStore.PACKS_DIR), null);
        Files.delete(world.resolve("v1.bin"));

        // v2: 200 KiB unique file in pack2 (also stays live briefly until v3)
        Files.write(world.resolve("v2.bin"), randomBytes(200 * 1024, 902L));
        repository.createBackup(world, repo, "w", "W", BackupMode.INCREMENTAL,
            BackupTrigger.SCHEDULED, RetentionPolicy.recentOnly(10), 5, 2000L,
            new BackupCancellation(), CompressionProfile.BALANCED, true, false,
            BackupMetadataRequest.none(), ProgressSink.NONE, BackgroundIoLimiter.unlimited());
        Files.delete(world.resolve("v2.bin"));

        // v3: tiny 4 KiB file, quota = 100 KiB, AND usable space is just 64 MiB + 16 KiB:
        // enough for v3's 4 KiB backup, TOO LOW to rewrite 400 KiB of packs during pre-eviction compaction!
        // Quota eviction MUST still evict v1 and v2 and sweep whole dead pack1!
        Files.write(world.resolve("v3.bin"), randomBytes(4 * 1024, 903L));
        usableSpace.set(64L * 1024L * 1024L + 16L * 1024L);
        RetentionPolicy tightQuota = RetentionPolicy.of(10, 0, 0, 100L * 1024L, ZoneOffset.UTC);
        BackupResult res3 = repository.createBackup(world, repo, "w", "W", BackupMode.INCREMENTAL,
            BackupTrigger.SCHEDULED, tightQuota, 5, 3000L, new BackupCancellation(),
            CompressionProfile.BALANCED, true, false, BackupMetadataRequest.none(),
            ProgressSink.NONE, BackgroundIoLimiter.unlimited());

        assertTrue(res3.isSuccess());
        BackupCatalog after = new CatalogStore().load(repo);
        assertEquals("Old unlocked backups must still be evicted when compaction is deferred by low disk space",
            1, after.getVersions().size());
        assertEquals(res3.getVersionId(), after.getVersions().get(0).getId());
        assertFalse("Zero-live pack1 must be swept even when pack rewrite compaction cannot run",
            Files.exists(pack1));
    }

    private static Path singlePackIn(Path packsDir, Path exclude) throws Exception {
        try (java.util.stream.Stream<Path> s = Files.list(packsDir)) {
            return s.filter(p -> p.getFileName().toString().endsWith(".wbpk"))
                .filter(p -> exclude == null || !p.equals(exclude))
                .findFirst().orElseThrow(() -> new AssertionError("Expected new pack in " + packsDir));
        }
    }

    private static byte[] randomBytes(int len, long seed) {
        byte[] out = new byte[len];
        new Random(seed).nextBytes(out);
        return out;
    }
}
