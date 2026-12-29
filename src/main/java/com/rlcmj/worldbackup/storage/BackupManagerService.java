package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackgroundIoLimiter;
import com.rlcmj.worldbackup.core.BackupCatalog;
import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.BackupVersion;
import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.PortablePaths;
import com.rlcmj.worldbackup.progress.ProgressSink;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

public final class BackupManagerService {
    private static final int WINDOWS_REPARSE_POINT = 0x400;
    private static final Pattern MANAGED_ZIP_NAME = Pattern.compile(
        "[0-9]{8}-[0-9]{6}-[0-9]{3}-[0-9a-f]{8}-(full|delta|latest)\\.zip");
    private final CatalogStore catalogs;
    private final RetentionPlanner retention;
    private final RestoredTreeVerifier.DosAttributeReader dosReader;

    public BackupManagerService() {
        this(new CatalogStore(), new RetentionPlanner(), RestoredTreeVerifier.DEFAULT_DOS_READER);
    }

    BackupManagerService(CatalogStore catalogs, RetentionPlanner retention) {
        this(catalogs, retention, RestoredTreeVerifier.DEFAULT_DOS_READER);
    }

    BackupManagerService(CatalogStore catalogs, RetentionPlanner retention,
                         RestoredTreeVerifier.DosAttributeReader dosReader) {
        this.catalogs = catalogs;
        this.retention = retention;
        this.dosReader = dosReader;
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
                            || Files.isSymbolicLink(container) || isWindowsReparsePoint(container)
                            || !container.equals(container.toRealPath())) {
                        throw new IOException("unsafe snapshots directory");
                    }
                }
                Path archive = container.resolve(safeName).toAbsolutePath().normalize();
                if (!archive.getParent().equals(container)) throw new IOException("archive escaped");
                BasicFileAttributes attributes;
                try {
                    attributes = Files.readAttributes(archive,
                        BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                } catch (NoSuchFileException missing) {
                    continue;
                }
                if (!attributes.isRegularFile() || attributes.isOther()
                        || Files.isSymbolicLink(archive) || isWindowsReparsePoint(archive)
                        || !archive.toRealPath().equals(archive)) {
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

    private Path requireRepository(Path repository) throws BackupException {
        try {
            Path repo = repository.toAbsolutePath().normalize();
            BasicFileAttributes attributes = Files.readAttributes(repo,
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attributes.isDirectory() || attributes.isOther()
                    || Files.isSymbolicLink(repo) || isWindowsReparsePoint(repo)
                    || !repo.equals(repo.toRealPath())) {
                throw new IOException("unsafe repository");
            }
            return repo;
        } catch (IOException | RuntimeException failure) {
            throw new BackupException("worldbackup.error.path_escape", failure);
        }
    }

    public Path prepareDirectoryToOpen(Path repository) throws BackupException {
        if (repository == null) {
            throw new BackupException("worldbackup.error.path_escape");
        }
        try {
            Path normalized = repository.toAbsolutePath().normalize();
            List<Path> missingChain = new ArrayList<>();
            Path cursor = normalized;
            while (cursor != null && !Files.exists(cursor, LinkOption.NOFOLLOW_LINKS)) {
                missingChain.add(cursor);
                cursor = cursor.getParent();
            }
            if (cursor == null) {
                throw new IOException("no existing ancestor for repository");
            }
            validateRealDirectory(cursor);
            for (int index = missingChain.size() - 1; index >= 0; index--) {
                Path child = missingChain.get(index);
                PortablePaths.requireSafeBasename(child.getFileName().toString());
                if (!Files.exists(child, LinkOption.NOFOLLOW_LINKS)) {
                    Files.createDirectory(child);
                }
                validateRealDirectory(child);
            }
            validateRealDirectory(normalized);
            return normalized.toRealPath();
        } catch (IOException | RuntimeException failure) {
            throw new BackupException("worldbackup.error.path_escape", failure);
        }
    }

    public RepositoryStorageStats measureInitialStorage(Path repository, BackupCatalog catalog,
                                                        BackupCancellation cancellation)
            throws BackupException {
        BackupCancellation effective = cancellation != null ? cancellation : new BackupCancellation();
        checkCancellation(effective);
        if (repository == null || !existsFailClosed(repository)) {
            return RepositoryStorageStats.initial(0L, sumLogicalVisibleBytes(catalog), true, 0L);
        }
        Path repo = requireRepository(repository);
        Set<String> retainedZips = new HashSet<>();
        Set<String> retainedRecipes = new HashSet<>();
        boolean hasCasVersions = false;
        if (catalog != null) {
            for (BackupVersion version : catalog.getVersions()) {
                if (version.isCas()) {
                    hasCasVersions = true;
                    retainedRecipes.add(version.getArchiveName());
                } else {
                    retainedZips.add(version.getArchiveName());
                }
            }
        }
        DiskInventory inv = scanBoundedDiskInventory(repo, retainedZips, retainedRecipes, effective);
        long logical = sumLogicalVisibleBytes(catalog);
        if (!hasCasVersions && !inv.hasPacksDir) {
            return RepositoryStorageStats.initial(inv.totalDiskBytes, logical, true, inv.nonPackGarbageBytes);
        }
        return RepositoryStorageStats.initial(inv.totalDiskBytes, logical, false, 0L);
    }

    public RepositoryStorageStats measureCompletedStorage(Path repository, BackupCatalog catalog,
                                                          Set<String> verifiedVisibleLiveBlobs,
                                                          String failedVisibleCasArchive,
                                                          BackupCancellation cancellation)
            throws BackupException {
        BackupCancellation effective = cancellation != null ? cancellation : new BackupCancellation();
        checkCancellation(effective);
        if (repository == null || !existsFailClosed(repository)) {
            return RepositoryStorageStats.complete(0L, sumLogicalVisibleBytes(catalog), 0L, null);
        }
        Path repo = requireRepository(repository);
        Set<String> retainedZips = new HashSet<>();
        Set<String> retainedRecipes = new HashSet<>();
        List<BackupVersion> hiddenCasVersions = new ArrayList<>();
        boolean hasCasVersions = false;
        if (catalog != null) {
            for (BackupVersion version : catalog.getVersions()) {
                if (version.isCas()) {
                    hasCasVersions = true;
                    retainedRecipes.add(version.getArchiveName());
                    if (!version.isVisible()) {
                        hiddenCasVersions.add(version);
                    }
                } else {
                    retainedZips.add(version.getArchiveName());
                }
            }
        }
        DiskInventory inv = scanBoundedDiskInventory(repo, retainedZips, retainedRecipes, effective);
        long logical = sumLogicalVisibleBytes(catalog);
        if (failedVisibleCasArchive != null) {
            return RepositoryStorageStats.complete(inv.totalDiskBytes, logical, 0L, failedVisibleCasArchive);
        }
        if (!hasCasVersions && !inv.hasPacksDir) {
            return RepositoryStorageStats.complete(inv.totalDiskBytes, logical, inv.nonPackGarbageBytes, null);
        }
        Set<String> liveBlobs = new HashSet<>(
            verifiedVisibleLiveBlobs != null ? verifiedVisibleLiveBlobs : Collections.emptySet());
        for (BackupVersion hidden : hiddenCasVersions) {
            checkCancellation(effective);
            try {
                CasRecipeStore.CasRecipe recipe = CasRecipeStore.readVerified(
                    repo, hidden.getArchiveName(), hidden.getRecipeSha256(), effective);
                liveBlobs.addAll(CasRecipeStore.collectReferencedBlobs(recipe));
            } catch (BackupException failure) {
                if ("worldbackup.error.cancelled".equals(failure.getTranslationKey())) {
                    throw failure;
                }
                return RepositoryStorageStats.complete(inv.totalDiskBytes, logical, 0L, hidden.getArchiveName());
            }
        }
        long deadPackBytes = 0L;
        if (inv.hasPacksDir) {
            PackStore.PackIndex packIndex = PackStore.openIndex(repo, effective);
            if (!packIndex.getCorruptPacks().isEmpty()) {
                String corruptPack = packIndex.getCorruptPacks().iterator().next();
                return RepositoryStorageStats.complete(inv.totalDiskBytes, logical, 0L, corruptPack);
            }
            for (PackStore.PackSummary summary : packIndex.getSummaries().values()) {
                long liveStored = 0L;
                for (PackStore.PackEntry entry : summary.entries) {
                    if (liveBlobs.contains(entry.sha256)) {
                        liveStored += entry.storedLen;
                    }
                }
                long dead = liveStored == 0L
                    ? summary.fileSize
                    : Math.max(0L, summary.totalStoredBytes - liveStored);
                deadPackBytes = saturatingAdd(deadPackBytes, dead);
            }
        }
        return RepositoryStorageStats.complete(inv.totalDiskBytes, logical,
            saturatingAdd(inv.nonPackGarbageBytes, deadPackBytes), null);
    }

    public CompactResult compact(Path repository, String expectedWorldId) throws BackupException {
        return compact(repository, expectedWorldId, new BackupCancellation());
    }

    public CompactResult compact(Path repository, String expectedWorldId,
                                 BackupCancellation cancellation) throws BackupException {
        BackupCancellation effective = cancellation != null ? cancellation : new BackupCancellation();
        return BackupRepository.mutateCatalog(repository,
            () -> compactLocked(repository, expectedWorldId, effective));
    }

    public static boolean hasLegacyVersions(BackupCatalog catalog) {
        if (catalog == null) return false;
        for (BackupVersion version : catalog.getVersions()) {
            if (!version.isCas()) return true;
        }
        return false;
    }

    public MigrationResult migrateLegacyToCas(Path repository, String expectedWorldId,
                                              BackupCancellation cancellation,
                                              ProgressSink progress) throws BackupException {
        return new LegacyToCasMigrator(new ArchiveStore(), catalogs,
            path -> Files.getFileStore(path).getUsableSpace())
            .migrate(repository, expectedWorldId, cancellation, progress);
    }

    public RepositoryIntegrityAuditor.AuditReport auditIntegrity(Path repository,
                                                                 String expectedWorldId,
                                                                 BackupCancellation cancellation,
                                                                 ProgressSink progress)
            throws BackupException {
        return new RepositoryIntegrityAuditor(catalogs, new ArchiveStore())
            .audit(repository, expectedWorldId, cancellation, progress);
    }

    private CompactResult compactLocked(Path repository, String expectedWorldId,
                                        BackupCancellation cancellation) throws BackupException {
        checkCancellation(cancellation);
        if (repository == null || !existsFailClosed(repository)) {
            return new CompactResult(0L, 0L, 0L, false, null, 0);
        }
        Path repo = requireRepository(repository);
        if (!existsFailClosed(repo.resolve("index.json"))) {
            return new CompactResult(0L, 0L, 0L, false, null, 0);
        }
        CatalogStore.StampedCatalog stamped = catalogs.loadStamped(repo, cancellation);
        BackupCatalog catalog = stamped.getCatalog();
        validateIdentity(catalog, expectedWorldId);

        Set<String> retainedZips = new HashSet<>();
        Set<String> retainedRecipes = new HashSet<>();
        for (BackupVersion version : catalog.getVersions()) {
            if (version.isCas()) {
                retainedRecipes.add(version.getArchiveName());
            } else {
                retainedZips.add(version.getArchiveName());
            }
        }
        DiskInventory before = scanBoundedDiskInventory(repo, retainedZips, retainedRecipes, cancellation);
        checkCancellation(cancellation);
        int cleanedItems = deleteUnreferencedManagedTopLevelFiles(repo, retainedZips);

        PackCompactor.CompactionReport report = PackCompactor.eager().collectAndCompact(
            repo, catalog, true, cancellation, BackgroundIoLimiter.unlimited());
        cleanedItems += report.tempFilesDeleted + report.orphanRecipesDeleted
            + report.sweptPacks + report.compactedOldPacks;

        DiskInventory after = scanBoundedDiskInventory(repo, retainedZips, retainedRecipes, cancellation);
        long reclaimed = Math.max(0L, before.totalDiskBytes - after.totalDiskBytes);
        return new CompactResult(before.totalDiskBytes, after.totalDiskBytes, reclaimed,
            report.abortedForSafety, report.blockingArchiveName, cleanedItems);
    }

    private int deleteUnreferencedManagedTopLevelFiles(Path repo, Set<String> retainedZips) {
        int removed = 0;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(repo)) {
            for (Path entry : stream) {
                try {
                    String name = entry.getFileName().toString();
                    boolean orphanManagedZip = MANAGED_ZIP_NAME.matcher(name).matches()
                        && !retainedZips.contains(name);
                    boolean staleTemp = name.endsWith(PackStore.BUILDING_SUFFIX) || name.endsWith(".tmp");
                    if (!orphanManagedZip && !staleTemp) {
                        continue;
                    }
                    Path normalizedEntry = entry.toAbsolutePath().normalize();
                    BasicFileAttributes attr = Files.readAttributes(normalizedEntry,
                        BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (attr.isRegularFile() && !attr.isOther() && !Files.isSymbolicLink(normalizedEntry)
                            && !isWindowsReparsePoint(normalizedEntry)
                            && normalizedEntry.getParent().equals(repo)
                            && normalizedEntry.toRealPath().equals(normalizedEntry)) {
                        if (Files.deleteIfExists(normalizedEntry)) {
                            removed++;
                        }
                    }
                } catch (IOException | RuntimeException ignored) {
                    // Best-effort per-entry cleanup; continue remaining files.
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // Best-effort cleanup of orphan managed files.
        }
        return removed;
    }

    private DiskInventory scanBoundedDiskInventory(Path repo, Set<String> retainedZips,
                                                   Set<String> retainedRecipes,
                                                   BackupCancellation cancellation)
            throws BackupException {
        long total = 0L;
        long garbage = 0L;
        boolean hasPacksDir = false;
        try (DirectoryStream<Path> top = Files.newDirectoryStream(repo)) {
            for (Path entry : top) {
                checkCancellation(cancellation);
                BasicFileAttributes attr = Files.readAttributes(entry,
                    BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attr.isSymbolicLink() || attr.isOther()) {
                    continue;
                }
                String name = entry.getFileName().toString();
                if (attr.isRegularFile()) {
                    if (isWindowsReparsePoint(entry)) {
                        continue;
                    }
                    total = saturatingAdd(total, attr.size());
                    if ((MANAGED_ZIP_NAME.matcher(name).matches() && !retainedZips.contains(name))
                            || name.endsWith(PackStore.BUILDING_SUFFIX) || name.endsWith(".tmp")) {
                        garbage = saturatingAdd(garbage, attr.size());
                    }
                } else if (attr.isDirectory()) {
                    if (PackStore.PACKS_DIR.equals(name) && isSafeChildDirectory(repo, entry)) {
                        hasPacksDir = true;
                        try (DirectoryStream<Path> packs = Files.newDirectoryStream(entry)) {
                            for (Path packEntry : packs) {
                                checkCancellation(cancellation);
                                BasicFileAttributes pAttr = Files.readAttributes(packEntry,
                                    BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                                if (pAttr.isRegularFile() && !pAttr.isSymbolicLink() && !pAttr.isOther()
                                        && !isWindowsReparsePoint(packEntry)) {
                                    total = saturatingAdd(total, pAttr.size());
                                    if (packEntry.getFileName().toString().endsWith(PackStore.BUILDING_SUFFIX)) {
                                        garbage = saturatingAdd(garbage, pAttr.size());
                                    }
                                }
                            }
                        }
                    } else if (CasRecipeStore.SNAPSHOTS_DIR.equals(name) && isSafeChildDirectory(repo, entry)) {
                        try (DirectoryStream<Path> snaps = Files.newDirectoryStream(entry)) {
                            for (Path snapEntry : snaps) {
                                checkCancellation(cancellation);
                                BasicFileAttributes sAttr = Files.readAttributes(snapEntry,
                                    BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                                if (sAttr.isRegularFile() && !sAttr.isSymbolicLink() && !sAttr.isOther()
                                        && !isWindowsReparsePoint(snapEntry)) {
                                    total = saturatingAdd(total, sAttr.size());
                                    String sName = snapEntry.getFileName().toString();
                                    if (sName.endsWith(PackStore.BUILDING_SUFFIX)
                                            || (sName.endsWith(CasRecipeStore.RECIPE_EXT)
                                                && !retainedRecipes.contains(sName))) {
                                        garbage = saturatingAdd(garbage, sAttr.size());
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } catch (BackupException failure) {
            throw failure;
        } catch (IOException | RuntimeException failure) {
            throw new BackupException("worldbackup.error.scan", failure);
        }
        return new DiskInventory(total, garbage, hasPacksDir);
    }

    private boolean isSafeChildDirectory(Path parent, Path child) throws IOException {
        if (Files.isSymbolicLink(child) || isWindowsReparsePoint(child)) {
            return false;
        }
        Path normalized = child.toAbsolutePath().normalize();
        return normalized.getParent().equals(parent) && normalized.equals(child.toRealPath());
    }

    private void validateRealDirectory(Path path) throws IOException {
        BasicFileAttributes attr = Files.readAttributes(path,
            BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attr.isDirectory() || attr.isOther() || Files.isSymbolicLink(path)
                || isWindowsReparsePoint(path)
                || !path.toAbsolutePath().normalize().equals(path.toRealPath())) {
            throw new IOException("unsafe directory: " + path);
        }
    }

    private boolean isWindowsReparsePoint(Path path) throws IOException {
        return RestoredTreeVerifier.isWindowsReparsePoint(path, dosReader);
    }

    private static boolean existsFailClosed(Path path) throws BackupException {
        try {
            Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return true;
        } catch (NoSuchFileException missing) {
            return false;
        } catch (IOException | RuntimeException failure) {
            throw new BackupException("worldbackup.error.path_escape", failure);
        }
    }

    private static long sumLogicalVisibleBytes(BackupCatalog catalog) {
        if (catalog == null) return 0L;
        long total = 0L;
        for (BackupVersion version : catalog.getVersions()) {
            if (version.isVisible()) {
                total = saturatingAdd(total, Math.max(0L, version.getOriginalBytes()));
            }
        }
        return total;
    }

    private static long saturatingAdd(long a, long b) {
        if (b <= 0L) return a;
        if (a > Long.MAX_VALUE - b) return Long.MAX_VALUE;
        return a + b;
    }

    private static void checkCancellation(BackupCancellation cancellation) throws BackupException {
        try {
            if (cancellation != null) cancellation.check();
        } catch (InterruptedIOException failure) {
            throw new BackupException("worldbackup.error.cancelled", failure);
        }
    }

    private static final class DiskInventory {
        final long totalDiskBytes;
        final long nonPackGarbageBytes;
        final boolean hasPacksDir;

        DiskInventory(long totalDiskBytes, long nonPackGarbageBytes, boolean hasPacksDir) {
            this.totalDiskBytes = totalDiskBytes;
            this.nonPackGarbageBytes = nonPackGarbageBytes;
            this.hasPacksDir = hasPacksDir;
        }
    }

    public static final class CompactResult {
        private final long bytesBefore;
        private final long bytesAfter;
        private final long reclaimedBytes;
        private final boolean abortedForSafety;
        private final String blockingArchiveName;
        private final int cleanedItems;

        CompactResult(long bytesBefore, long bytesAfter, long reclaimedBytes,
                      boolean abortedForSafety, String blockingArchiveName, int cleanedItems) {
            this.bytesBefore = bytesBefore;
            this.bytesAfter = bytesAfter;
            this.reclaimedBytes = reclaimedBytes;
            this.abortedForSafety = abortedForSafety;
            this.blockingArchiveName = blockingArchiveName;
            this.cleanedItems = cleanedItems;
        }

        public long getBytesBefore() { return bytesBefore; }
        public long getBytesAfter() { return bytesAfter; }
        public long getReclaimedBytes() { return reclaimedBytes; }
        public boolean isAbortedForSafety() { return abortedForSafety; }
        public String getBlockingArchiveName() { return blockingArchiveName; }
        public int getCleanedItems() { return cleanedItems; }
    }

    public static final class MigrationResult {
        private final int migratedVersions;
        private final int removedLegacyArchives;
        private final long bytesBefore;
        private final long bytesAfter;
        private final long reclaimedBytes;
        private final List<String> warnings;

        MigrationResult(int migratedVersions, int removedLegacyArchives,
                        long bytesBefore, long bytesAfter, long reclaimedBytes,
                        List<String> warnings) {
            this.migratedVersions = migratedVersions;
            this.removedLegacyArchives = removedLegacyArchives;
            this.bytesBefore = bytesBefore;
            this.bytesAfter = bytesAfter;
            this.reclaimedBytes = reclaimedBytes;
            this.warnings = Collections.unmodifiableList(new ArrayList<>(warnings));
        }

        public int getMigratedVersions() { return migratedVersions; }
        public int getRemovedLegacyArchives() { return removedLegacyArchives; }
        public long getBytesBefore() { return bytesBefore; }
        public long getBytesAfter() { return bytesAfter; }
        public long getReclaimedBytes() { return reclaimedBytes; }
        public List<String> getWarnings() { return warnings; }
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
