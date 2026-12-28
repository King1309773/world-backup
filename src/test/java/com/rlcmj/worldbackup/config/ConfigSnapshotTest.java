package com.rlcmj.worldbackup.config;

import com.rlcmj.worldbackup.core.BackupMode;
import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.BackupTrigger;
import com.rlcmj.worldbackup.core.CompressionProfile;
import org.junit.After;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.Rule;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeNoException;

public class ConfigSnapshotTest {
    @Test public void exposesCompactHudDefaultsAndOffsetRange() throws Exception {
        assertEquals(BackupProgressStyle.COMPACT, WorldBackupConfig.backupProgressStyle);
        for (String name : new String[] {"backupProgressOffsetX", "backupProgressOffsetY"}) {
            java.lang.reflect.Field field = WorldBackupConfig.class.getField(name);
            assertEquals(0, field.getInt(null));
            net.minecraftforge.common.config.Config.RangeInt range = field.getAnnotation(
                net.minecraftforge.common.config.Config.RangeInt.class);
            assertEquals(-10000, range.min());
            assertEquals(10000, range.max());
            assertTrue(field.isAnnotationPresent(net.minecraftforge.common.config.Config.LangKey.class));
        }
        Path gameDir = temporaryFolder.newFolder("compact-hud").toPath();
        WorldBackupConfig.backupProgressStyle = BackupProgressStyle.DETAILED;
        WorldBackupConfig.backupProgressOffsetX = Integer.MAX_VALUE;
        WorldBackupConfig.backupProgressOffsetY = Integer.MIN_VALUE;
        ConfigSnapshot first = ConfigSnapshot.capture(gameDir);
        WorldBackupConfig.backupProgressStyle = null;
        WorldBackupConfig.backupProgressOffsetX = 7;
        WorldBackupConfig.backupProgressOffsetY = -4;
        ConfigSnapshot next = ConfigSnapshot.capture(gameDir);
        assertEquals(BackupProgressStyle.DETAILED, first.getBackupProgressStyle());
        assertEquals(BackupProgressStyle.COMPACT, next.getBackupProgressStyle());
        assertEquals(10000, first.getBackupProgressOffsetX());
        assertEquals(-10000, first.getBackupProgressOffsetY());
        assertEquals(7, next.getBackupProgressOffsetX());
        assertEquals(-4, next.getBackupProgressOffsetY());
    }
    @Rule
    public final TemporaryFolder temporaryFolder = new TemporaryFolder();

    @After
    public void restoreDefaults() {
        WorldBackupConfig.enabled = true;
        WorldBackupConfig.scheduledEnabled = true;
        WorldBackupConfig.worldLoadEnabled = true;
        WorldBackupConfig.exitEnabled = true;
        WorldBackupConfig.mode = BackupMode.INCREMENTAL;
        WorldBackupConfig.compressionProfile = CompressionProfile.BALANCED;
        WorldBackupConfig.exitBackupPreferSpeed = false;
        WorldBackupConfig.incrementalSnapshotEnabled = true;
        WorldBackupConfig.chunkDeduplicationEnabled = true;
        WorldBackupConfig.skipUnchangedBackups = true;
        WorldBackupConfig.showBackupProgress = true;
        WorldBackupConfig.backupProgressPosition = BackupProgressPosition.TOP_LEFT;
        WorldBackupConfig.backupProgressStyle = BackupProgressStyle.COMPACT;
        WorldBackupConfig.backupProgressOffsetX = 0;
        WorldBackupConfig.backupProgressOffsetY = 0;
        WorldBackupConfig.chatNoticeMode = BackupChatNoticeMode.HUD_SMART;
        WorldBackupConfig.showPauseMenuStatus = true;
        WorldBackupConfig.showPauseMenuActions = true;
        WorldBackupConfig.pauseScheduledWhenAfkMinutes = 0;
        WorldBackupConfig.dimensionChangeBackupEnabled = false;
        WorldBackupConfig.dimensionChangeCooldownMinutes = 10;
        WorldBackupConfig.backgroundIoLimitMiBPerSecond = 0;
        WorldBackupConfig.intervalMinutes = 20;
        WorldBackupConfig.maxVersions = 10;
        WorldBackupConfig.dailyRetentionCount = 0;
        WorldBackupConfig.weeklyRetentionCount = 0;
        WorldBackupConfig.maxRepositorySizeMiB = 0;
        WorldBackupConfig.incrementsPerBase = 5;
        WorldBackupConfig.backupPath = "backups";
        WorldBackupConfig.excludedPaths = new String[0];
    }

    @Test
    public void capturesExactDefaults() throws Exception {
        Path gameDir = temporaryFolder.newFolder("game").toPath();

        ConfigSnapshot snapshot = ConfigSnapshot.capture(gameDir);

        assertTrue(snapshot.isEnabled());
        assertTrue(snapshot.isScheduledEnabled());
        assertTrue(snapshot.isWorldLoadEnabled());
        assertTrue(snapshot.isExitEnabled());
        assertEquals(BackupMode.INCREMENTAL, snapshot.getMode());
        assertEquals(CompressionProfile.BALANCED, snapshot.getCompressionProfile());
        assertTrue(snapshot.isIncrementalSnapshotEnabled());
        assertTrue(snapshot.isChunkDeduplicationEnabled());
        assertTrue(snapshot.isSkipUnchangedBackups());
        assertTrue(snapshot.isShowBackupProgress());
        assertEquals(BackupProgressPosition.TOP_LEFT, snapshot.getBackupProgressPosition());
        assertEquals(BackupProgressStyle.COMPACT, snapshot.getBackupProgressStyle());
        assertEquals(0, snapshot.getBackupProgressOffsetX());
        assertEquals(0, snapshot.getBackupProgressOffsetY());
        assertEquals(BackupChatNoticeMode.HUD_SMART, snapshot.getChatNoticeMode());
        assertTrue(snapshot.isShowPauseMenuStatus());
        assertEquals(0, snapshot.getBackgroundIoLimitMiBPerSecond());
        assertEquals(20, snapshot.getIntervalMinutes());
        assertEquals(10, snapshot.getMaxVersions());
        assertEquals(5, snapshot.getIncrementsPerBase());
        assertEquals(gameDir.resolve("backups").toAbsolutePath().normalize(),
            snapshot.getBackupRoot());
    }

    @Test
    public void backgroundIoLimitDefaultsToUnlimitedAndDeclaresItsGuiRange() throws Exception {
        java.lang.reflect.Field field = WorldBackupConfig.class.getField(
            "backgroundIoLimitMiBPerSecond");
        assertEquals(0, field.getInt(null));
        net.minecraftforge.common.config.Config.RangeInt range = field.getAnnotation(
            net.minecraftforge.common.config.Config.RangeInt.class);
        assertEquals(0, range.min());
        assertEquals(1024, range.max());
        assertEquals("worldbackup.config.background_io_limit", field.getAnnotation(
            net.minecraftforge.common.config.Config.LangKey.class).value());
    }

    @Test
    public void capturesAndClampsAnImmutableBackgroundIoLimit() throws Exception {
        Path gameDir = temporaryFolder.newFolder("background-io-settings").toPath();
        WorldBackupConfig.backgroundIoLimitMiBPerSecond = 7;
        ConfigSnapshot first = ConfigSnapshot.capture(gameDir);
        WorldBackupConfig.backgroundIoLimitMiBPerSecond = Integer.MAX_VALUE;
        ConfigSnapshot maximum = ConfigSnapshot.capture(gameDir);
        WorldBackupConfig.backgroundIoLimitMiBPerSecond = Integer.MIN_VALUE;
        ConfigSnapshot unlimited = ConfigSnapshot.capture(gameDir);

        assertEquals(7, first.getBackgroundIoLimitMiBPerSecond());
        assertEquals(1024, maximum.getBackgroundIoLimitMiBPerSecond());
        assertEquals(0, unlimited.getBackgroundIoLimitMiBPerSecond());
        assertEquals(first.getMode(), unlimited.getMode());
        assertEquals(first.getBackupRoot(), unlimited.getBackupRoot());
    }

    @Test
    public void backgroundIoResourcesDescribeLogicalUnitsScopeAndUnchangedTimeout() throws Exception {
        Map<String, String> english = language("en_us");
        Map<String, String> chinese = language("zh_cn");
        assertEquals(english.keySet(), chinese.keySet());
        String key = "worldbackup.config.background_io_limit";
        assertFalse(english.get(key).isEmpty());
        assertFalse(chinese.get(key).isEmpty());
        for (String language : new String[] {"en_us", "zh_cn"}) {
            String tooltip = language(language).get(key + ".tooltip");
            for (String fragment : new String[] {"MiB/s", "1,048,576", "0", "1024",
                    "EXIT", "CPU", "FPS"}) {
                assertTrue(language + " missing " + fragment, tooltip.contains(fragment));
            }
        }
        String englishTooltip = english.get(key + ".tooltip").toLowerCase(Locale.ROOT);
        for (String fragment : new String[] {"logical", "runtime background", "paused",
                "restore", "publication", "rollback", "cleanup", "physical", "30-minute"}) {
            assertTrue("English missing " + fragment, englishTooltip.contains(fragment));
        }
        String chineseTooltip = chinese.get(key + ".tooltip");
        for (String fragment : new String[] {"逻辑", "运行期间", "暂停", "恢复", "发布",
                "回滚", "清理", "物理", "30 分钟"}) {
            assertTrue("Chinese missing " + fragment, chineseTooltip.contains(fragment));
        }
    }

    private static Map<String, String> language(String name) throws IOException {
        Map<String, String> result = new LinkedHashMap<String, String>();
        for (String line : Files.readAllLines(Paths.get(
                "src/main/resources/assets/worldbackup/lang/" + name + ".lang"),
                StandardCharsets.UTF_8)) {
            if (line.isEmpty() || line.startsWith("#")) continue;
            int separator = line.indexOf('=');
            assertTrue("language line must contain =", separator > 0);
            String key = line.substring(0, separator);
            assertFalse("duplicate language key: " + key, result.containsKey(key));
            result.put(key, line.substring(separator + 1));
        }
        return result;
    }

    @Test
    public void capturesImmutableHudSettingsWithoutChangingBackupConfiguration() throws Exception {
        Path gameDir = temporaryFolder.newFolder("hud-settings").toPath();
        WorldBackupConfig.showBackupProgress = false;
        WorldBackupConfig.backupProgressPosition = BackupProgressPosition.BOTTOM_RIGHT;
        ConfigSnapshot first = ConfigSnapshot.capture(gameDir);
        WorldBackupConfig.showBackupProgress = true;
        WorldBackupConfig.backupProgressPosition = BackupProgressPosition.TOP_RIGHT;
        ConfigSnapshot next = ConfigSnapshot.capture(gameDir);
        assertFalse(first.isShowBackupProgress());
        assertEquals(BackupProgressPosition.BOTTOM_RIGHT, first.getBackupProgressPosition());
        assertTrue(next.isShowBackupProgress());
        assertEquals(BackupProgressPosition.TOP_RIGHT, next.getBackupProgressPosition());
        assertEquals(first.getBackupRoot(), next.getBackupRoot());
        assertEquals(first.getMode(), next.getMode());
    }

    @Test
    public void nullChatNoticeModeFallsBackToHudSmartAndCapturesPauseMenuToggle() throws Exception {
        Path gameDir = temporaryFolder.newFolder("chat-notice-settings").toPath();
        WorldBackupConfig.chatNoticeMode = null;
        WorldBackupConfig.showPauseMenuStatus = false;
        ConfigSnapshot fallback = ConfigSnapshot.capture(gameDir);
        WorldBackupConfig.chatNoticeMode = BackupChatNoticeMode.ERRORS_ONLY;
        WorldBackupConfig.showPauseMenuStatus = true;
        ConfigSnapshot explicit = ConfigSnapshot.capture(gameDir);

        assertEquals(BackupChatNoticeMode.HUD_SMART, fallback.getChatNoticeMode());
        assertFalse(fallback.isShowPauseMenuStatus());
        assertEquals(BackupChatNoticeMode.ERRORS_ONLY, explicit.getChatNoticeMode());
        assertTrue(explicit.isShowPauseMenuStatus());
    }

    @Test
    public void missingDisplayPositionFallsBackWithoutFailingBackupCapture() throws Exception {
        WorldBackupConfig.backupProgressPosition = null;
        ConfigSnapshot snapshot = ConfigSnapshot.capture(
            temporaryFolder.newFolder("null-hud-position").toPath());
        assertEquals(BackupProgressPosition.TOP_LEFT, snapshot.getBackupProgressPosition());
    }

    @Test
    public void freezesCompressionAndSparseSettingsUntilNextCapture() throws Exception {
        Path gameDir = temporaryFolder.newFolder("immutable-settings").toPath();
        WorldBackupConfig.compressionProfile = CompressionProfile.FAST;
        WorldBackupConfig.incrementalSnapshotEnabled = false;

        ConfigSnapshot first = ConfigSnapshot.capture(gameDir);
        WorldBackupConfig.compressionProfile = CompressionProfile.SMALL;
        WorldBackupConfig.incrementalSnapshotEnabled = true;
        WorldBackupConfig.chunkDeduplicationEnabled = true;
        WorldBackupConfig.skipUnchangedBackups = true;
        ConfigSnapshot next = ConfigSnapshot.capture(gameDir);

        assertEquals(CompressionProfile.FAST, first.getCompressionProfile());
        assertFalse(first.isIncrementalSnapshotEnabled());
        assertEquals(CompressionProfile.SMALL, next.getCompressionProfile());
        assertTrue(next.isIncrementalSnapshotEnabled());
    }

    @Test
    public void fastExitOverrideIsOptInAndCapturedPerTask() throws Exception {
        Path gameDir = temporaryFolder.newFolder("exit-profile").toPath();
        WorldBackupConfig.compressionProfile = CompressionProfile.SMALL;
        ConfigSnapshot inherited = ConfigSnapshot.capture(gameDir);
        WorldBackupConfig.exitBackupPreferSpeed = true;
        ConfigSnapshot faster = ConfigSnapshot.capture(gameDir);
        WorldBackupConfig.exitBackupPreferSpeed = false;
        assertEquals(CompressionProfile.SMALL, inherited.getCompressionProfile(BackupTrigger.EXIT));
        assertEquals(CompressionProfile.FAST, faster.getCompressionProfile(BackupTrigger.EXIT));
        assertEquals(CompressionProfile.SMALL, faster.getCompressionProfile(BackupTrigger.MANUAL));
    }

    @Test
    public void rejectsMissingCompressionProfileAtCapture() throws Exception {
        Path gameDir = temporaryFolder.newFolder("missing-compression").toPath();
        WorldBackupConfig.compressionProfile = null;

        assertThrows(NullPointerException.class, () -> ConfigSnapshot.capture(gameDir));
    }

    @Test
    public void capturesDisabledWorldLoadSetting() throws Exception {
        Path gameDir = temporaryFolder.newFolder("game-world-load-disabled").toPath();
        WorldBackupConfig.worldLoadEnabled = false;

        ConfigSnapshot snapshot = ConfigSnapshot.capture(gameDir);

        assertFalse(snapshot.isWorldLoadEnabled());
    }

    @Test
    public void clampsAllIntegerSettingsToAtLeastOne() throws Exception {
        Path gameDir = temporaryFolder.newFolder("game").toPath();
        WorldBackupConfig.intervalMinutes = 0;
        WorldBackupConfig.maxVersions = -10;
        WorldBackupConfig.incrementsPerBase = Integer.MIN_VALUE;

        ConfigSnapshot snapshot = ConfigSnapshot.capture(gameDir);

        assertEquals(1, snapshot.getIntervalMinutes());
        assertEquals(1, snapshot.getMaxVersions());
        assertEquals(1, snapshot.getIncrementsPerBase());
    }

    @Test
    public void resolvesRelativePathBelowGameDirectory() throws Exception {
        Path gameDir = temporaryFolder.newFolder("game").toPath();
        WorldBackupConfig.backupPath = "custom/../archives";

        ConfigSnapshot snapshot = ConfigSnapshot.capture(gameDir);

        assertEquals(gameDir.resolve("archives").toAbsolutePath().normalize(),
            snapshot.getBackupRoot());
        WorldBackupConfig.backupPath = "../outside";
        assertThrows(IllegalArgumentException.class,
            () -> ConfigSnapshot.capture(gameDir));
    }

    @Test
    public void normalizesAbsolutePath() throws Exception {
        Path gameDir = temporaryFolder.newFolder("game").toPath();
        Path external = temporaryFolder.newFolder("external").toPath();
        WorldBackupConfig.backupPath = external.resolve("unused/../archives").toString();

        ConfigSnapshot snapshot = ConfigSnapshot.capture(gameDir);

        assertEquals(external.resolve("archives").toAbsolutePath().normalize(),
            snapshot.getBackupRoot());
    }

    @Test
    public void rejectsEitherDirectionOfWorldContainment() throws Exception {
        Path gameDir = temporaryFolder.newFolder("game").toPath();
        Path world = Files.createDirectories(gameDir.resolve("saves/world"));

        WorldBackupConfig.backupPath = world.resolve("backups").toString();
        assertThrows(IllegalArgumentException.class,
            () -> ConfigSnapshot.capture(gameDir, world));

        WorldBackupConfig.backupPath = gameDir.resolve("saves").toString();
        assertThrows(IllegalArgumentException.class,
            () -> ConfigSnapshot.capture(gameDir, world));

        WorldBackupConfig.backupPath = gameDir.resolve("backups").toString();
        ConfigSnapshot safe = ConfigSnapshot.capture(gameDir, world);
        assertFalse(safe.getBackupRoot().startsWith(world));
        safe.validate(world);
    }

    @Test
    public void resolvesExistingSymlinkSegmentsBeforeContainmentChecks() throws Exception {
        Path gameDir = temporaryFolder.newFolder("game").toPath();
        Path world = Files.createDirectories(gameDir.resolve("saves/world"));
        Path link = gameDir.resolve("linked-backups");
        try {
            Files.createSymbolicLink(link, world);
        } catch (UnsupportedOperationException | IOException | SecurityException unavailable) {
            assumeNoException(unavailable);
        }
        WorldBackupConfig.backupPath = link.resolve("nested").toString();

        assertThrows(IllegalArgumentException.class,
            () -> ConfigSnapshot.capture(gameDir, world));
    }

    @Test
    public void rejectsReservedStagingRootAndDescendants() throws Exception {
        Path gameDir = temporaryFolder.newFolder("game-reserved").toPath();
        Path staging = Files.createDirectories(gameDir.resolve(".worldbackup-staging"));

        for (Path reserved : new Path[] { staging, staging.resolve("snapshot-backups") }) {
            WorldBackupConfig.backupPath = reserved.toString();
            BackupException failure = assertThrows(BackupException.class,
                () -> ConfigSnapshot.capture(gameDir));
            assertEquals("worldbackup.error.backup_path_reserved",
                failure.getTranslationKey());
        }
    }

    @Test
    public void rejectsBackupRootThatContainsReservedStagingRoot() throws Exception {
        Path gameDir = temporaryFolder.newFolder("game-reserved-ancestor").toPath();
        WorldBackupConfig.backupPath = gameDir.toString();

        BackupException failure = assertThrows(BackupException.class,
            () -> ConfigSnapshot.capture(gameDir));

        assertEquals("worldbackup.error.backup_path_reserved",
            failure.getTranslationKey());
    }

    @Test
    public void rejectsReservedStagingAliasThroughExistingSymlink() throws Exception {
        Path gameDir = temporaryFolder.newFolder("game-reserved-link").toPath();
        Path staging = Files.createDirectories(gameDir.resolve(".worldbackup-staging"));
        Path link = gameDir.resolve("staging-alias");
        try {
            Files.createSymbolicLink(link, staging);
        } catch (UnsupportedOperationException | IOException | SecurityException unavailable) {
            assumeNoException(unavailable);
        }
        WorldBackupConfig.backupPath = link.resolve("snapshot-backups").toString();

        BackupException failure = assertThrows(BackupException.class,
            () -> ConfigSnapshot.capture(gameDir));

        assertEquals("worldbackup.error.backup_path_reserved",
            failure.getTranslationKey());
    }

    @Test
    public void rejectsReservedSavesRestoreSafetyAndTempDirectories() throws Exception {
        Path gameDir = temporaryFolder.newFolder("game-all-reserved").toPath();
        Path activeWorld = Files.createDirectories(gameDir.resolve("saves/active"));

        for (String rel : new String[] {
                "restore-safety",
                "restore-safety/nested",
                "worldbackup-tmp",
                "worldbackup-tmp/work",
                "worldbackup-exports",
                "worldbackup-exports/zip",
                "saves",
                "saves/other-world"
        }) {
            WorldBackupConfig.backupPath = rel;
            BackupException withoutWorld = assertThrows(BackupException.class,
                () -> ConfigSnapshot.capture(gameDir));
            assertEquals("worldbackup.error.backup_path_reserved",
                withoutWorld.getTranslationKey());
        }

        WorldBackupConfig.backupPath = "saves/other-world";
        BackupException siblingWorld = assertThrows(BackupException.class,
            () -> ConfigSnapshot.capture(gameDir, activeWorld));
        assertEquals("worldbackup.error.backup_path_reserved",
            siblingWorld.getTranslationKey());
    }

    @Test
    public void capturesAndClampsGfsRetentionAndDiskQuotaDefaultsAndRanges() throws Exception {
        Path gameDir = temporaryFolder.newFolder("gfs-quota-settings").toPath();
        ConfigSnapshot defaults = ConfigSnapshot.capture(gameDir);
        assertEquals(0, defaults.getDailyRetentionCount());
        assertEquals(0, defaults.getWeeklyRetentionCount());
        assertEquals(0, defaults.getMaxRepositorySizeMiB());
        assertEquals(0L, defaults.getRetentionPolicy().getMaxRepositoryBytes());
        assertEquals(gameDir.resolve("worldbackup-exports").toAbsolutePath().normalize(),
            defaults.getExportsRoot());

        WorldBackupConfig.dailyRetentionCount = 7;
        WorldBackupConfig.weeklyRetentionCount = 4;
        WorldBackupConfig.maxRepositorySizeMiB = 512;
        ConfigSnapshot custom = ConfigSnapshot.capture(gameDir);
        assertEquals(7, custom.getDailyRetentionCount());
        assertEquals(4, custom.getWeeklyRetentionCount());
        assertEquals(512, custom.getMaxRepositorySizeMiB());
        assertEquals(512L * 1024L * 1024L, custom.getRetentionPolicy().getMaxRepositoryBytes());

        WorldBackupConfig.dailyRetentionCount = -5;
        WorldBackupConfig.weeklyRetentionCount = 9999;
        WorldBackupConfig.maxRepositorySizeMiB = Integer.MAX_VALUE;
        ConfigSnapshot clamped = ConfigSnapshot.capture(gameDir);
        assertEquals(0, clamped.getDailyRetentionCount());
        assertEquals(104, clamped.getWeeklyRetentionCount());
        assertEquals(1048576, clamped.getMaxRepositorySizeMiB());
        assertEquals(1048576L * 1024L * 1024L, clamped.getRetentionPolicy().getMaxRepositoryBytes());
    }

    @Test
    public void capturesExcludedPathsAndRejectsInvalidPatterns() throws Exception {
        Path gameDir = temporaryFolder.newFolder("excluded-paths-settings").toPath();
        ConfigSnapshot defaults = ConfigSnapshot.capture(gameDir);
        assertTrue(defaults.getPathExclusion().isEmpty());

        WorldBackupConfig.excludedPaths = new String[] { "dynmap/", "data/*.tmp" };
        ConfigSnapshot configured = ConfigSnapshot.capture(gameDir);
        assertTrue(configured.getPathExclusion().isExcluded("dynmap/a.png"));
        assertTrue(configured.getPathExclusion().isExcluded("data/a.tmp"));
        assertFalse(configured.getPathExclusion().isExcluded("level.dat"));

        WorldBackupConfig.excludedPaths = new String[] { "../escape" };
        BackupException failure = assertThrows(BackupException.class,
            () -> ConfigSnapshot.capture(gameDir));
        assertEquals("worldbackup.error.invalid_exclusion_pattern", failure.getTranslationKey());
        // Resolving backupRoot alone for Backup Manager UI must still succeed despite invalid excludedPaths!
        assertEquals(gameDir.resolve("backups").toAbsolutePath().normalize(),
            ConfigSnapshot.resolveBackupRoot(gameDir));
    }
}
