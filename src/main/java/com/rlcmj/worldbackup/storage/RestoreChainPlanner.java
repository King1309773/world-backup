package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackupCatalog;
import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.BackupMode;
import com.rlcmj.worldbackup.core.BackupVersion;
import com.rlcmj.worldbackup.core.FileFingerprint;
import com.rlcmj.worldbackup.core.SnapshotManifest;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** Resolves restore dependency chains, validates archive transitions, and plans selective payloads. */
final class RestoreChainPlanner {
    static final String SESSION_LOCK = "session.lock";

    private RestoreChainPlanner() { }

    static List<BackupVersion> resolveChain(BackupCatalog catalog, String targetId)
            throws BackupException {
        return resolveChainCached(indexVersions(catalog), targetId, new HashMap<>());
    }

    static Map<String, BackupVersion> indexVersions(BackupCatalog catalog) throws BackupException {
        Map<String, BackupVersion> byId = new HashMap<>();
        for (BackupVersion version : catalog.getVersions()) {
            if (byId.put(version.getId(), version) != null) {
                throw chainError("Duplicate version ID: " + version.getId());
            }
        }
        return byId;
    }

    static List<BackupVersion> resolveChainCached(Map<String, BackupVersion> byId, String targetId,
            Map<String, List<BackupVersion>> cache) throws BackupException {
        BackupVersion target = byId.get(targetId);
        if (target == null) {
            throw chainError("Unknown target version: " + targetId);
        }
        if (!target.isVisible()) {
            throw chainError("Target version is an internal dependency: " + targetId);
        }
        return buildChain(target, byId, cache, new HashSet<>());
    }

    private static List<BackupVersion> buildChain(BackupVersion current,
            Map<String, BackupVersion> byId, Map<String, List<BackupVersion>> cache,
            Set<String> visiting) throws BackupException {
        List<BackupVersion> cached = cache.get(current.getId());
        if (cached != null) return cached;
        if (!visiting.add(current.getId())) {
            throw chainError("Cycle at version: " + current.getId());
        }
        List<BackupVersion> chain;
        if (current.isCas()) {
            if (current.getParentId() != null || current.getBaseId() != null) {
                throw chainError("Independent CAS backup has dependencies: " + current.getId());
            }
            chain = Collections.singletonList(current);
        } else if (current.getMode() == BackupMode.FULL || current.getMode() == BackupMode.OVERWRITE) {
            if (current.getParentId() != null || current.getBaseId() != null) {
                throw chainError("Independent backup has dependencies: " + current.getId());
            }
            chain = Collections.singletonList(current);
        } else {
            if (current.getMode() != BackupMode.INCREMENTAL || current.getParentId() == null
                    || current.getBaseId() == null) {
                throw chainError("Invalid incremental version: " + current.getId());
            }
            BackupVersion parent = byId.get(current.getParentId());
            if (parent == null) {
                throw missingDependency(current.getParentId());
            }
            if (!byId.containsKey(current.getBaseId())) {
                throw missingDependency(current.getBaseId());
            }
            List<BackupVersion> parentChain = buildChain(parent, byId, cache, visiting);
            BackupVersion base = parentChain.get(0);
            if (base.getMode() != BackupMode.FULL || !base.getId().equals(current.getBaseId())) {
                throw chainError("Incompatible dependency at: " + current.getId());
            }
            chain = new ArrayList<>(parentChain);
            chain.add(current);
        }
        visiting.remove(current.getId());
        List<BackupVersion> immutable = Collections.unmodifiableList(chain);
        cache.put(current.getId(), immutable);
        return immutable;
    }

    static void validateArchiveInspection(List<BackupVersion> chain, int index,
                                          BackupVersion version, ArchiveInspection inspection)
            throws BackupException {
        if (!inspection.manifest.equals(version.getManifest())) {
            throw chainError("Archive manifest differs from catalog: " + version.getId());
        }
        Set<String> expectedIncluded;
        Set<String> expectedDeleted;
        if (index == 0) {
            if (!version.getChangedPaths().isEmpty() || !version.getDeletedPaths().isEmpty()) {
                throw chainError("Independent backup has delta metadata: " + version.getId());
            }
            expectedIncluded = new TreeSet<>(version.getManifest().getFiles().keySet());
            expectedDeleted = Collections.emptySet();
        } else {
            SnapshotDiff diff = SnapshotDiff.between(
                chain.get(index - 1).getManifest(), version.getManifest());
            expectedIncluded = new TreeSet<>(diff.getChangedPaths());
            expectedDeleted = new TreeSet<>(diff.getDeletedPaths());
            if (!expectedIncluded.equals(new TreeSet<>(version.getChangedPaths()))
                    || !expectedDeleted.equals(new TreeSet<>(version.getDeletedPaths()))) {
                throw chainError("Catalog delta does not describe its state transition: "
                    + version.getId());
            }
        }
        if (!expectedIncluded.equals(inspection.metadata.included)
                || !expectedDeleted.equals(inspection.metadata.deleted)) {
            throw chainError("Archive delta metadata differs from catalog: " + version.getId());
        }
    }

    /** Called only after every source archive and every chain transition passed validation. */
    static List<Map<String, FileFingerprint>> planSelectedPayloads(
            List<ArchiveStore.ArchiveDescription> descriptions) throws BackupException {
        Map<String, Integer> owners = new HashMap<>();
        List<Map<String, FileFingerprint>> selected = new ArrayList<>();
        for (int index = 0; index < descriptions.size(); index++) {
            ArchiveStore.ArchiveDescription description = descriptions.get(index);
            selected.add(new HashMap<>());
            for (String deleted : description.getDeleted()) owners.remove(deleted);
            for (String included : description.getIncluded()) owners.put(included, index);
        }
        SnapshotManifest target = descriptions.get(descriptions.size() - 1).getSnapshot();
        if (!owners.keySet().equals(target.getFiles().keySet())) {
            throw chainError("Payload owners do not describe the final snapshot");
        }
        for (Map.Entry<String, FileFingerprint> file : target.getFiles().entrySet()) {
            Integer owner = owners.get(file.getKey());
            FileFingerprint source = owner == null ? null
                : descriptions.get(owner).getSnapshot().get(file.getKey());
            FileFingerprint expected = file.getValue();
            if (source == null || source.getSize() != expected.getSize()
                    || !source.getSha256().equals(expected.getSha256())) {
                throw chainError("Missing matching payload owner: " + file.getKey());
            }
            if (!SESSION_LOCK.equals(file.getKey())) {
                selected.get(owner).put(file.getKey(), expected);
            }
        }
        return selected;
    }

    static long restorePayloadBytes(SnapshotManifest manifest) {
        long bytes = 0L;
        for (Map.Entry<String, FileFingerprint> file : manifest.getFiles().entrySet()) {
            if (SESSION_LOCK.equals(file.getKey())) continue;
            long size = file.getValue().getSize();
            if (size > Long.MAX_VALUE - bytes) return Long.MAX_VALUE;
            bytes += size;
        }
        return bytes;
    }

    private static BackupException chainError(String detail) {
        return new BackupException("worldbackup.error.restore_chain",
            new IllegalStateException(detail));
    }

    private static BackupException missingDependency(String id) {
        IllegalStateException cause = new IllegalStateException("Missing indexed dependency: " + id);
        if (id.length() > 160
                || id.codePoints().anyMatch(codePoint ->
                    Character.isISOControl(codePoint) || codePoint == 0x00a7)) {
            return new BackupException("worldbackup.error.restore_chain", cause);
        }
        return new BackupException("worldbackup.error.dependency_missing", cause, id);
    }

    static final class ArchiveInspection {
        final SnapshotManifest manifest;
        final ArchiveMetadata metadata;

        ArchiveInspection(SnapshotManifest manifest, ArchiveMetadata metadata) {
            this.manifest = manifest;
            this.metadata = metadata;
        }
    }

    static final class ArchiveMetadata {
        final Set<String> included;
        final Set<String> deleted;

        ArchiveMetadata(Set<String> included, Set<String> deleted) {
            this.included = included;
            this.deleted = deleted;
        }
    }
}
