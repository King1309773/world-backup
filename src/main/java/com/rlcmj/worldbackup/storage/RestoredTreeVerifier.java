package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.FileFingerprint;
import com.rlcmj.worldbackup.core.PortablePaths;
import com.rlcmj.worldbackup.core.SnapshotManifest;
import com.rlcmj.worldbackup.progress.ProgressSink;
import com.rlcmj.worldbackup.progress.ProgressStage;
import com.rlcmj.worldbackup.progress.ProgressStep;
import com.rlcmj.worldbackup.progress.ProgressUnit;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileVisitResult;
import java.nio.file.FileVisitor;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Strict restored-tree integrity verification and symlink/junction-safe directory guards. */
final class RestoredTreeVerifier {
    private static final int WINDOWS_REPARSE_POINT = 0x400;

    @FunctionalInterface
    interface DosAttributeReader {
        Object read(Path path) throws IOException;
    }

    static final DosAttributeReader DEFAULT_DOS_READER = path ->
        Files.getAttribute(path, "dos:attributes", LinkOption.NOFOLLOW_LINKS);

    private RestoredTreeVerifier() { }

    static void verifyMeasuredTree(Path restored, SnapshotManifest expected, ProgressSink progress,
            ProgressStage stage, RestoreMetrics metrics) throws BackupException {
        verifyMeasuredTree(restored, expected, progress, stage, metrics,
            ArchiveStore.PayloadObserver.NONE);
    }

    static void verifyMeasuredTree(Path restored, SnapshotManifest expected,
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

    static void verifyRestoredTree(Path restored, SnapshotManifest expected,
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
        expectedFiles.remove(RestoreChainPlanner.SESSION_LOCK);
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

    static FileVisitor<Path> strictVerificationVisitor(
            Path root, Map<String, FileFingerprint> actual,
            Set<String> actualDirectories, ProgressStep progress,
            ArchiveStore.PayloadObserver observer) {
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
                if (RestoreChainPlanner.SESSION_LOCK.equals(relative)) {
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

    private static void requireStrictDirectory(Path root, Path directory) throws IOException {
        BasicFileAttributes current = Files.readAttributes(directory, BasicFileAttributes.class,
            LinkOption.NOFOLLOW_LINKS);
        Path absolute = directory.toAbsolutePath().normalize();
        if (!current.isDirectory() || current.isSymbolicLink() || current.isOther()
                || isWindowsReparsePoint(directory)
                || !absolute.equals(absolute.toRealPath()) || !absolute.startsWith(root)) {
            throw new IOException("Unsafe restored node: " + directory);
        }
    }

    private static void requireStrictRegularFile(Path root, Path file, BasicFileAttributes observed)
            throws IOException {
        Path absolute = file.toAbsolutePath().normalize();
        if (!observed.isRegularFile() || observed.isSymbolicLink() || observed.isOther()
                || isWindowsReparsePoint(file)
                || !absolute.startsWith(root)) {
            throw new IOException("Unsafe restored node: " + file);
        }
    }

    static boolean isWindowsReparsePoint(Path node) throws IOException {
        return isWindowsReparsePoint(node, DEFAULT_DOS_READER);
    }

    static boolean isWindowsReparsePoint(Path node, DosAttributeReader reader) throws IOException {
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

    private static FileFingerprint fingerprintStrict(Path file, BasicFileAttributes before,
                                                     byte[] buffer, MessageDigest digest,
                                                     ProgressStep progress,
                                                     ArchiveStore.PayloadObserver observer)
            throws IOException {
        digest.reset();
        long size = 0L;
        try (InputStream raw = Files.newInputStream(file, StandardOpenOption.READ,
                LinkOption.NOFOLLOW_LINKS);
             InputStream input = new BufferedInputStream(raw, 65536)) {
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
                || isWindowsReparsePoint(file)
                || !sameFileState(before, after) || size != before.size()) {
            throw new IOException("Restored file changed during verification: " + file);
        }
        return new FileFingerprint(size, after.lastModifiedTime().toMillis(),
            ArchiveStore.lowercaseHex(digest.digest()));
    }

    private static boolean sameFileState(BasicFileAttributes first, BasicFileAttributes second) {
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

    static BasicFileAttributes identity(Path node) throws IOException {
        return Files.readAttributes(node, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    }

    static boolean sameIdentity(BasicFileAttributes expected, BasicFileAttributes observed) {
        return expected.fileKey() != null && observed.fileKey() != null
            ? expected.fileKey().equals(observed.fileKey())
            : expected.creationTime().equals(observed.creationTime());
    }

    static Path resolveArchive(Path repository, String archiveName) throws BackupException {
        return resolveArchive(repository, archiveName, DEFAULT_DOS_READER);
    }

    static Path resolveArchive(Path repository, String archiveName, DosAttributeReader dosReader)
            throws BackupException {
        String safe = PortablePaths.requireSafeBasename(archiveName);
        Path archive = repository.resolve(safe).normalize();
        requireDirectChild(repository, archive, archiveName);
        try {
            BasicFileAttributes attributes = Files.readAttributes(archive,
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attributes.isRegularFile() || attributes.isOther() || attributes.isSymbolicLink()
                    || Files.isSymbolicLink(archive)
                    || isWindowsReparsePoint(archive, dosReader)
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

    static BackupException withArchiveName(BackupException failure, String archiveName) {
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

    static boolean existsFailClosed(Path path) throws IOException {
        try {
            Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return true;
        } catch (NoSuchFileException missing) {
            return false;
        }
    }

    static boolean existsOrPathEscape(Path path) throws BackupException {
        try {
            return existsFailClosed(path);
        } catch (IOException | RuntimeException failure) {
            throw pathEscape(path, failure);
        }
    }

    static void validateCatalogFile(Path repository) throws BackupException {
        validateCatalogFile(repository, DEFAULT_DOS_READER);
    }

    static void validateCatalogFile(Path repository, DosAttributeReader dosReader)
            throws BackupException {
        Path index = repository.resolve("index.json").normalize();
        requireDirectChild(repository, index, "index.json");
        try {
            BasicFileAttributes attributes;
            try {
                attributes = Files.readAttributes(index,
                    BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            } catch (NoSuchFileException missing) {
                return;
            }
            if (!attributes.isRegularFile() || attributes.isOther() || attributes.isSymbolicLink()
                    || isWindowsReparsePoint(index, dosReader)
                    || !index.toRealPath().getParent().equals(repository)) {
                throw pathEscape(index);
            }
        } catch (BackupException failure) {
            throw failure;
        } catch (IOException failure) {
            throw pathEscape(index, failure);
        }
    }

    static Path requireDirectory(Path requested) throws BackupException {
        return requireDirectory(requested, DEFAULT_DOS_READER);
    }

    static Path requireDirectory(Path requested, DosAttributeReader dosReader)
            throws BackupException {
        try {
            Path absolute = requested.toAbsolutePath().normalize();
            BasicFileAttributes attributes = Files.readAttributes(absolute,
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attributes.isDirectory() || attributes.isOther() || attributes.isSymbolicLink()
                    || Files.isSymbolicLink(absolute)
                    || isWindowsReparsePoint(absolute, dosReader)) {
                throw pathEscape(requested);
            }
            Path real = absolute.toRealPath();
            if (!absolute.equals(real)) {
                throw pathEscape(requested);
            }
            return real;
        } catch (BackupException failure) {
            throw failure;
        } catch (IOException failure) {
            throw pathEscape(requested, failure);
        }
    }

    static void requireSameDirectory(Path requested) throws BackupException {
        Path verified = requireDirectory(requested);
        if (!verified.equals(requested.toAbsolutePath().normalize())) {
            throw pathEscape(requested);
        }
    }

    static void requireSameDirectory(Path requested, BasicFileAttributes identity)
            throws BackupException, IOException {
        requireSameDirectory(requested);
        BasicFileAttributes current = Files.readAttributes(requested,
            BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!sameIdentity(identity, current) || isWindowsReparsePoint(requested)) {
            throw pathEscape(requested);
        }
    }

    static Path createSafeDirectory(Path parent, String name) throws BackupException, IOException {
        return createSafeDirectory(parent, name, DEFAULT_DOS_READER);
    }

    static Path createSafeDirectory(Path parent, String name, DosAttributeReader dosReader)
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
        if (!attributes.isDirectory() || attributes.isOther() || attributes.isSymbolicLink()
                || Files.isSymbolicLink(directory)
                || isWindowsReparsePoint(directory, dosReader)
                || !directory.toAbsolutePath().normalize().equals(directory.toRealPath())) {
            throw pathEscape(directory);
        }
        return directory;
    }

    static Path resolveSubdirectory(Path repository, String childName, boolean create,
                                    DosAttributeReader dosReader) throws BackupException {
        Objects.requireNonNull(repository, "repository");
        Objects.requireNonNull(dosReader, "dosReader");
        String safeChild = PortablePaths.requireSafeBasename(childName);
        try {
            Path repo = repository.toAbsolutePath().normalize();
            BasicFileAttributes repoAttr = Files.readAttributes(repo,
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!repoAttr.isDirectory() || repoAttr.isOther() || repoAttr.isSymbolicLink()
                    || isWindowsReparsePoint(repo, dosReader)) {
                throw new BackupException("worldbackup.error.path_escape", repository.toString());
            }
            Path realRepo = repo.toRealPath();
            if (!repo.equals(realRepo)) {
                throw new BackupException("worldbackup.error.path_escape", repository.toString());
            }
            BasicFileAttributes repoAfter = Files.readAttributes(repo,
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!sameIdentity(repoAttr, repoAfter) || isWindowsReparsePoint(repo, dosReader)) {
                throw new BackupException("worldbackup.error.path_escape", repository.toString());
            }
            Path dir = repo.resolve(safeChild).normalize();
            if (!dir.getParent().equals(repo)) {
                throw new BackupException("worldbackup.error.path_escape", dir.toString());
            }
            if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
                if (!create) {
                    return null;
                }
                try {
                    Files.createDirectory(dir);
                } catch (FileAlreadyExistsException exists) {
                    // Validated below without following symlinks or reparse points.
                }
            }
            BasicFileAttributes attr = Files.readAttributes(dir,
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attr.isDirectory() || attr.isOther() || attr.isSymbolicLink()
                    || isWindowsReparsePoint(dir, dosReader)
                    || !dir.equals(dir.toRealPath())) {
                throw new BackupException("worldbackup.error.path_escape", dir.toString());
            }
            return dir;
        } catch (BackupException failure) {
            throw failure;
        } catch (IOException | RuntimeException failure) {
            throw new BackupException("worldbackup.error.path_escape", failure, repository.toString());
        }
    }

    static void validateWorldTarget(Path world) throws BackupException {
        validateWorldTarget(world, DEFAULT_DOS_READER);
    }

    static void validateWorldTarget(Path world, DosAttributeReader dosReader)
            throws BackupException {
        if (!Files.exists(world, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try {
            BasicFileAttributes attributes = Files.readAttributes(world,
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attributes.isDirectory() || attributes.isOther() || attributes.isSymbolicLink()
                    || Files.isSymbolicLink(world)
                    || isWindowsReparsePoint(world, dosReader)
                    || !world.toAbsolutePath().normalize().equals(world.toRealPath())) {
                throw pathEscape(world);
            }
        } catch (BackupException failure) {
            throw failure;
        } catch (IOException failure) {
            throw pathEscape(world, failure);
        }
    }

    static void requireDirectChild(Path parent, Path child, Object argument) throws BackupException {
        if (!child.getParent().equals(parent)) {
            throw pathEscape(argument);
        }
    }

    static BackupException pathEscape(Object argument) {
        return new BackupException("worldbackup.error.path_escape", argument);
    }

    static BackupException pathEscape(Object argument, Throwable cause) {
        return new BackupException("worldbackup.error.path_escape", cause, argument);
    }

    static void deleteTree(Path root) throws IOException {
        deleteTree(root, DEFAULT_DOS_READER);
    }

    static void deleteTree(Path root, DosAttributeReader dosReader) throws IOException {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Path absoluteRoot = root.toAbsolutePath().normalize();
        BasicFileAttributes rootAttributes = Files.readAttributes(absoluteRoot,
            BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (rootAttributes.isSymbolicLink() || rootAttributes.isOther()
                || Files.isSymbolicLink(absoluteRoot)
                || isWindowsReparsePoint(absoluteRoot, dosReader)
                || !absoluteRoot.equals(absoluteRoot.toRealPath())) {
            Files.deleteIfExists(absoluteRoot);
            return;
        }
        Files.walkFileTree(absoluteRoot, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory,
                                                     BasicFileAttributes attributes)
                    throws IOException {
                Path absolute = directory.toAbsolutePath().normalize();
                if (!absolute.equals(absoluteRoot)) {
                    if (attributes.isSymbolicLink() || attributes.isOther()
                            || Files.isSymbolicLink(absolute)
                            || isWindowsReparsePoint(absolute, dosReader)) {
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
