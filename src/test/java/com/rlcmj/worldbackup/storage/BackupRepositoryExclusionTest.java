package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.config.ConfigSnapshot;
import com.rlcmj.worldbackup.config.WorldBackupConfig;
import com.rlcmj.worldbackup.core.BackgroundIoLimiter;
import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupCatalog;
import com.rlcmj.worldbackup.core.BackupMetadataRequest;
import com.rlcmj.worldbackup.core.BackupMode;
import com.rlcmj.worldbackup.core.BackupResult;
import com.rlcmj.worldbackup.core.BackupTrigger;
import com.rlcmj.worldbackup.core.CompressionProfile;
import com.rlcmj.worldbackup.core.PathExclusionMatcher;
import com.rlcmj.worldbackup.core.RetentionPolicy;
import com.rlcmj.worldbackup.core.SnapshotManifest;
import com.rlcmj.worldbackup.progress.ProgressSink;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.*;

public class BackupRepositoryExclusionTest {
    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    @After
    public void resetConfig() {
        WorldBackupConfig.excludedPaths = new String[0];
        WorldBackupConfig.chunkDeduplicationEnabled = true;
        WorldBackupConfig.mode = BackupMode.INCREMENTAL;
    }

    @Test
    public void casAndLegacyBackupsOmitExcludedPathsWhileKeepingLevelDat() throws Exception {
        Path world = temp.newFolder("world-excl").toPath();
        Files.write(world.resolve("level.dat"), "level".getBytes(StandardCharsets.UTF_8));
        Files.createDirectories(world.resolve("region"));
        Files.write(world.resolve("region/r.0.0.mca"), "region-data".getBytes(StandardCharsets.UTF_8));
        Files.createDirectories(world.resolve("dynmap/tiles"));
        Files.write(world.resolve("dynmap/tiles/big.png"), "huge-map".getBytes(StandardCharsets.UTF_8));
        Files.createDirectories(world.resolve("data"));
        Files.write(world.resolve("data/keep.dat"), "keep".getBytes(StandardCharsets.UTF_8));
        Files.write(world.resolve("data/cache.tmp"), "skip".getBytes(StandardCharsets.UTF_8));

        PathExclusionMatcher exclusion = PathExclusionMatcher.compile(Arrays.asList(
            "dynmap/", "data/*.tmp", "level.dat"
        ));

        // 1) CAS backup with exclusion
        Path casRepo = temp.newFolder("repo-excl-cas").toPath();
        BackupRepository repository = new BackupRepository();
        BackupResult casRes = repository.createBackup(world, casRepo, "w", "W",
            BackupMode.INCREMENTAL, BackupTrigger.MANUAL, RetentionPolicy.recentOnly(10), 5,
            1000L, new BackupCancellation(), CompressionProfile.BALANCED, true, false,
            BackupMetadataRequest.none(), exclusion, ProgressSink.NONE,
            BackgroundIoLimiter.unlimited());
        assertTrue(casRes.isSuccess());
        SnapshotManifest casManifest = new CatalogStore().load(casRepo).getVersions().get(0).getManifest();
        assertTrue(casManifest.getFiles().containsKey("level.dat"));
        assertTrue(casManifest.getFiles().containsKey("region/r.0.0.mca"));
        assertTrue(casManifest.getFiles().containsKey("data/keep.dat"));
        assertFalse(casManifest.getFiles().containsKey("dynmap/tiles/big.png"));
        assertFalse(casManifest.getFiles().containsKey("data/cache.tmp"));

        // 2) Legacy FULL backup with exclusion
        Path legacyRepo = temp.newFolder("repo-excl-legacy").toPath();
        BackupResult legacyRes = repository.createBackup(world, legacyRepo, "w", "W",
            BackupMode.FULL, BackupTrigger.MANUAL, RetentionPolicy.recentOnly(10), 5,
            2000L, new BackupCancellation(), CompressionProfile.BALANCED, false, false,
            BackupMetadataRequest.none(), exclusion, ProgressSink.NONE,
            BackgroundIoLimiter.unlimited());
        assertTrue(legacyRes.isSuccess());
        SnapshotManifest legacyManifest = new CatalogStore().load(legacyRepo).getVersions().get(0).getManifest();
        assertEquals(casManifest.getFiles().keySet(), legacyManifest.getFiles().keySet());
    }

    @Test
    public void preflightPlanCarriesConfigExclusionsIntoPlannedBackup() throws Exception {
        Path game = temp.newFolder("game-excl-plan").toPath();
        Path world = Files.createDirectories(game.resolve("saves/WorldExcl"));
        Files.write(world.resolve("level.dat"), "level".getBytes(StandardCharsets.UTF_8));
        Files.createDirectories(world.resolve("bluemap"));
        Files.write(world.resolve("bluemap/tile.bin"), "tile".getBytes(StandardCharsets.UTF_8));
        Path repo = game.resolve("backups/WorldExcl");

        WorldBackupConfig.excludedPaths = new String[] { "bluemap/" };
        ConfigSnapshot cfg = ConfigSnapshot.capture(game, world);
        BackupRepository repository = new BackupRepository();
        SnapshotPlan plan = repository.preflight(world, repo, "WorldExcl", "WorldExcl", cfg,
            BackupMetadataRequest.none(), new BackupCancellation(), ProgressSink.NONE,
            BackgroundIoLimiter.unlimited());

        assertFalse(plan.getPathExclusion().isEmpty());
        assertTrue(plan.getPathExclusion().isDirectoryExcluded("bluemap"));
        assertFalse(plan.getPathExclusion().isExcluded("level.dat"));
    }
}
