package com.rlcmj.worldbackup.runtime;

import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.DiskSpaceCheck;
import com.rlcmj.worldbackup.progress.ProgressSink;
import com.rlcmj.worldbackup.progress.ProgressStage;
import com.rlcmj.worldbackup.progress.ProgressStep;
import com.rlcmj.worldbackup.progress.ProgressUnit;
import com.rlcmj.worldbackup.core.PathExclusionMatcher;
import com.rlcmj.worldbackup.core.PathRelations;
import com.rlcmj.worldbackup.storage.SnapshotInput;
import com.rlcmj.worldbackup.core.SnapshotManifest;
import com.rlcmj.worldbackup.core.FileFingerprint;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.WorldServer;
import net.minecraft.world.storage.ISaveHandler;

import java.nio.file.Path;
import java.nio.file.FileVisitResult;
import java.nio.file.FileVisitOption;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Collections;
import java.util.EnumSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

public final class WorldSnapshotController {
    private final SnapshotStager stager;

    public WorldSnapshotController() {
        this(java.nio.file.Paths.get(".").toAbsolutePath().normalize());
    }

    WorldSnapshotController(Path gameDirectory) {
        this(new NioSnapshotStager(gameDirectory.resolve(".worldbackup-staging")));
    }

    WorldSnapshotController(SnapshotStager stager) {
        this.stager = Objects.requireNonNull(stager, "stager");
    }

    public Handle freeze(MinecraftServer server) throws Exception {
        return freeze(new MinecraftSnapshotServerFactory(server));
    }

    Handle freeze(SnapshotServerFactory factory) throws Exception {
        Objects.requireNonNull(factory, "factory").requireServerThread();
        return freezeInitialized(Objects.requireNonNull(factory.create(), "snapshotServer"));
    }

    Handle freeze(SnapshotServer server) throws Exception {
        Objects.requireNonNull(server, "server").requireServerThread();
        return freezeInitialized(server);
    }

    private Handle freezeInitialized(SnapshotServer server) throws Exception {
        Prepared prepared = prepareInitialized(server, new BackupCancellation());
        try {
            return stage(prepared, new BackupCancellation());
        } catch (Exception failure) {
            try {
                releaseWorlds(prepared);
            } catch (Exception restoreFailure) {
                failure.addSuppressed(restoreFailure);
            }
            throw failure;
        }
    }

    public Prepared prepare(MinecraftServer server) throws Exception {
        return prepare(server, new BackupCancellation());
    }

    public Prepared prepare(MinecraftServer server, BackupCancellation cancellation)
            throws Exception {
        MinecraftSnapshotServerFactory factory = new MinecraftSnapshotServerFactory(server);
        factory.requireServerThread();
        return prepareInitialized(factory.create(), cancellation);
    }

    private Prepared prepareInitialized(SnapshotServer server,
                                        BackupCancellation cancellation) throws Exception {
        long started = System.nanoTime();
        try {
            return prepareWorlds(server, cancellation);
        } finally {
            SnapshotTimings.phase("prepare-save-flush", started);
        }
    }

    private Prepared prepareWorlds(SnapshotServer server,
                                   BackupCancellation cancellation) throws Exception {
        Objects.requireNonNull(cancellation, "cancellation");
        checkPreparation(cancellation);
        List<SnapshotWorld> worlds = new ArrayList<>(server.worlds());
        checkPreparation(cancellation);
        server.saveAllWorlds();
        checkPreparation(cancellation);
        server.saveAllPlayers();
        checkPreparation(cancellation);
        for (SnapshotWorld world : worlds) {
            checkPreparation(cancellation);
            world.saveAllChunks();
            checkPreparation(cancellation);
        }
        Set<SnapshotSaveHandler> handlers = Collections.newSetFromMap(
            new IdentityHashMap<SnapshotSaveHandler, Boolean>());
        for (SnapshotWorld world : worlds) {
            checkPreparation(cancellation);
            SnapshotSaveHandler handler = world.saveHandler();
            checkPreparation(cancellation);
            if (handlers.add(handler)) {
                handler.flush();
                checkPreparation(cancellation);
            }
        }

        List<WorldState> states = new ArrayList<>();
        try {
            for (SnapshotWorld world : worlds) {
                checkPreparation(cancellation);
                WorldState state = new WorldState(world, world.isSavingDisabled());
                states.add(state);
                checkPreparation(cancellation);
                world.setSavingDisabled(true);
                checkPreparation(cancellation);
            }
            Path sourceWorld = server.worldDirectory();
            checkPreparation(cancellation);
            return new Prepared(server, sourceWorld, states);
        } catch (Exception failure) {
            restoreChangedFlags(states, failure);
            throw failure;
        }
    }

    private static void checkPreparation(BackupCancellation cancellation)
            throws java.io.InterruptedIOException {
        cancellation.check();
        if (Thread.currentThread().isInterrupted()) {
            throw new java.io.InterruptedIOException("Snapshot preparation interrupted");
        }
    }

    public Handle stage(Prepared prepared, BackupCancellation cancellation)
            throws Exception {
        return stage(prepared, cancellation, Collections.<Path>emptySet());
    }

    Handle stage(Prepared prepared, BackupCancellation cancellation,
                 Set<Path> protectedPaths) throws Exception {
        return stage(prepared, cancellation, protectedPaths, null);
    }

    public Handle stage(Prepared prepared, BackupCancellation cancellation,
                 Set<Path> protectedPaths,
                 com.rlcmj.worldbackup.storage.SnapshotPlan plan) throws Exception {
        return stage(prepared, cancellation, protectedPaths, plan, ProgressSink.NONE);
    }

    public Handle stage(Prepared prepared, BackupCancellation cancellation,
            Set<Path> protectedPaths, com.rlcmj.worldbackup.storage.SnapshotPlan plan,
            ProgressSink progress) throws Exception {
        return stage(prepared, cancellation, protectedPaths, plan, progress, null);
    }

    public Handle stage(Prepared prepared, BackupCancellation cancellation,
            Set<Path> protectedPaths, com.rlcmj.worldbackup.storage.SnapshotPlan plan,
            ProgressSink progress, PathExclusionMatcher exclusion) throws Exception {
        progress = ProgressSink.safe(progress);
        Objects.requireNonNull(prepared, "prepared");
        Objects.requireNonNull(cancellation, "cancellation").check();
        PathExclusionMatcher effectiveExclusion = exclusion != null ? exclusion
            : plan != null ? plan.getPathExclusion() : PathExclusionMatcher.NONE;
        StagedSnapshot staged = stager instanceof NioSnapshotStager
            ? ((NioSnapshotStager) stager).stage(prepared.sourceWorldDirectory,
                cancellation, protectedPaths, plan, progress, effectiveExclusion)
            : stager.stage(prepared.sourceWorldDirectory, cancellation);
        try {
            cancellation.check();
            return new Handle(prepared, staged);
        } catch (Exception failure) {
            try {
                staged.close();
            } catch (Exception cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    public void unfreeze(Handle handle) throws Exception {
        Objects.requireNonNull(handle, "handle");
        handle.prepared.server.requireServerThread();
        Exception failure = null;
        try {
            restoreWorlds(handle.prepared);
        } catch (Exception restoreFailure) {
            failure = restoreFailure;
        }
        try {
            cleanup(handle);
        } catch (Exception cleanupFailure) {
            if (failure == null) failure = cleanupFailure;
            else failure.addSuppressed(cleanupFailure);
        }
        if (failure != null) throw failure;
    }

    public void releaseWorlds(Handle handle) throws Exception {
        Objects.requireNonNull(handle, "handle");
        handle.prepared.server.requireServerThread();
        restoreWorlds(handle.prepared);
    }

    public void releaseWorlds(Prepared prepared) throws Exception {
        Objects.requireNonNull(prepared, "prepared");
        prepared.server.requireServerThread();
        restoreWorlds(prepared);
    }

    public void cleanup(Handle handle) throws Exception {
        Objects.requireNonNull(handle, "handle");
        synchronized (handle) {
            if (handle.snapshotClosed) return;
            long started = System.nanoTime();
            try {
                handle.staged.close();
                handle.snapshotClosed = true;
            } finally {
                SnapshotTimings.phase("snapshot-cleanup", started);
            }
        }
    }

    private static void restoreWorlds(Prepared prepared) throws Exception {
        synchronized (prepared) {
            if (prepared.worldsReleased) return;
            restoreWorldFlagsAndSave(prepared);
            prepared.worldsReleased = true;
        }
    }

    private static void restoreWorldFlagsAndSave(Prepared handle) throws Exception {
        long started = System.nanoTime();
        try {
            restoreWorldFlagsAndSaveMeasured(handle);
        } finally {
            SnapshotTimings.phase("release-save", started);
        }
    }

    private static void restoreWorldFlagsAndSaveMeasured(Prepared handle) throws Exception {
        Exception failure = null;
        for (WorldState state : handle.states) {
            try {
                state.world.setSavingDisabled(state.originalDisabled);
            } catch (Exception restoreFailure) {
                if (failure == null) failure = restoreFailure;
                else failure.addSuppressed(restoreFailure);
            }
        }
        if (handle.server.isRunning()) {
            try {
                handle.server.saveAllWorlds();
            } catch (Exception saveFailure) {
                if (failure == null) failure = saveFailure;
                else failure.addSuppressed(saveFailure);
            }
        }
        if (failure != null) throw failure;
    }

    private static void restoreChangedFlags(List<WorldState> states, Throwable primary) {
        for (WorldState state : states) {
            try {
                state.world.setSavingDisabled(state.originalDisabled);
            } catch (Exception restoreFailure) {
                primary.addSuppressed(restoreFailure);
            }
        }
    }

    public static final class Handle {
        private final Prepared prepared;
        private final StagedSnapshot staged;
        private boolean snapshotClosed;

        private Handle(Prepared prepared, StagedSnapshot staged) {
            this.prepared = Objects.requireNonNull(prepared, "prepared");
            this.staged = Objects.requireNonNull(staged, "staged");
        }

        public Path getWorldDirectory() {
            return staged.root().toAbsolutePath().normalize();
        }

        public Path getSourceWorldDirectory() {
            return prepared.sourceWorldDirectory;
        }

        public SnapshotInput getSnapshotInput() { return staged.input(); }
    }

    public static final class Prepared {
        private final SnapshotServer server;
        private final Path sourceWorldDirectory;
        private final List<WorldState> states;
        private boolean worldsReleased;

        private Prepared(SnapshotServer server, Path sourceWorldDirectory,
                         List<WorldState> states) {
            this.server = Objects.requireNonNull(server, "server");
            this.sourceWorldDirectory = Objects.requireNonNull(sourceWorldDirectory,
                "sourceWorldDirectory").toAbsolutePath().normalize();
            this.states = new ArrayList<>(states);
        }

        Path getSourceWorldDirectory() {
            return sourceWorldDirectory;
        }
    }

    interface SnapshotStager {
        StagedSnapshot stage(Path source) throws Exception;
        default StagedSnapshot stage(Path source, BackupCancellation cancellation)
                throws Exception {
            cancellation.check();
            StagedSnapshot result = stage(source);
            cancellation.check();
            return result;
        }
    }

    interface StagedSnapshot extends AutoCloseable {
        Path root();
        default SnapshotInput input() { return null; }
        default SnapshotMetrics metrics() { return SnapshotMetrics.EMPTY; }
        @Override void close() throws Exception;
    }

    interface SnapshotServer {
        void requireServerThread();
        void saveAllWorlds() throws Exception;
        void saveAllPlayers() throws Exception;
        List<SnapshotWorld> worlds();
        Path worldDirectory();
        boolean isRunning();
    }

    interface SnapshotServerFactory {
        void requireServerThread();
        SnapshotServer create();
    }

    interface SnapshotWorld {
        void saveAllChunks() throws Exception;
        SnapshotSaveHandler saveHandler();
        boolean isSavingDisabled();
        void setSavingDisabled(boolean disabled) throws Exception;
    }

    interface SnapshotSaveHandler {
        void flush() throws Exception;
    }

    private static final class WorldState {
        private final SnapshotWorld world;
        private final boolean originalDisabled;

        private WorldState(SnapshotWorld world, boolean originalDisabled) {
            this.world = world;
            this.originalDisabled = originalDisabled;
        }
    }

    private static final class MinecraftSnapshotServer implements SnapshotServer {
        private final MinecraftServer server;
        private final List<SnapshotWorld> worlds;

        private MinecraftSnapshotServer(MinecraftServer server) {
            this.server = Objects.requireNonNull(server, "server");
            Map<ISaveHandler, SnapshotSaveHandler> handlers = new IdentityHashMap<>();
            this.worlds = new ArrayList<>();
            if (server.worlds != null) {
                for (WorldServer world : server.worlds) {
                    if (world == null) continue;
                    ISaveHandler raw = world.getSaveHandler();
                    SnapshotSaveHandler handler = handlers.get(raw);
                    if (handler == null) {
                        handler = raw::flush;
                        handlers.put(raw, handler);
                    }
                    worlds.add(new MinecraftSnapshotWorld(world, handler));
                }
            }
        }

        @Override public void requireServerThread() {
            requireMinecraftServerThread(server);
        }
        @Override public void saveAllWorlds() { server.saveAllWorlds(false); }
        @Override public void saveAllPlayers() { server.getPlayerList().saveAllPlayerData(); }
        @Override public List<SnapshotWorld> worlds() { return worlds; }
        @Override public Path worldDirectory() {
            if (server.worlds == null || server.worlds.length == 0 || server.worlds[0] == null) {
                throw new IllegalStateException("No loaded world");
            }
            return server.worlds[0].getSaveHandler().getWorldDirectory().toPath();
        }
        @Override public boolean isRunning() {
            return server.isServerRunning() && !server.isServerStopped();
        }
    }

    private static final class MinecraftSnapshotServerFactory
            implements SnapshotServerFactory {
        private final MinecraftServer server;

        private MinecraftSnapshotServerFactory(MinecraftServer server) {
            this.server = Objects.requireNonNull(server, "server");
        }

        @Override public void requireServerThread() {
            requireMinecraftServerThread(server);
        }

        @Override public SnapshotServer create() {
            return new MinecraftSnapshotServer(server);
        }
    }

    private static void requireMinecraftServerThread(MinecraftServer server) {
        if (!server.isCallingFromMinecraftThread()) {
            throw new IllegalStateException(
                "World snapshot operation must run on server thread");
        }
    }

    private static final class MinecraftSnapshotWorld implements SnapshotWorld {
        private final WorldServer world;
        private final SnapshotSaveHandler handler;

        private MinecraftSnapshotWorld(WorldServer world, SnapshotSaveHandler handler) {
            this.world = world;
            this.handler = handler;
        }

        @Override public void saveAllChunks() throws Exception {
            world.saveAllChunks(true, null);
        }
        @Override public SnapshotSaveHandler saveHandler() { return handler; }
        @Override public boolean isSavingDisabled() { return world.disableLevelSaving; }
        @Override public void setSavingDisabled(boolean disabled) {
            world.disableLevelSaving = disabled;
        }
    }

    static final class NioSnapshotStager implements SnapshotStager {
        private static final long MINIMUM_HEADROOM = 64L * 1024L * 1024L;
        private final Path stagingBase;
        private final SpaceProbe spaceProbe;
        private final FileCopier copier;
        private final DosAttributeReader dosAttributes;

        NioSnapshotStager(Path stagingBase) {
            this(stagingBase, store -> store.getUsableSpace(),
                new FileCopier() {
                    @Override public void copy(Path source, Path target)
                            throws IOException {
                        copyFile(source, target, new BackupCancellation());
                    }

                    @Override public void copy(Path source, Path target,
                                               BackupCancellation cancellation)
                            throws IOException {
                        copyFile(source, target, cancellation);
                    }

                    @Override public void copy(Path source, Path target,
                            BackupCancellation cancellation, ProgressStep progress) throws IOException {
                        SnapshotFileCopier.copy(source, target, cancellation, progress);
                    }
                });
        }

        NioSnapshotStager(Path stagingBase, SpaceProbe spaceProbe, FileCopier copier) {
            this(stagingBase, spaceProbe, copier, DEFAULT_DOS_READER);
        }

        NioSnapshotStager(Path stagingBase, SpaceProbe spaceProbe, FileCopier copier,
                          DosAttributeReader dosAttributes) {
            this.stagingBase = Objects.requireNonNull(stagingBase, "stagingBase")
                .toAbsolutePath().normalize();
            this.spaceProbe = Objects.requireNonNull(spaceProbe, "spaceProbe");
            this.copier = Objects.requireNonNull(copier, "copier");
            this.dosAttributes = Objects.requireNonNull(dosAttributes, "dosAttributes");
        }

        @Override public StagedSnapshot stage(Path source) throws IOException, BackupException {
            return stage(source, new BackupCancellation());
        }

        @Override public StagedSnapshot stage(Path source,
                                              BackupCancellation cancellation)
                throws IOException, BackupException {
            return stagePlanned(source, cancellation, null);
        }

        private StagedSnapshot stagePlanned(Path source, BackupCancellation cancellation,
                com.rlcmj.worldbackup.storage.SnapshotPlan parentPlan)
                throws IOException, BackupException {
            return stagePlanned(source, cancellation, parentPlan, ProgressSink.NONE, null);
        }

        private StagedSnapshot stagePlanned(Path source, BackupCancellation cancellation,
                com.rlcmj.worldbackup.storage.SnapshotPlan parentPlan, ProgressSink progress,
                PathExclusionMatcher exclusion)
                throws IOException, BackupException {
            PathExclusionMatcher effectiveExclusion = exclusion != null ? exclusion
                : parentPlan != null ? parentPlan.getPathExclusion() : PathExclusionMatcher.NONE;
            long started = System.nanoTime();
            Objects.requireNonNull(cancellation, "cancellation").check();
            Path absolute = Objects.requireNonNull(source, "source")
                .toAbsolutePath().normalize();
            if (stagingBase.startsWith(absolute) || absolute.startsWith(stagingBase)) {
                throw new IOException("Snapshot staging directory overlaps active world");
            }
            Path stagingParent = Objects.requireNonNull(stagingBase.getParent(),
                "stagingBase parent");
            Files.createDirectories(stagingParent);
            Path resolvedParent = stagingParent.toRealPath();
            Files.createDirectories(stagingBase);
            Path resolvedBase = stagingBase.toRealPath();
            if (!resolvedBase.startsWith(resolvedParent)) {
                throw new IOException("Snapshot staging directory escapes game directory");
            }
            Path resolvedSource = absolute.toRealPath();
            if (parentPlan != null && (!resolvedSource.equals(parentPlan.getSourceWorld())
                    || !Objects.equals(parentPlan.getWorldIdentity(), Files.readAttributes(
                        resolvedSource, BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS).fileKey()))) {
                throw new IOException("Snapshot source differs from preflight world");
            }
            if (resolvedBase.startsWith(resolvedSource)
                    || resolvedSource.startsWith(resolvedBase)) {
                throw new IOException("Snapshot staging directory overlaps active world");
            }
            long housekeepingStarted = System.nanoTime();
            ProgressStep housekeeping = progress.begin(ProgressStage.CLEANUP, ProgressUnit.NONE, -1);
            sweepOrphans(resolvedBase, cancellation, dosAttributes);
            housekeeping.complete();
            long housekeepingNanos = System.nanoTime() - housekeepingStarted;
            long scanStarted = System.nanoTime();
            ProgressStep scanning = progress.begin(ProgressStage.SCAN_FILES, ProgressUnit.FILES, -1);
            SnapshotPlan plan = inspectTree(resolvedSource, cancellation, scanning, effectiveExclusion, dosAttributes);
            scanning.complete();
            long scanNanos = System.nanoTime() - scanStarted;
            SnapshotManifest inherited = new SnapshotManifest();
            List<SnapshotEntry> candidates = new ArrayList<>();
            java.util.Set<String> observed = new java.util.TreeSet<>();
            java.util.Set<String> stagedPaths = new java.util.TreeSet<>();
            SnapshotManifest previous = parentPlan != null && parentPlan.isSparse()
                ? parentPlan.getParentManifest() : new SnapshotManifest();
            if (previous.size() > 0 && hasCaseOnlyRename(previous, plan.files)) {
                // Case-only renames promote the backup to a FULL baseline, which requires all files staged.
                previous = new SnapshotManifest();
            }
            long bytes = 0L;
            for (SnapshotEntry entry : plan.files) {
                String path = entry.portablePath();
                observed.add(path);
                FileFingerprint old = previous.get(path);
                if (old != null && old.getSize() == entry.size
                        && old.getModifiedTimeMillis() == entry.modifiedMillis) {
                    inherited.put(path, old);
                } else {
                    candidates.add(entry);
                    stagedPaths.add(path);
                    bytes = saturatedAdd(bytes, entry.size);
                }
            }
            long headroom = Math.max(MINIMUM_HEADROOM, bytes / 20L);
            long required = saturatedAdd(bytes, headroom);
            DiskSpaceCheck.require("staging", resolvedBase, required,
                path -> spaceProbe.usableSpace(Files.getFileStore(path)));
            Path staged = Files.createTempDirectory(resolvedBase, "snapshot-")
                .toAbsolutePath().normalize();
            try {
                long copyStarted = System.nanoTime();
                ProgressStep copying = progress.begin(ProgressStage.STAGE_FILES, ProgressUnit.BYTES, bytes);
                copyTree(resolvedSource, staged, plan, candidates, copier, cancellation, copying, dosAttributes);
                copying.complete();
                long copyNanos = System.nanoTime() - copyStarted;
                cancellation.check();
                SnapshotMetrics metrics = new SnapshotMetrics(
                    candidates.size(), bytes, inherited.size(), plan.totalBytes - bytes,
                    housekeepingNanos, scanNanos, copyNanos, System.nanoTime() - started);
                SnapshotTimings.staged(metrics);
                return new NioStagedSnapshot(staged, metrics,
                    new SnapshotInput(staged, inherited, observed, stagedPaths, parentPlan));
            } catch (IOException | RuntimeException failure) {
                try {
                    deleteTree(staged, dosAttributes);
                } catch (IOException cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
                throw failure;
            }
        }

        StagedSnapshot stage(Path source, BackupCancellation cancellation,
                             Set<Path> protectedPaths) throws IOException, BackupException {
            return stage(source, cancellation, protectedPaths, null);
        }

        StagedSnapshot stage(Path source, BackupCancellation cancellation,
                             Set<Path> protectedPaths,
                             com.rlcmj.worldbackup.storage.SnapshotPlan plan)
                throws IOException, BackupException {
            return stage(source, cancellation, protectedPaths, plan, ProgressSink.NONE);
        }

        StagedSnapshot stage(Path source, BackupCancellation cancellation,
                Set<Path> protectedPaths, com.rlcmj.worldbackup.storage.SnapshotPlan plan,
                ProgressSink progress) throws IOException, BackupException {
            return stage(source, cancellation, protectedPaths, plan, progress, null);
        }

        StagedSnapshot stage(Path source, BackupCancellation cancellation,
                Set<Path> protectedPaths, com.rlcmj.worldbackup.storage.SnapshotPlan plan,
                ProgressSink progress, PathExclusionMatcher exclusion)
                throws IOException, BackupException {
            progress = ProgressSink.safe(progress);
            Objects.requireNonNull(protectedPaths, "protectedPaths");
            for (Path protectedPath : protectedPaths) {
                try {
                    if (PathRelations.overlaps(stagingBase,
                            Objects.requireNonNull(protectedPath, "protectedPath"))) {
                        throw new IOException("Snapshot staging directory overlaps protected path: "
                            + protectedPath);
                    }
                } catch (IOException failure) {
                    throw failure;
                } catch (RuntimeException failure) {
                    throw new IOException("Unable to validate protected snapshot path", failure);
                }
            }
            return stagePlanned(source, cancellation, plan, progress, exclusion);
        }

        private static boolean hasCaseOnlyRename(SnapshotManifest previous, List<SnapshotEntry> files) {
            Set<String> observed = new java.util.HashSet<>(files.size() * 2);
            Set<String> observedLower = new java.util.HashSet<>(files.size() * 2);
            for (SnapshotEntry entry : files) {
                String path = entry.portablePath();
                observed.add(path);
                observedLower.add(path.toLowerCase(java.util.Locale.ROOT));
            }
            for (String oldPath : previous.getFiles().keySet()) {
                if (!observed.contains(oldPath)
                        && observedLower.contains(oldPath.toLowerCase(java.util.Locale.ROOT))) {
                    return true;
                }
            }
            return false;
        }

        private static SnapshotPlan inspectTree(Path source,
                                                BackupCancellation cancellation, ProgressStep progress,
                                                PathExclusionMatcher exclusion,
                                                DosAttributeReader dosAttributes)
                throws IOException {
            PathExclusionMatcher effectiveExclusion = exclusion == null
                ? PathExclusionMatcher.NONE : exclusion;
            AtomicLong total = new AtomicLong();
            List<SnapshotEntry> directories = new ArrayList<>();
            List<SnapshotEntry> files = new ArrayList<>();
            walkTree(source, new SimpleFileVisitor<Path>() {
                @Override public FileVisitResult preVisitDirectory(Path directory,
                        BasicFileAttributes attributes) throws IOException {
                    cancellation.check();
                    requireDirectory(source, directory, attributes, dosAttributes);
                    if (!directory.equals(source)) {
                        String relDir = SnapshotManifest.normalizePath(
                            source.relativize(directory).toString());
                        if (effectiveExclusion.isDirectoryExcluded(relDir)) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                    }
                    directories.add(SnapshotEntry.capture(source, directory, attributes, dosAttributes));
                    return FileVisitResult.CONTINUE;
                }

                @Override public FileVisitResult visitFile(Path file,
                        BasicFileAttributes attributes) throws IOException {
                    cancellation.check();
                    requireRegularFile(source, file, attributes, dosAttributes);
                    String relFile = SnapshotManifest.normalizePath(
                        source.relativize(file).toString());
                    if ("session.lock".equals(relFile) || effectiveExclusion.isExcluded(relFile)) {
                        return FileVisitResult.CONTINUE;
                    }
                    SnapshotEntry entry = SnapshotEntry.capture(source, file, attributes, dosAttributes);
                    long current = total.get();
                    if (Long.MAX_VALUE - current < entry.size) {
                        throw new IOException("World snapshot size overflow");
                    }
                    total.set(current + entry.size);
                    files.add(entry);
                    progress.advance(1);
                    return FileVisitResult.CONTINUE;
                }
            });
            Comparator<SnapshotEntry> byPortablePath = Comparator.comparing(
                entry -> entry.relative.toString().replace('\\', '/'));
            directories.sort(byPortablePath);
            files.sort(byPortablePath);
            return new SnapshotPlan(directories, files, total.get());
        }

        private static void copyTree(Path source, Path target, SnapshotPlan plan,
                                     List<SnapshotEntry> candidates,
                                     FileCopier copier,
                                     BackupCancellation cancellation, ProgressStep progress,
                                     DosAttributeReader dosAttributes)
                throws IOException {
            for (SnapshotEntry entry : plan.directories) {
                cancellation.check();
                Path directory = source.resolve(entry.relative);
                entry.verifyDirectory(source, directory, dosAttributes);
                if (!entry.relative.toString().isEmpty()) {
                    Files.createDirectory(target.resolve(entry.relative));
                }
            }
            long completedBytes = 0L;
            for (SnapshotEntry entry : candidates) {
                cancellation.check();
                Path file = source.resolve(entry.relative);
                entry.verifyFile(source, file, dosAttributes);
                Path destination = target.resolve(entry.relative);
                copier.copy(file, destination, cancellation, progress);
                cancellation.check();
                entry.verifyFile(source, file, dosAttributes);
                Files.setLastModifiedTime(destination, entry.modifiedTime);
                BasicFileAttributes destinationAttributes = Files.readAttributes(
                    destination, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!destinationAttributes.isRegularFile()
                        || destinationAttributes.size() != entry.size) {
                    throw new IOException("Incomplete world snapshot copy: " + file);
                }
                // The inventory already established this size. Custom copiers report at
                // completed file boundaries; streaming copiers have advanced these bytes.
                completedBytes = saturatedAdd(completedBytes, entry.size);
                progress.set(completedBytes);
            }
            // Unchanged source paths must remain the exact files observed while saving was paused.
            // Verify directories too so ancestor replacements and inventory changes cannot hide.
            for (SnapshotEntry entry : plan.directories) {
                cancellation.check();
                entry.verifyDirectory(source, source.resolve(entry.relative), dosAttributes);
            }
            for (SnapshotEntry entry : plan.files) {
                cancellation.check();
                entry.verifyFile(source, source.resolve(entry.relative), dosAttributes);
            }
        }

        private static void copyFile(Path source, Path target,
                                     BackupCancellation cancellation)
                throws IOException {
            SnapshotFileCopier.copy(source, target, cancellation);
        }

        private static void sweepOrphans(Path base, BackupCancellation cancellation,
                                         DosAttributeReader dosAttributes)
                throws IOException {
            try (java.nio.file.DirectoryStream<Path> entries = Files.newDirectoryStream(base,
                    "snapshot-*")) {
                for (Path entry : entries) {
                    cancellation.check();
                    BasicFileAttributes attributes = Files.readAttributes(entry,
                        BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (!attributes.isDirectory() || attributes.isOther()
                            || attributes.isSymbolicLink()
                            || isWindowsReparsePoint(entry, dosAttributes)) {
                        continue;
                    }
                    Path followed = entry.toRealPath();
                    Path notFollowed = entry.toRealPath(LinkOption.NOFOLLOW_LINKS);
                    if (!followed.equals(notFollowed) || !followed.startsWith(base)) {
                        continue;
                    }
                    deleteTree(entry, dosAttributes);
                }
            }
        }

        private static void walkTree(Path source, SimpleFileVisitor<Path> visitor)
                throws IOException {
            Files.walkFileTree(source, EnumSet.noneOf(FileVisitOption.class),
                Integer.MAX_VALUE, visitor);
        }

        private static void requireDirectory(Path source, Path path,
                                             BasicFileAttributes attributes,
                                             DosAttributeReader dosAttributes)
                throws IOException {
            if (!attributes.isDirectory() || attributes.isOther() || attributes.isSymbolicLink()
                    || isWindowsReparsePoint(path, dosAttributes)) {
                throw new IOException("Unsupported world snapshot directory: " + path);
            }
            requireContainedRealPath(source, path);
        }

        private static void requireRegularFile(Path source, Path path,
                                               BasicFileAttributes attributes,
                                               DosAttributeReader dosAttributes)
                throws IOException {
            if (!attributes.isRegularFile() || attributes.isOther() || attributes.isSymbolicLink()
                    || isWindowsReparsePoint(path, dosAttributes)) {
                throw new IOException("Unsupported world snapshot entry: " + path);
            }
            requireContainedRealPath(source, path);
        }

        private static void requireContainedRealPath(Path source, Path path)
                throws IOException {
            Path followed = path.toRealPath();
            // source is canonical and children come from walkFileTree or source.resolve.
            // Their absolute lexical spelling is already rooted in that canonical tree.
            // Comparing it with the followed path detects ancestor junction replacements
            // without repeating an expensive component-by-component NOFOLLOW realpath.
            Path expected = path.toAbsolutePath().normalize();
            if (!followed.startsWith(source) || !followed.equals(expected)) {
                throw new IOException("World snapshot entry escapes source: " + path);
            }
        }

        private static long saturatedAdd(long left, long right) {
            return Long.MAX_VALUE - left < right ? Long.MAX_VALUE : left + right;
        }

        private static final class SnapshotPlan {
            private final List<SnapshotEntry> directories;
            private final List<SnapshotEntry> files;
            private final long totalBytes;

            private SnapshotPlan(List<SnapshotEntry> directories,
                                 List<SnapshotEntry> files, long totalBytes) {
                this.directories = directories;
                this.files = files;
                this.totalBytes = totalBytes;
            }
        }

        private static final class SnapshotEntry {
            private final Path relative;
            private final Object fileKey;
            private final long size;
            private final long modifiedMillis;
            private final java.nio.file.attribute.FileTime modifiedTime;

            private SnapshotEntry(Path relative, Object fileKey, long size,
                                  java.nio.file.attribute.FileTime modifiedTime) {
                this.relative = relative;
                this.fileKey = fileKey;
                this.size = size;
                this.modifiedTime = modifiedTime;
                this.modifiedMillis = modifiedTime.toMillis();
            }

            private static SnapshotEntry capture(Path source, Path path,
                                                 BasicFileAttributes enumerated)
                    throws IOException {
                return capture(source, path, enumerated, DEFAULT_DOS_READER);
            }

            private static SnapshotEntry capture(Path source, Path path,
                                                 BasicFileAttributes enumerated,
                                                 DosAttributeReader dosAttributes)
                    throws IOException {
                // Windows tree walking can supply cached FindData attributes. Establish
                // the observation using the same fresh NOFOLLOW query as later checks.
                BasicFileAttributes current = Files.readAttributes(path,
                    BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (enumerated.isDirectory()) {
                    requireDirectory(source, path, current, dosAttributes);
                } else {
                    requireRegularFile(source, path, current, dosAttributes);
                }
                Object enumeratedKey = enumerated.fileKey();
                Object currentKey = current.fileKey();
                boolean identityChanged = enumeratedKey != null && currentKey != null
                    ? !enumeratedKey.equals(currentKey)
                    : !enumerated.creationTime().equals(current.creationTime());
                if (identityChanged) {
                    throw new IOException("World entry replaced since enumeration: " + path);
                }
                return new SnapshotEntry(source.relativize(path), current.fileKey(),
                    current.size(), current.lastModifiedTime());
            }

            private String portablePath() {
                return SnapshotManifest.normalizePath(relative.toString());
            }

            private void verifyDirectory(Path source, Path path) throws IOException {
                verifyDirectory(source, path, DEFAULT_DOS_READER);
            }

            private void verifyDirectory(Path source, Path path, DosAttributeReader dosAttributes)
                    throws IOException {
                BasicFileAttributes current = Files.readAttributes(path,
                    BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                requireDirectory(source, path, current, dosAttributes);
                verifyFileKey(path, current);
                if (!modifiedTime.equals(current.lastModifiedTime())) {
                    throw new IOException("World directory changed while staging snapshot: " + path
                        + " (observed " + modifiedTime + ", current "
                        + current.lastModifiedTime() + ")");
                }
            }

            private void verifyFile(Path source, Path path) throws IOException {
                verifyFile(source, path, DEFAULT_DOS_READER);
            }

            private void verifyFile(Path source, Path path, DosAttributeReader dosAttributes)
                    throws IOException {
                BasicFileAttributes current = Files.readAttributes(path,
                    BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                requireRegularFile(source, path, current, dosAttributes);
                verifyFileKey(path, current);
                if (size != current.size()
                        || modifiedMillis != current.lastModifiedTime().toMillis()) {
                    throw new IOException("World changed while staging snapshot: " + path);
                }
            }

            private void verifyFileKey(Path path, BasicFileAttributes current)
                    throws IOException {
                Object currentKey = current.fileKey();
                boolean keyChanged = fileKey != null && currentKey != null
                    && !fileKey.equals(currentKey);
                if (keyChanged) {
                    throw new IOException("World changed while staging snapshot: " + path);
                }
            }
        }
    }

    interface SpaceProbe { long usableSpace(FileStore store) throws IOException; }
    interface FileCopier {
        void copy(Path source, Path target) throws IOException;
        default void copy(Path source, Path target, BackupCancellation cancellation)
                throws IOException {
            cancellation.check();
            copy(source, target);
            cancellation.check();
        }
        default void copy(Path source, Path target, BackupCancellation cancellation,
                          ProgressStep progress) throws IOException {
            copy(source, target, cancellation);
        }
    }

    private static final class NioStagedSnapshot implements StagedSnapshot {
        private final Path root;
        private final SnapshotMetrics metrics;
        private final SnapshotInput input;

        private NioStagedSnapshot(Path root, SnapshotMetrics metrics, SnapshotInput input) {
            this.root = root;
            this.metrics = metrics;
            this.input = input;
        }
        @Override public Path root() { return root; }
        @Override public SnapshotMetrics metrics() { return metrics; }
        @Override public SnapshotInput input() { return input; }
        @Override public void close() throws IOException { deleteTree(root); }
    }

    @FunctionalInterface
    interface DosAttributeReader {
        Object read(Path path) throws IOException;
    }

    private static final int WINDOWS_REPARSE_POINT = 0x400;
    private static final DosAttributeReader DEFAULT_DOS_READER = path ->
        Files.getAttribute(path, "dos:attributes", LinkOption.NOFOLLOW_LINKS);

    private static boolean isWindowsReparsePoint(Path node, DosAttributeReader reader)
            throws IOException {
        try {
            Object flags = reader.read(node);
            if (!(flags instanceof Number)) {
                return true;
            }
            return (((Number) flags).intValue() & WINDOWS_REPARSE_POINT) != 0;
        } catch (UnsupportedOperationException unsupported) {
            return false;
        }
    }

    private static void deleteTree(Path root) throws IOException {
        deleteTree(root, DEFAULT_DOS_READER);
    }

    static void deleteTree(Path root, DosAttributeReader dosAttributes) throws IOException {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return;
        Path absoluteRoot = root.toAbsolutePath().normalize();
        BasicFileAttributes rootAttrs = Files.readAttributes(absoluteRoot,
            BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (rootAttrs.isSymbolicLink() || rootAttrs.isOther()
                || Files.isSymbolicLink(absoluteRoot)
                || isWindowsReparsePoint(absoluteRoot, dosAttributes)
                || !absoluteRoot.equals(absoluteRoot.toRealPath())) {
            Files.deleteIfExists(absoluteRoot);
            return;
        }
        Files.walkFileTree(absoluteRoot, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult preVisitDirectory(Path directory,
                    BasicFileAttributes attributes) throws IOException {
                Path absolute = directory.toAbsolutePath().normalize();
                if (!absolute.equals(absoluteRoot)) {
                    if (attributes.isSymbolicLink() || attributes.isOther()
                            || Files.isSymbolicLink(absolute)
                            || isWindowsReparsePoint(absolute, dosAttributes)) {
                        Files.deleteIfExists(absolute);
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    Path real = absolute.toRealPath();
                    if (!absolute.equals(real) || !real.startsWith(absoluteRoot)) {
                        Files.deleteIfExists(absolute);
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                }
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult visitFile(Path file,
                    BasicFileAttributes attributes) throws IOException {
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult postVisitDirectory(Path directory,
                    IOException failure) throws IOException {
                if (failure != null) throw failure;
                Files.deleteIfExists(directory);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
