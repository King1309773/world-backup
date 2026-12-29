package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackgroundIoLimiter;
import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupCatalog;
import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.BackupVersion;
import com.rlcmj.worldbackup.core.DiskSpaceCheck;
import com.rlcmj.worldbackup.core.FileFingerprint;
import com.rlcmj.worldbackup.core.PortablePaths;
import com.rlcmj.worldbackup.core.SnapshotManifest;
import com.rlcmj.worldbackup.progress.ProgressSink;
import com.rlcmj.worldbackup.progress.ProgressStage;
import com.rlcmj.worldbackup.progress.ProgressStep;
import com.rlcmj.worldbackup.progress.ProgressUnit;
import org.apache.logging.log4j.LogManager;

import java.io.IOException;
import java.nio.file.CopyOption;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.locks.Lock;
import java.util.function.Consumer;
import java.util.function.Supplier;

public final class BackupRestorer {
    interface MoveOperations {
        void move(Path source, Path target, CopyOption... options) throws IOException;
    }

    interface Clock {
        long currentTimeMillis();
    }

    interface IdSource {
        String nextId();
    }

    @FunctionalInterface
    interface ArchiveDescriptionReader {
        ArchiveStore.ArchiveDescription read(Path archive, BackupCancellation cancellation)
            throws BackupException;
    }

    private static final MoveOperations NIO_MOVES = new MoveOperations() {
        @Override
        public void move(Path source, Path target, CopyOption... options) throws IOException {
            Files.move(source, target, options);
        }
    };

    private final ArchiveStore archiveStore;
    private final CatalogStore catalogStore;
    private final OverwriteRestoreTransaction overwriteTransaction;
    private final IdSource ids;
    private final ArchiveDescriptionReader availabilityReader;
    private final RestoreMetrics.Factory metricsFactory;

    public BackupRestorer() {
        this(new ArchiveStore(), new CatalogStore(), NIO_MOVES, System::currentTimeMillis,
            () -> UUID.randomUUID().toString());
    }

    BackupRestorer(ArchiveStore archiveStore, CatalogStore catalogStore,
                   MoveOperations moves, Clock clock, IdSource ids) {
        this(archiveStore, catalogStore, moves, clock, ids,
            Objects.requireNonNull(archiveStore, "archiveStore")::readDescription);
    }

    BackupRestorer(ArchiveStore archiveStore, CatalogStore catalogStore,
                   MoveOperations moves, Clock clock, IdSource ids,
                   ArchiveDescriptionReader availabilityReader) {
        this(archiveStore, catalogStore, moves, clock, ids, availabilityReader,
            RestoreMetrics.DEFAULT);
    }

    BackupRestorer(ArchiveStore archiveStore, CatalogStore catalogStore,
                   MoveOperations moves, Clock clock, IdSource ids,
                   RestoreMetrics.Factory metricsFactory) {
        this(archiveStore, catalogStore, moves, clock, ids,
            Objects.requireNonNull(archiveStore, "archiveStore")::readDescription, metricsFactory);
    }

    private BackupRestorer(ArchiveStore archiveStore, CatalogStore catalogStore,
                   MoveOperations moves, Clock clock, IdSource ids,
                   ArchiveDescriptionReader availabilityReader,
                   RestoreMetrics.Factory metricsFactory) {
        this.archiveStore = Objects.requireNonNull(archiveStore, "archiveStore");
        this.catalogStore = Objects.requireNonNull(catalogStore, "catalogStore");
        this.overwriteTransaction = new OverwriteRestoreTransaction(moves, clock);
        this.ids = Objects.requireNonNull(ids, "ids");
        this.availabilityReader = Objects.requireNonNull(availabilityReader,
            "availabilityReader");
        this.metricsFactory = Objects.requireNonNull(metricsFactory, "metricsFactory");
    }

    public Path restore(Path gameDir, Path savesDir, String worldId, Path repository,
                        String targetVersionId) throws BackupException {
        return restore(gameDir, savesDir, worldId, repository, targetVersionId, ProgressSink.NONE);
    }

    public Path restore(Path gameDir, Path savesDir, String worldId, Path repository,
                        String targetVersionId, ProgressSink progress) throws BackupException {
        return restoreWithMetrics(gameDir, savesDir, worldId, repository, targetVersionId, null,
            progress);
    }

    public Path restoreAsNewWorld(Path gameDir, Path savesDir, String worldId, Path repository,
                                  String targetVersionId, String newName, ProgressSink progress)
            throws BackupException {
        return restoreWithMetrics(gameDir, savesDir, worldId, repository, targetVersionId,
            NewWorldName.requireValid(newName), progress);
    }

    private Path restoreWithMetrics(Path gameDir, Path savesDir, String worldId, Path repository,
                                    String targetVersionId, String newName, ProgressSink progress)
            throws BackupException {
        RestoreMetrics metrics = RestoreMetrics.start(metricsFactory);
        boolean succeeded = false;
        try {
            Path restored = restoreMeasured(gameDir, savesDir, worldId, repository,
                targetVersionId, newName, progress, metrics);
            succeeded = true;
            return restored;
        } finally {
            metrics.finish(succeeded);
        }
    }

    private Path restoreMeasured(Path gameDir, Path savesDir, String worldId, Path repository,
            String targetVersionId, String newName, ProgressSink progress, RestoreMetrics metrics)
            throws BackupException {
        RestoreMetrics.Attempt preparation = metrics.begin(RestoreMetrics.Phase.PREPARE);
        progress = ProgressSink.safe(progress);
        ProgressStep validation = progress.begin(ProgressStage.RESTORE_VALIDATE, ProgressUnit.NONE, -1);
        Objects.requireNonNull(gameDir, "gameDir");
        Objects.requireNonNull(savesDir, "savesDir");
        Objects.requireNonNull(repository, "repository");
        requireText(targetVersionId, "targetVersionId");

        Lock repoLock = RepositoryLocks.writeLock(repository);
        repoLock.lock();
        Path temporary = null;
        BasicFileAttributes temporaryIdentity = null;
        boolean preserveTemporary = false;
        BackupException primaryFailure = null;
        try {
            String safeWorldId = PortablePaths.requireSafeBasename(worldId);
            Path game = RestoredTreeVerifier.requireDirectory(gameDir);
            Path saves = RestoredTreeVerifier.requireDirectory(savesDir);
            if (!saves.startsWith(game)) {
                throw RestoredTreeVerifier.pathEscape(savesDir);
            }
            Path repo = RestoredTreeVerifier.requireDirectory(repository);
            Path world = saves.resolve(safeWorldId).normalize();
            RestoredTreeVerifier.requireDirectChild(saves, world, worldId);
            RestoredTreeVerifier.validateWorldTarget(world);
            if (repo.startsWith(world) || world.startsWith(repo)) {
                throw RestoredTreeVerifier.pathEscape(repository);
            }
            Path destination = newName == null ? world : saves.resolve(newName);
            BasicFileAttributes savesIdentity = null;
            if (newName != null) {
                NewWorldPublisher.requireWindowsPublication(saves);
                savesIdentity = RestoredTreeVerifier.identity(saves);
                RestoredTreeVerifier.requireSameDirectory(saves, savesIdentity);
                RestoredTreeVerifier.requireDirectChild(saves, destination, newName);
                if (safeWorldId.equalsIgnoreCase(newName)) {
                    throw NewWorldPublisher.newWorldExists(newName);
                }
                NewWorldPublisher.requireAvailableNewWorld(saves, destination, newName);
                if (repo.startsWith(destination) || destination.startsWith(repo)) {
                    throw RestoredTreeVerifier.pathEscape(repository);
                }
            }

            RestoredTreeVerifier.validateCatalogFile(repo);
            BackupCatalog catalog = catalogStore.load(repo);
            if (!safeWorldId.equals(catalog.getWorldId())) {
                throw new BackupException("worldbackup.error.catalog_mismatch");
            }
            List<BackupVersion> chain = RestoreChainPlanner.resolveChain(catalog, targetVersionId);
            preparation.succeed();
            preparation.close();
            List<ArchiveStore.ArchiveDescription> descriptions = null;
            List<Map<String, FileFingerprint>> selected = null;
            CasRecipeStore.CasRecipe casRecipe = null;
            PackStore.PackIndex casPackIndex = null;
            BackupVersion targetVersion = chain.get(chain.size() - 1);
            try (RestoreMetrics.Attempt source = metrics.begin(RestoreMetrics.Phase.SOURCE_VALIDATE)) {
                if (targetVersion.isCas()) {
                    casPackIndex = PackStore.openIndex(repo, null);
                    casRecipe = validateCasSource(repo, targetVersion, casPackIndex,
                        new HashSet<>(), null, source.archiveObserver());
                } else {
                    descriptions = validateArchives(repo, chain, source.archiveObserver());
                    selected = RestoreChainPlanner.planSelectedPayloads(descriptions);
                }
                source.succeed();
            }
            validation.complete();
            SnapshotManifest targetManifest = targetVersion.getManifest();
            BasicFileAttributes stagingRootIdentity = null;

            try (RestoreMetrics.Attempt rebuild = metrics.begin(RestoreMetrics.Phase.REBUILD)) {
                Path temporaryRoot;
                if (newName == null) {
                    temporaryRoot = RestoredTreeVerifier.createSafeDirectory(game, "worldbackup-tmp");
                } else {
                    RestoredTreeVerifier.requireSameDirectory(saves, savesIdentity);
                    temporaryRoot = saves.resolve(NewWorldName.STAGING_DIRECTORY);
                    if (repo.startsWith(temporaryRoot) || temporaryRoot.startsWith(repo)) {
                        throw RestoredTreeVerifier.pathEscape(temporaryRoot);
                    }
                    temporaryRoot = RestoredTreeVerifier.createSafeDirectory(saves,
                        NewWorldName.STAGING_DIRECTORY);
                    stagingRootIdentity = RestoredTreeVerifier.identity(temporaryRoot);
                    NewWorldPublisher.requireUnlistedStagingRoot(temporaryRoot, stagingRootIdentity);
                    if (!Files.getFileStore(temporaryRoot).equals(Files.getFileStore(saves))) {
                        throw new BackupException("worldbackup.error.new_world_publish_unsupported");
                    }
                }
                DiskSpaceCheck.require("restore", temporaryRoot,
                    RestoreChainPlanner.restorePayloadBytes(targetManifest));
                temporary = newName == null ? createTemporaryDirectory(temporaryRoot, safeWorldId)
                    : Files.createTempDirectory(temporaryRoot, "restore-");
                temporaryIdentity = Files.readAttributes(temporary,
                    BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (targetVersion.isCas()) {
                    reconstructCas(repo, temporary, temporaryIdentity, casRecipe, casPackIndex,
                        progress, rebuild.archiveObserver());
                } else {
                    reconstruct(repo, temporary, temporaryIdentity, chain, descriptions, selected,
                        progress, rebuild.archiveObserver());
                }
                rebuild.succeed();
            }
            RestoredTreeVerifier.verifyMeasuredTree(temporary, targetManifest, progress,
                ProgressStage.RESTORE_VERIFY_TEMP, metrics);
            if (newName != null) {
                RestoredTreeVerifier.requireSameDirectory(temporary, temporaryIdentity);
                SnapshotManifest renamed = new SnapshotManifest(targetManifest);
                renamed.put(NewWorldLevelData.FILE, NewWorldLevelData.rename(temporary, newName));
                RestoredTreeVerifier.requireSameDirectory(temporary, temporaryIdentity);
                NewWorldPublisher.publishNewWorld(saves, savesIdentity, destination, newName,
                    temporary, temporaryIdentity, stagingRootIdentity, renamed, progress, metrics);
                temporary = null;
                return destination;
            }
            Path restored = overwriteTransaction.swap(game, world, temporary, safeWorldId,
                targetManifest, progress, metrics);
            temporary = null;
            return restored;
        } catch (BackupException failure) {
            preserveTemporary = "worldbackup.error.restore_rollback".equals(
                failure.getTranslationKey());
            primaryFailure = failure;
            throw failure;
        } catch (IllegalArgumentException | NullPointerException failure) {
            BackupException wrapped = new BackupException("worldbackup.error.path_escape",
                failure);
            primaryFailure = wrapped;
            throw wrapped;
        } catch (FileAlreadyExistsException failure) {
            BackupException wrapped = new BackupException("worldbackup.error.restore_swap",
                failure);
            primaryFailure = wrapped;
            throw wrapped;
        } catch (IOException failure) {
            BackupException wrapped = new BackupException("worldbackup.error.restore_swap",
                failure);
            primaryFailure = wrapped;
            throw wrapped;
        } finally {
            preparation.close();
            if (temporary != null && newName != null) {
                if (Files.exists(temporary, LinkOption.NOFOLLOW_LINKS)) {
                    LogManager.getLogger("World Backup").warn(
                        "New-world restore stopped before completing; staging content retained at {}",
                        temporary);
                }
            } else if (temporary != null && !preserveTemporary) {
                try (RestoreMetrics.Attempt cleanup = metrics.begin(RestoreMetrics.Phase.CLEANUP)) {
                    if (Files.exists(temporary, LinkOption.NOFOLLOW_LINKS)) {
                        if (temporaryIdentity == null) throw RestoredTreeVerifier.pathEscape(temporary);
                        RestoredTreeVerifier.requireSameDirectory(temporary, temporaryIdentity);
                        RestoredTreeVerifier.deleteTree(temporary);
                    }
                    cleanup.succeed();
                } catch (BackupException | IOException cleanupFailure) {
                    if (primaryFailure != null) {
                        primaryFailure.addSuppressed(cleanupFailure);
                    }
                }
            }
            repoLock.unlock();
        }
    }

    public void validateAvailability(Path repository, String worldId,
                                     String targetVersionId) throws BackupException {
        Objects.requireNonNull(repository, "repository");
        requireText(targetVersionId, "targetVersionId");
        try {
            String safeWorldId = PortablePaths.requireSafeBasename(worldId);
            Path repo = RestoredTreeVerifier.requireDirectory(repository);
            RestoredTreeVerifier.validateCatalogFile(repo);
            BackupCatalog catalog = catalogStore.load(repo);
            if (!safeWorldId.equals(catalog.getWorldId())) {
                throw new BackupException("worldbackup.error.catalog_mismatch");
            }
            List<BackupVersion> chain = RestoreChainPlanner.resolveChain(catalog, targetVersionId);
            if (chain.size() == 1 && chain.get(0).isCas()) {
                PackStore.PackIndex packIndex = PackStore.openIndex(repo, null);
                validateCasSource(repo, chain.get(0), packIndex, new HashSet<>(), null,
                    ArchiveStore.PayloadObserver.NONE);
            } else {
                validateArchives(repo, chain, ArchiveStore.PayloadObserver.NONE);
            }
        } catch (BackupException failure) {
            throw failure;
        } catch (IllegalArgumentException | NullPointerException failure) {
            throw new BackupException("worldbackup.error.path_escape", failure);
        }
    }

    public AvailabilityReport validateAvailabilityBatch(Path repository, String worldId,
                                                         BackupCatalog catalog)
            throws BackupException {
        return validateAvailabilityBatch(repository, worldId, catalog,
            new BackupCancellation(), ProgressSink.NONE);
    }

    public AvailabilityReport validateAvailabilityBatch(Path repository, String worldId,
                                                         BackupCatalog catalog,
                                                         BackupCancellation cancellation)
            throws BackupException {
        return validateAvailabilityBatch(repository, worldId, catalog, cancellation,
            ProgressSink.NONE);
    }

    public AvailabilityReport validateAvailabilityBatch(Path repository, String worldId,
            BackupCatalog catalog, BackupCancellation cancellation, ProgressSink progress)
            throws BackupException {
        return validateAvailabilityTargets(repository, worldId, catalog, cancellation, progress,
            result -> { }, false, new AvailabilitySession(), () -> null);
    }

    public AvailabilityReport validateAvailabilityProgressively(Path repository, String worldId,
            BackupCatalog catalog, BackupCancellation cancellation, ProgressSink progress,
            Consumer<AvailabilityResult> completed) throws BackupException {
        return validateAvailabilityProgressively(repository, worldId, catalog, cancellation,
            progress, completed, new AvailabilitySession(), () -> null);
    }

    public AvailabilityReport validateAvailabilityProgressively(Path repository, String worldId,
            BackupCatalog catalog, BackupCancellation cancellation, ProgressSink progress,
            Consumer<AvailabilityResult> completed, AvailabilitySession session,
            Supplier<String> preferredVersion) throws BackupException {
        return validateAvailabilityTargets(repository, worldId, catalog, cancellation, progress,
            completed, true, Objects.requireNonNull(session, "session"),
            preferredVersion == null ? () -> null : preferredVersion);
    }

    /** Worker-owned resumable cache for one authenticated catalog; not thread-safe. */
    public static final class AvailabilitySession {
        private final Map<String, RestoreChainPlanner.ArchiveInspection> inspections = new HashMap<>();
        private final Map<String, BackupException> archiveErrors = new HashMap<>();
        private final Map<String, AvailabilityResult> targetErrors = new HashMap<>();
        private final Map<String, List<BackupVersion>> chains = new HashMap<>();
        private final Set<String> checked = new HashSet<>();
        private final Set<String> validatedLinks = new HashSet<>();
        private final Set<String> verifiedCasBlobs = new HashSet<>();
        private final Set<String> referencedCasBlobs = new HashSet<>();
        private String firstFailedCasArchive;
        private PackStore.PackIndex casPackIndex;
        private int finishedArchiveCount;
        private Path repository;
        private BackupCatalog catalog;

        public boolean hasFailures() { return !targetErrors.isEmpty() || !archiveErrors.isEmpty(); }
        public Set<String> getReferencedCasBlobs() { return Collections.unmodifiableSet(referencedCasBlobs); }
        public String getFirstFailedCasArchive() { return firstFailedCasArchive; }

        private void releaseInspections() {
            finishedArchiveCount = inspections.size() + archiveErrors.size();
            inspections.clear();
            archiveErrors.clear();
            chains.clear();
            validatedLinks.clear();
            verifiedCasBlobs.clear();
            casPackIndex = null;
        }

        private void bind(Path requestedRepository, BackupCatalog requestedCatalog)
                throws BackupException {
            if (catalog == null) {
                repository = requestedRepository;
                catalog = requestedCatalog;
            } else if (catalog != requestedCatalog || !repository.equals(requestedRepository)) {
                throw new BackupException("worldbackup.error.catalog_mismatch");
            }
        }
    }

    private AvailabilityReport validateAvailabilityTargets(Path repository, String worldId,
            BackupCatalog catalog, BackupCancellation cancellation, ProgressSink progress,
            Consumer<AvailabilityResult> completed, boolean newestFirst,
            AvailabilitySession session, Supplier<String> preferredVersion) throws BackupException {
        progress = ProgressSink.safe(progress);
        Objects.requireNonNull(repository, "repository");
        Objects.requireNonNull(catalog, "catalog");
        Objects.requireNonNull(cancellation, "cancellation");
        Objects.requireNonNull(completed, "completed");
        try {
            checkCancellation(cancellation);
            String safeWorldId = PortablePaths.requireSafeBasename(worldId);
            Path repo = RestoredTreeVerifier.requireDirectory(repository);
            RestoredTreeVerifier.validateCatalogFile(repo);
            if (!safeWorldId.equals(catalog.getWorldId())) {
                throw new BackupException("worldbackup.error.catalog_mismatch");
            }
            session.bind(repo, catalog);
            Map<String, RestoreChainPlanner.ArchiveInspection> inspections = session.inspections;
            Map<String, BackupException> archiveErrors = session.archiveErrors;
            Map<String, AvailabilityResult> targetErrors = session.targetErrors;
            Map<String, BackupVersion> byId = RestoreChainPlanner.indexVersions(catalog);
            Map<String, List<BackupVersion>> chainCache = session.chains;
            List<BackupVersion> targets = new ArrayList<>();
            for (BackupVersion version : catalog.getVersions()) {
                checkCancellation(cancellation);
                if (version.isVisible()) targets.add(version);
            }
            if (newestFirst) {
                targets.sort(Comparator.comparingLong(BackupVersion::getCreatedAt).reversed()
                    .thenComparing(BackupVersion::getId));
            }
            ProgressStep checked = progress.begin(ProgressStage.CHECK_BACKUPS,
                ProgressUnit.BACKUPS, targets.size());
            Map<String, BackupVersion> pending = new LinkedHashMap<>();
            for (BackupVersion target : targets) {
                checkCancellation(cancellation);
                if (!session.checked.contains(target.getId())) pending.put(target.getId(), target);
            }
            if (!session.checked.isEmpty()) checked.advance(session.checked.size());
            while (!pending.isEmpty()) {
                checkCancellation(cancellation);
                BackupVersion target = pending.remove(preferredVersion.get());
                if (target == null) target = pending.remove(pending.keySet().iterator().next());
                AvailabilityResult result;
                try {
                    List<BackupVersion> chain = RestoreChainPlanner.resolveChainCached(
                        byId, target.getId(), chainCache);
                    if (chain.size() == 1 && chain.get(0).isCas()) {
                        BackupVersion casVersion = chain.get(0);
                        String recipeName = casVersion.getArchiveName();
                        if (archiveErrors.containsKey(recipeName)) {
                            throw archiveErrors.get(recipeName);
                        }
                        Lock readLock = RepositoryLocks.readLock(repo);
                        readLock.lock();
                        try {
                            if (session.casPackIndex == null) {
                                session.casPackIndex = PackStore.openIndex(repo, cancellation);
                            }
                            CasRecipeStore.CasRecipe verifiedRecipe = validateCasSource(
                                repo, casVersion, session.casPackIndex,
                                session.verifiedCasBlobs, cancellation,
                                ArchiveStore.PayloadObserver.NONE);
                            session.referencedCasBlobs.addAll(
                                CasRecipeStore.collectReferencedBlobs(verifiedRecipe));
                            session.inspections.putIfAbsent(recipeName, null);
                        } catch (BackupException failure) {
                            checkCancellation(cancellation);
                            if ("worldbackup.error.cancelled".equals(failure.getTranslationKey())) {
                                throw failure;
                            }
                            if (session.firstFailedCasArchive == null) {
                                session.firstFailedCasArchive = recipeName;
                            }
                            BackupException archiveFailure =
                                RestoredTreeVerifier.withArchiveName(failure, recipeName);
                            archiveErrors.put(recipeName, archiveFailure);
                            throw archiveFailure;
                        } finally {
                            readLock.unlock();
                        }
                        result = AvailabilityResult.success(target.getId());
                    } else {
                        for (int index = 0; index < chain.size(); index++) {
                            checkCancellation(cancellation);
                            BackupVersion version = chain.get(index);
                            String archiveName = version.getArchiveName();
                            if (archiveErrors.containsKey(archiveName)) {
                                throw archiveErrors.get(archiveName);
                            }
                            RestoreChainPlanner.ArchiveInspection inspection = inspections.get(archiveName);
                            if (inspection == null) {
                                Lock readLock = RepositoryLocks.readLock(repo);
                                readLock.lock();
                                try {
                                    Path archive = RestoredTreeVerifier.resolveArchive(repo, archiveName);
                                    ArchiveStore.ArchiveDescription description =
                                        availabilityReader.read(archive, cancellation);
                                    checkCancellation(cancellation);
                                    inspection = new RestoreChainPlanner.ArchiveInspection(
                                        description.getSnapshot(),
                                        new RestoreChainPlanner.ArchiveMetadata(
                                            new TreeSet<>(description.getIncluded()),
                                            new TreeSet<>(description.getDeleted())));
                                    checkCancellation(cancellation);
                                    inspections.put(archiveName, inspection);
                                } catch (BackupException failure) {
                                    checkCancellation(cancellation);
                                    if ("worldbackup.error.cancelled".equals(failure.getTranslationKey())) {
                                        throw failure;
                                    }
                                    BackupException archiveFailure =
                                        RestoredTreeVerifier.withArchiveName(failure, archiveName);
                                    archiveErrors.put(archiveName, archiveFailure);
                                    throw archiveFailure;
                                } finally {
                                    readLock.unlock();
                                }
                            }
                            if (session.validatedLinks.add(version.getId())) {
                                try {
                                    RestoreChainPlanner.validateArchiveInspection(
                                        chain, index, version, inspection);
                                } catch (BackupException failure) {
                                    session.validatedLinks.remove(version.getId());
                                    throw failure;
                                }
                            }
                        }
                        result = AvailabilityResult.success(target.getId());
                    }
                } catch (BackupException failure) {
                    checkCancellation(cancellation);
                    if ("worldbackup.error.cancelled".equals(failure.getTranslationKey())) {
                        throw failure;
                    }
                    if (target.isCas() && session.firstFailedCasArchive == null) {
                        session.firstFailedCasArchive = target.getArchiveName();
                    }
                    result = AvailabilityResult.failure(target.getId(), failure);
                }
                checked.advance(1);
                checkCancellation(cancellation);
                if (!result.isAvailable()) targetErrors.put(target.getId(), result);
                session.checked.add(target.getId());
                if (pending.isEmpty()) session.releaseInspections();
                completed.accept(result);
                checkCancellation(cancellation);
            }
            checkCancellation(cancellation);
            checked.complete();
            return new AvailabilityReport(targetErrors, session.finishedArchiveCount);
        } catch (BackupException failure) {
            throw failure;
        } catch (IllegalArgumentException | NullPointerException failure) {
            throw new BackupException("worldbackup.error.path_escape", failure);
        }
    }

    private List<ArchiveStore.ArchiveDescription> validateArchives(Path repository,
            List<BackupVersion> chain, ArchiveStore.PayloadObserver observer)
            throws BackupException {
        List<ArchiveStore.ArchiveDescription> descriptions = new ArrayList<>();
        for (int index = 0; index < chain.size(); index++) {
            BackupVersion version = chain.get(index);
            Path archive = RestoredTreeVerifier.resolveArchive(repository, version.getArchiveName());
            ArchiveStore.ArchiveDescription description;
            try {
                description = archiveStore.readDescription(archive, null, observer);
            } catch (BackupException failure) {
                throw RestoredTreeVerifier.withArchiveName(failure, version.getArchiveName());
            }
            RestoreChainPlanner.validateArchiveInspection(chain, index, version,
                new RestoreChainPlanner.ArchiveInspection(description.getSnapshot(),
                    new RestoreChainPlanner.ArchiveMetadata(
                        new TreeSet<>(description.getIncluded()),
                        new TreeSet<>(description.getDeleted()))));
            descriptions.add(description);
        }
        return descriptions;
    }

    private CasRecipeStore.CasRecipe validateCasSource(Path repository, BackupVersion version,
            PackStore.PackIndex packIndex, Set<String> verifiedBlobs,
            BackupCancellation cancellation, ArchiveStore.PayloadObserver observer)
            throws BackupException {
        ArchiveStore.PayloadObserver safeObserver = ArchiveStore.PayloadObserver.safe(observer);
        BackupCancellation effectiveCancel = cancellation != null ? cancellation : new BackupCancellation();
        CasRecipeStore.CasRecipe recipe;
        try {
            recipe = CasRecipeStore.readVerified(repository, version.getArchiveName(),
                version.getRecipeSha256(), effectiveCancel);
        } catch (BackupException failure) {
            throw RestoredTreeVerifier.withArchiveName(failure, version.getArchiveName());
        }
        safeObserver.archiveOpened();
        Map<String, FileFingerprint> expectedFiles = version.getManifest().getFiles();
        if (!recipe.entries.keySet().equals(expectedFiles.keySet())) {
            throw RestoredTreeVerifier.withArchiveName(
                new BackupException("worldbackup.error.archive_corrupt"), version.getArchiveName());
        }
        for (Map.Entry<String, FileFingerprint> file : expectedFiles.entrySet()) {
            CasRecipeStore.RecipeEntry entry = recipe.entries.get(file.getKey());
            FileFingerprint expected = file.getValue();
            if (entry == null || entry.size != expected.getSize()
                    || !entry.sha256.equals(expected.getSha256())) {
                throw RestoredTreeVerifier.withArchiveName(
                    new BackupException("worldbackup.error.archive_corrupt"), version.getArchiveName());
            }
        }
        try (PackStore.PackReadSession readSession = PackStore.openReadSession(repository)) {
            for (String blobSha : CasRecipeStore.collectReferencedBlobs(recipe)) {
                if (verifiedBlobs.contains(blobSha)) {
                    continue;
                }
                if (!packIndex.contains(blobSha)) {
                    throw RestoredTreeVerifier.withArchiveName(
                        new BackupException("worldbackup.error.archive_corrupt"),
                        version.getArchiveName());
                }
                byte[] verified = readSession.readBlobWithFailover(packIndex, blobSha,
                    effectiveCancel, BackgroundIoLimiter.unlimited());
                safeObserver.bytesRead(verified.length);
                safeObserver.fileRead();
                verifiedBlobs.add(blobSha);
            }
        }
        safeObserver.archiveValidated();
        return recipe;
    }

    private void reconstructCas(Path repository, Path temporary, BasicFileAttributes temporaryIdentity,
            CasRecipeStore.CasRecipe recipe, PackStore.PackIndex packIndex,
            ProgressSink progress, ArchiveStore.PayloadObserver observer)
            throws BackupException, IOException {
        ArchiveStore.PayloadObserver safeObserver = ArchiveStore.PayloadObserver.safe(observer);
        BackupCancellation cancellation = new BackupCancellation();
        ProgressStep rebuilt = progress.begin(ProgressStage.RESTORE_REBUILD, ProgressUnit.FILES,
            recipe.entries.size());
        try (PackStore.PackReadSession readSession = PackStore.openReadSession(repository)) {
            AnvilRegionCodec.BlobFetcher fetcher = sha -> {
                if (!packIndex.contains(sha)) {
                    throw new IOException("Missing CAS blob: " + sha);
                }
                try {
                    byte[] data = readSession.readBlobWithFailover(packIndex, sha, cancellation,
                        BackgroundIoLimiter.unlimited());
                    safeObserver.bytesRead(data.length);
                    return data;
                } catch (BackupException failure) {
                    throw new IOException("Failed reading CAS blob: " + sha, failure);
                }
            };
            for (Map.Entry<String, CasRecipeStore.RecipeEntry> pair : recipe.entries.entrySet()) {
                String relative = pair.getKey();
                if (RestoreChainPlanner.SESSION_LOCK.equals(relative)) {
                    rebuilt.advance(1);
                    continue;
                }
                RestoredTreeVerifier.requireSameDirectory(temporary, temporaryIdentity);
                Path target = temporary.resolve(relative).normalize();
                if (!target.startsWith(temporary)) {
                    throw RestoredTreeVerifier.pathEscape(target);
                }
                Path parent = target.getParent();
                if (parent != null && !Files.exists(parent, LinkOption.NOFOLLOW_LINKS)) {
                    Files.createDirectories(parent);
                }
                CasRecipeStore.RecipeEntry entry = pair.getValue();
                if (CasRecipeStore.TYPE_MCA_REGION.equals(entry.type)) {
                    AnvilRegionCodec.reconstruct(entry.region, fetcher, target, cancellation);
                    safeObserver.bytesWritten(entry.size);
                    safeObserver.fileWritten();
                } else if (CasRecipeStore.TYPE_FILE_BLOB.equals(entry.type)) {
                    byte[] data = fetcher.fetch(entry.sha256);
                    Files.write(target, data, java.nio.file.StandardOpenOption.CREATE_NEW,
                        java.nio.file.StandardOpenOption.WRITE);
                    safeObserver.bytesWritten(data.length);
                    safeObserver.fileWritten();
                } else if (CasRecipeStore.TYPE_BLOB_LIST.equals(entry.type)) {
                    try (java.io.OutputStream out = Files.newOutputStream(target,
                            java.nio.file.StandardOpenOption.CREATE_NEW,
                            java.nio.file.StandardOpenOption.WRITE)) {
                        for (CasRecipeStore.BlockRef block : entry.blocks) {
                            byte[] data = fetcher.fetch(block.sha256);
                            out.write(data);
                            safeObserver.bytesWritten(data.length);
                        }
                    }
                    safeObserver.fileWritten();
                } else {
                    throw new BackupException("worldbackup.error.archive_corrupt");
                }
                rebuilt.advance(1);
            }
        }
        Files.deleteIfExists(temporary.resolve(RestoreChainPlanner.SESSION_LOCK));
        rebuilt.complete();
        RestoredTreeVerifier.requireSameDirectory(temporary, temporaryIdentity);
    }

    private void reconstruct(Path repository, Path temporary, BasicFileAttributes temporaryIdentity,
                             List<BackupVersion> chain,
                             List<ArchiveStore.ArchiveDescription> descriptions,
                             List<Map<String, FileFingerprint>> selected,
                             ProgressSink progress, ArchiveStore.PayloadObserver observer)
            throws BackupException, IOException {
        ProgressStep rebuilt = progress.begin(ProgressStage.RESTORE_REBUILD, ProgressUnit.ARCHIVES,
            chain.size());
        for (int index = 0; index < chain.size(); index++) {
            RestoredTreeVerifier.requireSameDirectory(temporary, temporaryIdentity);
            BackupVersion version = chain.get(index);
            Path archive = RestoredTreeVerifier.resolveArchive(repository, version.getArchiveName());
            try {
                archiveStore.extractSelected(archive, temporary, descriptions.get(index),
                    selected.get(index), observer);
            } catch (BackupException failure) {
                throw RestoredTreeVerifier.withArchiveName(failure, version.getArchiveName());
            }
            RestoredTreeVerifier.requireSameDirectory(temporary, temporaryIdentity);
            Files.deleteIfExists(temporary.resolve(RestoreChainPlanner.SESSION_LOCK));
            rebuilt.advance(1);
        }
        rebuilt.complete();
        RestoredTreeVerifier.requireSameDirectory(temporary, temporaryIdentity);
    }

    private Path createTemporaryDirectory(Path temporaryRoot, String worldId)
            throws BackupException, IOException {
        for (int attempt = 0; attempt < 100; attempt++) {
            String restoreId = PortablePaths.requireSafeBasename(ids.nextId());
            Path candidate = temporaryRoot.resolve(worldId + "-" + restoreId).normalize();
            RestoredTreeVerifier.requireDirectChild(temporaryRoot, candidate, restoreId);
            try {
                Files.createDirectory(candidate);
                try {
                    RestoredTreeVerifier.requireSameDirectory(temporaryRoot);
                    RestoredTreeVerifier.requireSameDirectory(candidate);
                    return candidate;
                } catch (BackupException unsafe) {
                    RestoredTreeVerifier.deleteTree(candidate);
                    throw unsafe;
                }
            } catch (FileAlreadyExistsException collision) {
                // A new UUID normally makes this impossible; deterministic tests exercise it.
            }
        }
        throw new BackupException("worldbackup.error.restore_swap");
    }

    static void verifyRestoredTree(Path restored, SnapshotManifest expected)
            throws BackupException {
        RestoredTreeVerifier.verifyRestoredTree(restored, expected, ProgressSink.NONE,
            ProgressStage.RESTORE_VERIFY_TEMP, ArchiveStore.PayloadObserver.NONE);
    }

    static String lowercaseHex(byte[] value) {
        return ArchiveStore.lowercaseHex(value);
    }

    private static void checkCancellation(BackupCancellation cancellation) throws BackupException {
        try {
            cancellation.check();
        } catch (java.io.InterruptedIOException failure) {
            throw new BackupException("worldbackup.error.cancelled", failure);
        }
    }

    private static String requireText(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.trim().isEmpty()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value;
    }

    public static final class AvailabilityReport {
        private final Map<String, AvailabilityResult> failures;
        private final int validatedArchiveCount;

        private AvailabilityReport(Map<String, AvailabilityResult> failures,
                                   int validatedArchiveCount) {
            this.failures = Collections.unmodifiableMap(new HashMap<>(failures));
            this.validatedArchiveCount = validatedArchiveCount;
        }

        public String getErrorKey(String versionId) {
            AvailabilityResult result = failures.get(versionId);
            return result == null ? null : result.getErrorKey();
        }

        public Map<String, String> getErrorKeys() {
            Map<String, String> keys = new HashMap<>();
            failures.forEach((id, result) -> keys.put(id, result.getErrorKey()));
            return Collections.unmodifiableMap(keys);
        }

        public AvailabilityResult getFailure(String versionId) { return failures.get(versionId); }
        public int getValidatedArchiveCount() { return validatedArchiveCount; }
    }

    /** An explicit completed target check; unreported targets have no result yet. */
    public static final class AvailabilityResult {
        private final String versionId;
        private final BackupException failure;

        private AvailabilityResult(String versionId, BackupException failure) {
            this.versionId = requireText(versionId, "versionId");
            this.failure = failure;
        }

        public static AvailabilityResult success(String versionId) {
            return new AvailabilityResult(versionId, null);
        }

        public static AvailabilityResult failure(String versionId, String errorKey,
                                                 Object... arguments) {
            return failure(versionId, new BackupException(errorKey, arguments));
        }

        private static AvailabilityResult failure(String versionId, BackupException failure) {
            return new AvailabilityResult(versionId, Objects.requireNonNull(failure, "failure"));
        }

        public String getVersionId() { return versionId; }
        public boolean isAvailable() { return failure == null; }
        public String getErrorKey() { return failure == null ? null : failure.getTranslationKey(); }
        public Object[] getErrorArguments() {
            return failure == null ? new Object[0] : failure.getArguments();
        }
        public BackupException getFailure() { return failure; }
    }
}
