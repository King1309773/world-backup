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
    private BackupStorageFormat storageFormat;
    private String recipeSha256;
    private String semanticHash;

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
        this.storageFormat = source.storageFormat;
        this.recipeSha256 = source.recipeSha256;
        this.semanticHash = source.semanticHash;
        if (pinned && !canEditMetadata()) {
            throw new IllegalArgumentException("Only visible full or incremental versions can be pinned");
        }
    }

    private BackupVersion(BackupVersion source, BackupStorageFormat storageFormat,
                          String recipeSha256, String semanticHash) {
        id = source.id;
        createdAt = source.createdAt;
        trigger = source.trigger;
        mode = source.mode;
        archiveName = source.archiveName;
        parentId = source.parentId;
        baseId = source.baseId;
        visible = source.visible;
        originalBytes = source.originalBytes;
        archiveBytes = source.archiveBytes;
        durationMillis = source.durationMillis;
        manifest = source.manifest;
        changedPaths = source.changedPaths;
        deletedPaths = source.deletedPaths;
        label = source.label;
        pinned = source.pinned;
        this.storageFormat = storageFormat == BackupStorageFormat.ZIP ? null : storageFormat;
        this.recipeSha256 = recipeSha256;
        this.semanticHash = semanticHash;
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

    public static BackupVersion cas(String id, long createdAt, BackupTrigger trigger,
                                    String archiveName, long originalBytes, long archiveBytes,
                                    long durationMillis, SnapshotManifest manifest,
                                    String recipeSha256, String semanticHash) {
        String validRecipeSha = requireSha256(recipeSha256, "recipeSha256");
        String validSemantic = semanticHash == null ? null : requireSha256(semanticHash, "semanticHash");
        BackupVersion base = new BackupVersion(id, createdAt, trigger, BackupMode.INCREMENTAL,
            archiveName, null, null, true, originalBytes, archiveBytes, durationMillis, manifest,
            Collections.emptyList(), Collections.emptyList());
        return new BackupVersion(base, BackupStorageFormat.CAS_PACK_V1, validRecipeSha, validSemantic);
    }

    public BackupVersion withSemanticHash(String semanticHash) {
        String validSemantic = semanticHash == null ? null : requireSha256(semanticHash, "semanticHash");
        if (Objects.equals(this.semanticHash, validSemantic)) {
            return this;
        }
        return new BackupVersion(this, this.storageFormat, this.recipeSha256, validSemantic);
    }

    public BackupVersion withCasMetadata(BackupStorageFormat storageFormat, String recipeSha256,
                                         String semanticHash) {
        BackupStorageFormat format = storageFormat == null ? BackupStorageFormat.ZIP : storageFormat;
        String validRecipe = recipeSha256 == null ? null : requireSha256(recipeSha256, "recipeSha256");
        String validSemantic = semanticHash == null ? null : requireSha256(semanticHash, "semanticHash");
        if (format == BackupStorageFormat.CAS_PACK_V1 && validRecipe == null) {
            throw new IllegalArgumentException("CAS_PACK_V1 requires recipeSha256");
        }
        if (format == BackupStorageFormat.ZIP && validRecipe != null) {
            throw new IllegalArgumentException("ZIP versions must not specify recipeSha256");
        }
        return new BackupVersion(this, format, validRecipe, validSemantic);
    }

    public static boolean isValidSha256(String value) {
        if (value == null || value.length() != 64) {
            return false;
        }
        for (int index = 0; index < 64; index++) {
            char c = value.charAt(index);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
                return false;
            }
        }
        return true;
    }

    private static String requireSha256(String value, String name) {
        if (!isValidSha256(value)) {
            throw new IllegalArgumentException(name + " must be 64 lowercase hex characters");
        }
        return value;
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

    public BackupStorageFormat getStorageFormat() {
        return storageFormat == null ? BackupStorageFormat.ZIP : storageFormat;
    }

    public boolean isCas() {
        return storageFormat == BackupStorageFormat.CAS_PACK_V1;
    }

    public String getRecipeSha256() {
        return recipeSha256;
    }

    public String getSemanticHash() {
        return semanticHash;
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
            && deletedPaths.equals(that.deletedPaths)
            && getStorageFormat() == that.getStorageFormat()
            && Objects.equals(recipeSha256, that.recipeSha256)
            && Objects.equals(semanticHash, that.semanticHash);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, createdAt, trigger, mode, archiveName, parentId, baseId, visible,
            originalBytes, archiveBytes, durationMillis, manifest, changedPaths, deletedPaths,
            getLabel(), isPinned(), getStorageFormat(), recipeSha256, semanticHash);
    }
}
