package com.rlcmj.worldbackup.config;

import com.rlcmj.worldbackup.core.BackupMode;
import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.BackupTrigger;
import com.rlcmj.worldbackup.core.CompressionProfile;
import com.rlcmj.worldbackup.core.PathExclusionMatcher;
import com.rlcmj.worldbackup.core.PathRelations;
import com.rlcmj.worldbackup.core.RetentionPolicy;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.ZoneId;
import java.util.Objects;

public final class ConfigSnapshot {
    public static final String EXPORTS_DIR_NAME = "worldbackup-exports";
    private static final long BYTES_PER_MIB = 1024L * 1024L;

    private final boolean enabled;
    private final boolean scheduledEnabled;
    private final boolean worldLoadEnabled;
    private final boolean exitEnabled;
    private final BackupMode mode;
    private final CompressionProfile compressionProfile;
    private final boolean exitBackupPreferSpeed;
    private final boolean incrementalSnapshotEnabled;
    private final boolean chunkDeduplicationEnabled;
    private final boolean skipUnchangedBackups;
    private final int backgroundIoLimitMiBPerSecond;
    private final boolean showBackupProgress;
    private final BackupProgressPosition backupProgressPosition;
    private final BackupProgressStyle backupProgressStyle;
    private final int backupProgressOffsetX;
    private final int backupProgressOffsetY;
    private final BackupChatNoticeMode chatNoticeMode;
    private final boolean showPauseMenuStatus;
    private final boolean showPauseMenuActions;
    private final int pauseScheduledWhenAfkMinutes;
    private final boolean dimensionChangeBackupEnabled;
    private final int dimensionChangeCooldownMinutes;
    private final int intervalMinutes;
    private final int maxVersions;
    private final int dailyRetentionCount;
    private final int weeklyRetentionCount;
    private final int maxRepositorySizeMiB;
    private final int incrementsPerBase;
    private final Path backupRoot;
    private final Path exportsRoot;
    private final PathExclusionMatcher pathExclusion;

    private ConfigSnapshot(boolean enabled, boolean scheduledEnabled,
            boolean worldLoadEnabled, boolean exitEnabled, BackupMode mode,
            CompressionProfile compressionProfile, boolean exitBackupPreferSpeed,
            boolean incrementalSnapshotEnabled,
            boolean chunkDeduplicationEnabled,
            boolean skipUnchangedBackups,
            int backgroundIoLimitMiBPerSecond,
            boolean showBackupProgress, BackupProgressPosition backupProgressPosition,
            BackupProgressStyle backupProgressStyle, int backupProgressOffsetX, int backupProgressOffsetY,
            BackupChatNoticeMode chatNoticeMode, boolean showPauseMenuStatus,
            boolean showPauseMenuActions, int pauseScheduledWhenAfkMinutes,
            boolean dimensionChangeBackupEnabled, int dimensionChangeCooldownMinutes,
            int intervalMinutes, int maxVersions, int dailyRetentionCount,
            int weeklyRetentionCount, int maxRepositorySizeMiB, int incrementsPerBase,
            Path backupRoot, Path exportsRoot, PathExclusionMatcher pathExclusion) {
        this.enabled = enabled;
        this.scheduledEnabled = scheduledEnabled;
        this.worldLoadEnabled = worldLoadEnabled;
        this.exitEnabled = exitEnabled;
        this.mode = Objects.requireNonNull(mode, "mode");
        this.compressionProfile = Objects.requireNonNull(compressionProfile,
            "compressionProfile");
        this.exitBackupPreferSpeed = exitBackupPreferSpeed;
        this.incrementalSnapshotEnabled = incrementalSnapshotEnabled;
        this.chunkDeduplicationEnabled = chunkDeduplicationEnabled;
        this.skipUnchangedBackups = skipUnchangedBackups;
        this.backgroundIoLimitMiBPerSecond = backgroundIoLimitMiBPerSecond;
        this.showBackupProgress = showBackupProgress;
        this.backupProgressPosition = backupProgressPosition == null
            ? BackupProgressPosition.TOP_LEFT : backupProgressPosition;
        this.backupProgressStyle = backupProgressStyle == null ? BackupProgressStyle.COMPACT : backupProgressStyle;
        this.backupProgressOffsetX = clampDisplayOffset(backupProgressOffsetX);
        this.backupProgressOffsetY = clampDisplayOffset(backupProgressOffsetY);
        this.chatNoticeMode = chatNoticeMode == null ? BackupChatNoticeMode.HUD_SMART : chatNoticeMode;
        this.showPauseMenuStatus = showPauseMenuStatus;
        this.showPauseMenuActions = showPauseMenuActions;
        this.pauseScheduledWhenAfkMinutes = pauseScheduledWhenAfkMinutes;
        this.dimensionChangeBackupEnabled = dimensionChangeBackupEnabled;
        this.dimensionChangeCooldownMinutes = dimensionChangeCooldownMinutes;
        this.intervalMinutes = intervalMinutes;
        this.maxVersions = maxVersions;
        this.dailyRetentionCount = dailyRetentionCount;
        this.weeklyRetentionCount = weeklyRetentionCount;
        this.maxRepositorySizeMiB = maxRepositorySizeMiB;
        this.incrementsPerBase = incrementsPerBase;
        this.backupRoot = Objects.requireNonNull(backupRoot, "backupRoot");
        this.exportsRoot = Objects.requireNonNull(exportsRoot, "exportsRoot");
        this.pathExclusion = pathExclusion == null ? PathExclusionMatcher.NONE : pathExclusion;
    }

    public static Path resolveBackupRoot(Path gameDir) throws BackupException {
        return resolveBackupRoot(gameDir, null);
    }

    private static Path resolveBackupRoot(Path gameDir, Path activeWorldRoot)
            throws BackupException {
        Path normalizedGameDir = absolute(gameDir, "gameDir");
        String configuredPath = WorldBackupConfig.backupPath;
        if (configuredPath == null || configuredPath.trim().isEmpty()) {
            throw new IllegalArgumentException("backupPath must not be blank");
        }

        Path requested;
        try {
            requested = Paths.get(configuredPath.trim());
        } catch (RuntimeException invalidPath) {
            throw new IllegalArgumentException("backupPath is invalid", invalidPath);
        }
        boolean relative = !requested.isAbsolute();
        Path backupRoot = (relative ? normalizedGameDir.resolve(requested) : requested)
            .toAbsolutePath().normalize();
        if (relative && !backupRoot.startsWith(normalizedGameDir)) {
            throw new IllegalArgumentException("relative backupPath must remain below gameDir");
        }
        try {
            if (relative && !PathRelations.resolveExistingSegments(backupRoot)
                    .startsWith(PathRelations.resolveExistingSegments(normalizedGameDir))) {
                throw new IllegalArgumentException("relative backupPath must remain below gameDir");
            }
        } catch (IOException invalidPath) {
            throw new IllegalArgumentException("unable to validate path: " + backupRoot,
                invalidPath);
        }
        if (activeWorldRoot != null) {
            validate(backupRoot, activeWorldRoot);
        }
        for (String reservedName : new String[] {
                ".worldbackup-staging",
                "restore-safety",
                "worldbackup-tmp",
                EXPORTS_DIR_NAME,
                "saves"
        }) {
            Path reserved = normalizedGameDir.resolve(reservedName);
            try {
                if (PathRelations.overlaps(backupRoot, reserved)) {
                    throw new BackupException("worldbackup.error.backup_path_reserved",
                        backupRoot.toString());
                }
            } catch (IOException | RuntimeException invalidPath) {
                throw new BackupException("worldbackup.error.backup_path_reserved",
                    invalidPath, backupRoot.toString());
            }
        }
        return backupRoot;
    }

    public static ConfigSnapshot capture(Path gameDir) throws BackupException {
        return capture(gameDir, null);
    }

    public static ConfigSnapshot capture(Path gameDir, Path activeWorldRoot)
            throws BackupException {
        CompressionProfile compressionProfile = Objects.requireNonNull(
            WorldBackupConfig.compressionProfile, "compressionProfile");
        boolean incrementalSnapshotEnabled = WorldBackupConfig.incrementalSnapshotEnabled;
        Path normalizedGameDir = absolute(gameDir, "gameDir");
        Path backupRoot = resolveBackupRoot(normalizedGameDir, activeWorldRoot);

        PathExclusionMatcher pathExclusion = PathExclusionMatcher.compile(
            WorldBackupConfig.excludedPaths);

        return new ConfigSnapshot(
            WorldBackupConfig.enabled,
            WorldBackupConfig.scheduledEnabled,
            WorldBackupConfig.worldLoadEnabled,
            WorldBackupConfig.exitEnabled,
            WorldBackupConfig.mode,
            compressionProfile,
            WorldBackupConfig.exitBackupPreferSpeed,
            incrementalSnapshotEnabled,
            WorldBackupConfig.chunkDeduplicationEnabled,
            WorldBackupConfig.skipUnchangedBackups,
            Math.max(0, Math.min(1024, WorldBackupConfig.backgroundIoLimitMiBPerSecond)),
            WorldBackupConfig.showBackupProgress,
            WorldBackupConfig.backupProgressPosition,
            WorldBackupConfig.backupProgressStyle,
            WorldBackupConfig.backupProgressOffsetX,
            WorldBackupConfig.backupProgressOffsetY,
            WorldBackupConfig.chatNoticeMode,
            WorldBackupConfig.showPauseMenuStatus,
            WorldBackupConfig.showPauseMenuActions,
            Math.max(0, Math.min(1440, WorldBackupConfig.pauseScheduledWhenAfkMinutes)),
            WorldBackupConfig.dimensionChangeBackupEnabled,
            Math.max(1, Math.min(1440, WorldBackupConfig.dimensionChangeCooldownMinutes)),
            Math.max(1, WorldBackupConfig.intervalMinutes),
            Math.max(1, WorldBackupConfig.maxVersions),
            Math.max(0, Math.min(365, WorldBackupConfig.dailyRetentionCount)),
            Math.max(0, Math.min(104, WorldBackupConfig.weeklyRetentionCount)),
            Math.max(0, Math.min(1048576, WorldBackupConfig.maxRepositorySizeMiB)),
            Math.max(1, WorldBackupConfig.incrementsPerBase),
            backupRoot,
            normalizedGameDir.resolve(EXPORTS_DIR_NAME).normalize(),
            pathExclusion);
    }

    public void validate(Path activeWorldRoot) {
        validate(backupRoot, activeWorldRoot);
    }

    public static void validate(Path backupRoot, Path activeWorldRoot) {
        Path normalizedBackup = absolute(backupRoot, "backupRoot");
        Path normalizedWorld = absolute(activeWorldRoot, "activeWorldRoot");
        try {
            if (PathRelations.overlaps(normalizedBackup, normalizedWorld)) {
                throw new IllegalArgumentException(
                    "backup root and active world root must not contain each other");
            }
        } catch (IOException invalidPath) {
            throw new IllegalArgumentException("unable to validate path: " + normalizedBackup,
                invalidPath);
        }
    }

    private static Path absolute(Path path, String name) {
        return Objects.requireNonNull(path, name).toAbsolutePath().normalize();
    }

    public boolean isEnabled() {
        return enabled;
    }

    public boolean isScheduledEnabled() {
        return scheduledEnabled;
    }

    public boolean isWorldLoadEnabled() {
        return worldLoadEnabled;
    }

    public boolean isExitEnabled() {
        return exitEnabled;
    }

    public BackupMode getMode() {
        return mode;
    }

    public CompressionProfile getCompressionProfile() {
        return compressionProfile;
    }

    public CompressionProfile getCompressionProfile(BackupTrigger trigger) {
        return trigger == BackupTrigger.EXIT && exitBackupPreferSpeed
            ? CompressionProfile.FAST : compressionProfile;
    }

    public boolean isIncrementalSnapshotEnabled() {
        return incrementalSnapshotEnabled;
    }

    public boolean isChunkDeduplicationEnabled() {
        return chunkDeduplicationEnabled;
    }

    public boolean isSkipUnchangedBackups() {
        return skipUnchangedBackups;
    }

    public int getBackgroundIoLimitMiBPerSecond() {
        return backgroundIoLimitMiBPerSecond;
    }

    public boolean isShowBackupProgress() {
        return showBackupProgress;
    }

    public BackupProgressPosition getBackupProgressPosition() {
        return backupProgressPosition;
    }

    public int getIntervalMinutes() {
        return intervalMinutes;
    }

    public BackupProgressStyle getBackupProgressStyle() { return backupProgressStyle; }
    public int getBackupProgressOffsetX() { return backupProgressOffsetX; }
    public int getBackupProgressOffsetY() { return backupProgressOffsetY; }
    public BackupChatNoticeMode getChatNoticeMode() { return chatNoticeMode; }
    public boolean isShowPauseMenuStatus() { return showPauseMenuStatus; }
    public boolean isShowPauseMenuActions() { return showPauseMenuActions; }
    public int getPauseScheduledWhenAfkMinutes() { return pauseScheduledWhenAfkMinutes; }
    public boolean isDimensionChangeBackupEnabled() { return dimensionChangeBackupEnabled; }
    public int getDimensionChangeCooldownMinutes() { return dimensionChangeCooldownMinutes; }

    public static int clampDisplayOffset(int offset) { return Math.max(-10000, Math.min(10000, offset)); }

    public int getMaxVersions() {
        return maxVersions;
    }

    public int getDailyRetentionCount() {
        return dailyRetentionCount;
    }

    public int getWeeklyRetentionCount() {
        return weeklyRetentionCount;
    }

    public int getMaxRepositorySizeMiB() {
        return maxRepositorySizeMiB;
    }

    public RetentionPolicy getRetentionPolicy() {
        long quotaBytes = maxRepositorySizeMiB <= 0
            ? 0L : (long) maxRepositorySizeMiB * BYTES_PER_MIB;
        return RetentionPolicy.of(maxVersions, dailyRetentionCount, weeklyRetentionCount,
            quotaBytes, ZoneId.systemDefault());
    }

    public int getIncrementsPerBase() {
        return incrementsPerBase;
    }

    public Path getBackupRoot() {
        return backupRoot;
    }

    public Path getExportsRoot() {
        return exportsRoot;
    }

    public PathExclusionMatcher getPathExclusion() {
        return pathExclusion;
    }
}
