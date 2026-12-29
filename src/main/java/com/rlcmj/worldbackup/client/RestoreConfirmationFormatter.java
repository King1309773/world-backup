package com.rlcmj.worldbackup.client;

final class RestoreConfirmationFormatter {
    interface Translation {
        String format(String key, Object... arguments);
    }

    private RestoreConfirmationFormatter() { }

    static String format(String time, String worldFolder, Translation translation) {
        return translation.format("gui.worldbackup.confirm_restore.message",
            time, BackupErrorFormatter.sanitizeDisplayText(worldFolder));
    }

    static String formatNewWorld(String time, String worldFolder, Translation translation) {
        return translation.format("gui.worldbackup.confirm_new_world.message",
            time, BackupErrorFormatter.sanitizeDisplayText(worldFolder));
    }

    static String formatConflict(String conflictingName, Translation translation) {
        return translation.format("worldbackup.error.new_world_exists",
            BackupErrorFormatter.sanitizeDisplayText(conflictingName));
    }
}
