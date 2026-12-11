package com.rlcmj.worldbackup.client;

import com.rlcmj.worldbackup.core.BackupException;

final class BackupErrorFormatter {
    interface Translation {
        String format(String key, Object... arguments);
    }

    private BackupErrorFormatter() { }

    static String format(Throwable failure, Translation translation) {
        return format(key(failure), arguments(failure), translation);
    }

    static String format(String errorKey, Object[] errorArguments, Translation translation) {
        if ("worldbackup.error.restore_rollback".equals(errorKey)
                && errorArguments.length == 0) {
            errorKey = "worldbackup.error.restore_rollback_unknown";
        }
        if ("worldbackup.error.archive_corrupt".equals(errorKey)
                && errorArguments.length == 1) {
            errorKey = "worldbackup.error.archive_corrupt_named";
        }
        return translation.format(errorKey, errorArguments);
    }

    static String adviceKey(String errorKey) {
        if ("worldbackup.error.archive_missing_named".equals(errorKey)) {
            return "worldbackup.advice.archive_missing";
        }
        if ("worldbackup.error.archive_corrupt".equals(errorKey)
                || "worldbackup.error.archive_corrupt_named".equals(errorKey)) {
            return "worldbackup.advice.archive_corrupt";
        }
        if ("worldbackup.error.dependency_missing".equals(errorKey)
                || "worldbackup.error.restore_chain".equals(errorKey)) {
            return "worldbackup.advice.dependency_missing";
        }
        return null;
    }

    static Object[] arguments(Throwable failure) {
        BackupException backupFailure = findBackupException(failure);
        if (backupFailure != null) return backupFailure.getArguments();
        return new Object[0];
    }

    static String key(Throwable failure) {
        Throwable cursor = failure;
        while (cursor != null) {
            if (cursor instanceof OutOfMemoryError) {
                return "worldbackup.error.catalog_too_large";
            }
            if (cursor instanceof BackupException) {
                return ((BackupException) cursor).getTranslationKey();
            }
            cursor = cursor.getCause();
        }
        return "worldbackup.error.restore_swap";
    }

    private static BackupException findBackupException(Throwable failure) {
        Throwable cursor = failure;
        while (cursor != null) {
            if (cursor instanceof BackupException) return (BackupException) cursor;
            cursor = cursor.getCause();
        }
        return null;
    }
}
