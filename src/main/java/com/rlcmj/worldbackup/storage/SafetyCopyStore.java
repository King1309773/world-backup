package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.DiskSpaceCheck;
import com.rlcmj.worldbackup.core.FileFingerprint;
import com.rlcmj.worldbackup.core.PortablePaths;
import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.SnapshotManifest;
import com.rlcmj.worldbackup.progress.ProgressSink;
import com.rlcmj.worldbackup.progress.ProgressStage;
import com.rlcmj.worldbackup.progress.ProgressStep;
import com.rlcmj.worldbackup.progress.ProgressUnit;
import org.apache.logging.log4j.LogManager;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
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
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.locks.Lock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.UUID;
import java.util.Objects;

public final class SafetyCopyStore {
    private static final int WINDOWS_REPARSE_POINT = 0x400;
    private static final DateTimeFormatter SAFETY_TIMESTAMP = DateTimeFormatter
        .ofPattern("uuuuMMdd-HHmmss-SSS", Locale.ROOT)
        .withResolverStyle(ResolverStyle.STRICT);
    private final DosAttributeReader dosAttributes;
    private final BeforeCommit beforeCommit;
    private final IdSource ids;
    private final BackupRestorer.MoveOperations moves;
    private final BackupRestorer.Clock clock;

    interface DosAttributeReader {
        Object read(Path path) throws IOException;
    }

    interface BeforeCommit { void run(Path target) throws IOException; }
    interface IdSource { String next(); }

    private static final class DirectoryAnchor {
        private final Path realPath;
        private final Object fileKey;
        private final java.nio.file.attribute.FileTime creationTime;
        private DirectoryAnchor(Path realPath, Object fileKey,
                                java.nio.file.attribute.FileTime creationTime) {
            this.realPath = realPath;
            this.fileKey = fileKey;
            this.creationTime = creationTime;
        }
    }

    public SafetyCopyStore() {
        this(path -> Files.getAttribute(path, "dos:attributes",
            LinkOption.NOFOLLOW_LINKS), target -> { }, () -> UUID.randomUUID().toString());
    }

    SafetyCopyStore(DosAttributeReader dosAttributes) {
        this(dosAttributes, target -> { }, () -> UUID.randomUUID().toString());
    }

    SafetyCopyStore(DosAttributeReader dosAttributes, BeforeCommit beforeCommit,
                    IdSource ids) {
        this(dosAttributes, beforeCommit, ids,
            (src, dst, opts) -> Files.move(src, dst, opts), System::currentTimeMillis);
    }

    SafetyCopyStore(DosAttributeReader dosAttributes, BeforeCommit beforeCommit,
                    IdSource ids, BackupRestorer.MoveOperations moves,
                    BackupRestorer.Clock clock) {
        this.dosAttributes = Objects.requireNonNull(dosAttributes, "dosAttributes");
        this.beforeCommit = Objects.requireNonNull(beforeCommit, "beforeCommit");
        this.ids = Objects.requireNonNull(ids, "ids");
        this.moves = Objects.requireNonNull(moves, "moves");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public List<Path> list(Path gameDir, String worldId) throws BackupException {
        return list(gameDir, worldId, new BackupCancellation(), ProgressSink.NONE);
    }

    public Path prepareDirectoryToOpen(Path gameDir) throws BackupException {
        if (gameDir == null) {
            throw unsafe(null);
        }
        Path root = root(gameDir);
        try {
            Path normalizedGame = gameDir.toAbsolutePath().normalize();
            BasicFileAttributes gameAttr = Files.readAttributes(normalizedGame,
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!gameAttr.isDirectory() || gameAttr.isOther() || Files.isSymbolicLink(normalizedGame)
                    || isWindowsReparsePoint(normalizedGame)
                    || !normalizedGame.equals(normalizedGame.toRealPath())) {
                throw new IOException("unsafe game directory");
            }
            if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectory(root);
            }
            requireSafetyRoot(gameDir, root);
            return root.toRealPath();
        } catch (BackupException failure) {
            throw failure;
        } catch (IOException | RuntimeException failure) {
            throw unsafe(failure);
        }
    }

    public List<Path> list(Path gameDir, String worldId, BackupCancellation cancellation,
                           ProgressSink progress) throws BackupException {
        Objects.requireNonNull(cancellation, "cancellation");
        ProgressStep listed = ProgressSink.safe(progress).begin(
            ProgressStage.READ_SAFETY_COPIES, ProgressUnit.BACKUPS, -1);
        checkCancellation(cancellation);
        Path root = root(gameDir);
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            listed.complete();
            return Collections.emptyList();
        }
        requireSafetyRoot(gameDir, root);
        String safeWorld = safeBasename(worldId);
        List<Path> result = new ArrayList<>();
        try (DirectoryStream<Path> children = Files.newDirectoryStream(root)) {
            for (Path child : children) {
                checkCancellation(cancellation);
                if (isSafetyName(safeWorld, child.getFileName().toString())) {
                    requireDirectSafeDirectory(root, child);
                    result.add(child.toAbsolutePath().normalize());
                    listed.advance(1);
                }
            }
        } catch (BackupException failure) {
            throw failure;
        } catch (IOException | RuntimeException failure) {
            throw unsafe(failure);
        }
        result.sort(Comparator.comparing((Path value) -> value.getFileName().toString())
            .reversed());
        checkCancellation(cancellation);
        listed.complete();
        return Collections.unmodifiableList(result);
    }

    /**
     * Parses the UTC creation timestamp embedded in a managed safety copy directory name,
     * returning epoch milliseconds or {@code -1L} if the name is not a valid safety copy name.
     */
    public static long parseTimestampMillis(String worldId, String copyName) {
        if (worldId == null || copyName == null) {
            return -1L;
        }
        String safeWorld;
        try {
            safeWorld = PortablePaths.requireSafeBasename(worldId);
        } catch (RuntimeException invalid) {
            return -1L;
        }
        Matcher match = Pattern.compile("^" + Pattern.quote(safeWorld)
            + "-([0-9]{8}-[0-9]{6}-[0-9]{3})(?:-[1-9][0-9]{0,2})?$")
            .matcher(copyName);
        if (!match.matches()) {
            return -1L;
        }
        try {
            return LocalDateTime.parse(match.group(1), SAFETY_TIMESTAMP)
                .toInstant(ZoneOffset.UTC).toEpochMilli();
        } catch (DateTimeParseException invalidTimestamp) {
            return -1L;
        }
    }

    /**
     * Measures total regular-file disk bytes for each listed safety copy without following
     * symbolic links or Windows reparse points. Per-copy unreadable/unsafe trees return {@code -1L}
     * without failing unrelated copies; cancellation propagates immediately.
     */
    public Map<String, Long> measureSizes(Path gameDir, String worldId, List<Path> copies,
                                          BackupCancellation cancellation) throws BackupException {
        return measureSizes(gameDir, worldId, copies, cancellation, null);
    }

    /**
     * Incrementally measures total regular-file disk bytes for each listed safety copy without
     * following symbolic links or Windows reparse points, invoking {@code onMeasured} with an
     * immutable snapshot of measured sizes so far after each copy completes.
     */
    public Map<String, Long> measureSizes(Path gameDir, String worldId, List<Path> copies,
                                          BackupCancellation cancellation,
                                          java.util.function.Consumer<Map<String, Long>> onMeasured)
            throws BackupException {
        Objects.requireNonNull(cancellation, "cancellation");
        checkCancellation(cancellation);
        if (copies == null || copies.isEmpty()) {
            return Collections.emptyMap();
        }
        Path safetyRoot = root(gameDir);
        if (!Files.exists(safetyRoot, LinkOption.NOFOLLOW_LINKS)) {
            return Collections.emptyMap();
        }
        requireSafetyRoot(gameDir, safetyRoot);
        String safeWorld = safeBasename(worldId);
        Path realRoot;
        try {
            realRoot = safetyRoot.toRealPath();
        } catch (IOException failure) {
            throw unsafe(failure);
        }
        Map<String, Long> sizes = new java.util.LinkedHashMap<>();
        for (Path copy : copies) {
            checkCancellation(cancellation);
            if (copy == null || copy.getFileName() == null) {
                continue;
            }
            String name = copy.getFileName().toString();
            if (!isSafetyName(safeWorld, name)) {
                sizes.put(name, -1L);
            } else {
                Path candidate = safetyRoot.resolve(name).toAbsolutePath().normalize();
                if (!candidate.getParent().equals(safetyRoot)) {
                    sizes.put(name, -1L);
                } else {
                    sizes.put(name, measureSingleCopySize(safetyRoot, realRoot, candidate, cancellation));
                }
            }
            if (onMeasured != null) {
                onMeasured.accept(Collections.unmodifiableMap(new java.util.LinkedHashMap<>(sizes)));
            }
        }
        return Collections.unmodifiableMap(sizes);
    }

    private long measureSingleCopySize(Path safetyRoot, Path realRoot, Path candidate,
                                       BackupCancellation cancellation) throws BackupException {
        final long[] total = { 0L };
        try {
            requireDirectSafeDirectory(safetyRoot, candidate);
            Path realCopy = candidate.toRealPath();
            if (!realCopy.startsWith(realRoot) || realCopy.equals(realRoot)) {
                return -1L;
            }
            Files.walkFileTree(candidate, java.util.EnumSet.noneOf(java.nio.file.FileVisitOption.class),
                Integer.MAX_VALUE, new SimpleFileVisitor<Path>() {
                    @Override public FileVisitResult preVisitDirectory(Path dir,
                            BasicFileAttributes attrs) throws IOException {
                        cancellation.check();
                        validateEntry(dir, attrs, realRoot, realCopy, true);
                        return FileVisitResult.CONTINUE;
                    }

                    @Override public FileVisitResult visitFile(Path file,
                            BasicFileAttributes attrs) throws IOException {
                        cancellation.check();
                        validateEntry(file, attrs, realRoot, realCopy, false);
                        long sz = attrs.size();
                        total[0] = Long.MAX_VALUE - total[0] < sz ? Long.MAX_VALUE : total[0] + sz;
                        return FileVisitResult.CONTINUE;
                    }

                    @Override public FileVisitResult visitFileFailed(Path file, IOException exc)
                            throws IOException {
                        throw exc;
                    }
                });
            return total[0];
        } catch (java.io.InterruptedIOException interrupted) {
            throw new BackupException("worldbackup.error.cancelled", interrupted);
        } catch (BackupException failure) {
            if ("worldbackup.error.cancelled".equals(failure.getTranslationKey())) {
                throw failure;
            }
            return -1L;
        } catch (IOException | RuntimeException failure) {
            return -1L;
        }
    }

    private static void checkCancellation(BackupCancellation cancellation) throws BackupException {
        try { cancellation.check(); }
        catch (java.io.InterruptedIOException failure) {
            throw new BackupException("worldbackup.error.cancelled", failure);
        }
    }

    /**
     * Transactionally restores a pre-restore safety copy back into {@code savesDir/<worldId>}
     * without mutating the source safety copy: stages and verifies a fresh copy under
     * {@code worldbackup-tmp}, then uses {@link OverwriteRestoreTransaction} to protect the
     * current world into a new safety copy before atomically swapping the restored copy in.
     */
    public Path restore(Path gameDir, Path savesDir, String worldId, Path repository,
                        String copyName, ProgressSink progress) throws BackupException {
        Objects.requireNonNull(gameDir, "gameDir");
        Objects.requireNonNull(savesDir, "savesDir");
        ProgressSink sink = ProgressSink.safe(progress);
        String safeWorld = safeBasename(worldId);
        String safeName = safeBasename(copyName);
        if (!isSafetyName(safeWorld, safeName)) {
            throw unsafe(null);
        }

        Path lockTarget = repository != null ? repository : savesDir.resolve(safeWorld);
        Lock repoLock = RepositoryLocks.writeLock(lockTarget);
        repoLock.lock();
        RestoreMetrics metrics = RestoreMetrics.start(RestoreMetrics.DEFAULT);
        Path temporary = null;
        BasicFileAttributes tempIdentity = null;
        boolean preserveTemporary = false;
        BackupException primaryFailure = null;
        boolean succeeded = false;
        try {
            ProgressStep validation = sink.begin(ProgressStage.RESTORE_VALIDATE, ProgressUnit.NONE, -1);
            Path game = RestoredTreeVerifier.requireDirectory(gameDir);
            Path saves = RestoredTreeVerifier.requireDirectory(savesDir);
            if (!saves.startsWith(game)) {
                throw RestoredTreeVerifier.pathEscape(savesDir);
            }
            Path world = saves.resolve(safeWorld).normalize();
            RestoredTreeVerifier.requireDirectChild(saves, world, safeWorld);
            RestoredTreeVerifier.validateWorldTarget(world);

            Path safetyRoot = root(game);
            requireSafetyRoot(game, safetyRoot);
            DirectoryAnchor rootAnchor = captureDirectory(safetyRoot);
            Path source = safetyRoot.resolve(safeName).toAbsolutePath().normalize();
            if (!source.getParent().equals(safetyRoot)
                    || !Files.exists(source, LinkOption.NOFOLLOW_LINKS)) {
                throw unsafe(null);
            }
            requireDirectSafeDirectory(safetyRoot, source);
            DirectoryAnchor sourceAnchor = captureDirectory(source);
            validateTree(safetyRoot, source, rootAnchor.realPath, sourceAnchor.realPath);

            SnapshotManifest manifest;
            try {
                manifest = new SnapshotScanner().scan(source, null, null,
                    new BackupCancellation(), ProgressSink.NONE);
            } catch (java.io.InterruptedIOException interrupted) {
                throw new BackupException("worldbackup.error.cancelled", interrupted);
            }
            validateSafetyLevelData(source, sourceAnchor, manifest);
            requireSameDirectory(safetyRoot, rootAnchor);
            requireSameDirectory(source, sourceAnchor);
            validation.complete();

            Path temporaryRoot = RestoredTreeVerifier.createSafeDirectory(game, "worldbackup-tmp");
            DiskSpaceCheck.require("restore", temporaryRoot,
                RestoreChainPlanner.restorePayloadBytes(manifest));
            temporary = createStagingDirectory(temporaryRoot, safeWorld);
            tempIdentity = Files.readAttributes(temporary,
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);

            copySafetyTreeToStaging(source, sourceAnchor, temporary, tempIdentity, manifest, sink);
            RestoredTreeVerifier.verifyMeasuredTree(temporary, manifest, sink,
                ProgressStage.RESTORE_VERIFY_TEMP, metrics);

            OverwriteRestoreTransaction transaction = new OverwriteRestoreTransaction(moves, clock);
            Path restored = transaction.swap(game, world, temporary, safeWorld, manifest, sink, metrics);
            temporary = null;
            succeeded = true;
            return restored;
        } catch (BackupException failure) {
            preserveTemporary = "worldbackup.error.restore_rollback".equals(
                failure.getTranslationKey());
            primaryFailure = failure;
            throw failure;
        } catch (IOException | RuntimeException failure) {
            BackupException wrapped = new BackupException("worldbackup.error.restore_swap", failure);
            primaryFailure = wrapped;
            throw wrapped;
        } finally {
            metrics.finish(succeeded);
            if (temporary != null && preserveTemporary) {
                if (Files.exists(temporary, LinkOption.NOFOLLOW_LINKS)) {
                    LogManager.getLogger("World Backup").warn(
                        "Safety copy restore rollback failed; verified staged copy retained at {}",
                        temporary);
                }
            } else if (temporary != null) {
                try (RestoreMetrics.Attempt cleanup = metrics.begin(RestoreMetrics.Phase.CLEANUP)) {
                    if (Files.exists(temporary, LinkOption.NOFOLLOW_LINKS)) {
                        if (tempIdentity == null) throw RestoredTreeVerifier.pathEscape(temporary);
                        RestoredTreeVerifier.requireSameDirectory(temporary, tempIdentity);
                        RestoredTreeVerifier.deleteTree(temporary);
                    }
                    cleanup.succeed();
                } catch (BackupException | IOException | RuntimeException cleanupFailure) {
                    if (primaryFailure != null) {
                        primaryFailure.addSuppressed(cleanupFailure);
                    }
                    LogManager.getLogger("World Backup").warn(
                        "Failed cleaning up safety restore staging directory {}", temporary, cleanupFailure);
                }
            }
            repoLock.unlock();
        }
    }

    private void validateSafetyLevelData(Path source, DirectoryAnchor sourceAnchor,
                                         SnapshotManifest manifest) throws BackupException {
        FileFingerprint levelFp = manifest.get(NewWorldLevelData.FILE);
        if (levelFp == null || levelFp.getSize() <= 0L
                || levelFp.getSize() > NewWorldLevelData.maxNbtBytes()) {
            throw new BackupException("worldbackup.error.safety_level_data");
        }
        Path levelFile = source.resolve(NewWorldLevelData.FILE).normalize();
        if (!levelFile.getParent().equals(source)) {
            throw unsafe(null);
        }
        try {
            BasicFileAttributes attr = Files.readAttributes(levelFile,
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attr.isRegularFile() || attr.isOther() || attr.isSymbolicLink()
                    || isWindowsReparsePoint(levelFile)
                    || !levelFile.toRealPath().startsWith(sourceAnchor.realPath)) {
                throw unsafe(null);
            }
            try (InputStream in = Files.newInputStream(levelFile,
                    StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                net.minecraft.nbt.NBTTagCompound root = NewWorldLevelData.readBoundedGzipNbt(
                    in, NewWorldLevelData.maxNbtBytes());
                if (root == null || !root.hasKey("Data", net.minecraftforge.common.util.Constants.NBT.TAG_COMPOUND)) {
                    throw new BackupException("worldbackup.error.safety_level_data");
                }
            }
        } catch (BackupException failure) {
            throw failure;
        } catch (IOException | RuntimeException failure) {
            throw new BackupException("worldbackup.error.safety_level_data", failure);
        }
    }

    private Path createStagingDirectory(Path temporaryRoot, String safeWorld)
            throws BackupException, IOException {
        for (int attempt = 0; attempt < 100; attempt++) {
            String suffix = safeBasename(ids.next());
            Path candidate = temporaryRoot.resolve(safeWorld + "-safety-" + suffix).normalize();
            RestoredTreeVerifier.requireDirectChild(temporaryRoot, candidate, suffix);
            try {
                Files.createDirectory(candidate);
                try {
                    RestoredTreeVerifier.requireSameDirectory(temporaryRoot);
                    RestoredTreeVerifier.requireSameDirectory(candidate);
                    return candidate;
                } catch (BackupException unsafeDir) {
                    RestoredTreeVerifier.deleteTree(candidate);
                    throw unsafeDir;
                }
            } catch (FileAlreadyExistsException collision) {
                // Retry on collision.
            }
        }
        throw new BackupException("worldbackup.error.restore_swap");
    }

    private void copySafetyTreeToStaging(Path source, DirectoryAnchor sourceAnchor,
                                         Path temporary, BasicFileAttributes tempIdentity,
                                         SnapshotManifest manifest, ProgressSink progress)
            throws BackupException, IOException {
        ProgressStep rebuilt = progress.begin(ProgressStage.RESTORE_REBUILD, ProgressUnit.FILES,
            manifest.getFiles().size());
        byte[] buffer = new byte[65536];
        for (Map.Entry<String, FileFingerprint> entry : manifest.getFiles().entrySet()) {
            String relative = entry.getKey();
            if (RestoreChainPlanner.SESSION_LOCK.equals(relative)) {
                rebuilt.advance(1);
                continue;
            }
            requireSameDirectory(source, sourceAnchor);
            RestoredTreeVerifier.requireSameDirectory(temporary, tempIdentity);
            Path srcFile = source.resolve(relative).normalize();
            Path dstFile = temporary.resolve(relative).normalize();
            if (!srcFile.startsWith(source) || !dstFile.startsWith(temporary)) {
                throw unsafe(null);
            }
            BasicFileAttributes srcAttr = Files.readAttributes(srcFile,
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!srcAttr.isRegularFile() || srcAttr.isOther() || srcAttr.isSymbolicLink()
                    || isWindowsReparsePoint(srcFile)
                    || !srcFile.toRealPath().equals(srcFile)
                    || !srcFile.toRealPath().startsWith(sourceAnchor.realPath)) {
                throw unsafe(null);
            }
            Path dstParent = dstFile.getParent();
            if (dstParent != null && !dstParent.equals(temporary)) {
                ensureSafeStagingParent(temporary, dstParent);
            }
            try (InputStream in = Files.newInputStream(srcFile,
                    StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
                 OutputStream out = Files.newOutputStream(dstFile,
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS)) {
                int n;
                while ((n = in.read(buffer)) != -1) {
                    out.write(buffer, 0, n);
                }
            }
            BasicFileAttributes srcAfter = Files.readAttributes(srcFile,
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!srcAfter.isRegularFile() || srcAfter.isOther() || srcAfter.isSymbolicLink()
                    || isWindowsReparsePoint(srcFile)
                    || srcAfter.size() != srcAttr.size()
                    || !srcAfter.lastModifiedTime().equals(srcAttr.lastModifiedTime())
                    || (srcAttr.fileKey() != null && srcAfter.fileKey() != null
                        && !srcAttr.fileKey().equals(srcAfter.fileKey()))) {
                throw new IOException("Safety copy source changed while staging: " + relative);
            }
            rebuilt.advance(1);
        }
        Files.deleteIfExists(temporary.resolve(RestoreChainPlanner.SESSION_LOCK));
        rebuilt.complete();
        RestoredTreeVerifier.requireSameDirectory(temporary, tempIdentity);
    }

    void ensureSafeStagingParent(Path temporaryRoot, Path dstParent)
            throws BackupException, IOException {
        Path normalizedRoot = temporaryRoot.toAbsolutePath().normalize();
        Path normalizedParent = dstParent.toAbsolutePath().normalize();
        if (!normalizedParent.startsWith(normalizedRoot)) {
            throw unsafe(null);
        }
        Path current = normalizedRoot;
        Path relative = normalizedRoot.relativize(normalizedParent);
        for (Path segment : relative) {
            current = current.resolve(segment).normalize();
            if (!current.getParent().equals(current.getParent().toAbsolutePath().normalize())
                    || !current.startsWith(normalizedRoot)) {
                throw unsafe(null);
            }
            BasicFileAttributes attr;
            try {
                attr = Files.readAttributes(current, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            } catch (NoSuchFileException missing) {
                try {
                    Files.createDirectory(current);
                } catch (FileAlreadyExistsException raced) {
                    // Validated immediately below without following links or reparse points.
                }
                attr = Files.readAttributes(current, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            }
            if (!attr.isDirectory() || attr.isOther() || attr.isSymbolicLink()
                    || isWindowsReparsePoint(current)
                    || !current.toRealPath().equals(current)) {
                throw unsafe(null);
            }
        }
    }

    public void delete(Path gameDir, String worldId, String copyName) throws BackupException {
        String safeWorld = safeBasename(worldId);
        String safeName = safeBasename(copyName);
        if (!isSafetyName(safeWorld, safeName)) throw unsafe(null);
        Path root = root(gameDir);
        Lock safetyLock = RepositoryLocks.writeLock(root);
        safetyLock.lock();
        try {
            deleteLocked(gameDir, safeWorld, safeName, root);
        } finally {
            safetyLock.unlock();
        }
    }

    private void deleteLocked(Path gameDir, String safeWorld, String safeName, Path root)
            throws BackupException {
        requireSafetyRoot(gameDir, root);
        DirectoryAnchor rootAnchor = captureDirectory(root);
        Path target = root.resolve(safeName).toAbsolutePath().normalize();
        if (!target.getParent().equals(root) || !Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw unsafe(null);
        }
        requireDirectSafeDirectory(root, target);
        DirectoryAnchor targetAnchor = captureDirectory(target);
        validateTree(root, target, rootAnchor.realPath, targetAnchor.realPath);
        Path quarantine = root.resolve(".deleting-" + safeWorld + "-" + safeBasename(ids.next()))
            .toAbsolutePath().normalize();
        boolean moved = false;
        List<Path> entries;
        DirectoryAnchor quarantineAnchor = null;
        try {
            beforeCommit.run(target);
            // Commit point: re-check the direct child immediately before an atomic rename.
            // Java 8 on Windows has no usable SecureDirectoryStream, so hostile nested
            // swaps cannot be eliminated entirely; isolation plus per-node checks keeps
            // the remaining race window small and never follows a detected reparse point.
            requireSafetyRoot(gameDir, root);
            requireSameDirectory(root, rootAnchor);
            requireDirectSafeDirectory(root, target);
            requireSameDirectory(target, targetAnchor);
            if (!quarantine.getParent().equals(root)
                    || Files.exists(quarantine, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("unsafe quarantine path");
            }
            Files.move(target, quarantine, StandardCopyOption.ATOMIC_MOVE);
            moved = true;
            requireSameDirectory(root, rootAnchor);
            quarantineAnchor = captureDirectory(quarantine);
            if (!quarantineAnchor.realPath.getParent().equals(rootAnchor.realPath)) {
                throw new IOException("quarantine escaped root");
            }
            entries = validateTree(root, quarantine, rootAnchor.realPath,
                quarantineAnchor.realPath);
        } catch (BackupException failure) {
            if (moved) rollbackQuarantine(root, rootAnchor, quarantine, target, failure);
            throw failure;
        } catch (IOException | RuntimeException failure) {
            BackupException wrapped = unsafe(failure);
            if (moved) rollbackQuarantine(root, rootAnchor, quarantine, target, wrapped);
            throw wrapped;
        }
        final DirectoryAnchor isolatedAnchor = quarantineAnchor;
        try {
            entries.sort(Comparator.comparingInt(Path::getNameCount).reversed());
            for (Path entry : entries) {
                requireSameDirectory(root, rootAnchor);
                requireSameDirectory(quarantine, isolatedAnchor);
                validateDeleteEntry(rootAnchor.realPath, isolatedAnchor.realPath, entry);
                Files.delete(entry);
            }
        } catch (IOException | RuntimeException failure) {
            // Partial deletion cannot be rolled back safely. The isolated remainder is
            // deliberately retained under .deleting-* for inspection/recovery.
            throw unsafe(failure);
        }
    }

    private void rollbackQuarantine(Path root, DirectoryAnchor rootAnchor, Path quarantine,
                                    Path target, BackupException failure) {
        try {
            requireSameDirectory(root, rootAnchor);
            if (Files.exists(quarantine, LinkOption.NOFOLLOW_LINKS)
                    && !Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                requireDirectSafeDirectory(root, quarantine);
                Files.move(quarantine, target, StandardCopyOption.ATOMIC_MOVE);
            }
        } catch (BackupException | IOException | RuntimeException rollbackFailure) {
            failure.addSuppressed(rollbackFailure);
        }
    }

    private void validateDeleteEntry(Path realRoot, Path realTarget, Path entry)
            throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(entry,
            BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        validateEntry(entry, attributes, realRoot, realTarget,
            attributes.isDirectory());
    }

    private DirectoryAnchor captureDirectory(Path path) throws BackupException {
        requireDirectory(path);
        try {
            if (isWindowsReparsePoint(path)) throw new IOException("reparse directory");
            BasicFileAttributes attributes = Files.readAttributes(path,
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return new DirectoryAnchor(path.toRealPath(), attributes.fileKey(),
                attributes.creationTime());
        } catch (IOException | RuntimeException failure) {
            throw unsafe(failure);
        }
    }

    private void requireSameDirectory(Path path, DirectoryAnchor expected)
            throws BackupException {
        try {
            BasicFileAttributes attributes = Files.readAttributes(path,
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attributes.isDirectory() || attributes.isOther() || Files.isSymbolicLink(path)
                    || isWindowsReparsePoint(path)
                    || !expected.realPath.equals(path.toRealPath())
                    || (expected.fileKey != null
                        ? !Objects.equals(expected.fileKey, attributes.fileKey())
                        : !expected.creationTime.equals(attributes.creationTime()))) {
                throw new IOException("directory identity changed");
            }
        } catch (IOException | RuntimeException failure) {
            throw unsafe(failure);
        }
    }

    private void requireDirectSafeDirectory(Path root, Path target) throws BackupException {
        requireDirectory(target);
        try {
            if (isWindowsReparsePoint(target)) throw new IOException("reparse directory");
            Path realRoot = root.toRealPath();
            Path realTarget = target.toRealPath();
            if (!realRoot.equals(realTarget.getParent())) {
                throw new IOException("directory escaped root");
            }
        } catch (IOException | RuntimeException failure) {
            throw unsafe(failure);
        }
    }

    private void requireSafetyRoot(Path gameDir, Path root) throws BackupException {
        requireDirectory(root);
        try {
            if (isWindowsReparsePoint(root)) throw new IOException("reparse safety root");
            Path realGame = gameDir.toAbsolutePath().normalize().toRealPath();
            Path realRoot = root.toRealPath();
            if (!realGame.equals(realRoot.getParent())) {
                throw new IOException("safety root escaped game directory");
            }
        } catch (IOException | RuntimeException failure) {
            throw unsafe(failure);
        }
    }

    private List<Path> validateTree(Path root, Path target, Path realRoot, Path realTarget)
            throws BackupException {
        List<Path> entries = new ArrayList<>();
        try {
            if (!realTarget.startsWith(realRoot) || realTarget.equals(realRoot)) {
                throw new IOException("safety copy escaped root");
            }
            Files.walkFileTree(target, new SimpleFileVisitor<Path>() {
                @Override public FileVisitResult preVisitDirectory(Path dir,
                        BasicFileAttributes attrs) throws IOException {
                    validateEntry(dir, attrs, realRoot, realTarget, true);
                    entries.add(dir);
                    return FileVisitResult.CONTINUE;
                }

                @Override public FileVisitResult visitFile(Path file,
                        BasicFileAttributes attrs) throws IOException {
                    validateEntry(file, attrs, realRoot, realTarget, false);
                    entries.add(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override public FileVisitResult visitFileFailed(Path file,
                        IOException failure) throws IOException {
                    throw failure;
                }
            });
            return entries;
        } catch (IOException | RuntimeException failure) {
            throw unsafe(failure);
        }
    }

    private void validateEntry(Path entry, BasicFileAttributes attributes,
                               Path realRoot, Path realTarget,
                               boolean directory) throws IOException {
        Path normalized = entry.toAbsolutePath().normalize();
        if (isWindowsReparsePoint(entry)
                || !normalized.startsWith(realTarget) || !normalized.startsWith(realRoot)
                || Files.isSymbolicLink(entry) || attributes.isOther()
                || (directory ? !attributes.isDirectory() : !attributes.isRegularFile())) {
            throw new IOException("unsafe safety copy entry");
        }
        Path real = entry.toRealPath();
        if (!real.startsWith(realTarget) || !real.startsWith(realRoot)) {
            throw new IOException("safety copy entry escaped root");
        }
    }

    private boolean isWindowsReparsePoint(Path entry) throws IOException {
        try {
            Object flags = dosAttributes.read(entry);
            if (!(flags instanceof Number)) {
                return true;
            }
            return (((Number) flags).intValue() & WINDOWS_REPARSE_POINT) != 0;
        } catch (UnsupportedOperationException unsupported) {
            return false;
        }
    }

    private static boolean isSafetyName(String safeWorld, String name) {
        Matcher match = Pattern.compile("^" + Pattern.quote(safeWorld)
            + "-([0-9]{8}-[0-9]{6}-[0-9]{3})(?:-[1-9][0-9]{0,2})?$")
            .matcher(name);
        if (!match.matches()) return false;
        try {
            LocalDateTime.parse(match.group(1), SAFETY_TIMESTAMP);
            return true;
        } catch (DateTimeParseException invalidTimestamp) {
            return false;
        }
    }

    private static Path root(Path gameDir) throws BackupException {
        try {
            Path game = gameDir.toAbsolutePath().normalize();
            if (!Files.isDirectory(game, LinkOption.NOFOLLOW_LINKS)
                    || Files.isSymbolicLink(game)) throw unsafe(null);
            Path root = game.resolve("restore-safety").normalize();
            if (!root.getParent().equals(game)) throw unsafe(null);
            return root;
        } catch (RuntimeException failure) {
            throw unsafe(failure);
        }
    }

    private static void requireDirectory(Path path) throws BackupException {
        try {
            BasicFileAttributes attributes = Files.readAttributes(path,
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attributes.isDirectory() || attributes.isOther()
                    || Files.isSymbolicLink(path)) throw unsafe(null);
        } catch (IOException | RuntimeException failure) {
            throw unsafe(failure);
        }
    }

    private static BackupException unsafe(Throwable cause) {
        return cause == null ? new BackupException("worldbackup.error.path_escape")
            : new BackupException("worldbackup.error.path_escape", cause);
    }

    private static String safeBasename(String value) throws BackupException {
        try {
            return PortablePaths.requireSafeBasename(value);
        } catch (RuntimeException failure) {
            throw unsafe(failure);
        }
    }
}
