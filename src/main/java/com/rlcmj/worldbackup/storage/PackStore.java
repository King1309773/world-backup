package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackgroundIoLimiter;
import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.BackupVersion;
import com.rlcmj.worldbackup.core.CompressionProfile;
import com.rlcmj.worldbackup.core.PortablePaths;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * Pure-Java self-indexed immutable packfile (.wbpk) store for content-addressed backup blobs.
 *
 * <pre>
 * Header (8B):   "WBPK" | formatVer=1 (u16) | flags=0 (u16)
 * Records:       concatenated raw/deflated blob bytes
 * IndexTable:    entryCount (u32) + entryCount * 50B:
 *                sha256[32] | offset(u64) | storedLen(u32) | rawLen(u32) | codec(u8) | kind(u8)
 * Footer (48B):  indexOffset(u64) | indexLen(u32) | indexSha256[32] | "KPBW"
 * </pre>
 */
final class PackStore {
    static final String PACKS_DIR = "packs";
    static final String PACK_EXT = ".wbpk";
    static final String BUILDING_SUFFIX = ".building";
    static final long SOFT_MAX_PACK_BYTES = 64L * 1024L * 1024L;
    static final int MAX_BLOB_BYTES = 16 * 1024 * 1024;
    static final int LARGE_FILE_THRESHOLD = 4 * 1024 * 1024;
    static final int LARGE_FILE_BLOCK_SIZE = 1024 * 1024;

    static final byte CODEC_STORED = 0;
    static final byte CODEC_DEFLATE = 1;

    static final byte KIND_FILE = 0;
    static final byte KIND_CHUNK = 1;
    static final byte KIND_HEADER = 2;
    static final byte KIND_GAP = 3;

    static final int HEADER_BYTES = 8;
    static final int INDEX_ENTRY_BYTES = 50;
    static final int FOOTER_BYTES = 48;
    static final int FORMAT_VERSION = 1;
    static final int DEFAULT_MAX_OPEN_CHANNELS = 32;
    static final int IO_CHUNK_BYTES = 65536;
    private static final int DEFLATE_SCRATCH_BYTES = 16384;
    private static final Logger LOGGER = LogManager.getLogger("World Backup");
    private static final int MAX_INDEX_BYTES = 64 * 1024 * 1024;
    private static final byte[] MAGIC_HEADER = new byte[] { 'W', 'B', 'P', 'K' };
    private static final byte[] MAGIC_FOOTER = new byte[] { 'K', 'P', 'B', 'W' };

    private PackStore() { }

    static Path resolvePacksDir(Path repository, boolean create) throws BackupException {
        return resolvePacksDir(repository, create, RestoredTreeVerifier.DEFAULT_DOS_READER);
    }

    static Path resolvePacksDir(Path repository, boolean create,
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
            Path packs = repo.resolve(PACKS_DIR).normalize();
            if (!packs.getParent().equals(repo)) {
                throw new BackupException("worldbackup.error.path_escape", packs.toString());
            }
            if (!Files.exists(packs, LinkOption.NOFOLLOW_LINKS)) {
                if (!create) {
                    return null;
                }
                Files.createDirectory(packs);
            }
            BasicFileAttributes attr = Files.readAttributes(packs,
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attr.isDirectory() || attr.isOther() || attr.isSymbolicLink()
                    || RestoredTreeVerifier.isWindowsReparsePoint(packs, dosReader)
                    || !packs.equals(packs.toRealPath())) {
                throw new BackupException("worldbackup.error.path_escape", packs.toString());
            }
            return packs;
        } catch (BackupException failure) {
            throw failure;
        } catch (IOException | RuntimeException failure) {
            throw new BackupException("worldbackup.error.path_escape", failure, repository.toString());
        }
    }

    static boolean shouldCompress(String relativePath, byte[] headBytes) {
        if (headBytes != null && headBytes.length >= 2
                && (headBytes[0] & 0xFF) == 0x1F && (headBytes[1] & 0xFF) == 0x8B) {
            return false; // Already GZIP-compressed (level.dat, playerdata/*.dat, data/*.dat)
        }
        if (relativePath == null) {
            return true;
        }
        String lower = relativePath.toLowerCase(Locale.ROOT);
        return !(lower.endsWith(".zip") || lower.endsWith(".gz") || lower.endsWith(".jar")
            || lower.endsWith(".png") || lower.endsWith(".ogg") || lower.endsWith(".jpg")
            || lower.endsWith(".jpeg") || lower.endsWith(".mca"));
    }

    static PackIndex openIndex(Path repository, BackupCancellation cancellation)
            throws BackupException {
        Path packsDir = resolvePacksDir(repository, false);
        if (packsDir == null) {
            return PackIndex.empty();
        }
        Map<String, PackLocation> locations = new HashMap<>();
        Map<String, List<PackLocation>> alternates = null;
        Map<String, PackSummary> summaries = new LinkedHashMap<>();
        Set<String> corruptPacks = new HashSet<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(packsDir)) {
            List<Path> candidates = new ArrayList<>();
            for (Path entry : stream) {
                String name = entry.getFileName().toString();
                if (name.endsWith(PACK_EXT)) {
                    candidates.add(entry);
                }
            }
            Collections.sort(candidates);
            for (Path packPath : candidates) {
                checkCancellation(cancellation);
                String name = packPath.getFileName().toString();
                try {
                    BasicFileAttributes attr = Files.readAttributes(packPath,
                        BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (!attr.isRegularFile() || attr.isOther() || attr.isSymbolicLink()
                            || RestoredTreeVerifier.isWindowsReparsePoint(packPath)) {
                        corruptPacks.add(name);
                        continue;
                    }
                    PackSummary summary = readPackSummary(packPath, name, attr.size(), cancellation);
                    summaries.put(name, summary);
                    for (PackEntry entry : summary.entries) {
                        PackLocation loc = new PackLocation(name, entry.offset, entry.storedLen,
                            entry.rawLen, entry.codec, entry.kind);
                        PackLocation existing = locations.putIfAbsent(entry.sha256, loc);
                        if (existing != null) {
                            if (alternates == null) {
                                alternates = new HashMap<>();
                            }
                            alternates.computeIfAbsent(entry.sha256, ignored -> new ArrayList<>(2))
                                .add(loc);
                        }
                    }
                } catch (InterruptedIOException interrupted) {
                    throw new BackupException("worldbackup.error.cancelled", interrupted);
                } catch (IOException | RuntimeException corrupt) {
                    corruptPacks.add(name);
                }
            }
        } catch (BackupException failure) {
            throw failure;
        } catch (IOException failure) {
            throw new BackupException("worldbackup.error.archive_corrupt", failure);
        }
        return new PackIndex(locations, alternates, summaries, corruptPacks);
    }

    static PackSummary readPackSummary(Path packPath, String packName, long fileSize,
                                       BackupCancellation cancellation) throws IOException {
        if (fileSize < HEADER_BYTES + 4 + FOOTER_BYTES) {
            throw new IOException("Packfile too small: " + packName);
        }
        try (FileChannel channel = FileChannel.open(packPath, StandardOpenOption.READ,
                LinkOption.NOFOLLOW_LINKS)) {
            if (channel.size() != fileSize) {
                throw new IOException("Packfile size changed while reading: " + packName);
            }
            byte[] header = new byte[HEADER_BYTES];
            readFully(channel, 0L, header, cancellation);
            if (!matchesMagic(header, 0, MAGIC_HEADER)) {
                throw new IOException("Invalid packfile header magic: " + packName);
            }
            ByteBuffer hb = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN);
            int version = hb.getShort(4) & 0xFFFF;
            if (version != FORMAT_VERSION) {
                throw new IOException("Unsupported packfile format version: " + version);
            }

            byte[] footer = new byte[FOOTER_BYTES];
            readFully(channel, fileSize - FOOTER_BYTES, footer, cancellation);
            if (!matchesMagic(footer, 44, MAGIC_FOOTER)) {
                throw new IOException("Invalid packfile footer magic: " + packName);
            }
            ByteBuffer fb = ByteBuffer.wrap(footer).order(ByteOrder.BIG_ENDIAN);
            long indexOffset = fb.getLong(0);
            int indexLen = fb.getInt(8);
            byte[] expectedIndexSha = Arrays.copyOfRange(footer, 12, 44);
            if (indexOffset < HEADER_BYTES || indexLen < 4 || indexLen > MAX_INDEX_BYTES
                    || indexOffset + indexLen != fileSize - FOOTER_BYTES) {
                throw new IOException("Invalid packfile index bounds: " + packName);
            }

            byte[] indexBytes = new byte[indexLen];
            readFully(channel, indexOffset, indexBytes, cancellation);
            byte[] actualIndexSha = sha256Bytes(indexBytes, 0, indexBytes.length);
            if (!MessageDigest.isEqual(expectedIndexSha, actualIndexSha)) {
                throw new IOException("Packfile index checksum mismatch: " + packName);
            }

            ByteBuffer ib = ByteBuffer.wrap(indexBytes).order(ByteOrder.BIG_ENDIAN);
            int entryCount = ib.getInt(0);
            if (entryCount < 0 || 4L + (long) entryCount * INDEX_ENTRY_BYTES != indexLen) {
                throw new IOException("Invalid packfile entry count: " + entryCount);
            }
            List<PackEntry> entries = new ArrayList<>(entryCount);
            long totalStoredBytes = 0L;
            int pos = 4;
            for (int i = 0; i < entryCount; i++) {
                byte[] hashBytes = new byte[32];
                System.arraycopy(indexBytes, pos, hashBytes, 0, 32);
                long offset = ib.getLong(pos + 32);
                int storedLen = ib.getInt(pos + 40);
                int rawLen = ib.getInt(pos + 44);
                byte codec = indexBytes[pos + 48];
                byte kind = indexBytes[pos + 49];
                pos += INDEX_ENTRY_BYTES;

                if (offset < HEADER_BYTES || storedLen < 0 || rawLen < 0 || rawLen > MAX_BLOB_BYTES
                        || offset + storedLen > indexOffset
                        || (codec != CODEC_STORED && codec != CODEC_DEFLATE)
                        || (kind < KIND_FILE || kind > KIND_GAP)
                        || (codec == CODEC_STORED && storedLen != rawLen)) {
                    throw new IOException("Corrupt packfile index entry in " + packName);
                }
                entries.add(new PackEntry(ArchiveStore.lowercaseHex(hashBytes), offset,
                    storedLen, rawLen, codec, kind));
                totalStoredBytes += storedLen;
            }
            return new PackSummary(packName, fileSize, totalStoredBytes, entries);
        }
    }

    static PackReadSession openReadSession(Path repository) throws BackupException {
        return openReadSession(repository, DEFAULT_MAX_OPEN_CHANNELS);
    }

    static PackReadSession openReadSession(Path repository, int maxOpenChannels)
            throws BackupException {
        Path packsDir = resolvePacksDir(repository, false);
        return new PackReadSession(packsDir, Math.max(1, maxOpenChannels));
    }

    static byte[] readBlob(Path repository, PackLocation location, String expectedSha256,
                           BackupCancellation cancellation, BackgroundIoLimiter limiter)
            throws BackupException {
        try (PackReadSession session = openReadSession(repository, 1)) {
            return session.readBlob(location, expectedSha256, cancellation, limiter);
        }
    }

    static byte[] readRawStored(Path packPath, long offset, int storedLen,
                                BackupCancellation cancellation, BackgroundIoLimiter limiter)
            throws IOException {
        BasicFileAttributes attr = Files.readAttributes(packPath,
            BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attr.isRegularFile() || attr.isOther() || attr.isSymbolicLink()
                || RestoredTreeVerifier.isWindowsReparsePoint(packPath)) {
            throw new IOException("Packfile is not a regular file: " + packPath);
        }
        if (offset < HEADER_BYTES || storedLen < 0 || storedLen > attr.size()
                || offset > attr.size() - storedLen) {
            throw new IOException("Packfile blob offset out of bounds: " + packPath);
        }
        byte[] data = new byte[storedLen];
        try (FileChannel channel = FileChannel.open(packPath, StandardOpenOption.READ,
                LinkOption.NOFOLLOW_LINKS)) {
            readFullyChunked(channel, offset, data, cancellation, limiter);
        }
        return data;
    }

    static PackWriteSession openWriter(Path repository, PackIndex existingIndex,
                                       CompressionProfile profile, BackupCancellation cancellation,
                                       BackgroundIoLimiter limiter) throws BackupException {
        return openWriter(repository, existingIndex, profile, SOFT_MAX_PACK_BYTES,
            cancellation, limiter);
    }

    static PackWriteSession openWriter(Path repository, PackIndex existingIndex,
                                       CompressionProfile profile, long softMaxPackBytes,
                                       BackupCancellation cancellation, BackgroundIoLimiter limiter)
            throws BackupException {
        Path packsDir = resolvePacksDir(repository, true);
        return new PackWriteSession(packsDir,
            existingIndex == null ? PackIndex.empty() : existingIndex,
            Objects.requireNonNull(profile, "profile"),
            Math.max(1024L, softMaxPackBytes),
            Objects.requireNonNull(cancellation, "cancellation"),
            Objects.requireNonNull(limiter, "limiter"));
    }

    static String sha256Hex(byte[] bytes) {
        return ArchiveStore.lowercaseHex(sha256Bytes(bytes, 0, bytes.length));
    }

    static byte[] sha256Bytes(byte[] bytes, int offset, int length) {
        MessageDigest digest = sha256();
        digest.update(bytes, offset, length);
        return digest.digest();
    }

    static byte[] decodeHex(String hex) {
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(hex.charAt(i * 2), 16);
            int lo = Character.digit(hex.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) {
                throw new IllegalArgumentException("Invalid hex string");
            }
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    static byte[] deflate(byte[] raw, int level) {
        Deflater deflater = new Deflater(level, false);
        try {
            return deflateWith(deflater, raw, new byte[DEFLATE_SCRATCH_BYTES]);
        } finally {
            deflater.end();
        }
    }

    static byte[] deflateWith(Deflater deflater, byte[] raw, byte[] scratch) {
        deflater.reset();
        deflater.setInput(raw);
        deflater.finish();
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(raw.length, 4096));
        while (!deflater.finished()) {
            int count = deflater.deflate(scratch);
            if (count > 0) {
                out.write(scratch, 0, count);
            } else if (deflater.needsInput()) {
                break;
            }
        }
        return out.toByteArray();
    }

    static byte[] inflateBounded(byte[] compressed, int expectedRawLen,
                                 BackupCancellation cancellation) throws IOException {
        Inflater inflater = new Inflater(false);
        try {
            return inflateBoundedWith(inflater, compressed, expectedRawLen, cancellation,
                new byte[1024]);
        } finally {
            inflater.end();
        }
    }

    static byte[] inflateBoundedWith(Inflater inflater, byte[] compressed, int expectedRawLen,
                                     BackupCancellation cancellation, byte[] scratch)
            throws IOException {
        if (expectedRawLen < 0 || expectedRawLen > MAX_BLOB_BYTES) {
            throw new IOException("Raw blob length exceeds limit: " + expectedRawLen);
        }
        inflater.reset();
        try {
            inflater.setInput(compressed);
            byte[] out = new byte[expectedRawLen];
            int total = 0;
            while (!inflater.finished()) {
                checkCancellation(cancellation);
                if (total < expectedRawLen) {
                    int produced = inflater.inflate(out, total, expectedRawLen - total);
                    if (produced == 0 && (inflater.needsInput() || inflater.needsDictionary())) {
                        throw new IOException("Truncated deflated blob");
                    }
                    total += produced;
                } else {
                    int extra = inflater.inflate(scratch, 0, scratch.length);
                    if (extra > 0) {
                        throw new IOException("Deflated blob exceeded declared length");
                    }
                    if (!inflater.finished() && (inflater.needsInput() || inflater.needsDictionary())) {
                        throw new IOException("Malformed deflated blob trailer");
                    }
                }
            }
            if (total != expectedRawLen) {
                throw new IOException("Inflated blob length mismatch: expected=" + expectedRawLen
                    + " actual=" + total);
            }
            return out;
        } catch (DataFormatException failure) {
            throw new IOException("Corrupt deflated blob", failure);
        }
    }

    private static boolean matchesMagic(byte[] data, int offset, byte[] magic) {
        for (int i = 0; i < magic.length; i++) {
            if (data[offset + i] != magic[i]) {
                return false;
            }
        }
        return true;
    }

    private static void readFully(FileChannel channel, long position, byte[] target,
                                  BackupCancellation cancellation) throws IOException {
        readFullyChunked(channel, position, target, cancellation, BackgroundIoLimiter.unlimited());
    }

    private static void readFullyChunked(FileChannel channel, long position, byte[] target,
            BackupCancellation cancellation, BackgroundIoLimiter limiter) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(target);
        long pos = position;
        while (buffer.hasRemaining()) {
            checkCancellation(cancellation);
            int remaining = buffer.remaining();
            int oldLimit = buffer.limit();
            int chunk = Math.min(remaining, IO_CHUNK_BYTES);
            buffer.limit(buffer.position() + chunk);
            int read = channel.read(buffer, pos);
            buffer.limit(oldLimit);
            if (read < 0) {
                throw new IOException("Unexpected EOF in packfile at " + pos);
            }
            if (limiter != null && read > 0) {
                limiter.acquire(read, cancellation);
            }
            pos += read;
        }
    }

    private static void writeFully(FileChannel channel, byte[] data,
                                   BackupCancellation cancellation, BackgroundIoLimiter limiter)
            throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(data);
        while (buffer.hasRemaining()) {
            checkCancellation(cancellation);
            int remaining = buffer.remaining();
            int oldLimit = buffer.limit();
            int chunk = Math.min(remaining, IO_CHUNK_BYTES);
            buffer.limit(buffer.position() + chunk);
            int written = channel.write(buffer);
            buffer.limit(oldLimit);
            if (limiter != null && written > 0) {
                limiter.acquire(written, cancellation);
            }
        }
    }

    private static void moveAtomically(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException unsupported) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 unavailable", unavailable);
        }
    }

    private static void checkCancellation(BackupCancellation cancellation) throws InterruptedIOException {
        if (cancellation != null) {
            cancellation.check();
        }
    }

    static final class PackLocation {
        final String packName;
        final long offset;
        final int storedLen;
        final int rawLen;
        final byte codec;
        final byte kind;

        PackLocation(String packName, long offset, int storedLen, int rawLen,
                     byte codec, byte kind) {
            this.packName = packName;
            this.offset = offset;
            this.storedLen = storedLen;
            this.rawLen = rawLen;
            this.codec = codec;
            this.kind = kind;
        }
    }

    static final class PackEntry {
        final String sha256;
        final long offset;
        final int storedLen;
        final int rawLen;
        final byte codec;
        final byte kind;

        PackEntry(String sha256, long offset, int storedLen, int rawLen,
                  byte codec, byte kind) {
            this.sha256 = sha256;
            this.offset = offset;
            this.storedLen = storedLen;
            this.rawLen = rawLen;
            this.codec = codec;
            this.kind = kind;
        }
    }

    static final class PackSummary {
        final String packName;
        final long fileSize;
        final long totalStoredBytes;
        final List<PackEntry> entries;

        PackSummary(String packName, long fileSize, long totalStoredBytes,
                    List<PackEntry> entries) {
            this.packName = packName;
            this.fileSize = fileSize;
            this.totalStoredBytes = totalStoredBytes;
            this.entries = Collections.unmodifiableList(new ArrayList<>(entries));
        }
    }

    static final class PackIndex {
        private final Map<String, PackLocation> locations;
        private final Map<String, List<PackLocation>> alternates;
        private final Map<String, PackSummary> summaries;
        private final Set<String> corruptPacks;

        PackIndex(Map<String, PackLocation> locations, Map<String, PackSummary> summaries,
                  Set<String> corruptPacks) {
            this(locations, null, summaries, corruptPacks);
        }

        PackIndex(Map<String, PackLocation> locations,
                  Map<String, List<PackLocation>> alternates,
                  Map<String, PackSummary> summaries,
                  Set<String> corruptPacks) {
            this.locations = Collections.unmodifiableMap(new HashMap<>(locations));
            if (alternates == null || alternates.isEmpty()) {
                this.alternates = Collections.emptyMap();
            } else {
                Map<String, List<PackLocation>> copy = new HashMap<>(alternates.size());
                for (Map.Entry<String, List<PackLocation>> entry : alternates.entrySet()) {
                    copy.put(entry.getKey(),
                        Collections.unmodifiableList(new ArrayList<>(entry.getValue())));
                }
                this.alternates = Collections.unmodifiableMap(copy);
            }
            this.summaries = Collections.unmodifiableMap(new LinkedHashMap<>(summaries));
            this.corruptPacks = Collections.unmodifiableSet(new java.util.TreeSet<>(corruptPacks));
        }

        static PackIndex empty() {
            return new PackIndex(Collections.emptyMap(), Collections.emptyMap(),
                Collections.emptyMap(), Collections.emptySet());
        }

        boolean contains(String sha256) {
            return locations.containsKey(sha256);
        }

        PackLocation locate(String sha256) {
            return locations.get(sha256);
        }

        List<PackLocation> locateAll(String sha256) {
            PackLocation primary = locations.get(sha256);
            if (primary == null) {
                return Collections.emptyList();
            }
            List<PackLocation> extra = alternates.get(sha256);
            if (extra == null || extra.isEmpty()) {
                return Collections.singletonList(primary);
            }
            List<PackLocation> all = new ArrayList<>(1 + extra.size());
            all.add(primary);
            all.addAll(extra);
            return Collections.unmodifiableList(all);
        }

        Map<String, PackSummary> getSummaries() {
            return summaries;
        }

        Set<String> getCorruptPacks() {
            return corruptPacks;
        }
    }

    /**
     * Scoped high-throughput pack reader holding an LRU-bounded pool of verified open
     * {@link FileChannel} handles plus a reusable {@link Inflater} and SHA-256
     * {@link MessageDigest}. Eliminates per-blob OS file opens, path canonicalization, and
     * native zlib allocations across CAS restores, exports, compaction, and deep audits.
     */
    static final class PackReadSession implements AutoCloseable {
        private final Path packsDir;
        private final int maxOpenChannels;
        private final LinkedHashMap<String, OpenPack> openPacks;
        private final Inflater inflater = new Inflater(false);
        private final MessageDigest digest = sha256();
        private final byte[] inflateScratch = new byte[1024];
        private Set<String> warnedCorruptPacks;
        private boolean closed;

        PackReadSession(Path packsDir, int maxOpenChannels) {
            this.packsDir = packsDir;
            this.maxOpenChannels = Math.max(1, maxOpenChannels);
            int initialCapacity = this.maxOpenChannels >= 16 ? 16 : this.maxOpenChannels + 1;
            this.openPacks = new LinkedHashMap<String, OpenPack>(initialCapacity, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, OpenPack> eldest) {
                    if (size() > PackReadSession.this.maxOpenChannels) {
                        eldest.getValue().closeQuietly();
                        return true;
                    }
                    return false;
                }
            };
        }

        int getOpenChannelCount() {
            return openPacks.size();
        }

        byte[] readRawStored(String packName, long offset, int storedLen,
                             BackupCancellation cancellation, BackgroundIoLimiter limiter)
                throws IOException {
            if (closed) {
                throw new IOException("PackReadSession is closed");
            }
            if (packsDir == null) {
                throw new IOException("Packs directory does not exist");
            }
            OpenPack pack = getOrOpen(packName);
            if (offset < HEADER_BYTES || storedLen < 0 || storedLen > pack.fileSize
                    || offset > pack.fileSize - storedLen) {
                throw new IOException("Packfile blob offset out of bounds: " + packName);
            }
            byte[] data = new byte[storedLen];
            readFullyChunked(pack.channel, offset, data, cancellation, limiter);
            return data;
        }

        byte[] readBlob(PackLocation location, String expectedSha256,
                        BackupCancellation cancellation, BackgroundIoLimiter limiter)
                throws BackupException {
            Objects.requireNonNull(location, "location");
            if (closed || !BackupVersion.isValidSha256(expectedSha256) || packsDir == null) {
                throw new BackupException("worldbackup.error.archive_corrupt");
            }
            try {
                byte[] stored = readRawStored(location.packName, location.offset,
                    location.storedLen, cancellation, limiter);
                return inflateAndVerifyStored(stored, location.codec, location.rawLen,
                    expectedSha256, cancellation);
            } catch (BackupException failure) {
                throw failure;
            } catch (InterruptedIOException interrupted) {
                throw new BackupException("worldbackup.error.cancelled", interrupted);
            } catch (IOException | RuntimeException failure) {
                throw new BackupException("worldbackup.error.archive_corrupt", failure);
            }
        }

        byte[] readBlobWithFailover(PackIndex index, String expectedSha256,
                                    BackupCancellation cancellation, BackgroundIoLimiter limiter)
                throws BackupException {
            Objects.requireNonNull(index, "index");
            List<PackLocation> candidates = index.locateAll(expectedSha256);
            if (candidates.isEmpty()) {
                throw new BackupException("worldbackup.error.archive_corrupt");
            }
            BackupException lastFailure = null;
            List<String> failedPacks = null;
            for (PackLocation candidate : candidates) {
                try {
                    byte[] verified = readBlob(candidate, expectedSha256, cancellation, limiter);
                    if (failedPacks != null) {
                        warnCorruptFailover(failedPacks, candidate.packName);
                    }
                    return verified;
                } catch (BackupException failure) {
                    if ("worldbackup.error.cancelled".equals(failure.getTranslationKey())) {
                        throw failure;
                    }
                    lastFailure = failure;
                    if (failedPacks == null) {
                        failedPacks = new ArrayList<>(2);
                    }
                    failedPacks.add(candidate.packName);
                }
            }
            throw lastFailure != null ? lastFailure
                : new BackupException("worldbackup.error.archive_corrupt");
        }

        private void warnCorruptFailover(List<String> failedPacks, String healthyPack) {
            if (warnedCorruptPacks == null) {
                warnedCorruptPacks = new HashSet<>();
            }
            for (String corruptPack : failedPacks) {
                if (warnedCorruptPacks.add(corruptPack)) {
                    LOGGER.warn("CAS pack {} failed blob verification; transparently failed over to healthy replica in {}. Run /worldbackup verify to inspect repository integrity.",
                        corruptPack, healthyPack);
                }
            }
        }

        byte[] inflateAndVerifyStored(byte[] stored, byte codec, int rawLen, String expectedSha256,
                                      BackupCancellation cancellation) throws BackupException {
            if (closed || !BackupVersion.isValidSha256(expectedSha256)) {
                throw new BackupException("worldbackup.error.archive_corrupt");
            }
            try {
                byte[] raw = codec == CODEC_STORED
                    ? stored
                    : inflateBoundedWith(inflater, stored, rawLen, cancellation, inflateScratch);
                digest.reset();
                String actualSha = ArchiveStore.lowercaseHex(digest.digest(raw));
                if (!expectedSha256.equals(actualSha)) {
                    throw new BackupException("worldbackup.error.archive_corrupt");
                }
                return raw;
            } catch (InterruptedIOException interrupted) {
                throw new BackupException("worldbackup.error.cancelled", interrupted);
            } catch (IOException | RuntimeException failure) {
                throw new BackupException("worldbackup.error.archive_corrupt", failure);
            }
        }

        private OpenPack getOrOpen(String packName) throws IOException {
            OpenPack cached = openPacks.get(packName);
            if (cached != null) {
                return cached;
            }
            String safeName = PortablePaths.requireSafeBasename(packName);
            Path packPath = packsDir.resolve(safeName).normalize();
            if (!packPath.getParent().equals(packsDir)) {
                throw new IOException("Pack path escaped packs directory: " + packName);
            }
            BasicFileAttributes attr = Files.readAttributes(packPath,
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attr.isRegularFile() || attr.isOther() || attr.isSymbolicLink()
                    || RestoredTreeVerifier.isWindowsReparsePoint(packPath)) {
                throw new IOException("Packfile is not a regular file: " + packPath);
            }
            FileChannel channel = FileChannel.open(packPath, StandardOpenOption.READ,
                LinkOption.NOFOLLOW_LINKS);
            long size;
            try {
                size = channel.size();
            } catch (IOException | RuntimeException failure) {
                try { channel.close(); } catch (IOException ignored) { }
                throw failure;
            }
            OpenPack opened = new OpenPack(channel, size);
            openPacks.put(packName, opened);
            return opened;
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            for (OpenPack pack : openPacks.values()) {
                pack.closeQuietly();
            }
            openPacks.clear();
            inflater.end();
        }

        private static final class OpenPack {
            final FileChannel channel;
            final long fileSize;

            OpenPack(FileChannel channel, long fileSize) {
                this.channel = channel;
                this.fileSize = fileSize;
            }

            void closeQuietly() {
                try {
                    channel.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    static final class PackWriteSession implements AutoCloseable {
        private final Path packsDir;
        private final PackIndex existingIndex;
        private final CompressionProfile profile;
        private final long softMaxPackBytes;
        private final BackupCancellation cancellation;
        private final BackgroundIoLimiter limiter;
        private final Set<String> writtenHashes = new HashSet<>();
        private final List<Path> committedPacks = new ArrayList<>();
        private final Deflater deflater;
        private final byte[] deflateScratch = new byte[DEFLATE_SCRATCH_BYTES];
        private boolean deflaterEnded;

        private Path activeTempPath;
        private String activePackName;
        private FileChannel activeChannel;
        private long activeOffset;
        private List<PackEntry> activeEntries;
        private long totalWrittenBytes;
        private boolean committed;

        private PackWriteSession(Path packsDir, PackIndex existingIndex, CompressionProfile profile,
                                 long softMaxPackBytes, BackupCancellation cancellation,
                                 BackgroundIoLimiter limiter) {
            this.packsDir = packsDir;
            this.existingIndex = existingIndex;
            this.profile = profile;
            this.softMaxPackBytes = softMaxPackBytes;
            this.cancellation = cancellation;
            this.limiter = limiter;
            this.deflater = new Deflater(profile.getLevel(), false);
        }

        boolean contains(String sha256) {
            return existingIndex.contains(sha256) || writtenHashes.contains(sha256);
        }

        long putIfAbsent(String sha256, byte[] rawBytes, byte kind, boolean compressible)
                throws IOException {
            if (!BackupVersion.isValidSha256(sha256)) {
                throw new IOException("Invalid blob SHA-256");
            }
            if (rawBytes.length > MAX_BLOB_BYTES) {
                throw new IOException("Blob exceeds maximum size: " + rawBytes.length);
            }
            if (contains(sha256)) {
                return 0L;
            }
            byte codec = CODEC_STORED;
            byte[] stored = rawBytes;
            if (compressible && rawBytes.length > 32) {
                byte[] deflated = deflateWith(deflater, rawBytes, deflateScratch);
                if (deflated.length < rawBytes.length) {
                    codec = CODEC_DEFLATE;
                    stored = deflated;
                }
            }
            return appendEncoded(sha256, stored, rawBytes.length, codec, kind);
        }

        long putRawEncoded(String sha256, byte[] storedBytes, int rawLen, byte codec, byte kind)
                throws IOException {
            if (contains(sha256)) {
                return 0L;
            }
            return appendEncoded(sha256, storedBytes, rawLen, codec, kind);
        }

        private long appendEncoded(String sha256, byte[] stored, int rawLen, byte codec, byte kind)
                throws IOException {
            checkCancellation(cancellation);
            if (activeChannel != null && activeOffset + stored.length > softMaxPackBytes) {
                sealAndPublishActive();
            }
            if (activeChannel == null) {
                openNextTempPack();
            }
            long entryOffset = activeOffset;
            writeFully(activeChannel, stored, cancellation, limiter);
            activeOffset += stored.length;
            activeEntries.add(new PackEntry(sha256, entryOffset, stored.length, rawLen, codec, kind));
            writtenHashes.add(sha256);
            totalWrittenBytes += stored.length;
            return stored.length;
        }

        long getTotalWrittenBytes() {
            return totalWrittenBytes;
        }

        List<Path> commit() throws IOException {
            checkCancellation(cancellation);
            if (activeChannel != null) {
                sealAndPublishActive();
            }
            committed = true;
            return Collections.unmodifiableList(new ArrayList<>(committedPacks));
        }

        void rollback() {
            closeActiveQuietly();
            if (activeTempPath != null) {
                try { Files.deleteIfExists(activeTempPath); } catch (IOException ignored) { }
                activeTempPath = null;
            }
            if (!committed) {
                for (Path pack : committedPacks) {
                    try { Files.deleteIfExists(pack); } catch (IOException ignored) { }
                }
                committedPacks.clear();
            }
        }

        @Override
        public void close() {
            try {
                if (!committed) {
                    rollback();
                } else {
                    closeActiveQuietly();
                }
            } finally {
                if (!deflaterEnded) {
                    deflaterEnded = true;
                    deflater.end();
                }
            }
        }

        private void openNextTempPack() throws IOException {
            String packId = "pack-" + UUID.randomUUID().toString().replace("-", "");
            activePackName = packId + PACK_EXT;
            activeTempPath = packsDir.resolve("." + activePackName + BUILDING_SUFFIX);
            activeChannel = FileChannel.open(activeTempPath,
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS);
            ByteBuffer hb = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.BIG_ENDIAN);
            hb.put(MAGIC_HEADER);
            hb.putShort((short) FORMAT_VERSION);
            hb.putShort((short) 0);
            hb.flip();
            writeFully(activeChannel, hb.array(), cancellation, limiter);
            activeOffset = HEADER_BYTES;
            activeEntries = new ArrayList<>();
        }

        private void sealAndPublishActive() throws IOException {
            int entryCount = activeEntries.size();
            int indexLen = 4 + entryCount * INDEX_ENTRY_BYTES;
            ByteBuffer indexBuf = ByteBuffer.allocate(indexLen).order(ByteOrder.BIG_ENDIAN);
            indexBuf.putInt(entryCount);
            for (PackEntry entry : activeEntries) {
                indexBuf.put(decodeHex(entry.sha256));
                indexBuf.putLong(entry.offset);
                indexBuf.putInt(entry.storedLen);
                indexBuf.putInt(entry.rawLen);
                indexBuf.put(entry.codec);
                indexBuf.put(entry.kind);
            }
            byte[] indexBytes = indexBuf.array();
            byte[] indexSha = sha256Bytes(indexBytes, 0, indexBytes.length);

            ByteBuffer footerBuf = ByteBuffer.allocate(FOOTER_BYTES).order(ByteOrder.BIG_ENDIAN);
            footerBuf.putLong(activeOffset);
            footerBuf.putInt(indexLen);
            footerBuf.put(indexSha);
            footerBuf.put(MAGIC_FOOTER);

            writeFully(activeChannel, indexBytes, cancellation, limiter);
            writeFully(activeChannel, footerBuf.array(), cancellation, limiter);
            activeChannel.force(true);
            activeChannel.close();
            activeChannel = null;

            long tempSize = Files.size(activeTempPath);
            readPackSummary(activeTempPath, activePackName, tempSize, cancellation);

            Path target = packsDir.resolve(activePackName).normalize();
            if (!target.getParent().equals(packsDir)) {
                throw new IOException("Pack target escaped packs directory");
            }
            moveAtomically(activeTempPath, target);
            activeTempPath = null;
            committedPacks.add(target);
            activeEntries = null;
            activePackName = null;
            activeOffset = 0L;
        }

        private void closeActiveQuietly() {
            if (activeChannel != null) {
                try { activeChannel.close(); } catch (IOException ignored) { }
                activeChannel = null;
            }
        }
    }
}
