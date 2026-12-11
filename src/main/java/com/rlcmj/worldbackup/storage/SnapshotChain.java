package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.*;
import java.nio.file.Path;
import java.util.*;

/** Restore-strength chain checks used before allowing inherited fingerprints. */
final class SnapshotChain {
    private SnapshotChain() { }

    static void requireUniqueIds(BackupCatalog catalog) throws BackupException {
        Set<String> ids = new HashSet<>();
        for (BackupVersion version : catalog.getVersions()) {
            if (!ids.add(version.getId())) {
                throw new BackupException("worldbackup.error.catalog_corrupt",
                    new IllegalStateException("Duplicate version ID: " + version.getId()));
            }
        }
    }

    static List<BackupVersion> resolve(BackupCatalog catalog, BackupVersion target)
            throws BackupException {
        Map<String, BackupVersion> byId = new HashMap<>();
        for (BackupVersion version : catalog.getVersions()) {
            if (byId.put(version.getId(), version) != null) throw invalid("Duplicate ID");
        }
        List<BackupVersion> reverse = new ArrayList<>();
        Set<String> visiting = new HashSet<>();
        BackupVersion current = target;
        while (true) {
            if (!visiting.add(current.getId())) throw invalid("Cyclic dependency");
            reverse.add(current);
            if (current.getMode() == BackupMode.FULL
                    || current.getMode() == BackupMode.OVERWRITE) {
                if (current.getParentId() != null || current.getBaseId() != null) {
                    throw invalid("Independent backup has dependencies");
                }
                break;
            }
            if (current.getMode() != BackupMode.INCREMENTAL || current.getParentId() == null
                    || current.getBaseId() == null) throw invalid("Invalid delta dependency");
            current = byId.get(current.getParentId());
            if (current == null) throw invalid("Missing dependency");
        }
        Collections.reverse(reverse);
        for (int index = 1; index < reverse.size(); index++) {
            if (reverse.get(0).getMode() != BackupMode.FULL
                    || !reverse.get(0).getId().equals(reverse.get(index).getBaseId())) {
                throw invalid("Incompatible base ID");
            }
        }
        return reverse;
    }

    static void validate(Path repository, List<BackupVersion> chain, ArchiveStore archives,
                         BackupCancellation cancellation) throws BackupException {
        validate(repository, chain, archives, cancellation, BackgroundIoLimiter.unlimited());
    }

    static void validate(Path repository, List<BackupVersion> chain, ArchiveStore archives,
                         BackupCancellation cancellation, BackgroundIoLimiter backgroundIo)
            throws BackupException {
        for (int index = 0; index < chain.size(); index++) {
            BackupVersion version = chain.get(index);
            ArchiveStore.ArchiveDescription description = archives.readDescription(
                repository.resolve(PortablePaths.requireSafeBasename(version.getArchiveName())),
                cancellation, ArchiveStore.PayloadObserver.NONE, backgroundIo);
            if (!version.getManifest().equals(description.getSnapshot())) {
                throw invalid("Archive manifest differs from catalog");
            }
            Set<String> included;
            Set<String> deleted;
            if (index == 0) {
                if (!version.getChangedPaths().isEmpty() || !version.getDeletedPaths().isEmpty()) {
                    throw invalid("Independent backup has delta metadata");
                }
                included = version.getManifest().getFiles().keySet();
                deleted = Collections.emptySet();
            } else {
                SnapshotDiff diff = SnapshotDiff.between(chain.get(index - 1).getManifest(),
                    version.getManifest());
                included = new TreeSet<>(diff.getChangedPaths());
                deleted = new TreeSet<>(diff.getDeletedPaths());
                if (!included.equals(new TreeSet<>(version.getChangedPaths()))
                        || !deleted.equals(new TreeSet<>(version.getDeletedPaths()))) {
                    throw invalid("Catalog delta does not describe transition");
                }
            }
            if (!new TreeSet<>(included).equals(new TreeSet<>(description.getIncluded()))
                    || !new TreeSet<>(deleted).equals(new TreeSet<>(description.getDeleted()))) {
                throw invalid("Archive delta differs from catalog transition");
            }
        }
    }

    static BackupException invalid(String detail) {
        return new BackupException("worldbackup.error.restore_chain", detail);
    }
}
