package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupCatalog;
import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.BackupMode;
import com.rlcmj.worldbackup.core.BackupVersion;
import com.rlcmj.worldbackup.core.DiskSpaceCheck;
import com.rlcmj.worldbackup.core.FileFingerprint;
import com.rlcmj.worldbackup.core.PortablePaths;
import com.rlcmj.worldbackup.core.SnapshotManifest;
import com.rlcmj.worldbackup.progress.ProgressSink;
import com.rlcmj.worldbackup.progress.ProgressStage;
import com.rlcmj.worldbackup.progress.ProgressStep;
import com.rlcmj.worldbackup.progress.ProgressUnit;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.CopyOption;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.locks.Lock;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.apache.logging.log4j.LogManager;

public final class BackupRestorer {
    private static final String SESSION_LOCK = "session.lock";
    private static final DateTimeFormatter SAFETY_TIMESTAMP = DateTimeFormatter
        .ofPattern("yyyyMMdd-HHmmss-SSS", Locale.ROOT).withZone(ZoneOffset.UTC);
    private static final int WINDOWS_REPARSE_POINT = 0x400;

    private enum MoveState { COMPLETED, NOT_MOVED, AMBIGUOUS }

    private static final class DirectoryIdentity {
        private final Object fileKey;
        private final FileTime creationTime;
        private final Map<String, FileFingerprint> files;
        private final Set<String> directories;

        private DirectoryIdentity(Object fileKey, FileTime creationTime,
                                  Map<String, FileFingerprint> files,
                                  Set<String> directories) {
            this.fileKey = fileKey;
            this.creationTime = creationTime;
            this.files = files;
            this.directories = directories;
        }
    }

    private static final class RecoveryCandidate {
        private final Path path;
        private final Path expectedParent;
        private final DirectoryIdentity originalIdentity;
        private final ProgressStage verificationStage;

        private RecoveryCandidate(Path path, Path expectedParent,
                                  DirectoryIdentity originalIdentity, ProgressStage verificationStage) {
            this.path = path;
            this.expectedParent = expectedParent;
            this.originalIdentity = originalIdentity;
            this.verificationStage = verificationStage;
        }

        private static RecoveryCandidate restored(Path path, ProgressStage stage) {
            return new RecoveryCandidate(path, path == null ? null : path.getParent(), null, stage);
        }

        private static RecoveryCandidate original(Path path, Path expectedParent,
                                                  DirectoryIdentity identity) {
            return new RecoveryCandidate(path, expectedParent, identity, ProgressStage.RESTORE_VERIFY_SAFETY);
        }
    }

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
    private final MoveOperations moves;
    private final Clock clock;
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
                   ArchiveDescriptionReader availabilityReader, RestoreMetrics.Factory metricsFactory) {
        this.archiveStore = Objects.requireNonNull(archiveStore, "archiveStore");
        this.catalogStore = Objects.requireNonNull(catalogStore, "catalogStore");
        this.moves = Objects.requireNonNull(moves, "moves");
        this.clock = Objects.requireNonNull(clock, "clock");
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
        return restoreWithMetrics(gameDir, savesDir, worldId, repository, targetVersionId, null, progress);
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
            Path game = requireDirectory(gameDir);
            Path saves = requireDirectory(savesDir);
            if (!saves.startsWith(game)) {
                throw pathEscape(savesDir);
            }
            Path repo = requireDirectory(repository);
            Path world = saves.resolve(safeWorldId).normalize();
            requireDirectChild(saves, world, worldId);
            validateWorldTarget(world);
            if (repo.startsWith(world) || world.startsWith(repo)) {
                throw pathEscape(repository);
            }
            Path destination = newName == null ? world : saves.resolve(newName);
            BasicFileAttributes savesIdentity = null;
            if (newName != null) {
                requireWindowsPublication(saves);
                savesIdentity = identity(saves);
                requireSameDirectory(saves, savesIdentity);
                requireDirectChild(saves, destination, newName);
                if (safeWorldId.equalsIgnoreCase(newName)) throw newWorldExists(newName);
                requireAvailableNewWorld(saves, destination, newName);
                if (repo.startsWith(destination) || destination.startsWith(repo)) {
                    throw pathEscape(repository);
                }
            }

            validateCatalogFile(repo);
            BackupCatalog catalog = catalogStore.load(repo);
            if (!safeWorldId.equals(catalog.getWorldId())) {
                throw new BackupException("worldbackup.error.catalog_mismatch");
            }
            List<BackupVersion> chain = resolveChain(catalog, targetVersionId);
            preparation.succeed();
            preparation.close();
            List<ArchiveStore.ArchiveDescription> descriptions;
            List<Map<String, FileFingerprint>> selected;
            try (RestoreMetrics.Attempt source = metrics.begin(RestoreMetrics.Phase.SOURCE_VALIDATE)) {
                descriptions = validateArchives(repo, chain, source.archiveObserver());
                selected = planSelectedPayloads(descriptions);
                source.succeed();
            }
            validation.complete();
            SnapshotManifest targetManifest = chain.get(chain.size() - 1).getManifest();
            BasicFileAttributes stagingRootIdentity = null;

            try (RestoreMetrics.Attempt rebuild = metrics.begin(RestoreMetrics.Phase.REBUILD)) {
                Path temporaryRoot;
                if (newName == null) {
                    temporaryRoot = createSafeDirectory(game, "worldbackup-tmp");
                } else {
                    requireSameDirectory(saves, savesIdentity);
                    temporaryRoot = saves.resolve(NewWorldName.STAGING_DIRECTORY);
                    if (repo.startsWith(temporaryRoot) || temporaryRoot.startsWith(repo)) {
                        throw pathEscape(temporaryRoot);
                    }
                    temporaryRoot = createSafeDirectory(saves, NewWorldName.STAGING_DIRECTORY);
                    stagingRootIdentity = identity(temporaryRoot);
                    requireUnlistedStagingRoot(temporaryRoot, stagingRootIdentity);
                    if (!Files.getFileStore(temporaryRoot).equals(Files.getFileStore(saves))) {
                        throw new BackupException("worldbackup.error.new_world_publish_unsupported");
                    }
                }
                DiskSpaceCheck.require("restore", temporaryRoot, restorePayloadBytes(targetManifest));
                temporary = newName == null ? createTemporaryDirectory(temporaryRoot, safeWorldId)
                    : Files.createTempDirectory(temporaryRoot, "restore-");
                temporaryIdentity = Files.readAttributes(temporary,
                    BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                reconstruct(repo, temporary, temporaryIdentity, chain, descriptions, selected, progress,
                    rebuild.archiveObserver());
                rebuild.succeed();
            }
            verifyMeasuredTree(temporary, targetManifest, progress, ProgressStage.RESTORE_VERIFY_TEMP, metrics);
            if (newName != null) {
                requireSameDirectory(temporary, temporaryIdentity);
                SnapshotManifest renamed = new SnapshotManifest(targetManifest);
                renamed.put(NewWorldLevelData.FILE, NewWorldLevelData.rename(temporary, newName));
                requireSameDirectory(temporary, temporaryIdentity);
                publishNewWorld(saves, savesIdentity, destination, newName, temporary, temporaryIdentity,
                    stagingRootIdentity, renamed, progress, metrics);
                temporary = null;
                return destination;
            }
            Path restored = swap(game, world, temporary, safeWorldId, targetManifest, progress, metrics);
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
                        "New-world restore stopped before completing; staging content retained at {}", temporary);
                }
            } else if (temporary != null && !preserveTemporary) {
                try (RestoreMetrics.Attempt cleanup = metrics.begin(RestoreMetrics.Phase.CLEANUP)) {
                    if (Files.exists(temporary, LinkOption.NOFOLLOW_LINKS)) {
                        if (temporaryIdentity == null) throw pathEscape(temporary);
                        requireSameDirectory(temporary, temporaryIdentity);
                        deleteTree(temporary);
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
            Path repo = requireDirectory(repository);
            validateCatalogFile(repo);
            BackupCatalog catalog = catalogStore.load(repo);
            if (!safeWorldId.equals(catalog.getWorldId())) {
                throw new BackupException("worldbackup.error.catalog_mismatch");
            }
            validateArchives(repo, resolveChain(catalog, targetVersionId));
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
            new com.rlcmj.worldbackup.core.BackupCancellation());
    }

    public AvailabilityReport validateAvailabilityBatch(Path repository, String worldId,
                                                         BackupCatalog catalog,
                                                         com.rlcmj.worldbackup.core.BackupCancellation cancellation)
            throws BackupException {
        return validateAvailabilityBatch(repository, worldId, catalog, cancellation, ProgressSink.NONE);
    }

    public AvailabilityReport validateAvailabilityBatch(Path repository, String worldId,
                                                         BackupCatalog catalog,
                                                         com.rlcmj.worldbackup.core.BackupCancellation cancellation,
                                                         ProgressSink progress)
            throws BackupException {
        return validateAvailabilityTargets(repository, worldId, catalog,
            cancellation, progress, result -> { }, false, new AvailabilitySession(), () -> null);
    }

    /** Emits checked visible targets in display order while sharing one batch of archive reads. */
    public AvailabilityReport validateAvailabilityProgressively(Path repository, String worldId,
            BackupCatalog catalog, BackupCancellation cancellation, ProgressSink progress,
            Consumer<AvailabilityResult> completed) throws BackupException {
        return validateAvailabilityTargets(repository, worldId, catalog,
            cancellation, progress, completed, true, new AvailabilitySession(), () -> null);
    }

    /** Session caches are worker-owned and can only be reused for an authenticated catalog. */
    public AvailabilityReport validateAvailabilityProgressively(Path repository, String worldId,
            BackupCatalog catalog, BackupCancellation cancellation, ProgressSink progress,
            Consumer<AvailabilityResult> completed, AvailabilitySession session,
            Supplier<String> preferredVersion) throws BackupException {
        return validateAvailabilityTargets(repository, worldId, catalog,
            cancellation, progress, completed, true, session, preferredVersion);
    }

    public static final class AvailabilitySession {
        private final Map<String, ArchiveInspection> inspections = new HashMap<>();
        private final Map<String, BackupException> archiveErrors = new HashMap<>();
        private final Map<String, AvailabilityResult> targetErrors = new HashMap<>();
        private final Map<String, List<BackupVersion>> chains = new HashMap<>();
        private final Set<String> checked = new HashSet<>();
        private final Set<String> validatedLinks = new HashSet<>();
        private int finishedArchiveCount;
        private Path repository;
        private BackupCatalog catalog;

        public boolean hasFailures() { return !targetErrors.isEmpty() || !archiveErrors.isEmpty(); }

        private void releaseInspections() {
            finishedArchiveCount = inspections.size() + archiveErrors.size();
            inspections.clear();
            archiveErrors.clear();
            chains.clear();
            validatedLinks.clear();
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
            Consumer<AvailabilityResult> completed, boolean newestFirst, AvailabilitySession session,
            Supplier<String> preferredVersion) throws BackupException {
        progress = ProgressSink.safe(progress);
        Objects.requireNonNull(repository, "repository");
        Objects.requireNonNull(catalog, "catalog");
        Objects.requireNonNull(cancellation, "cancellation");
        Objects.requireNonNull(completed, "completed");
        try {
            checkCancellation(cancellation);
            String safeWorldId = PortablePaths.requireSafeBasename(worldId);
            Path repo = requireDirectory(repository);
            validateCatalogFile(repo);
            if (!safeWorldId.equals(catalog.getWorldId())) {
                throw new BackupException("worldbackup.error.catalog_mismatch");
            }
            session.bind(repo, catalog);
            Map<String, ArchiveInspection> inspections = session.inspections;
            Map<String, BackupException> archiveErrors = session.archiveErrors;
            Map<String, AvailabilityResult> targetErrors = session.targetErrors;
            Map<String, BackupVersion> byId = indexVersions(catalog);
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
                    List<BackupVersion> chain = resolveChainCached(byId, target.getId(),
                        chainCache);
                    for (int index = 0; index < chain.size(); index++) {
                        checkCancellation(cancellation);
                        BackupVersion version = chain.get(index);
                        String archiveName = version.getArchiveName();
                        if (archiveErrors.containsKey(archiveName)) {
                            throw archiveErrors.get(archiveName);
                        }
                        ArchiveInspection inspection = inspections.get(archiveName);
                        if (inspection == null) {
                            Lock readLock = RepositoryLocks.readLock(repo);
                            readLock.lock();
                            try {
                                Path archive = resolveArchive(repo, archiveName);
                                ArchiveStore.ArchiveDescription description =
                                    availabilityReader.read(archive, cancellation);
                                checkCancellation(cancellation);
                                inspection = new ArchiveInspection(description.getSnapshot(),
                                    new ArchiveMetadata(new TreeSet<>(description.getIncluded()),
                                        new TreeSet<>(description.getDeleted())));
                                checkCancellation(cancellation);
                                inspections.put(archiveName, inspection);
                            } catch (BackupException failure) {
                                checkCancellation(cancellation);
                                if ("worldbackup.error.cancelled".equals(failure.getTranslationKey())) {
                                    throw failure;
                                }
                                BackupException archiveFailure = withArchiveName(failure, archiveName);
                                archiveErrors.put(archiveName, archiveFailure);
                                throw archiveFailure;
                            } finally {
                                readLock.unlock();
                            }
                        }
                        if (session.validatedLinks.add(version.getId())) {
                            try {
                                validateArchiveInspection(chain, index, version, inspection);
                            } catch (BackupException failure) {
                                session.validatedLinks.remove(version.getId());
                                throw failure;
                            }
                        }
                    }
                    result = AvailabilityResult.success(target.getId());
                } catch (BackupException failure) {
                    checkCancellation(cancellation);
                    if ("worldbackup.error.cancelled".equals(failure.getTranslationKey())) {
                        throw failure;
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

    private static void checkCancellation(
            com.rlcmj.worldbackup.core.BackupCancellation cancellation)
            throws BackupException {
        try {
            cancellation.check();
        } catch (java.io.InterruptedIOException failure) {
            throw new BackupException("worldbackup.error.cancelled", failure);
        }
    }

    private List<BackupVersion> resolveChain(BackupCatalog catalog, String targetId)
            throws BackupException {
        return resolveChainCached(indexVersions(catalog), targetId, new HashMap<>());
    }

    private static Map<String, BackupVersion> indexVersions(BackupCatalog catalog)
            throws BackupException {
        Map<String, BackupVersion> byId = new HashMap<>();
        for (BackupVersion version : catalog.getVersions()) {
            if (byId.put(version.getId(), version) != null) {
                throw chainError("Duplicate version ID: " + version.getId());
            }
        }
        return byId;
    }

    private static List<BackupVersion> resolveChainCached(
            Map<String, BackupVersion> byId, String targetId,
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
        if (current.getMode() == BackupMode.FULL
                || current.getMode() == BackupMode.OVERWRITE) {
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
            if (base.getMode() != BackupMode.FULL
                    || !base.getId().equals(current.getBaseId())) {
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

    private void validateArchives(Path repository, List<BackupVersion> chain)
            throws BackupException {
        validateArchives(repository, chain, ArchiveStore.PayloadObserver.NONE);
    }

    private List<ArchiveStore.ArchiveDescription> validateArchives(Path repository,
            List<BackupVersion> chain, ArchiveStore.PayloadObserver observer) throws BackupException {
        List<ArchiveStore.ArchiveDescription> descriptions = new ArrayList<>();
        for (int index = 0; index < chain.size(); index++) {
            BackupVersion version = chain.get(index);
            Path archive = resolveArchive(repository, version.getArchiveName());
            ArchiveStore.ArchiveDescription description;
            try {
                description = archiveStore.readDescription(archive, null, observer);
            } catch (BackupException failure) {
                throw withArchiveName(failure, version.getArchiveName());
            }
            validateArchiveInspection(chain, index, version, new ArchiveInspection(
                description.getSnapshot(), new ArchiveMetadata(
                    new TreeSet<>(description.getIncluded()),
                    new TreeSet<>(description.getDeleted()))));
            descriptions.add(description);
        }
        return descriptions;
    }

    private static void validateArchiveInspection(List<BackupVersion> chain, int index,
                                                   BackupVersion version,
                                                   ArchiveInspection inspection)
            throws BackupException {
            if (!inspection.manifest.equals(version.getManifest())) {
                throw chainError("Archive manifest differs from catalog: " + version.getId());
            }
            Set<String> expectedIncluded;
            Set<String> expectedDeleted;
            if (index == 0) {
                if (!version.getChangedPaths().isEmpty()
                        || !version.getDeletedPaths().isEmpty()) {
                    throw chainError("Independent backup has delta metadata: "
                        + version.getId());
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
                throw chainError("Archive delta metadata differs from catalog: "
                    + version.getId());
            }
    }

    private static final class ArchiveInspection {
        private final SnapshotManifest manifest;
        private final ArchiveMetadata metadata;
        private ArchiveInspection(SnapshotManifest manifest, ArchiveMetadata metadata) {
            this.manifest = manifest;
            this.metadata = metadata;
        }
    }

    public static final class AvailabilityReport {
        private final Map<String, AvailabilityResult> failures;
        private final int validatedArchiveCount;
        private AvailabilityReport(Map<String, AvailabilityResult> failures, int validatedArchiveCount) {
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

        public static AvailabilityResult failure(String versionId, String errorKey, Object... arguments) {
            return failure(versionId, new BackupException(errorKey, arguments));
        }

        private static AvailabilityResult failure(String versionId, BackupException failure) {
            return new AvailabilityResult(versionId, Objects.requireNonNull(failure, "failure"));
        }

        public String getVersionId() { return versionId; }
        public boolean isAvailable() { return failure == null; }
        public String getErrorKey() { return failure == null ? null : failure.getTranslationKey(); }
        public Object[] getErrorArguments() { return failure == null ? new Object[0] : failure.getArguments(); }
        public BackupException getFailure() { return failure; }
    }

    /** Called only after every source archive and every chain transition passed validation. */
    private static List<Map<String, FileFingerprint>> planSelectedPayloads(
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

    private void reconstruct(Path repository, Path temporary, BasicFileAttributes temporaryIdentity,
                             List<BackupVersion> chain,
                             List<ArchiveStore.ArchiveDescription> descriptions,
                             List<Map<String, FileFingerprint>> selected,
                             ProgressSink progress, ArchiveStore.PayloadObserver observer)
            throws BackupException, IOException {
        ProgressStep rebuilt = progress.begin(ProgressStage.RESTORE_REBUILD, ProgressUnit.ARCHIVES, chain.size());
        for (int index = 0; index < chain.size(); index++) {
            requireSameDirectory(temporary, temporaryIdentity);
            BackupVersion version = chain.get(index);
            Path archive = resolveArchive(repository, version.getArchiveName());
            try {
                archiveStore.extractSelected(archive, temporary, descriptions.get(index),
                    selected.get(index), observer);
            } catch (BackupException failure) {
                throw withArchiveName(failure, version.getArchiveName());
            }
            requireSameDirectory(temporary, temporaryIdentity);
            Files.deleteIfExists(temporary.resolve(SESSION_LOCK));
            rebuilt.advance(1);
        }
        rebuilt.complete();
        requireSameDirectory(temporary, temporaryIdentity);
    }

    static void verifyRestoredTree(Path restored, SnapshotManifest expected)
            throws BackupException {
        verifyRestoredTree(restored, expected, ProgressSink.NONE, ProgressStage.RESTORE_VERIFY_TEMP);
    }

    private static void verifyRestoredTree(Path restored, SnapshotManifest expected,
                                           ProgressSink progress, ProgressStage stage)
            throws BackupException {
        verifyRestoredTree(restored, expected, progress, stage, ArchiveStore.PayloadObserver.NONE);
    }

    private static void verifyMeasuredTree(Path restored, SnapshotManifest expected,
            ProgressSink progress, ProgressStage stage, RestoreMetrics metrics) throws BackupException {
        verifyMeasuredTree(restored, expected, progress, stage, metrics, ArchiveStore.PayloadObserver.NONE);
    }

    private static void verifyMeasuredTree(Path restored, SnapshotManifest expected,
            ProgressSink progress, ProgressStage stage, RestoreMetrics metrics,
            ArchiveStore.PayloadObserver enclosingObserver) throws BackupException {
        RestoreMetrics.Phase phase = stage == ProgressStage.RESTORE_VERIFY_FINAL
            ? RestoreMetrics.Phase.VERIFY_FINAL : RestoreMetrics.Phase.VERIFY_TEMP;
        try (RestoreMetrics.Attempt attempt = metrics.begin(phase)) {
            verifyRestoredTree(restored, expected, progress, stage,
                inclusiveTreeReads(attempt.treeObserver(), enclosingObserver));
            attempt.succeed();
        }
    }

    /** A single hash pass belongs to both its verification and enclosing discovery phase. */
    private static ArchiveStore.PayloadObserver inclusiveTreeReads(
            ArchiveStore.PayloadObserver verification, ArchiveStore.PayloadObserver enclosing) {
        ArchiveStore.PayloadObserver safeVerification = ArchiveStore.PayloadObserver.safe(verification);
        ArchiveStore.PayloadObserver safeEnclosing = ArchiveStore.PayloadObserver.safe(enclosing);
        if (safeEnclosing == ArchiveStore.PayloadObserver.NONE) return safeVerification;
        return new ArchiveStore.PayloadObserver() {
            @Override public void bytesRead(long bytes) {
                safeVerification.bytesRead(bytes);
                safeEnclosing.bytesRead(bytes);
            }
            @Override public void fileRead() {
                safeVerification.fileRead();
                safeEnclosing.fileRead();
            }
        };
    }

    private static void verifyRestoredTree(Path restored, SnapshotManifest expected,
            ProgressSink progress, ProgressStage stage, ArchiveStore.PayloadObserver observer)
            throws BackupException {
        ProgressStep verified = progress.begin(stage, ProgressUnit.BYTES, -1);
        Objects.requireNonNull(restored, "restored");
        Objects.requireNonNull(expected, "expected");
        Map<String, FileFingerprint> actual = new HashMap<>();
        Set<String> actualDirectories = new HashSet<>();
        try {
            final Path root = requireDirectory(restored);
            Files.walkFileTree(root, EnumSet.noneOf(java.nio.file.FileVisitOption.class),
                Integer.MAX_VALUE,
                strictVerificationVisitor(root, actual, actualDirectories, verified, observer));
        } catch (BackupException failure) {
            throw new BackupException("worldbackup.error.restore_verify", failure);
        } catch (IOException | RuntimeException failure) {
            throw new BackupException("worldbackup.error.restore_verify", failure);
        }
        Map<String, FileFingerprint> expectedFiles = new HashMap<>(expected.getFiles());
        expectedFiles.remove(SESSION_LOCK);
        if (!expectedFiles.keySet().equals(actual.keySet())
                || !expectedDirectories(expectedFiles.keySet()).equals(actualDirectories)) {
            throw new BackupException("worldbackup.error.restore_verify");
        }
        for (Map.Entry<String, FileFingerprint> entry : expectedFiles.entrySet()) {
            FileFingerprint observed = actual.get(entry.getKey());
            FileFingerprint wanted = entry.getValue();
            if (observed == null || observed.getSize() != wanted.getSize()
                    || !observed.getSha256().equals(wanted.getSha256())) {
                throw new BackupException("worldbackup.error.restore_verify",
                    entry.getKey());
            }
        }
        verified.complete();
    }

    private static Set<String> expectedDirectories(Set<String> files) {
        Set<String> directories = new HashSet<>();
        for (String file : files) {
            int separator = file.lastIndexOf('/');
            while (separator >= 0) {
                directories.add(file.substring(0, separator));
                separator = file.lastIndexOf('/', separator - 1);
            }
        }
        return directories;
    }

    private static java.nio.file.FileVisitor<Path> strictVerificationVisitor(
            Path root, Map<String, FileFingerprint> actual,
            Set<String> actualDirectories, ProgressStep progress, ArchiveStore.PayloadObserver observer) {
        final byte[] buffer = new byte[8192];
        final MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 is unavailable", unavailable);
        }
        return new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory,
                                                     BasicFileAttributes attributes)
                    throws IOException {
                requireStrictDirectory(root, directory);
                if (!directory.equals(root)) {
                    actualDirectories.add(PortablePaths.normalizeRelativePath(
                        root.relativize(directory).toString()));
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes)
                    throws IOException {
                String relative = PortablePaths.normalizeRelativePath(
                    root.relativize(file).toString());
                requireStrictRegularFile(root, file, attributes);
                if (SESSION_LOCK.equals(relative)) {
                    return FileVisitResult.CONTINUE;
                }
                actual.put(relative, fingerprintStrict(file, attributes, buffer, digest, progress, observer));
                observer.fileRead();
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException failure)
                    throws IOException {
                throw failure;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path directory, IOException failure)
                    throws IOException {
                if (failure != null) {
                    throw failure;
                }
                requireStrictDirectory(root, directory);
                return FileVisitResult.CONTINUE;
            }
        };
    }

    private static void requireStrictDirectory(Path root, Path directory) throws IOException {
        BasicFileAttributes current = Files.readAttributes(directory, BasicFileAttributes.class,
            LinkOption.NOFOLLOW_LINKS);
        Path absolute = directory.toAbsolutePath().normalize();
        if (!current.isDirectory() || current.isSymbolicLink() || current.isOther()
                || !absolute.equals(absolute.toRealPath()) || !absolute.startsWith(root)) {
            throw new IOException("Unsafe restored node: " + directory);
        }
    }

    private static void requireStrictRegularFile(Path root, Path file, BasicFileAttributes observed)
            throws IOException {
        Path absolute = file.toAbsolutePath().normalize();
        if (!observed.isRegularFile() || observed.isSymbolicLink() || observed.isOther()
                || !absolute.startsWith(root)) {
            throw new IOException("Unsafe restored node: " + file);
        }
    }

    private static boolean isWindowsReparsePoint(Path node) throws IOException {
        try {
            Object flags = Files.getAttribute(node, "dos:attributes",
                LinkOption.NOFOLLOW_LINKS);
            return flags instanceof Number
                && (((Number) flags).intValue() & WINDOWS_REPARSE_POINT) != 0;
        } catch (UnsupportedOperationException unsupported) {
            return false;
        }
    }

    private static FileFingerprint fingerprintStrict(Path file, BasicFileAttributes before,
                                                     byte[] buffer, MessageDigest digest,
                                                     ProgressStep progress, ArchiveStore.PayloadObserver observer)
            throws IOException {
        digest.reset();
        long size = 0L;
        try (InputStream raw = Files.newInputStream(file, StandardOpenOption.READ,
                LinkOption.NOFOLLOW_LINKS);
             InputStream input = new java.io.BufferedInputStream(raw, 65536)) {
            int count;
            while ((count = input.read(buffer)) != -1) {
                digest.update(buffer, 0, count);
                size += count;
                progress.advance(count);
                observer.bytesRead(count);
            }
        }
        BasicFileAttributes after = Files.readAttributes(file, BasicFileAttributes.class,
            LinkOption.NOFOLLOW_LINKS);
        if (!after.isRegularFile() || after.isSymbolicLink() || after.isOther()
                || !sameFileState(before, after) || size != before.size()) {
            throw new IOException("Restored file changed during verification: " + file);
        }
        return new FileFingerprint(size, after.lastModifiedTime().toMillis(),
            lowercaseHex(digest.digest()));
    }

    private static boolean sameFileState(BasicFileAttributes first,
                                         BasicFileAttributes second) {
        if (first.isRegularFile() != second.isRegularFile()
                || first.isDirectory() != second.isDirectory()
                || first.isSymbolicLink() != second.isSymbolicLink()
                || first.isOther() != second.isOther() || first.size() != second.size()
                || !first.lastModifiedTime().equals(second.lastModifiedTime())) {
            return false;
        }
        Object firstKey = first.fileKey();
        Object secondKey = second.fileKey();
        return firstKey == null || secondKey == null || firstKey.equals(secondKey);
    }

    static String lowercaseHex(byte[] value) {
        return ArchiveStore.lowercaseHex(value);
    }

    private static BackupException newWorldExists(String name) {
        return new BackupException("worldbackup.error.new_world_exists", name);
    }

    private static long restorePayloadBytes(SnapshotManifest manifest) {
        long bytes = 0L;
        for (Map.Entry<String, FileFingerprint> file : manifest.getFiles().entrySet()) {
            if (SESSION_LOCK.equals(file.getKey())) continue;
            long size = file.getValue().getSize();
            if (size > Long.MAX_VALUE - bytes) return Long.MAX_VALUE;
            bytes += size;
        }
        return bytes;
    }

    private static void requireAvailableNewWorld(Path saves, Path destination, String name)
            throws BackupException, IOException {
        if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) throw newWorldExists(name);
        rejectCaseAlias(saves, destination, name);
    }

    private static void rejectCaseAlias(Path saves, Path destination, String name)
            throws BackupException, IOException {
        try (DirectoryStream<Path> children = Files.newDirectoryStream(saves)) {
            for (Path child : children) {
                String fileName = child.getFileName().toString();
                if (!fileName.equals(destination.getFileName().toString())
                        && fileName.equalsIgnoreCase(name)) {
                    throw newWorldExists(name);
                }
            }
        }
    }

    private static void requireWindowsPublication(Path saves) throws BackupException {
        if (!"sun.nio.fs.WindowsFileSystemProvider".equals(
                saves.getFileSystem().provider().getClass().getName())) {
            throw new BackupException("worldbackup.error.new_world_publish_unsupported");
        }
    }

    private static void requireUnlistedStagingRoot(Path stagingRoot, BasicFileAttributes identity)
            throws BackupException, IOException {
        requireSameDirectory(stagingRoot, identity);
        if (Files.exists(stagingRoot.resolve(NewWorldLevelData.FILE), LinkOption.NOFOLLOW_LINKS)
                || Files.exists(stagingRoot.resolve(NewWorldLevelData.BACKUP_FILE), LinkOption.NOFOLLOW_LINKS)) {
            throw pathEscape(stagingRoot);
        }
    }

    private static void publishNewWorld(Path saves, BasicFileAttributes savesIdentity,
            Path destination, String name, Path temporary, BasicFileAttributes temporaryIdentity,
            BasicFileAttributes stagingRootIdentity, SnapshotManifest manifest,
            ProgressSink progress, RestoreMetrics metrics) throws BackupException, IOException {
        try (RestoreMetrics.Attempt promotion = metrics.begin(RestoreMetrics.Phase.PROMOTE)) {
            ProgressStep publishing = progress.begin(ProgressStage.RESTORE_PUBLISH_NEW, ProgressUnit.NONE, -1);
            requireSameDirectory(saves, savesIdentity);
            requireUnlistedStagingRoot(temporary.getParent(), stagingRootIdentity);
            requireSameDirectory(temporary, temporaryIdentity);
            requireAvailableNewWorld(saves, destination, name);
            verifyMeasuredTree(temporary, manifest, ProgressSink.NONE, ProgressStage.RESTORE_VERIFY_TEMP, metrics);
            requireSameDirectory(saves, savesIdentity);
            requireUnlistedStagingRoot(temporary.getParent(), stagingRootIdentity);
            requireAvailableNewWorld(saves, destination, name);
            if (!Files.getFileStore(temporary).equals(Files.getFileStore(saves))) {
                throw new BackupException("worldbackup.error.new_world_publish_unsupported");
            }
            requireSameDirectory(saves, savesIdentity);
            requireUnlistedStagingRoot(temporary.getParent(), stagingRootIdentity);
            requireSameDirectory(temporary, temporaryIdentity);
            // The Windows provider's default same-volume move calls MoveFileEx with flags 0.
            // ATOMIC_MOVE uses the replace-existing flag even when the caller did not ask for it.
            try {
                Files.move(temporary, destination);
            } catch (FileAlreadyExistsException collision) {
                throw newWorldExists(name);
            } catch (IOException failure) {
                if (Files.exists(temporary, LinkOption.NOFOLLOW_LINKS)
                        && Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
                    requireSameDirectory(temporary, temporaryIdentity);
                    throw newWorldExists(name);
                }
                throw failure;
            }
            promotion.succeed();
            publishing.complete();
        }
        try {
            requireSameDirectory(destination, temporaryIdentity);
            verifyMeasuredTree(destination, manifest, progress, ProgressStage.RESTORE_VERIFY_FINAL, metrics);
            requireSameDirectory(destination, temporaryIdentity);
            rejectCaseAlias(saves, destination, name);
        } catch (BackupException | IOException | RuntimeException failure) {
            // A published path may already have been opened or changed by another process.
            throw new BackupException("worldbackup.error.new_world_publish_verify", failure, destination.toString());
        }
    }

    private static BasicFileAttributes identity(Path node) throws IOException {
        return Files.readAttributes(node, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    }

    private static boolean sameIdentity(BasicFileAttributes expected, BasicFileAttributes observed) {
        return expected.fileKey() != null && observed.fileKey() != null
            ? expected.fileKey().equals(observed.fileKey())
            : expected.creationTime().equals(observed.creationTime());
    }

    private Path swap(Path game, Path world, Path temporary, String worldId,
                      SnapshotManifest targetManifest, ProgressSink progress, RestoreMetrics metrics)
            throws BackupException {
        Path safety = null;
        Path safetyRoot = null;
        DirectoryIdentity originalIdentity = null;
        boolean originalMoved = false;
        if (Files.exists(world, LinkOption.NOFOLLOW_LINKS)) {
            try (RestoreMetrics.Attempt protection = metrics.begin(RestoreMetrics.Phase.PROTECT_ORIGINAL)) {
                boolean safetyMoveCompleted = false;
                try {
                    safetyRoot = createSafeDirectory(game, "restore-safety");
                    safety = uniqueSafetyPath(safetyRoot, worldId);
                    originalIdentity = captureDirectoryIdentity(world, progress, protection.treeObserver());
                    ProgressStep protectionMove = progress.begin(ProgressStage.RESTORE_REPLACE, ProgressUnit.NONE, -1);
                    moveSameVolume(world, safety);
                    protectionMove.complete();
                    safetyMoveCompleted = true;
                    if (!isVerifiedOriginal(safety, safetyRoot, originalIdentity, progress,
                            protection.treeObserver())) {
                        throw new IOException("Moved safety copy failed original-world "
                            + "identity verification: " + safety);
                    }
                } catch (IOException | RuntimeException safetyFailure) {
                    if (!safetyMoveCompleted
                            && isVerifiedOriginal(world, world.getParent(), originalIdentity,
                                progress, protection.treeObserver())) {
                        throw new BackupException("worldbackup.error.restore_swap", safetyFailure);
                    }
                    throw recoveryFailure(safetyFailure, null, targetManifest, progress, metrics,
                        RecoveryCandidate.restored(temporary, ProgressStage.RESTORE_VERIFY_TEMP),
                        RecoveryCandidate.original(safety, safetyRoot, originalIdentity),
                        RecoveryCandidate.original(world, world.getParent(), originalIdentity));
                }
                originalMoved = true;
                protection.succeed();
            }
        }
        try {
            try (RestoreMetrics.Attempt promotion = metrics.begin(RestoreMetrics.Phase.PROMOTE)) {
                ProgressStep replacement = progress.begin(ProgressStage.RESTORE_REPLACE, ProgressUnit.NONE, -1);
                moveSameVolume(temporary, world);
                replacement.complete();
                promotion.succeed();
            }
            try (RestoreMetrics.Attempt verification = metrics.begin(RestoreMetrics.Phase.VERIFY_FINAL)) {
                verifyRestoredTree(world, targetManifest, progress, ProgressStage.RESTORE_VERIFY_FINAL,
                    verification.treeObserver());
                if (originalMoved
                        && !isVerifiedOriginal(safety, safetyRoot, originalIdentity, progress,
                            verification.treeObserver())) {
                    throw new IOException("Safety copy changed before restore completion: "
                        + safety);
                }
                verification.succeed();
            }
            return world;
        } catch (IOException | BackupException | RuntimeException promotionFailure) {
            if (!originalMoved) {
                if (observeMove(temporary, world) == MoveState.NOT_MOVED) {
                    throw new BackupException("worldbackup.error.restore_swap",
                        promotionFailure);
                }
                throw recoveryFailure(promotionFailure, null, targetManifest, progress, metrics,
                    RecoveryCandidate.restored(temporary, ProgressStage.RESTORE_VERIFY_TEMP),
                    RecoveryCandidate.restored(world, ProgressStage.RESTORE_VERIFY_FINAL));
            }
            try (RestoreMetrics.Attempt recovery = metrics.begin(RestoreMetrics.Phase.ROLLBACK)) {
                ProgressStep rollback = progress.begin(ProgressStage.RESTORE_ROLLBACK, ProgressUnit.NONE, -1);
                if (Files.exists(world, LinkOption.NOFOLLOW_LINKS)) {
                    if (Files.exists(temporary, LinkOption.NOFOLLOW_LINKS)) {
                        throw new IOException("Cannot preserve promoted world because both "
                            + world + " and " + temporary + " exist");
                    }
                    moveSameVolume(world, temporary);
                }
                moveSameVolume(safety, world);
                rollback.complete();
                if (!isVerifiedOriginal(world, world.getParent(), originalIdentity, progress,
                        recovery.treeObserver())) {
                    throw new IOException("Rolled-back world failed original-world "
                        + "identity verification: " + world);
                }
                recovery.succeed();
            } catch (IOException | RuntimeException rollbackFailure) {
                throw recoveryFailure(promotionFailure, rollbackFailure, targetManifest, progress, metrics,
                    RecoveryCandidate.restored(temporary, ProgressStage.RESTORE_VERIFY_TEMP),
                    RecoveryCandidate.original(safety, safetyRoot, originalIdentity),
                    RecoveryCandidate.original(world, world.getParent(), originalIdentity),
                    RecoveryCandidate.restored(world, ProgressStage.RESTORE_VERIFY_FINAL));
            }
            throw new BackupException("worldbackup.error.restore_swap", promotionFailure);
        }
    }

    private static BackupException recoveryFailure(Throwable primary, Throwable secondary,
                                                    SnapshotManifest targetManifest,
                                                    ProgressSink progress, RestoreMetrics metrics,
                                                    RecoveryCandidate... candidates) {
        Path recoveryPath;
        try (RestoreMetrics.Attempt recovery = metrics.begin(RestoreMetrics.Phase.RECOVERY_DISCOVERY)) {
            recoveryPath = firstVerifiedRecovery(targetManifest, progress, metrics,
                recovery.treeObserver(), candidates);
            if (recoveryPath != null) recovery.succeed();
        }
        String detail = recoveryPath == null
            ? "Restore rollback failed; no recovery path could be confirmed"
            : "Restore rollback failed; recovery remains at " + recoveryPath;
        IOException recovery = new IOException(detail, primary);
        if (secondary != null) {
            recovery.addSuppressed(secondary);
        }
        return recoveryPath == null
            ? new BackupException("worldbackup.error.restore_rollback", recovery)
            : new BackupException("worldbackup.error.restore_rollback", recovery,
                recoveryPath.toString());
    }

    private static Path firstVerifiedRecovery(SnapshotManifest targetManifest,
                                              ProgressSink progress, RestoreMetrics metrics,
                                              ArchiveStore.PayloadObserver observer,
                                              RecoveryCandidate... candidates) {
        for (RecoveryCandidate candidate : candidates) {
            try {
                if (candidate == null || candidate.path == null
                        || !Files.exists(candidate.path, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                Path absolute = candidate.path.toAbsolutePath().normalize();
                if (!hasTrustedParent(absolute, candidate.expectedParent)) {
                    continue;
                }
                if (candidate.originalIdentity == null) {
                    verifyMeasuredTree(absolute, targetManifest, progress, candidate.verificationStage,
                        metrics, observer);
                    return absolute;
                }
                if (isVerifiedOriginal(absolute, candidate.expectedParent,
                        candidate.originalIdentity, progress, observer)) {
                    return absolute;
                }
            } catch (BackupException | RuntimeException invalidRecovery) {
                // Untrusted recovery candidates fail closed; inspect the next candidate.
            }
        }
        return null;
    }

    private static boolean hasTrustedParent(Path candidate, Path expectedParent) {
        if (expectedParent == null) {
            return false;
        }
        try {
            Path parent = requireDirectory(expectedParent);
            return !isWindowsReparsePoint(parent) && candidate.getParent().equals(parent);
        } catch (BackupException | IOException invalidParent) {
            return false;
        }
    }

    private static boolean isVerifiedOriginal(Path candidate, Path expectedParent,
            DirectoryIdentity identity, ProgressSink progress, ArchiveStore.PayloadObserver observer) {
        try {
            return candidate != null && identity != null
                && Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)
                && hasTrustedParent(candidate.toAbsolutePath().normalize(), expectedParent)
                && matchesDirectoryIdentity(candidate, identity, progress, observer);
        } catch (RuntimeException invalidDirectory) {
            return false;
        }
    }

    private static DirectoryIdentity captureDirectoryIdentity(Path directory, ProgressSink progress,
                                                              ArchiveStore.PayloadObserver observer)
            throws BackupException, IOException {
        ProgressStep protectedCurrent = progress.begin(ProgressStage.RESTORE_PROTECT_CURRENT, ProgressUnit.BYTES, -1);
        Path verified = requireDirectory(directory);
        BasicFileAttributes attributes = Files.readAttributes(verified,
            BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (isWindowsReparsePoint(verified)) {
            throw pathEscape(directory);
        }
        Map<String, FileFingerprint> files = new HashMap<>();
        Set<String> directories = new HashSet<>();
        Files.walkFileTree(verified,
            EnumSet.noneOf(java.nio.file.FileVisitOption.class), Integer.MAX_VALUE,
            strictVerificationVisitor(verified, files, directories, protectedCurrent, observer));
        protectedCurrent.complete();
        return new DirectoryIdentity(attributes.fileKey(), attributes.creationTime(), files,
            directories);
    }

    private static boolean matchesDirectoryIdentity(Path directory,
            DirectoryIdentity expected, ProgressSink progress, ArchiveStore.PayloadObserver observer) {
        ProgressStep verifiedSafety = progress.begin(ProgressStage.RESTORE_VERIFY_SAFETY, ProgressUnit.BYTES, -1);
        try {
            Path verified = requireDirectory(directory);
            if (isWindowsReparsePoint(verified)) {
                return false;
            }
            BasicFileAttributes attributes = Files.readAttributes(verified,
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            Object observedKey = attributes.fileKey();
            boolean sameRoot = expected.fileKey != null && observedKey != null
                ? expected.fileKey.equals(observedKey)
                : expected.creationTime.equals(attributes.creationTime());
            if (!sameRoot) {
                return false;
            }
            Map<String, FileFingerprint> files = new HashMap<>();
            Set<String> directories = new HashSet<>();
            Files.walkFileTree(verified,
                EnumSet.noneOf(java.nio.file.FileVisitOption.class), Integer.MAX_VALUE,
                strictVerificationVisitor(verified, files, directories, verifiedSafety, observer));
            boolean matches = expected.directories.equals(directories)
                && sameFingerprints(expected.files, files);
            if (matches) verifiedSafety.complete();
            return matches;
        } catch (BackupException | IOException | RuntimeException invalidDirectory) {
            return false;
        }
    }

    private static boolean sameFingerprints(Map<String, FileFingerprint> expected,
                                            Map<String, FileFingerprint> actual) {
        if (!expected.keySet().equals(actual.keySet())) {
            return false;
        }
        for (Map.Entry<String, FileFingerprint> entry : expected.entrySet()) {
            FileFingerprint observed = actual.get(entry.getKey());
            FileFingerprint wanted = entry.getValue();
            if (observed == null || observed.getSize() != wanted.getSize()
                    || !observed.getSha256().equals(wanted.getSha256())) {
                return false;
            }
        }
        return true;
    }

    private Path uniqueSafetyPath(Path safetyRoot, String worldId) throws BackupException {
        long now = clock.currentTimeMillis();
        if (now < 0L) {
            throw new BackupException("worldbackup.error.restore_swap");
        }
        String prefix = worldId + "-" + SAFETY_TIMESTAMP.format(Instant.ofEpochMilli(now));
        for (int attempt = 0; attempt < 1000; attempt++) {
            String name = attempt == 0 ? prefix : prefix + "-" + attempt;
            Path candidate = safetyRoot.resolve(name).normalize();
            requireDirectChild(safetyRoot, candidate, name);
            if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
                return candidate;
            }
        }
        throw new BackupException("worldbackup.error.restore_swap");
    }

    private Path createTemporaryDirectory(Path temporaryRoot, String worldId)
            throws BackupException, IOException {
        for (int attempt = 0; attempt < 100; attempt++) {
            String restoreId = PortablePaths.requireSafeBasename(ids.nextId());
            Path candidate = temporaryRoot.resolve(worldId + "-" + restoreId).normalize();
            requireDirectChild(temporaryRoot, candidate, restoreId);
            try {
                Files.createDirectory(candidate);
                try {
                    requireSameDirectory(temporaryRoot);
                    requireSameDirectory(candidate);
                    return candidate;
                } catch (BackupException unsafe) {
                    deleteTree(candidate);
                    throw unsafe;
                }
            } catch (FileAlreadyExistsException collision) {
                // A new UUID normally makes this impossible; deterministic tests exercise it.
            }
        }
        throw new BackupException("worldbackup.error.restore_swap");
    }

    private void moveSameVolume(Path source, Path target) throws IOException {
        validateMovePaths(source, target);
        try {
            moves.move(source, target, StandardCopyOption.ATOMIC_MOVE);
            requireCompletedMove(source, target, null);
            return;
        } catch (IOException atomicFailure) {
            MoveState state = observeMove(source, target);
            if (state == MoveState.COMPLETED) {
                return;
            }
            if (!(atomicFailure instanceof AtomicMoveNotSupportedException)
                    || state == MoveState.AMBIGUOUS) {
                throw moveFailure(source, target, state, atomicFailure);
            }
        }

        validateMovePaths(source, target);
        try {
            moves.move(source, target);
            requireCompletedMove(source, target, null);
        } catch (IOException fallbackFailure) {
            MoveState state = observeMove(source, target);
            if (state == MoveState.COMPLETED) {
                return;
            }
            throw moveFailure(source, target, state, fallbackFailure);
        }
    }

    private static void requireCompletedMove(Path source, Path target, IOException cause)
            throws IOException {
        MoveState state = observeMove(source, target);
        if (state != MoveState.COMPLETED) {
            throw moveFailure(source, target, state, cause);
        }
    }

    private static MoveState observeMove(Path source, Path target) {
        boolean sourceExists = Files.exists(source, LinkOption.NOFOLLOW_LINKS);
        boolean targetExists = Files.exists(target, LinkOption.NOFOLLOW_LINKS);
        if (!sourceExists && targetExists) {
            return MoveState.COMPLETED;
        }
        if (sourceExists && !targetExists) {
            return MoveState.NOT_MOVED;
        }
        return MoveState.AMBIGUOUS;
    }

    private static IOException moveFailure(Path source, Path target, MoveState state,
                                           IOException cause) {
        return new IOException("Move ended in " + state + " state (source=" + source
            + ", target=" + target + ")", cause);
    }

    private static void validateMovePaths(Path source, Path target) throws IOException {
        try {
            requireDirectory(source.getParent());
            requireDirectory(target.getParent());
            requireDirectory(source);
        } catch (BackupException unsafe) {
            throw new IOException("Move path failed safety validation", unsafe);
        }
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new FileAlreadyExistsException(target.toString());
        }
    }

    private static Path resolveArchive(Path repository, String archiveName)
            throws BackupException {
        String safe = PortablePaths.requireSafeBasename(archiveName);
        Path archive = repository.resolve(safe).normalize();
        requireDirectChild(repository, archive, archiveName);
        try {
            BasicFileAttributes attributes = Files.readAttributes(archive,
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attributes.isRegularFile() || attributes.isSymbolicLink()
                    || Files.isSymbolicLink(archive)
                    || !archive.toRealPath().getParent().equals(repository)) {
                throw pathEscape(archiveName);
            }
            return archive;
        } catch (BackupException failure) {
            throw failure;
        } catch (NoSuchFileException failure) {
            throw new BackupException("worldbackup.error.archive_missing_named", failure, safe);
        } catch (IOException failure) {
            throw new BackupException("worldbackup.error.archive_corrupt", failure, safe);
        }
    }

    private static BackupException withArchiveName(BackupException failure, String archiveName) {
        if ("worldbackup.error.archive_corrupt".equals(failure.getTranslationKey())
                && failure.getArguments().length == 0) {
            String safe = PortablePaths.requireSafeBasename(archiveName);
            for (Throwable cause = failure.getCause(); cause != null; cause = cause.getCause()) {
                if (cause instanceof NoSuchFileException) {
                    return new BackupException("worldbackup.error.archive_missing_named", failure, safe);
                }
            }
            return new BackupException(failure.getTranslationKey(), failure, safe);
        }
        return failure;
    }

    private static void validateCatalogFile(Path repository) throws BackupException {
        Path index = repository.resolve("index.json").normalize();
        requireDirectChild(repository, index, "index.json");
        if (!Files.exists(index, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try {
            BasicFileAttributes attributes = Files.readAttributes(index,
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attributes.isRegularFile() || attributes.isSymbolicLink()
                    || Files.isSymbolicLink(index)
                    || !index.toRealPath().getParent().equals(repository)) {
                throw pathEscape(index);
            }
        } catch (BackupException failure) {
            throw failure;
        } catch (IOException failure) {
            throw pathEscape(index, failure);
        }
    }

    private static Path requireDirectory(Path requested) throws BackupException {
        try {
            Path absolute = requested.toAbsolutePath().normalize();
            BasicFileAttributes attributes = Files.readAttributes(absolute,
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            Path real = absolute.toRealPath();
            if (!attributes.isDirectory() || attributes.isSymbolicLink()
                    || Files.isSymbolicLink(absolute) || !absolute.equals(real)) {
                throw pathEscape(requested);
            }
            return real;
        } catch (BackupException failure) {
            throw failure;
        } catch (IOException failure) {
            throw pathEscape(requested, failure);
        }
    }

    private static void requireSameDirectory(Path requested) throws BackupException {
        Path verified = requireDirectory(requested);
        if (!verified.equals(requested.toAbsolutePath().normalize())) {
            throw pathEscape(requested);
        }
    }

    private static void requireSameDirectory(Path requested, BasicFileAttributes identity)
            throws BackupException, IOException {
        requireSameDirectory(requested);
        BasicFileAttributes current = Files.readAttributes(requested,
            BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!sameIdentity(identity, current) || isWindowsReparsePoint(requested)) throw pathEscape(requested);
    }

    private static Path createSafeDirectory(Path parent, String name)
            throws BackupException, IOException {
        String safe = PortablePaths.requireSafeBasename(name);
        Path directory = parent.resolve(safe).normalize();
        requireDirectChild(parent, directory, name);
        try {
            Files.createDirectory(directory);
        } catch (FileAlreadyExistsException exists) {
            // Validated below without following a reparse point.
        }
        BasicFileAttributes attributes = Files.readAttributes(directory,
            BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isDirectory() || attributes.isSymbolicLink()
                || Files.isSymbolicLink(directory)
                || !directory.toAbsolutePath().normalize().equals(directory.toRealPath())) {
            throw pathEscape(directory);
        }
        return directory;
    }

    private static void validateWorldTarget(Path world) throws BackupException {
        if (!Files.exists(world, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try {
            BasicFileAttributes attributes = Files.readAttributes(world,
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attributes.isDirectory() || attributes.isSymbolicLink()
                    || Files.isSymbolicLink(world)
                    || !world.toAbsolutePath().normalize().equals(world.toRealPath())) {
                throw pathEscape(world);
            }
        } catch (BackupException failure) {
            throw failure;
        } catch (IOException failure) {
            throw pathEscape(world, failure);
        }
    }

    private static void requireDirectChild(Path parent, Path child, Object argument)
            throws BackupException {
        if (!child.getParent().equals(parent)) {
            throw pathEscape(argument);
        }
    }

    private static BackupException pathEscape(Object argument) {
        return new BackupException("worldbackup.error.path_escape", argument);
    }

    private static BackupException pathEscape(Object argument, Throwable cause) {
        return new BackupException("worldbackup.error.path_escape", cause, argument);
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

    private static String requireText(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.trim().isEmpty()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value;
    }

    private static final class ArchiveMetadata {
        private final Set<String> included;
        private final Set<String> deleted;

        private ArchiveMetadata(Set<String> included, Set<String> deleted) {
            this.included = included;
            this.deleted = deleted;
        }
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Path absoluteRoot = root.toAbsolutePath().normalize();
        BasicFileAttributes rootAttributes = Files.readAttributes(absoluteRoot,
            BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (rootAttributes.isSymbolicLink() || Files.isSymbolicLink(absoluteRoot)
                || !absoluteRoot.equals(absoluteRoot.toRealPath())) {
            Files.deleteIfExists(absoluteRoot);
            return;
        }
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory,
                                                     BasicFileAttributes attributes)
                    throws IOException {
                Path absolute = directory.toAbsolutePath().normalize();
                if (!absolute.equals(absoluteRoot)) {
                    Path real = absolute.toRealPath();
                    if (attributes.isSymbolicLink() || Files.isSymbolicLink(absolute)
                            || !absolute.equals(real) || !real.startsWith(absoluteRoot)) {
                        Files.deleteIfExists(absolute);
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes)
                    throws IOException {
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path directory, IOException failure)
                    throws IOException {
                if (failure != null) {
                    throw failure;
                }
                Files.deleteIfExists(directory);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
