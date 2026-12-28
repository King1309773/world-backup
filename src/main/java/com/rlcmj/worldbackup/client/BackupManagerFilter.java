package com.rlcmj.worldbackup.client;

import com.rlcmj.worldbackup.core.BackupVersion;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

/**
 * Pure filtering, predecessor lookup, and keyboard/wheel navigation helpers for {@link GuiBackupManager}.
 */
final class BackupManagerFilter {
    private BackupManagerFilter() { }

    static List<BackupVersion> filter(List<BackupVersion> allVisibleNewestFirst,
                                      String query, boolean pinnedOnly,
                                      Function<BackupVersion, String> extraSearchText) {
        if (allVisibleNewestFirst == null || allVisibleNewestFirst.isEmpty()) {
            return Collections.emptyList();
        }
        String needle = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        List<BackupVersion> out = new ArrayList<>(allVisibleNewestFirst.size());
        for (BackupVersion version : allVisibleNewestFirst) {
            if (pinnedOnly && !version.isPinned()) {
                continue;
            }
            if (!needle.isEmpty() && !matchesQuery(version, needle, extraSearchText)) {
                continue;
            }
            out.add(version);
        }
        return out;
    }

    private static boolean matchesQuery(BackupVersion version, String needle,
                                        Function<BackupVersion, String> extraSearchText) {
        if (containsIgnoreCase(version.getLabel(), needle)
                || containsIgnoreCase(version.getId(), needle)
                || containsIgnoreCase(version.getTrigger().name(), needle)
                || containsIgnoreCase(version.getMode().name(), needle)) {
            return true;
        }
        if (extraSearchText != null) {
            String extra = extraSearchText.apply(version);
            if (containsIgnoreCase(extra, needle)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsIgnoreCase(String haystack, String lowerNeedle) {
        return haystack != null && haystack.toLowerCase(Locale.ROOT).contains(lowerNeedle);
    }

    /**
     * Returns the immediately older visible restore point in the full chronological list
     * (which is sorted newest-first), or {@code null} if {@code selected} is the oldest.
     */
    static BackupVersion predecessorOf(List<BackupVersion> allVisibleNewestFirst,
                                       BackupVersion selected) {
        if (allVisibleNewestFirst == null || selected == null) {
            return null;
        }
        for (int i = 0; i < allVisibleNewestFirst.size(); i++) {
            if (allVisibleNewestFirst.get(i).getId().equals(selected.getId())) {
                return i + 1 < allVisibleNewestFirst.size() ? allVisibleNewestFirst.get(i + 1) : null;
            }
        }
        return null;
    }

    static int stepSelection(int currentSelection, int delta, int itemCount) {
        if (itemCount <= 0) {
            return -1;
        }
        if (currentSelection < 0 || currentSelection >= itemCount) {
            return delta >= 0 ? 0 : itemCount - 1;
        }
        int next = currentSelection + delta;
        if (next < 0) return 0;
        if (next >= itemCount) return itemCount - 1;
        return next;
    }

    static int nextPageFromWheel(int currentPage, int wheelDelta, int pageCount) {
        if (pageCount <= 1 || wheelDelta == 0) {
            return Math.max(0, Math.min(currentPage, Math.max(0, pageCount - 1)));
        }
        int step = wheelDelta > 0 ? -1 : 1;
        return Math.max(0, Math.min(pageCount - 1, currentPage + step));
    }
}
