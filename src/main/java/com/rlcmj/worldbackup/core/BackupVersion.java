package com.rlcmj.worldbackup.core;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

public final class BackupVersion {
    public static final int MAX_LABEL_CODE_POINTS = 80;

    private String id;
    private long createdAt;
    private BackupTrigger trigger;
    private BackupMode mode;
    private String archiveName;
    private String parentId;
    private String baseId;
    private boolean visible;
    private long originalBytes;
    private long archiveBytes;
    private long durationMillis;
    private SnapshotManifest manifest;
    private List<String> changedPaths;
    private List<String> deletedPaths;
    private String label;
    private Boolean pinned;

    private BackupVersion() { }

    public BackupVersion(String id, long createdAt, BackupTrigger trigger, BackupMode mode,
                         String archiveName, String parentId, String baseId, boolean visible,
                         long originalBytes, long archiveBytes, long durationMillis,
                         SnapshotManifest manifest, Collection<String> changedPaths,
                         Collection<String> deletedPaths) {
        this.id = requireText(id, "id");
        this.createdAt = requireNonNegative(createdAt, "createdAt");
        this.trigger = Objects.requireNonNull(trigger, "trigger");
        this.mode = Objects.requireNonNull(mode, "mode");
        this.archiveName = PortablePaths.requireSafeBasename(archiveName);
        this.parentId = optionalText(parentId, "parentId");
        this.baseId = optionalText(baseId, "baseId");
        this.visible = visible;
        this.originalBytes = requireNonNegative(originalBytes, "originalBytes");
        this.archiveBytes = requireNonNegative(archiveBytes, "archiveBytes");
        this.durationMillis = requireNonNegative(durationMillis, "durationMillis");
        this.manifest = new SnapshotManifest(Objects.requireNonNull(manifest, "manifest"));
        this.changedPaths = normalizePaths(changedPaths, "changedPaths");
        this.deletedPaths = normalizePaths(deletedPaths, "deletedPaths");
    }

    private BackupVersion(BackupVersion source, boolean visible, String label, boolean pinned) {
        id = source.id;
        createdAt = source.createdAt;
        trigger = source.trigger;
        mode = source.mode;
        archiveName = source.archiveName;
        parentId = source.parentId;
        baseId = source.baseId;
        this.visible = visible;
        originalBytes = source.originalBytes;
        archiveBytes = source.archiveBytes;
        durationMillis = source.durationMillis;
        manifest = source.manifest;
        changedPaths = source.changedPaths;
        deletedPaths = source.deletedPaths;
        this.label = label.isEmpty() ? null : label;
        this.pinned = pinned ? Boolean.TRUE : null;
        if (pinned && !canEditMetadata()) {
            throw new IllegalArgumentException("Only visible full or incremental versions can be pinned");
        }
    }

    public static boolean isValidLabel(String label) {
        if (label == null || label.codePointCount(0, label.length()) > MAX_LABEL_CODE_POINTS) {
            return false;
        }
        return label.codePoints().noneMatch(codePoint -> Character.isISOControl(codePoint)
            || Character.getType(codePoint) == Character.FORMAT
            || Character.getType(codePoint) == Character.LINE_SEPARATOR
            || Character.getType(codePoint) == Character.PARAGRAPH_SEPARATOR
            || codePoint == '\u00a7' || (codePoint >= Character.MIN_SURROGATE
                && codePoint <= Character.MAX_SURROGATE));
    }

    public BackupVersion withMetadata(String label, boolean pinned) {
        if (!isValidLabel(label)) throw new IllegalArgumentException("Invalid backup label");
        return new BackupVersion(this, visible, label, pinned);
    }

    public BackupVersion withVisibility(boolean visible) {
        return this.visible == visible ? this : new BackupVersion(this, visible, getLabel(), isPinned());
    }

    public static BackupVersion full(String id, long createdAt, BackupTrigger trigger,
                                     String archiveName, long originalBytes, long archiveBytes,
                                     long durationMillis, SnapshotManifest manifest) {
        return new BackupVersion(id, createdAt, trigger, BackupMode.FULL, archiveName,
            null, null, true, originalBytes, archiveBytes, durationMillis, manifest,
            Collections.emptyList(), Collections.emptyList());
    }

    private static List<String> normalizePaths(Collection<String> paths, String name) {
        Objects.requireNonNull(paths, name);
        List<String> normalized = new ArrayList<>(paths.size());
        for (String path : paths) {
            normalized.add(SnapshotManifest.normalizePath(path));
        }
        return normalized;
    }

    private static String requireText(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.trim().isEmpty()) {
            throw new IllegalArgumentException(name + " must not be empty");
        }
        return value;
    }

    private static String optionalText(String value, String name) {
        return value == null ? null : requireText(value, name);
    }

    private static long requireNonNegative(long value, String name) {
        if (value < 0L) {
            throw new IllegalArgumentException(name + " must not be negative");
        }
        return value;
    }

    public String getId() {
        return id;
    }

    public long getCreatedAt() {
        return createdAt;
    }

    public BackupTrigger getTrigger() {
        return trigger;
    }

    public BackupMode getMode() {
        return mode;
    }

    public String getArchiveName() {
        return archiveName;
    }

    public String getParentId() {
        return parentId;
    }

    public String getBaseId() {
        return baseId;
    }

    public boolean isVisible() {
        return visible;
    }

    public boolean canEditMetadata() {
        return visible && (mode == BackupMode.FULL || mode == BackupMode.INCREMENTAL);
    }

    public String getLabel() {
        return label == null ? "" : label;
    }

    public boolean isPinned() {
        return Boolean.TRUE.equals(pinned);
    }

    public long getOriginalBytes() {
        return originalBytes;
    }

    public long getArchiveBytes() {
        return archiveBytes;
    }

    public long getDurationMillis() {
        return durationMillis;
    }

    public SnapshotManifest getManifest() {
        return new SnapshotManifest(manifest);
    }

    public List<String> getChangedPaths() {
        return Collections.unmodifiableList(changedPaths);
    }

    public List<String> getDeletedPaths() {
        return Collections.unmodifiableList(deletedPaths);
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof BackupVersion)) {
            return false;
        }
        BackupVersion that = (BackupVersion) other;
        return createdAt == that.createdAt
            && visible == that.visible
            && isPinned() == that.isPinned()
            && getLabel().equals(that.getLabel())
            && originalBytes == that.originalBytes
            && archiveBytes == that.archiveBytes
            && durationMillis == that.durationMillis
            && id.equals(that.id)
            && trigger == that.trigger
            && mode == that.mode
            && archiveName.equals(that.archiveName)
            && Objects.equals(parentId, that.parentId)
            && Objects.equals(baseId, that.baseId)
            && manifest.equals(that.manifest)
            && changedPaths.equals(that.changedPaths)
            && deletedPaths.equals(that.deletedPaths);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, createdAt, trigger, mode, archiveName, parentId, baseId, visible,
            originalBytes, archiveBytes, durationMillis, manifest, changedPaths, deletedPaths,
            getLabel(), isPinned());
    }
}
