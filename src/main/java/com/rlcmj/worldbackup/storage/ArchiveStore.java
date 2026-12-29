package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackgroundIoLimiter;
import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.CompressionProfile;
import com.rlcmj.worldbackup.core.FileFingerprint;
import com.rlcmj.worldbackup.core.PortablePaths;
import com.rlcmj.worldbackup.core.SnapshotManifest;
import com.rlcmj.worldbackup.progress.ProgressSink;
import com.rlcmj.worldbackup.progress.ProgressStage;
import com.rlcmj.worldbackup.progress.ProgressStep;
import com.rlcmj.worldbackup.progress.ProgressUnit;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.CopyOption;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.zip.CRC32;
import java.util.zip.CheckedInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

public final class ArchiveStore {
    static final int BUFFER_SIZE = 8192;
    static final int ZIP_WRITE_BUFFER_SIZE = 65536;
    static final long MAX_MANIFEST_BYTES = 64L * 1024L * 1024L;
    private static final String MANIFEST_NAME = "manifest.json";
    private static final String DATA_PREFIX = "data/";

    /** Per-call payload observations; never used for validation or extraction decisions. */
    interface PayloadObserver {
        PayloadObserver NONE = new PayloadObserver() { };
        default void archiveOpened() { }
        /** Internal CRC/SHA/manifest checks completed; this does not authorize a restore chain. */
        default void archiveValidated() { }
        default void bytesRead(long bytes) { }
        default void bytesWritten(long bytes) { }
        default void fileRead() { }
        default void fileWritten() { }

        static PayloadObserver safe(PayloadObserver observer) {
            if (observer == null || observer == NONE) return NONE;
            return new PayloadObserver() {
                @Override public void archiveOpened() {
                    try { observer.archiveOpened(); } catch (Throwable ignored) { }
                }
                @Override public void archiveValidated() {
                    try { observer.archiveValidated(); } catch (Throwable ignored) { }
                }
                @Override public void bytesRead(long bytes) {
                    try { observer.bytesRead(bytes); } catch (Throwable ignored) { }
                }
                @Override public void bytesWritten(long bytes) {
                    try { observer.bytesWritten(bytes); } catch (Throwable ignored) { }
                }
                @Override public void fileRead() {
                    try { observer.fileRead(); } catch (Throwable ignored) { }
                }
                @Override public void fileWritten() {
                    try { observer.fileWritten(); } catch (Throwable ignored) { }
                }
            };
        }
    }

    interface PublishOperations {
        void move(Path source, Path target, CopyOption... options) throws IOException;

        OutputStream newOutputStream(Path path, OpenOption... options) throws IOException;

        void beforeFallbackMove(Path source) throws IOException;
    }

    private static final PublishOperations NIO_PUBLISH = new PublishOperations() {
        @Override
        public void move(Path source, Path target, CopyOption... options) throws IOException {
            Files.move(source, target, options);
        }

        @Override
        public OutputStream newOutputStream(Path path, OpenOption... options)
                throws IOException {
            return Files.newOutputStream(path, options);
        }

        @Override
        public void beforeFallbackMove(Path source) {
            // Test seam. Production publishing has no work between final verification and move.
        }
    };

    private final ArchiveManifestCodec manifestCodec = new ArchiveManifestCodec();
    private final ArchivePublisher publisher;

    public ArchiveStore() {
        this(NIO_PUBLISH);
    }

    ArchiveStore(PublishOperations publishOperations) {
        this.publisher = new ArchivePublisher(
            Objects.requireNonNull(publishOperations, "publishOperations"),
            ArchiveStore::validateZip);
    }

    public Path write(Path repo, String archiveName, Path worldRoot,
                      SnapshotManifest manifest, List<String> includedPaths,
                      List<String> deletedPaths, BackupCancellation cancellation)
            throws BackupException {
        return write(repo, archiveName, worldRoot, manifest, includedPaths, deletedPaths,
            cancellation, CompressionProfile.BALANCED);
    }

    public Path write(Path repo, String archiveName, Path worldRoot,
                      SnapshotManifest manifest, List<String> includedPaths,
                      List<String> deletedPaths, BackupCancellation cancellation,
                      CompressionProfile profile) throws BackupException {
        return write(repo, archiveName, worldRoot, manifest, includedPaths, deletedPaths,
            cancellation, profile, ProgressSink.NONE);
    }

    public Path write(Path repo, String archiveName, Path worldRoot,
            SnapshotManifest manifest, List<String> includedPaths, List<String> deletedPaths,
            BackupCancellation cancellation, CompressionProfile profile, ProgressSink progress)
            throws BackupException {
        return write(repo, archiveName, worldRoot, manifest, includedPaths, deletedPaths,
            cancellation, profile, progress, BackgroundIoLimiter.unlimited());
    }

    public Path write(Path repo, String archiveName, Path worldRoot,
            SnapshotManifest manifest, List<String> includedPaths, List<String> deletedPaths,
            BackupCancellation cancellation, CompressionProfile profile, ProgressSink progress,
            BackgroundIoLimiter backgroundIo) throws BackupException {
        progress = ProgressSink.safe(progress);
        Objects.requireNonNull(repo, "repo");
        Objects.requireNonNull(worldRoot, "worldRoot");
        Objects.requireNonNull(manifest, "manifest");
        Objects.requireNonNull(cancellation, "cancellation");
        Objects.requireNonNull(profile, "profile");
        Objects.requireNonNull(backgroundIo, "backgroundIo");

        Path staging = null;
        try {
            cancellation.check();
            String safeArchiveName = PortablePaths.requireSafeBasename(archiveName);
            SnapshotManifest safeManifest = ArchiveManifestCodec.validatedManifest(manifest);
            List<String> included = ArchiveManifestCodec.validatedPaths(includedPaths, "includedPaths");
            List<String> deleted = ArchiveManifestCodec.validatedPaths(deletedPaths, "deletedPaths");
            ArchiveManifestCodec.validateRelationships(safeManifest, included, deleted);

            Path repository = repo.toAbsolutePath().normalize();
            Files.createDirectories(repository);
            Path resolvedRepository = repository.toRealPath();
            Path target = resolvedRepository.resolve(safeArchiveName).normalize();
            ArchiveExtractor.requireContained(resolvedRepository, target, safeArchiveName);
            Path resolvedRoot = ArchiveExtractor.requireUnsymbolicDirectory(worldRoot, "worldRoot");
            byte[] encodedManifest = manifestCodec.encode(safeManifest, included, deleted);

            staging = Files.createTempFile(resolvedRepository,
                "." + safeArchiveName + "-", ".building");
            long includedBytes = 0L;
            for (String path : included) {
                long size = safeManifest.get(path).getSize();
                if (size > Long.MAX_VALUE - includedBytes) {
                    includedBytes = -1L;
                    break;
                }
                includedBytes += size;
            }
            ProgressStep writing = progress.begin(ProgressStage.ARCHIVE_WRITE,
                ProgressUnit.BYTES, includedBytes);
            writeZip(staging, resolvedRoot, safeManifest, included,
                encodedManifest, cancellation, profile, writing, backgroundIo);
            writing.complete();
            ProgressStep verifying = progress.begin(ProgressStage.ARCHIVE_VERIFY, ProgressUnit.NONE, -1);
            validateZip(staging, cancellation, backgroundIo);
            ArchivePublisher.ArchiveBaseline verifiedBaseline =
                ArchivePublisher.ArchiveBaseline.capture(staging, cancellation, backgroundIo);
            verifying.complete();

            ProgressStep publishing = progress.begin(ProgressStage.PUBLISH, ProgressUnit.NONE, -1);
            publisher.publishVerified(staging, target, verifiedBaseline, cancellation);
            publishing.complete();
            return target;
        } catch (InterruptedIOException failure) {
            throw new BackupException("worldbackup.error.cancelled", failure);
        } catch (IllegalArgumentException | NullPointerException failure) {
            throw new BackupException("worldbackup.error.archive_write", failure);
        } catch (IOException failure) {
            throw new BackupException("worldbackup.error.archive_write", failure);
        } finally {
            if (staging != null) {
                try {
                    Files.deleteIfExists(staging);
                } catch (IOException ignored) {
                    // The primary failure is more useful; a later cleanup can remove this file.
                }
            }
        }
    }

    public SnapshotManifest readManifest(Path archive) throws BackupException {
        return readManifest(archive, null);
    }

    public SnapshotManifest readManifest(Path archive, BackupCancellation cancellation)
            throws BackupException {
        return readDescription(archive, cancellation).getSnapshot();
    }

    public ArchiveDescription readDescription(Path archive, BackupCancellation cancellation)
            throws BackupException {
        return readDescription(archive, cancellation, PayloadObserver.NONE);
    }

    ArchiveDescription readDescription(Path archive, BackupCancellation cancellation,
                                       PayloadObserver observer) throws BackupException {
        return readDescription(archive, cancellation, observer, BackgroundIoLimiter.unlimited());
    }

    ArchiveDescription readDescription(Path archive, BackupCancellation cancellation,
            PayloadObserver observer, BackgroundIoLimiter backgroundIo) throws BackupException {
        Objects.requireNonNull(archive, "archive");
        Objects.requireNonNull(backgroundIo, "backgroundIo");
        try (ValidatedArchive validated = openValidatedArchive(archive, cancellation,
                PayloadObserver.safe(observer), backgroundIo)) {
            return new ArchiveDescription(validated.metadata.snapshot,
                validated.metadata.included, validated.metadata.deleted);
        } catch (InterruptedIOException failure) {
            throw new BackupException("worldbackup.error.cancelled", failure);
        } catch (BackupException failure) {
            throw failure;
        } catch (IOException | RuntimeException failure) {
            throw corruptArchive(failure);
        }
    }

    public static final class ArchiveDescription {
        private final SnapshotManifest snapshot;
        private final List<String> included;
        private final List<String> deleted;

        private ArchiveDescription(SnapshotManifest snapshot, List<String> included,
                                   List<String> deleted) {
            this.snapshot = snapshot;
            this.included = Collections.unmodifiableList(new ArrayList<>(included));
            this.deleted = Collections.unmodifiableList(new ArrayList<>(deleted));
        }

        public SnapshotManifest getSnapshot() { return snapshot; }
        public List<String> getIncluded() { return included; }
        public List<String> getDeleted() { return deleted; }
    }

    public void extract(Path archive, Path target) throws BackupException {
        extract(archive, target, PayloadObserver.NONE);
    }

    void extract(Path archive, Path target, PayloadObserver observer) throws BackupException {
        Objects.requireNonNull(archive, "archive");
        Objects.requireNonNull(target, "target");
        PayloadObserver safeObserver = PayloadObserver.safe(observer);
        try (ValidatedArchive validated = openValidatedArchive(archive, null, safeObserver)) {
            Path targetRoot = ArchiveExtractor.createUnsymbolicTargetRoot(target);
            byte[] buffer = new byte[BUFFER_SIZE];
            MessageDigest digest = sha256();
            Set<Path> createdParents = new HashSet<>();
            for (DataEntry dataEntry : validated.dataEntries) {
                ArchiveExtractor.extractEntry(validated.zip, dataEntry, targetRoot,
                    validated.metadata.snapshot.get(dataEntry.relative), safeObserver, null, buffer,
                    digest, createdParents);
            }
        } catch (BackupException failure) {
            throw failure;
        } catch (IOException | RuntimeException failure) {
            throw new BackupException("worldbackup.error.archive_extract", failure);
        }
    }

    /** Reopens and validates every payload, including archives with no selected final files. */
    void extractSelected(Path archive, Path target, ArchiveDescription expectedArchive,
            Map<String, FileFingerprint> selected, PayloadObserver observer) throws BackupException {
        Objects.requireNonNull(archive, "archive");
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(expectedArchive, "expectedArchive");
        Objects.requireNonNull(selected, "selected");
        PayloadObserver safeObserver = PayloadObserver.safe(observer);
        try {
            Path targetRoot = target.toAbsolutePath().normalize();
            Files.createDirectories(targetRoot);
            BasicFileAttributes targetIdentity = ArchiveExtractor.readTargetIdentity(targetRoot);
            try (ValidatedArchive validated = openValidatedArchive(archive, null, safeObserver)) {
                ArchiveManifestCodec.ArchiveManifest actual = validated.metadata;
                if (!actual.snapshot.equals(expectedArchive.snapshot)
                        || !actual.included.equals(expectedArchive.included)
                        || !actual.deleted.equals(expectedArchive.deleted)) {
                    throw new BackupException("worldbackup.error.restore_chain");
                }
                Map<String, FileFingerprint> wanted = new TreeMap<>(selected);
                Set<String> included = new HashSet<>(actual.included);
                for (Map.Entry<String, FileFingerprint> file : wanted.entrySet()) {
                    FileFingerprint source = actual.snapshot.get(file.getKey());
                    FileFingerprint expected = file.getValue();
                    if (!included.contains(file.getKey()) || source == null || expected == null
                            || source.getSize() != expected.getSize()
                            || !source.getSha256().equals(expected.getSha256())) {
                        throw new BackupException("worldbackup.error.restore_chain");
                    }
                }
                ArchiveExtractor.requireTargetIdentity(targetRoot, targetIdentity);
                byte[] buffer = new byte[BUFFER_SIZE];
                MessageDigest digest = sha256();
                Set<Path> createdParents = new HashSet<>();
                for (DataEntry entry : validated.dataEntries) {
                    FileFingerprint expected = wanted.get(entry.relative);
                    if (expected != null) {
                        ArchiveExtractor.extractEntry(validated.zip, entry, targetRoot, expected,
                            safeObserver, targetIdentity, buffer, digest, createdParents);
                    }
                }
                ArchiveExtractor.requireTargetIdentity(targetRoot, targetIdentity);
            }
        } catch (BackupException failure) {
            throw failure;
        } catch (IOException | RuntimeException failure) {
            throw new BackupException("worldbackup.error.archive_extract", failure);
        }
    }

    private void writeZip(Path staging, Path worldRoot, SnapshotManifest manifest,
                          List<String> included, byte[] encodedManifest,
                          BackupCancellation cancellation, CompressionProfile profile,
                          ProgressStep progress, BackgroundIoLimiter backgroundIo)
            throws IOException, BackupException {
        try (OutputStream file = Files.newOutputStream(staging, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING);
             BufferedOutputStream buffered = new BufferedOutputStream(file, ZIP_WRITE_BUFFER_SIZE);
             ZipOutputStream zip = new ZipOutputStream(buffered, StandardCharsets.UTF_8)) {
            zip.setLevel(profile.getLevel());
            byte[] buffer = new byte[BUFFER_SIZE];
            MessageDigest digest = sha256();
            for (String relative : included) {
                cancellation.check();
                SourceState state = SourceState.capture(worldRoot, relative);
                ZipEntry entry = deterministicEntry(DATA_PREFIX + relative);
                zip.putNextEntry(entry);
                digest.reset();
                long copied = 0L;
                try (InputStream raw = Files.newInputStream(state.path,
                        StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
                     InputStream input = new BufferedInputStream(raw, ZIP_WRITE_BUFFER_SIZE)) {
                    int count;
                    while ((count = input.read(buffer)) != -1) {
                        cancellation.check();
                        backgroundIo.acquire(count, cancellation);
                        zip.write(buffer, 0, count);
                        progress.advance(count);
                        digest.update(buffer, 0, count);
                        copied += count;
                    }
                }
                zip.closeEntry();
                state.verify();
                FileFingerprint expected = manifest.get(relative);
                if (copied != expected.getSize()
                        || !lowercaseHex(digest.digest()).equals(expected.getSha256())
                        || state.modifiedTimeMillis != expected.getModifiedTimeMillis()) {
                    throw new IOException("File no longer matches snapshot: " + relative);
                }
            }

            cancellation.check();
            zip.putNextEntry(deterministicEntry(MANIFEST_NAME));
            zip.write(encodedManifest);
            zip.closeEntry();
        }
    }

    private static ZipEntry deterministicEntry(String name) {
        ZipEntry entry = new ZipEntry(name);
        entry.setTime(0L);
        return entry;
    }

    private static void validateZip(Path archive, BackupCancellation cancellation,
                                    BackgroundIoLimiter backgroundIo) throws IOException {
        try (ValidatedArchive ignored = openValidatedArchive(archive, cancellation,
                PayloadObserver.NONE, backgroundIo)) {
            // Opening performs a complete central-directory, CRC, and manifest read-back.
        } catch (BackupException failure) {
            throw new IOException("Written archive failed read-back validation", failure);
        }
    }

    private static ValidatedArchive openValidatedArchive(Path archive,
            BackupCancellation cancellation, PayloadObserver observer)
            throws IOException, BackupException {
        return openValidatedArchive(archive, cancellation, observer, BackgroundIoLimiter.unlimited());
    }

    private static ValidatedArchive openValidatedArchive(Path archive,
            BackupCancellation cancellation, PayloadObserver observer, BackgroundIoLimiter backgroundIo)
            throws IOException, BackupException {
        if (cancellation != null) cancellation.check();
        ArchiveExtractor.requireUnsymbolicRegularFile(archive, "archive");
        ZipFile zip = null;
        Set<String> names = new HashSet<>();
        Set<String> portableNames = new HashSet<>();
        byte[] manifest = null;
        byte[] buffer = new byte[BUFFER_SIZE];
        Map<String, PayloadFingerprint> payloads = new TreeMap<>();
        List<DataEntry> dataEntries = new ArrayList<>();
        try {
            zip = new ZipFile(archive.toFile(), StandardCharsets.UTF_8);
            observer.archiveOpened();
            CRC32 crc = new CRC32();
            MessageDigest digest = sha256();
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                if (cancellation != null) {
                    cancellation.check();
                }
                ZipEntry entry = entries.nextElement();
                String name = validateEntryName(entry);
                if (!names.add(name)
                        || !portableNames.add(name.toLowerCase(Locale.ROOT))) {
                    throw corruptArchive(null);
                }
                crc.reset();
                long uncompressedSize;
                try (InputStream input = new CheckedInputStream(
                        zip.getInputStream(entry), crc)) {
                    if (MANIFEST_NAME.equals(name)) {
                        if (manifest != null) {
                            throw corruptArchive(null);
                        }
                        ByteArrayOutputStream output = new ByteArrayOutputStream();
                        uncompressedSize = drain(input, buffer, output, cancellation,
                            MAX_MANIFEST_BYTES);
                        manifest = output.toByteArray();
                    } else if (name.startsWith(DATA_PREFIX)) {
                        String relative = name.substring(DATA_PREFIX.length());
                        if (relative.isEmpty()) {
                            throw corruptArchive(null);
                        }
                        digest.reset();
                        PayloadFingerprint payload = fingerprint(observeReads(input, observer),
                            buffer, digest, cancellation, backgroundIo);
                        observer.fileRead();
                        uncompressedSize = payload.size;
                        payloads.put(relative, payload);
                        dataEntries.add(new DataEntry(entry, relative));
                    } else {
                        uncompressedSize = drain(input, buffer, null, cancellation,
                            Long.MAX_VALUE);
                    }
                }
                verifyEntryIntegrity(entry, uncompressedSize, crc.getValue());
            }
            if (manifest == null) {
                throw corruptArchive(null);
            }
            ArchiveManifestCodec.ArchiveManifest metadata = ArchiveManifestCodec.parse(manifest);
            if (!payloads.keySet().equals(new TreeSet<>(metadata.included))) {
                throw corruptArchive(null);
            }
            for (String relative : metadata.included) {
                FileFingerprint expected = metadata.snapshot.get(relative);
                PayloadFingerprint actual = payloads.get(relative);
                if (expected == null || actual.size != expected.getSize()
                        || !actual.sha256.equals(expected.getSha256())) {
                    throw corruptArchive(null);
                }
            }
            if (cancellation != null) {
                cancellation.check();
            }
            observer.archiveValidated();
            return new ValidatedArchive(zip, metadata,
                Collections.unmodifiableList(dataEntries));
        } catch (InterruptedIOException failure) {
            closeOnFailure(zip, failure);
            throw failure;
        } catch (BackupException failure) {
            closeOnFailure(zip, failure);
            throw failure;
        } catch (IOException | RuntimeException | OutOfMemoryError failure) {
            closeOnFailure(zip, failure);
            throw corruptArchive(failure instanceof OutOfMemoryError ? null : failure);
        }
    }

    static PayloadFingerprint fingerprint(InputStream input, byte[] buffer,
                                          BackupCancellation cancellation) throws IOException {
        return fingerprint(input, buffer, cancellation, BackgroundIoLimiter.unlimited());
    }

    static PayloadFingerprint fingerprint(InputStream input, byte[] buffer,
            BackupCancellation cancellation, BackgroundIoLimiter backgroundIo) throws IOException {
        return fingerprint(input, buffer, sha256(), cancellation, backgroundIo);
    }

    private static PayloadFingerprint fingerprint(InputStream input, byte[] buffer,
            MessageDigest digest, BackupCancellation cancellation,
            BackgroundIoLimiter backgroundIo) throws IOException {
        long size = 0L;
        while (true) {
            if (cancellation != null) {
                cancellation.check();
            }
            int count = input.read(buffer);
            if (count == -1) {
                break;
            }
            backgroundIo.acquire(count, cancellation);
            digest.update(buffer, 0, count);
            size += count;
        }
        return new PayloadFingerprint(size, lowercaseHex(digest.digest()));
    }

    static boolean sameFingerprint(PayloadFingerprint first, PayloadFingerprint second) {
        return first.size == second.size && first.sha256.equals(second.sha256);
    }

    static InputStream observeReads(InputStream input, PayloadObserver observer) {
        if (observer == PayloadObserver.NONE) return input;
        return new FilterInputStream(input) {
            @Override public int read() throws IOException {
                int value = in.read();
                if (value != -1) observer.bytesRead(1);
                return value;
            }
            @Override public int read(byte[] bytes, int offset, int length) throws IOException {
                int count = in.read(bytes, offset, length);
                if (count > 0) observer.bytesRead(count);
                return count;
            }
        };
    }

    static MessageDigest sha256() throws IOException {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException failure) {
            throw new IOException("SHA-256 is unavailable", failure);
        }
    }

    static String lowercaseHex(byte[] bytes) {
        String digits = "0123456789abcdef";
        char[] characters = new char[bytes.length * 2];
        for (int index = 0; index < bytes.length; index++) {
            int value = bytes[index] & 0xff;
            characters[index * 2] = digits.charAt(value >>> 4);
            characters[index * 2 + 1] = digits.charAt(value & 0x0f);
        }
        return new String(characters);
    }

    static BackupException corruptArchive(Throwable cause) {
        return cause == null
            ? new BackupException("worldbackup.error.archive_corrupt")
            : new BackupException("worldbackup.error.archive_corrupt", cause);
    }

    private static void closeOnFailure(ZipFile zip, Throwable failure) {
        if (zip == null) {
            return;
        }
        try {
            zip.close();
        } catch (IOException closeFailure) {
            failure.addSuppressed(closeFailure);
        }
    }

    private static long drain(InputStream input, byte[] buffer, OutputStream copy,
                              BackupCancellation cancellation, long maxBytes)
            throws IOException, BackupException {
        long size = 0L;
        while (true) {
            if (cancellation != null) {
                cancellation.check();
            }
            int count = input.read(buffer);
            if (count == -1) {
                break;
            }
            if (count > maxBytes - size) {
                throw corruptArchive(null);
            }
            if (copy != null) {
                copy.write(buffer, 0, count);
            }
            size += count;
        }
        return size;
    }

    private static void verifyEntryIntegrity(ZipEntry entry, long size, long crc)
            throws BackupException {
        if (entry.getSize() < 0L || entry.getSize() != size
                || entry.getCrc() < 0L || entry.getCrc() != crc) {
            throw corruptArchive(null);
        }
    }

    private static String validateEntryName(ZipEntry entry) throws BackupException {
        if (entry.isDirectory()) {
            throw corruptArchive(null);
        }
        String original = entry.getName();
        try {
            return PortablePaths.normalizeRelativePath(original);
        } catch (IllegalArgumentException | NullPointerException failure) {
            throw corruptArchive(failure);
        }
    }

    private static final class ValidatedArchive implements AutoCloseable {
        private final ZipFile zip;
        private final ArchiveManifestCodec.ArchiveManifest metadata;
        private final List<DataEntry> dataEntries;

        private ValidatedArchive(ZipFile zip, ArchiveManifestCodec.ArchiveManifest metadata,
                                 List<DataEntry> dataEntries) {
            this.zip = zip;
            this.metadata = metadata;
            this.dataEntries = dataEntries;
        }

        @Override
        public void close() throws IOException {
            zip.close();
        }
    }

    static final class DataEntry {
        final ZipEntry entry;
        final String relative;

        DataEntry(ZipEntry entry, String relative) {
            this.entry = entry;
            this.relative = relative;
        }
    }

    static final class PayloadFingerprint {
        final long size;
        final String sha256;

        PayloadFingerprint(long size, String sha256) {
            this.size = size;
            this.sha256 = sha256;
        }
    }

    static final class SourceState {
        private final Path path;
        private final Path root;
        private final String relative;
        private final long size;
        private final long modifiedTimeMillis;
        private final Object fileKey;
        private final RestoredTreeVerifier.DosAttributeReader dosReader;

        private SourceState(Path path, Path root, String relative,
                            BasicFileAttributes attributes,
                            RestoredTreeVerifier.DosAttributeReader dosReader) {
            this.path = path;
            this.root = root;
            this.relative = relative;
            this.size = attributes.size();
            this.modifiedTimeMillis = attributes.lastModifiedTime().toMillis();
            this.fileKey = attributes.fileKey();
            this.dosReader = dosReader;
        }

        private static SourceState capture(Path root, String relative)
                throws IOException, BackupException {
            return capture(root, relative, RestoredTreeVerifier.DEFAULT_DOS_READER);
        }

        static SourceState capture(Path root, String relative,
                                   RestoredTreeVerifier.DosAttributeReader dosReader)
                throws IOException, BackupException {
            Path path = root.resolve(relative).normalize();
            ArchiveExtractor.requireContained(root, path, relative);
            BasicFileAttributes attributes = verifyComponents(root, path, relative, dosReader);
            return new SourceState(path, root, relative, attributes, dosReader);
        }

        void verify() throws IOException, BackupException {
            BasicFileAttributes current = verifyComponents(root, path, relative, dosReader);
            if (current.size() != size
                    || current.lastModifiedTime().toMillis() != modifiedTimeMillis
                    || fileKey != null && current.fileKey() != null
                        && !fileKey.equals(current.fileKey())) {
                throw new IOException("Backup source changed while reading: " + relative);
            }
        }

        private static BasicFileAttributes verifyComponents(
                Path root, Path path, String relative,
                RestoredTreeVerifier.DosAttributeReader dosReader)
                throws IOException, BackupException {
            Path current = root;
            Path withinRoot = root.relativize(path);
            int index = 0;
            BasicFileAttributes leafAttributes = null;
            for (Path segment : withinRoot) {
                current = current.resolve(segment);
                BasicFileAttributes attributes = Files.readAttributes(current,
                    BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                boolean last = ++index == withinRoot.getNameCount();
                if (attributes.isSymbolicLink() || attributes.isOther()
                        || RestoredTreeVerifier.isWindowsReparsePoint(current, dosReader)
                        || last && !attributes.isRegularFile()
                        || !last && !attributes.isDirectory()) {
                    throw new BackupException("worldbackup.error.path_escape", relative);
                }
                Path real = current.toRealPath();
                ArchiveExtractor.requireContained(root, real, relative);
                if (!real.equals(current.toAbsolutePath().normalize())) {
                    throw new BackupException("worldbackup.error.path_escape", relative);
                }
                if (last) {
                    leafAttributes = attributes;
                }
            }
            if (leafAttributes == null) {
                throw new BackupException("worldbackup.error.path_escape", relative);
            }
            return leafAttributes;
        }
    }
}
