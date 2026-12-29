package com.rlcmj.worldbackup.client;

import com.rlcmj.worldbackup.core.BackupVersion;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

public class WorldBackupCommandTest {

    @Test
    public void executesNowMilestoneStatusAndUsageSubcommands() {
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

        // /worldbackup status
        actions.calls.clear();
        WorldBackupCommand.executeArgs(new String[] { "status" }, actions);
        assertEquals(Arrays.asList("status"), actions.calls);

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
        assertEquals(Arrays.asList("now", "milestone", "status", "verify"),
            WorldBackupCommand.tabCompleteArgs(new String[] { "" }));
        assertEquals(Arrays.asList("milestone"),
            WorldBackupCommand.tabCompleteArgs(new String[] { "mi" }));
        assertEquals(Arrays.asList("verify"),
            WorldBackupCommand.tabCompleteArgs(new String[] { "ve" }));
        assertEquals(Arrays.asList("cancel"),
            WorldBackupCommand.tabCompleteArgs(new String[] { "verify", "c" }));
        assertTrue(WorldBackupCommand.tabCompleteArgs(new String[] { "now", "extra" }).isEmpty());
    }

    @Test
    public void reportsSingleplayerRequiredWhenWorldNotLoaded() {
        RecordingActions actions = new RecordingActions();
        actions.loaded = false;
        WorldBackupCommand.executeArgs(new String[] { "now" }, actions);
        WorldBackupCommand.executeArgs(new String[] { "milestone", "Test" }, actions);
        WorldBackupCommand.executeArgs(new String[] { "status" }, actions);
        WorldBackupCommand.executeArgs(new String[] { "verify" }, actions);
        assertTrue(actions.calls.isEmpty());
        assertEquals(Arrays.asList(
            "worldbackup.command.singleplayer_only",
            "worldbackup.command.singleplayer_only",
            "worldbackup.command.singleplayer_only",
            "worldbackup.command.singleplayer_only"), actions.messages);
    }

    private static final class RecordingActions implements WorldBackupCommand.CommandActions {
        boolean loaded = true;
        final List<String> calls = new ArrayList<>();
        final List<String> messages = new ArrayList<>();

        @Override public boolean isSingleplayerLoaded() { return loaded; }
        @Override public void triggerManualBackup() { calls.add("now"); }
        @Override public void triggerMilestoneBackup(String label) { calls.add("milestone:" + label); }
        @Override public void showStatus() { calls.add("status"); }
        @Override public void triggerVerifyIntegrity() { calls.add("verify"); }
        @Override public void cancelVerifyIntegrity() { calls.add("verify:cancel"); }
        @Override public void sendMessage(String key, Object... args) { messages.add(key); }
        @Override public String defaultMilestoneLabel() { return "Milestone 2026-12-28 21:00"; }
    }
}
