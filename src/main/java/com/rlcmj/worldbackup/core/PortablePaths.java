package com.rlcmj.worldbackup.core;

import java.util.Objects;

public final class PortablePaths {
    private static final String WINDOWS_INVALID = "<>:\"|?*";

    private PortablePaths() { }

    public static String normalizeRelativePath(String path) {
        Objects.requireNonNull(path, "path");
        String portable = path.replace('\\', '/');
        if (portable.isEmpty() || portable.charAt(0) == '/' || hasDrivePrefix(portable)) {
            throw new IllegalArgumentException("Path must be portable and relative: " + path);
        }

        int start = 0;
        int length = portable.length();
        while (true) {
            int slash = portable.indexOf('/', start);
            int end = slash < 0 ? length : slash;
            validateSegment(portable, start, end, path);
            if (slash < 0) {
                break;
            }
            start = slash + 1;
        }
        return portable;
    }

    public static String requireSafeBasename(String name) {
        String normalized = normalizeRelativePath(name);
        if (normalized.indexOf('/') >= 0) {
            throw new IllegalArgumentException("Name must not contain directories: " + name);
        }
        return normalized;
    }

    private static boolean hasDrivePrefix(String portable) {
        if (portable.length() < 2 || portable.charAt(1) != ':') {
            return false;
        }
        char first = portable.charAt(0);
        return (first >= 'A' && first <= 'Z') || (first >= 'a' && first <= 'z');
    }

    private static void validateSegment(String portable, int start, int end, String rawPath) {
        int len = end - start;
        if (len == 0
                || (len == 1 && portable.charAt(start) == '.')
                || (len == 2 && portable.charAt(start) == '.'
                    && portable.charAt(start + 1) == '.')) {
            throw new IllegalArgumentException("Path contains an unsafe segment: " + rawPath);
        }
        char last = portable.charAt(end - 1);
        if (last == '.' || last == ' ') {
            throw new IllegalArgumentException("Path segment has an unsafe suffix: " + rawPath);
        }
        int dot = -1;
        for (int index = start; index < end; index++) {
            char value = portable.charAt(index);
            if (Character.isISOControl(value) || WINDOWS_INVALID.indexOf(value) >= 0) {
                throw new IllegalArgumentException("Path contains an unsafe character: " + rawPath);
            }
            if (value == '.' && dot < 0) {
                dot = index;
            }
        }

        int deviceEnd = dot < 0 ? end : dot;
        if (isReservedDevice(portable, start, deviceEnd - start)) {
            throw new IllegalArgumentException("Path uses a reserved device name: " + rawPath);
        }
    }

    private static boolean isReservedDevice(String text, int offset, int length) {
        if (length == 3) {
            return matches3(text, offset, 'C', 'O', 'N')
                || matches3(text, offset, 'P', 'R', 'N')
                || matches3(text, offset, 'A', 'U', 'X')
                || matches3(text, offset, 'N', 'U', 'L');
        }
        if (length == 4) {
            char digit = text.charAt(offset + 3);
            return digit >= '1' && digit <= '9'
                && (matches3(text, offset, 'C', 'O', 'M')
                    || matches3(text, offset, 'L', 'P', 'T'));
        }
        return false;
    }

    private static boolean matches3(String text, int offset, char c0, char c1, char c2) {
        return upperAscii(text.charAt(offset)) == c0
            && upperAscii(text.charAt(offset + 1)) == c1
            && upperAscii(text.charAt(offset + 2)) == c2;
    }

    private static char upperAscii(char value) {
        return value >= 'a' && value <= 'z' ? (char) (value - ('a' - 'A')) : value;
    }
}
