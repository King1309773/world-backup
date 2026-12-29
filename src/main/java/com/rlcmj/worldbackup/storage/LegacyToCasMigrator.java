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

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.zip.CRC32;
import java.util.zip.CheckedInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Lossless, verified migrator converting Format 1/2 legacy ZIP restore points into Format 3
 * Packfile CAS snapshots while preserving existing CAS versions, metadata, labels, and pins.
 *
 * <p>All legacy restore chains are validated and every new CAS pack + recipe is written and
 * verified BEFORE {@code index.json} is atomically replaced. Any failure aborts with zero
 * modification to {@code index.json} or existing {@code .zip} archives.
 */
final class LegacyToCasMigrator {
    private static final long SPACE_RESERVE_BYTES = 64L * 1024L * 1024L;
    private static final int STREAM_BUFFER_BYTES = 65536;
    private static final int MAX_OPEN_SOURCE_ZIPS = 16;
    private static final String LEGACY_DATA_PREFIX = "data/";

    @FunctionalInterface
    interface RecipeWriter {
        CasRecipeStore.WrittenRecipe write(Path repository, String archiveName,
                                           CasRecipeStore.CasRecipe recipe,
                                           BackupCancellation cancellation) throws BackupException;
    }

    private final ArchiveStore archiveStore;
    private final CatalogStore catalogStore;
    private final DiskSpaceCheck.Probe spaceProbe;
    private final RecipeWriter recipeWriter;

    LegacyToCasMigrator() {
        this(new ArchiveStore(), new CatalogStore(),
            path -> Files.getFileStore(path).getUsableSpace(),
            CasRecipeStore::write);
    }

    LegacyToCasMigrator(ArchiveStore archiveStore, CatalogStore catalogStore,
                        DiskSpaceCheck.Probe spaceProbe) {
        this(archiveStore, catalogStore, spaceProbe, CasRecipeStore::write);
    }

    LegacyToCasMigrator(ArchiveStore archiveStore, CatalogStore catalogStore,
                        DiskSpaceCheck.Probe spaceProbe, RecipeWriter recipeWriter) {
        this.archiveStore = Objects.requireNonNull(archiveStore, "archiveStore");
        this.catalogStore = Objects.requireNonNull(catalogStore, "catalogStore");
        this.spaceProbe = Objects.requireNonNull(spaceProbe, "spaceProbe");
        this.recipeWriter = Objects.requireNonNull(recipeWriter, "recipeWriter");
    }

    BackupManagerService.MigrationResult migrate(Path repository, String expectedWorldId,
            BackupCancellation cancellation, ProgressSink progress) throws BackupException {
        Objects.requireNonNull(repository, "repository");
        BackupCancellation effectiveCancel = cancellation != null
            ? cancellation : new BackupCancellation();
        ProgressSink safeProgress = ProgressSink.safe(progress);
        return BackupRepository.mutateCatalog(repository, () -> migrateLocked(
            repository, expectedWorldId, effectiveCancel, safeProgress));
    }

    private BackupManagerService.MigrationResult migrateLocked(Path repository,
            String expectedWorldId, BackupCancellation cancellation, ProgressSink progress)
            throws BackupException {
        Path repo = requireSafeRepository(repository);
        RestoredTreeVerifier.validateCatalogFile(repo);
        CatalogStore.StampedCatalog stamped = catalogStore.loadStamped(repo, cancellation);
        BackupCatalog sourceCatalog = stamped.getCatalog();
        if (expectedWorldId == null || !expectedWorldId.equals(sourceCatalog.getWorldId())) {
            throw new BackupException("worldbackup.error.catalog_mismatch");
        }

        BackupManagerService storageHelper = new BackupManagerService(catalogStore, new RetentionPlanner());
        long bytesBefore = storageHelper.measureInitialStorage(repo, sourceCatalog, cancellation)
            .getDiskBytes();

        RestoreChainPlanner.indexVersions(sourceCatalog);

        List<BackupVersion> visibleLegacy = new ArrayList<>();
        Set<String> legacyArchiveNames = new LinkedHashSet<>();
        Set<String> existingCasArchives = new HashSet<>();
        boolean hasAnyLegacy = false;
        for (BackupVersion version : sourceCatalog.getVersions()) {
            if (!version.isCas()) {
                hasAnyLegacy = true;
                legacyArchiveNames.add(version.getArchiveName());
                if (version.isVisible()) {
                    visibleLegacy.add(version);
                }
            } else {
                existingCasArchives.add(version.getArchiveName());
            }
        }
        if (!hasAnyLegacy) {
            return new BackupManagerService.MigrationResult(
                0, 0, bytesBefore, bytesBefore, 0L, Collections.emptyList());
        }

        visibleLegacy.sort(Comparator.comparingLong(BackupVersion::getCreatedAt)
            .thenComparing(BackupVersion::getId));

        ProgressStep validating = progress.begin(ProgressStage.RESTORE_VALIDATE,
            ProgressUnit.FILES, visibleLegacy.size());
        // Phase 1: Validate existing packs, collision safety, and every visible legacy restore chain BEFORE mutating disk.
        boolean packsDirExisted = Files.exists(repo.resolve(PackStore.PACKS_DIR), LinkOption.NOFOLLOW_LINKS);
        boolean snapshotsDirExisted = Files.exists(repo.resolve(CasRecipeStore.SNAPSHOTS_DIR), LinkOption.NOFOLLOW_LINKS);
        Path existingSnapshotsDir = CasRecipeStore.resolveSnapshotsDir(repo, false);
        for (BackupVersion target : visibleLegacy) {
            String plannedRecipeName = PortablePaths.requireSafeBasename(
                target.getId() + CasRecipeStore.RECIPE_EXT);
            if (existingCasArchives.contains(plannedRecipeName)
                    || (existingSnapshotsDir != null
                        && Files.exists(existingSnapshotsDir.resolve(plannedRecipeName),
                            LinkOption.NOFOLLOW_LINKS))) {
                throw new BackupException("worldbackup.error.restore_chain");
            }
        }
        PackStore.PackIndex existingPackIndex = PackStore.openIndex(repo, cancellation);
        if (!existingPackIndex.getCorruptPacks().isEmpty()) {
            String badPack = existingPackIndex.getCorruptPacks().iterator().next();
            throw new BackupException("worldbackup.error.archive_corrupt_named", badPack);
        }

        Map<String, ArchiveStore.ArchiveDescription> descriptionCache = new HashMap<>();
        List<LegacyVersionPlan> plans = new ArrayList<>(visibleLegacy.size());
        Map<String, Long> uniquePayloadSizes = new HashMap<>();
        long totalPayloadBytes = 0L;
        long maxSingleMcaBytes = 0L;
        for (BackupVersion target : visibleLegacy) {
            checkCancellation(cancellation);
            List<BackupVersion> chain = RestoreChainPlanner.resolveChain(sourceCatalog, target.getId());
            List<ArchiveStore.ArchiveDescription> descriptions = new ArrayList<>(chain.size());
            for (int i = 0; i < chain.size(); i++) {
                checkCancellation(cancellation);
                BackupVersion link = chain.get(i);
                ArchiveStore.ArchiveDescription desc = descriptionCache.get(link.getArchiveName());
                if (desc == null) {
                    Path archive = RestoredTreeVerifier.resolveArchive(repo, link.getArchiveName());
                    try {
                        desc = archiveStore.readDescription(archive, cancellation);
                    } catch (BackupException failure) {
                        throw RestoredTreeVerifier.withArchiveName(failure, link.getArchiveName());
                    }
                    descriptionCache.put(link.getArchiveName(), desc);
                }
                RestoreChainPlanner.validateArchiveInspection(chain, i, link,
                    new RestoreChainPlanner.ArchiveInspection(desc.getSnapshot(),
                        new RestoreChainPlanner.ArchiveMetadata(
                            new TreeSet<>(desc.getIncluded()),
                            new TreeSet<>(desc.getDeleted()))));
                descriptions.add(desc);
            }
            List<Map<String, FileFingerprint>> selected = RestoreChainPlanner.planSelectedPayloads(descriptions);
            plans.add(new LegacyVersionPlan(target, chain, selected));
            for (Map.Entry<String, FileFingerprint> entry : target.getManifest().getFiles().entrySet()) {
                if (RestoreChainPlanner.SESSION_LOCK.equals(entry.getKey())) {
                    continue;
                }
                FileFingerprint fp = entry.getValue();
                if (AnvilRegionCodec.isCandidatePath(entry.getKey()) && fp.getSize() > maxSingleMcaBytes) {
                    maxSingleMcaBytes = fp.getSize();
                }
                String dedupKey = entry.getKey() + "\0" + fp.getSize() + "\0" + fp.getSha256();
                if (!uniquePayloadSizes.containsKey(dedupKey)) {
                    uniquePayloadSizes.put(dedupKey, fp.getSize());
                    totalPayloadBytes = saturatingAdd(totalPayloadBytes, fp.getSize());
                }
            }
            validating.advance(1);
        }
        validating.complete();

        long requiredBytes = saturatingAdd(
            saturatingAdd(totalPayloadBytes, maxSingleMcaBytes), SPACE_RESERVE_BYTES);
        DiskSpaceCheck.require("archive", repo, requiredBytes, spaceProbe);

        // Phase 2: Pack all visible legacy versions into Format 3 CAS packs and recipes.
        List<Path> createdPacks = new ArrayList<>();
        List<Path> createdRecipes = new ArrayList<>();
        boolean catalogSaved = false;
        try {
            ProgressStep writing = progress.begin(ProgressStage.ARCHIVE_WRITE,
                ProgressUnit.BYTES, Math.max(0L, totalPayloadBytes));
            Map<String, ConvertedFile> convertedCache = new HashMap<>();
            List<PendingRecipe> pendingRecipes = new ArrayList<>(plans.size());

            try (PackStore.PackWriteSession writer = PackStore.openWriter(
                    repo, existingPackIndex, CompressionProfile.BALANCED,
                    cancellation, BackgroundIoLimiter.unlimited());
                 ZipFilePool zipPool = new ZipFilePool(MAX_OPEN_SOURCE_ZIPS)) {
                for (LegacyVersionPlan plan : plans) {
                    checkCancellation(cancellation);
                    long bytesBeforeVersion = writer.getTotalWrittenBytes();
                    Map<String, CasRecipeStore.RecipeEntry> entries = new TreeMap<>();
                    Map<String, String> semanticDigests = new TreeMap<>();
                    Map<String, SourceRef> sourcesByPath = buildSourceLookup(repo, plan);
                    SnapshotManifest cleanedManifest = new SnapshotManifest();
                    long cleanedOriginalBytes = 0L;

                    for (Map.Entry<String, FileFingerprint> item : plan.target.getManifest().getFiles().entrySet()) {
                        checkCancellation(cancellation);
                        String relPath = item.getKey();
                        if (RestoreChainPlanner.SESSION_LOCK.equals(relPath)) {
                            continue;
                        }
                        FileFingerprint fp = item.getValue();
                        cleanedManifest.put(relPath, fp);
                        cleanedOriginalBytes = saturatingAdd(cleanedOriginalBytes, fp.getSize());
                        String cacheKey = relPath + "\0" + fp.getSize() + "\0" + fp.getSha256();
                        ConvertedFile cached = convertedCache.get(cacheKey);
                        if (cached != null) {
                            entries.put(relPath, cached.recipeEntry);
                            if (cached.semanticDigest != null && !ChangeDetector.isIgnoredPath(relPath)) {
                                semanticDigests.put(relPath, cached.semanticDigest);
                            }
                            continue;
                        }
                        SourceRef src = sourcesByPath.get(relPath);
                        if (src == null) {
                            throw RestoredTreeVerifier.withArchiveName(
                                new BackupException("worldbackup.error.archive_corrupt"),
                                plan.target.getArchiveName());
                        }
                        ConvertedFile converted = packLegacyFile(
                            repo, zipPool, src.archivePath, src.archiveName, relPath, fp,
                            writer, writing, cancellation);
                        convertedCache.put(cacheKey, converted);
                        entries.put(relPath, converted.recipeEntry);
                        if (converted.semanticDigest != null && !ChangeDetector.isIgnoredPath(relPath)) {
                            semanticDigests.put(relPath, converted.semanticDigest);
                        }
                    }

                    String semanticHash = ChangeDetector.combineManifestHash(
                        cleanedManifest, semanticDigests);
                    long versionPackDelta = Math.max(0L, writer.getTotalWrittenBytes() - bytesBeforeVersion);
                    CasRecipeStore.CasRecipe recipe = new CasRecipeStore.CasRecipe(
                        sourceCatalog.getWorldId(), plan.target.getId(), entries);
                    pendingRecipes.add(new PendingRecipe(plan.target, cleanedManifest,
                        cleanedOriginalBytes, recipe, semanticHash, versionPackDelta));
                }
                createdPacks.addAll(writer.commit());
            }
            writing.complete();

            // Write all .wbsnap.gz recipes and verify against freshly reopened pack index.
            ProgressStep verifying = progress.begin(ProgressStage.ARCHIVE_VERIFY,
                ProgressUnit.FILES, pendingRecipes.size());
            Map<String, BackupVersion> migratedById = new LinkedHashMap<>();
            Path snapshotsDir = repo.resolve(CasRecipeStore.SNAPSHOTS_DIR).toAbsolutePath().normalize();
            for (PendingRecipe pending : pendingRecipes) {
                checkCancellation(cancellation);
                String recipeArchiveName = pending.original.getId() + CasRecipeStore.RECIPE_EXT;
                Path plannedRecipePath = snapshotsDir.resolve(recipeArchiveName).normalize();
                // Phase 1 proved this recipe did not pre-exist; record before write so post-publish failures roll back cleanly.
                createdRecipes.add(plannedRecipePath);
                CasRecipeStore.WrittenRecipe written = recipeWriter.write(
                    repo, recipeArchiveName, pending.recipe, cancellation);

                long archiveBytes = pending.packBytesDelta + written.bytes;
                BackupVersion migrated = BackupVersion.cas(
                    pending.original.getId(),
                    pending.original.getCreatedAt(),
                    pending.original.getTrigger(),
                    recipeArchiveName,
                    pending.cleanedOriginalBytes,
                    archiveBytes,
                    pending.original.getDurationMillis(),
                    pending.cleanedManifest,
                    written.sha256,
                    pending.semanticHash);
                if (!pending.original.getLabel().isEmpty() || pending.original.isPinned()) {
                    migrated = migrated.withMetadata(pending.original.getLabel(),
                        pending.original.isPinned());
                }
                migratedById.put(migrated.getId(), migrated);
            }

            // Phase 3: Full verification of reopened PackIndex + every newly written CAS recipe.
            PackStore.PackIndex verifiedIndex = PackStore.openIndex(repo, cancellation);
            if (!verifiedIndex.getCorruptPacks().isEmpty()) {
                String badPack = verifiedIndex.getCorruptPacks().iterator().next();
                throw new BackupException("worldbackup.error.archive_corrupt_named", badPack);
            }
            for (BackupVersion migrated : migratedById.values()) {
                checkCancellation(cancellation);
                CasRecipeStore.CasRecipe verifiedRecipe = CasRecipeStore.readVerified(
                    repo, migrated.getArchiveName(), migrated.getRecipeSha256(), cancellation);
                for (String blobSha : CasRecipeStore.collectReferencedBlobs(verifiedRecipe)) {
                    if (verifiedIndex.locate(blobSha) == null) {
                        throw RestoredTreeVerifier.withArchiveName(
                            new BackupException("worldbackup.error.archive_corrupt"),
                            migrated.getArchiveName());
                    }
                }
                verifying.advance(1);
            }
            verifying.complete();

            // Phase 4: Atomically commit Format 3 index.json (preserving existing CAS versions & order).
            ProgressStep publishing = progress.begin(ProgressStage.PUBLISH, ProgressUnit.NONE, -1);
            BackupCatalog updatedCatalog = BackupCatalog.empty(
                sourceCatalog.getWorldId(),
                sourceCatalog.getDisplayName(),
                BackupCatalog.CAS_FORMAT_VERSION);
            for (BackupVersion version : sourceCatalog.getVersions()) {
                if (version.isCas()) {
                    updatedCatalog.add(version);
                } else if (version.isVisible()) {
                    BackupVersion converted = migratedById.get(version.getId());
                    if (converted != null) {
                        updatedCatalog.add(converted);
                    }
                }
                // Hidden legacy incremental parents are no longer needed once all visible versions are CAS.
            }
            catalogStore.saveReplacing(repo, stamped, updatedCatalog, cancellation);
            catalogSaved = true;
            publishing.complete();

            // Phase 5: Post-commit cleanup of superseded legacy .zip archives & pack compaction.
            Set<String> retainedArchives = new HashSet<>();
            for (BackupVersion v : updatedCatalog.getVersions()) {
                retainedArchives.add(v.getArchiveName());
            }
            List<String> warnings = new ArrayList<>();
            int removedLegacy = 0;
            for (String legacyZip : legacyArchiveNames) {
                if (retainedArchives.contains(legacyZip)) {
                    continue;
                }
                try {
                    String safeName = PortablePaths.requireSafeBasename(legacyZip);
                    Path archive = repo.resolve(safeName).toAbsolutePath().normalize();
                    if (!archive.getParent().equals(repo)) {
                        throw new IOException("archive escaped repository");
                    }
                    if (!Files.exists(archive, LinkOption.NOFOLLOW_LINKS)) {
                        continue;
                    }
                    BasicFileAttributes attr = Files.readAttributes(archive,
                        BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (!attr.isRegularFile() || attr.isOther() || Files.isSymbolicLink(archive)
                            || RestoredTreeVerifier.isWindowsReparsePoint(archive)) {
                        throw new IOException("unsafe legacy archive file");
                    }
                    if (Files.deleteIfExists(archive)) {
                        removedLegacy++;
                    }
                } catch (IOException | RuntimeException failure) {
                    warnings.add(legacyZip);
                }
            }
            try {
                PackCompactor.eager().collectAndCompact(repo, updatedCatalog, true,
                    new BackupCancellation(), BackgroundIoLimiter.unlimited());
            } catch (BackupException | RuntimeException ignored) {
                // Catalog is committed; compaction retries on the next backup or compact action.
            }

            long bytesAfter;
            try {
                bytesAfter = storageHelper.measureInitialStorage(
                    repo, updatedCatalog, new BackupCancellation()).getDiskBytes();
            } catch (BackupException | RuntimeException ignored) {
                bytesAfter = bytesBefore;
            }
            long reclaimed = Math.max(0L, bytesBefore - bytesAfter);
            return new BackupManagerService.MigrationResult(
                migratedById.size(), removedLegacy, bytesBefore, bytesAfter, reclaimed, warnings);
        } catch (BackupException failure) {
            if (!catalogSaved) {
                rollbackCreatedFiles(repo, createdRecipes, createdPacks,
                    packsDirExisted, snapshotsDirExisted, failure);
            }
            throw failure;
        } catch (InterruptedIOException interrupted) {
            BackupException wrapped = new BackupException("worldbackup.error.cancelled", interrupted);
            if (!catalogSaved) {
                rollbackCreatedFiles(repo, createdRecipes, createdPacks,
                    packsDirExisted, snapshotsDirExisted, wrapped);
            }
            throw wrapped;
        } catch (IOException | RuntimeException failure) {
            BackupException wrapped = new BackupException("worldbackup.error.archive_write", failure);
            if (!catalogSaved) {
                rollbackCreatedFiles(repo, createdRecipes, createdPacks,
                    packsDirExisted, snapshotsDirExisted, wrapped);
            }
            throw wrapped;
        }
    }

    private static ConvertedFile packLegacyFile(Path repo, ZipFilePool zipPool, Path archivePath,
            String archiveName, String relPath, FileFingerprint expected,
            PackStore.PackWriteSession writer, ProgressStep writing,
            BackupCancellation cancellation) throws BackupException, IOException {
        ZipFile zip = zipPool.get(archivePath);
        ZipEntry entry = zip.getEntry(LEGACY_DATA_PREFIX + relPath);
        if (entry == null || entry.isDirectory()) {
            throw RestoredTreeVerifier.withArchiveName(
                new BackupException("worldbackup.error.archive_corrupt"), archiveName);
        }

        if (AnvilRegionCodec.isCandidatePath(relPath)) {
            Path tempFile = repo.resolve(".migrate-mca-"
                + UUID.randomUUID().toString().replace("-", "") + PackStore.BUILDING_SUFFIX).normalize();
            RestoredTreeVerifier.requireDirectChild(repo, tempFile, "migrate-mca");
            try {
                extractAndVerifyToFile(zip, entry, tempFile, expected, archiveName,
                    writing, cancellation);
                AnvilRegionCodec.SplitSummary split = AnvilRegionCodec.splitStreaming(
                    tempFile, cancellation, writer::putIfAbsent);
                if (split != null) {
                    CasRecipeStore.RecipeEntry recipeEntry = CasRecipeStore.RecipeEntry.mcaRegion(
                        expected.getSize(), expected.getSha256(),
                        split.chunkContentHash, split.recipe);
                    return new ConvertedFile(recipeEntry, split.chunkContentHash);
                }
                // Fallback for non-standard .mca files
                return packTempFileAsRegular(tempFile, relPath, expected, writer, cancellation);
            } finally {
                try { Files.deleteIfExists(tempFile); } catch (IOException ignored) { }
            }
        }

        if (expected.getSize() > PackStore.LARGE_FILE_THRESHOLD) {
            return streamLargeLegacyFileToBlocks(zip, entry, relPath, expected, archiveName,
                writer, writing, cancellation);
        }

        byte[] raw = readAndVerifyBytes(zip, entry, expected, archiveName, writing, cancellation);
        String semanticDigest = computeSemanticDigestForBytes(relPath, raw, expected.getSha256());
        boolean compressible = PackStore.shouldCompress(relPath, raw);
        writer.putIfAbsent(expected.getSha256(), raw, PackStore.KIND_FILE, compressible);
        CasRecipeStore.RecipeEntry recipeEntry = CasRecipeStore.RecipeEntry.fileBlob(
            expected.getSize(), expected.getSha256(), semanticDigest);
        return new ConvertedFile(recipeEntry, semanticDigest);
    }

    private static ConvertedFile packTempFileAsRegular(Path tempFile, String relPath,
            FileFingerprint expected, PackStore.PackWriteSession writer,
            BackupCancellation cancellation) throws BackupException, IOException {
        if (expected.getSize() > PackStore.LARGE_FILE_THRESHOLD) {
            List<CasRecipeStore.BlockRef> blocks = new ArrayList<>();
            try (InputStream in = Files.newInputStream(tempFile, StandardOpenOption.READ,
                    LinkOption.NOFOLLOW_LINKS)) {
                byte[] buf = new byte[PackStore.LARGE_FILE_BLOCK_SIZE];
                long remaining = expected.getSize();
                boolean first = true;
                boolean compressible = true;
                while (remaining > 0L) {
                    cancellation.check();
                    int want = (int) Math.min(buf.length, remaining);
                    int filled = 0;
                    while (filled < want) {
                        int n = in.read(buf, filled, want - filled);
                        if (n < 0) throw new IOException("Unexpected EOF: " + relPath);
                        filled += n;
                    }
                    byte[] blockBytes = filled == buf.length ? buf.clone()
                        : Arrays.copyOf(buf, filled);
                    if (first) {
                        compressible = PackStore.shouldCompress(relPath, blockBytes);
                        first = false;
                    }
                    String blockSha = PackStore.sha256Hex(blockBytes);
                    blocks.add(new CasRecipeStore.BlockRef(filled, blockSha));
                    writer.putIfAbsent(blockSha, blockBytes, PackStore.KIND_FILE, compressible);
                    remaining -= filled;
                }
            }
            return new ConvertedFile(
                CasRecipeStore.RecipeEntry.blobList(expected.getSize(), expected.getSha256(),
                    expected.getSha256(), blocks),
                expected.getSha256());
        }
        byte[] raw = Files.readAllBytes(tempFile);
        boolean compressible = PackStore.shouldCompress(relPath, raw);
        writer.putIfAbsent(expected.getSha256(), raw, PackStore.KIND_FILE, compressible);
        return new ConvertedFile(
            CasRecipeStore.RecipeEntry.fileBlob(expected.getSize(), expected.getSha256(),
                expected.getSha256()),
            expected.getSha256());
    }

    private static ConvertedFile streamLargeLegacyFileToBlocks(ZipFile zip, ZipEntry entry,
            String relPath, FileFingerprint expected, String archiveName,
            PackStore.PackWriteSession writer, ProgressStep writing,
            BackupCancellation cancellation) throws BackupException, IOException {
        CRC32 crc = new CRC32();
        MessageDigest fullDigest = ArchiveStore.sha256();
        List<CasRecipeStore.BlockRef> blocks = new ArrayList<>();
        byte[] blockBuf = new byte[PackStore.LARGE_FILE_BLOCK_SIZE];
        long totalRead = 0L;
        boolean firstBlock = true;
        boolean compressible = true;
        try (InputStream in = new CheckedInputStream(zip.getInputStream(entry), crc)) {
            int filled = 0;
            while (true) {
                cancellation.check();
                int n = in.read(blockBuf, filled, blockBuf.length - filled);
                if (n < 0) {
                    if (filled > 0) {
                        byte[] tail = Arrays.copyOf(blockBuf, filled);
                        if (firstBlock) {
                            compressible = PackStore.shouldCompress(relPath, tail);
                            firstBlock = false;
                        }
                        String blockSha = PackStore.sha256Hex(tail);
                        blocks.add(new CasRecipeStore.BlockRef(filled, blockSha));
                        writer.putIfAbsent(blockSha, tail, PackStore.KIND_FILE, compressible);
                    }
                    break;
                }
                if (n > 0) {
                    totalRead += n;
                    if (totalRead > expected.getSize()) {
                        throw RestoredTreeVerifier.withArchiveName(
                            new BackupException("worldbackup.error.archive_corrupt"), archiveName);
                    }
                    fullDigest.update(blockBuf, filled, n);
                    filled += n;
                    writing.advance(n);
                    if (filled == blockBuf.length) {
                        byte[] chunk = blockBuf.clone();
                        if (firstBlock) {
                            compressible = PackStore.shouldCompress(relPath, chunk);
                            firstBlock = false;
                        }
                        String blockSha = PackStore.sha256Hex(chunk);
                        blocks.add(new CasRecipeStore.BlockRef(filled, blockSha));
                        writer.putIfAbsent(blockSha, chunk, PackStore.KIND_FILE, compressible);
                        filled = 0;
                    }
                }
            }
        }
        verifyReadback(entry, totalRead, crc.getValue(),
            ArchiveStore.lowercaseHex(fullDigest.digest()), expected, archiveName);
        String semanticDigest;
        if (ChangeDetector.isIgnoredPath(relPath)) {
            semanticDigest = null;
        } else if ("level.dat".equals(relPath) && expected.getSize() <= NewWorldLevelData.maxNbtBytes()) {
            try (InputStream semIn = zip.getInputStream(entry)) {
                semanticDigest = ChangeDetector.levelDatDigestFromStream(semIn, expected.getSha256());
            }
        } else if (ChangeDetector.isStatsJson(relPath)
                && expected.getSize() <= ChangeDetector.MAX_STATS_BYTES) {
            try (InputStream semIn = zip.getInputStream(entry)) {
                semanticDigest = ChangeDetector.statsJsonDigestFromStream(
                    semIn, expected.getSha256(), cancellation);
            }
        } else {
            semanticDigest = expected.getSha256();
        }
        return new ConvertedFile(
            CasRecipeStore.RecipeEntry.blobList(expected.getSize(), expected.getSha256(),
                semanticDigest, blocks),
            semanticDigest);
    }

    static void extractAndVerifyToFile(ZipFile zip, ZipEntry entry, Path target,
            FileFingerprint expected, String archiveName, ProgressStep writing,
            BackupCancellation cancellation) throws BackupException, IOException {
        CRC32 crc = new CRC32();
        MessageDigest digest = ArchiveStore.sha256();
        byte[] buf = new byte[STREAM_BUFFER_BYTES];
        long total = 0L;
        try (InputStream in = new CheckedInputStream(zip.getInputStream(entry), crc);
             OutputStream rawOut = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW,
                 StandardOpenOption.WRITE);
             OutputStream out = new BufferedOutputStream(rawOut, STREAM_BUFFER_BYTES)) {
            int n;
            while ((n = in.read(buf)) >= 0) {
                cancellation.check();
                if (n > 0) {
                    total += n;
                    if (total > expected.getSize()) {
                        throw RestoredTreeVerifier.withArchiveName(
                            new BackupException("worldbackup.error.archive_corrupt"), archiveName);
                    }
                    out.write(buf, 0, n);
                    digest.update(buf, 0, n);
                    writing.advance(n);
                }
            }
        }
        verifyReadback(entry, total, crc.getValue(),
            ArchiveStore.lowercaseHex(digest.digest()), expected, archiveName);
    }

    private static byte[] readAndVerifyBytes(ZipFile zip, ZipEntry entry, FileFingerprint expected,
            String archiveName, ProgressStep writing, BackupCancellation cancellation)
            throws BackupException, IOException {
        CRC32 crc = new CRC32();
        MessageDigest digest = ArchiveStore.sha256();
        ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(expected.getSize(), 65536L));
        byte[] buf = new byte[STREAM_BUFFER_BYTES];
        long total = 0L;
        try (InputStream in = new CheckedInputStream(zip.getInputStream(entry), crc)) {
            int n;
            while ((n = in.read(buf)) >= 0) {
                cancellation.check();
                if (n > 0) {
                    out.write(buf, 0, n);
                    digest.update(buf, 0, n);
                    total += n;
                    if (total > expected.getSize()) {
                        throw RestoredTreeVerifier.withArchiveName(
                            new BackupException("worldbackup.error.archive_corrupt"), archiveName);
                    }
                    writing.advance(n);
                }
            }
        }
        verifyReadback(entry, total, crc.getValue(),
            ArchiveStore.lowercaseHex(digest.digest()), expected, archiveName);
        return out.toByteArray();
    }

    private static String computeSemanticDigestForBytes(String relPath, byte[] raw,
            String fallbackSha) {
        if (ChangeDetector.isIgnoredPath(relPath)) {
            return null;
        }
        if ("level.dat".equals(relPath) || ChangeDetector.isStatsJson(relPath)) {
            return ChangeDetector.fileSemanticDigestFromBytes(relPath, raw, fallbackSha);
        }
        return fallbackSha;
    }

    private static void verifyReadback(ZipEntry entry, long actualSize, long actualCrc,
            String actualSha, FileFingerprint expected, String archiveName)
            throws BackupException {
        if ((entry.getSize() >= 0L && entry.getSize() != actualSize)
                || (entry.getCrc() >= 0L && entry.getCrc() != actualCrc)
                || actualSize != expected.getSize()
                || !expected.getSha256().equals(actualSha)) {
            throw RestoredTreeVerifier.withArchiveName(
                new BackupException("worldbackup.error.archive_corrupt"), archiveName);
        }
    }

    private static Map<String, SourceRef> buildSourceLookup(Path repo, LegacyVersionPlan plan)
            throws BackupException {
        Map<String, SourceRef> lookup = new HashMap<>();
        for (int i = 0; i < plan.chain.size(); i++) {
            BackupVersion link = plan.chain.get(i);
            Map<String, FileFingerprint> selected = plan.selectedPayloads.get(i);
            if (selected.isEmpty()) continue;
            Path archive = RestoredTreeVerifier.resolveArchive(repo, link.getArchiveName());
            for (String path : selected.keySet()) {
                lookup.put(path, new SourceRef(archive, link.getArchiveName()));
            }
        }
        return lookup;
    }

    private static void rollbackCreatedFiles(Path repo, List<Path> createdRecipes,
            List<Path> createdPacks, boolean packsDirExisted, boolean snapshotsDirExisted,
            Throwable primary) {
        for (Path recipe : createdRecipes) {
            try { Files.deleteIfExists(recipe); } catch (IOException e) { primary.addSuppressed(e); }
        }
        for (Path pack : createdPacks) {
            try { Files.deleteIfExists(pack); } catch (IOException e) { primary.addSuppressed(e); }
        }
        if (!snapshotsDirExisted) {
            try { Files.deleteIfExists(repo.resolve(CasRecipeStore.SNAPSHOTS_DIR)); }
            catch (IOException ignored) { }
        }
        if (!packsDirExisted) {
            try { Files.deleteIfExists(repo.resolve(PackStore.PACKS_DIR)); }
            catch (IOException ignored) { }
        }
    }

    private static Path requireSafeRepository(Path repository) throws BackupException {
        try {
            Path repo = RestoredTreeVerifier.requireDirectory(repository);
            if (RestoredTreeVerifier.isWindowsReparsePoint(repo)) {
                throw RestoredTreeVerifier.pathEscape(repository);
            }
            return repo;
        } catch (BackupException failure) {
            throw failure;
        } catch (IOException | RuntimeException failure) {
            throw RestoredTreeVerifier.pathEscape(repository, failure);
        }
    }

    private static void checkCancellation(BackupCancellation cancellation) throws BackupException {
        try {
            if (cancellation != null) cancellation.check();
        } catch (InterruptedIOException interrupted) {
            throw new BackupException("worldbackup.error.cancelled", interrupted);
        }
    }

    private static long saturatingAdd(long a, long b) {
        if (b <= 0L) return a;
        return a > Long.MAX_VALUE - b ? Long.MAX_VALUE : a + b;
    }

    private static final class LegacyVersionPlan {
        final BackupVersion target;
        final List<BackupVersion> chain;
        final List<Map<String, FileFingerprint>> selectedPayloads;

        LegacyVersionPlan(BackupVersion target, List<BackupVersion> chain,
                          List<Map<String, FileFingerprint>> selectedPayloads) {
            this.target = target;
            this.chain = chain;
            this.selectedPayloads = selectedPayloads;
        }
    }

    private static final class SourceRef {
        final Path archivePath;
        final String archiveName;

        SourceRef(Path archivePath, String archiveName) {
            this.archivePath = archivePath;
            this.archiveName = archiveName;
        }
    }

    private static final class ConvertedFile {
        final CasRecipeStore.RecipeEntry recipeEntry;
        final String semanticDigest;

        ConvertedFile(CasRecipeStore.RecipeEntry recipeEntry, String semanticDigest) {
            this.recipeEntry = recipeEntry;
            this.semanticDigest = semanticDigest;
        }
    }

    /** LRU-bounded ZipFile handle pool to avoid re-parsing central directories per file during migration. */
    static final class ZipFilePool implements AutoCloseable {
        private final int maxOpen;
        private final LinkedHashMap<Path, ZipFile> openFiles;
        private boolean closed;

        ZipFilePool(int maxOpen) {
            this.maxOpen = Math.max(1, maxOpen);
            int initialCapacity = Math.max(16, (int) Math.ceil(this.maxOpen / 0.75f) + 1);
            this.openFiles = new LinkedHashMap<Path, ZipFile>(initialCapacity, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Path, ZipFile> eldest) {
                    if (size() > ZipFilePool.this.maxOpen) {
                        closeQuietly(eldest.getValue());
                        return true;
                    }
                    return false;
                }
            };
        }

        ZipFile get(Path archivePath) throws IOException {
            if (closed) {
                throw new IOException("ZipFilePool is closed");
            }
            Path key = Objects.requireNonNull(archivePath, "archivePath").toAbsolutePath().normalize();
            ZipFile cached = openFiles.get(key);
            if (cached != null) {
                return cached;
            }
            ZipFile opened = new ZipFile(key.toFile(), StandardCharsets.UTF_8);
            openFiles.put(key, opened);
            return opened;
        }

        int getOpenCount() {
            return openFiles.size();
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            for (ZipFile zf : openFiles.values()) {
                closeQuietly(zf);
            }
            openFiles.clear();
        }

        private static void closeQuietly(ZipFile zf) {
            if (zf != null) {
                try {
                    zf.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static final class PendingRecipe {
        final BackupVersion original;
        final SnapshotManifest cleanedManifest;
        final long cleanedOriginalBytes;
        final CasRecipeStore.CasRecipe recipe;
        final String semanticHash;
        final long packBytesDelta;

        PendingRecipe(BackupVersion original, SnapshotManifest cleanedManifest,
                      long cleanedOriginalBytes, CasRecipeStore.CasRecipe recipe,
                      String semanticHash, long packBytesDelta) {
            this.original = original;
            this.cleanedManifest = cleanedManifest;
            this.cleanedOriginalBytes = cleanedOriginalBytes;
            this.recipe = recipe;
            this.semanticHash = semanticHash;
            this.packBytesDelta = packBytesDelta;
        }
    }
}
