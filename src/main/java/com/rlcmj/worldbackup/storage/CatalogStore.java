package com.rlcmj.worldbackup.storage;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonIOException;
import com.rlcmj.worldbackup.core.BackupCatalog;
import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.BackupMode;
import com.rlcmj.worldbackup.core.BackupStorageFormat;
import com.rlcmj.worldbackup.core.BackupVersion;
import com.rlcmj.worldbackup.core.FileFingerprint;
import com.rlcmj.worldbackup.core.PortablePaths;
import com.rlcmj.worldbackup.core.SnapshotManifest;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.Writer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Map;
import java.util.Objects;

public final class CatalogStore {
    private static final String INDEX_NAME = "index.json";
    // Bounds recursive parsing so hostile unknown fields cannot exhaust the JVM stack.
    static final int MAX_JSON_DEPTH = 128;
    static final int MAX_INDEX_CHARS = 64 * 1024 * 1024;
    private final Gson gson = new GsonBuilder().setPrettyPrinting().create();
    private final AtomicWriter atomicWriter;
    private final int maxIndexChars;
    private final ParseObserver parseObserver;

    public CatalogStore() {
        this((target, writer, publishGuard) ->
            AtomicFiles.write(target, writer, publishGuard), MAX_INDEX_CHARS, null);
    }

    CatalogStore(AtomicWriter atomicWriter) {
        this(atomicWriter, MAX_INDEX_CHARS, null);
    }

    CatalogStore(AtomicWriter atomicWriter, int maxIndexChars) {
        this(atomicWriter, maxIndexChars, null);
    }

    CatalogStore(AtomicWriter atomicWriter, int maxIndexChars,
                 ParseObserver parseObserver) {
        this.atomicWriter = Objects.requireNonNull(atomicWriter, "atomicWriter");
        if (maxIndexChars < 1) throw new IllegalArgumentException("maxIndexChars");
        this.maxIndexChars = maxIndexChars;
        this.parseObserver = parseObserver;
    }

    interface AtomicWriter {
        void write(Path target, AtomicFiles.IOConsumer<OutputStream> writer,
                   AtomicFiles.PublishGuard publishGuard) throws IOException;
    }

    @FunctionalInterface
    interface ParseObserver {
        void beforeValue() throws IOException;
    }

    @FunctionalInterface
    interface PublicationValidation {
        void validate() throws BackupException;
    }

    public void save(Path repository, BackupCatalog catalog) throws BackupException {
        save(repository, catalog, new BackupCancellation());
    }

    public void save(Path repository, BackupCatalog catalog,
                     BackupCancellation cancellation) throws BackupException {
        save(repository, catalog, cancellation, () -> { });
    }

    public void saveReplacing(Path repository, StampedCatalog original, BackupCatalog updated,
                              BackupCancellation cancellation) throws BackupException {
        save(repository, updated, cancellation, () -> {
            if (!matchesStamp(repository, original, cancellation)) {
                throw new BackupException("worldbackup.error.catalog_write");
            }
        });
    }

    void save(Path repository, BackupCatalog catalog, BackupCancellation cancellation,
              PublicationValidation validation) throws BackupException {
        Objects.requireNonNull(cancellation, "cancellation");
        Objects.requireNonNull(validation, "validation");
        validate(catalog);
        try {
            atomicWriter.write(repository.resolve(INDEX_NAME),
                output -> writeCatalog(output, catalog),
                new AtomicFiles.PublishGuard() {
                    @Override public void publish(AtomicFiles.IOAction publication)
                            throws IOException {
                        validateBeforePublication(validation);
                        cancellation.publish(publication::run);
                    }

                    @Override public void publish(AtomicFiles.IOAction publication,
                                                  AtomicFiles.IOAction rollback)
                            throws IOException {
                        validateBeforePublication(validation);
                        cancellation.publish(publication::run, rollback::run);
                    }

                    @Override public boolean supportsRollback() { return true; }
                });
        } catch (PublicationValidationIOException failure) {
            for (Throwable cleanupFailure : failure.getSuppressed()) {
                failure.validationFailure.addSuppressed(cleanupFailure);
            }
            throw failure.validationFailure;
        } catch (CatalogTooLargeException failure) {
            throw new BackupException("worldbackup.error.catalog_too_large", failure);
        } catch (InterruptedIOException failure) {
            throw new BackupException("worldbackup.error.cancelled", failure);
        } catch (JsonIOException failure) {
            CatalogTooLargeException tooLarge = findTooLarge(failure);
            if (tooLarge != null) {
                throw new BackupException("worldbackup.error.catalog_too_large", tooLarge);
            }
            throw new BackupException("worldbackup.error.catalog_write", failure);
        } catch (IOException failure) {
            throw new BackupException("worldbackup.error.catalog_write", failure);
        } catch (OutOfMemoryError failure) {
            throw new BackupException("worldbackup.error.catalog_too_large", failure);
        }
    }

    private static void validateBeforePublication(PublicationValidation validation)
            throws PublicationValidationIOException {
        try {
            validation.validate();
        } catch (BackupException failure) {
            throw new PublicationValidationIOException(failure);
        }
    }

    private static final class PublicationValidationIOException extends IOException {
        private final BackupException validationFailure;
        private PublicationValidationIOException(BackupException failure) {
            super(failure);
            validationFailure = failure;
        }
    }

    private void writeCatalog(OutputStream output, BackupCatalog catalog) throws IOException {
        BufferedOutputStream buffered = new BufferedOutputStream(output, 65536);
        LimitedWriter writer = new LimitedWriter(
            new OutputStreamWriter(buffered, StandardCharsets.UTF_8), maxIndexChars);
        try {
            gson.toJson(catalog, writer);
            writer.flush();
            buffered.flush();
        } catch (JsonIOException failure) {
            CatalogTooLargeException tooLarge = findTooLarge(failure);
            if (tooLarge != null) throw tooLarge;
            throw failure;
        }
    }

    public BackupCatalog load(Path repository) throws BackupException {
        return load(repository, null);
    }

    public BackupCatalog load(Path repository, BackupCancellation cancellation)
            throws BackupException {
        Path repo = repository.toAbsolutePath().normalize();
        Path index = repo.resolve(INDEX_NAME);
        try {
            BasicFileAttributes repoAttr = Files.readAttributes(repo,
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!repoAttr.isDirectory() || repoAttr.isSymbolicLink() || repoAttr.isOther()
                    || RestoredTreeVerifier.isWindowsReparsePoint(repo)) {
                throw new BackupException("worldbackup.error.path_escape");
            }
            BasicFileAttributes attributes = Files.readAttributes(index,
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attributes.isRegularFile() || attributes.isSymbolicLink() || attributes.isOther()
                    || RestoredTreeVerifier.isWindowsReparsePoint(index)) {
                throw new BackupException("worldbackup.error.path_escape");
            }
            try (Reader reader = new InputStreamReader(
                    new BufferedInputStream(
                        Files.newInputStream(index, LinkOption.NOFOLLOW_LINKS), 65536),
                    StandardCharsets.UTF_8.newDecoder())) {
                return StrictCatalogReader.read(reader, maxIndexChars, cancellation, parseObserver);
            }
        } catch (BackupException failure) {
            throw failure;
        } catch (InterruptedIOException failure) {
            throw new BackupException("worldbackup.error.cancelled", failure);
        } catch (IOException failure) {
            throw new BackupException("worldbackup.error.catalog_read", failure);
        } catch (OutOfMemoryError failure) {
            throw new BackupException("worldbackup.error.catalog_too_large", failure);
        }
    }

    /** Captures the bytes consumed by the strict parser without a second catalog read. */
    public StampedCatalog loadStamped(Path repository, BackupCancellation cancellation)
            throws BackupException {
        Path index = repository.resolve(INDEX_NAME);
        try {
            cancellation.check();
            IndexIdentity identity = IndexIdentity.capture(repository, index);
            MessageDigest digest = catalogDigest();
            BackupCatalog catalog;
            try (Reader reader = new InputStreamReader(new DigestInputStream(
                    new BufferedInputStream(
                        Files.newInputStream(index, LinkOption.NOFOLLOW_LINKS), 65536),
                    digest), StandardCharsets.UTF_8.newDecoder())) {
                catalog = StrictCatalogReader.read(reader, maxIndexChars, cancellation, parseObserver);
            }
            cancellation.check();
            if (!identity.matches(IndexIdentity.capture(repository, index))) {
                throw new IOException("catalog changed while it was read");
            }
            return new StampedCatalog(catalog, identity, digest.digest());
        } catch (BackupException failure) {
            if (failure.getCause() instanceof ClosedByInterruptException) {
                throw new BackupException("worldbackup.error.cancelled", failure);
            }
            throw failure;
        } catch (InterruptedIOException | ClosedByInterruptException failure) {
            throw new BackupException("worldbackup.error.cancelled", failure);
        } catch (IOException failure) {
            throw new BackupException("worldbackup.error.catalog_read", failure);
        } catch (OutOfMemoryError failure) {
            throw new BackupException("worldbackup.error.catalog_too_large", failure);
        }
    }

    /** Reauthenticates an already parsed index with bounded memory and byte count. */
    public boolean matchesStamp(Path repository, StampedCatalog stamp, BackupCancellation cancellation)
            throws BackupException {
        Path index = repository.resolve(INDEX_NAME);
        try {
            cancellation.check();
            IndexIdentity identity = IndexIdentity.capture(repository, index);
            if (!stamp.identity.matches(identity) || identity.index.size() > 3L * maxIndexChars) {
                return false;
            }
            MessageDigest digest = catalogDigest();
            long remaining = identity.index.size();
            try (DigestInputStream input = new DigestInputStream(
                    Files.newInputStream(index, LinkOption.NOFOLLOW_LINKS), digest)) {
                byte[] buffer = new byte[65536];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    cancellation.check();
                    remaining -= count;
                    if (remaining < 0) return false;
                }
            }
            cancellation.check();
            return remaining == 0 && MessageDigest.isEqual(stamp.digest, digest.digest())
                && identity.matches(IndexIdentity.capture(repository, index));
        } catch (InterruptedIOException | ClosedByInterruptException failure) {
            throw new BackupException("worldbackup.error.cancelled", failure);
        } catch (NoSuchFileException absent) {
            return false;
        } catch (IOException failure) {
            throw new BackupException("worldbackup.error.catalog_read", failure);
        }
    }

    private static MessageDigest catalogDigest() throws IOException {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException failure) { throw new IOException(failure); }
    }

    public static final class StampedCatalog {
        private final BackupCatalog catalog;
        private final IndexIdentity identity;
        private final byte[] digest;

        private StampedCatalog(BackupCatalog catalog, IndexIdentity identity, byte[] digest) {
            this.catalog = catalog;
            this.identity = identity;
            this.digest = digest;
        }

        public BackupCatalog getCatalog() { return catalog; }
    }

    private static final class IndexIdentity {
        private final Path realRepository;
        private final BasicFileAttributes repository;
        private final BasicFileAttributes index;

        private IndexIdentity(Path realRepository, BasicFileAttributes repository,
                              BasicFileAttributes index) {
            this.realRepository = realRepository;
            this.repository = repository;
            this.index = index;
        }

        private static IndexIdentity capture(Path repository, Path index) throws IOException {
            BasicFileAttributes directory = Files.readAttributes(repository,
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            BasicFileAttributes file = Files.readAttributes(index,
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!directory.isDirectory() || directory.isOther() || directory.isSymbolicLink()
                    || RestoredTreeVerifier.isWindowsReparsePoint(repository)
                    || !file.isRegularFile() || file.isOther() || file.isSymbolicLink()
                    || RestoredTreeVerifier.isWindowsReparsePoint(index)) {
                throw new IOException("unsafe catalog or repository");
            }
            Path realRepository = repository.toRealPath();
            if (!realRepository.equals(repository.toAbsolutePath().normalize())) {
                throw new IOException("repository path changed");
            }
            return new IndexIdentity(realRepository, directory, file);
        }

        private boolean matches(IndexIdentity current) {
            return realRepository.equals(current.realRepository)
                && sameFile(repository, current.repository) && sameFile(index, current.index)
                && index.size() == current.index.size()
                && index.lastModifiedTime().equals(current.index.lastModifiedTime());
        }

        private static boolean sameFile(BasicFileAttributes first, BasicFileAttributes second) {
            // Windows Java 8 can omit file keys. Use creation time in that case;
            // the separately checked byte digest still covers the whole index.
            return Objects.equals(first.fileKey(), second.fileKey())
                && first.creationTime().equals(second.creationTime());
        }
    }

    private static CatalogTooLargeException findTooLarge(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof CatalogTooLargeException) {
                return (CatalogTooLargeException) current;
            }
        }
        return null;
    }

    private static final class LimitedWriter extends Writer {
        private final Writer delegate;
        private final int limit;
        private int written;

        private LimitedWriter(Writer delegate, int limit) {
            this.delegate = delegate;
            this.limit = limit;
        }

        @Override public void write(char[] values, int offset, int length) throws IOException {
            if (written > limit - length) throw new CatalogTooLargeException();
            delegate.write(values, offset, length);
            written += length;
        }

        @Override public void flush() throws IOException { delegate.flush(); }
        @Override public void close() throws IOException { delegate.close(); }
    }

    private static final class CatalogTooLargeException extends IOException {
        private CatalogTooLargeException() { super("Catalog exceeds size limit"); }
    }

    static void validate(BackupCatalog catalog) throws BackupException {
        try {
            if (catalog == null || isBlank(catalog.getWorldId()) || isBlank(catalog.getDisplayName())) {
                throw corrupt();
            }
            int formatVersion = catalog.getFormatVersion();
            boolean legacy = formatVersion == BackupCatalog.FORMAT_VERSION;
            boolean metadata = formatVersion == BackupCatalog.METADATA_FORMAT_VERSION;
            boolean cas = formatVersion == BackupCatalog.CAS_FORMAT_VERSION;
            if (!legacy && !metadata && !cas) {
                throw corrupt();
            }
            for (BackupVersion version : catalog.getVersions()) {
                validate(version, formatVersion);
                if (legacy && (!version.getLabel().isEmpty() || version.isPinned())) throw corrupt();
            }
        } catch (BackupException failure) {
            throw failure;
        } catch (RuntimeException failure) {
            throw new BackupException("worldbackup.error.catalog_corrupt", failure);
        }
    }

    private static void validate(BackupVersion version, int formatVersion) throws BackupException {
        if (version == null || isBlank(version.getId())
            || version.getTrigger() == null || version.getMode() == null
            || isBlank(version.getArchiveName()) || version.getManifest() == null
            || isBlankWhenPresent(version.getParentId()) || isBlankWhenPresent(version.getBaseId())
            || !BackupVersion.isValidLabel(version.getLabel())
            || (version.isPinned() && !version.canEditMetadata())
            || version.getCreatedAt() < 0L || version.getOriginalBytes() < 0L
            || version.getArchiveBytes() < 0L || version.getDurationMillis() < 0L) {
            throw corrupt();
        }
        if (formatVersion < BackupCatalog.CAS_FORMAT_VERSION) {
            if (version.isCas() || version.getRecipeSha256() != null
                    || version.getSemanticHash() != null) {
                throw corrupt();
            }
        } else {
            if (version.getSemanticHash() != null
                    && !BackupVersion.isValidSha256(version.getSemanticHash())) {
                throw corrupt();
            }
            if (version.getStorageFormat() == BackupStorageFormat.CAS_PACK_V1) {
                if (!BackupVersion.isValidSha256(version.getRecipeSha256())
                        || version.getParentId() != null || version.getBaseId() != null
                        || (version.getMode() != BackupMode.INCREMENTAL
                            && version.getMode() != BackupMode.FULL)) {
                    throw corrupt();
                }
            } else if (version.getRecipeSha256() != null) {
                throw corrupt();
            }
        }
        PortablePaths.requireSafeBasename(version.getArchiveName());
        for (Map.Entry<String, FileFingerprint> entry : version.getManifest().getFiles().entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null
                || isBlank(entry.getValue().getSha256()) || entry.getValue().getSize() < 0L
                || !entry.getKey().equals(SnapshotManifest.normalizePath(entry.getKey()))) {
                throw corrupt();
            }
        }
        for (String path : version.getChangedPaths()) {
            if (!path.equals(SnapshotManifest.normalizePath(path))) {
                throw corrupt();
            }
        }
        for (String path : version.getDeletedPaths()) {
            if (!path.equals(SnapshotManifest.normalizePath(path))) {
                throw corrupt();
            }
        }
    }

    private static BackupException corrupt() {
        return new BackupException("worldbackup.error.catalog_corrupt");
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    private static boolean isBlankWhenPresent(String value) {
        return value != null && value.trim().isEmpty();
    }
}
