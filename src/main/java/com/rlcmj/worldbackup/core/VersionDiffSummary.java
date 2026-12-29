package com.rlcmj.worldbackup.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Pure, zero-I/O manifest diff summary between a restore point and its chronological predecessor.
 */
public final class VersionDiffSummary {
    private static final String SESSION_LOCK = "session.lock";

    private final boolean initialBaseline;
    private final int addedCount;
    private final int modifiedCount;
    private final int deletedCount;
    private final List<String> affectedDimensions;

    private VersionDiffSummary(boolean initialBaseline, int addedCount, int modifiedCount,
                               int deletedCount, List<String> affectedDimensions) {
        this.initialBaseline = initialBaseline;
        this.addedCount = addedCount;
        this.modifiedCount = modifiedCount;
        this.deletedCount = deletedCount;
        this.affectedDimensions = Collections.unmodifiableList(affectedDimensions);
    }

    public static VersionDiffSummary between(SnapshotManifest previous, SnapshotManifest current) {
        Map<String, FileFingerprint> currFiles = current == null
            ? Collections.emptyMap() : current.getFiles();
        boolean initial = previous == null;
        Map<String, FileFingerprint> prevFiles = initial
            ? Collections.emptyMap() : previous.getFiles();

        int added = 0;
        int modified = 0;
        int deleted = 0;
        boolean overworld = false;
        boolean nether = false;
        boolean end = false;
        Set<String> moddedDims = new TreeSet<>();

        for (Map.Entry<String, FileFingerprint> entry : currFiles.entrySet()) {
            String path = entry.getKey();
            if (SESSION_LOCK.equals(path)) continue;
            FileFingerprint old = prevFiles.get(path);
            if (old == null) {
                added++;
            } else if (!old.equals(entry.getValue())) {
                modified++;
            } else {
                continue;
            }
            String dim = classifyDimension(path);
            if ("overworld".equals(dim)) overworld = true;
            else if ("nether".equals(dim)) nether = true;
            else if ("end".equals(dim)) end = true;
            else if (dim != null) moddedDims.add(dim);
        }

        if (!initial) {
            for (String path : prevFiles.keySet()) {
                if (SESSION_LOCK.equals(path)) continue;
                if (!currFiles.containsKey(path)) {
                    deleted++;
                    String dim = classifyDimension(path);
                    if ("overworld".equals(dim)) overworld = true;
                    else if ("nether".equals(dim)) nether = true;
                    else if ("end".equals(dim)) end = true;
                    else if (dim != null) moddedDims.add(dim);
                }
            }
        }

        List<String> dims = new ArrayList<>();
        if (overworld) dims.add("overworld");
        if (nether) dims.add("nether");
        if (end) dims.add("end");
        dims.addAll(moddedDims);
        return new VersionDiffSummary(initial, added, modified, deleted, dims);
    }

    private static String classifyDimension(String relativePath) {
        if (relativePath == null) return null;
        if (relativePath.startsWith("region/")) return "overworld";
        if (relativePath.startsWith("DIM-1/")) return "nether";
        if (relativePath.startsWith("DIM1/")) return "end";
        if (relativePath.startsWith("DIM")) {
            int slash = relativePath.indexOf('/');
            if (slash > 3) {
                String dir = relativePath.substring(0, slash);
                if (isNumericDimensionDir(dir)) {
                    return dir;
                }
            }
        }
        return null;
    }

    private static boolean isNumericDimensionDir(String dir) {
        if (!dir.startsWith("DIM") || dir.length() <= 3) return false;
        int start = dir.charAt(3) == '-' ? 4 : 3;
        if (start >= dir.length()) return false;
        for (int i = start; i < dir.length(); i++) {
            char c = dir.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    public boolean isInitialBaseline() { return initialBaseline; }
    public int getAddedCount() { return addedCount; }
    public int getModifiedCount() { return modifiedCount; }
    public int getDeletedCount() { return deletedCount; }
    public List<String> getAffectedDimensions() { return affectedDimensions; }
}
