package com.rlcmj.worldbackup.config;

import com.rlcmj.worldbackup.WorldBackup;
import com.rlcmj.worldbackup.core.BackupMode;
import com.rlcmj.worldbackup.core.CompressionProfile;
import net.minecraftforge.common.config.Config;

@Config(modid = WorldBackup.MOD_ID, name = "worldbackup")
public final class WorldBackupConfig {
    @Config.LangKey("worldbackup.config.enabled")
    public static boolean enabled = true;

    @Config.LangKey("worldbackup.config.scheduled_enabled")
    public static boolean scheduledEnabled = true;

    @Config.LangKey("worldbackup.config.world_load_enabled")
    public static boolean worldLoadEnabled = true;

    @Config.LangKey("worldbackup.config.exit_enabled")
    public static boolean exitEnabled = true;

    @Config.LangKey("worldbackup.config.mode")
    public static BackupMode mode = BackupMode.INCREMENTAL;

    @Config.LangKey("worldbackup.config.compression_profile")
    public static CompressionProfile compressionProfile = CompressionProfile.BALANCED;

    @Config.LangKey("worldbackup.config.exit_prefer_speed")
    public static boolean exitBackupPreferSpeed = false;

    @Config.LangKey("worldbackup.config.incremental_snapshot_enabled")
    public static boolean incrementalSnapshotEnabled = true;

    @Config.LangKey("worldbackup.config.chunk_deduplication_enabled")
    public static boolean chunkDeduplicationEnabled = true;

    @Config.LangKey("worldbackup.config.skip_unchanged_backups")
    public static boolean skipUnchangedBackups = true;

    @Config.RangeInt(min = 0, max = 1024)
    @Config.LangKey("worldbackup.config.background_io_limit")
    public static int backgroundIoLimitMiBPerSecond = 0;

    @Config.LangKey("worldbackup.config.show_backup_progress")
    public static boolean showBackupProgress = true;

    @Config.LangKey("worldbackup.config.backup_progress_position")
    public static BackupProgressPosition backupProgressPosition = BackupProgressPosition.TOP_LEFT;

    @Config.LangKey("worldbackup.config.backup_progress_style")
    public static BackupProgressStyle backupProgressStyle = BackupProgressStyle.COMPACT;

    @Config.RangeInt(min = -10000, max = 10000)
    @Config.LangKey("worldbackup.config.backup_progress_offset_x")
    public static int backupProgressOffsetX = 0;

    @Config.RangeInt(min = -10000, max = 10000)
    @Config.LangKey("worldbackup.config.backup_progress_offset_y")
    public static int backupProgressOffsetY = 0;

    @Config.LangKey("worldbackup.config.chat_notice_mode")
    public static BackupChatNoticeMode chatNoticeMode = BackupChatNoticeMode.HUD_SMART;

    @Config.LangKey("worldbackup.config.show_pause_menu_status")
    public static boolean showPauseMenuStatus = true;

    @Config.LangKey("worldbackup.config.show_pause_menu_actions")
    public static boolean showPauseMenuActions = true;

    @Config.RangeInt(min = 0, max = 1440)
    @Config.LangKey("worldbackup.config.pause_scheduled_when_afk_minutes")
    public static int pauseScheduledWhenAfkMinutes = 0;

    @Config.LangKey("worldbackup.config.dimension_change_backup_enabled")
    public static boolean dimensionChangeBackupEnabled = false;

    @Config.RangeInt(min = 1, max = 1440)
    @Config.LangKey("worldbackup.config.dimension_change_cooldown_minutes")
    public static int dimensionChangeCooldownMinutes = 10;

    @Config.RangeInt(min = 1)
    @Config.LangKey("worldbackup.config.interval_minutes")
    public static int intervalMinutes = 20;

    @Config.RangeInt(min = 1)
    @Config.LangKey("worldbackup.config.max_versions")
    public static int maxVersions = 10;

    @Config.RangeInt(min = 0, max = 365)
    @Config.LangKey("worldbackup.config.daily_retention_count")
    public static int dailyRetentionCount = 0;

    @Config.RangeInt(min = 0, max = 104)
    @Config.LangKey("worldbackup.config.weekly_retention_count")
    public static int weeklyRetentionCount = 0;

    @Config.RangeInt(min = 0, max = 1048576)
    @Config.LangKey("worldbackup.config.max_repository_size_mib")
    public static int maxRepositorySizeMiB = 0;

    @Config.RangeInt(min = 1)
    @Config.LangKey("worldbackup.config.increments_per_base")
    public static int incrementsPerBase = 5;

    @Config.LangKey("worldbackup.config.backup_path")
    public static String backupPath = "backups";

    @Config.LangKey("worldbackup.config.excluded_paths")
    public static String[] excludedPaths = new String[0];

    private WorldBackupConfig() { }
}
