package com.rlcmj.worldbackup.client;

import com.rlcmj.worldbackup.config.BackupChatNoticeMode;
import com.rlcmj.worldbackup.core.BackupTrigger;
import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ChatNoticePolicyTest {
    private static final String[] ROUTINE_KEYS = {
        "worldbackup.message.start",
        "worldbackup.message.success",
        "worldbackup.message.skipped_unchanged"
    };

    private static final String[] IMPORTANT_KEYS = {
        "worldbackup.message.failure",
        "worldbackup.error.timeout",
        "worldbackup.message.busy",
        "worldbackup.message.disabled",
        "worldbackup.message.exit_skipped_busy",
        "worldbackup.message.restore_success",
        "worldbackup.message.restore_failure",
        "worldbackup.message.quota_exceeded_protected",
        "worldbackup.message.quota_blocked_corrupt"
    };

    @Test
    public void importantAndFailureMessagesAlwaysPassInEveryModeAndHudState() {
        BackupChatNoticeMode[] modes = {
            null,
            BackupChatNoticeMode.HUD_SMART,
            BackupChatNoticeMode.ALL,
            BackupChatNoticeMode.ERRORS_ONLY
        };
        BackupTrigger[] triggers = {
            null,
            BackupTrigger.MANUAL,
            BackupTrigger.SCHEDULED,
            BackupTrigger.WORLD_LOAD,
            BackupTrigger.EXIT
        };
        for (BackupChatNoticeMode mode : modes) {
            for (boolean showHud : new boolean[] { true, false }) {
                for (BackupTrigger trigger : triggers) {
                    for (String key : IMPORTANT_KEYS) {
                        assertTrue("Expected pass for " + mode + " hud=" + showHud + " trigger=" + trigger + " key=" + key,
                            ChatNoticePolicy.shouldSendToChat(mode, showHud, trigger, key));
                    }
                }
            }
        }
    }

    @Test
    public void allModeAlwaysSendsRoutineMessages() {
        for (boolean showHud : new boolean[] { true, false }) {
            for (BackupTrigger trigger : BackupTrigger.values()) {
                for (String key : ROUTINE_KEYS) {
                    assertTrue(ChatNoticePolicy.shouldSendToChat(
                        BackupChatNoticeMode.ALL, showHud, trigger, key));
                }
            }
        }
    }

    @Test
    public void errorsOnlySuppressesAllRoutineMessagesRegardlessOfHudOrTrigger() {
        for (boolean showHud : new boolean[] { true, false }) {
            for (BackupTrigger trigger : BackupTrigger.values()) {
                for (String key : ROUTINE_KEYS) {
                    assertFalse(ChatNoticePolicy.shouldSendToChat(
                        BackupChatNoticeMode.ERRORS_ONLY, showHud, trigger, key));
                }
            }
        }
    }

    @Test
    public void hudSmartSuppressesAutomaticRoutineAndManualStartWhenHudIsOnButFallsBackWhenHudIsOff() {
        for (BackupChatNoticeMode mode : new BackupChatNoticeMode[] { BackupChatNoticeMode.HUD_SMART, null }) {
            // When HUD is disabled, all routine messages fall back to chat so feedback is never lost.
            for (BackupTrigger trigger : BackupTrigger.values()) {
                for (String key : ROUTINE_KEYS) {
                    assertTrue(ChatNoticePolicy.shouldSendToChat(mode, false, trigger, key));
                }
            }
            // When HUD is enabled, automatic triggers stay quiet in chat for routine messages.
            for (BackupTrigger auto : new BackupTrigger[] {
                    BackupTrigger.WORLD_LOAD, BackupTrigger.SCHEDULED, BackupTrigger.EXIT }) {
                for (String key : ROUTINE_KEYS) {
                    assertFalse(ChatNoticePolicy.shouldSendToChat(mode, true, auto, key));
                }
            }
            // Manual trigger suppresses redundant start line while keeping completion receipt.
            assertFalse(ChatNoticePolicy.shouldSendToChat(
                mode, true, BackupTrigger.MANUAL, "worldbackup.message.start"));
            assertTrue(ChatNoticePolicy.shouldSendToChat(
                mode, true, BackupTrigger.MANUAL, "worldbackup.message.success"));
            assertTrue(ChatNoticePolicy.shouldSendToChat(
                mode, true, BackupTrigger.MANUAL, "worldbackup.message.skipped_unchanged"));
            assertTrue(ChatNoticePolicy.shouldSendToChat(
                mode, true, BackupTrigger.MANUAL, "worldbackup.message.milestone_success"));
            assertTrue(ChatNoticePolicy.shouldSendToChat(
                mode, true, BackupTrigger.MANUAL, "worldbackup.message.milestone_success_unnamed"));
        }
    }

    @Test
    public void milestoneCompletionIsShownUnderHudSmartAndAllButSuppressedUnderErrorsOnly() {
        for (String key : new String[] {
                "worldbackup.message.milestone_success",
                "worldbackup.message.milestone_success_unnamed" }) {
            for (boolean showHud : new boolean[] { true, false }) {
                assertTrue(ChatNoticePolicy.shouldSendToChat(
                    BackupChatNoticeMode.ALL, showHud, BackupTrigger.MANUAL, key));
                assertTrue(ChatNoticePolicy.shouldSendToChat(
                    BackupChatNoticeMode.HUD_SMART, showHud, BackupTrigger.MANUAL, key));
                assertFalse(ChatNoticePolicy.shouldSendToChat(
                    BackupChatNoticeMode.ERRORS_ONLY, showHud, BackupTrigger.MANUAL, key));
            }
        }
    }
}
