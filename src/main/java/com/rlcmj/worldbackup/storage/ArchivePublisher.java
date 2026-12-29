package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackgroundIoLimiter;
import com.rlcmj.worldbackup.core.BackupCancellation;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.Objects;
import java.util.UUID;

/** Publishes verified staged ZIP archives into the repository with rollback protection. */
final class ArchivePublisher {
    private static final int PUBLISH_IO_BUFFER_BYTES = 65536;

    @FunctionalInterface
    interface ArchiveValidator {
        void validate(Path archive, BackupCancellation cancellation,
                      BackgroundIoLimiter backgroundIo) throws IOException;
    }

    private final ArchiveStore.PublishOperations publishOperations;
    private final ArchiveValidator validator;

    ArchivePublisher(ArchiveStore.PublishOperations publishOperations,
                     ArchiveValidator validator) {
        this.publishOperations = Objects.requireNonNull(publishOperations, "publishOperations");
        this.validator = Objects.requireNonNull(validator, "validator");
    }

    void publishVerified(Path verifiedArchive, Path target, ArchiveBaseline verifiedBaseline,
                         BackupCancellation cancellation) throws IOException {
        Path rollback = null;
        try {
            Path parent = target.toAbsolutePath().normalize().getParent();
            if (existsFailClosed(target)) {
                ArchiveBaseline targetBaseline = ArchiveBaseline.capture(target, cancellation);
                rollback = copyToUniqueFile(target, targetBaseline, parent,
                    ".atomic-rollback", cancellation).path;
                targetBaseline.verify(cancellation);
            }
            final Path savedTarget = rollback;
            cancellation.publish(
                () -> publishOperations.move(verifiedArchive, target,
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING),
                () -> rollbackAtomicPublish(savedTarget, target));
            cleanupPublishTemp(rollback, null);
            rollback = null;
        } catch (AtomicMoveNotSupportedException unsupported) {
            cleanupPublishTemp(rollback, unsupported);
            rollback = null;
            publishVerifiedWithoutAtomicMove(verifiedArchive, target, verifiedBaseline,
                cancellation);
        }
    }

    private void rollbackAtomicPublish(Path rollback, Path target) throws IOException {
        if (rollback != null) {
            try {
                publishOperations.move(rollback, target, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException failure) {
                throw new IOException("Failed to restore archive; recovery copy preserved at "
                    + rollback.toAbsolutePath().normalize(), failure);
            }
        } else {
            Files.deleteIfExists(target);
        }
    }

    private void publishVerifiedWithoutAtomicMove(Path verifiedArchive, Path target,
                                                  ArchiveBaseline verifiedBaseline,
                                                  BackupCancellation cancellation)
            throws IOException {
        Path parent = target.toAbsolutePath().normalize().getParent();
        Path publishTemp = null;
        Path rollback = null;
        ArchiveBaseline rollbackBaseline = null;
        boolean moveAttempted = false;
        try {
            verifiedBaseline.verify(cancellation);
            PreparedFile publish = copyToUniqueFile(verifiedArchive, verifiedBaseline,
                parent, ".publish", cancellation);
            publishTemp = publish.path;
            validator.validate(publishTemp, cancellation, BackgroundIoLimiter.unlimited());
            publish.baseline.verifyMatches(verifiedBaseline.fingerprint, cancellation);

            if (existsFailClosed(target)) {
                ArchiveBaseline targetBaseline = ArchiveBaseline.capture(target, cancellation);
                PreparedFile saved = copyToUniqueFile(target, targetBaseline, parent,
                    ".rollback", cancellation);
                rollback = saved.path;
                rollbackBaseline = saved.baseline;
                targetBaseline.verify(cancellation);
            }

            cancellation.check();
            publish.baseline.verifyMatches(verifiedBaseline.fingerprint, cancellation);
            publishOperations.beforeFallbackMove(publishTemp);
            publish.baseline.verifyMatches(verifiedBaseline.fingerprint, cancellation);
            final Path readyToPublish = publishTemp;
            moveAttempted = true;
            cancellation.publish(() -> publishOperations.move(readyToPublish, target,
                StandardCopyOption.REPLACE_EXISTING));
            publishTemp = null;
            cancellation.check();

            if (rollback != null) {
                Files.delete(rollback);
                rollback = null;
            }
        } catch (IOException | RuntimeException | Error failure) {
            if (moveAttempted) {
                try {
                    if (rollback != null) {
                        rollbackBaseline.verify(null);
                        publishOperations.move(rollback, target,
                            StandardCopyOption.REPLACE_EXISTING);
                        rollback = null;
                    } else if (publishTemp == null
                            || !Files.exists(publishTemp, LinkOption.NOFOLLOW_LINKS)) {
                        Files.deleteIfExists(target);
                    }
                } catch (IOException restoreFailure) {
                    Path recoveryPath = rollback == null ? target : rollback;
                    IOException recovery = new IOException(failure.getMessage()
                        + "; publish recovery requires attention at "
                        + recoveryPath.toAbsolutePath().normalize(), failure);
                    recovery.addSuppressed(restoreFailure);
                    cleanupPublishTemp(publishTemp, recovery);
                    throw recovery;
                }
            }
            cleanupPublishTemp(publishTemp, failure);
            cleanupPublishTemp(rollback, failure);
            throw failure;
        }
        cleanupPublishTemp(publishTemp, null);
        cleanupPublishTemp(rollback, null);
    }

    private PreparedFile copyToUniqueFile(Path source, ArchiveBaseline sourceBaseline,
                                          Path parent, String suffix,
                                          BackupCancellation cancellation) throws IOException {
        for (int attempt = 0; attempt < 100; attempt++) {
            Path candidate = parent.resolve(".wba-" + UUID.randomUUID() + suffix);
            OutputStream output;
            try {
                output = publishOperations.newOutputStream(candidate,
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS);
            } catch (FileAlreadyExistsException occupied) {
                continue;
            }
            try {
                sourceBaseline.verify(cancellation);
                ArchiveStore.PayloadFingerprint copied;
                try (OutputStream opened = output;
                     OutputStream buffered = new BufferedOutputStream(opened, PUBLISH_IO_BUFFER_BYTES)) {
                    copied = copy(source, buffered, cancellation);
                    buffered.flush();
                }
                sourceBaseline.verify(cancellation);
                if (!ArchiveStore.sameFingerprint(copied, sourceBaseline.fingerprint)) {
                    throw new IOException("Publish source changed while copying: " + source);
                }
                ArchiveBaseline candidateBaseline = ArchiveBaseline.capture(candidate,
                    cancellation);
                if (!ArchiveStore.sameFingerprint(candidateBaseline.fingerprint,
                        sourceBaseline.fingerprint)) {
                    throw new IOException("Publish temporary file changed after writing: "
                        + candidate);
                }
                return new PreparedFile(candidate, candidateBaseline);
            } catch (IOException | RuntimeException | Error failure) {
                cleanupPublishTemp(candidate, failure);
                throw failure;
            }
        }
        throw new IOException("Unable to allocate a unique publish temporary file in " + parent);
    }

    private static ArchiveStore.PayloadFingerprint copy(Path source, OutputStream output,
                                                        BackupCancellation cancellation)
            throws IOException {
        byte[] buffer = new byte[PUBLISH_IO_BUFFER_BYTES];
        MessageDigest digest = ArchiveStore.sha256();
        long size = 0L;
        try (InputStream input = Files.newInputStream(source, StandardOpenOption.READ,
                LinkOption.NOFOLLOW_LINKS)) {
            int count;
            while ((count = input.read(buffer)) != -1) {
                cancellation.check();
                output.write(buffer, 0, count);
                digest.update(buffer, 0, count);
                size += count;
            }
            cancellation.check();
        }
        return new ArchiveStore.PayloadFingerprint(size, ArchiveStore.lowercaseHex(digest.digest()));
    }

    private static ArchiveStore.PayloadFingerprint fingerprintFile(Path file,
            BackupCancellation cancellation) throws IOException {
        return fingerprintFile(file, cancellation, BackgroundIoLimiter.unlimited());
    }

    private static ArchiveStore.PayloadFingerprint fingerprintFile(Path file,
            BackupCancellation cancellation, BackgroundIoLimiter backgroundIo) throws IOException {
        byte[] buffer = new byte[PUBLISH_IO_BUFFER_BYTES];
        try (InputStream input = Files.newInputStream(file, StandardOpenOption.READ,
                LinkOption.NOFOLLOW_LINKS)) {
            return ArchiveStore.fingerprint(input, buffer, cancellation, backgroundIo);
        }
    }

    private static boolean existsFailClosed(Path path) throws IOException {
        try {
            Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return true;
        } catch (NoSuchFileException missing) {
            return false;
        }
    }

    private static void cleanupPublishTemp(Path path, Throwable failure) throws IOException {
        if (path == null) {
            return;
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException cleanupFailure) {
            if (failure == null) {
                throw cleanupFailure;
            }
            failure.addSuppressed(cleanupFailure);
        }
    }

    static final class PublishFileState {
        private final Path path;
        private final long size;
        private final long modifiedTimeMillis;
        private final Object fileKey;
        private final RestoredTreeVerifier.DosAttributeReader dosReader;

        private PublishFileState(Path path, BasicFileAttributes attributes,
                                 RestoredTreeVerifier.DosAttributeReader dosReader) {
            this.path = path;
            this.size = attributes.size();
            this.modifiedTimeMillis = attributes.lastModifiedTime().toMillis();
            this.fileKey = attributes.fileKey();
            this.dosReader = dosReader;
        }

        private static PublishFileState capture(Path path) throws IOException {
            return capture(path, RestoredTreeVerifier.DEFAULT_DOS_READER);
        }

        static PublishFileState capture(Path path,
                                        RestoredTreeVerifier.DosAttributeReader dosReader)
                throws IOException {
            Path absolute = path.toAbsolutePath().normalize();
            BasicFileAttributes attributes = Files.readAttributes(absolute,
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attributes.isRegularFile() || attributes.isSymbolicLink() || attributes.isOther()
                    || RestoredTreeVerifier.isWindowsReparsePoint(absolute, dosReader)
                    || !absolute.toRealPath().equals(absolute)) {
                throw new IOException("Publish path is not an unsymbolic regular file: "
                    + absolute);
            }
            return new PublishFileState(absolute, attributes, dosReader);
        }

        void verifyUnchanged() throws IOException {
            BasicFileAttributes current = currentAttributes();
            if (current.size() != size
                    || current.lastModifiedTime().toMillis() != modifiedTimeMillis
                    || fileKey != null && current.fileKey() != null
                        && !fileKey.equals(current.fileKey())) {
                throw new IOException("Existing archive changed during publish: " + path);
            }
        }

        private BasicFileAttributes currentAttributes() throws IOException {
            BasicFileAttributes current = Files.readAttributes(path,
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!current.isRegularFile() || current.isSymbolicLink() || current.isOther()
                    || RestoredTreeVerifier.isWindowsReparsePoint(path, dosReader)
                    || !path.toRealPath().equals(path)) {
                throw new IOException("Publish path is no longer an unsymbolic regular file: "
                    + path);
            }
            return current;
        }
    }

    static final class ArchiveBaseline {
        private final PublishFileState state;
        private final ArchiveStore.PayloadFingerprint fingerprint;

        private ArchiveBaseline(PublishFileState state,
                                ArchiveStore.PayloadFingerprint fingerprint) {
            this.state = state;
            this.fingerprint = fingerprint;
        }

        static ArchiveBaseline capture(Path path, BackupCancellation cancellation)
                throws IOException {
            return capture(path, cancellation, BackgroundIoLimiter.unlimited());
        }

        static ArchiveBaseline capture(Path path, BackupCancellation cancellation,
                                       BackgroundIoLimiter backgroundIo) throws IOException {
            PublishFileState state = PublishFileState.capture(path);
            ArchiveStore.PayloadFingerprint fingerprint =
                fingerprintFile(path, cancellation, backgroundIo);
            state.verifyUnchanged();
            return new ArchiveBaseline(state, fingerprint);
        }

        void verify(BackupCancellation cancellation) throws IOException {
            verifyMatches(fingerprint, cancellation);
        }

        void verifyMatches(ArchiveStore.PayloadFingerprint expected,
                           BackupCancellation cancellation) throws IOException {
            state.verifyUnchanged();
            ArchiveStore.PayloadFingerprint current = fingerprintFile(state.path, cancellation);
            state.verifyUnchanged();
            if (!ArchiveStore.sameFingerprint(current, expected)) {
                throw new IOException("Archive content changed during publish: " + state.path);
            }
        }
    }

    private static final class PreparedFile {
        private final Path path;
        private final ArchiveBaseline baseline;

        private PreparedFile(Path path, ArchiveBaseline baseline) {
            this.path = path;
            this.baseline = baseline;
        }
    }
}
