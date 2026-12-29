package com.rlcmj.worldbackup.client;

import com.rlcmj.worldbackup.core.BackupVersion;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.*;

public class V180ClientUiLogicTest {

    @Test
    public void milestonePromptGeneratesValidTimestampedDefaultLabelAndSanitizesPaste() {
        long epochMillis = LocalDateTime.of(2026, 12, 24, 21, 35, 0)
            .toInstant(ZoneOffset.UTC).toEpochMilli();
        String zhLabel = GuiMilestonePrompt.defaultMilestoneLabel(
            epochMillis, ZoneOffset.UTC, "里程碑 %s");
        String enLabel = GuiMilestonePrompt.defaultMilestoneLabel(
            epochMillis, ZoneOffset.UTC, "Milestone %s");
        assertEquals("里程碑 2026-12-24 21:35", zhLabel);
        assertEquals("Milestone 2026-12-24 21:35", enLabel);
        assertTrue(BackupVersion.isValidLabel(zhLabel));
        assertTrue(BackupVersion.isValidLabel(enLabel));

        // Full selection replacement on Ctrl+V
        assertEquals("打末影龙前", GuiMilestonePrompt.evaluatePasteReplacement(
            zhLabel, 0, zhLabel.length(), "打末影龙前"));
        // Reject formatting § or control chars or > 80 code points
        assertNull(GuiMilestonePrompt.evaluatePasteReplacement(
            zhLabel, 0, zhLabel.length(), "§a彩色非法标签"));
        assertNull(GuiMilestonePrompt.evaluatePasteReplacement(
            zhLabel, 0, zhLabel.length(), "bad\nline"));
        StringBuilder tooLong = new StringBuilder();
        for (int i = 0; i < 81; i++) tooLong.append('a');
        assertNull(GuiMilestonePrompt.evaluatePasteReplacement(
            "", 0, 0, tooLong.toString()));

        // Small-window layout guard
        assertTrue(GuiMilestonePrompt.promptLayoutFits(427, 240, 9));
        assertFalse(GuiMilestonePrompt.promptLayoutFits(120, 240, 9));
        assertFalse(GuiMilestonePrompt.promptLayoutFits(427, 90, 9));
    }

    @Test
    public void milestoneHotkeyDecisionRespectsLoadedScreenEnabledAndBusyStates() {
        assertEquals(ClientEventHandler.MilestoneHotkeyAction.IGNORE,
            ClientEventHandler.decideMilestoneHotkey(false, false, true, false));
        assertEquals(ClientEventHandler.MilestoneHotkeyAction.IGNORE,
            ClientEventHandler.decideMilestoneHotkey(true, true, true, false));
        assertEquals(ClientEventHandler.MilestoneHotkeyAction.NOTIFY_DISABLED,
            ClientEventHandler.decideMilestoneHotkey(true, false, false, false));
        assertEquals(ClientEventHandler.MilestoneHotkeyAction.NOTIFY_BUSY,
            ClientEventHandler.decideMilestoneHotkey(true, false, true, true));
        assertEquals(ClientEventHandler.MilestoneHotkeyAction.OPEN_PROMPT,
            ClientEventHandler.decideMilestoneHotkey(true, false, true, false));
    }

    @Test
    public void exportZipButtonGatingAndExportScreenLayoutGuardsBehaveDeterministically() {
        // Hidden in safetyMode, when errorDetails occupies the right pager slot, or in ultra-narrow windows
        assertTrue(GuiBackupManager.exportZipVisible(false, false, 427));
        assertFalse(GuiBackupManager.exportZipVisible(true, false, 427));
        assertFalse(GuiBackupManager.exportZipVisible(false, true, 427));
        assertFalse(GuiBackupManager.exportZipVisible(false, false, 180));

        // Enabled only when selected entry is checked & recoverable, identity validated, not failed, and not busy
        assertTrue(GuiBackupManager.exportZipEnabled(true, true, false, true, true, true, false, false));
        assertFalse(GuiBackupManager.exportZipEnabled(true, true, false, false, true, true, false, false));
        assertFalse(GuiBackupManager.exportZipEnabled(true, true, false, true, false, true, false, false));
        assertFalse(GuiBackupManager.exportZipEnabled(true, true, false, true, true, false, false, false));
        assertFalse(GuiBackupManager.exportZipEnabled(true, true, false, true, true, true, true, false));
        assertFalse(GuiBackupManager.exportZipEnabled(true, true, false, true, true, true, false, true));

        // GuiExportZip resize guard
        assertTrue(GuiExportZip.exportLayoutFits(427, 240, 9));
        assertFalse(GuiExportZip.exportLayoutFits(140, 240, 9));
        assertFalse(GuiExportZip.exportLayoutFits(427, 100, 9));

        // GuiExportZip stale progress suppression & error status color
        assertFalse(GuiExportZip.shouldShowProgress(true, false));
        assertFalse(GuiExportZip.shouldShowProgress(false, false));
        assertTrue(GuiExportZip.shouldShowProgress(false, true));
        assertEquals(0xFF7777, GuiExportZip.succeededOutcomeColor("worldbackup.error.path_escape"));
        assertEquals(0x66FF66, GuiExportZip.succeededOutcomeColor("gui.worldbackup.status.folder_opened"));
        assertEquals(0x66FF66, GuiExportZip.succeededOutcomeColor(null));

        // GuiMilestonePrompt & GuiBackupMetadata Ctrl+V require field visible and focused
        assertTrue(GuiMilestonePrompt.canHandlePaste(true, true));
        assertFalse(GuiMilestonePrompt.canHandlePaste(false, true));
        assertFalse(GuiMilestonePrompt.canHandlePaste(true, false));
        assertTrue(GuiBackupMetadata.canHandlePaste(120, true));
        assertFalse(GuiBackupMetadata.canHandlePaste(100, true));
        assertFalse(GuiBackupMetadata.canHandlePaste(120, false));

        // v1.9.0: Migrate CAS button gating & Esc pause-menu quick action viewport guard
        assertTrue(GuiBackupManager.migrateCasVisible(false, true, true, 427));
        assertFalse(GuiBackupManager.migrateCasVisible(true, true, true, 427));
        assertFalse(GuiBackupManager.migrateCasVisible(false, false, true, 427));
        assertFalse(GuiBackupManager.migrateCasVisible(false, true, false, 427));
        assertFalse(GuiBackupManager.migrateCasVisible(false, true, true, 180));

        assertTrue(ClientEventHandler.pauseActionsFit(427, 240));
        assertTrue(ClientEventHandler.pauseActionsFit(360, 208));
        assertFalse(ClientEventHandler.pauseActionsFit(360, 180));
        assertFalse(ClientEventHandler.pauseActionsFit(360, 199));
        assertFalse(ClientEventHandler.pauseActionsFit(300, 240));
        assertFalse(ClientEventHandler.pauseActionsFit(427, 150));
    }

    @Test
    public void englishAndChineseLangFilesHaveExactKeyParityAndCoverAllV180Keys() throws Exception {
        Map<String, String> en = loadLang("en_us");
        Map<String, String> zh = loadLang("zh_cn");
        assertEquals("en_us.lang and zh_cn.lang must have identical key sets", en.keySet(), zh.keySet());

        String[] requiredV180Keys = {
            "key.worldbackup.milestone",
            "worldbackup.config.daily_retention_count",
            "worldbackup.config.daily_retention_count.tooltip",
            "worldbackup.config.weekly_retention_count",
            "worldbackup.config.weekly_retention_count.tooltip",
            "worldbackup.config.max_repository_size_mib",
            "worldbackup.config.max_repository_size_mib.tooltip",
            "worldbackup.progress.kind.export",
            "worldbackup.message.milestone_success",
            "worldbackup.message.milestone_success_unnamed",
            "worldbackup.message.quota_exceeded_protected",
            "worldbackup.message.quota_blocked_corrupt",
            "gui.worldbackup.milestone.title",
            "gui.worldbackup.milestone.label",
            "gui.worldbackup.milestone.default_label",
            "gui.worldbackup.milestone.hint",
            "gui.worldbackup.milestone.confirm",
            "gui.worldbackup.export_zip",
            "gui.worldbackup.export.title",
            "gui.worldbackup.export.source",
            "gui.worldbackup.export.destination",
            "gui.worldbackup.export.details",
            "gui.worldbackup.export.start",
            "gui.worldbackup.export.open_folder",
            "gui.worldbackup.export.succeeded",
            "worldbackup.trigger.dimension_change",
            "worldbackup.config.excluded_paths",
            "worldbackup.config.excluded_paths.tooltip",
            "worldbackup.config.show_pause_menu_actions",
            "worldbackup.config.show_pause_menu_actions.tooltip",
            "worldbackup.config.pause_scheduled_when_afk_minutes",
            "worldbackup.config.pause_scheduled_when_afk_minutes.tooltip",
            "worldbackup.config.dimension_change_backup_enabled",
            "worldbackup.config.dimension_change_backup_enabled.tooltip",
            "worldbackup.config.dimension_change_cooldown_minutes",
            "worldbackup.config.dimension_change_cooldown_minutes.tooltip",
            "worldbackup.error.invalid_exclusion_pattern",
            "gui.worldbackup.pause_status.next_afk",
            "worldbackup.command.usage",
            "worldbackup.command.singleplayer_only",
            "gui.worldbackup.pause_action.now",
            "gui.worldbackup.pause_action.milestone",
            "gui.worldbackup.search_placeholder",
            "gui.worldbackup.filter_pinned_off",
            "gui.worldbackup.filter_pinned_on",
            "gui.worldbackup.status.filter_empty",
            "gui.worldbackup.diff.baseline",
            "gui.worldbackup.diff.summary",
            "gui.worldbackup.diff.summary_dims",
            "gui.worldbackup.diff.unchanged",
            "gui.worldbackup.dim.overworld",
            "gui.worldbackup.dim.nether",
            "gui.worldbackup.dim.end",
            "gui.worldbackup.migrate_cas",
            "gui.worldbackup.confirm_migrate_cas.title",
            "gui.worldbackup.confirm_migrate_cas.message",
            "gui.worldbackup.status.migrating",
            "gui.worldbackup.status.migrate_success",
            "gui.worldbackup.status.migrate_success_none_freed",
            "gui.worldbackup.status.migrate_noop",
            "worldbackup.command.verify.started",
            "worldbackup.command.verify.empty",
            "worldbackup.command.verify.healthy",
            "worldbackup.command.verify.corrupt",
            "worldbackup.command.verify.corrupt_pack",
            "worldbackup.command.verify.cancelled",
            "worldbackup.command.verify.cancelling",
            "worldbackup.command.verify.not_running",
            "worldbackup.command.verify.failed",
            "gui.worldbackup.details_button",
            "gui.worldbackup.details_screen.title",
            "gui.worldbackup.details_screen.format_cas",
            "gui.worldbackup.details_screen.format_legacy",
            "gui.worldbackup.details_screen.meta_storage",
            "gui.worldbackup.details_screen.meta_hash",
            "gui.worldbackup.details_screen.filter_all",
            "gui.worldbackup.details_screen.filter_added",
            "gui.worldbackup.details_screen.filter_modified",
            "gui.worldbackup.details_screen.filter_deleted",
            "gui.worldbackup.details_screen.no_changes",
            "gui.worldbackup.details_screen.no_filter_matches",
            "gui.worldbackup.details_screen.deep_verify",
            "gui.worldbackup.details_screen.cancel_verify",
            "gui.worldbackup.details_screen.back",
            "gui.worldbackup.details_screen.verify_running",
            "gui.worldbackup.details_screen.verify_cancelled",
            "gui.worldbackup.details_screen.verify_healthy",
            "gui.worldbackup.details_screen.verify_corrupt",
            "gui.worldbackup.details_screen.verify_corrupt_pack",
            "gui.worldbackup.details_screen.compare_prev",
            "gui.worldbackup.details_screen.compare_initial",
            "gui.worldbackup.details_screen.compare_version",
            "gui.worldbackup.details_screen.meta_chain",
            "gui.worldbackup.restore_safety",
            "gui.worldbackup.confirm_safety_restore.title",
            "gui.worldbackup.confirm_safety_restore.message",
            "gui.worldbackup.status.safety_restored",
            "worldbackup.error.safety_level_data"
        };
        for (String key : requiredV180Keys) {
            assertTrue("Missing EN key: " + key, en.containsKey(key) && !en.get(key).trim().isEmpty());
            assertTrue("Missing ZH key: " + key, zh.containsKey(key) && !zh.get(key).trim().isEmpty());
            assertEquals("Placeholder count mismatch for " + key,
                placeholders(en.get(key)), placeholders(zh.get(key)));
        }
    }

    private static Map<String, String> loadLang(String locale) throws Exception {
        Map<String, String> map = new HashMap<>();
        for (String raw : Files.readAllLines(
                Paths.get("src/main/resources/assets/worldbackup/lang/" + locale.toLowerCase(Locale.ROOT) + ".lang"),
                StandardCharsets.UTF_8)) {
            int eq = raw.indexOf('=');
            if (eq > 0) {
                String k = raw.substring(0, eq);
                assertFalse("Duplicate lang key in " + locale + ": " + k, map.containsKey(k));
                map.put(k, raw.substring(eq + 1));
            }
        }
        return map;
    }

    private static int placeholders(String text) {
        Matcher m = Pattern.compile("%(?:\\d+\\$)?[sd]").matcher(text);
        int count = 0;
        while (m.find()) count++;
        return count;
    }
}
