package com.rlcmj.worldbackup.client;

import com.rlcmj.worldbackup.progress.ProgressSnapshot;

import java.util.Locale;

/**
 * Pure, zero-I/O formatter for the read-only World Backup status line on the {@code Esc} pause menu.
 */
public final class PauseMenuStatusFormatter {
    private static final long NANOS_PER_SECOND = 1_000_000_000L;

    private PauseMenuStatusFormatter() { }

    public static String formatClockMmSs(long remainingNanos) {
        long clamped = Math.max(0L, remainingNanos);
        long totalSeconds = clamped == 0L ? 0L : ((clamped - 1L) / NANOS_PER_SECOND) + 1L;
        long minutes = totalSeconds / 60L;
        long seconds = totalSeconds % 60L;
        return String.format(Locale.ROOT, "%02d:%02d", minutes, seconds);
    }

    public static String format(boolean scheduledEnabled,
                                long remainingNanos,
                                ProgressSnapshot lastSnapshot,
                                long nowNanos,
                                ProgressDisplayModel.Translator translator) {
        return format(scheduledEnabled, remainingNanos, false, lastSnapshot, nowNanos, translator);
    }

    public static String format(boolean scheduledEnabled,
                                long remainingNanos,
                                boolean afkPaused,
                                ProgressSnapshot lastSnapshot,
                                long nowNanos,
                                ProgressDisplayModel.Translator translator) {
        String scheduledSegment;
        if (!scheduledEnabled) {
            scheduledSegment = translator.translate("gui.worldbackup.pause_status.scheduled_off");
        } else if (remainingNanos >= 0L) {
            scheduledSegment = translator.translate(
                afkPaused ? "gui.worldbackup.pause_status.next_afk"
                    : "gui.worldbackup.pause_status.next_paused",
                formatClockMmSs(remainingNanos));
        } else {
            scheduledSegment = translator.translate("gui.worldbackup.pause_status.scheduled_pending");
        }

        String lastSegment;
        if (lastSnapshot == null) {
            lastSegment = translator.translate("gui.worldbackup.pause_status.last_none");
        } else if (!lastSnapshot.isTerminal()) {
            lastSegment = translator.translate("gui.worldbackup.pause_status.last_running");
        } else {
            long elapsedNanos = Math.max(0L, nowNanos - lastSnapshot.getFinishedNanos());
            long ageSeconds = elapsedNanos / NANOS_PER_SECOND;
            String ageText;
            if (ageSeconds < 60L) {
                ageText = translator.translate("gui.worldbackup.pause_status.age_just_now");
            } else if (ageSeconds < 3600L) {
                ageText = translator.translate("gui.worldbackup.pause_status.age_minutes",
                    Long.toString(ageSeconds / 60L));
            } else {
                ageText = translator.translate("gui.worldbackup.pause_status.age_hours",
                    Long.toString(ageSeconds / 3600L));
            }
            String statusText = translator.translate(
                ProgressDisplayModel.statusKey(lastSnapshot.getStatus()));
            lastSegment = translator.translate("gui.worldbackup.pause_status.last_entry",
                ageText, statusText);
        }
        return translator.translate("gui.worldbackup.pause_status.line",
            scheduledSegment, lastSegment);
    }
}
