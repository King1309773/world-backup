package com.rlcmj.worldbackup.core;

import java.util.Objects;

/**
 * Optional metadata (label and pin/lock state) requested at backup creation time.
 */
public final class BackupMetadataRequest {
    private static final BackupMetadataRequest NONE = new BackupMetadataRequest("", false);

    private final String label;
    private final boolean pinned;

    private BackupMetadataRequest(String label, boolean pinned) {
        String normalized = label == null ? "" : label.trim();
        if (!BackupVersion.isValidLabel(normalized)) {
            throw new IllegalArgumentException("Invalid backup label");
        }
        this.label = normalized;
        this.pinned = pinned;
    }

    public static BackupMetadataRequest none() {
        return NONE;
    }

    public static BackupMetadataRequest milestone(String label) {
        return new BackupMetadataRequest(label, true);
    }

    public String getLabel() {
        return label;
    }

    public boolean isPinned() {
        return pinned;
    }

    public boolean isNone() {
        return !pinned && label.isEmpty();
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof BackupMetadataRequest)) return false;
        BackupMetadataRequest that = (BackupMetadataRequest) other;
        return pinned == that.pinned && Objects.equals(label, that.label);
    }

    @Override
    public int hashCode() {
        return Objects.hash(label, pinned);
    }
}
