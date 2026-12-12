package com.rlcmj.worldbackup.core;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

public final class SnapshotManifest {
    private LinkedHashMap<String, FileFingerprint> files;
    private transient volatile boolean shared;
    private transient Map<String, FileFingerprint> unmodifiableView;

    public SnapshotManifest() {
        this.files = new LinkedHashMap<>();
    }

    public SnapshotManifest(Map<String, FileFingerprint> files) {
        Objects.requireNonNull(files, "files");
        this.files = new LinkedHashMap<>(Math.max(16, (int) (files.size() / 0.75f) + 1));
        files.forEach(this::put);
    }

    public SnapshotManifest(SnapshotManifest source) {
        Objects.requireNonNull(source, "source");
        source.shared = true;
        this.files = source.files;
        this.shared = true;
        this.unmodifiableView = source.unmodifiableView;
    }

    public void put(String path, FileFingerprint fingerprint) {
        String normalized = normalizePath(path);
        FileFingerprint checked = Objects.requireNonNull(fingerprint, "fingerprint");
        if (shared) {
            this.files = new LinkedHashMap<>(this.files);
            this.shared = false;
        }
        this.unmodifiableView = null;
        this.files.put(normalized, checked);
    }

    public FileFingerprint get(String path) {
        return files.get(normalizePath(path));
    }

    public Map<String, FileFingerprint> getFiles() {
        Map<String, FileFingerprint> view = unmodifiableView;
        if (view == null) {
            view = Collections.unmodifiableMap(files);
            unmodifiableView = view;
        }
        return view;
    }

    public int size() {
        return files.size();
    }

    public static String normalizePath(String path) {
        return PortablePaths.normalizeRelativePath(path);
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof SnapshotManifest)) {
            return false;
        }
        SnapshotManifest that = (SnapshotManifest) other;
        return files.equals(that.files);
    }

    @Override
    public int hashCode() {
        return files.hashCode();
    }
}
