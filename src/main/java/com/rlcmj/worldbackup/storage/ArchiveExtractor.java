package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.FileFingerprint;
import com.rlcmj.worldbackup.core.PortablePaths;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.Set;
import java.util.zip.ZipFile;

/** Safe symlink/junction-hardened archive entry extraction and target containment checks. */
final class ArchiveExtractor {
    private ArchiveExtractor() { }

    static void extractEntry(ZipFile zip, ArchiveStore.DataEntry dataEntry, Path targetRoot,
            FileFingerprint expected, ArchiveStore.PayloadObserver observer,
            BasicFileAttributes targetIdentity, byte[] buffer, MessageDigest digest,
            Set<Path> createdParents) throws IOException, BackupException {
        if (expected == null) {
            throw ArchiveStore.corruptArchive(null);
        }
        requireTargetMetadata(targetRoot, targetIdentity);
        Path destination = ensureDestinationPrepared(targetRoot, dataEntry.relative, createdParents);
        // Keep payload writes directly below the verified root. A nested parent that is
        // concurrently replaced by a reparse point cannot redirect the staging write.
        Path staging = Files.createTempFile(targetRoot, ".wba-", ".extracting");
        try {
            requireContained(targetRoot, staging, dataEntry.relative);
            digest.reset();
            long size = 0L;
            try (InputStream input = ArchiveStore.observeReads(
                     zip.getInputStream(dataEntry.entry), observer);
                 OutputStream rawOutput = Files.newOutputStream(staging,
                     StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING,
                     LinkOption.NOFOLLOW_LINKS);
                 OutputStream output = new BufferedOutputStream(
                     rawOutput, ArchiveStore.ZIP_WRITE_BUFFER_SIZE)) {
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (count > expected.getSize() - size) {
                        throw ArchiveStore.corruptArchive(null);
                    }
                    output.write(buffer, 0, count);
                    observer.bytesWritten(count);
                    digest.update(buffer, 0, count);
                    size += count;
                }
            }
            observer.fileRead();
            if (size != expected.getSize()
                    || !ArchiveStore.lowercaseHex(digest.digest()).equals(expected.getSha256())) {
                throw ArchiveStore.corruptArchive(null);
            }
            verifyExtractedPath(targetRoot, staging, dataEntry.relative, targetIdentity);
            verifyDestinationBeforeMove(targetRoot, destination, dataEntry.relative);
            try {
                Files.move(staging, destination, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(staging, destination, StandardCopyOption.REPLACE_EXISTING);
            }
            staging = null;
            verifyExtractedPath(targetRoot, destination, dataEntry.relative, targetIdentity);
            observer.fileWritten();
        } finally {
            if (staging != null) {
                deleteStagingIfRootUnchanged(targetRoot, staging, targetIdentity);
            }
        }
    }

    static Path createUnsymbolicTargetRoot(Path target) throws IOException, BackupException {
        Path absolute = target.toAbsolutePath().normalize();
        Files.createDirectories(absolute);
        return requireUnsymbolicDirectory(absolute, "target");
    }

    static BasicFileAttributes readTargetIdentity(Path root) throws IOException, BackupException {
        // Reject symlinks/reparse points BEFORE resolving toRealPath(), then re-read identity
        // after toRealPath() and verify identity matches so a concurrent replacement cannot pass.
        BasicFileAttributes before = readPlainTargetDirectory(root);
        if (!root.toRealPath().equals(root)) {
            throw new BackupException("worldbackup.error.path_escape", "target");
        }
        BasicFileAttributes after = readPlainTargetDirectory(root);
        requireSameTarget(root, before, after);
        return after;
    }

    static void requireTargetIdentity(Path root, BasicFileAttributes expected)
            throws IOException, BackupException {
        if (expected == null) return;
        requireSameTarget(root, expected, readTargetIdentity(root));
    }

    static Path requireUnsymbolicDirectory(Path directory, String description)
            throws IOException, BackupException {
        Path absolute = directory.toAbsolutePath().normalize();
        BasicFileAttributes attributes = Files.readAttributes(absolute,
            BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        return requireUnsymbolicDirectory(absolute, description, attributes);
    }

    static void requireUnsymbolicRegularFile(Path file, String description)
            throws IOException, BackupException {
        Path absolute = file.toAbsolutePath().normalize();
        BasicFileAttributes attributes = Files.readAttributes(absolute,
            BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile() || attributes.isOther() || attributes.isSymbolicLink()
                || RestoredTreeVerifier.isWindowsReparsePoint(absolute)
                || !absolute.toRealPath().equals(absolute)) {
            throw new BackupException("worldbackup.error.path_escape", description);
        }
    }

    static void requireContained(Path root, Path candidate, String description)
            throws BackupException {
        if (!candidate.toAbsolutePath().normalize().startsWith(
                root.toAbsolutePath().normalize())) {
            throw new BackupException("worldbackup.error.path_escape", description);
        }
    }

    private static void deleteStagingIfRootUnchanged(Path root, Path staging,
            BasicFileAttributes identity) throws IOException {
        try {
            requireTargetIdentity(root, identity);
        } catch (BackupException | IOException unsafeRoot) {
            // A replaced root no longer identifies our staging file; never delete through it.
            return;
        }
        Files.deleteIfExists(staging);
    }

    private static void requireTargetMetadata(Path root, BasicFileAttributes expected)
            throws IOException, BackupException {
        if (expected == null) return;
        requireSameTarget(root, expected, readPlainTargetDirectory(root));
    }

    private static void requireSameTarget(Path root, BasicFileAttributes expected,
            BasicFileAttributes current) throws BackupException {
        boolean same = expected.fileKey() != null && current.fileKey() != null
            ? expected.fileKey().equals(current.fileKey())
            : expected.creationTime().equals(current.creationTime());
        if (!same) throw new BackupException("worldbackup.error.path_escape", root);
    }

    private static BasicFileAttributes readPlainTargetDirectory(Path root)
            throws IOException, BackupException {
        BasicFileAttributes current = Files.readAttributes(root, BasicFileAttributes.class,
            LinkOption.NOFOLLOW_LINKS);
        if (!current.isDirectory() || current.isSymbolicLink() || current.isOther()
                || RestoredTreeVerifier.isWindowsReparsePoint(root)) {
            throw new BackupException("worldbackup.error.path_escape", "target");
        }
        return current;
    }

    private static Path ensureDestinationPrepared(Path targetRoot, String relative,
            Set<Path> createdParents) throws IOException, BackupException {
        String portable = PortablePaths.normalizeRelativePath(relative);
        Path destination = targetRoot.resolve(portable).normalize();
        requireContained(targetRoot, destination, portable);
        Path parent = destination.getParent();
        if (!parent.equals(targetRoot) && !createdParents.contains(parent)) {
            Path current = targetRoot;
            Path relativeParent = targetRoot.relativize(parent);
            for (Path segment : relativeParent) {
                current = current.resolve(segment);
                if (createdParents.contains(current)) continue;
                BasicFileAttributes attributes = readAttributesIfExists(current);
                if (attributes == null) {
                    Files.createDirectory(current);
                    attributes = Files.readAttributes(current, BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS);
                }
                requireUnsymbolicDirectory(current, portable, attributes);
                createdParents.add(current);
            }
        }
        return destination;
    }

    private static void verifyDestinationBeforeMove(Path targetRoot, Path destination,
            String relative) throws IOException, BackupException {
        Path parent = destination.getParent();
        if (!parent.equals(targetRoot)) {
            // Resolving parent.toRealPath() validates every ancestor between targetRoot and parent
            // in a single canonicalization call, catching any concurrent symlink/junction swap.
            requireUnsymbolicDirectory(parent, relative);
        }
        BasicFileAttributes attributes = readAttributesIfExists(destination);
        if (attributes != null) {
            if (!attributes.isRegularFile() || attributes.isSymbolicLink() || attributes.isOther()
                    || RestoredTreeVerifier.isWindowsReparsePoint(destination)) {
                throw ArchiveStore.corruptArchive(null);
            }
            Path real = destination.toRealPath(LinkOption.NOFOLLOW_LINKS);
            requireContained(targetRoot, real, relative);
        }
    }

    private static BasicFileAttributes readAttributesIfExists(Path path) throws IOException {
        try {
            return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException missing) {
            return null;
        }
    }

    private static void verifyExtractedPath(Path targetRoot, Path destination,
            String relative, BasicFileAttributes targetIdentity)
            throws IOException, BackupException {
        requireTargetMetadata(targetRoot, targetIdentity);
        BasicFileAttributes attributes = Files.readAttributes(destination,
            BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile() || attributes.isSymbolicLink() || attributes.isOther()
                || RestoredTreeVerifier.isWindowsReparsePoint(destination)) {
            throw ArchiveStore.corruptArchive(null);
        }
        Path real = destination.toRealPath();
        requireContained(targetRoot, real, relative);
        if (!real.equals(destination.toAbsolutePath().normalize())) {
            throw ArchiveStore.corruptArchive(null);
        }
        // Resolving the file also resolves its ancestors. Check the root identity on both
        // sides of that lookup so the canonical check cannot authenticate a replacement.
        requireTargetMetadata(targetRoot, targetIdentity);
    }

    private static Path requireUnsymbolicDirectory(Path absolute, String description,
            BasicFileAttributes attributes) throws IOException, BackupException {
        if (!attributes.isDirectory() || attributes.isOther() || attributes.isSymbolicLink()
                || RestoredTreeVerifier.isWindowsReparsePoint(absolute)) {
            throw new BackupException("worldbackup.error.path_escape", description);
        }
        Path real = absolute.toRealPath();
        if (!real.equals(absolute)) {
            throw new BackupException("worldbackup.error.path_escape", description);
        }
        return real;
    }
}
