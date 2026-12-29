package com.rlcmj.worldbackup.storage;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonSyntaxException;
import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.BackupVersion;
import com.rlcmj.worldbackup.core.PortablePaths;
import com.rlcmj.worldbackup.core.SnapshotManifest;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.DigestInputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Atomic, SHA-256-verified GZIP JSON recipe store for CAS packfile snapshots ({@code snapshots/*.wbsnap.gz}).
 */
final class CasRecipeStore {
    static final String SNAPSHOTS_DIR = "snapshots";
    static final String RECIPE_EXT = ".wbsnap.gz";
    static final int FORMAT_VERSION = 1;
    static final long MAX_RECIPE_BYTES = 64L * 1024L * 1024L;
    private static final int IO_BUFFER_BYTES = 65536;

    static final String TYPE_FILE_BLOB = "FILE_BLOB";
    static final String TYPE_BLOB_LIST = "BLOB_LIST";
    static final String TYPE_MCA_REGION = "MCA_REGION";

    private static final Gson GSON = new GsonBuilder().create();

    private CasRecipeStore() { }

    static Path resolveSnapshotsDir(Path repository, boolean create) throws BackupException {
        return resolveSnapshotsDir(repository, create, RestoredTreeVerifier.DEFAULT_DOS_READER);
    }

    static Path resolveSnapshotsDir(Path repository, boolean create,
                                    RestoredTreeVerifier.DosAttributeReader dosReader)
            throws BackupException {
        try {
            Path repo = repository.toAbsolutePath().normalize();
            BasicFileAttributes repoAttr = Files.readAttributes(repo,
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!repoAttr.isDirectory() || repoAttr.isOther() || repoAttr.isSymbolicLink()
                    || RestoredTreeVerifier.isWindowsReparsePoint(repo, dosReader)) {
                throw new BackupException("worldbackup.error.path_escape", repository.toString());
            }
            Path realRepo = repo.toRealPath();
            if (!repo.equals(realRepo)) {
                throw new BackupException("worldbackup.error.path_escape", repository.toString());
            }
            Path dir = repo.resolve(SNAPSHOTS_DIR).normalize();
            if (!dir.getParent().equals(repo)) {
                throw new BackupException("worldbackup.error.path_escape", dir.toString());
            }
            if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
                if (!create) {
                    return null;
                }
                Files.createDirectory(dir);
            }
            BasicFileAttributes attr = Files.readAttributes(dir,
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attr.isDirectory() || attr.isOther() || attr.isSymbolicLink()
                    || RestoredTreeVerifier.isWindowsReparsePoint(dir, dosReader)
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

    static WrittenRecipe write(Path repository, String archiveName, CasRecipe recipe,
                               BackupCancellation cancellation) throws BackupException {
        Objects.requireNonNull(recipe, "recipe");
        String safeName = PortablePaths.requireSafeBasename(archiveName);
        validateRecipe(recipe);
        Path dir = resolveSnapshotsDir(repository, true);
        Path target = dir.resolve(safeName).normalize();
        if (!target.getParent().equals(dir)) {
            throw new BackupException("worldbackup.error.path_escape", archiveName);
        }
        try {
            MessageDigest digest = sha256();
            long[] writtenBytes = { 0L };
            AtomicFiles.write(target, output -> {
                digest.reset();
                CountingOutputStream counter = new CountingOutputStream(output, writtenBytes);
                try (DigestOutputStream digestOut = new DigestOutputStream(counter, digest);
                     GZIPOutputStream gzip = new GZIPOutputStream(new BufferedOutputStream(digestOut, IO_BUFFER_BYTES));
                     Writer writer = new OutputStreamWriter(gzip, StandardCharsets.UTF_8)) {
                    GSON.toJson(recipe, writer);
                    writer.flush();
                }
            }, publication -> {
                cancellation.publish(publication::run);
            });
            String sha = ArchiveStore.lowercaseHex(digest.digest());
            long size = Files.size(target);
            // Verify written file round-trips cleanly against its recorded SHA-256.
            readVerified(repository, safeName, sha, cancellation);
            return new WrittenRecipe(target, size, sha);
        } catch (BackupException failure) {
            throw failure;
        } catch (InterruptedIOException interrupted) {
            throw new BackupException("worldbackup.error.cancelled", interrupted);
        } catch (IOException | RuntimeException failure) {
            throw new BackupException("worldbackup.error.archive_write", failure);
        }
    }

    static CasRecipe readVerified(Path repository, String archiveName, String expectedSha256,
                                  BackupCancellation cancellation) throws BackupException {
        if (!BackupVersion.isValidSha256(expectedSha256)) {
            throw new BackupException("worldbackup.error.archive_corrupt");
        }
        String safeName = PortablePaths.requireSafeBasename(archiveName);
        Path dir = resolveSnapshotsDir(repository, false);
        if (dir == null) {
            throw new BackupException("worldbackup.error.archive_corrupt");
        }
        Path target = dir.resolve(safeName).normalize();
        if (!target.getParent().equals(dir)) {
            throw new BackupException("worldbackup.error.path_escape", archiveName);
        }
        try {
            cancellation.check();
            BasicFileAttributes attr = Files.readAttributes(target,
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attr.isRegularFile() || attr.isOther() || attr.isSymbolicLink()
                    || RestoredTreeVerifier.isWindowsReparsePoint(target)
                    || !target.equals(target.toRealPath())
                    || attr.size() > MAX_RECIPE_BYTES) {
                throw new BackupException("worldbackup.error.archive_corrupt");
            }
            MessageDigest digest = sha256();
            ByteArrayOutputStream rawJson = new ByteArrayOutputStream();
            try (InputStream fileIn = Files.newInputStream(target, StandardOpenOption.READ,
                    LinkOption.NOFOLLOW_LINKS);
                 DigestInputStream digestIn = new DigestInputStream(
                     new BufferedInputStream(fileIn, IO_BUFFER_BYTES), digest);
                 GZIPInputStream gzip = new GZIPInputStream(digestIn)) {
                byte[] buffer = new byte[IO_BUFFER_BYTES];
                long total = 0L;
                int count;
                while ((count = gzip.read(buffer)) != -1) {
                    cancellation.check();
                    total += count;
                    if (total > MAX_RECIPE_BYTES) {
                        throw new BackupException("worldbackup.error.archive_corrupt");
                    }
                    rawJson.write(buffer, 0, count);
                }
            }
            String actualSha = ArchiveStore.lowercaseHex(digest.digest());
            if (!expectedSha256.equals(actualSha)) {
                throw new BackupException("worldbackup.error.archive_corrupt");
            }
            CasRecipe recipe = GSON.fromJson(
                new String(rawJson.toByteArray(), StandardCharsets.UTF_8), CasRecipe.class);
            validateRecipe(recipe);
            return recipe;
        } catch (BackupException failure) {
            throw failure;
        } catch (InterruptedIOException interrupted) {
            throw new BackupException("worldbackup.error.cancelled", interrupted);
        } catch (IOException | RuntimeException | OutOfMemoryError failure) {
            throw new BackupException("worldbackup.error.archive_corrupt",
                failure instanceof OutOfMemoryError ? null : failure);
        }
    }

    static Set<String> collectReferencedBlobs(CasRecipe recipe) {
        Set<String> blobs = new LinkedHashSet<>();
        for (RecipeEntry entry : recipe.entries.values()) {
            if (TYPE_FILE_BLOB.equals(entry.type)) {
                blobs.add(entry.sha256);
            } else if (TYPE_BLOB_LIST.equals(entry.type)) {
                for (BlockRef block : entry.blocks) {
                    blobs.add(block.sha256);
                }
            } else if (TYPE_MCA_REGION.equals(entry.type)) {
                blobs.add(entry.region.headerSha256);
                for (AnvilRegionCodec.ChunkEntry chunk : entry.region.chunks) {
                    blobs.add(chunk.sha256);
                }
                for (AnvilRegionCodec.GapEntry gap : entry.region.gaps) {
                    blobs.add(gap.sha256);
                }
            }
        }
        return blobs;
    }

    static void validateRecipe(CasRecipe recipe) throws BackupException {
        if (recipe == null || recipe.formatVersion != FORMAT_VERSION
                || recipe.worldId == null || recipe.worldId.trim().isEmpty()
                || recipe.versionId == null || recipe.versionId.trim().isEmpty()
                || recipe.entries == null) {
            throw new BackupException("worldbackup.error.archive_corrupt");
        }
        try {
            for (Map.Entry<String, RecipeEntry> pair : recipe.entries.entrySet()) {
                String path = pair.getKey();
                RecipeEntry entry = pair.getValue();
                if (path == null || !path.equals(SnapshotManifest.normalizePath(path))
                        || entry == null || entry.size < 0L
                        || !BackupVersion.isValidSha256(entry.sha256)) {
                    throw new BackupException("worldbackup.error.archive_corrupt");
                }
                if (entry.semanticDigest != null
                        && !BackupVersion.isValidSha256(entry.semanticDigest)) {
                    throw new BackupException("worldbackup.error.archive_corrupt");
                }
                if (TYPE_FILE_BLOB.equals(entry.type)) {
                    if (entry.size > PackStore.MAX_BLOB_BYTES) {
                        throw new BackupException("worldbackup.error.archive_corrupt");
                    }
                } else if (TYPE_BLOB_LIST.equals(entry.type)) {
                    if (entry.blocks == null || entry.blocks.isEmpty()) {
                        throw new BackupException("worldbackup.error.archive_corrupt");
                    }
                    long sum = 0L;
                    for (BlockRef block : entry.blocks) {
                        if (block == null || block.size < 0 || block.size > PackStore.MAX_BLOB_BYTES
                                || !BackupVersion.isValidSha256(block.sha256)) {
                            throw new BackupException("worldbackup.error.archive_corrupt");
                        }
                        sum += block.size;
                    }
                    if (sum != entry.size) {
                        throw new BackupException("worldbackup.error.archive_corrupt");
                    }
                } else if (TYPE_MCA_REGION.equals(entry.type)) {
                    if (entry.region == null) {
                        throw new BackupException("worldbackup.error.archive_corrupt");
                    }
                    AnvilRegionCodec.validateRecipe(entry.region);
                    if ((long) entry.region.totalSectors * AnvilRegionCodec.SECTOR_BYTES != entry.size) {
                        throw new BackupException("worldbackup.error.archive_corrupt");
                    }
                } else {
                    throw new BackupException("worldbackup.error.archive_corrupt");
                }
            }
        } catch (IOException | RuntimeException failure) {
            throw new BackupException("worldbackup.error.archive_corrupt", failure);
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 unavailable", unavailable);
        }
    }

    private static final class CountingOutputStream extends OutputStream {
        private final OutputStream delegate;
        private final long[] count;

        CountingOutputStream(OutputStream delegate, long[] count) {
            this.delegate = delegate;
            this.count = count;
        }

        @Override public void write(int b) throws IOException {
            delegate.write(b);
            count[0]++;
        }

        @Override public void write(byte[] b, int off, int len) throws IOException {
            delegate.write(b, off, len);
            count[0] += len;
        }

        @Override public void flush() throws IOException { delegate.flush(); }
        @Override public void close() throws IOException { delegate.close(); }
    }

    static final class WrittenRecipe {
        final Path path;
        final long bytes;
        final String sha256;

        WrittenRecipe(Path path, long bytes, String sha256) {
            this.path = path;
            this.bytes = bytes;
            this.sha256 = sha256;
        }
    }

    static final class BlockRef {
        final int size;
        final String sha256;

        BlockRef(int size, String sha256) {
            this.size = size;
            this.sha256 = sha256;
        }
    }

    static final class RecipeEntry {
        final String type;
        final long size;
        final String sha256;
        final String semanticDigest;
        final List<BlockRef> blocks;
        final AnvilRegionCodec.RegionRecipe region;

        private RecipeEntry(String type, long size, String sha256, String semanticDigest,
                            List<BlockRef> blocks, AnvilRegionCodec.RegionRecipe region) {
            this.type = type;
            this.size = size;
            this.sha256 = sha256;
            this.semanticDigest = semanticDigest;
            this.blocks = blocks;
            this.region = region;
        }

        static RecipeEntry fileBlob(long size, String sha256, String semanticDigest) {
            return new RecipeEntry(TYPE_FILE_BLOB, size, sha256, semanticDigest, null, null);
        }

        static RecipeEntry blobList(long size, String sha256, String semanticDigest,
                                    List<BlockRef> blocks) {
            return new RecipeEntry(TYPE_BLOB_LIST, size, sha256, semanticDigest,
                Collections.unmodifiableList(new ArrayList<>(blocks)), null);
        }

        static RecipeEntry mcaRegion(long size, String sha256, String semanticDigest,
                                     AnvilRegionCodec.RegionRecipe region) {
            return new RecipeEntry(TYPE_MCA_REGION, size, sha256, semanticDigest, null, region);
        }
    }

    static final class CasRecipe {
        final int formatVersion;
        final String worldId;
        final String versionId;
        final Map<String, RecipeEntry> entries;

        CasRecipe(String worldId, String versionId, Map<String, RecipeEntry> entries) {
            this.formatVersion = FORMAT_VERSION;
            this.worldId = worldId;
            this.versionId = versionId;
            this.entries = Collections.unmodifiableMap(new TreeMap<>(entries));
        }
    }
}
