package com.rlcmj.worldbackup.client;

import com.rlcmj.worldbackup.config.BackupChatNoticeMode;
import com.rlcmj.worldbackup.core.BackupTrigger;

/** Pure policy deciding whether a backup message should be emitted to in-game chat. */
public final class ChatNoticePolicy {
    private ChatNoticePolicy() { }

    public static boolean shouldSendToChat(BackupChatNoticeMode configuredMode,
                                           boolean showHud,
                                           BackupTrigger trigger,
                                           String key) {
        if (!isRoutineKey(key)) {
            return true;
        }
        BackupChatNoticeMode mode = configuredMode == null
            ? BackupChatNoticeMode.HUD_SMART : configuredMode;
        if (mode == BackupChatNoticeMode.ALL) {
            return true;
        }
        if (mode == BackupChatNoticeMode.ERRORS_ONLY) {
            return false;
        }
        // HUD_SMART: when HUD is disabled, fall back to full chat feedback.
        if (!showHud) {
            return true;
        }
        if (trigger == BackupTrigger.MANUAL) {
            return !"worldbackup.message.start".equals(key);
        }
        return false;
    }

    private static boolean isRoutineKey(String key) {
        return "worldbackup.message.start".equals(key)
            || "worldbackup.message.success".equals(key)
            || "worldbackup.message.milestone_success".equals(key)
            || "worldbackup.message.milestone_success_unnamed".equals(key)
            || "worldbackup.message.skipped_unchanged".equals(key);
    }
}
