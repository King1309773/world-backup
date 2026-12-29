package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.PortablePaths;

import java.io.IOException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.locks.Lock;
import java.util.regex.Pattern;

/**
 * Safely lists and cleans retained failed new-world restore staging directories under
 * {@code <gameDir>/saves/.worldbackup-restore/restore-*}.
 */
public final class RestoreStagingStore {
    private static final String STAGING_DIRECTORY = ".worldbackup-restore";
    private static final int WINDOWS_REPARSE_POINT = 0x400;
    private static final Pattern STAGING_ENTRY_NAME = Pattern.compile("^restore-[A-Za-z0-9._-]+$");

    private final DosAttributeReader dosAttributes;
    private final IdSource ids;

    interface DosAttributeReader {
        Object read(Path path) throws IOException;
    }

    interface IdSource {
        String next();
    }

    private static final class DirectoryAnchor {
        private final Path realPath;
        private final Object fileKey;
        private final FileTime creationTime;

        private DirectoryAnchor(Path realPath, Object fileKey, FileTime creationTime) {
            this.realPath = realPath;
            this.fileKey = fileKey;
            this.creationTime = creationTime;
        }
    }

    public RestoreStagingStore() {
        this(path -> Files.getAttribute(path, "dos:attributes", LinkOption.NOFOLLOW_LINKS),
            () -> UUID.randomUUID().toString());
    }

    RestoreStagingStore(DosAttributeReader dosAttributes, IdSource ids) {
        this.dosAttributes = Objects.requireNonNull(dosAttributes, "dosAttributes");
        this.ids = Objects.requireNonNull(ids, "ids");
    }

    public List<Path> list(Path gameDir) throws BackupException {
        return list(gameDir, new BackupCancellation());
    }

    public List<Path> list(Path gameDir, BackupCancellation cancellation) throws BackupException {
        Objects.requireNonNull(cancellation, "cancellation");
        checkCancellation(cancellation);
        Path root = stagingRoot(gameDir);
        Lock lock = RepositoryLocks.readLock(stagingLockKey(gameDir, root));
        lock.lock();
        try {
            return listLocked(gameDir, root, cancellation);
        } finally {
            lock.unlock();
        }
    }

    private List<Path> listLocked(Path gameDir, Path root, BackupCancellation cancellation)
            throws BackupException {
        checkCancellation(cancellation);
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            return Collections.emptyList();
        }
        requireStagingRoot(gameDir, root);
        List<Path> entries = new ArrayList<>();
        try (DirectoryStream<Path> children = Files.newDirectoryStream(root)) {
            for (Path child : children) {
                checkCancellation(cancellation);
                String name = child.getFileName().toString();
                if (isStagingEntryName(name)) {
                    requireDirectSafeDirectory(root, child);
                    entries.add(child.toAbsolutePath().normalize());
                }
            }
        } catch (BackupException failure) {
            throw failure;
        } catch (IOException | RuntimeException failure) {
            throw unsafe(failure);
        }
        entries.sort(Comparator.comparing((Path value) -> value.getFileName().toString()).reversed());
        return Collections.unmodifiableList(entries);
    }

    public void delete(Path gameDir, String entryName) throws BackupException {
        String safeName = safeBasename(entryName);
        if (!isStagingEntryName(safeName)) {
            throw unsafe(null);
        }
        Path root = stagingRoot(gameDir);
        Lock lock = RepositoryLocks.writeLock(stagingLockKey(gameDir, root));
        lock.lock();
        try {
            deleteLocked(gameDir, root, safeName, true);
        } finally {
            lock.unlock();
        }
    }

    private void deleteLocked(Path gameDir, Path root, String safeName, boolean cleanupEmptyRoot)
            throws BackupException {
        requireStagingRoot(gameDir, root);
        DirectoryAnchor rootAnchor = captureDirectory(root);
        Path target = root.resolve(safeName).normalize();
        requireDirectSafeDirectory(root, target);
        Path quarantined = quarantine(root, rootAnchor, target, safeName);
        deleteQuarantinedTree(root, rootAnchor, quarantined);
        if (cleanupEmptyRoot) {
            tryRemoveEmptyRoot(root);
        }
    }

    public int deleteAll(Path gameDir) throws BackupException {
        Path root = stagingRoot(gameDir);
        Lock lock = RepositoryLocks.writeLock(stagingLockKey(gameDir, root));
        lock.lock();
        try {
            List<Path> entries = listLocked(gameDir, root, new BackupCancellation());
            if (entries.isEmpty()) {
                return 0;
            }
            int deleted = 0;
            for (Path entry : entries) {
                deleteLocked(gameDir, root, safeBasename(entry.getFileName().toString()), false);
                deleted++;
            }
            tryRemoveEmptyRoot(root);
            return deleted;
        } finally {
            lock.unlock();
        }
    }

    private static Path stagingLockKey(Path gameDir, Path root) {
        try {
            Path saves = gameDir.toAbsolutePath().normalize().resolve("saves");
            if (Files.isDirectory(saves, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(saves)) {
                return saves.toRealPath().resolve(STAGING_DIRECTORY);
            }
        } catch (IOException | RuntimeException ignored) {
            // Fall back to lexical root path when saves/ does not exist yet.
        }
        return root;
    }

    static boolean isStagingEntryName(String name) {
        return name != null && STAGING_ENTRY_NAME.matcher(name).matches();
    }

    private static Path stagingRoot(Path gameDir) throws BackupException {
        try {
            return Objects.requireNonNull(gameDir, "gameDir").toAbsolutePath().normalize()
                .resolve("saves").resolve(STAGING_DIRECTORY);
        } catch (RuntimeException failure) {
            throw unsafe(failure);
        }
    }

    private void requireStagingRoot(Path gameDir, Path root) throws BackupException {
        try {
            Path game = requireUnsymbolicDirectory(
                Objects.requireNonNull(gameDir, "gameDir").toAbsolutePath().normalize());
            Path saves = requireUnsymbolicDirectory(game.resolve("saves"));
            if (!saves.getParent().equals(game)) {
                throw new IOException("saves directory escaped game root");
            }
            Path resolvedRoot = requireUnsymbolicDirectory(root);
            if (!resolvedRoot.getParent().equals(saves)) {
                throw new IOException("restore staging root escaped saves directory");
            }
        } catch (IOException | RuntimeException failure) {
            throw unsafe(failure);
        }
    }

    private Path quarantine(Path root, DirectoryAnchor rootAnchor, Path target, String safeName)
            throws BackupException {
        Path quarantined = root.resolve(".deleting-" + safeName + "-" + ids.next()).normalize();
        if (!quarantined.getParent().equals(root)
                || Files.exists(quarantined, LinkOption.NOFOLLOW_LINKS)) {
            throw unsafe(null);
        }
        try {
            verifyDirectory(root, rootAnchor);
            try {
                Files.move(target, quarantined, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicUnsupported) {
                if (Files.exists(quarantined, LinkOption.NOFOLLOW_LINKS)) {
                    throw atomicUnsupported;
                }
                Files.move(target, quarantined);
            }
            verifyDirectory(root, rootAnchor);
            requireDirectSafeDirectory(root, quarantined);
            return quarantined;
        } catch (BackupException failure) {
            throw failure;
        } catch (IOException | RuntimeException failure) {
            throw unsafe(failure);
        }
    }

    private void deleteQuarantinedTree(Path root, DirectoryAnchor rootAnchor, Path quarantined)
            throws BackupException {
        try {
            DirectoryAnchor quarantinedAnchor = captureDirectory(quarantined);
            List<Path> collected = new ArrayList<>();
            Files.walkFileTree(quarantined, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs)
                        throws IOException {
                    requireSafeNode(quarantinedAnchor.realPath, dir, attrs);
                    collected.add(dir.toAbsolutePath().normalize());
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
                        throws IOException {
                    requireSafeNode(quarantinedAnchor.realPath, file, attrs);
                    collected.add(file.toAbsolutePath().normalize());
                    return FileVisitResult.CONTINUE;
                }
            });
            collected.sort(Comparator.comparingInt(Path::getNameCount).reversed());
            for (Path entry : collected) {
                verifyDirectory(root, rootAnchor);
                if (!entry.equals(quarantined)) {
                    verifyDirectory(quarantined, quarantinedAnchor);
                }
                BasicFileAttributes attrs = Files.readAttributes(entry, BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
                requireSafeNode(quarantinedAnchor.realPath, entry, attrs);
                Files.delete(entry);
            }
        } catch (BackupException failure) {
            throw failure;
        } catch (IOException | RuntimeException failure) {
            throw unsafe(failure);
        }
    }

    private void tryRemoveEmptyRoot(Path root) {
        try {
            if (Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
                Files.deleteIfExists(root);
            }
        } catch (DirectoryNotEmptyException nonEmpty) {
            // Other staging entries or unknown files remain; leave root untouched.
        } catch (IOException ignored) {
            // Best-effort empty directory cleanup.
        }
    }

    private void requireDirectSafeDirectory(Path root, Path child) throws BackupException {
        try {
            Path normalized = child.toAbsolutePath().normalize();
            if (!root.equals(normalized.getParent())) {
                throw new IOException("staging entry is not a direct child");
            }
            requireUnsymbolicDirectory(normalized);
        } catch (IOException | RuntimeException failure) {
            throw unsafe(failure);
        }
    }

    private Path requireUnsymbolicDirectory(Path path) throws IOException {
        BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class,
            LinkOption.NOFOLLOW_LINKS);
        if (!attrs.isDirectory() || attrs.isSymbolicLink() || attrs.isOther()
                || isWindowsReparsePoint(path)) {
            throw new IOException("Path is not a safe directory: " + path);
        }
        Path real = path.toRealPath();
        if (!real.equals(path.toAbsolutePath().normalize())) {
            throw new IOException("Path resolved through link or alias: " + path);
        }
        return real;
    }

    private void requireSafeNode(Path canonicalRoot, Path node, BasicFileAttributes attrs)
            throws IOException {
        if (attrs.isSymbolicLink() || attrs.isOther() || isWindowsReparsePoint(node)) {
            throw new IOException("Unsafe link or reparse point inside staging tree: " + node);
        }
        if (!attrs.isDirectory() && !attrs.isRegularFile()) {
            throw new IOException("Unsupported node type inside staging tree: " + node);
        }
        Path real = node.toRealPath();
        if (!real.equals(node.toAbsolutePath().normalize()) || !real.startsWith(canonicalRoot)) {
            throw new IOException("Staging node escaped root: " + node);
        }
    }

    private DirectoryAnchor captureDirectory(Path directory) throws BackupException {
        try {
            Path real = requireUnsymbolicDirectory(directory);
            BasicFileAttributes attrs = Files.readAttributes(real, BasicFileAttributes.class,
                LinkOption.NOFOLLOW_LINKS);
            return new DirectoryAnchor(real, attrs.fileKey(), attrs.creationTime());
        } catch (IOException | RuntimeException failure) {
            throw unsafe(failure);
        }
    }

    private void verifyDirectory(Path directory, DirectoryAnchor anchor) throws IOException {
        Path real = requireUnsymbolicDirectory(directory);
        if (!anchor.realPath.equals(real)) {
            throw new IOException("Directory path changed during cleanup: " + directory);
        }
        BasicFileAttributes current = Files.readAttributes(real, BasicFileAttributes.class,
            LinkOption.NOFOLLOW_LINKS);
        boolean same = anchor.fileKey != null && current.fileKey() != null
            ? anchor.fileKey.equals(current.fileKey())
            : anchor.creationTime.equals(current.creationTime());
        if (!same) {
            throw new IOException("Directory identity changed during cleanup: " + directory);
        }
    }

    private boolean isWindowsReparsePoint(Path path) throws IOException {
        try {
            Object raw = dosAttributes.read(path);
            if (!(raw instanceof Number)) {
                throw new IOException("Unexpected DOS attributes value for " + path);
            }
            return (((Number) raw).intValue() & WINDOWS_REPARSE_POINT) != 0;
        } catch (UnsupportedOperationException unsupported) {
            return false;
        }
    }

    private static String safeBasename(String name) throws BackupException {
        try {
            return PortablePaths.requireSafeBasename(name);
        } catch (RuntimeException failure) {
            throw unsafe(failure);
        }
    }

    private static void checkCancellation(BackupCancellation cancellation) throws BackupException {
        try {
            cancellation.check();
        } catch (java.io.InterruptedIOException failure) {
            throw new BackupException("worldbackup.error.cancelled", failure);
        }
    }

    private static BackupException unsafe(Throwable cause) {
        return cause == null
            ? new BackupException("worldbackup.error.path_escape")
            : new BackupException("worldbackup.error.path_escape", cause);
    }
}
