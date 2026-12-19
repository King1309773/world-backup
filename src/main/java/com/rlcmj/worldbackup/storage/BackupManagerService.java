package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackgroundIoLimiter;
import com.rlcmj.worldbackup.core.BackupCatalog;
import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.BackupVersion;
import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.PortablePaths;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

public final class BackupManagerService {
    private final CatalogStore catalogs;
    private final RetentionPlanner retention;

    public BackupManagerService() {
        this(new CatalogStore(), new RetentionPlanner());
    }

    BackupManagerService(CatalogStore catalogs, RetentionPlanner retention) {
        this.catalogs = catalogs;
        this.retention = retention;
    }

    public BackupCatalog load(Path repository, String expectedWorldId)
            throws BackupException {
        return load(repository, expectedWorldId, null);
    }

    public BackupCatalog load(Path repository, String expectedWorldId,
                              BackupCancellation cancellation) throws BackupException {
        BackupCatalog catalog = cancellation == null
            ? catalogs.load(requireRepository(repository))
            : catalogs.load(requireRepository(repository), cancellation);
        validateIdentity(catalog, expectedWorldId);
        return catalog;
    }

    public CatalogStore.StampedCatalog loadStamped(Path repository, String expectedWorldId,
            BackupCancellation cancellation) throws BackupException {
        CatalogStore.StampedCatalog stamped = catalogs.loadStamped(requireRepository(repository), cancellation);
        validateIdentity(stamped.getCatalog(), expectedWorldId);
        return stamped;
    }

    public boolean matchesStamp(Path repository, CatalogStore.StampedCatalog stamped,
            BackupCancellation cancellation) throws BackupException {
        return catalogs.matchesStamp(requireRepository(repository), stamped, cancellation);
    }

    public BackupCatalog updateMetadata(Path repository, String expectedWorldId,
                                        String targetVersionId, String label, boolean pinned)
            throws BackupException {
        if (!BackupVersion.isValidLabel(label)) {
            throw new BackupException("worldbackup.error.invalid_label");
        }
        return BackupRepository.mutateCatalog(repository, () -> {
            Path repo = requireRepository(repository);
            BackupCancellation cancellation = new BackupCancellation();
            CatalogStore.StampedCatalog original = catalogs.loadStamped(repo, cancellation);
            BackupCatalog source = original.getCatalog();
            validateIdentity(source, expectedWorldId);
            BackupVersion selected = null;
            for (BackupVersion version : source.getVersions()) {
                if (version.getId().equals(targetVersionId)) {
                    if (selected != null) throw new BackupException("worldbackup.error.restore_chain");
                    selected = version;
                }
            }
            if (selected == null) throw new BackupException("worldbackup.error.restore_chain");
            if (!selected.canEditMetadata()) {
                throw new BackupException("worldbackup.error.version_not_editable");
            }
            if (selected.getLabel().equals(label) && selected.isPinned() == pinned) return source;

            BackupCatalog updated = BackupCatalog.empty(source.getWorldId(),
                source.getDisplayName(),
                Math.max(source.getFormatVersion(), BackupCatalog.METADATA_FORMAT_VERSION));
            BackupVersion edited = selected.withMetadata(label, pinned);
            for (BackupVersion version : source.getVersions()) {
                updated.add(version == selected ? edited : version);
            }
            catalogs.saveReplacing(repo, original, updated, cancellation);
            return updated;
        });
    }

    public DeleteResult delete(Path repository, String expectedWorldId,
                               String targetVersionId)
            throws BackupException {
        return BackupRepository.mutateCatalog(repository, () -> deleteLocked(
            repository, expectedWorldId, targetVersionId));
    }

    private DeleteResult deleteLocked(Path repository, String expectedWorldId,
                                      String targetVersionId) throws BackupException {
        Path repo = requireRepository(repository);
        BackupCancellation cancellation = new BackupCancellation();
        CatalogStore.StampedCatalog original = catalogs.loadStamped(repo, cancellation);
        BackupCatalog source = original.getCatalog();
        validateIdentity(source, expectedWorldId);
        Set<String> retainedVisible = new LinkedHashSet<>();
        boolean found = false;
        for (BackupVersion version : source.getVersions()) {
            if (!version.isVisible()) continue;
            if (version.getId().equals(targetVersionId)) {
                if (version.isPinned()) throw new BackupException("worldbackup.error.version_pinned");
                found = true;
            } else {
                retainedVisible.add(version.getId());
            }
        }
        if (!found) throw new BackupException("worldbackup.error.restore_chain");
        RetentionPlanner.Plan plan = retention.planKeepingVisibleIds(source, retainedVisible);
        catalogs.saveReplacing(repo, original, plan.getCatalog(), cancellation);

        List<String> warnings = new ArrayList<>();
        Set<String> casArchives = new LinkedHashSet<>();
        for (BackupVersion version : source.getVersions()) {
            if (version.isCas()) casArchives.add(version.getArchiveName());
        }
        for (String archiveName : plan.getArchiveNamesToDelete()) {
            try {
                String safeName = PortablePaths.requireSafeBasename(archiveName);
                boolean isCasRecipe = casArchives.contains(archiveName);
                Path container = isCasRecipe ? repo.resolve("snapshots").toAbsolutePath().normalize() : repo;
                if (isCasRecipe && !Files.exists(container, LinkOption.NOFOLLOW_LINKS)) continue;
                if (isCasRecipe) {
                    BasicFileAttributes containerAttr = Files.readAttributes(container,
                        BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (!containerAttr.isDirectory() || containerAttr.isOther()
                            || Files.isSymbolicLink(container) || !container.equals(container.toRealPath())) {
                        throw new IOException("unsafe snapshots directory");
                    }
                }
                Path archive = container.resolve(safeName).toAbsolutePath().normalize();
                if (!archive.getParent().equals(container)) throw new IOException("archive escaped");
                if (!Files.exists(archive, LinkOption.NOFOLLOW_LINKS)) continue;
                BasicFileAttributes attributes = Files.readAttributes(archive,
                    BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!attributes.isRegularFile() || attributes.isOther()
                        || Files.isSymbolicLink(archive)) {
                    throw new IOException("archive is not a direct regular file");
                }
                Files.delete(archive);
            } catch (IOException | RuntimeException failure) {
                warnings.add(archiveName);
            }
        }
        if (!casArchives.isEmpty() || Files.exists(repo.resolve(PackStore.PACKS_DIR), LinkOption.NOFOLLOW_LINKS)) {
            try {
                new PackCompactor().collectAndCompact(repo, plan.getCatalog(), true,
                    cancellation, BackgroundIoLimiter.unlimited());
            } catch (BackupException | RuntimeException ignored) {
                // Catalog is already committed; compaction retries on the next backup or delete.
            }
        }
        return new DeleteResult(plan.getCatalog(), warnings);
    }

    private static void validateIdentity(BackupCatalog catalog, String expectedWorldId)
            throws BackupException {
        if (expectedWorldId == null || !expectedWorldId.equals(catalog.getWorldId())) {
            throw new BackupException("worldbackup.error.catalog_mismatch");
        }
    }

    private static Path requireRepository(Path repository) throws BackupException {
        try {
            Path repo = repository.toAbsolutePath().normalize();
            BasicFileAttributes attributes = Files.readAttributes(repo,
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attributes.isDirectory() || attributes.isOther()
                    || Files.isSymbolicLink(repo) || !repo.equals(repo.toRealPath())) {
                throw new IOException("unsafe repository");
            }
            return repo;
        } catch (IOException | RuntimeException failure) {
            throw new BackupException("worldbackup.error.path_escape", failure);
        }
    }

    public static final class DeleteResult {
        private final BackupCatalog catalog;
        private final List<String> warnings;

        private DeleteResult(BackupCatalog catalog, List<String> warnings) {
            this.catalog = catalog;
            this.warnings = Collections.unmodifiableList(new ArrayList<>(warnings));
        }

        public BackupCatalog getCatalog() { return catalog; }
        public List<String> getWarnings() { return warnings; }
    }
}
