package com.rlcmj.worldbackup.client;

import com.rlcmj.worldbackup.core.BackupVersion;
import com.rlcmj.worldbackup.storage.BackupRestorer.AvailabilityResult;
import com.rlcmj.worldbackup.storage.RepositoryStorageStats;
import java.nio.file.Path;
import java.util.*;

/** Immutable client publication: absence of an error is not a completed check. */
final class BackupListState {
    private final Path repository;
    private final List<BackupVersion> versions;
    private final List<Path> safetyCopies;
    private final Map<String, Long> safetyCopySizes;
    private final int stagingCount;
    private final boolean safetyMode;
    private final Set<String> versionIds;
    private final Map<String, AvailabilityResult> outcomes;
    private final int pinnedCount;
    private final long pinnedExtraBytes;
    private final boolean hasLegacyVersions;
    private final RepositoryStorageStats storageStats;

    private BackupListState(Path repository, List<BackupVersion> versions,
                            List<Path> safetyCopies, Map<String, Long> safetyCopySizes,
                            int stagingCount, boolean safetyMode,
                            Set<String> versionIds, Map<String, AvailabilityResult> outcomes,
                            int pinnedCount, long pinnedExtraBytes, boolean hasLegacyVersions,
                            RepositoryStorageStats storageStats) {
        this.repository = Objects.requireNonNull(repository, "repository");
        this.versions = versions;
        this.safetyCopies = safetyCopies;
        this.safetyCopySizes = safetyCopySizes == null ? Collections.emptyMap() : safetyCopySizes;
        this.stagingCount = Math.max(0, stagingCount);
        this.safetyMode = safetyMode;
        this.versionIds = versionIds;
        this.outcomes = outcomes;
        this.pinnedCount = pinnedCount;
        this.pinnedExtraBytes = pinnedExtraBytes;
        this.hasLegacyVersions = hasLegacyVersions;
        this.storageStats = storageStats == null ? RepositoryStorageStats.unknown() : storageStats;
    }

    static BackupListState backups(Path repository, List<BackupVersion> input) {
        List<BackupVersion> visible = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        int pinned = 0;
        boolean hasLegacy = false;
        for (BackupVersion version : input) {
            if (!version.isCas()) hasLegacy = true;
            if (!version.isVisible()) continue;
            if (!ids.add(version.getId())) throw new IllegalArgumentException("duplicate version ID");
            visible.add(version);
            if (version.isPinned()) pinned++;
        }
        visible.sort(Comparator.comparingLong(BackupVersion::getCreatedAt).reversed()
            .thenComparing(BackupVersion::getId));
        return new BackupListState(repository, Collections.unmodifiableList(visible),
            Collections.emptyList(), Collections.emptyMap(), 0, false,
            Collections.unmodifiableSet(ids), Collections.emptyMap(),
            pinned, pinned == 0 ? 0 : pinnedExtraBytes(input, visible), hasLegacy,
            RepositoryStorageStats.unknown());
    }

    static BackupListState safety(Path repository, List<Path> copies) {
        return safety(repository, copies, 0, Collections.emptyMap());
    }

    static BackupListState safety(Path repository, List<Path> copies, int stagingCount) {
        return safety(repository, copies, stagingCount, Collections.emptyMap());
    }

    static BackupListState safety(Path repository, List<Path> copies, int stagingCount,
                                  Map<String, Long> safetyCopySizes) {
        Map<String, Long> sizesCopy = safetyCopySizes == null || safetyCopySizes.isEmpty()
            ? Collections.emptyMap()
            : Collections.unmodifiableMap(new LinkedHashMap<>(safetyCopySizes));
        return new BackupListState(repository, Collections.emptyList(),
            Collections.unmodifiableList(new ArrayList<>(copies)), sizesCopy, stagingCount, true,
            Collections.emptySet(), Collections.emptyMap(), 0, 0, false,
            RepositoryStorageStats.unknown());
    }

    BackupListState withResult(AvailabilityResult result) {
        String id = Objects.requireNonNull(result, "result").getVersionId();
        if (!versionIds.contains(id) || outcomes.containsKey(id)) {
            throw new IllegalArgumentException("unknown or already checked version ID: " + id);
        }
        Map<String, AvailabilityResult> next = new HashMap<>(outcomes);
        next.put(id, result);
        // Metadata and manifests remain shared; only the small outcome map changes.
        return new BackupListState(repository, versions, safetyCopies, safetyCopySizes,
            stagingCount, safetyMode, versionIds, Collections.unmodifiableMap(next),
            pinnedCount, pinnedExtraBytes, hasLegacyVersions, storageStats);
    }

    BackupListState withStorageStats(RepositoryStorageStats nextStats) {
        return new BackupListState(repository, versions, safetyCopies, safetyCopySizes,
            stagingCount, safetyMode, versionIds, outcomes, pinnedCount, pinnedExtraBytes,
            hasLegacyVersions, Objects.requireNonNull(nextStats, "nextStats"));
    }

    private static long pinnedExtraBytes(List<BackupVersion> input, List<BackupVersion> visible) {
        Map<String, BackupVersion> byId = new HashMap<>();
        for (BackupVersion version : input) byId.put(version.getId(), version);
        Map<String, Long> normal = retainedArchives(visible, byId, false);
        Map<String, Long> pinned = retainedArchives(visible, byId, true);
        long extra = 0;
        for (Map.Entry<String, Long> archive : pinned.entrySet()) {
            if (normal.containsKey(archive.getKey())) continue;
            long size = archive.getValue();
            if (size > Long.MAX_VALUE - extra) return Long.MAX_VALUE;
            extra += size;
        }
        return extra;
    }

    private static Map<String, Long> retainedArchives(List<BackupVersion> visible,
            Map<String, BackupVersion> byId, boolean pinned) {
        Map<String, Long> archives = new HashMap<>();
        Set<String> visited = new HashSet<>();
        for (BackupVersion root : visible) {
            if (root.isPinned() != pinned) continue;
            for (BackupVersion current = root; current != null && visited.add(current.getId());
                    current = byId.get(current.getParentId())) {
                archives.merge(current.getArchiveName(), current.getArchiveBytes(), Math::max);
            }
        }
        return archives;
    }

    Path getRepository() { return repository; }
    List<BackupVersion> getVersions() { return versions; }
    List<Path> getSafetyCopies() { return safetyCopies; }
    long getSafetyCopySize(String copyName) {
        Long size = copyName == null ? null : safetyCopySizes.get(copyName);
        return size == null ? -1L : size.longValue();
    }
    boolean isSafetyCopyUnreadable(String copyName) {
        if (copyName == null || !safetyCopySizes.containsKey(copyName)) {
            return false;
        }
        Long size = safetyCopySizes.get(copyName);
        return size != null && size.longValue() < 0L;
    }
    int getStagingCount() { return stagingCount; }
    boolean isSafetyMode() { return safetyMode; }
    int getCheckedCount() { return outcomes.size(); }
    int getTotalCount() { return versions.size(); }
    int getPinnedCount() { return pinnedCount; }
    long getPinnedExtraBytes() { return pinnedExtraBytes; }
    boolean hasLegacyVersions() { return hasLegacyVersions; }
    RepositoryStorageStats getStorageStats() { return storageStats; }
    boolean isChecked(String id) { return outcomes.containsKey(id); }
    String getErrorKey(String id) {
        AvailabilityResult result = outcomes.get(id);
        return result == null ? null : result.getErrorKey();
    }
    Object[] getErrorArguments(String id) {
        AvailabilityResult result = outcomes.get(id);
        return result == null ? new Object[0] : result.getErrorArguments();
    }
    boolean isRecoverable(String id) {
        AvailabilityResult result = outcomes.get(id);
        return result != null && result.isAvailable();
    }
}
