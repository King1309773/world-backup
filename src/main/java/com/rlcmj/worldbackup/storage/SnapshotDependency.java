package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackgroundIoLimiter;
import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.*;
import java.util.Arrays;
import java.util.Objects;

/** A content and identity stamp; cancellation never becomes a full-backup fallback. */
final class SnapshotDependency {
    private final Object key;
    private final long size;
    private final long modified;
    private final byte[] digest;

    private SnapshotDependency(BasicFileAttributes attributes, byte[] digest) {
        key = attributes.fileKey();
        size = attributes.size();
        modified = attributes.lastModifiedTime().toMillis();
        this.digest = digest;
    }

    static SnapshotDependency capture(Path file, BackupCancellation cancellation)
            throws IOException {
        return capture(file, cancellation, BackgroundIoLimiter.unlimited(),
            RestoredTreeVerifier.DEFAULT_DOS_READER);
    }

    static SnapshotDependency capture(Path file, BackupCancellation cancellation,
                                      BackgroundIoLimiter backgroundIo) throws IOException {
        return capture(file, cancellation, backgroundIo, RestoredTreeVerifier.DEFAULT_DOS_READER);
    }

    static SnapshotDependency capture(Path file, BackupCancellation cancellation,
                                      BackgroundIoLimiter backgroundIo,
                                      RestoredTreeVerifier.DosAttributeReader dosReader)
            throws IOException {
        cancellation.check();
        BasicFileAttributes before = attributes(file, dosReader);
        MessageDigest digest;
        try { digest = MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException failure) { throw new IOException(failure); }
        try (InputStream input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] buffer = new byte[65536];
            int count;
            while ((count = input.read(buffer)) != -1) {
                cancellation.check();
                backgroundIo.acquire(count, cancellation);
                digest.update(buffer, 0, count);
            }
        }
        BasicFileAttributes after = attributes(file, dosReader);
        if (!same(before, after)) throw new IOException("Dependency changed: " + file);
        return new SnapshotDependency(after, digest.digest());
    }

    void verify(Path file, BackupCancellation cancellation) throws IOException {
        verify(file, cancellation, BackgroundIoLimiter.unlimited());
    }

    void verify(Path file, BackupCancellation cancellation, BackgroundIoLimiter backgroundIo)
            throws IOException {
        SnapshotDependency current = capture(file, cancellation, backgroundIo);
        if (size != current.size || modified != current.modified
                || !Objects.equals(key, current.key) || !Arrays.equals(digest, current.digest)) {
            throw new IOException("Backup dependencies changed after preflight: " + file);
        }
    }

    private static BasicFileAttributes attributes(
            Path file, RestoredTreeVerifier.DosAttributeReader dosReader) throws IOException {
        Path expected = file.toAbsolutePath().normalize();
        BasicFileAttributes attrs = Files.readAttributes(expected,
            BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attrs.isRegularFile() || attrs.isSymbolicLink() || attrs.isOther()
                || RestoredTreeVerifier.isWindowsReparsePoint(expected, dosReader)
                || !expected.equals(expected.toRealPath())) {
            throw new IOException("Unsafe backup dependency: " + file);
        }
        return attrs;
    }

    private static boolean same(BasicFileAttributes left, BasicFileAttributes right) {
        return left.size() == right.size()
            && left.lastModifiedTime().equals(right.lastModifiedTime())
            && Objects.equals(left.fileKey(), right.fileKey());
    }
}
