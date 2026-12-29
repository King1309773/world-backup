package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackgroundIoLimiter;
import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupCatalog;
import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.BackupVersion;
import com.rlcmj.worldbackup.core.CompressionProfile;
import com.rlcmj.worldbackup.core.DiskSpaceCheck;
import com.rlcmj.worldbackup.core.FileFingerprint;
import com.rlcmj.worldbackup.core.PortablePaths;
import com.rlcmj.worldbackup.core.SnapshotManifest;
import com.rlcmj.worldbackup.progress.ProgressSink;
import com.rlcmj.worldbackup.progress.ProgressStage;
import com.rlcmj.worldbackup.progress.ProgressStep;
import com.rlcmj.worldbackup.progress.ProgressUnit;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.locks.Lock;
import java.util.zip.CRC32;
import java.util.zip.CheckedInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Zero-temp-tree streaming standalone world ZIP exporter.
 *
 * <p>Reconstructs any checked restore point (Format 3 Packfile CAS or Format 1/2 FULL/INCREMENTAL/OVERWRITE
 * ZIP chain) directly into {@code <gameDir>/worldbackup-exports/<worldId>-<yyyyMMdd-HHmmss>-<shortId>.zip}
 * with entries prefixed {@code <worldId>/<relativePath>} (excluding {@code session.lock}), verifies full
 * read-back CRC-32 + byte size + SHA-256 against the target {@link SnapshotManifest}, and publishes without
 * ever overwriting an existing export file.
 */
public final class WorldZipExporter {
    public static final String EXPORTS_DIR_NAME = com.rlcmj.worldbackup.config.ConfigSnapshot.EXPORTS_DIR_NAME;
    static final String STAGING_TEMP_PREFIX = ".export-";
    static final String REGION_TEMP_PREFIX = ".region-";
    static final long DEFAULT_STALE_TEMP_MIN_AGE_MILLIS = 60L * 60L * 1000L; // 1 hour grace window
    static final long DEFAULT_IN_MEMORY_MCA_THRESHOLD_BYTES = 16L * 1024L * 1024L;
    static final Set<Path> ACTIVE_STAGING = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static final int STREAM_CHUNK_BYTES = 65536;
    private static final int MAX_COLLISION_ATTEMPTS = 999;
    static final int MAX_EXPORT_STEM_LENGTH = 200;
    static final int MAX_EXPORT_STEM_UTF8_BYTES = 240;
    private static final java.util.regex.Pattern TRAILING_EXPORT_SUFFIX =
        java.util.regex.Pattern.compile(
            "(-[0-9]{8}-[0-9]{6}(?:-[0-9]{3}(?:-[1-9][0-9]{0,2})?|-[0-9A-Za-z]{1,8}))$");
    private static final String LEGACY_DATA_PREFIX = "data/";
    private static final DateTimeFormatter EXPORT_TIMESTAMP =
        DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT);
    private static final long MIN_DOS_EPOCH_MILLIS = LocalDateTime.of(1980, 2, 1, 0, 0, 0)
        .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();

    @FunctionalInterface
    public interface VersionSelector {
        String select(BackupCatalog catalog) throws BackupException;
    }

    @FunctionalInterface
    interface PublishMove {
        void move(Path source, Path target) throws IOException;
    }

    private final ArchiveStore archiveStore;
    private final CatalogStore catalogStore;
    private final long inMemoryMcaThresholdBytes;
    private final DiskSpaceCheck.Probe spaceProbe;
    private final PublishMove publishMove;

    public WorldZipExporter() {
        this(new ArchiveStore(), new CatalogStore(), DEFAULT_IN_MEMORY_MCA_THRESHOLD_BYTES);
    }

    WorldZipExporter(long inMemoryMcaThresholdBytes) {
        this(new ArchiveStore(), new CatalogStore(), inMemoryMcaThresholdBytes);
    }

    WorldZipExporter(ArchiveStore archiveStore, CatalogStore catalogStore,
                     long inMemoryMcaThresholdBytes) {
        this(archiveStore, catalogStore, inMemoryMcaThresholdBytes,
            path -> Files.getFileStore(path).getUsableSpace(),
            Files::move);
    }

    WorldZipExporter(ArchiveStore archiveStore, CatalogStore catalogStore,
                     long inMemoryMcaThresholdBytes, DiskSpaceCheck.Probe spaceProbe,
                     PublishMove publishMove) {
        this.archiveStore = Objects.requireNonNull(archiveStore, "archiveStore");
        this.catalogStore = Objects.requireNonNull(catalogStore, "catalogStore");
        if (inMemoryMcaThresholdBytes < 0L || inMemoryMcaThresholdBytes > Integer.MAX_VALUE - 8) {
            throw new IllegalArgumentException("inMemoryMcaThresholdBytes out of range");
        }
        this.inMemoryMcaThresholdBytes = inMemoryMcaThresholdBytes;
        this.spaceProbe = Objects.requireNonNull(spaceProbe, "spaceProbe");
        this.publishMove = Objects.requireNonNull(publishMove, "publishMove");
    }

    public Path prepareExportsDirectoryToOpen(Path gameDir) throws BackupException {
        Objects.requireNonNull(gameDir, "gameDir");
        try {
            Path game = RestoredTreeVerifier.requireDirectory(gameDir);
            if (RestoredTreeVerifier.isWindowsReparsePoint(game)) {
                throw RestoredTreeVerifier.pathEscape(gameDir);
            }
            Path exportsDir = RestoredTreeVerifier.createSafeDirectory(game, EXPORTS_DIR_NAME);
            if (RestoredTreeVerifier.isWindowsReparsePoint(exportsDir)) {
                throw RestoredTreeVerifier.pathEscape(exportsDir);
            }
            return exportsDir.toRealPath();
        } catch (BackupException failure) {
            throw failure;
        } catch (IOException | RuntimeException failure) {
            throw RestoredTreeVerifier.pathEscape(gameDir, failure);
        }
    }

    public ExportResult exportWorldZip(Path gameDir, String worldId, Path repository,
                                       String targetVersionId, BackupCancellation cancellation,
                                       ProgressSink progress) throws BackupException {
        if (targetVersionId == null || targetVersionId.trim().isEmpty()) {
            throw new IllegalArgumentException("targetVersionId must not be blank");
        }
        return exportWorldZipInternal(gameDir, worldId, repository, catalog -> targetVersionId,
            false, cancellation, progress);
    }

    public ExportResult exportWorldZip(Path gameDir, String worldId, Path repository,
                                       VersionSelector selector, BackupCancellation cancellation,
                                       ProgressSink progress) throws BackupException {
        return exportWorldZipInternal(gameDir, worldId, repository, selector,
            true, cancellation, progress);
    }

    private ExportResult exportWorldZipInternal(Path gameDir, String worldId, Path repository,
                                                VersionSelector selector,
                                                boolean allowMissingCatalog,
                                                BackupCancellation cancellation,
                                                ProgressSink progress) throws BackupException {
        Objects.requireNonNull(gameDir, "gameDir");
        Objects.requireNonNull(repository, "repository");
        Objects.requireNonNull(selector, "selector");
        String safeWorldId = PortablePaths.requireSafeBasename(worldId);
        BackupCancellation effectiveCancel = cancellation != null
            ? cancellation : new BackupCancellation();
        ProgressSink safeProgress = ProgressSink.safe(progress);

        Path normalizedRepo = repository.toAbsolutePath().normalize();
        Path lockKey = normalizedRepo;
        Path repo = null;
        if (!allowMissingCatalog) {
            repo = RestoredTreeVerifier.requireDirectory(repository);
            try {
                if (RestoredTreeVerifier.isWindowsReparsePoint(repo)) {
                    throw RestoredTreeVerifier.pathEscape(repository);
                }
            } catch (IOException failure) {
                throw RestoredTreeVerifier.pathEscape(repository, failure);
            }
            lockKey = repo;
        }

        Path staging = null;
        Lock readLock = RepositoryLocks.readLock(lockKey);
        readLock.lock();
        boolean readLockHeld = true;
        try {
            ProgressStep validation = safeProgress.begin(ProgressStage.RESTORE_VALIDATE,
                ProgressUnit.NONE, -1);
            checkCancellation(effectiveCancel);

            if (allowMissingCatalog) {
                try {
                    Files.readAttributes(normalizedRepo, BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS);
                } catch (java.nio.file.NoSuchFileException missingRepo) {
                    selector.select(null);
                    throw new BackupException("worldbackup.error.catalog_read", missingRepo);
                }
                repo = RestoredTreeVerifier.requireDirectory(normalizedRepo);
                if (RestoredTreeVerifier.isWindowsReparsePoint(repo)) {
                    throw RestoredTreeVerifier.pathEscape(repository);
                }
                Path indexPath = repo.resolve("index.json");
                try {
                    Files.readAttributes(indexPath, BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS);
                } catch (java.nio.file.NoSuchFileException missingIndex) {
                    selector.select(null);
                    throw new BackupException("worldbackup.error.catalog_read", missingIndex);
                }
            }

            RestoredTreeVerifier.validateCatalogFile(repo);
            BackupCatalog catalog = catalogStore.load(repo, effectiveCancel);
            if (!safeWorldId.equals(catalog.getWorldId())) {
                throw new BackupException("worldbackup.error.catalog_mismatch");
            }
            String targetVersionId = selector.select(catalog);
            if (targetVersionId == null || targetVersionId.trim().isEmpty()) {
                throw new IllegalArgumentException("targetVersionId must not be blank");
            }
            List<BackupVersion> chain = RestoreChainPlanner.resolveChain(catalog, targetVersionId);
            BackupVersion targetVersion = chain.get(chain.size() - 1);
            SnapshotManifest targetManifest = targetVersion.getManifest();

            Map<String, FileFingerprint> expectedFiles = new TreeMap<>(targetManifest.getFiles());
            expectedFiles.remove(RestoreChainPlanner.SESSION_LOCK);
            long expectedBytes = RestoreChainPlanner.restorePayloadBytes(targetManifest);

            CasRecipeStore.CasRecipe casRecipe = null;
            PackStore.PackIndex casPackIndex = null;
            List<Map<String, FileFingerprint>> legacySelected = null;
            long maxTempMcaBytes = 0L;
            if (targetVersion.isCas()) {
                casPackIndex = PackStore.openIndex(repo, effectiveCancel);
                casRecipe = validateCasHeaderAndLocations(repo, targetVersion, casPackIndex,
                    effectiveCancel);
                for (Map.Entry<String, CasRecipeStore.RecipeEntry> pair : casRecipe.entries.entrySet()) {
                    if (RestoreChainPlanner.SESSION_LOCK.equals(pair.getKey())) {
                        continue;
                    }
                    CasRecipeStore.RecipeEntry entry = pair.getValue();
                    if (CasRecipeStore.TYPE_MCA_REGION.equals(entry.type)
                            && entry.size > inMemoryMcaThresholdBytes
                            && entry.size > maxTempMcaBytes) {
                        maxTempMcaBytes = entry.size;
                    }
                }
            } else {
                List<ArchiveStore.ArchiveDescription> descriptions = validateLegacyChain(
                    repo, chain, effectiveCancel);
                legacySelected = RestoreChainPlanner.planSelectedPayloads(descriptions);
            }
            Path exportsDir = prepareExportsDirectoryToOpen(gameDir);
            if (repo.startsWith(exportsDir) || exportsDir.startsWith(repo)) {
                throw RestoredTreeVerifier.pathEscape(repository);
            }
            BasicFileAttributes exportsIdentity = RestoredTreeVerifier.identity(exportsDir);
            long requiredBytes = maxTempMcaBytes > Long.MAX_VALUE - expectedBytes
                ? Long.MAX_VALUE : expectedBytes + maxTempMcaBytes;
            DiskSpaceCheck.require("archive", exportsDir, requiredBytes, spaceProbe);
            validation.complete();

            RestoredTreeVerifier.requireSameDirectory(exportsDir, exportsIdentity);
            cleanupStaleTemps(exportsDir);
            String baseStem = clampExportStem(formatBaseStem(safeWorldId, targetVersion));
            staging = Files.createTempFile(exportsDir, STAGING_TEMP_PREFIX, ".building")
                .toAbsolutePath().normalize();
            ACTIVE_STAGING.add(staging);

            long entryTimeMillis = Math.max(MIN_DOS_EPOCH_MILLIS, targetVersion.getCreatedAt());
            String rootPrefix = safeWorldId + "/";
            ProgressStep writing = safeProgress.begin(ProgressStage.ARCHIVE_WRITE,
                ProgressUnit.BYTES, expectedBytes);
            try (OutputStream fileOut = Files.newOutputStream(staging,
                    StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
                 BufferedOutputStream bufferedOut = new BufferedOutputStream(
                     fileOut, STREAM_CHUNK_BYTES);
                 ZipOutputStream zipOut = new ZipOutputStream(
                     bufferedOut, StandardCharsets.UTF_8)) {
                zipOut.setLevel(CompressionProfile.BALANCED.getLevel());
                if (targetVersion.isCas()) {
                    streamCasToZip(repo, exportsDir, exportsIdentity, targetVersion, casRecipe,
                        casPackIndex, expectedFiles, rootPrefix, entryTimeMillis, zipOut,
                        writing, effectiveCancel);
                } else {
                    streamLegacyChainToZip(repo, chain, legacySelected, rootPrefix,
                        entryTimeMillis, zipOut, writing, effectiveCancel);
                }
            }
            writing.complete();

            readLock.unlock();
            readLockHeld = false;

            ProgressStep verifying = safeProgress.begin(ProgressStage.ARCHIVE_VERIFY,
                ProgressUnit.FILES, expectedFiles.size());
            verifyExportedZip(staging, rootPrefix, expectedFiles, verifying, effectiveCancel);
            verifying.complete();

            ProgressStep publishing = safeProgress.begin(ProgressStage.PUBLISH,
                ProgressUnit.NONE, -1);
            checkCancellation(effectiveCancel);
            RestoredTreeVerifier.requireSameDirectory(exportsDir, exportsIdentity);
            Path published = publishWithoutOverwriting(staging, exportsDir, baseStem,
                effectiveCancel);
            ACTIVE_STAGING.remove(staging);
            staging = null;
            long zipBytes = Files.size(published);
            publishing.complete();
            return new ExportResult(published, published.getFileName().toString(),
                zipBytes, expectedFiles.size());
        } catch (BackupException | IllegalArgumentException failure) {
            throw failure;
        } catch (InterruptedIOException interrupted) {
            throw new BackupException("worldbackup.error.cancelled", interrupted);
        } catch (IOException | RuntimeException failure) {
            throw new BackupException("worldbackup.error.archive_write", failure);
        } finally {
            if (readLockHeld) {
                readLock.unlock();
            }
            if (staging != null) {
                ACTIVE_STAGING.remove(staging);
                try {
                    Files.deleteIfExists(staging);
                } catch (IOException ignored) {
                    // Primary exception takes precedence.
                }
            }
        }
    }

    /**
     * Streams a pre-restore safety copy under {@code <gameDir>/restore-safety/<copyName>}
     * directly into a verified standalone {@code .zip} under {@code <gameDir>/worldbackup-exports/},
     * never modifying or deleting the source safety copy and never overwriting an existing export.
     */
    public ExportResult exportSafetyCopyZip(Path gameDir, String worldId, String copyName,
                                            BackupCancellation cancellation,
                                            ProgressSink progress) throws BackupException {
        Objects.requireNonNull(gameDir, "gameDir");
        String safeWorldId = PortablePaths.requireSafeBasename(worldId);
        String safeCopyName = PortablePaths.requireSafeBasename(copyName);
        long parsedTimestamp = SafetyCopyStore.parseTimestampMillis(safeWorldId, safeCopyName);
        if (parsedTimestamp < 0L) {
            throw RestoredTreeVerifier.pathEscape(copyName);
        }
        BackupCancellation effectiveCancel = cancellation != null
            ? cancellation : new BackupCancellation();
        ProgressSink safeProgress = ProgressSink.safe(progress);

        Path staging = null;
        try {
            ProgressStep validation = safeProgress.begin(ProgressStage.RESTORE_VALIDATE,
                ProgressUnit.NONE, -1);
            checkCancellation(effectiveCancel);

            Path game = RestoredTreeVerifier.requireDirectory(gameDir);
            Path safetyRoot = RestoredTreeVerifier.requireDirectory(game.resolve("restore-safety"));
            if (!game.equals(safetyRoot.getParent())) {
                throw RestoredTreeVerifier.pathEscape(safetyRoot);
            }
            Lock safetyLock = RepositoryLocks.readLock(safetyRoot);
            safetyLock.lock();
            boolean safetyLockHeld = true;
            try {
                Path source = RestoredTreeVerifier.requireDirectory(safetyRoot.resolve(safeCopyName));
                if (!safetyRoot.equals(source.getParent())) {
                    throw RestoredTreeVerifier.pathEscape(source);
                }
                BasicFileAttributes sourceIdentity = RestoredTreeVerifier.identity(source);
                Map<String, SafetyFileEntry> plannedFiles = collectAndValidateSafetyTreeStrict(
                    source, effectiveCancel);
                if (plannedFiles.isEmpty()) {
                    throw new BackupException("worldbackup.error.safety_empty");
                }
                long expectedBytes = 0L;
                for (SafetyFileEntry entryMeta : plannedFiles.values()) {
                    long s = Math.max(0L, entryMeta.size);
                    expectedBytes = Long.MAX_VALUE - expectedBytes < s
                        ? Long.MAX_VALUE : expectedBytes + s;
                }

                Path exportsDir = prepareExportsDirectoryToOpen(game);
                if (source.startsWith(exportsDir) || exportsDir.startsWith(source)
                        || safetyRoot.startsWith(exportsDir) || exportsDir.startsWith(safetyRoot)) {
                    throw RestoredTreeVerifier.pathEscape(exportsDir);
                }
                BasicFileAttributes exportsIdentity = RestoredTreeVerifier.identity(exportsDir);
                long zipOverhead = Math.max(64L * 1024L,
                    (expectedBytes / 100L) + plannedFiles.size() * 512L);
                long requiredBytes = Long.MAX_VALUE - expectedBytes < zipOverhead
                    ? Long.MAX_VALUE : expectedBytes + zipOverhead;
                DiskSpaceCheck.require("archive", exportsDir, requiredBytes, spaceProbe);
                RestoredTreeVerifier.requireSameDirectory(source, sourceIdentity);
                validation.complete();

                RestoredTreeVerifier.requireSameDirectory(exportsDir, exportsIdentity);
                cleanupStaleTemps(exportsDir);
                staging = Files.createTempFile(exportsDir, STAGING_TEMP_PREFIX, ".building")
                    .toAbsolutePath().normalize();
                ACTIVE_STAGING.add(staging);

                long entryTimeMillis = Math.max(MIN_DOS_EPOCH_MILLIS, parsedTimestamp);
                String rootPrefix = safeWorldId + "/";
                Map<String, FileFingerprint> writtenFiles = new TreeMap<>();
                ProgressStep writing = safeProgress.begin(ProgressStage.ARCHIVE_WRITE,
                    ProgressUnit.BYTES, expectedBytes);
                try (OutputStream fileOut = Files.newOutputStream(staging,
                        StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
                     BufferedOutputStream bufferedOut = new BufferedOutputStream(
                         fileOut, STREAM_CHUNK_BYTES);
                     ZipOutputStream zipOut = new ZipOutputStream(
                         bufferedOut, StandardCharsets.UTF_8)) {
                    zipOut.setLevel(CompressionProfile.BALANCED.getLevel());
                    byte[] buffer = new byte[STREAM_CHUNK_BYTES];
                    MessageDigest digest = ArchiveStore.sha256();
                    for (Map.Entry<String, SafetyFileEntry> pair : plannedFiles.entrySet()) {
                        effectiveCancel.check();
                        RestoredTreeVerifier.requireSameDirectory(source, sourceIdentity);
                        String relativePath = pair.getKey();
                        SafetyFileEntry expected = pair.getValue();
                        Path srcFile = source.resolve(relativePath).normalize();
                        if (!srcFile.startsWith(source)) {
                            throw RestoredTreeVerifier.pathEscape(relativePath);
                        }
                        validateSafetyAncestors(source, srcFile.getParent(), relativePath);
                        BasicFileAttributes fileAttr = Files.readAttributes(srcFile,
                            BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                        if (!fileAttr.isRegularFile() || fileAttr.isOther() || fileAttr.isSymbolicLink()
                                || RestoredTreeVerifier.isWindowsReparsePoint(srcFile)
                                || !srcFile.toRealPath().equals(srcFile)) {
                            throw RestoredTreeVerifier.pathEscape(relativePath);
                        }
                        if (!expected.matches(fileAttr)) {
                            throw new BackupException("worldbackup.error.archive_write");
                        }
                        ZipEntry zipEntry = new ZipEntry(rootPrefix + relativePath);
                        zipEntry.setTime(entryTimeMillis);
                        zipOut.putNextEntry(zipEntry);
                        digest.reset();
                        long written = 0L;
                        try (InputStream rawIn = Files.newInputStream(srcFile,
                                StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
                             InputStream in = new BufferedInputStream(rawIn, STREAM_CHUNK_BYTES)) {
                            int n;
                            while ((n = in.read(buffer)) != -1) {
                                effectiveCancel.check();
                                zipOut.write(buffer, 0, n);
                                digest.update(buffer, 0, n);
                                written += n;
                                writing.advance(n);
                            }
                        }
                        BasicFileAttributes afterAttr = Files.readAttributes(srcFile,
                            BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                        if (!afterAttr.isRegularFile() || afterAttr.isOther() || afterAttr.isSymbolicLink()
                                || RestoredTreeVerifier.isWindowsReparsePoint(srcFile)
                                || !srcFile.toRealPath().equals(srcFile)) {
                            throw RestoredTreeVerifier.pathEscape(relativePath);
                        }
                        if (written != expected.size || !expected.matches(afterAttr)) {
                            throw new BackupException("worldbackup.error.archive_write");
                        }
                        zipOut.closeEntry();
                        writtenFiles.put(relativePath, new FileFingerprint(
                            written, afterAttr.lastModifiedTime().toMillis(),
                            ArchiveStore.lowercaseHex(digest.digest())));
                    }
                }
                writing.complete();

                safetyLock.unlock();
                safetyLockHeld = false;

                ProgressStep verifying = safeProgress.begin(ProgressStage.ARCHIVE_VERIFY,
                    ProgressUnit.FILES, writtenFiles.size());
                verifyExportedZip(staging, rootPrefix, writtenFiles, verifying, effectiveCancel);
                verifying.complete();

                ProgressStep publishing = safeProgress.begin(ProgressStage.PUBLISH,
                    ProgressUnit.NONE, -1);
                checkCancellation(effectiveCancel);
                RestoredTreeVerifier.requireSameDirectory(exportsDir, exportsIdentity);
                Path published = publishWithoutOverwriting(staging, exportsDir,
                    clampExportStem(safeCopyName), effectiveCancel);
                ACTIVE_STAGING.remove(staging);
                staging = null;
                long zipBytes = Files.size(published);
                publishing.complete();
                return new ExportResult(published, published.getFileName().toString(),
                    zipBytes, writtenFiles.size());
            } finally {
                if (safetyLockHeld) {
                    safetyLock.unlock();
                }
            }
        } catch (BackupException | IllegalArgumentException failure) {
            throw failure;
        } catch (InterruptedIOException interrupted) {
            throw new BackupException("worldbackup.error.cancelled", interrupted);
        } catch (IOException | RuntimeException failure) {
            throw new BackupException("worldbackup.error.archive_write", failure);
        } finally {
            if (staging != null) {
                ACTIVE_STAGING.remove(staging);
                try {
                    Files.deleteIfExists(staging);
                } catch (IOException ignored) {
                    // Primary exception takes precedence.
                }
            }
        }
    }

    private static final class SafetyFileEntry {
        final long size;
        final java.nio.file.attribute.FileTime lastModifiedTime;
        final Object fileKey;

        SafetyFileEntry(BasicFileAttributes attrs) {
            this.size = attrs.size();
            this.lastModifiedTime = attrs.lastModifiedTime();
            this.fileKey = attrs.fileKey();
        }

        boolean matches(BasicFileAttributes attrs) {
            if (attrs.size() != size || !lastModifiedTime.equals(attrs.lastModifiedTime())) {
                return false;
            }
            Object otherKey = attrs.fileKey();
            return fileKey == null || otherKey == null || fileKey.equals(otherKey);
        }
    }

    private static final class UnsafeSafetyEntryIOException extends IOException {
        final BackupException error;

        UnsafeSafetyEntryIOException(BackupException error) {
            super(error);
            this.error = error;
        }
    }

    private static Map<String, SafetyFileEntry> collectAndValidateSafetyTreeStrict(
            Path source, BackupCancellation cancellation) throws BackupException, IOException {
        Map<String, SafetyFileEntry> files = new TreeMap<>();
        try {
            Files.walkFileTree(source, java.util.EnumSet.noneOf(java.nio.file.FileVisitOption.class),
                Integer.MAX_VALUE, new java.nio.file.SimpleFileVisitor<Path>() {
                    @Override
                    public java.nio.file.FileVisitResult preVisitDirectory(Path dir,
                            BasicFileAttributes attrs) throws IOException {
                        cancellation.check();
                        Path normalized = dir.toAbsolutePath().normalize();
                        if (!attrs.isDirectory() || attrs.isOther() || attrs.isSymbolicLink()
                                || Files.isSymbolicLink(normalized)
                                || RestoredTreeVerifier.isWindowsReparsePoint(normalized)
                                || !normalized.startsWith(source)
                                || !normalized.toRealPath().equals(normalized)) {
                            throw new UnsafeSafetyEntryIOException(RestoredTreeVerifier.pathEscape(dir));
                        }
                        return java.nio.file.FileVisitResult.CONTINUE;
                    }

                    @Override
                    public java.nio.file.FileVisitResult visitFile(Path file,
                            BasicFileAttributes attrs) throws IOException {
                        cancellation.check();
                        Path normalized = file.toAbsolutePath().normalize();
                        if (!attrs.isRegularFile() || attrs.isOther() || attrs.isSymbolicLink()
                                || Files.isSymbolicLink(normalized)
                                || RestoredTreeVerifier.isWindowsReparsePoint(normalized)
                                || !normalized.startsWith(source)
                                || !normalized.toRealPath().equals(normalized)) {
                            throw new UnsafeSafetyEntryIOException(RestoredTreeVerifier.pathEscape(file));
                        }
                        String relative = PortablePaths.normalizeRelativePath(
                            source.relativize(normalized).toString());
                        if (!RestoreChainPlanner.SESSION_LOCK.equals(relative)) {
                            files.put(relative, new SafetyFileEntry(attrs));
                        }
                        return java.nio.file.FileVisitResult.CONTINUE;
                    }

                    @Override
                    public java.nio.file.FileVisitResult visitFileFailed(Path file, IOException exc)
                            throws IOException {
                        throw exc;
                    }
                });
        } catch (UnsafeSafetyEntryIOException unsafe) {
            throw unsafe.error;
        }
        return files;
    }

    private static void validateSafetyAncestors(Path source, Path parentDir, String relativePath)
            throws BackupException, IOException {
        if (parentDir == null || parentDir.equals(source)) {
            return;
        }
        Path rel = source.relativize(parentDir);
        Path cursor = source;
        for (Path segment : rel) {
            cursor = cursor.resolve(segment).normalize();
            BasicFileAttributes attr = Files.readAttributes(cursor,
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attr.isDirectory() || attr.isOther() || attr.isSymbolicLink()
                    || Files.isSymbolicLink(cursor)
                    || RestoredTreeVerifier.isWindowsReparsePoint(cursor)
                    || !cursor.toRealPath().equals(cursor)) {
                throw RestoredTreeVerifier.pathEscape(relativePath);
            }
        }
    }

    static int cleanupStaleTemps(Path exportsDir) {
        return cleanupStaleTemps(exportsDir, DEFAULT_STALE_TEMP_MIN_AGE_MILLIS,
            System.currentTimeMillis());
    }

    static int cleanupStaleTemps(Path exportsDir, long minAgeMillis, long nowMillis) {
        int removed = 0;
        Path normalizedDir = exportsDir.toAbsolutePath().normalize();
        try (java.nio.file.DirectoryStream<Path> stream = Files.newDirectoryStream(normalizedDir)) {
            for (Path entry : stream) {
                try {
                    String name = entry.getFileName().toString();
                    boolean isManagedTemp = (name.startsWith(STAGING_TEMP_PREFIX)
                            || name.startsWith(REGION_TEMP_PREFIX))
                        && name.endsWith(".building");
                    if (!isManagedTemp) {
                        continue;
                    }
                    Path normalized = entry.toAbsolutePath().normalize();
                    if (!normalizedDir.equals(normalized.getParent())
                            || ACTIVE_STAGING.contains(normalized)) {
                        continue;
                    }
                    BasicFileAttributes attr = Files.readAttributes(normalized,
                        BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (!attr.isRegularFile() || attr.isOther() || attr.isSymbolicLink()
                            || RestoredTreeVerifier.isWindowsReparsePoint(normalized)) {
                        continue;
                    }
                    if (minAgeMillis > 0L) {
                        long ageMillis = nowMillis - attr.lastModifiedTime().toMillis();
                        if (ageMillis < minAgeMillis) {
                            continue;
                        }
                    }
                    if (Files.deleteIfExists(normalized)) {
                        removed++;
                    }
                } catch (IOException | RuntimeException ignored) {
                    // Locked or concurrently deleted entry; continue cleaning remaining stale temps.
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // Best-effort cleanup of interrupted export temps.
        }
        return removed;
    }

    private static CasRecipeStore.CasRecipe validateCasHeaderAndLocations(
            Path repo, BackupVersion version, PackStore.PackIndex packIndex,
            BackupCancellation cancellation) throws BackupException {
        CasRecipeStore.CasRecipe recipe;
        try {
            recipe = CasRecipeStore.readVerified(repo, version.getArchiveName(),
                version.getRecipeSha256(), cancellation);
        } catch (BackupException failure) {
            throw RestoredTreeVerifier.withArchiveName(failure, version.getArchiveName());
        }
        Map<String, FileFingerprint> expectedFiles = new TreeMap<>(version.getManifest().getFiles());
        expectedFiles.remove(RestoreChainPlanner.SESSION_LOCK);
        Set<String> recipeKeys = new TreeSet<>(recipe.entries.keySet());
        recipeKeys.remove(RestoreChainPlanner.SESSION_LOCK);
        if (!recipeKeys.equals(expectedFiles.keySet())) {
            throw RestoredTreeVerifier.withArchiveName(
                new BackupException("worldbackup.error.archive_corrupt"),
                version.getArchiveName());
        }
        Set<String> requiredBlobs = new HashSet<>();
        for (Map.Entry<String, FileFingerprint> pair : expectedFiles.entrySet()) {
            CasRecipeStore.RecipeEntry entry = recipe.entries.get(pair.getKey());
            FileFingerprint expected = pair.getValue();
            if (entry == null || entry.size != expected.getSize()
                    || !entry.sha256.equals(expected.getSha256())) {
                throw RestoredTreeVerifier.withArchiveName(
                    new BackupException("worldbackup.error.archive_corrupt"),
                    version.getArchiveName());
            }
            collectEntryBlobs(entry, requiredBlobs);
        }
        for (String blobSha : requiredBlobs) {
            if (packIndex.locate(blobSha) == null) {
                if (!packIndex.getCorruptPacks().isEmpty()) {
                    String corruptPack = packIndex.getCorruptPacks().iterator().next();
                    throw new BackupException("worldbackup.error.archive_corrupt_named", corruptPack);
                }
                throw RestoredTreeVerifier.withArchiveName(
                    new BackupException("worldbackup.error.archive_corrupt"),
                    version.getArchiveName());
            }
        }
        return recipe;
    }

    private static void collectEntryBlobs(CasRecipeStore.RecipeEntry entry, Set<String> out) {
        if (CasRecipeStore.TYPE_FILE_BLOB.equals(entry.type)) {
            if (entry.sha256 != null) out.add(entry.sha256);
        } else if (CasRecipeStore.TYPE_BLOB_LIST.equals(entry.type) && entry.blocks != null) {
            for (CasRecipeStore.BlockRef block : entry.blocks) {
                if (block != null && block.sha256 != null) out.add(block.sha256);
            }
        } else if (CasRecipeStore.TYPE_MCA_REGION.equals(entry.type) && entry.region != null) {
            if (entry.region.headerSha256 != null) out.add(entry.region.headerSha256);
            if (entry.region.chunks != null) {
                for (AnvilRegionCodec.ChunkEntry chunk : entry.region.chunks) {
                    if (chunk != null && chunk.sha256 != null) out.add(chunk.sha256);
                }
            }
            if (entry.region.gaps != null) {
                for (AnvilRegionCodec.GapEntry gap : entry.region.gaps) {
                    if (gap != null && gap.sha256 != null) out.add(gap.sha256);
                }
            }
        }
    }

    private List<ArchiveStore.ArchiveDescription> validateLegacyChain(
            Path repo, List<BackupVersion> chain, BackupCancellation cancellation)
            throws BackupException {
        List<ArchiveStore.ArchiveDescription> descriptions = new ArrayList<>(chain.size());
        for (int index = 0; index < chain.size(); index++) {
            checkCancellation(cancellation);
            BackupVersion version = chain.get(index);
            Path archive = RestoredTreeVerifier.resolveArchive(repo, version.getArchiveName());
            ArchiveStore.ArchiveDescription description;
            try {
                description = archiveStore.readDescription(archive, cancellation);
            } catch (BackupException failure) {
                throw RestoredTreeVerifier.withArchiveName(failure, version.getArchiveName());
            }
            RestoreChainPlanner.validateArchiveInspection(chain, index, version,
                new RestoreChainPlanner.ArchiveInspection(description.getSnapshot(),
                    new RestoreChainPlanner.ArchiveMetadata(
                        new TreeSet<>(description.getIncluded()),
                        new TreeSet<>(description.getDeleted()))));
            descriptions.add(description);
        }
        return descriptions;
    }

    private void streamCasToZip(Path repo, Path exportsDir, BasicFileAttributes exportsIdentity,
            BackupVersion targetVersion, CasRecipeStore.CasRecipe recipe,
            PackStore.PackIndex packIndex, Map<String, FileFingerprint> expectedFiles,
            String rootPrefix, long entryTimeMillis, ZipOutputStream zipOut,
            ProgressStep writing, BackupCancellation cancellation)
            throws BackupException, IOException {
        String archiveName = targetVersion.getArchiveName();
        try (PackStore.PackReadSession readSession = PackStore.openReadSession(repo)) {
            AnvilRegionCodec.BlobFetcher fetcher = sha -> {
                if (!packIndex.contains(sha)) {
                    throw new IOException("Missing CAS blob: " + sha);
                }
                try {
                    return readSession.readBlobWithFailover(packIndex, sha, cancellation,
                        BackgroundIoLimiter.unlimited());
                } catch (BackupException failure) {
                    if ("worldbackup.error.cancelled".equals(failure.getTranslationKey())) {
                        InterruptedIOException interrupted = new InterruptedIOException("Cancelled");
                        interrupted.initCause(failure);
                        throw interrupted;
                    }
                    throw new IOException("Corrupt CAS blob: " + sha, failure);
                }
            };

            byte[] buffer = new byte[STREAM_CHUNK_BYTES];
            for (Map.Entry<String, FileFingerprint> pair : expectedFiles.entrySet()) {
                cancellation.check();
                String relative = pair.getKey();
                FileFingerprint expected = pair.getValue();
                CasRecipeStore.RecipeEntry entry = recipe.entries.get(relative);
                if (entry == null) {
                    throw RestoredTreeVerifier.withArchiveName(
                        new BackupException("worldbackup.error.archive_corrupt"), archiveName);
                }

                ZipEntry zipEntry = new ZipEntry(rootPrefix + relative);
                zipEntry.setTime(entryTimeMillis);
                zipOut.putNextEntry(zipEntry);

                if (CasRecipeStore.TYPE_FILE_BLOB.equals(entry.type)) {
                    byte[] raw = readCasBlob(readSession, packIndex, entry.sha256, archiveName, cancellation);
                    if (raw.length != expected.getSize() || !entry.sha256.equals(expected.getSha256())) {
                        throw RestoredTreeVerifier.withArchiveName(
                            new BackupException("worldbackup.error.archive_corrupt"), archiveName);
                    }
                    writeChunked(zipOut, raw, writing, cancellation);
                } else if (CasRecipeStore.TYPE_BLOB_LIST.equals(entry.type)) {
                    MessageDigest digest = ArchiveStore.sha256();
                    long written = 0L;
                    for (CasRecipeStore.BlockRef block : entry.blocks) {
                        byte[] raw = readCasBlob(readSession, packIndex, block.sha256, archiveName,
                            cancellation);
                        if (raw.length != block.size) {
                            throw RestoredTreeVerifier.withArchiveName(
                                new BackupException("worldbackup.error.archive_corrupt"), archiveName);
                        }
                        digest.update(raw);
                        writeChunked(zipOut, raw, writing, cancellation);
                        written += raw.length;
                    }
                    if (written != expected.getSize()
                            || !ArchiveStore.lowercaseHex(digest.digest())
                                .equals(expected.getSha256())) {
                        throw RestoredTreeVerifier.withArchiveName(
                            new BackupException("worldbackup.error.archive_corrupt"), archiveName);
                    }
                } else if (CasRecipeStore.TYPE_MCA_REGION.equals(entry.type)) {
                    if (entry.size <= inMemoryMcaThresholdBytes) {
                        byte[] regionBytes;
                        try {
                            regionBytes = AnvilRegionCodec.reconstructBytes(entry.region, fetcher,
                                cancellation);
                        } catch (InterruptedIOException interrupted) {
                            throw interrupted;
                        } catch (IOException corrupt) {
                            throw RestoredTreeVerifier.withArchiveName(
                                new BackupException("worldbackup.error.archive_corrupt", corrupt),
                                archiveName);
                        }
                        if (regionBytes.length != expected.getSize()
                                || !PackStore.sha256Hex(regionBytes).equals(expected.getSha256())) {
                            throw RestoredTreeVerifier.withArchiveName(
                                new BackupException("worldbackup.error.archive_corrupt"), archiveName);
                        }
                        writeChunked(zipOut, regionBytes, writing, cancellation);
                    } else {
                        RestoredTreeVerifier.requireSameDirectory(exportsDir, exportsIdentity);
                        Path regionTemp = exportsDir.resolve(REGION_TEMP_PREFIX
                            + UUID.randomUUID().toString().replace("-", "") + ".building")
                            .toAbsolutePath().normalize();
                        RestoredTreeVerifier.requireDirectChild(exportsDir, regionTemp, "region-temp");
                        ACTIVE_STAGING.add(regionTemp);
                        try {
                            try {
                                AnvilRegionCodec.reconstruct(entry.region, fetcher, regionTemp,
                                    cancellation);
                            } catch (InterruptedIOException interrupted) {
                                throw interrupted;
                            } catch (IOException corrupt) {
                                throw RestoredTreeVerifier.withArchiveName(
                                    new BackupException("worldbackup.error.archive_corrupt", corrupt),
                                    archiveName);
                            }
                            MessageDigest digest = ArchiveStore.sha256();
                            long streamed = 0L;
                            try (InputStream rawIn = Files.newInputStream(regionTemp,
                                    StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
                                 InputStream in = new BufferedInputStream(rawIn, STREAM_CHUNK_BYTES)) {
                                int n;
                                while ((n = in.read(buffer)) != -1) {
                                    cancellation.check();
                                    zipOut.write(buffer, 0, n);
                                    digest.update(buffer, 0, n);
                                    streamed += n;
                                    writing.advance(n);
                                }
                            }
                            if (streamed != expected.getSize()
                                    || !ArchiveStore.lowercaseHex(digest.digest())
                                        .equals(expected.getSha256())) {
                                throw RestoredTreeVerifier.withArchiveName(
                                    new BackupException("worldbackup.error.archive_corrupt"),
                                    archiveName);
                            }
                        } finally {
                            ACTIVE_STAGING.remove(regionTemp);
                            try {
                                Files.deleteIfExists(regionTemp);
                            } catch (IOException ignored) { }
                        }
                    }
                } else {
                    throw RestoredTreeVerifier.withArchiveName(
                        new BackupException("worldbackup.error.archive_corrupt"), archiveName);
                }

                zipOut.closeEntry();
            }
        }
    }

    private static byte[] readCasBlob(PackStore.PackReadSession readSession,
            PackStore.PackIndex packIndex, String sha256,
            String archiveName, BackupCancellation cancellation) throws BackupException {
        if (!packIndex.contains(sha256)) {
            throw RestoredTreeVerifier.withArchiveName(
                new BackupException("worldbackup.error.archive_corrupt"), archiveName);
        }
        return readSession.readBlobWithFailover(packIndex, sha256, cancellation,
            BackgroundIoLimiter.unlimited());
    }

    private static void writeChunked(OutputStream out, byte[] bytes, ProgressStep writing,
            BackupCancellation cancellation) throws IOException {
        int offset = 0;
        while (offset < bytes.length) {
            cancellation.check();
            int len = Math.min(STREAM_CHUNK_BYTES, bytes.length - offset);
            out.write(bytes, offset, len);
            offset += len;
            writing.advance(len);
        }
    }

    private static void streamLegacyChainToZip(Path repo, List<BackupVersion> chain,
            List<Map<String, FileFingerprint>> selected, String rootPrefix,
            long entryTimeMillis, ZipOutputStream zipOut, ProgressStep writing,
            BackupCancellation cancellation) throws BackupException, IOException {
        byte[] buffer = new byte[STREAM_CHUNK_BYTES];
        CRC32 crc = new CRC32();
        MessageDigest digest = ArchiveStore.sha256();
        for (int index = 0; index < chain.size(); index++) {
            Map<String, FileFingerprint> wanted = new TreeMap<>(selected.get(index));
            if (wanted.isEmpty()) {
                continue;
            }
            BackupVersion version = chain.get(index);
            String archiveName = version.getArchiveName();
            Path archivePath = RestoredTreeVerifier.resolveArchive(repo, archiveName);
            try (ZipFile sourceZip = new ZipFile(archivePath.toFile(), StandardCharsets.UTF_8)) {
                for (Map.Entry<String, FileFingerprint> pair : wanted.entrySet()) {
                    cancellation.check();
                    String relative = pair.getKey();
                    FileFingerprint expected = pair.getValue();
                    ZipEntry sourceEntry = sourceZip.getEntry(LEGACY_DATA_PREFIX + relative);
                    if (sourceEntry == null || sourceEntry.isDirectory()) {
                        throw RestoredTreeVerifier.withArchiveName(
                            new BackupException("worldbackup.error.archive_corrupt"), archiveName);
                    }
                    ZipEntry outEntry = new ZipEntry(rootPrefix + relative);
                    outEntry.setTime(entryTimeMillis);
                    zipOut.putNextEntry(outEntry);

                    crc.reset();
                    digest.reset();
                    long copied = 0L;
                    try (InputStream in = new CheckedInputStream(
                            sourceZip.getInputStream(sourceEntry), crc)) {
                        int n;
                        while ((n = in.read(buffer)) != -1) {
                            cancellation.check();
                            zipOut.write(buffer, 0, n);
                            digest.update(buffer, 0, n);
                            copied += n;
                            writing.advance(n);
                        }
                    }
                    zipOut.closeEntry();
                    if (sourceEntry.getSize() >= 0L && sourceEntry.getSize() != copied
                            || sourceEntry.getCrc() >= 0L && sourceEntry.getCrc() != crc.getValue()
                            || copied != expected.getSize()
                            || !ArchiveStore.lowercaseHex(digest.digest())
                                .equals(expected.getSha256())) {
                        throw RestoredTreeVerifier.withArchiveName(
                            new BackupException("worldbackup.error.archive_corrupt"), archiveName);
                    }
                }
            }
        }
    }

    private static void verifyExportedZip(Path zipPath, String rootPrefix,
            Map<String, FileFingerprint> expectedFiles, ProgressStep verifying,
            BackupCancellation cancellation) throws BackupException, IOException {
        Path normalizedZip = zipPath.toAbsolutePath().normalize();
        BasicFileAttributes attr = Files.readAttributes(normalizedZip,
            BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attr.isRegularFile() || attr.isOther() || attr.isSymbolicLink()
                || RestoredTreeVerifier.isWindowsReparsePoint(normalizedZip)
                || !normalizedZip.equals(normalizedZip.toRealPath())) {
            throw new BackupException("worldbackup.error.archive_write");
        }
        Set<String> exactNames = new HashSet<>();
        Set<String> lowerNames = new HashSet<>();
        Set<String> verifiedRelatives = new TreeSet<>();
        byte[] buffer = new byte[STREAM_CHUNK_BYTES];
        CRC32 crc = new CRC32();
        MessageDigest digest = ArchiveStore.sha256();

        try (ZipFile zip = new ZipFile(zipPath.toFile(), StandardCharsets.UTF_8)) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                cancellation.check();
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) {
                    throw new BackupException("worldbackup.error.archive_write");
                }
                String rawName = entry.getName();
                String normalized;
                try {
                    normalized = PortablePaths.normalizeRelativePath(rawName);
                } catch (IllegalArgumentException | NullPointerException invalid) {
                    throw new BackupException("worldbackup.error.archive_write", invalid);
                }
                if (!rawName.equals(normalized)
                        || !normalized.startsWith(rootPrefix)
                        || !exactNames.add(normalized)
                        || !lowerNames.add(normalized.toLowerCase(Locale.ROOT))) {
                    throw new BackupException("worldbackup.error.archive_write");
                }
                String relative = normalized.substring(rootPrefix.length());
                if (relative.isEmpty() || RestoreChainPlanner.SESSION_LOCK.equals(relative)) {
                    throw new BackupException("worldbackup.error.archive_write");
                }
                FileFingerprint expected = expectedFiles.get(relative);
                if (expected == null) {
                    throw new BackupException("worldbackup.error.archive_write");
                }

                crc.reset();
                digest.reset();
                long size = 0L;
                try (InputStream in = new CheckedInputStream(zip.getInputStream(entry), crc)) {
                    int n;
                    while ((n = in.read(buffer)) != -1) {
                        cancellation.check();
                        digest.update(buffer, 0, n);
                        size += n;
                    }
                }
                if (entry.getSize() < 0L || entry.getSize() != size
                        || entry.getCrc() < 0L || entry.getCrc() != crc.getValue()
                        || size != expected.getSize()
                        || !ArchiveStore.lowercaseHex(digest.digest())
                            .equals(expected.getSha256())) {
                    throw new BackupException("worldbackup.error.archive_write");
                }
                verifiedRelatives.add(relative);
                verifying.advance(1);
            }
        }
        if (!verifiedRelatives.equals(expectedFiles.keySet())) {
            throw new BackupException("worldbackup.error.archive_write");
        }
    }

    private Path publishWithoutOverwriting(Path staging, Path exportsDir, String baseStem,
            BackupCancellation cancellation) throws BackupException, IOException {
        for (int suffix = 1; suffix <= MAX_COLLISION_ATTEMPTS; suffix++) {
            cancellation.check();
            String fileName = suffix == 1
                ? baseStem + ".zip"
                : baseStem + "-" + suffix + ".zip";
            String safeName = PortablePaths.requireSafeBasename(fileName);
            Path candidate = exportsDir.resolve(safeName).normalize();
            RestoredTreeVerifier.requireDirectChild(exportsDir, candidate, safeName);
            if (Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            try {
                // Files.move without REPLACE_EXISTING or ATOMIC_MOVE is guaranteed by NIO
                // never to overwrite an existing file on any OS (Windows or POSIX).
                final Path target = candidate;
                final Path[] published = new Path[1];
                final boolean[] moved = { false };
                cancellation.publish(() -> {
                    publishMove.move(staging, target);
                    moved[0] = true;
                    published[0] = target;
                }, () -> {
                    if (moved[0]) {
                        Files.deleteIfExists(target);
                    }
                });
                if (published[0] != null) {
                    return published[0];
                }
            } catch (FileAlreadyExistsException collision) {
                // Another export took this name concurrently; try the next suffix.
            }
        }
        throw new BackupException("worldbackup.error.archive_write");
    }

    private static String formatBaseStem(String safeWorldId, BackupVersion version) {
        String timestamp = EXPORT_TIMESTAMP.format(
            Instant.ofEpochMilli(Math.max(0L, version.getCreatedAt()))
                .atZone(ZoneId.systemDefault()));
        String rawId = version.getId();
        String shortId = extractShortId(rawId);
        return safeWorldId + "-" + timestamp + "-" + shortId;
    }

    static String clampExportStem(String rawStem) {
        String stem = Objects.requireNonNull(rawStem, "rawStem");
        if (stem.length() <= MAX_EXPORT_STEM_LENGTH
                && utf8ByteLength(stem) <= MAX_EXPORT_STEM_UTF8_BYTES) {
            return PortablePaths.requireSafeBasename(stem);
        }
        java.util.regex.Matcher suffixMatch = TRAILING_EXPORT_SUFFIX.matcher(stem);
        String suffix = "";
        String candidate;
        if (suffixMatch.find()) {
            suffix = suffixMatch.group(1);
            int maxPrefixChars = MAX_EXPORT_STEM_LENGTH - suffix.length();
            int maxPrefixBytes = MAX_EXPORT_STEM_UTF8_BYTES - utf8ByteLength(suffix);
            if (maxPrefixChars > 0 && maxPrefixBytes > 0) {
                String rawPrefix = stem.substring(0, suffixMatch.start());
                String prefix = stripTrailingUnsafeChars(
                    truncateCodePointSafe(rawPrefix, maxPrefixChars, maxPrefixBytes));
                if (prefix.isEmpty()) {
                    prefix = "world";
                }
                candidate = prefix + suffix;
            } else {
                suffix = "";
                candidate = stripTrailingUnsafeChars(
                    truncateCodePointSafe(stem, MAX_EXPORT_STEM_LENGTH, MAX_EXPORT_STEM_UTF8_BYTES));
            }
        } else {
            candidate = stripTrailingUnsafeChars(
                truncateCodePointSafe(stem, MAX_EXPORT_STEM_LENGTH, MAX_EXPORT_STEM_UTF8_BYTES));
        }
        if (candidate.isEmpty()) {
            candidate = suffix.isEmpty() ? "world" : "world" + suffix;
        }
        try {
            return PortablePaths.requireSafeBasename(candidate);
        } catch (IllegalArgumentException invalid) {
            String fallback = (!suffix.isEmpty()
                    && ("world" + suffix).length() <= MAX_EXPORT_STEM_LENGTH
                    && utf8ByteLength("world" + suffix) <= MAX_EXPORT_STEM_UTF8_BYTES)
                ? "world" + suffix : "world";
            return PortablePaths.requireSafeBasename(fallback);
        }
    }

    private static int utf8ByteLength(String text) {
        return text.getBytes(StandardCharsets.UTF_8).length;
    }

    private static String truncateCodePointSafe(String text, int maxChars, int maxUtf8Bytes) {
        int chars = 0;
        int bytes = 0;
        int len = text.length();
        while (chars < len) {
            int cp = text.codePointAt(chars);
            int charLen = Character.charCount(cp);
            int byteLen = cp <= 0x7F ? 1 : (cp <= 0x7FF ? 2 : (cp <= 0xFFFF ? 3 : 4));
            if (chars + charLen > maxChars || bytes + byteLen > maxUtf8Bytes) {
                break;
            }
            chars += charLen;
            bytes += byteLen;
        }
        return text.substring(0, chars);
    }

    private static String stripTrailingUnsafeChars(String text) {
        int end = text.length();
        while (end > 0) {
            char c = text.charAt(end - 1);
            if (c == '.' || c == ' ' || c == '-') {
                end--;
            } else {
                break;
            }
        }
        return text.substring(0, end);
    }

    private static String extractShortId(String versionId) {
        int dash = versionId.lastIndexOf('-');
        String tail = dash >= 0 && dash + 1 < versionId.length()
            ? versionId.substring(dash + 1) : versionId;
        StringBuilder clean = new StringBuilder();
        for (int i = 0; i < tail.length() && clean.length() < 8; i++) {
            char c = tail.charAt(i);
            if ((c >= '0' && c <= '9') || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) {
                clean.append(Character.toLowerCase(c));
            }
        }
        return clean.length() > 0 ? clean.toString() : "backup";
    }

    private static void checkCancellation(BackupCancellation cancellation) throws BackupException {
        try {
            cancellation.check();
        } catch (InterruptedIOException interrupted) {
            throw new BackupException("worldbackup.error.cancelled", interrupted);
        }
    }

    public static final class ExportResult {
        private final Path zipPath;
        private final String fileName;
        private final long zipBytes;
        private final int exportedFiles;

        ExportResult(Path zipPath, String fileName, long zipBytes, int exportedFiles) {
            this.zipPath = Objects.requireNonNull(zipPath, "zipPath");
            this.fileName = Objects.requireNonNull(fileName, "fileName");
            this.zipBytes = zipBytes;
            this.exportedFiles = exportedFiles;
        }

        public Path getZipPath() { return zipPath; }
        public String getFileName() { return fileName; }
        public long getZipBytes() { return zipBytes; }
        public int getExportedFiles() { return exportedFiles; }
    }
}
