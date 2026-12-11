package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.PortablePaths;

import java.util.Locale;

/** One name serves as both the direct saves directory and the in-game display name. */
public final class NewWorldName {
    public static final int MAX_CODE_POINTS = 60;
    public static final int MAX_UTF16_LENGTH = 2 * MAX_CODE_POINTS;
    static final String STAGING_DIRECTORY = ".worldbackup-restore";

    private NewWorldName() { }

    public static String requireValid(String name) throws BackupException {
        if (!isValid(name)) throw new BackupException("worldbackup.error.new_world_name");
        return name;
    }

    public static boolean isValid(String name) {
        if (name == null || name.isEmpty() || STAGING_DIRECTORY.equalsIgnoreCase(name)
                || name.length() > MAX_UTF16_LENGTH
                || name.codePointCount(0, name.length()) > MAX_CODE_POINTS
                || isSpace(name.codePointAt(0)) || isSpace(name.codePointBefore(name.length()))) {
            return false;
        }
        for (int offset = 0; offset < name.length();) {
            int codePoint = name.codePointAt(offset);
            int type = Character.getType(codePoint);
            if (type == Character.SURROGATE || type == Character.FORMAT
                    || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR
                    || codePoint == 0xA7) {
                return false;
            }
            offset += Character.charCount(codePoint);
        }
        try {
            PortablePaths.requireSafeBasename(name);
        } catch (IllegalArgumentException unsafe) {
            return false;
        }
        int dot = name.indexOf('.');
        String device = (dot < 0 ? name : name.substring(0, dot)).trim().toUpperCase(Locale.ROOT);
        return !device.matches("(?:CON|PRN|AUX|NUL|CONIN\\$|CONOUT\\$|(?:COM|LPT)[0-9¹²³])");
    }

    private static boolean isSpace(int codePoint) {
        return Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint);
    }
}
