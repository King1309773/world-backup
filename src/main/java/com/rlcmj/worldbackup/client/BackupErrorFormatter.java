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
        return translation.format(errorKey, sanitizeArguments(errorArguments));
    }

    static String sanitizeDisplayText(String raw) {
        return sanitizeText(raw, 160);
    }

    static String sanitizePathText(String raw) {
        return sanitizeText(raw, Integer.MAX_VALUE);
    }

    private static Object[] sanitizeArguments(Object[] arguments) {
        if (arguments == null || arguments.length == 0) return new Object[0];
        Object[] sanitized = new Object[arguments.length];
        for (int index = 0; index < arguments.length; index++) {
            Object value = arguments[index];
            sanitized[index] = value instanceof String
                ? sanitizeText((String) value, Integer.MAX_VALUE) : value;
        }
        return sanitized;
    }

    private static String sanitizeText(String raw, int maxCodePoints) {
        if (raw == null || raw.isEmpty()) return "";
        StringBuilder cleaned = new StringBuilder(Math.min(raw.length(), 160));
        int count = 0;
        for (int offset = 0; offset < raw.length(); ) {
            int cp = raw.codePointAt(offset);
            offset += Character.charCount(cp);
            if (cp == 0x00A7) {
                if (offset < raw.length()) {
                    int next = raw.codePointAt(offset);
                    if (isMinecraftFormatCode(next)) {
                        offset += Character.charCount(next);
                    }
                }
                continue;
            }
            int type = Character.getType(cp);
            if (Character.isISOControl(cp) || type == Character.FORMAT
                    || type == Character.SURROGATE
                    || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR) {
                continue;
            }
            if (count >= maxCodePoints) {
                cleaned.append("...");
                break;
            }
            cleaned.appendCodePoint(cp);
            count++;
        }
        return cleaned.toString();
    }

    private static boolean isMinecraftFormatCode(int cp) {
        return (cp >= '0' && cp <= '9')
            || (cp >= 'a' && cp <= 'f') || (cp >= 'A' && cp <= 'F')
            || (cp >= 'k' && cp <= 'o') || (cp >= 'K' && cp <= 'O')
            || cp == 'r' || cp == 'R';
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
