package com.rlcmj.worldbackup.client;

import com.rlcmj.worldbackup.core.BackupMode;
import com.rlcmj.worldbackup.core.BackupTrigger;
import com.rlcmj.worldbackup.core.BackupVersion;
import com.rlcmj.worldbackup.core.SnapshotManifest;
import com.rlcmj.worldbackup.storage.BackupManagerService;
import org.junit.Test;

import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

public class WorldBackupCommandTest {

    @Test
    public void executesNowMilestoneStatusListCompactVerifyAndUsageSubcommands() {
        RecordingActions actions = new RecordingActions();

        // /worldbackup now
        WorldBackupCommand.executeArgs(new String[] { "now" }, actions);
        assertEquals(Arrays.asList("now"), actions.calls);

        // /worldbackup milestone (default timestamp label)
        actions.calls.clear();
        WorldBackupCommand.executeArgs(new String[] { "milestone" }, actions);
        assertEquals(1, actions.calls.size());
        assertTrue(actions.calls.get(0).startsWith("milestone:"));
        assertTrue(BackupVersion.isValidLabel(actions.calls.get(0).substring("milestone:".length())));

        // /worldbackup milestone Before Ender Dragon
        actions.calls.clear();
        WorldBackupCommand.executeArgs(new String[] { "milestone", "Before", "Ender", "Dragon" }, actions);
        assertEquals(Arrays.asList("milestone:Before Ender Dragon"), actions.calls);

        // /worldbackup milestone with invalid § label
        actions.calls.clear();
        actions.messages.clear();
        WorldBackupCommand.executeArgs(new String[] { "milestone", "§cInvalid" }, actions);
        assertTrue(actions.calls.isEmpty());
        assertEquals(Arrays.asList("worldbackup.error.invalid_label"), actions.messages);

        // /worldbackup status, list, list 10, compact, compact cancel, export, export <id>, export cancel
        actions.calls.clear();
        WorldBackupCommand.executeArgs(new String[] { "status" }, actions);
        WorldBackupCommand.executeArgs(new String[] { "list" }, actions);
        WorldBackupCommand.executeArgs(new String[] { "list", "10" }, actions);
        WorldBackupCommand.executeArgs(new String[] { "compact" }, actions);
        WorldBackupCommand.executeArgs(new String[] { "compact", "cancel" }, actions);
        WorldBackupCommand.executeArgs(new String[] { "export" }, actions);
        WorldBackupCommand.executeArgs(new String[] { "export", "#2" }, actions);
        WorldBackupCommand.executeArgs(new String[] { "export", "20261229-120000-000-abcdef01" }, actions);
        WorldBackupCommand.executeArgs(new String[] { "export", "cancel" }, actions);
        assertEquals(Arrays.asList("status", "list:5", "list:10", "compact", "compact:cancel",
            "export:latest", "export:#2", "export:20261229-120000-000-abcdef01", "export:cancel"), actions.calls);

        // Invalid /worldbackup list counts & trailing extra args print usage
        actions.calls.clear();
        actions.messages.clear();
        WorldBackupCommand.executeArgs(new String[] { "list", "0" }, actions);
        WorldBackupCommand.executeArgs(new String[] { "list", "+5" }, actions);
        WorldBackupCommand.executeArgs(new String[] { "list", "05" }, actions);
        WorldBackupCommand.executeArgs(new String[] { "list", "\uFF11" }, actions);
        WorldBackupCommand.executeArgs(new String[] { "list", "21" }, actions);
        WorldBackupCommand.executeArgs(new String[] { "list", "abc" }, actions);
        WorldBackupCommand.executeArgs(new String[] { "list", "5", "extra" }, actions);
        WorldBackupCommand.executeArgs(new String[] { "export", "#2", "extra" }, actions);
        WorldBackupCommand.executeArgs(new String[] { "export", "cancel", "extra" }, actions);
        assertTrue(actions.calls.isEmpty());
        assertEquals(9, actions.messages.size());
        for (String msg : actions.messages) {
            assertEquals("worldbackup.command.usage", msg);
        }

        // /worldbackup verify & /worldbackup verify cancel
        actions.calls.clear();
        WorldBackupCommand.executeArgs(new String[] { "verify" }, actions);
        WorldBackupCommand.executeArgs(new String[] { "verify", "cancel" }, actions);
        assertEquals(Arrays.asList("verify", "verify:cancel"), actions.calls);

        // Empty or unknown subcommand prints usage
        actions.calls.clear();
        actions.messages.clear();
        WorldBackupCommand.executeArgs(new String[0], actions);
        WorldBackupCommand.executeArgs(new String[] { "unknown" }, actions);
        assertEquals(Arrays.asList("worldbackup.command.usage", "worldbackup.command.usage"),
            actions.messages);

        // Tab completions
        assertEquals(Arrays.asList("now", "milestone", "status", "list", "compact", "export", "verify"),
            WorldBackupCommand.tabCompleteArgs(new String[] { "" }));
        assertEquals(Arrays.asList("milestone"),
            WorldBackupCommand.tabCompleteArgs(new String[] { "mi" }));
        assertEquals(Arrays.asList("list"),
            WorldBackupCommand.tabCompleteArgs(new String[] { "li" }));
        assertEquals(Arrays.asList("compact"),
            WorldBackupCommand.tabCompleteArgs(new String[] { "co" }));
        assertEquals(Arrays.asList("export"),
            WorldBackupCommand.tabCompleteArgs(new String[] { "ex" }));
        assertEquals(Arrays.asList("verify"),
            WorldBackupCommand.tabCompleteArgs(new String[] { "ve" }));
        assertEquals(Arrays.asList("cancel"),
            WorldBackupCommand.tabCompleteArgs(new String[] { "verify", "c" }));
        assertEquals(Arrays.asList("cancel"),
            WorldBackupCommand.tabCompleteArgs(new String[] { "compact", "c" }));
        assertEquals(Arrays.asList("cancel"),
            WorldBackupCommand.tabCompleteArgs(new String[] { "export", "c" }));
        assertEquals(Arrays.asList("cancel", "#1", "#2", "#3"),
            WorldBackupCommand.tabCompleteArgs(new String[] { "export", "" }));
        assertEquals(Arrays.asList("#1", "#2", "#3"),
            WorldBackupCommand.tabCompleteArgs(new String[] { "export", "#" }));
        assertEquals(Arrays.asList("5", "10", "20"),
            WorldBackupCommand.tabCompleteArgs(new String[] { "list", "" }));
        assertEquals(Arrays.asList("10"),
            WorldBackupCommand.tabCompleteArgs(new String[] { "list", "1" }));
        assertTrue(WorldBackupCommand.tabCompleteArgs(new String[] { "now", "extra" }).isEmpty());
    }

    @Test
    public void reportsSingleplayerRequiredWhenWorldNotLoaded() {
        RecordingActions actions = new RecordingActions();
        actions.loaded = false;
        WorldBackupCommand.executeArgs(new String[] { "now" }, actions);
        WorldBackupCommand.executeArgs(new String[] { "milestone", "Test" }, actions);
        WorldBackupCommand.executeArgs(new String[] { "status" }, actions);
        WorldBackupCommand.executeArgs(new String[] { "list" }, actions);
        WorldBackupCommand.executeArgs(new String[] { "compact" }, actions);
        WorldBackupCommand.executeArgs(new String[] { "export" }, actions);
        WorldBackupCommand.executeArgs(new String[] { "verify" }, actions);
        assertTrue(actions.calls.isEmpty());
        assertEquals(Arrays.asList(
            "worldbackup.command.singleplayer_only",
            "worldbackup.command.singleplayer_only",
            "worldbackup.command.singleplayer_only",
            "worldbackup.command.singleplayer_only",
            "worldbackup.command.singleplayer_only",
            "worldbackup.command.singleplayer_only",
            "worldbackup.command.singleplayer_only"), actions.messages);
    }

    @Test
    public void formatsListLinesAndCompactResultsCleanly() {
        ProgressDisplayModel.Translator raw = (k, args) -> k + Arrays.toString(args);
        assertEquals(Collections.singletonList("worldbackup.command.list.empty[]"),
            WorldBackupCommand.formatListLines(Collections.emptyList(), 5, ZoneOffset.UTC, raw));

        BackupVersion hidden = new BackupVersion("v0", 1_700_000_000_000L, BackupTrigger.SCHEDULED,
            BackupMode.FULL, "v0-full.zip", null, null, false, 100L, 50L, 10L,
            new SnapshotManifest(), Collections.emptyList(), Collections.emptyList());
        BackupVersion older = new BackupVersion("v1", 1_700_000_060_000L, BackupTrigger.SCHEDULED,
            BackupMode.INCREMENTAL, "v1-delta.zip", "v0", "v0", true, 200L, 1024L, 10L,
            new SnapshotManifest(), Collections.emptyList(), Collections.emptyList());
        BackupVersion newerPinned = new BackupVersion("v2", 1_700_000_120_000L, BackupTrigger.MANUAL,
            BackupMode.FULL, "v2-full.zip", null, null, true, 300L, 2048L, 20L,
            new SnapshotManifest(), Collections.emptyList(), Collections.emptyList())
            .withMetadata("Pre-Boss", true);

        List<String> lines = WorldBackupCommand.formatListLines(
            Arrays.asList(hidden, older, newerPinned), 5, ZoneOffset.UTC, raw);
        assertEquals(3, lines.size());
        assertTrue(lines.get(0).contains("[2, 2]"));
        assertTrue(lines.get(1).startsWith("worldbackup.command.list.entry_labeled"));
        assertTrue(lines.get(1).contains("Pre-Boss"));
        assertTrue(lines.get(1).contains("gui.worldbackup.pinned_marker"));
        assertTrue(lines.get(2).startsWith("worldbackup.command.list.entry["));

        assertTrue(WorldBackupCommand.formatCompactResult(null, raw)
            .startsWith("gui.worldbackup.status.compact_clean"));
        assertTrue(WorldBackupCommand.formatCompactOutcome(false, null, 0L, raw)
            .startsWith("gui.worldbackup.status.compact_clean"));
        assertTrue(WorldBackupCommand.formatCompactOutcome(false, null, 2048L, raw)
            .startsWith("gui.worldbackup.status.compact_reclaimed"));
        assertTrue(WorldBackupCommand.formatCompactOutcome(true, "pack-bad.wbpk", 0L, raw)
            .contains("pack-bad.wbpk"));
        assertTrue(WorldBackupCommand.formatCompactOutcome(true, null, 0L, raw)
            .startsWith("gui.worldbackup.status.compact_blocked_generic"));

        // selectLatestVisibleVersionId and resolveExportTarget support #index, exact ID, prefix, short-ID, and ambiguity checks
        assertNull(WorldBackupCommand.selectLatestVisibleVersionId(Collections.emptyList()));
        assertNull(WorldBackupCommand.selectLatestVisibleVersionId(Collections.singletonList(hidden)));
        assertEquals("v2", WorldBackupCommand.selectLatestVisibleVersionId(
            Arrays.asList(hidden, older, newerPinned)));

        BackupVersion fullA = new BackupVersion("20261229-120000-000-aabb1122", 1_700_000_500_000L,
            BackupTrigger.MANUAL, BackupMode.FULL, "a.zip", null, null, true, 10L, 10L, 1L,
            new SnapshotManifest(), Collections.emptyList(), Collections.emptyList());
        BackupVersion fullB = new BackupVersion("20261229-120000-000-ccdd3344", 1_700_000_500_000L,
            BackupTrigger.MANUAL, BackupMode.FULL, "b.zip", null, null, true, 10L, 10L, 1L,
            new SnapshotManifest(), Collections.emptyList(), Collections.emptyList());
        List<BackupVersion> tied = Arrays.asList(fullB, fullA);
        assertEquals("20261229-120000-000-aabb1122", WorldBackupCommand.selectLatestVisibleVersionId(tied));
        assertEquals("20261229-120000-000-aabb1122",
            WorldBackupCommand.resolveExportTarget(tied, "#1").versionId);
        assertEquals("20261229-120000-000-ccdd3344",
            WorldBackupCommand.resolveExportTarget(tied, "#2").versionId);
        assertEquals(WorldBackupCommand.VersionResolution.Status.NOT_FOUND,
            WorldBackupCommand.resolveExportTarget(tied, "#0").status);
        assertEquals(WorldBackupCommand.VersionResolution.Status.NOT_FOUND,
            WorldBackupCommand.resolveExportTarget(tied, "#+1").status);
        assertEquals(WorldBackupCommand.VersionResolution.Status.NOT_FOUND,
            WorldBackupCommand.resolveExportTarget(tied, "#01").status);
        assertEquals(WorldBackupCommand.VersionResolution.Status.NOT_FOUND,
            WorldBackupCommand.resolveExportTarget(tied, "#-1").status);
        assertEquals(WorldBackupCommand.VersionResolution.Status.NOT_FOUND,
            WorldBackupCommand.resolveExportTarget(tied, "#\uFF11").status);
        assertEquals(WorldBackupCommand.VersionResolution.Status.NOT_FOUND,
            WorldBackupCommand.resolveExportTarget(tied, "#3").status);
        assertEquals("20261229-120000-000-ccdd3344",
            WorldBackupCommand.resolveExportTarget(tied, "CCDD3344").versionId);
        assertEquals("20261229-120000-000-aabb1122",
            WorldBackupCommand.resolveExportTarget(tied, "20261229-120000-000-aabb").versionId);
        assertEquals(WorldBackupCommand.VersionResolution.Status.AMBIGUOUS,
            WorldBackupCommand.resolveExportTarget(tied, "20261229-120000").status);
        assertEquals(WorldBackupCommand.VersionResolution.Status.NOT_FOUND,
            WorldBackupCommand.resolveExportTarget(tied, "nope").status);
        assertEquals(WorldBackupCommand.VersionResolution.Status.EMPTY,
            WorldBackupCommand.resolveExportTarget(Collections.singletonList(hidden), "#1").status);

        // Safety-mode Export ZIP visibility & enabled gating
        assertTrue(GuiBackupManager.safetyExportZipVisible(true, false, 427));
        assertFalse(GuiBackupManager.safetyExportZipVisible(false, false, 427));
        assertFalse(GuiBackupManager.safetyExportZipVisible(true, true, 427));
        assertFalse(GuiBackupManager.safetyExportZipVisible(true, false, 180));
        assertTrue(GuiBackupManager.safetyExportZipEnabled(true, true, true, true, true, false, false));
        assertFalse(GuiBackupManager.safetyExportZipEnabled(true, true, true, true, false, false, false));
        assertFalse(GuiBackupManager.safetyExportZipEnabled(true, true, true, true, true, false, true));
    }

    @Test
    public void formatsSafetyCopyPrimaryAndHintLinesCleanly() {
        java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
        fmt.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
        String primary = GuiBackupManager.formatSafetyPrimaryLine(
            "World1", "World1-20261009-010203-004", fmt);
        assertEquals("2026-10-09 01:02:03  World1-20261009-010203-004", primary);
        assertEquals("CustomName",
            GuiBackupManager.formatSafetyPrimaryLine("World1", "CustomName", fmt));
        assertEquals("2026-10-09 01:02:03  EvilWorld-20261009-010203-004",
            GuiBackupManager.formatSafetyPrimaryLine(
                "\u00A7cEvilWorld", "\u00A7cEvilWorld-20261009-010203-004", fmt));
        assertEquals("BadCopy",
            GuiBackupManager.formatSafetyPrimaryLine("World1", "\u00A74Bad\nCopy\u0007", fmt));

        ProgressDisplayModel.Translator raw = (k, args) -> k + Arrays.toString(args);
        assertEquals("gui.worldbackup.safety_hint_size[2.0 KiB]",
            GuiBackupManager.formatSafetyHintLine(2048L, raw));
        assertEquals("gui.worldbackup.safety_hint[]",
            GuiBackupManager.formatSafetyHintLine(-1L, raw));

        // BackupListState distinguishes "still measuring" from "measured unreadable (-1L)"
        java.nio.file.Path fakeRepo = java.nio.file.Paths.get("repo");
        java.nio.file.Path c1 = java.nio.file.Paths.get("World1-20261009-010203-004");
        BackupListState measuring = BackupListState.safety(fakeRepo, Collections.singletonList(c1), 0);
        assertFalse(measuring.isSafetyCopyUnreadable(c1.getFileName().toString()));
        BackupListState unreadable = BackupListState.safety(fakeRepo, Collections.singletonList(c1), 0,
            Collections.singletonMap(c1.getFileName().toString(), -1L));
        assertTrue(unreadable.isSafetyCopyUnreadable(c1.getFileName().toString()));
        BackupListState readable = BackupListState.safety(fakeRepo, Collections.singletonList(c1), 0,
            Collections.singletonMap(c1.getFileName().toString(), 4096L));
        assertFalse(readable.isSafetyCopyUnreadable(c1.getFileName().toString()));

        // GuiBackupManager in-GUI maintenance cancellation state helpers
        assertTrue(GuiBackupManager.isActiveMaintenanceCancelable(
            com.rlcmj.worldbackup.runtime.BackupCoordinator.MaintenanceKind.COMPACT,
            com.rlcmj.worldbackup.runtime.BackupCoordinator.MaintenanceKind.COMPACT));
        assertFalse(GuiBackupManager.isActiveMaintenanceCancelable(
            com.rlcmj.worldbackup.runtime.BackupCoordinator.MaintenanceKind.MIGRATE,
            com.rlcmj.worldbackup.runtime.BackupCoordinator.MaintenanceKind.COMPACT));
        assertFalse(GuiBackupManager.isActiveMaintenanceCancelable(
            null,
            com.rlcmj.worldbackup.runtime.BackupCoordinator.MaintenanceKind.COMPACT));
        assertEquals(0xFFCC66, GuiBackupManager.statusColor("gui.worldbackup.status.cancelling_maintenance"));
    }

    private static final class RecordingActions implements WorldBackupCommand.CommandActions {
        boolean loaded = true;
        final List<String> calls = new ArrayList<>();
        final List<String> messages = new ArrayList<>();

        @Override public boolean isSingleplayerLoaded() { return loaded; }
        @Override public void triggerManualBackup() { calls.add("now"); }
        @Override public void triggerMilestoneBackup(String label) { calls.add("milestone:" + label); }
        @Override public void showStatus() { calls.add("status"); }
        @Override public void showList(int limit) { calls.add("list:" + limit); }
        @Override public void triggerCompact() { calls.add("compact"); }
        @Override public void cancelCompact() { calls.add("compact:cancel"); }
        @Override public void triggerExport(String id) { calls.add("export:" + (id == null ? "latest" : id)); }
        @Override public void cancelExport() { calls.add("export:cancel"); }
        @Override public void triggerVerifyIntegrity() { calls.add("verify"); }
        @Override public void cancelVerifyIntegrity() { calls.add("verify:cancel"); }
        @Override public void sendMessage(String key, Object... args) { messages.add(key); }
        @Override public String defaultMilestoneLabel() { return "Milestone 2026-12-28 21:00"; }
    }
}
