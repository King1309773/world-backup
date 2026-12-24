package com.rlcmj.worldbackup.client;

import com.rlcmj.worldbackup.storage.RepositoryStorageStats;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Pure, zero-I/O formatter for the single auto-scaled summary line at the top of {@link GuiBackupManager}.
 */
final class BackupManagerHeaderFormatter {
    private static final String[] BYTE_UNITS = { "B", "KiB", "MiB", "GiB", "TiB" };

    private BackupManagerHeaderFormatter() { }

    static String format(BackupListState state, ProgressDisplayModel.Translator translator) {
        int pinned = state.getPinnedCount();
        String base = translator.translate("gui.worldbackup.status.checked_with_pins",
            state.getCheckedCount(),
            state.getTotalCount(),
            state.getTotalCount() - pinned,
            pinned,
            formatBytes(state.getPinnedExtraBytes()));

        RepositoryStorageStats stats = state.getStorageStats();
        if (stats == null || !stats.isMeasured()) {
            return base;
        }

        List<String> details = new ArrayList<>(2);
        if (stats.getSavedPercent() > 0) {
            details.add(translator.translate("gui.worldbackup.status.storage_saved",
                Integer.toString(stats.getSavedPercent())));
        }
        if (stats.isReclaimableKnown() && stats.getReclaimableBytes() > 0L) {
            details.add(translator.translate("gui.worldbackup.status.storage_reclaimable",
                formatBytes(stats.getReclaimableBytes())));
        }

        String diskFormatted = formatBytes(stats.getDiskBytes());
        String storageSegment = details.isEmpty()
            ? translator.translate("gui.worldbackup.status.storage_disk", diskFormatted)
            : translator.translate("gui.worldbackup.status.storage_disk_detail",
                diskFormatted, String.join(" · ", details));
        return base + " · " + storageSegment;
    }

    static String formatBytes(long value) {
        double size = Math.max(0L, value);
        int unit = 0;
        while (size >= 1024D && unit + 1 < BYTE_UNITS.length) {
            size /= 1024D;
            unit++;
        }
        return unit == 0
            ? Long.toString(Math.max(0L, value)) + " " + BYTE_UNITS[unit]
            : String.format(Locale.ROOT, "%.1f %s", size, BYTE_UNITS[unit]);
    }
}
