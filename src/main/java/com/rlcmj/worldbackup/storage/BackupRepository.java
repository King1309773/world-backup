package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.progress.ProgressSink;
import com.rlcmj.worldbackup.progress.ProgressStage;
import com.rlcmj.worldbackup.progress.ProgressStep;
import com.rlcmj.worldbackup.progress.ProgressUnit;

import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackgroundIoLimiter;
import com.rlcmj.worldbackup.core.BackupCatalog;
import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.BackupMetadataRequest;
import com.rlcmj.worldbackup.core.BackupMode;
import com.rlcmj.worldbackup.core.BackupQuotaWarning;
import com.rlcmj.worldbackup.core.BackupResult;
import com.rlcmj.worldbackup.core.DiskSpaceCheck;
import com.rlcmj.worldbackup.core.BackupTrigger;
import com.rlcmj.worldbackup.core.BackupVersion;
import com.rlcmj.worldbackup.core.FileFingerprint;
import com.rlcmj.worldbackup.core.PathExclusionMatcher;
import com.rlcmj.worldbackup.core.PortablePaths;
import com.rlcmj.worldbackup.core.RetentionPolicy;
import com.rlcmj.worldbackup.core.SnapshotManifest;
import com.rlcmj.worldbackup.core.CompressionProfile;
import com.rlcmj.worldbackup.config.ConfigSnapshot;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.Lock;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

public final class BackupRepository {
    private static final Logger LOGGER = LogManager.getLogger("World Backup");
    private static final long SPACE_RESERVE_BYTES = 64L * 1024L * 1024L;
    static final long DEFAULT_CAS_BUFFER_FLUSH_BYTES = 4L * 1024L * 1024L;
    private static final long MAX_MANAGED_TIMESTAMP_MILLIS = 253_402_300_799_999L;
    private static final Object BACKUP_LOCK = new Object();

    @FunctionalInterface
    public interface CatalogMutation<T> {
        T apply() throws BackupException;
    }

    /** Serializes manager changes with backup publication and archive cleanup. */
    public static <T> T mutateCatalog(CatalogMutation<T> mutation) throws BackupException {
        synchronized (BACKUP_LOCK) {
            return mutation.apply();
        }
    }

    /** Serializes manager changes with backup publication, restores, and list validation. */
    public static <T> T mutateCatalog(Path repository, CatalogMutation<T> mutation)
            throws BackupException {
        synchronized (BACKUP_LOCK) {
            Lock lock = RepositoryLocks.writeLock(repository);
            lock.lock();
            try {
                return mutation.apply();
            } finally {
                lock.unlock();
            }
        }
    }
    private static final DateTimeFormatter UTC_TIMESTAMP = DateTimeFormatter
        .ofPattern("yyyyMMdd-HHmmss-SSS", Locale.ROOT).withZone(ZoneOffset.UTC);
    private static final Pattern MANAGED_ARCHIVE_NAME = Pattern.compile(
        "[0-9]{8}-[0-9]{6}-[0-9]{3}-[0-9a-f]{8}-(full|delta|latest)\\.zip");

    private final ArchiveStore archiveStore;
    private final CatalogStore catalogStore;
    private final SnapshotScanner scanner;
    private final RetentionPlanner retentionPlanner;
    private final SpaceProbe spaceProbe;
    private final Clock clock;
    private final IdSource idSource;
    private final long casBufferFlushBytes;

    public SnapshotPlan preflight(Path world, Path repository, String worldId,
            String displayName, ConfigSnapshot config, BackupCancellation cancellation)
            throws BackupException {
        return preflight(world, repository, worldId, displayName, config, cancellation, ProgressSink.NONE);
    }

    public SnapshotPlan preflight(Path world, Path repository, String worldId,
            String displayName, ConfigSnapshot config, BackupCancellation cancellation,
            ProgressSink progress) throws BackupException {
        return preflight(world, repository, worldId, displayName, config, cancellation,
            progress, BackgroundIoLimiter.unlimited());
    }

    public SnapshotPlan preflight(Path world, Path repository, String worldId,
            String displayName, ConfigSnapshot config, BackupCancellation cancellation,
            ProgressSink progress, BackgroundIoLimiter backgroundIo) throws BackupException {
        return preflight(world, repository, worldId, displayName, config,
            BackupMetadataRequest.none(), cancellation, progress, backgroundIo);
    }

    public SnapshotPlan preflight(Path world, Path repository, String worldId,
            String displayName, ConfigSnapshot config, BackupMetadataRequest metadataRequest,
            BackupCancellation cancellation, ProgressSink progress,
            BackgroundIoLimiter backgroundIo) throws BackupException {
        ProgressStep step = ProgressSink.safe(progress).begin(ProgressStage.PREFLIGHT, ProgressUnit.NONE, -1);
        BackupMetadataRequest effectiveMetadata = metadataRequest == null
            ? BackupMetadataRequest.none() : metadataRequest;
        BackupMode effectiveMode = resolveEffectiveMode(config.getMode(), effectiveMetadata);
        boolean useCas = effectiveMode == BackupMode.INCREMENTAL && config.isChunkDeduplicationEnabled();
        boolean skipUnchanged = !effectiveMetadata.isPinned() && config.isSkipUnchangedBackups();
        SnapshotPlan plan = preflight(world, repository, worldId, displayName, effectiveMode,
            config.isIncrementalSnapshotEnabled(), config.getMaxVersions(),
            config.getIncrementsPerBase(), config.getCompressionProfile(), config,
            useCas, skipUnchanged, config.getRetentionPolicy(), effectiveMetadata,
            cancellation, backgroundIo);
        step.complete();
        return plan;
    }

    private static BackupMode resolveEffectiveMode(BackupMode configuredMode,
                                                   BackupMetadataRequest metadata) {
        Objects.requireNonNull(configuredMode, "mode");
        if (metadata != null && metadata.isPinned() && configuredMode == BackupMode.OVERWRITE) {
            return BackupMode.FULL;
        }
        return configuredMode;
    }

    public SnapshotPlan preflight(Path world, Path repository, String worldId,
            String displayName, BackupMode mode, boolean incrementalEnabled,
            int maxVersions, int incrementsPerBase, CompressionProfile profile,
            BackupCancellation cancellation) throws BackupException {
        return preflight(world, repository, worldId, displayName, mode, incrementalEnabled,
            maxVersions, incrementsPerBase, profile, cancellation, BackgroundIoLimiter.unlimited());
    }

    public SnapshotPlan preflight(Path world, Path repository, String worldId,
            String displayName, BackupMode mode, boolean incrementalEnabled,
            int maxVersions, int incrementsPerBase, CompressionProfile profile,
            BackupCancellation cancellation, BackgroundIoLimiter backgroundIo) throws BackupException {
        return preflight(world, repository, worldId, displayName, mode, incrementalEnabled,
            maxVersions, incrementsPerBase, profile, null, false, false,
            RetentionPolicy.recentOnly(Math.max(1, maxVersions)), BackupMetadataRequest.none(),
            cancellation, backgroundIo);
    }

    SnapshotPlan preflight(Path world, Path repository, String worldId,
            String displayName, BackupMode mode, boolean incrementalEnabled,
            int maxVersions, int incrementsPerBase, CompressionProfile profile,
            boolean useCas, boolean skipUnchanged, BackupCancellation cancellation,
            BackgroundIoLimiter backgroundIo) throws BackupException {
        return preflight(world, repository, worldId, displayName, mode, incrementalEnabled,
            maxVersions, incrementsPerBase, profile, null, useCas, skipUnchanged,
            RetentionPolicy.recentOnly(Math.max(1, maxVersions)), BackupMetadataRequest.none(),
            cancellation, backgroundIo);
    }

    private SnapshotPlan preflight(Path worldRoot, Path repoRoot, String worldId,
            String displayName, BackupMode mode, boolean incrementalEnabled,
            int maxVersions, int incrementsPerBase, CompressionProfile profile,
            ConfigSnapshot config, boolean useCas, boolean skipUnchanged,
            RetentionPolicy retentionPolicy, BackupMetadataRequest metadataRequest,
            BackupCancellation cancellation, BackgroundIoLimiter backgroundIo)
            throws BackupException {
        BackupMetadataRequest effectiveMetadata = metadataRequest == null
            ? BackupMetadataRequest.none() : metadataRequest;
        BackupMode effectiveMode = resolveEffectiveMode(mode, effectiveMetadata);
        validateArguments(worldRoot, repoRoot, worldId, displayName, effectiveMode,
            BackupTrigger.MANUAL, maxVersions, incrementsPerBase, 0L, cancellation);
        Objects.requireNonNull(profile, "profile");
        Objects.requireNonNull(backgroundIo, "backgroundIo");
        synchronized (BACKUP_LOCK) {
            Lock repoLock = RepositoryLocks.writeLock(repoRoot);
            repoLock.lock();
            try {
                return preflightLocked(worldRoot, repoRoot, worldId, displayName, effectiveMode,
                    incrementalEnabled, maxVersions, incrementsPerBase, profile, config,
                    useCas, skipUnchanged, retentionPolicy, effectiveMetadata,
                    cancellation, backgroundIo);
            } finally {
                repoLock.unlock();
            }
        }
    }

    private SnapshotPlan preflightLocked(Path worldRoot, Path repoRoot, String worldId,
            String displayName, BackupMode mode, boolean incrementalEnabled,
            int maxVersions, int incrementsPerBase, CompressionProfile profile,
            ConfigSnapshot config, boolean useCas, boolean skipUnchanged,
            RetentionPolicy retentionPolicy, BackupMetadataRequest metadataRequest,
            BackupCancellation cancellation, BackgroundIoLimiter backgroundIo)
            throws BackupException {
        {
            checkCancellation(cancellation);
            Path world = requireWorldRoot(worldRoot);
            Path repository = requireRepositoryRoot(repoRoot, world);
            try {
                Path index = repository.resolve("index.json");
                SnapshotDependency indexStamp = Files.exists(index, LinkOption.NOFOLLOW_LINKS)
                    ? SnapshotDependency.capture(index, cancellation) : null;
                BackupCatalog catalog = loadOrCreate(repository, worldId, displayName, cancellation);
                validateIdentity(catalog, worldId);
                SnapshotChain.requireUniqueIds(catalog);
                if (indexStamp != null) indexStamp.verify(index, cancellation);
                BackupVersion parent = null;
                List<BackupVersion> chain = Collections.emptyList();
                Map<String, SnapshotDependency> dependencies = new java.util.LinkedHashMap<>();
                BackupVersion latest = latest(catalog.getVersions());
                CasRecipeStore.CasRecipe parentCasRecipe = null;
                PackStore.PackIndex healthyPackIndex = null;
                if (useCas && mode == BackupMode.INCREMENTAL) {
                    healthyPackIndex = PackStore.openIndex(repository, cancellation);
                    if (latest != null && latest.isCas()) {
                        try {
                            CasRecipeStore.CasRecipe loaded = CasRecipeStore.readVerified(
                                repository, latest.getArchiveName(), latest.getRecipeSha256(),
                                cancellation);
                            boolean allPresent = true;
                            for (String blobSha : CasRecipeStore.collectReferencedBlobs(loaded)) {
                                if (!healthyPackIndex.contains(blobSha)) {
                                    allPresent = false;
                                    break;
                                }
                            }
                            if (allPresent) {
                                parent = latest;
                                parentCasRecipe = loaded;
                                chain = Collections.singletonList(latest);
                            }
                        } catch (BackupException failure) {
                            checkCancellation(cancellation);
                            if ("worldbackup.error.cancelled".equals(failure.getTranslationKey())) {
                                throw failure;
                            }
                            // Corrupt parent recipe or missing pack blob -> disable sparse reuse so backup self-heals.
                        }
                    }
                    checkCancellation(cancellation);
                    return new SnapshotPlan(world, repository, worldId, displayName, mode,
                        maxVersions, incrementsPerBase, profile, config, catalog, parent, chain,
                        dependencies, indexStamp, Files.readAttributes(repository,
                            BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).fileKey(),
                        Files.readAttributes(world, BasicFileAttributes.class,
                            LinkOption.NOFOLLOW_LINKS).fileKey(), incrementalEnabled && parent != null,
                        true, skipUnchanged, parentCasRecipe, healthyPackIndex,
                        retentionPolicy, metadataRequest);
                }
                if (mode == BackupMode.INCREMENTAL && latest != null
                        && latest.getMode() != BackupMode.OVERWRITE && !latest.isCas()) {
                    try {
                        List<BackupVersion> selected = SnapshotChain.resolve(catalog, latest);
                        if (selected.size() - 1 < incrementsPerBase) {
                            for (BackupVersion dependency : selected) {
                                dependencies.put(dependency.getArchiveName(), SnapshotDependency.capture(
                                    resolveArchive(repository, dependency.getArchiveName()), cancellation, backgroundIo));
                            }
                            SnapshotChain.validate(repository, selected, archiveStore, cancellation, backgroundIo);
                            for (Map.Entry<String, SnapshotDependency> dependency : dependencies.entrySet()) {
                                dependency.getValue().verify(resolveArchive(repository, dependency.getKey()),
                                    cancellation, backgroundIo);
                            }
                            chain = selected;
                            parent = latest;
                        }
                    } catch (BackupException failure) {
                        checkCancellation(cancellation);
                        if ("worldbackup.error.cancelled".equals(failure.getTranslationKey())) throw failure;
                        dependencies.clear();
                    } catch (InterruptedIOException cancelled) {
                        throw cancelled;
                    } catch (IOException | RuntimeException invalidParent) {
                        checkCancellation(cancellation);
                        dependencies.clear();
                    }
                }
                checkCancellation(cancellation);
                return new SnapshotPlan(world, repository, worldId, displayName, mode,
                    maxVersions, incrementsPerBase, profile, config, catalog, parent, chain,
                    dependencies, indexStamp, Files.readAttributes(repository,
                        BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).fileKey(),
                    Files.readAttributes(world, BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS).fileKey(), incrementalEnabled && parent != null,
                    false, skipUnchanged, null, null,
                    retentionPolicy, metadataRequest);
            } catch (InterruptedIOException failure) {
                throw new BackupException("worldbackup.error.cancelled", failure);
            } catch (IOException failure) {
                throw new BackupException("worldbackup.error.scan", failure);
            }
        }
    }

    public BackupResult createBackup(SnapshotInput input, SnapshotPlan plan,
            BackupTrigger trigger, long startedAtMillis, BackupCancellation cancellation)
            throws BackupException {
        return createBackup(input, plan, trigger, startedAtMillis, cancellation, ProgressSink.NONE);
    }

    public BackupResult createBackup(SnapshotInput input, SnapshotPlan plan,
            BackupTrigger trigger, long startedAtMillis, BackupCancellation cancellation,
            ProgressSink progress) throws BackupException {
        return createBackup(input, plan, trigger, startedAtMillis, cancellation, progress,
            BackgroundIoLimiter.unlimited());
    }

    public BackupResult createBackup(SnapshotInput input, SnapshotPlan plan,
            BackupTrigger trigger, long startedAtMillis, BackupCancellation cancellation,
            ProgressSink progress, BackgroundIoLimiter backgroundIo) throws BackupException {
        Objects.requireNonNull(backgroundIo, "backgroundIo");
        if (trigger == BackupTrigger.EXIT) backgroundIo = BackgroundIoLimiter.unlimited();
        progress = ProgressSink.safe(progress);
        Objects.requireNonNull(input, "input");
        Objects.requireNonNull(plan, "plan");
        if (input.getOrigin() != plan) {
            throw new BackupException("worldbackup.error.snapshot_plan",
                new IllegalStateException("Snapshot input belongs to another preflight plan"));
        }
        validateArguments(input.getRoot(), plan.repository, plan.worldId, plan.displayName,
            plan.mode, trigger, plan.maxVersions, plan.incrementsPerBase, startedAtMillis,
            cancellation);
        synchronized (BACKUP_LOCK) {
            Lock repoLock = RepositoryLocks.writeLock(plan.repository);
            repoLock.lock();
            try {
                return createPlannedBackupLocked(input, plan, trigger, startedAtMillis,
                    cancellation, progress, backgroundIo);
            } finally {
                repoLock.unlock();
            }
        }
    }

    private BackupResult createPlannedBackupLocked(SnapshotInput input, SnapshotPlan plan,
            BackupTrigger trigger, long startedAtMillis, BackupCancellation cancellation,
            ProgressSink progress, BackgroundIoLimiter backgroundIo) throws BackupException {
        {
            revalidatePlan(plan, cancellation, backgroundIo);
            Path staged = requireWorldRoot(input.getRoot());
            if (staged.startsWith(plan.sourceWorld) || plan.sourceWorld.startsWith(staged)
                    || staged.startsWith(plan.repository) || plan.repository.startsWith(staged)) {
                throw new BackupException("worldbackup.error.path_escape", staged);
            }
            SnapshotManifest inherited = input.getInherited();
            Set<String> union = new java.util.TreeSet<>(inherited.getFiles().keySet());
            for (String path : input.getStagedPaths()) {
                if (!union.add(path)) throw SnapshotChain.invalid("Overlapping snapshot coverage");
            }
            if (!union.equals(input.getObservedPaths())
                    || !plan.isSparse() && inherited.size() != 0) {
                throw SnapshotChain.invalid("Incomplete snapshot inventory");
            }
            SnapshotManifest previous = plan.getParentManifest();
            for (Map.Entry<String, FileFingerprint> entry : inherited.getFiles().entrySet()) {
                if (!entry.getValue().equals(previous.get(entry.getKey()))) {
                    throw SnapshotChain.invalid("Inherited fingerprint differs from selected parent");
                }
            }
            try {
                requirePayloadPaths(staged, input.getStagedPaths(), cancellation);
                // Always hash every detached candidate. An old fingerprint is never used here.
                SnapshotManifest candidates = scanner.scan(staged, null, plan.getPathExclusion(),
                    cancellation, progress, backgroundIo);
                requirePayloadPaths(staged, input.getStagedPaths(), cancellation);
                if (!candidates.getFiles().keySet().equals(input.getStagedPaths())) {
                    throw SnapshotChain.invalid("Payload differs from staged inventory");
                }
                SnapshotManifest merged = new SnapshotManifest(inherited);
                candidates.getFiles().forEach(merged::put);
                if (plan.useCas && plan.mode == BackupMode.INCREMENTAL) {
                    return publishCas(staged, plan.repository, plan.catalog, plan.displayName,
                        trigger, plan.retentionPolicy, startedAtMillis, cancellation,
                        plan.compressionProfile, merged, input.getInherited().getFiles().keySet(),
                        plan.parentCasRecipe, plan.healthyPackIndex, plan.skipUnchanged,
                        plan.metadataRequest, plan, progress, backgroundIo);
                }
                ParentState parent = plan.parent == null ? ParentState.none()
                    : new ParentState(plan.parent, previous, plan.chain.get(0).getId());
                Creation creation = planCreation(plan.mode, parent, merged);
                if (!input.getStagedPaths().containsAll(creation.includedPaths)) {
                    throw SnapshotChain.invalid("Archive payload is not detached");
                }
                if (!plan.metadataRequest.isPinned()
                        && shouldSkipLegacy(staged, plan.catalog, merged, trigger, plan.skipUnchanged, cancellation)) {
                    BackupVersion latestVis = latestVisible(plan.catalog.getVersions());
                    long duration = Math.max(0L, clock.currentTimeMillis() - startedAtMillis);
                    long origBytes = sumIncludedBytes(plan.repository, merged,
                        new ArrayList<>(merged.getFiles().keySet()));
                    return BackupResult.skipped(latestVis.getId(), duration, origBytes);
                }
                requireSpace(plan.repository, sumIncludedBytes(plan.repository, merged,
                    creation.includedPaths));
                return publish(staged, plan.repository, plan.catalog, plan.displayName,
                    trigger, plan.retentionPolicy, startedAtMillis, cancellation,
                    plan.compressionProfile, merged, creation, plan.metadataRequest, plan,
                    progress, backgroundIo);
            } catch (InterruptedIOException failure) {
                throw new BackupException("worldbackup.error.cancelled", failure);
            } catch (IOException failure) {
                throw new BackupException("worldbackup.error.scan", failure);
            }
        }
    }

    private void revalidatePlan(SnapshotPlan plan, BackupCancellation cancellation,
                                BackgroundIoLimiter backgroundIo)
            throws BackupException {
        checkCancellation(cancellation);
        try {
            verifyRepositoryDirectory(plan.repository, plan.repository);
            Object currentKey = Files.readAttributes(plan.repository, BasicFileAttributes.class,
                LinkOption.NOFOLLOW_LINKS).fileKey();
            if (!Objects.equals(plan.repositoryKey, currentKey)) {
                throw SnapshotChain.invalid("Repository identity changed after preflight");
            }
            Path index = plan.repository.resolve("index.json");
            if (plan.catalogIdentity == null) {
                if (Files.exists(index, LinkOption.NOFOLLOW_LINKS)) {
                    throw SnapshotChain.invalid("Catalog appeared after preflight");
                }
            } else {
                plan.catalogIdentity.verify(index, cancellation);
            }
            BackupCatalog current = loadOrCreate(plan.repository, plan.worldId, plan.displayName,
                cancellation);
            if (!plan.catalog.equals(current)) throw SnapshotChain.invalid("Catalog changed after preflight");
            for (Map.Entry<String, SnapshotDependency> dependency : plan.dependencies.entrySet()) {
                dependency.getValue().verify(resolveArchive(plan.repository, dependency.getKey()),
                    cancellation, backgroundIo);
            }
            // Every dependency was strictly inspected between matching content stamps in preflight.
            // Matching the same identity and SHA-256 here proves those validated bytes are unchanged.
        } catch (InterruptedIOException failure) {
            throw new BackupException("worldbackup.error.cancelled", failure);
        } catch (IOException failure) {
            throw new BackupException("worldbackup.error.restore_chain", failure);
        }
    }

    private static void requirePayloadPaths(Path root, Set<String> expected,
                                           BackupCancellation cancellation) throws IOException, BackupException {
        Set<String> actual = new java.util.TreeSet<>();
        Files.walkFileTree(root, new java.nio.file.SimpleFileVisitor<Path>() {
            @Override public java.nio.file.FileVisitResult preVisitDirectory(Path directory,
                    BasicFileAttributes attributes) throws IOException {
                cancellation.check();
                if (!attributes.isDirectory() || attributes.isOther()
                        || attributes.isSymbolicLink()
                        || RestoredTreeVerifier.isWindowsReparsePoint(directory)
                        || !directory.toAbsolutePath().normalize().equals(directory.toRealPath())) {
                    throw new IOException("Unsafe detached snapshot directory");
                }
                return java.nio.file.FileVisitResult.CONTINUE;
            }
            @Override public java.nio.file.FileVisitResult visitFile(Path file,
                    BasicFileAttributes attributes) throws IOException {
                cancellation.check();
                if (!attributes.isRegularFile() || attributes.isOther()
                        || attributes.isSymbolicLink()
                        || RestoredTreeVerifier.isWindowsReparsePoint(file)
                        || !file.toAbsolutePath().normalize().equals(file.toRealPath())) {
                    throw new IOException("Unsafe detached snapshot payload");
                }
                actual.add(SnapshotManifest.normalizePath(root.relativize(file).toString()));
                return java.nio.file.FileVisitResult.CONTINUE;
            }
        });
        if (!actual.equals(expected)) throw SnapshotChain.invalid("Detached payload inventory differs");
    }

    public BackupRepository() {
        SecureRandom random = new SecureRandom();
        this.archiveStore = new ArchiveStore();
        this.catalogStore = new CatalogStore();
        this.scanner = new SnapshotScanner();
        this.retentionPlanner = new RetentionPlanner();
        this.spaceProbe = path -> {
            FileStore store = Files.getFileStore(path);
            return store.getUsableSpace();
        };
        this.clock = System::currentTimeMillis;
        this.idSource = () -> String.format(Locale.ROOT, "%08x", random.nextInt());
        this.casBufferFlushBytes = DEFAULT_CAS_BUFFER_FLUSH_BYTES;
    }

    BackupRepository(ArchiveStore archiveStore, CatalogStore catalogStore,
                     SnapshotScanner scanner, RetentionPlanner retentionPlanner,
                     SpaceProbe spaceProbe, Clock clock, IdSource idSource) {
        this(archiveStore, catalogStore, scanner, retentionPlanner, spaceProbe, clock, idSource,
            DEFAULT_CAS_BUFFER_FLUSH_BYTES);
    }

    BackupRepository(ArchiveStore archiveStore, CatalogStore catalogStore,
                     SnapshotScanner scanner, RetentionPlanner retentionPlanner,
                     SpaceProbe spaceProbe, Clock clock, IdSource idSource,
                     long casBufferFlushBytes) {
        this.archiveStore = Objects.requireNonNull(archiveStore, "archiveStore");
        this.catalogStore = Objects.requireNonNull(catalogStore, "catalogStore");
        this.scanner = Objects.requireNonNull(scanner, "scanner");
        this.retentionPlanner = Objects.requireNonNull(retentionPlanner, "retentionPlanner");
        this.spaceProbe = Objects.requireNonNull(spaceProbe, "spaceProbe");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.idSource = Objects.requireNonNull(idSource, "idSource");
        this.casBufferFlushBytes = Math.max(1L, casBufferFlushBytes);
    }

    public synchronized BackupResult createBackup(Path worldRoot, Path repoRoot,
                                                   String worldId, String displayName,
                                                   BackupMode mode, BackupTrigger trigger,
                                                   int maxVisibleVersions,
                                                   int incrementsPerBase,
                                                   long startedAtMillis)
            throws BackupException {
        return createBackup(worldRoot, repoRoot, worldId, displayName, mode, trigger,
            maxVisibleVersions, incrementsPerBase, startedAtMillis,
            new BackupCancellation());
    }

    public synchronized BackupResult createBackup(Path worldRoot, Path repoRoot,
                                                   String worldId, String displayName,
                                                   BackupMode mode, BackupTrigger trigger,
                                                   int maxVisibleVersions,
                                                   int incrementsPerBase,
                                                   long startedAtMillis,
                                                   BackupCancellation cancellation)
            throws BackupException {
        return createBackup(worldRoot, repoRoot, worldId, displayName, mode, trigger,
            maxVisibleVersions, incrementsPerBase, startedAtMillis, cancellation,
            CompressionProfile.BALANCED);
    }

    public synchronized BackupResult createBackup(Path worldRoot, Path repoRoot,
                                                   String worldId, String displayName,
                                                   BackupMode mode, BackupTrigger trigger,
                                                   int maxVisibleVersions,
                                                   int incrementsPerBase,
                                                   long startedAtMillis,
                                                   BackupCancellation cancellation,
                                                   CompressionProfile profile)
            throws BackupException {
        return createBackup(worldRoot, repoRoot, worldId, displayName, mode, trigger,
            maxVisibleVersions, incrementsPerBase, startedAtMillis, cancellation, profile, ProgressSink.NONE);
    }

    public synchronized BackupResult createBackup(Path worldRoot, Path repoRoot,
            String worldId, String displayName, BackupMode mode, BackupTrigger trigger,
            int maxVisibleVersions, int incrementsPerBase, long startedAtMillis,
            BackupCancellation cancellation, CompressionProfile profile, ProgressSink progress)
            throws BackupException {
        return createBackup(worldRoot, repoRoot, worldId, displayName, mode, trigger,
            maxVisibleVersions, incrementsPerBase, startedAtMillis, cancellation, profile,
            progress, BackgroundIoLimiter.unlimited());
    }

    public synchronized BackupResult createBackup(Path worldRoot, Path repoRoot,
            String worldId, String displayName, BackupMode mode, BackupTrigger trigger,
            int maxVisibleVersions, int incrementsPerBase, long startedAtMillis,
            BackupCancellation cancellation, CompressionProfile profile, ProgressSink progress,
            BackgroundIoLimiter backgroundIo) throws BackupException {
        return createBackup(worldRoot, repoRoot, worldId, displayName, mode, trigger,
            maxVisibleVersions, incrementsPerBase, startedAtMillis, cancellation, profile,
            false, false, progress, backgroundIo);
    }

    public synchronized BackupResult createBackup(Path worldRoot, Path repoRoot,
            String worldId, String displayName, BackupMode mode, BackupTrigger trigger,
            int maxVisibleVersions, int incrementsPerBase, long startedAtMillis,
            BackupCancellation cancellation, CompressionProfile profile,
            boolean useCas, boolean skipUnchanged, ProgressSink progress,
            BackgroundIoLimiter backgroundIo) throws BackupException {
        if (maxVisibleVersions < 1) {
            throw new IllegalArgumentException("maxVisibleVersions must be at least 1");
        }
        return createBackup(worldRoot, repoRoot, worldId, displayName, mode, trigger,
            RetentionPolicy.recentOnly(maxVisibleVersions), incrementsPerBase, startedAtMillis,
            cancellation, profile, useCas, skipUnchanged, BackupMetadataRequest.none(),
            progress, backgroundIo);
    }

    public synchronized BackupResult createBackup(Path worldRoot, Path repoRoot,
            String worldId, String displayName, BackupMode mode, BackupTrigger trigger,
            RetentionPolicy retentionPolicy, int incrementsPerBase, long startedAtMillis,
            BackupCancellation cancellation, CompressionProfile profile,
            boolean useCas, boolean skipUnchanged, BackupMetadataRequest metadataRequest,
            ProgressSink progress, BackgroundIoLimiter backgroundIo) throws BackupException {
        return createBackup(worldRoot, repoRoot, worldId, displayName, mode, trigger,
            retentionPolicy, incrementsPerBase, startedAtMillis, cancellation, profile,
            useCas, skipUnchanged, metadataRequest, PathExclusionMatcher.NONE,
            progress, backgroundIo);
    }

    public synchronized BackupResult createBackup(Path worldRoot, Path repoRoot,
            String worldId, String displayName, BackupMode mode, BackupTrigger trigger,
            RetentionPolicy retentionPolicy, int incrementsPerBase, long startedAtMillis,
            BackupCancellation cancellation, CompressionProfile profile,
            boolean useCas, boolean skipUnchanged, BackupMetadataRequest metadataRequest,
            PathExclusionMatcher pathExclusion, ProgressSink progress,
            BackgroundIoLimiter backgroundIo) throws BackupException {
        Objects.requireNonNull(retentionPolicy, "retentionPolicy");
        Objects.requireNonNull(backgroundIo, "backgroundIo");
        BackupMetadataRequest effectiveMetadata = metadataRequest == null
            ? BackupMetadataRequest.none() : metadataRequest;
        PathExclusionMatcher effectiveExclusion = pathExclusion == null
            ? PathExclusionMatcher.NONE : pathExclusion;
        BackupMode effectiveMode = resolveEffectiveMode(Objects.requireNonNull(mode, "mode"),
            effectiveMetadata);
        if (trigger == BackupTrigger.EXIT) backgroundIo = BackgroundIoLimiter.unlimited();
        synchronized (BACKUP_LOCK) {
            Lock repoLock = RepositoryLocks.writeLock(repoRoot);
            repoLock.lock();
            try {
                return createBackupLocked(worldRoot, repoRoot, worldId, displayName, effectiveMode,
                    trigger, retentionPolicy, incrementsPerBase, startedAtMillis,
                    cancellation, Objects.requireNonNull(profile, "profile"),
                    useCas && effectiveMode == BackupMode.INCREMENTAL,
                    !effectiveMetadata.isPinned() && skipUnchanged,
                    effectiveMetadata, effectiveExclusion, ProgressSink.safe(progress), backgroundIo);
            } finally {
                repoLock.unlock();
            }
        }
    }

    private BackupResult createBackupLocked(Path worldRoot, Path repoRoot,
                                             String worldId, String displayName,
                                             BackupMode mode, BackupTrigger trigger,
                                             RetentionPolicy retentionPolicy,
                                             int incrementsPerBase,
                                             long startedAtMillis,
                                             BackupCancellation cancellation,
                                             CompressionProfile profile,
                                             boolean useCas, boolean skipUnchanged,
                                             BackupMetadataRequest metadataRequest,
                                             PathExclusionMatcher pathExclusion,
                                             ProgressSink progress,
                                             BackgroundIoLimiter backgroundIo)
            throws BackupException {
        validateArguments(worldRoot, repoRoot, worldId, displayName, mode, trigger,
            retentionPolicy.getMaxRecent(), incrementsPerBase, startedAtMillis, cancellation);

        Path world = requireWorldRoot(worldRoot);
        Path repository = requireRepositoryRoot(repoRoot, world);
        BackupCatalog current = loadOrCreate(repository, worldId, displayName);
        validateIdentity(current, worldId);
        SnapshotChain.requireUniqueIds(current);
        cleanupUnreferencedArchives(repository, current, Collections.emptyList());

        if (useCas && mode == BackupMode.INCREMENTAL) {
            PackStore.PackIndex packIndex = PackStore.openIndex(repository, cancellation);
            BackupVersion latest = latest(current.getVersions());
            SnapshotManifest previousManifest = (latest != null && latest.isCas())
                ? latest.getManifest() : null;
            SnapshotManifest snapshot;
            try {
                snapshot = scanner.scan(world, previousManifest, pathExclusion, cancellation, progress, backgroundIo);
            } catch (InterruptedIOException failure) {
                throw new BackupException("worldbackup.error.cancelled", failure);
            }
            return publishCas(world, repository, current, displayName, trigger, retentionPolicy,
                startedAtMillis, cancellation, profile, snapshot, Collections.emptySet(),
                null, packIndex, skipUnchanged, metadataRequest, null, progress, backgroundIo);
        }

        ParentState parent = mode == BackupMode.INCREMENTAL
            ? findParent(repository, current, incrementsPerBase, cancellation, backgroundIo) : ParentState.none();
        SnapshotManifest snapshot;
        try {
            snapshot = scanner.scan(world, parent.manifest, pathExclusion, cancellation, progress, backgroundIo);
        } catch (InterruptedIOException failure) {
            throw new BackupException("worldbackup.error.cancelled", failure);
        }

        if (!metadataRequest.isPinned()
                && shouldSkipLegacy(world, current, snapshot, trigger, skipUnchanged, cancellation)) {
            BackupVersion latestVis = latestVisible(current.getVersions());
            long duration = Math.max(0L, clock.currentTimeMillis() - startedAtMillis);
            long origBytes = sumIncludedBytes(repository, snapshot,
                new ArrayList<>(snapshot.getFiles().keySet()));
            return BackupResult.skipped(latestVis.getId(), duration, origBytes);
        }

        Creation creation = planCreation(mode, parent, snapshot);
        long includedBytes = sumIncludedBytes(repository, snapshot, creation.includedPaths);
        requireSpace(repository, includedBytes);

        return publish(world, repository, current, displayName, trigger, retentionPolicy,
            startedAtMillis, cancellation, profile, snapshot, creation, metadataRequest,
            null, progress, backgroundIo);
    }

    private BackupResult publishCas(Path world, Path repository, BackupCatalog current,
            String displayName, BackupTrigger trigger, RetentionPolicy retentionPolicy,
            long startedAtMillis, BackupCancellation cancellation, CompressionProfile profile,
            SnapshotManifest snapshot, Set<String> inheritedPaths,
            CasRecipeStore.CasRecipe parentRecipe, PackStore.PackIndex existingIndex,
            boolean skipUnchanged, BackupMetadataRequest metadataRequest, SnapshotPlan plan,
            ProgressSink progress, BackgroundIoLimiter backgroundIo) throws BackupException {
        try {
            long originalBytes = sumIncludedBytes(repository, snapshot,
                new ArrayList<>(snapshot.getFiles().keySet()));
            long nonInheritedBytes = 0L;
            for (Map.Entry<String, FileFingerprint> item : snapshot.getFiles().entrySet()) {
                if (!inheritedPaths.contains(item.getKey())) {
                    long sz = item.getValue().getSize();
                    nonInheritedBytes = Long.MAX_VALUE - nonInheritedBytes < sz
                        ? Long.MAX_VALUE : nonInheritedBytes + sz;
                }
            }
            Map<String, CasRecipeStore.RecipeEntry> entries = new java.util.TreeMap<>();
            Map<String, String> semanticDigests = new java.util.TreeMap<>();

            PackStore.PackIndex index = existingIndex != null
                ? existingIndex : PackStore.openIndex(repository, cancellation);

            ProgressStep writing = progress.begin(ProgressStage.ARCHIVE_WRITE,
                ProgressUnit.BYTES, Math.max(0L, nonInheritedBytes));
            long newPackBytes;
            List<Path> committedPacks;
            String semanticHash;
            try (CasBlobSpooler spooler = new CasBlobSpooler(repository, index, profile,
                    cancellation, backgroundIo, casBufferFlushBytes)) {
                for (Map.Entry<String, FileFingerprint> item : snapshot.getFiles().entrySet()) {
                    checkCancellation(cancellation);
                    String path = item.getKey();
                    FileFingerprint fp = item.getValue();
                    if (inheritedPaths.contains(path) && parentRecipe != null) {
                        CasRecipeStore.RecipeEntry reused = parentRecipe.entries.get(path);
                        if (reused == null || reused.size != fp.getSize()
                                || !reused.sha256.equals(fp.getSha256())) {
                            throw SnapshotChain.invalid("Inherited CAS recipe entry missing for " + path);
                        }
                        entries.put(path, reused);
                        if (!ChangeDetector.isIgnoredPath(path) && reused.semanticDigest != null) {
                            semanticDigests.put(path, reused.semanticDigest);
                        }
                        continue;
                    }

                    Path file = world.resolve(path);
                    if (AnvilRegionCodec.isCandidatePath(path)) {
                        AnvilRegionCodec.SplitSummary split = AnvilRegionCodec.splitStreaming(
                            file, cancellation, (sha, bytes, kind, compressible) -> {
                                spooler.acceptFromIo(sha, bytes, kind, compressible);
                                writing.advance(bytes.length);
                            });
                        if (split != null) {
                            CasRecipeStore.RecipeEntry recipeEntry = CasRecipeStore.RecipeEntry.mcaRegion(
                                fp.getSize(), fp.getSha256(), split.chunkContentHash, split.recipe);
                            entries.put(path, recipeEntry);
                            semanticDigests.put(path, split.chunkContentHash);
                            continue;
                        }
                    }

                    String fileSemantic = ChangeDetector.isIgnoredPath(path) ? null
                        : ChangeDetector.fileSemanticDigest(path, file, fp.getSha256(), null, cancellation);
                    if (fileSemantic != null) {
                        semanticDigests.put(path, fileSemantic);
                    }

                    if (fp.getSize() > PackStore.LARGE_FILE_THRESHOLD) {
                        List<CasRecipeStore.BlockRef> blocks = new ArrayList<>();
                        try (java.io.InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                            byte[] buf = new byte[PackStore.LARGE_FILE_BLOCK_SIZE];
                            long remaining = fp.getSize();
                            boolean firstBlock = true;
                            boolean compressible = true;
                            while (remaining > 0L) {
                                checkCancellation(cancellation);
                                int want = (int) Math.min(buf.length, remaining);
                                int filled = 0;
                                while (filled < want) {
                                    int n = in.read(buf, filled, want - filled);
                                    if (n < 0) throw new IOException("Unexpected EOF: " + path);
                                    filled += n;
                                }
                                byte[] blockBytes = filled == buf.length ? buf.clone()
                                    : java.util.Arrays.copyOf(buf, filled);
                                if (firstBlock) {
                                    compressible = PackStore.shouldCompress(path, blockBytes);
                                    firstBlock = false;
                                }
                                String blockSha = PackStore.sha256Hex(blockBytes);
                                blocks.add(new CasRecipeStore.BlockRef(filled, blockSha));
                                spooler.accept(blockSha, blockBytes, PackStore.KIND_FILE, compressible);
                                writing.advance(filled);
                                remaining -= filled;
                            }
                        }
                        entries.put(path, CasRecipeStore.RecipeEntry.blobList(
                            fp.getSize(), fp.getSha256(), fileSemantic, blocks));
                    } else {
                        byte[] raw = Files.readAllBytes(file);
                        if (raw.length != fp.getSize()) {
                            throw new IOException("File size changed while packing: " + path);
                        }
                        boolean compressible = PackStore.shouldCompress(path, raw);
                        spooler.accept(fp.getSha256(), raw, PackStore.KIND_FILE, compressible);
                        writing.advance(raw.length);
                        entries.put(path, CasRecipeStore.RecipeEntry.fileBlob(
                            fp.getSize(), fp.getSha256(), fileSemantic));
                    }
                }

                semanticHash = ChangeDetector.combineManifestHash(snapshot, semanticDigests);
                BackupVersion latestVis = latestVisible(current.getVersions());
                if (!metadataRequest.isPinned() && trigger != BackupTrigger.MANUAL
                        && skipUnchanged && latestVis != null
                        && semanticHash != null && semanticHash.equals(latestVis.getSemanticHash())) {
                    // Spooler closes without commit(), rolling back any spilled temp/intermediate packs.
                    writing.complete();
                    long duration = Math.max(0L, clock.currentTimeMillis() - startedAtMillis);
                    return BackupResult.skipped(latestVis.getId(), duration, originalBytes);
                }

                committedPacks = spooler.commit();
                newPackBytes = spooler.getTotalWrittenBytes();
            } catch (WrappedBackupIoException wrapped) {
                throw wrapped.backupException;
            }
            writing.complete();

            long createdAt = nextCreatedAt(current, clock.currentTimeMillis());
            String id = uniqueCasId(current, createdAt, repository);
            String archiveName = id + CasRecipeStore.RECIPE_EXT;

            CasRecipeStore.CasRecipe recipe = new CasRecipeStore.CasRecipe(
                current.getWorldId(), id, entries);
            CasRecipeStore.WrittenRecipe writtenRecipe = null;
            boolean catalogSaved = false;
            try {
                writtenRecipe = CasRecipeStore.write(repository, archiveName, recipe, cancellation);
                ProgressStep publication = progress.begin(ProgressStage.PUBLISH, ProgressUnit.NONE, -1);
                checkCancellation(cancellation);
                long duration = Math.max(0L, clock.currentTimeMillis() - startedAtMillis);
                long archiveBytes = newPackBytes + writtenRecipe.bytes;
                BackupVersion created = BackupVersion.cas(id, createdAt, trigger, archiveName,
                    originalBytes, archiveBytes, duration, snapshot,
                    writtenRecipe.sha256, semanticHash);
                if (!metadataRequest.isNone()) {
                    created = created.withMetadata(metadataRequest.getLabel(), metadataRequest.isPinned());
                }

                BackupCatalog candidate = appendCandidateWithFormat(current, displayName, created,
                    BackupCatalog.CAS_FORMAT_VERSION);
                RetentionPlanner.Plan retention = retentionPlanner.plan(candidate, retentionPolicy);
                if (plan == null) {
                    catalogStore.save(repository, retention.getCatalog(), cancellation);
                } else {
                    catalogStore.save(repository, retention.getCatalog(), cancellation,
                        () -> revalidatePlan(plan, cancellation, BackgroundIoLimiter.unlimited()));
                }
                catalogSaved = true;
                cleanupUnreferencedArchives(repository, retention.getCatalog(),
                    retention.getArchiveNamesToDelete());
                BackupQuotaWarning quotaWarning = enforceQuota(repository, retention.getCatalog(),
                    id, trigger, retentionPolicy, cancellation, backgroundIo);
                publication.complete();
                return BackupResult.success(id, duration, originalBytes, archiveBytes)
                    .withMetadataAndQuota(created.getLabel(), created.isPinned(), quotaWarning);
            } catch (BackupException | RuntimeException failure) {
                if (!catalogSaved) {
                    if (writtenRecipe != null) {
                        try { Files.deleteIfExists(writtenRecipe.path); } catch (IOException ignored) { }
                    }
                    for (Path pack : committedPacks) {
                        try { Files.deleteIfExists(pack); } catch (IOException ignored) { }
                    }
                }
                if (failure instanceof BackupException) throw (BackupException) failure;
                throw new BackupException("worldbackup.error.archive_write", failure);
            }
        } catch (BackupException failure) {
            throw failure;
        } catch (InterruptedIOException interrupted) {
            throw new BackupException("worldbackup.error.cancelled", interrupted);
        } catch (IOException | RuntimeException failure) {
            throw new BackupException("worldbackup.error.archive_write", failure);
        }
    }

    private static final class WrappedBackupIoException extends IOException {
        final BackupException backupException;

        WrappedBackupIoException(BackupException backupException) {
            super(backupException);
            this.backupException = backupException;
        }
    }

    /**
     * Bounded-memory CAS blob spooler: keeps small backups (below {@code flushThresholdBytes}) in
     * RAM so unchanged-skip ticks touch zero packfiles, then spills directly into a streaming
     * {@link PackStore.PackWriteSession} so multi-GiB worlds pack in O(1) heap. Closing without
     * {@link #commit()} rolls back and deletes every temp and rolled-over packfile cleanly.
     */
    private final class CasBlobSpooler implements AutoCloseable {
        private final Path repository;
        private final PackStore.PackIndex index;
        private final CompressionProfile profile;
        private final BackupCancellation cancellation;
        private final BackgroundIoLimiter backgroundIo;
        private final long flushThresholdBytes;
        private final Set<String> seenHashes = new HashSet<>();
        private final List<PendingBlob> buffered = new ArrayList<>();
        private long bufferedBytes;
        private long bytesSinceSpaceProbe;
        private boolean packsDirExistedBeforeOpen;
        private boolean committed;
        private PackStore.PackWriteSession writer;
        private long totalWrittenBytes;

        CasBlobSpooler(Path repository, PackStore.PackIndex index, CompressionProfile profile,
                       BackupCancellation cancellation, BackgroundIoLimiter backgroundIo,
                       long flushThresholdBytes) {
            this.repository = repository;
            this.index = index;
            this.profile = profile;
            this.cancellation = cancellation;
            this.backgroundIo = backgroundIo;
            this.flushThresholdBytes = flushThresholdBytes;
        }

        void acceptFromIo(String sha256, byte[] bytes, byte kind, boolean compressible)
                throws IOException {
            try {
                accept(sha256, bytes, kind, compressible);
            } catch (BackupException failure) {
                throw new WrappedBackupIoException(failure);
            }
        }

        void accept(String sha256, byte[] bytes, byte kind, boolean compressible)
                throws BackupException, IOException {
            if (writer == null) {
                if (index.contains(sha256) || !seenHashes.add(sha256)) {
                    return;
                }
                long projected = Long.MAX_VALUE - bufferedBytes < bytes.length
                    ? Long.MAX_VALUE : bufferedBytes + bytes.length;
                if (projected < flushThresholdBytes) {
                    buffered.add(new PendingBlob(sha256, bytes, kind, compressible));
                    bufferedBytes = projected;
                    return;
                }
                requireSpace(repository, projected);
                openWriter();
                for (PendingBlob pending : buffered) {
                    writer.putIfAbsent(pending.sha256, pending.bytes, pending.kind, pending.compressible);
                }
                buffered.clear();
                bufferedBytes = 0L;
                // PackWriteSession tracks writtenHashes from here on; drop duplicate hash set.
                seenHashes.clear();
                writer.putIfAbsent(sha256, bytes, kind, compressible);
                bytesSinceSpaceProbe = 0L;
                return;
            }
            if (writer.contains(sha256)) {
                return;
            }
            long nextDelta = Long.MAX_VALUE - bytesSinceSpaceProbe < (bytes.length + 64L)
                ? Long.MAX_VALUE : bytesSinceSpaceProbe + bytes.length + 64L;
            if (nextDelta >= flushThresholdBytes) {
                requireSpace(repository, Math.max(bytes.length, flushThresholdBytes));
                bytesSinceSpaceProbe = 0L;
            } else {
                bytesSinceSpaceProbe = nextDelta;
            }
            writer.putIfAbsent(sha256, bytes, kind, compressible);
        }

        private void openWriter() throws BackupException {
            packsDirExistedBeforeOpen = Files.exists(
                repository.resolve(PackStore.PACKS_DIR), LinkOption.NOFOLLOW_LINKS);
            writer = PackStore.openWriter(repository, index, profile, cancellation, backgroundIo);
        }

        List<Path> commit() throws BackupException, IOException {
            if (writer == null) {
                requireSpace(repository, bufferedBytes);
                if (buffered.isEmpty()) {
                    committed = true;
                    totalWrittenBytes = 0L;
                    return Collections.emptyList();
                }
                openWriter();
                for (PendingBlob pending : buffered) {
                    writer.putIfAbsent(pending.sha256, pending.bytes, pending.kind, pending.compressible);
                }
                buffered.clear();
                bufferedBytes = 0L;
                seenHashes.clear();
            } else if (bytesSinceSpaceProbe > 0L) {
                requireSpace(repository, bytesSinceSpaceProbe);
                bytesSinceSpaceProbe = 0L;
            }
            List<Path> packs = writer.commit();
            committed = true;
            totalWrittenBytes = writer.getTotalWrittenBytes();
            return packs;
        }

        long getTotalWrittenBytes() {
            return totalWrittenBytes;
        }

        @Override
        public void close() {
            buffered.clear();
            bufferedBytes = 0L;
            seenHashes.clear();
            if (writer != null) {
                writer.close();
                writer = null;
                if (!committed && !packsDirExistedBeforeOpen) {
                    try {
                        Files.deleteIfExists(repository.resolve(PackStore.PACKS_DIR));
                    } catch (IOException ignored) {
                        // Non-empty or already removed; preserve safety.
                    }
                }
            }
        }
    }

    private static boolean shouldSkipLegacy(Path world, BackupCatalog catalog,
            SnapshotManifest snapshot, BackupTrigger trigger, boolean skipUnchanged,
            BackupCancellation cancellation) {
        if (trigger == BackupTrigger.MANUAL || !skipUnchanged) {
            return false;
        }
        BackupVersion latestVis = latestVisible(catalog.getVersions());
        if (latestVis == null || latestVis.getSemanticHash() == null) {
            return false;
        }
        String semanticHash = ChangeDetector.computeSemanticHash(world, snapshot, null, cancellation);
        return semanticHash != null && semanticHash.equals(latestVis.getSemanticHash());
    }

    private String uniqueCasId(BackupCatalog catalog, long createdAt, Path repository)
            throws BackupException {
        Set<String> existingIds = new HashSet<>();
        for (BackupVersion version : catalog.getVersions()) {
            existingIds.add(version.getId());
        }
        Path snapshotsDir = repository.resolve(CasRecipeStore.SNAPSHOTS_DIR);
        String timestamp = UTC_TIMESTAMP.format(Instant.ofEpochMilli(createdAt));
        for (int attempt = 0; attempt < 100; attempt++) {
            String random = Objects.requireNonNull(idSource.nextEightHex(), "id")
                .toLowerCase(Locale.ROOT);
            if (!random.matches("[0-9a-f]{8}")) {
                throw new IllegalArgumentException("id source must return eight hex characters");
            }
            String id = timestamp + "-" + random;
            if (!existingIds.contains(id)
                    && !Files.exists(snapshotsDir.resolve(id + CasRecipeStore.RECIPE_EXT),
                        LinkOption.NOFOLLOW_LINKS)) {
                return id;
            }
        }
        throw new BackupException("worldbackup.error.archive_write");
    }

    private static BackupCatalog appendCandidateWithFormat(BackupCatalog current,
            String displayName, BackupVersion created, int formatVersion) {
        int targetFormat = Math.max(current.getFormatVersion(), formatVersion);
        BackupCatalog candidate = BackupCatalog.empty(current.getWorldId(), displayName, targetFormat);
        for (BackupVersion existing : current.getVersions()) {
            candidate.add(existing);
        }
        candidate.add(created);
        return candidate;
    }

    private static BackupVersion latestVisible(List<BackupVersion> versions) {
        BackupVersion latest = null;
        for (BackupVersion version : versions) {
            if (version.isVisible()
                    && (latest == null || version.getCreatedAt() >= latest.getCreatedAt())) {
                latest = version;
            }
        }
        return latest;
    }

    private static final class PendingBlob {
        final String sha256;
        final byte[] bytes;
        final byte kind;
        final boolean compressible;

        PendingBlob(String sha256, byte[] bytes, byte kind, boolean compressible) {
            this.sha256 = sha256;
            this.bytes = bytes;
            this.kind = kind;
            this.compressible = compressible;
        }
    }

    private BackupResult publish(Path world, Path repository, BackupCatalog current,
            String displayName, BackupTrigger trigger, RetentionPolicy retentionPolicy,
            long startedAtMillis, BackupCancellation cancellation, CompressionProfile profile,
            SnapshotManifest snapshot, Creation creation, BackupMetadataRequest metadataRequest,
            SnapshotPlan plan, ProgressSink progress, BackgroundIoLimiter backgroundIo)
            throws BackupException {
        long createdAt = nextCreatedAt(current, clock.currentTimeMillis());
        String id = uniqueId(current, createdAt, repository);
        String archiveName = id + creation.archiveSuffix;
        Path archive = null;
        boolean catalogSaved = false;
        try {
            archive = archiveStore.write(repository, archiveName, world, snapshot,
                creation.includedPaths, creation.deletedPaths, cancellation, profile, progress, backgroundIo);
            ProgressStep publication = progress.begin(ProgressStage.PUBLISH, ProgressUnit.NONE, -1);
            checkCancellation(cancellation);
            long archiveBytes = Files.size(archive);
            long duration = Math.max(0L, clock.currentTimeMillis() - startedAtMillis);
            long originalBytes = sumIncludedBytes(repository, snapshot,
                new ArrayList<>(snapshot.getFiles().keySet()));
            BackupVersion created = new BackupVersion(id, createdAt, trigger,
                creation.effectiveMode, archiveName, creation.parentId, creation.baseId,
                true, originalBytes, archiveBytes, duration, snapshot,
                creation.changedPaths, creation.deletedPaths);
            if (!metadataRequest.isNone()) {
                created = created.withMetadata(metadataRequest.getLabel(), metadataRequest.isPinned());
            }

            int requiredFormat = (!created.getLabel().isEmpty() || created.isPinned())
                ? BackupCatalog.METADATA_FORMAT_VERSION : current.getFormatVersion();
            BackupCatalog candidate = appendCandidateWithFormat(current, displayName, created,
                requiredFormat);
            RetentionPlanner.Plan retention = retentionPlanner.plan(candidate, retentionPolicy);
            if (plan == null) {
                catalogStore.save(repository, retention.getCatalog(), cancellation);
            } else {
                catalogStore.save(repository, retention.getCatalog(), cancellation,
                    // Runs inside the cancellation publication guard: never wait here.
                    () -> revalidatePlan(plan, cancellation, BackgroundIoLimiter.unlimited()));
            }
            catalogSaved = true;
            cleanupUnreferencedArchives(repository, retention.getCatalog(),
                retention.getArchiveNamesToDelete());
            BackupQuotaWarning quotaWarning = enforceQuota(repository, retention.getCatalog(),
                id, trigger, retentionPolicy, cancellation, backgroundIo);
            publication.complete();
            return BackupResult.success(id, duration, originalBytes, archiveBytes)
                .withMetadataAndQuota(created.getLabel(), created.isPinned(), quotaWarning);
        } catch (BackupException failure) {
            if (!catalogSaved && archive != null) {
                cleanupNewArchive(archive, failure);
            }
            throw failure;
        } catch (IOException failure) {
            BackupException wrapped = new BackupException("worldbackup.error.archive_write",
                failure);
            if (!catalogSaved && archive != null) {
                cleanupNewArchive(archive, wrapped);
            }
            throw wrapped;
        } catch (RuntimeException failure) {
            BackupException wrapped = new BackupException("worldbackup.error.archive_write",
                failure);
            if (!catalogSaved && archive != null) {
                cleanupNewArchive(archive, wrapped);
            }
            throw wrapped;
        }
    }

    private BackupQuotaWarning enforceQuota(Path repository, BackupCatalog catalog,
            String newestVersionId, BackupTrigger trigger, RetentionPolicy retentionPolicy,
            BackupCancellation cancellation, BackgroundIoLimiter backgroundIo) {
        boolean allowCompaction = trigger != BackupTrigger.EXIT;
        boolean hasCasOrPacks = hasCasVersionsOrPacks(repository, catalog);
        long maxBytes = retentionPolicy.getMaxRepositoryBytes();
        if (maxBytes <= 0L) {
            if (hasCasOrPacks && !cancellation.isCancelled()) {
                try {
                    new PackCompactor().collectAndCompact(repository, catalog,
                        allowCompaction, cancellation, backgroundIo);
                } catch (BackupException | RuntimeException ignored) {
                    // Best-effort post-commit GC; retries on the next backup or delete.
                }
            }
            return BackupQuotaWarning.NONE;
        }
        if (cancellation.isCancelled()) {
            return BackupQuotaWarning.NONE;
        }
        try {
            BackupManagerService storageService = new BackupManagerService();
            long diskBytes = storageService.measureInitialStorage(repository, catalog, cancellation)
                .getDiskBytes();
            if (diskBytes <= maxBytes) {
                if (hasCasOrPacks) {
                    try {
                        new PackCompactor().collectAndCompact(repository, catalog,
                            allowCompaction, cancellation, backgroundIo);
                    } catch (BackupException | RuntimeException ignored) {
                        // Best-effort post-commit GC.
                    }
                }
                return BackupQuotaWarning.NONE;
            }

            if (hasCasOrPacks) {
                try {
                    PackCompactor.CompactionReport preReport = PackCompactor.eager(spaceProbe::usableSpace)
                        .collectAndCompact(repository, catalog, allowCompaction, cancellation, backgroundIo);
                    if (preReport.abortedForSafety) {
                        if (!preReport.corruptArchiveDetected) {
                            LOGGER.warn("Pre-eviction quota compaction aborted due to I/O error; preserving existing packs");
                        }
                        return classifyCompactionAbort(preReport);
                    }
                } catch (BackupException compactionFailure) {
                    if (cancellation.isCancelled()
                            || "worldbackup.error.cancelled".equals(compactionFailure.getTranslationKey())) {
                        throw compactionFailure;
                    }
                    if (compactionFailure.getTranslationKey() != null
                            && compactionFailure.getTranslationKey().startsWith("worldbackup.error.archive_corrupt")) {
                        return BackupQuotaWarning.BLOCKED_BY_CORRUPT_ARCHIVE;
                    }
                    LOGGER.warn("Pre-eviction quota compaction deferred ({}); proceeding with quota eviction",
                        compactionFailure.getTranslationKey());
                }
                diskBytes = storageService.measureInitialStorage(repository, catalog, cancellation)
                    .getDiskBytes();
                if (diskBytes <= maxBytes) {
                    return BackupQuotaWarning.NONE;
                }
            }

            Map<String, Set<String>> blobsByCasVersion = new HashMap<>();
            Map<String, Integer> blobStoredLengths = new HashMap<>();
            int packSummaryCount = 0;
            if (hasCasOrPacks) {
                PackStore.PackIndex packIndex = PackStore.openIndex(repository, cancellation);
                if (!packIndex.getCorruptPacks().isEmpty()) {
                    return BackupQuotaWarning.BLOCKED_BY_CORRUPT_ARCHIVE;
                }
                packSummaryCount = packIndex.getSummaries().size();
                for (PackStore.PackSummary summary : packIndex.getSummaries().values()) {
                    for (PackStore.PackEntry entry : summary.entries) {
                        blobStoredLengths.putIfAbsent(entry.sha256, entry.storedLen);
                    }
                }
                for (BackupVersion version : catalog.getVersions()) {
                    if (!version.isCas()) {
                        continue;
                    }
                    try {
                        CasRecipeStore.CasRecipe recipe = CasRecipeStore.readVerified(
                            repository, version.getArchiveName(), version.getRecipeSha256(),
                            cancellation);
                        Set<String> blobs = CasRecipeStore.collectReferencedBlobs(recipe);
                        for (String sha : blobs) {
                            if (!blobStoredLengths.containsKey(sha)) {
                                return BackupQuotaWarning.BLOCKED_BY_CORRUPT_ARCHIVE;
                            }
                        }
                        blobsByCasVersion.put(version.getId(), blobs);
                    } catch (BackupException failure) {
                        if ("worldbackup.error.cancelled".equals(failure.getTranslationKey())) {
                            return BackupQuotaWarning.NONE;
                        }
                        return BackupQuotaWarning.BLOCKED_BY_CORRUPT_ARCHIVE;
                    }
                }
            }

            long indexJsonBytes = regularFileSize(repository.resolve("index.json"));
            Path snapshotsDir = repository.resolve(CasRecipeStore.SNAPSHOTS_DIR);
            Map<String, Long> archiveSizes = new HashMap<>();
            Set<String> keptVisibleIds = new java.util.LinkedHashSet<>();
            List<IndexedCandidate> eligibleOldestFirst = new ArrayList<>();
            List<BackupVersion> allVersions = catalog.getVersions();
            for (int i = 0; i < allVersions.size(); i++) {
                BackupVersion v = allVersions.get(i);
                Path file = v.isCas()
                    ? snapshotsDir.resolve(v.getArchiveName())
                    : repository.resolve(v.getArchiveName());
                archiveSizes.put(v.getArchiveName(), regularFileSize(file));
                if (v.isVisible()) {
                    keptVisibleIds.add(v.getId());
                    if (!v.isPinned() && !v.getId().equals(newestVersionId)) {
                        eligibleOldestFirst.add(new IndexedCandidate(i, v));
                    }
                }
            }
            Collections.sort(eligibleOldestFirst, java.util.Comparator
                .comparingLong((IndexedCandidate c) -> c.version.getCreatedAt())
                .thenComparingInt(c -> c.index));

            Set<String> initialVisibleIds = new java.util.LinkedHashSet<>(keptVisibleIds);
            boolean allCasVisibleOnly = true;
            for (BackupVersion v : allVersions) {
                if (!v.isCas() || !v.isVisible()) {
                    allCasVisibleOnly = false;
                    break;
                }
            }

            long fixedExtraBytes;
            long finalEstimate;
            if (allCasVisibleOnly) {
                // O(V + |B|) incremental CAS blob refcount simulation instead of rebuilding sets per candidate.
                Map<String, Integer> blobRefCounts = new HashMap<>();
                Map<String, Integer> archiveRefCounts = new HashMap<>();
                long liveBlobBytes = 0L;
                long retainedRecipeBytes = 0L;
                for (BackupVersion v : allVersions) {
                    Integer prevArchiveCount = archiveRefCounts.get(v.getArchiveName());
                    if (prevArchiveCount == null) {
                        archiveRefCounts.put(v.getArchiveName(), 1);
                        Long size = archiveSizes.get(v.getArchiveName());
                        if (size != null) retainedRecipeBytes += size;
                    } else {
                        archiveRefCounts.put(v.getArchiveName(), prevArchiveCount + 1);
                    }
                    Set<String> blobs = blobsByCasVersion.get(v.getId());
                    if (blobs != null) {
                        for (String sha : blobs) {
                            Integer prev = blobRefCounts.get(sha);
                            if (prev == null) {
                                blobRefCounts.put(sha, 1);
                                Integer stored = blobStoredLengths.get(sha);
                                if (stored != null) {
                                    liveBlobBytes += stored.longValue() + PackStore.INDEX_ENTRY_BYTES;
                                }
                            } else {
                                blobRefCounts.put(sha, prev + 1);
                            }
                        }
                    }
                }
                long packFixedOverhead = (long) (PackStore.HEADER_BYTES + 4 + PackStore.FOOTER_BYTES)
                    * Math.max(1, packSummaryCount);
                long currentModelBytes = indexJsonBytes + retainedRecipeBytes
                    + (blobRefCounts.isEmpty() ? 0L : packFixedOverhead + liveBlobBytes);
                fixedExtraBytes = allowCompaction ? Math.max(0L, diskBytes - currentModelBytes) : 0L;

                for (IndexedCandidate candidate : eligibleOldestFirst) {
                    if (fixedExtraBytes + currentModelBytes <= maxBytes) {
                        break;
                    }
                    keptVisibleIds.remove(candidate.version.getId());
                    String candidateArchive = candidate.version.getArchiveName();
                    Integer archCount = archiveRefCounts.get(candidateArchive);
                    if (archCount != null) {
                        if (archCount <= 1) {
                            archiveRefCounts.remove(candidateArchive);
                            Long recipeSize = archiveSizes.get(candidateArchive);
                            if (recipeSize != null) {
                                retainedRecipeBytes = Math.max(0L, retainedRecipeBytes - recipeSize);
                            }
                        } else {
                            archiveRefCounts.put(candidateArchive, archCount - 1);
                        }
                    }
                    Set<String> blobs = blobsByCasVersion.get(candidate.version.getId());
                    if (blobs != null) {
                        for (String sha : blobs) {
                            Integer count = blobRefCounts.get(sha);
                            if (count == null) continue;
                            if (count <= 1) {
                                blobRefCounts.remove(sha);
                                Integer stored = blobStoredLengths.get(sha);
                                if (stored != null) {
                                    liveBlobBytes = Math.max(0L,
                                        liveBlobBytes - (stored.longValue() + PackStore.INDEX_ENTRY_BYTES));
                                }
                            } else {
                                blobRefCounts.put(sha, count - 1);
                            }
                        }
                    }
                    currentModelBytes = indexJsonBytes + retainedRecipeBytes
                        + (blobRefCounts.isEmpty() ? 0L : packFixedOverhead + liveBlobBytes);
                }
                finalEstimate = fixedExtraBytes + currentModelBytes;
            } else {
                long initialModelBytes = estimateRetainedBytes(catalog, keptVisibleIds,
                    indexJsonBytes, archiveSizes, blobsByCasVersion, blobStoredLengths,
                    packSummaryCount);
                fixedExtraBytes = (allowCompaction || !hasCasOrPacks)
                    ? Math.max(0L, diskBytes - initialModelBytes) : 0L;

                for (IndexedCandidate candidate : eligibleOldestFirst) {
                    long currentEstimate = fixedExtraBytes + estimateRetainedBytes(
                        catalog, keptVisibleIds, indexJsonBytes, archiveSizes,
                        blobsByCasVersion, blobStoredLengths, packSummaryCount);
                    if (currentEstimate <= maxBytes) {
                        break;
                    }
                    keptVisibleIds.remove(candidate.version.getId());
                }

                // Never hide a legacy incremental ancestor whose archive must remain on disk anyway
                // to support a surviving/protected descendant (hiding it saves 0 bytes).
                BackupCatalog tentativeCatalog = retentionPlanner
                    .planKeepingVisibleIds(catalog, keptVisibleIds).getCatalog();
                for (BackupVersion surviving : tentativeCatalog.getVersions()) {
                    if (initialVisibleIds.contains(surviving.getId())) {
                        keptVisibleIds.add(surviving.getId());
                    }
                }
                finalEstimate = fixedExtraBytes + estimateRetainedBytes(
                    catalog, keptVisibleIds, indexJsonBytes, archiveSizes,
                    blobsByCasVersion, blobStoredLengths, packSummaryCount);
            }
            boolean evictedAny = !keptVisibleIds.equals(initialVisibleIds);

            if (!evictedAny) {
                return finalEstimate > maxBytes
                    ? BackupQuotaWarning.EXCEEDED_BY_PROTECTED_BACKUPS
                    : BackupQuotaWarning.NONE;
            }

            RetentionPlanner.Plan evictedPlan = retentionPlanner.planKeepingVisibleIds(
                catalog, keptVisibleIds);
            catalogStore.save(repository, evictedPlan.getCatalog(), cancellation);
            cleanupUnreferencedArchives(repository, evictedPlan.getCatalog(),
                evictedPlan.getArchiveNamesToDelete());
            if (hasCasOrPacks) {
                try {
                    PackCompactor.CompactionReport postReport = PackCompactor.eager(spaceProbe::usableSpace)
                        .collectAndCompact(repository, evictedPlan.getCatalog(),
                            allowCompaction, cancellation, backgroundIo);
                    if (postReport.abortedForSafety) {
                        if (!postReport.corruptArchiveDetected) {
                            LOGGER.warn("Post-eviction quota compaction aborted due to I/O error; preserving existing packs");
                        }
                        return classifyCompactionAbort(postReport);
                    }
                } catch (BackupException compactionFailure) {
                    if (cancellation.isCancelled()
                            || "worldbackup.error.cancelled".equals(compactionFailure.getTranslationKey())) {
                        throw compactionFailure;
                    }
                    if (compactionFailure.getTranslationKey() != null
                            && compactionFailure.getTranslationKey().startsWith("worldbackup.error.archive_corrupt")) {
                        return BackupQuotaWarning.BLOCKED_BY_CORRUPT_ARCHIVE;
                    }
                    LOGGER.warn("Post-eviction quota compaction deferred ({}); continuing quota check",
                        compactionFailure.getTranslationKey());
                }
            }
            if (allowCompaction || !hasCasOrPacks) {
                long finalDiskBytes = storageService
                    .measureInitialStorage(repository, evictedPlan.getCatalog(), cancellation)
                    .getDiskBytes();
                return finalDiskBytes > maxBytes
                    ? BackupQuotaWarning.EXCEEDED_BY_PROTECTED_BACKUPS
                    : BackupQuotaWarning.NONE;
            }
            return finalEstimate > maxBytes
                ? BackupQuotaWarning.EXCEEDED_BY_PROTECTED_BACKUPS
                : BackupQuotaWarning.NONE;
        } catch (BackupException failure) {
            if (cancellation.isCancelled()
                    || "worldbackup.error.cancelled".equals(failure.getTranslationKey())) {
                return BackupQuotaWarning.NONE;
            }
            if (failure.getTranslationKey() != null
                    && failure.getTranslationKey().startsWith("worldbackup.error.archive_corrupt")) {
                return BackupQuotaWarning.BLOCKED_BY_CORRUPT_ARCHIVE;
            }
            LOGGER.warn("Post-backup quota enforcement encountered an unexpected error", failure);
            return BackupQuotaWarning.NONE;
        } catch (RuntimeException failure) {
            if (!cancellation.isCancelled()) {
                LOGGER.warn("Post-backup quota enforcement encountered an unexpected runtime error", failure);
            }
            return BackupQuotaWarning.NONE;
        }
    }

    static BackupQuotaWarning classifyCompactionAbort(PackCompactor.CompactionReport report) {
        if (report != null && report.abortedForSafety && report.corruptArchiveDetected) {
            return BackupQuotaWarning.BLOCKED_BY_CORRUPT_ARCHIVE;
        }
        return BackupQuotaWarning.NONE;
    }

    private long estimateRetainedBytes(BackupCatalog catalog, Set<String> keptVisibleIds,
            long indexJsonBytes, Map<String, Long> archiveSizes,
            Map<String, Set<String>> blobsByCasVersion,
            Map<String, Integer> blobStoredLengths, int packSummaryCount) {
        BackupCatalog simulated = retentionPlanner.planKeepingVisibleIds(catalog, keptVisibleIds)
            .getCatalog();
        long total = indexJsonBytes;
        Set<String> liveBlobs = new HashSet<>();
        Set<String> countedArchives = new HashSet<>();
        for (BackupVersion version : simulated.getVersions()) {
            if (countedArchives.add(version.getArchiveName())) {
                Long size = archiveSizes.get(version.getArchiveName());
                if (size != null) {
                    total += size;
                }
            }
            if (version.isCas()) {
                Set<String> blobs = blobsByCasVersion.get(version.getId());
                if (blobs != null) {
                    liveBlobs.addAll(blobs);
                }
            }
        }
        if (!liveBlobs.isEmpty()) {
            long packFixedOverhead = (long) (PackStore.HEADER_BYTES + 4 + PackStore.FOOTER_BYTES)
                * Math.max(1, packSummaryCount);
            total += packFixedOverhead;
            for (String sha : liveBlobs) {
                Integer stored = blobStoredLengths.get(sha);
                if (stored != null) {
                    total += stored.longValue() + PackStore.INDEX_ENTRY_BYTES;
                }
            }
        }
        return total;
    }

    private static boolean hasCasVersionsOrPacks(Path repository, BackupCatalog catalog) {
        for (BackupVersion version : catalog.getVersions()) {
            if (version.isCas()) {
                return true;
            }
        }
        return Files.exists(repository.resolve(PackStore.PACKS_DIR), LinkOption.NOFOLLOW_LINKS)
            || Files.exists(repository.resolve(CasRecipeStore.SNAPSHOTS_DIR), LinkOption.NOFOLLOW_LINKS);
    }

    private static long regularFileSize(Path path) {
        try {
            BasicFileAttributes attr = Files.readAttributes(path,
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attr.isRegularFile() || attr.isOther() || attr.isSymbolicLink()) {
                return 0L;
            }
            return attr.size();
        } catch (IOException | RuntimeException ignored) {
            return 0L;
        }
    }

    private static final class IndexedCandidate {
        final int index;
        final BackupVersion version;

        IndexedCandidate(int index, BackupVersion version) {
            this.index = index;
            this.version = version;
        }
    }

    private BackupCatalog loadOrCreate(Path repository, String worldId, String displayName)
            throws BackupException {
        Path index = repository.resolve("index.json");
        return Files.exists(index, LinkOption.NOFOLLOW_LINKS)
            ? catalogStore.load(repository) : BackupCatalog.empty(worldId, displayName);
    }

    private BackupCatalog loadOrCreate(Path repository, String worldId, String displayName,
                                      BackupCancellation cancellation) throws BackupException {
        checkCancellation(cancellation);
        Path index = repository.resolve("index.json");
        return Files.exists(index, LinkOption.NOFOLLOW_LINKS)
            ? catalogStore.load(repository, cancellation) : BackupCatalog.empty(worldId, displayName);
    }

    private ParentState findParent(Path repository, BackupCatalog catalog,
            int incrementsPerBase, BackupCancellation cancellation, BackgroundIoLimiter backgroundIo)
            throws BackupException {
        BackupVersion latest = latest(catalog.getVersions());
        if (latest == null || latest.getMode() == BackupMode.OVERWRITE) {
            return ParentState.none();
        }
        try {
            Path archive = resolveArchive(repository, latest.getArchiveName());
            SnapshotManifest manifest = archiveStore.readDescription(archive, cancellation,
                ArchiveStore.PayloadObserver.NONE, backgroundIo).getSnapshot();
            if (!manifest.equals(latest.getManifest())) {
                return ParentState.none();
            }
            ChainState chain = inspectChain(repository, latest, catalog.getVersions(), cancellation, backgroundIo);
            if (!chain.compatible || chain.deltaCount >= incrementsPerBase) {
                return ParentState.none();
            }
            return new ParentState(latest, manifest, chain.baseId);
        } catch (BackupException failure) {
            checkCancellation(cancellation);
            if ("worldbackup.error.cancelled".equals(failure.getTranslationKey())) throw failure;
            return ParentState.none();
        } catch (RuntimeException failure) {
            checkCancellation(cancellation);
            return ParentState.none();
        }
    }

    private ChainState inspectChain(Path repository, BackupVersion latest,
            List<BackupVersion> versions, BackupCancellation cancellation, BackgroundIoLimiter backgroundIo)
            throws BackupException {
        Map<String, BackupVersion> byId = new HashMap<>();
        for (BackupVersion version : versions) {
            byId.put(version.getId(), version);
        }
        int deltas = 0;
        Set<String> visited = new HashSet<>();
        BackupVersion current = latest;
        while (current != null && visited.add(current.getId())) {
            if (current != latest) {
                try {
                    SnapshotManifest archived = archiveStore.readDescription(
                        resolveArchive(repository, current.getArchiveName()), cancellation,
                        ArchiveStore.PayloadObserver.NONE, backgroundIo).getSnapshot();
                    if (!archived.equals(current.getManifest())) {
                        return ChainState.incompatible();
                    }
                } catch (BackupException failure) {
                    checkCancellation(cancellation);
                    if ("worldbackup.error.cancelled".equals(failure.getTranslationKey())) throw failure;
                    return ChainState.incompatible();
                } catch (RuntimeException failure) {
                    checkCancellation(cancellation);
                    return ChainState.incompatible();
                }
            }
            if (current.getMode() == BackupMode.FULL) {
                return new ChainState(true, deltas, current.getId());
            }
            if (current.getMode() != BackupMode.INCREMENTAL
                    || current.getParentId() == null) {
                return ChainState.incompatible();
            }
            deltas++;
            current = byId.get(current.getParentId());
        }
        return ChainState.incompatible();
    }

    private static Creation planCreation(BackupMode requested, ParentState parent,
                                         SnapshotManifest snapshot) {
        if (requested == BackupMode.OVERWRITE) {
            return Creation.independent(BackupMode.OVERWRITE, "-latest.zip", snapshot);
        }
        if (requested == BackupMode.FULL || parent.version == null) {
            return Creation.independent(BackupMode.FULL, "-full.zip", snapshot);
        }
        SnapshotDiff diff = SnapshotDiff.between(parent.manifest, snapshot);
        if (hasCaseCollisionWithDeleted(snapshot, diff.getDeletedPaths())) {
            // A case-only rename collides portably between included/retained and deleted paths in a
            // delta archive. Promote this cycle to a clean full baseline so incremental backups recover.
            return Creation.independent(BackupMode.FULL, "-full.zip", snapshot);
        }
        return new Creation(BackupMode.INCREMENTAL, "-delta.zip", parent.version.getId(),
            parent.baseId, diff.getChangedPaths(), diff.getChangedPaths(),
            diff.getDeletedPaths());
    }

    private static boolean hasCaseCollisionWithDeleted(SnapshotManifest snapshot,
                                                       List<String> deletedPaths) {
        if (deletedPaths.isEmpty() || snapshot.size() == 0) {
            return false;
        }
        Set<String> snapshotLower = new HashSet<>(snapshot.size() * 2);
        for (String path : snapshot.getFiles().keySet()) {
            snapshotLower.add(path.toLowerCase(Locale.ROOT));
        }
        for (String deleted : deletedPaths) {
            if (snapshotLower.contains(deleted.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private static BackupCatalog appendCandidate(BackupCatalog current,
                                                 String displayName,
                                                 BackupVersion created) {
        BackupCatalog candidate = BackupCatalog.empty(current.getWorldId(), displayName,
            current.getFormatVersion());
        for (BackupVersion existing : current.getVersions()) {
            candidate.add(existing);
        }
        candidate.add(created);
        return candidate;
    }

    private void requireSpace(Path repository, long includedBytes) throws BackupException {
        long threshold = includedBytes > Long.MAX_VALUE - SPACE_RESERVE_BYTES
            ? Long.MAX_VALUE : includedBytes + SPACE_RESERVE_BYTES;
        DiskSpaceCheck.requireMoreThan("archive", repository, threshold, spaceProbe::usableSpace);
    }

    private String uniqueId(BackupCatalog catalog, long createdAt, Path repository)
            throws BackupException {
        Set<String> existingIds = new HashSet<>();
        Set<String> existingArchives = new HashSet<>();
        for (BackupVersion version : catalog.getVersions()) {
            existingIds.add(version.getId());
            existingArchives.add(version.getArchiveName());
        }
        String timestamp = UTC_TIMESTAMP.format(Instant.ofEpochMilli(createdAt));
        for (int attempt = 0; attempt < 100; attempt++) {
            String random = Objects.requireNonNull(idSource.nextEightHex(), "id")
                .toLowerCase(Locale.ROOT);
            if (!random.matches("[0-9a-f]{8}")) {
                throw new IllegalArgumentException("id source must return eight hex characters");
            }
            String id = timestamp + "-" + random;
            if (!existingIds.contains(id)
                    && !existingArchives.contains(id + "-full.zip")
                    && !existingArchives.contains(id + "-delta.zip")
                    && !existingArchives.contains(id + "-latest.zip")
                    && !Files.exists(repository.resolve(id + "-full.zip"),
                        LinkOption.NOFOLLOW_LINKS)
                    && !Files.exists(repository.resolve(id + "-delta.zip"),
                        LinkOption.NOFOLLOW_LINKS)
                    && !Files.exists(repository.resolve(id + "-latest.zip"),
                        LinkOption.NOFOLLOW_LINKS)) {
                return id;
            }
        }
        throw new BackupException("worldbackup.error.archive_write");
    }

    private static long nextCreatedAt(BackupCatalog catalog, long observedTime) {
        requireManagedTimestamp(observedTime, "createdAt");
        BackupVersion latest = latest(catalog.getVersions());
        if (latest == null || observedTime > latest.getCreatedAt()) {
            return observedTime;
        }
        if (latest.getCreatedAt() >= MAX_MANAGED_TIMESTAMP_MILLIS) {
            throw new IllegalArgumentException(
                "createdAt cannot advance within managed archive name range");
        }
        return latest.getCreatedAt() + 1L;
    }

    private static BackupVersion latest(List<BackupVersion> versions) {
        BackupVersion latest = null;
        for (BackupVersion version : versions) {
            if (latest == null || version.getCreatedAt() >= latest.getCreatedAt()) {
                latest = version;
            }
        }
        return latest;
    }

    private static long sumIncludedBytes(Path repository, SnapshotManifest manifest, List<String> paths)
            throws BackupException {
        long total = 0L;
        for (String path : paths) {
            FileFingerprint fingerprint = manifest.get(path);
            if (fingerprint == null) {
                throw SnapshotChain.invalid("Payload is missing its fingerprint: " + path);
            }
            if (Long.MAX_VALUE - total < fingerprint.getSize()) {
                throw new BackupException("worldbackup.error.disk_space_archive_unknown",
                    new ArithmeticException("Snapshot size exceeds the supported byte range"),
                    repository.toString());
            }
            total += fingerprint.getSize();
        }
        return total;
    }

    private static Path resolveArchive(Path repository, String archiveName)
            throws BackupException {
        String safe = PortablePaths.requireSafeBasename(archiveName);
        Path archive = repository.resolve(safe).normalize();
        if (!archive.getParent().equals(repository)) {
            throw new BackupException("worldbackup.error.path_escape", archiveName);
        }
        return archive;
    }

    private static void cleanupUnreferencedArchives(Path repository,
                                                    BackupCatalog retainedCatalog,
                                                    List<String> archiveNames) {
        Set<String> retainedArchives = new HashSet<>();
        for (BackupVersion version : retainedCatalog.getVersions()) {
            retainedArchives.add(version.getArchiveName());
        }
        for (String archiveName : archiveNames) {
            if (!retainedArchives.contains(archiveName)) {
                deleteManagedArchive(repository, archiveName);
            }
        }
        List<String> unreferenced = new ArrayList<>();
        try (Stream<Path> entries = Files.list(repository)) {
            entries.map(entry -> entry.getFileName().toString())
                .filter(name -> !retainedArchives.contains(name))
                .filter(name -> MANAGED_ARCHIVE_NAME.matcher(name).matches())
                .forEach(unreferenced::add);
        } catch (IOException | RuntimeException ignored) {
            // Cleanup is best effort after the new archive and catalog are committed.
        }
        for (String archiveName : unreferenced) {
            deleteManagedArchive(repository, archiveName);
        }
    }

    private static void deleteManagedArchive(Path repository, String archiveName) {
        try {
            if (!MANAGED_ARCHIVE_NAME.matcher(archiveName).matches()) {
                return;
            }
            Path archive = resolveArchive(repository, archiveName);
            if (Files.isRegularFile(archive, LinkOption.NOFOLLOW_LINKS)
                    && !Files.isSymbolicLink(archive)) {
                Files.deleteIfExists(archive);
            }
        } catch (BackupException | IOException | RuntimeException ignored) {
            // A later successful backup retries unreferenced managed archives.
        }
    }

    private static void cleanupNewArchive(Path archive, BackupException primary) {
        try {
            Files.deleteIfExists(archive);
        } catch (IOException cleanupFailure) {
            primary.addSuppressed(cleanupFailure);
        }
    }

    private static void checkCancellation(BackupCancellation cancellation)
            throws BackupException {
        try {
            cancellation.check();
        } catch (InterruptedIOException failure) {
            throw new BackupException("worldbackup.error.cancelled", failure);
        }
    }

    private static Path requireWorldRoot(Path worldRoot) throws BackupException {
        try {
            Path absolute = worldRoot.toAbsolutePath().normalize();
            Path real = absolute.toRealPath();
            if (!Files.isDirectory(real, LinkOption.NOFOLLOW_LINKS)
                    || !absolute.equals(real)) {
                throw new BackupException("worldbackup.error.path_escape", worldRoot);
            }
            return real;
        } catch (BackupException failure) {
            throw failure;
        } catch (IOException failure) {
            throw new BackupException("worldbackup.error.scan", failure);
        }
    }

    private static Path requireRepositoryRoot(Path repoRoot, Path world)
            throws BackupException {
        try {
            Path absolute = repoRoot.toAbsolutePath().normalize();
            if (absolute.startsWith(world) || world.startsWith(absolute)) {
                throw new BackupException("worldbackup.error.path_escape", repoRoot);
            }
            Path current = absolute.getRoot();
            if (current == null) {
                throw new BackupException("worldbackup.error.path_escape", repoRoot);
            }
            verifyRepositoryDirectory(current, repoRoot);
            for (Path component : absolute) {
                current = current.resolve(component);
                if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                    verifyRepositoryDirectory(current, repoRoot);
                } else {
                    Files.createDirectory(current);
                    verifyRepositoryDirectory(current, repoRoot);
                }
            }
            Path real = current.toRealPath();
            if (!absolute.equals(real)
                    || real.startsWith(world) || world.startsWith(real)) {
                throw new BackupException("worldbackup.error.path_escape", repoRoot);
            }
            return real;
        } catch (BackupException failure) {
            throw failure;
        } catch (IOException failure) {
            throw new BackupException("worldbackup.error.archive_write", failure);
        }
    }

    private static void verifyRepositoryDirectory(Path directory, Path requestedRoot)
            throws IOException, BackupException {
        Path lexical = directory.toAbsolutePath().normalize();
        BasicFileAttributes attributes = Files.readAttributes(lexical,
            BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isDirectory() || attributes.isOther() || attributes.isSymbolicLink()
                || Files.isSymbolicLink(lexical)
                || RestoredTreeVerifier.isWindowsReparsePoint(lexical)
                || !lexical.equals(lexical.toRealPath())) {
            throw new BackupException("worldbackup.error.path_escape", requestedRoot);
        }
    }

    private static void validateIdentity(BackupCatalog catalog, String worldId)
            throws BackupException {
        if (!worldId.equals(catalog.getWorldId())) {
            throw new BackupException("worldbackup.error.catalog_mismatch");
        }
    }

    private static void validateArguments(Path worldRoot, Path repoRoot, String worldId,
                                          String displayName, BackupMode mode,
                                          BackupTrigger trigger, int maxVisibleVersions,
                                          int incrementsPerBase, long startedAtMillis,
                                          BackupCancellation cancellation) {
        Objects.requireNonNull(worldRoot, "worldRoot");
        Objects.requireNonNull(repoRoot, "repoRoot");
        requireText(worldId, "worldId");
        requireText(displayName, "displayName");
        Objects.requireNonNull(mode, "mode");
        Objects.requireNonNull(trigger, "trigger");
        Objects.requireNonNull(cancellation, "cancellation");
        if (maxVisibleVersions < 1) {
            throw new IllegalArgumentException("maxVisibleVersions must be at least 1");
        }
        if (incrementsPerBase < 1) {
            throw new IllegalArgumentException("incrementsPerBase must be at least 1");
        }
        if (startedAtMillis < 0L) {
            throw new IllegalArgumentException("startedAtMillis must not be negative");
        }
        requireManagedTimestamp(startedAtMillis, "startedAtMillis");
    }

    private static void requireManagedTimestamp(long value, String name) {
        if (value < 0L || value > MAX_MANAGED_TIMESTAMP_MILLIS) {
            throw new IllegalArgumentException(name
                + " must be within the managed archive timestamp range");
        }
    }

    private static String requireText(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.trim().isEmpty()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value;
    }

    interface SpaceProbe {
        long usableSpace(Path repository) throws IOException;
    }

    interface Clock {
        long currentTimeMillis();
    }

    interface IdSource {
        String nextEightHex();
    }

    private static final class ParentState {
        private final BackupVersion version;
        private final SnapshotManifest manifest;
        private final String baseId;

        private ParentState(BackupVersion version, SnapshotManifest manifest, String baseId) {
            this.version = version;
            this.manifest = manifest;
            this.baseId = baseId;
        }

        private static ParentState none() {
            return new ParentState(null, null, null);
        }
    }

    private static final class ChainState {
        private final boolean compatible;
        private final int deltaCount;
        private final String baseId;

        private ChainState(boolean compatible, int deltaCount, String baseId) {
            this.compatible = compatible;
            this.deltaCount = deltaCount;
            this.baseId = baseId;
        }

        private static ChainState incompatible() {
            return new ChainState(false, 0, null);
        }
    }

    private static final class Creation {
        private final BackupMode effectiveMode;
        private final String archiveSuffix;
        private final String parentId;
        private final String baseId;
        private final List<String> includedPaths;
        private final List<String> changedPaths;
        private final List<String> deletedPaths;

        private Creation(BackupMode effectiveMode, String archiveSuffix, String parentId,
                         String baseId, List<String> includedPaths,
                         List<String> changedPaths, List<String> deletedPaths) {
            this.effectiveMode = effectiveMode;
            this.archiveSuffix = archiveSuffix;
            this.parentId = parentId;
            this.baseId = baseId;
            this.includedPaths = includedPaths;
            this.changedPaths = changedPaths;
            this.deletedPaths = deletedPaths;
        }

        private static Creation independent(BackupMode mode, String suffix,
                                            SnapshotManifest snapshot) {
            List<String> included = new ArrayList<>(snapshot.getFiles().keySet());
            Collections.sort(included);
            return new Creation(mode, suffix, null, null, included,
                Collections.emptyList(), Collections.emptyList());
        }
    }
}
