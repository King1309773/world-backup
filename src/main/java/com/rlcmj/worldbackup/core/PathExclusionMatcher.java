package com.rlcmj.worldbackup.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Pure, compiled portable glob matcher for user-configured world path exclusions.
 *
 * <p>Always hard-protects {@code level.dat} (never excluded) and the world root directory
 * ({@code ""}) so backups always remain bootable Minecraft saves.
 */
public final class PathExclusionMatcher implements Predicate<String> {
    public static final PathExclusionMatcher NONE = new PathExclusionMatcher(
        Collections.emptyList(), Collections.emptyList(), Collections.emptyList());

    private static final String PROTECTED_LEVEL_DAT = "level.dat";

    private final List<String> patterns;
    private final List<Pattern> fileMatchers;
    private final List<Pattern> directorySubtreeMatchers;

    private PathExclusionMatcher(List<String> patterns,
                                 List<Pattern> fileMatchers,
                                 List<Pattern> directorySubtreeMatchers) {
        this.patterns = Collections.unmodifiableList(patterns);
        this.fileMatchers = Collections.unmodifiableList(fileMatchers);
        this.directorySubtreeMatchers = Collections.unmodifiableList(directorySubtreeMatchers);
    }

    public static PathExclusionMatcher compile(String[] rawPatterns) throws BackupException {
        if (rawPatterns == null || rawPatterns.length == 0) {
            return NONE;
        }
        return compile(Arrays.asList(rawPatterns));
    }

    public static PathExclusionMatcher compile(List<String> rawPatterns) throws BackupException {
        if (rawPatterns == null || rawPatterns.isEmpty()) {
            return NONE;
        }
        List<String> normalizedList = new ArrayList<>();
        List<Pattern> filePatterns = new ArrayList<>();
        List<Pattern> dirPatterns = new ArrayList<>();
        for (String raw : rawPatterns) {
            if (raw == null) {
                continue;
            }
            String trimmed = raw.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            String normalized = validateAndNormalize(trimmed);
            normalizedList.add(normalized);
            if (normalized.endsWith("/")) {
                String dirPrefix = normalized.substring(0, normalized.length() - 1);
                String dirRegex = compileGlobToRegex(dirPrefix);
                filePatterns.add(Pattern.compile("^" + dirRegex + "/.*$"));
                dirPatterns.add(Pattern.compile("^" + dirRegex + "(?:/.*)?$"));
            } else if ("**".equals(normalized)) {
                filePatterns.add(Pattern.compile("^.+$"));
                dirPatterns.add(Pattern.compile("^.+$"));
            } else if (normalized.endsWith("/**")) {
                String dirPrefix = normalized.substring(0, normalized.length() - 3);
                String dirRegex = compileGlobToRegex(dirPrefix);
                filePatterns.add(Pattern.compile("^" + dirRegex + "/.*$"));
                dirPatterns.add(Pattern.compile("^" + dirRegex + "(?:/.*)?$"));
            } else {
                String fileRegex = compileGlobToRegex(normalized);
                filePatterns.add(Pattern.compile("^" + fileRegex + "$"));
            }
        }
        if (normalizedList.isEmpty()) {
            return NONE;
        }
        return new PathExclusionMatcher(normalizedList, filePatterns, dirPatterns);
    }

    public boolean isEmpty() {
        return fileMatchers.isEmpty();
    }

    public List<String> getPatterns() {
        return patterns;
    }

    @Override
    public boolean test(String relativePortablePath) {
        return isExcluded(relativePortablePath);
    }

    /**
     * Returns {@code true} if the given file path (relative to world root, {@code /}-separated)
     * should be excluded. Always returns {@code false} for {@code level.dat}.
     */
    public boolean isExcluded(String relativePortablePath) {
        if (fileMatchers.isEmpty() || relativePortablePath == null || relativePortablePath.isEmpty()) {
            return false;
        }
        String normalized = SnapshotManifest.normalizePath(relativePortablePath);
        if (PROTECTED_LEVEL_DAT.equalsIgnoreCase(normalized)) {
            return false;
        }
        for (Pattern pattern : fileMatchers) {
            if (pattern.matcher(normalized).matches()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns {@code true} only when the directory AND every possible descendant under it
     * are guaranteed excluded (allowing safe {@code SKIP_SUBTREE} during tree traversal).
     * Never returns {@code true} for the world root ({@code ""}).
     */
    public boolean isDirectoryExcluded(String relativePortableDir) {
        if (directorySubtreeMatchers.isEmpty() || relativePortableDir == null
                || relativePortableDir.isEmpty()) {
            return false;
        }
        String normalized = SnapshotManifest.normalizePath(relativePortableDir);
        if (normalized.isEmpty()) {
            return false;
        }
        for (Pattern pattern : directorySubtreeMatchers) {
            if (pattern.matcher(normalized).matches()) {
                return true;
            }
        }
        return false;
    }

    private static String validateAndNormalize(String raw) throws BackupException {
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                throw invalid(raw);
            }
        }
        String slash = raw.replace('\\', '/');
        if (slash.startsWith("/") || slash.contains("//") || slash.contains("***")) {
            throw invalid(raw);
        }
        if (slash.length() >= 2 && slash.charAt(1) == ':'
                && ((slash.charAt(0) >= 'A' && slash.charAt(0) <= 'Z')
                    || (slash.charAt(0) >= 'a' && slash.charAt(0) <= 'z'))) {
            throw invalid(raw);
        }
        if (slash.indexOf(':') >= 0) {
            throw invalid(raw);
        }
        boolean trailingSlash = slash.endsWith("/");
        String body = trailingSlash ? slash.substring(0, slash.length() - 1) : slash;
        if (body.isEmpty()) {
            throw invalid(raw);
        }
        String[] segments = body.split("/", -1);
        for (String segment : segments) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                throw invalid(raw);
            }
            if (segment.contains("**") && !"**".equals(segment)) {
                throw invalid(raw);
            }
        }
        return slash;
    }

    private static String compileGlobToRegex(String glob) {
        StringBuilder regex = new StringBuilder(glob.length() * 2);
        int i = 0;
        int len = glob.length();
        while (i < len) {
            char c = glob.charAt(i);
            if (c == '*') {
                if (i + 1 < len && glob.charAt(i + 1) == '*') {
                    if (i + 2 < len && glob.charAt(i + 2) == '/') {
                        regex.append("(?:.+/)?");
                        i += 3;
                    } else {
                        regex.append(".*");
                        i += 2;
                    }
                } else {
                    regex.append("[^/]*");
                    i++;
                }
            } else if (c == '?') {
                regex.append("[^/]");
                i++;
            } else {
                if ("\\.[]{}()+-^$|".indexOf(c) >= 0) {
                    regex.append('\\');
                }
                regex.append(c);
                i++;
            }
        }
        return regex.toString();
    }

    private static BackupException invalid(String raw) {
        return new BackupException("worldbackup.error.invalid_exclusion_pattern", raw);
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof PathExclusionMatcher)) return false;
        return patterns.equals(((PathExclusionMatcher) other).patterns);
    }

    @Override
    public int hashCode() {
        return Objects.hash(patterns);
    }
}
