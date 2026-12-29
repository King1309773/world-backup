package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackgroundIoLimiter;
import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupCatalog;
import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.BackupVersion;
import com.rlcmj.worldbackup.core.PortablePaths;
import com.rlcmj.worldbackup.progress.ProgressSink;
import com.rlcmj.worldbackup.progress.ProgressStage;
import com.rlcmj.worldbackup.progress.ProgressStep;
import com.rlcmj.worldbackup.progress.ProgressUnit;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.locks.Lock;

/**
 * Full-payload cryptographic SHA-256 deep integrity auditor for mixed Packfile CAS (Format 3)
 * and legacy ZIP (Format 1/2) backup repositories.
 *
 * <p>Unlike shallow list availability checks, this auditor reads and re-hashes every referenced
 * CAS blob payload (catching silent bitrot inside packs whose header/footer remain valid) and
 * validates every legacy ZIP restore chain's CRC-32, sizes, and SHA-256 digests, deduplicating
 * shared blobs and parent archives so each unique object is verified at most once per audit.</p>
 */
public final class RepositoryIntegrityAuditor {
    private final CatalogStore catalogs;
    private final ArchiveStore archives;
    private final RestoredTreeVerifier.DosAttributeReader dosReader;

    public RepositoryIntegrityAuditor() {
        this(new CatalogStore(), new ArchiveStore(), RestoredTreeVerifier.DEFAULT_DOS_READER);
    }

    RepositoryIntegrityAuditor(CatalogStore catalogs, ArchiveStore archives) {
        this(catalogs, archives, RestoredTreeVerifier.DEFAULT_DOS_READER);
    }

    RepositoryIntegrityAuditor(CatalogStore catalogs, ArchiveStore archives,
                               RestoredTreeVerifier.DosAttributeReader dosReader) {
        this.catalogs = Objects.requireNonNull(catalogs, "catalogs");
        this.archives = Objects.requireNonNull(archives, "archives");
        this.dosReader = Objects.requireNonNull(dosReader, "dosReader");
    }

    public AuditReport audit(Path repository, String expectedWorldId,
                             BackupCancellation cancellation, ProgressSink progress)
            throws BackupException {
        Objects.requireNonNull(repository, "repository");
        BackupCancellation effective = cancellation != null ? cancellation : new BackupCancellation();
        ProgressSink sink = ProgressSink.safe(progress);
        long startNanos = System.nanoTime();
        checkCancellation(effective);

        Path normalized = repository.toAbsolutePath().normalize();
        Lock lock = RepositoryLocks.readLock(normalized);
        lock.lock();
        try {
            checkCancellation(effective);
            if (!existsFailClosed(normalized)) {
                return AuditReport.empty(elapsedMillis(startNanos));
            }
            Path repo = requireSafeRepository(normalized);
            if (!existsFailClosed(repo.resolve("index.json"))) {
                return AuditReport.empty(elapsedMillis(startNanos));
            }
            RestoredTreeVerifier.validateCatalogFile(repo, dosReader);

            BackupCatalog catalog = catalogs.load(repo, effective);
            if (expectedWorldId == null || !expectedWorldId.equals(catalog.getWorldId())) {
                throw new BackupException("worldbackup.error.catalog_mismatch");
            }

            PackStore.PackIndex packIndex = PackStore.openIndex(repo, effective);
            int totalPacksScanned = packIndex.getSummaries().size() + packIndex.getCorruptPacks().size();
            Set<String> corruptPacks = new TreeSet<>(packIndex.getCorruptPacks());

            List<BackupVersion> visible = new ArrayList<>();
            for (BackupVersion version : catalog.getVersions()) {
                if (version.isVisible()) {
                    visible.add(version);
                }
            }

            Map<String, BackupVersion> versionsById = null;
            boolean duplicateVersionIds = false;
            try {
                versionsById = RestoreChainPlanner.indexVersions(catalog);
            } catch (BackupException duplicate) {
                rethrowIfCancelled(duplicate);
                duplicateVersionIds = true;
            }
            Map<String, List<BackupVersion>> chainCache = new HashMap<>();
            // Maps blob SHA-256 -> verified healthy raw length (>= 0), or -1 if no healthy replica exists.
            Map<String, Integer> verifiedBlobSize = new HashMap<>();
            Map<String, CachedLegacyMeta> verifiedLegacyArchives = new HashMap<>();
            Set<String> corruptLegacyArchives = new TreeSet<>();
            List<String> corruptVersionIds = new ArrayList<>();
            int healthyVersions = 0;
            int verifiedBlobs = 0;
            int verifiedArchives = 0;
            long totalBytesHashed = 0L;

            ProgressStep step = sink.begin(ProgressStage.ARCHIVE_VERIFY,
                ProgressUnit.BACKUPS, visible.size());
            try (PackStore.PackReadSession readSession = PackStore.openReadSession(repo)) {
                for (BackupVersion version : visible) {
                    checkCancellation(effective);
                    boolean versionHealthy = true;

                    if (version.isCas()) {
                        if (duplicateVersionIds
                                || version.getParentId() != null || version.getBaseId() != null) {
                            versionHealthy = false;
                        }
                        CasRecipeStore.CasRecipe recipe = null;
                        if (versionHealthy) {
                            try {
                                recipe = CasRecipeStore.readVerified(
                                    repo, version.getArchiveName(), version.getRecipeSha256(), effective);
                            } catch (BackupException failure) {
                                rethrowIfCancelled(failure);
                                versionHealthy = false;
                            }
                        }
                        if (recipe != null && !matchesCatalogManifest(catalog, version, recipe)) {
                            versionHealthy = false;
                        }
                        if (recipe != null && versionHealthy) {
                            Set<String> blobHashes = CasRecipeStore.collectReferencedBlobs(recipe);
                            for (String sha : blobHashes) {
                                checkCancellation(effective);
                                Integer cachedSize = verifiedBlobSize.get(sha);
                                if (cachedSize != null) {
                                    if (cachedSize < 0) {
                                        versionHealthy = false;
                                    }
                                    continue;
                                }
                                List<PackStore.PackLocation> locations = packIndex.locateAll(sha);
                                if (locations.isEmpty()) {
                                    verifiedBlobSize.put(sha, -1);
                                    versionHealthy = false;
                                    continue;
                                }
                                // Audit EVERY replica across packs so corrupt duplicates are always
                                // caught and reported, while keeping the version recoverable if at
                                // least one healthy replica passes SHA-256 verification.
                                int healthyLength = -1;
                                for (PackStore.PackLocation location : locations) {
                                    checkCancellation(effective);
                                    try {
                                        byte[] raw = readSession.readBlob(location, sha, effective,
                                            BackgroundIoLimiter.unlimited());
                                        if (healthyLength < 0) {
                                            healthyLength = raw.length;
                                        }
                                        totalBytesHashed = saturatingAdd(totalBytesHashed, raw.length);
                                    } catch (BackupException failure) {
                                        rethrowIfCancelled(failure);
                                        corruptPacks.add(location.packName);
                                    }
                                }
                                if (healthyLength >= 0) {
                                    verifiedBlobSize.put(sha, healthyLength);
                                    verifiedBlobs++;
                                } else {
                                    verifiedBlobSize.put(sha, -1);
                                    versionHealthy = false;
                                }
                            }
                            // Validate TYPE_BLOB_LIST block sizes against the actually verified healthy replica
                            if (versionHealthy) {
                                for (CasRecipeStore.RecipeEntry entry : recipe.entries.values()) {
                                    if (CasRecipeStore.TYPE_BLOB_LIST.equals(entry.type) && entry.blocks != null) {
                                        for (CasRecipeStore.BlockRef block : entry.blocks) {
                                            Integer verifiedLen = verifiedBlobSize.get(block.sha256);
                                            if (verifiedLen == null || verifiedLen != block.size) {
                                                versionHealthy = false;
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        List<BackupVersion> chain;
                        if (duplicateVersionIds) {
                            versionHealthy = false;
                            chain = Collections.emptyList();
                        } else {
                            try {
                                chain = RestoreChainPlanner.resolveChainCached(
                                    versionsById, version.getId(), chainCache);
                            } catch (BackupException failure) {
                                rethrowIfCancelled(failure);
                                versionHealthy = false;
                                chain = Collections.emptyList();
                            }
                        }
                        for (int chainIndex = 0; chainIndex < chain.size(); chainIndex++) {
                            checkCancellation(effective);
                            BackupVersion chainStep = chain.get(chainIndex);
                            String archiveName = chainStep.getArchiveName();
                            String cacheKey = chainStep.getId() + "\0" + archiveName;
                            if (corruptLegacyArchives.contains(archiveName)) {
                                versionHealthy = false;
                                continue;
                            }
                            CachedLegacyMeta meta = verifiedLegacyArchives.get(cacheKey);
                            if (meta == null) {
                                long[] observedBytes = new long[] { 0L };
                                ArchiveStore.PayloadObserver byteCounter = new ArchiveStore.PayloadObserver() {
                                    @Override public void bytesRead(long bytes) {
                                        observedBytes[0] = saturatingAdd(observedBytes[0], bytes);
                                    }
                                };
                                try {
                                    Path archivePath = resolveSafeArchive(repo, archiveName);
                                    ArchiveStore.ArchiveDescription description = archives.readDescription(
                                        archivePath, effective, byteCounter,
                                        BackgroundIoLimiter.unlimited());
                                    verifiedArchives++;
                                    totalBytesHashed = saturatingAdd(totalBytesHashed, observedBytes[0]);
                                    // Immediately compare manifest against catalog and discard the
                                    // duplicate SnapshotManifest to bound heap usage on large repos.
                                    boolean manifestMatches = description.getSnapshot()
                                        .equals(chainStep.getManifest());
                                    meta = new CachedLegacyMeta(manifestMatches,
                                        new TreeSet<>(description.getIncluded()),
                                        new TreeSet<>(description.getDeleted()));
                                    verifiedLegacyArchives.put(cacheKey, meta);
                                } catch (BackupException failure) {
                                    rethrowIfCancelled(failure);
                                    corruptLegacyArchives.add(archiveName);
                                    versionHealthy = false;
                                    continue;
                                }
                            }
                            if (!meta.manifestMatches) {
                                versionHealthy = false;
                                continue;
                            }
                            try {
                                RestoreChainPlanner.ArchiveInspection inspection =
                                    new RestoreChainPlanner.ArchiveInspection(
                                        chainStep.getManifest(),
                                        new RestoreChainPlanner.ArchiveMetadata(
                                            meta.included, meta.deleted));
                                RestoreChainPlanner.validateArchiveInspection(
                                    chain, chainIndex, chainStep, inspection);
                            } catch (BackupException failure) {
                                rethrowIfCancelled(failure);
                                versionHealthy = false;
                            }
                        }
                    }

                    if (versionHealthy) {
                        healthyVersions++;
                    } else {
                        corruptVersionIds.add(version.getId());
                    }
                    step.advance(1L);
                }
            }
            step.complete();

            return new AuditReport(visible.size(), healthyVersions, corruptVersionIds,
                totalPacksScanned, new ArrayList<>(corruptPacks), verifiedBlobs,
                verifiedArchives, totalBytesHashed, elapsedMillis(startNanos));
        } finally {
            lock.unlock();
        }
    }

    private static boolean matchesCatalogManifest(BackupCatalog catalog, BackupVersion version,
                                                  CasRecipeStore.CasRecipe recipe) {
        if (!catalog.getWorldId().equals(recipe.worldId)
                || !version.getId().equals(recipe.versionId)) {
            return false;
        }
        Map<String, com.rlcmj.worldbackup.core.FileFingerprint> expectedFiles =
            version.getManifest().getFiles();
        if (!recipe.entries.keySet().equals(expectedFiles.keySet())) {
            return false;
        }
        for (Map.Entry<String, com.rlcmj.worldbackup.core.FileFingerprint> item : expectedFiles.entrySet()) {
            CasRecipeStore.RecipeEntry recipeEntry = recipe.entries.get(item.getKey());
            com.rlcmj.worldbackup.core.FileFingerprint expected = item.getValue();
            if (recipeEntry == null || expected == null
                    || recipeEntry.size != expected.getSize()
                    || !expected.getSha256().equals(recipeEntry.sha256)) {
                return false;
            }
        }
        return true;
    }

    private Path resolveSafeArchive(Path repo, String archiveName) throws BackupException {
        try {
            String safeName = PortablePaths.requireSafeBasename(archiveName);
            Path archive = repo.resolve(safeName).toAbsolutePath().normalize();
            if (!archive.getParent().equals(repo)) {
                throw new BackupException("worldbackup.error.path_escape", archiveName);
            }
            BasicFileAttributes attr = Files.readAttributes(archive,
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attr.isRegularFile() || attr.isOther() || attr.isSymbolicLink()
                    || RestoredTreeVerifier.isWindowsReparsePoint(archive, dosReader)
                    || !archive.equals(archive.toRealPath())) {
                throw new BackupException("worldbackup.error.archive_corrupt_named", archiveName);
            }
            return archive;
        } catch (BackupException failure) {
            throw failure;
        } catch (IOException | RuntimeException failure) {
            throw new BackupException("worldbackup.error.archive_missing_named", failure, archiveName);
        }
    }

    private Path requireSafeRepository(Path repository) throws BackupException {
        try {
            Path repo = repository.toAbsolutePath().normalize();
            BasicFileAttributes attr = Files.readAttributes(repo,
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attr.isDirectory() || attr.isOther() || Files.isSymbolicLink(repo)
                    || RestoredTreeVerifier.isWindowsReparsePoint(repo, dosReader)
                    || !repo.equals(repo.toRealPath())) {
                throw new IOException("unsafe repository");
            }
            return repo;
        } catch (IOException | RuntimeException failure) {
            throw new BackupException("worldbackup.error.path_escape", failure);
        }
    }

    private static boolean existsFailClosed(Path path) throws BackupException {
        try {
            Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return true;
        } catch (NoSuchFileException missing) {
            return false;
        } catch (IOException | RuntimeException failure) {
            throw new BackupException("worldbackup.error.path_escape", failure);
        }
    }

    private static void rethrowIfCancelled(BackupException failure) throws BackupException {
        if ("worldbackup.error.cancelled".equals(failure.getTranslationKey())) {
            throw failure;
        }
    }

    private static void checkCancellation(BackupCancellation cancellation) throws BackupException {
        try {
            if (cancellation != null) {
                cancellation.check();
            }
        } catch (InterruptedIOException interrupted) {
            throw new BackupException("worldbackup.error.cancelled", interrupted);
        }
    }

    private static long elapsedMillis(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }

    private static long saturatingAdd(long a, long b) {
        if (b <= 0L) return a;
        if (a > Long.MAX_VALUE - b) return Long.MAX_VALUE;
        return a + b;
    }

    private static final class CachedLegacyMeta {
        final boolean manifestMatches;
        final Set<String> included;
        final Set<String> deleted;

        CachedLegacyMeta(boolean manifestMatches, Set<String> included, Set<String> deleted) {
            this.manifestMatches = manifestMatches;
            this.included = Collections.unmodifiableSet(included);
            this.deleted = Collections.unmodifiableSet(deleted);
        }
    }

    public static final class AuditReport {
        private final int totalVisibleVersions;
        private final int healthyVersions;
        private final List<String> corruptVersionIds;
        private final int totalPacksScanned;
        private final List<String> corruptPacks;
        private final int verifiedBlobs;
        private final int verifiedArchives;
        private final long totalBytesHashed;
        private final long elapsedMillis;

        AuditReport(int totalVisibleVersions, int healthyVersions,
                    List<String> corruptVersionIds, int totalPacksScanned,
                    List<String> corruptPacks, int verifiedBlobs, int verifiedArchives,
                    long totalBytesHashed, long elapsedMillis) {
            this.totalVisibleVersions = totalVisibleVersions;
            this.healthyVersions = healthyVersions;
            this.corruptVersionIds = Collections.unmodifiableList(new ArrayList<>(corruptVersionIds));
            this.totalPacksScanned = totalPacksScanned;
            this.corruptPacks = Collections.unmodifiableList(new ArrayList<>(corruptPacks));
            this.verifiedBlobs = verifiedBlobs;
            this.verifiedArchives = verifiedArchives;
            this.totalBytesHashed = totalBytesHashed;
            this.elapsedMillis = elapsedMillis;
        }

        static AuditReport empty(long elapsedMillis) {
            return new AuditReport(0, 0, Collections.emptyList(), 0, Collections.emptyList(),
                0, 0, 0L, elapsedMillis);
        }

        public int getTotalVisibleVersions() { return totalVisibleVersions; }
        public int getHealthyVersions() { return healthyVersions; }
        public int getCorruptVersions() { return corruptVersionIds.size(); }
        public List<String> getCorruptVersionIds() { return corruptVersionIds; }
        public int getTotalPacksScanned() { return totalPacksScanned; }
        public List<String> getCorruptPacks() { return corruptPacks; }
        public int getVerifiedBlobs() { return verifiedBlobs; }
        public int getVerifiedArchives() { return verifiedArchives; }
        public long getTotalBytesHashed() { return totalBytesHashed; }
        public long getElapsedMillis() { return elapsedMillis; }
        public boolean isHealthy() {
            return corruptVersionIds.isEmpty() && corruptPacks.isEmpty();
        }
    }
}
