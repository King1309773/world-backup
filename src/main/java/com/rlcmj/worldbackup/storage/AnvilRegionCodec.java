package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackupCancellation;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Byte-exact Minecraft 1.12.2 Anvil (.mca) region splitter and reconstructor.
 * Non-standard, truncated, or overlapping region files return {@code null} from {@link #split}
 * so callers transparently fall back to whole-file blob storage.
 */
final class AnvilRegionCodec {
    static final int SECTOR_BYTES = 4096;
    static final int HEADER_BYTES = 8192;
    static final int SLOT_COUNT = 1024;
    static final long MAX_MCA_BYTES = 512L * 1024L * 1024L;
    static final int MAX_GAP_SECTORS_PER_SLICE = 256; // 1 MiB cap per gap blob

    @FunctionalInterface
    interface BlobFetcher {
        byte[] fetch(String sha256) throws IOException;
    }

    @FunctionalInterface
    interface BlobSink {
        BlobSink DISCARD = (sha256, bytes, kind, compressible) -> { };

        void accept(String sha256, byte[] bytes, byte kind, boolean compressible) throws IOException;
    }

    private AnvilRegionCodec() { }

    static boolean isCandidatePath(String relativePath) {
        return relativePath != null && relativePath.toLowerCase(Locale.ROOT).endsWith(".mca");
    }

    /**
     * Splits a valid Anvil .mca file into header, chunk slices (trailing zeros trimmed),
     * and non-zero unallocated gap slices. Returns {@code null} if the file is not a
     * valid, non-overlapping 4 KiB-aligned Anvil region file.
     */
    static SplitRegion split(Path file, BackupCancellation cancellation)
            throws IOException {
        Objects.requireNonNull(file, "file");
        checkCancellation(cancellation);
        long fileSize = Files.size(file);
        if (fileSize < HEADER_BYTES || fileSize > MAX_MCA_BYTES || (fileSize % SECTOR_BYTES) != 0L) {
            return null;
        }
        int totalSectors = (int) (fileSize / SECTOR_BYTES);
        byte[] header = new byte[HEADER_BYTES];
        int[] offsets = new int[SLOT_COUNT];
        int[] counts = new int[SLOT_COUNT];
        BitSet occupied = new BitSet(totalSectors);
        occupied.set(0, 2);

        List<SlotRef> presentSlots = new ArrayList<>();
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ,
                LinkOption.NOFOLLOW_LINKS)) {
            if (channel.size() != fileSize) {
                throw new IOException("Region file size changed while reading: " + file);
            }
            if (!readFully(channel, 0L, header, 0, HEADER_BYTES, cancellation)) {
                return null;
            }
            ByteBuffer locBuf = ByteBuffer.wrap(header, 0, SECTOR_BYTES).order(ByteOrder.BIG_ENDIAN);
            for (int slot = 0; slot < SLOT_COUNT; slot++) {
                int entry = locBuf.getInt(slot * 4);
                if (entry == 0) {
                    continue;
                }
                int sectorOffset = (entry >>> 8) & 0xFFFFFF;
                int sectorCount = entry & 0xFF;
                if (sectorOffset < 2 || sectorCount < 1
                        || (long) sectorOffset + sectorCount > totalSectors) {
                    return null;
                }
                int end = sectorOffset + sectorCount;
                int nextSet = occupied.nextSetBit(sectorOffset);
                if (nextSet >= 0 && nextSet < end) {
                    // Overlapping chunk sectors -> fall back to whole-file blob.
                    return null;
                }
                occupied.set(sectorOffset, end);
                offsets[slot] = sectorOffset;
                counts[slot] = sectorCount;
                presentSlots.add(new SlotRef(slot, sectorOffset, sectorCount));
            }

            presentSlots.sort(Comparator.comparingInt(a -> a.sectorOffset));
            MessageDigest digest = sha256();
            String headerSha = hex(digest, header, 0, HEADER_BYTES);

            List<ChunkSlice> chunks = new ArrayList<>(presentSlots.size());
            for (SlotRef ref : presentSlots) {
                checkCancellation(cancellation);
                int rawLen = ref.sectorCount * SECTOR_BYTES;
                byte[] sectorData = new byte[rawLen];
                if (!readFully(channel, (long) ref.sectorOffset * SECTOR_BYTES,
                        sectorData, 0, rawLen, cancellation)) {
                    throw new IOException("Unexpected EOF reading chunk sector: " + file);
                }
                int storedLen = trimmedChunkLength(sectorData);
                byte[] payload = storedLen == rawLen ? sectorData : copyPrefix(sectorData, storedLen);
                String chunkSha = hex(digest, payload, 0, storedLen);
                chunks.add(new ChunkSlice(ref.slot, ref.sectorOffset, ref.sectorCount,
                    storedLen, chunkSha, payload));
            }
            chunks.sort(Comparator.comparingInt(c -> c.slot));

            List<GapSlice> gaps = readNonZeroGaps(channel, totalSectors, occupied, digest, cancellation);

            if (channel.size() != fileSize) {
                throw new IOException("Region file size changed while splitting: " + file);
            }
            String chunkContentHash = computeChunkContentHash(chunks, digest);
            return new SplitRegion(totalSectors, headerSha, header, chunks, gaps, chunkContentHash);
        }
    }

    /**
     * Streams a valid Anvil .mca file directly to {@code sink} one blob at a time without
     * retaining chunk or gap payloads in heap. Returns {@code null} if the file is not a
     * valid, non-overlapping 4 KiB-aligned Anvil region file.
     */
    static SplitSummary splitStreaming(Path file, BackupCancellation cancellation, BlobSink sink)
            throws IOException {
        return splitStreaming(file, cancellation, sink, true);
    }

    private static SplitSummary splitStreaming(Path file, BackupCancellation cancellation,
            BlobSink sink, boolean includeGaps) throws IOException {
        Objects.requireNonNull(file, "file");
        Objects.requireNonNull(sink, "sink");
        checkCancellation(cancellation);

        Path parent = file.getParent();
        if (parent != null) {
            java.nio.file.attribute.BasicFileAttributes parentAttr = Files.readAttributes(parent,
                java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!parentAttr.isDirectory() || parentAttr.isOther() || parentAttr.isSymbolicLink()
                    || RestoredTreeVerifier.isWindowsReparsePoint(parent)) {
                return null;
            }
        }
        java.nio.file.attribute.BasicFileAttributes beforeAttr = Files.readAttributes(file,
            java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!beforeAttr.isRegularFile() || beforeAttr.isOther() || beforeAttr.isSymbolicLink()
                || RestoredTreeVerifier.isWindowsReparsePoint(file)) {
            return null;
        }

        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ,
                LinkOption.NOFOLLOW_LINKS)) {
            long fileSize = channel.size();
            if (fileSize < HEADER_BYTES || fileSize > MAX_MCA_BYTES || (fileSize % SECTOR_BYTES) != 0L) {
                return null;
            }
            int totalSectors = (int) (fileSize / SECTOR_BYTES);
            byte[] header = new byte[HEADER_BYTES];
            BitSet occupied = new BitSet(totalSectors);
            occupied.set(0, 2);

            List<SlotRef> presentSlots = new ArrayList<>();
            if (!readFully(channel, 0L, header, 0, HEADER_BYTES, cancellation)) {
                return null;
            }
            ByteBuffer locBuf = ByteBuffer.wrap(header, 0, SECTOR_BYTES).order(ByteOrder.BIG_ENDIAN);
            for (int slot = 0; slot < SLOT_COUNT; slot++) {
                int entry = locBuf.getInt(slot * 4);
                if (entry == 0) {
                    continue;
                }
                int sectorOffset = (entry >>> 8) & 0xFFFFFF;
                int sectorCount = entry & 0xFF;
                if (sectorOffset < 2 || sectorCount < 1
                        || (long) sectorOffset + sectorCount > totalSectors) {
                    return null;
                }
                int end = sectorOffset + sectorCount;
                int nextSet = occupied.nextSetBit(sectorOffset);
                if (nextSet >= 0 && nextSet < end) {
                    return null;
                }
                occupied.set(sectorOffset, end);
                presentSlots.add(new SlotRef(slot, sectorOffset, sectorCount));
            }

            presentSlots.sort(Comparator.comparingInt(a -> a.sectorOffset));
            MessageDigest digest = sha256();
            String headerSha = hex(digest, header, 0, HEADER_BYTES);
            sink.accept(headerSha, header, PackStore.KIND_HEADER, true);
            header = null;

            List<ChunkEntry> chunkEntries = new ArrayList<>(presentSlots.size());
            for (SlotRef ref : presentSlots) {
                checkCancellation(cancellation);
                int rawLen = ref.sectorCount * SECTOR_BYTES;
                byte[] sectorData = new byte[rawLen];
                if (!readFully(channel, (long) ref.sectorOffset * SECTOR_BYTES,
                        sectorData, 0, rawLen, cancellation)) {
                    throw new IOException("Unexpected EOF reading chunk sector: " + file);
                }
                int storedLen = trimmedChunkLength(sectorData);
                byte[] payload = storedLen == rawLen ? sectorData : copyPrefix(sectorData, storedLen);
                String chunkSha = hex(digest, payload, 0, storedLen);
                sink.accept(chunkSha, payload, PackStore.KIND_CHUNK, false);
                chunkEntries.add(new ChunkEntry(ref.slot, ref.sectorOffset, ref.sectorCount,
                    storedLen, chunkSha));
            }
            chunkEntries.sort(Comparator.comparingInt(c -> c.slot));

            List<GapEntry> gapEntries = includeGaps
                ? streamNonZeroGaps(channel, totalSectors, occupied, digest, cancellation, sink)
                : Collections.emptyList();

            if (channel.size() != fileSize) {
                throw new IOException("Region file size changed while splitting: " + file);
            }
            java.nio.file.attribute.BasicFileAttributes afterAttr = Files.readAttributes(file,
                java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!afterAttr.isRegularFile() || afterAttr.isOther() || afterAttr.isSymbolicLink()
                    || RestoredTreeVerifier.isWindowsReparsePoint(file)
                    || afterAttr.size() != fileSize
                    || !afterAttr.lastModifiedTime().equals(beforeAttr.lastModifiedTime())
                    || (beforeAttr.fileKey() != null && afterAttr.fileKey() != null
                        && !beforeAttr.fileKey().equals(afterAttr.fileKey()))) {
                throw new IOException("Region file changed while splitting: " + file);
            }
            String chunkContentHash = computeChunkContentHashFromEntries(chunkEntries);
            RegionRecipe recipe = new RegionRecipe(totalSectors, headerSha, chunkEntries, gapEntries);
            return new SplitSummary(totalSectors, headerSha, recipe, chunkContentHash);
        }
    }

    static String computeChunkContentHash(Path file, BackupCancellation cancellation)
            throws IOException {
        SplitSummary summary = splitStreaming(file, cancellation, BlobSink.DISCARD, false);
        return summary == null ? null : summary.chunkContentHash;
    }

    static byte[] reconstructBytes(RegionRecipe recipe, BlobFetcher fetcher,
                                   BackupCancellation cancellation) throws IOException {
        Objects.requireNonNull(recipe, "recipe");
        Objects.requireNonNull(fetcher, "fetcher");
        validateRecipe(recipe);
        checkCancellation(cancellation);

        long expectedSize = (long) recipe.totalSectors * SECTOR_BYTES;
        if (expectedSize > Integer.MAX_VALUE - 8) {
            throw new IOException("Region exceeds in-memory byte array limit: " + expectedSize);
        }
        byte[] region = new byte[(int) expectedSize];
        byte[] header = fetcher.fetch(recipe.headerSha256);
        if (header.length != HEADER_BYTES) {
            throw new IOException("Corrupt region header blob length: " + header.length);
        }
        System.arraycopy(header, 0, region, 0, HEADER_BYTES);

        for (ChunkEntry chunk : recipe.chunks) {
            checkCancellation(cancellation);
            byte[] bytes = fetcher.fetch(chunk.sha256);
            if (bytes.length != chunk.storedLength) {
                throw new IOException("Corrupt chunk blob length for slot " + chunk.slot);
            }
            System.arraycopy(bytes, 0, region, chunk.sectorOffset * SECTOR_BYTES, bytes.length);
        }
        for (GapEntry gap : recipe.gaps) {
            checkCancellation(cancellation);
            byte[] bytes = fetcher.fetch(gap.sha256);
            int expectedGapBytes = gap.sectorCount * SECTOR_BYTES;
            if (bytes.length != expectedGapBytes) {
                throw new IOException("Corrupt gap blob length at sector " + gap.sectorOffset);
            }
            System.arraycopy(bytes, 0, region, gap.sectorOffset * SECTOR_BYTES, bytes.length);
        }
        return region;
    }

    static void reconstruct(RegionRecipe recipe, BlobFetcher fetcher, Path targetFile,
                            BackupCancellation cancellation) throws IOException {
        Objects.requireNonNull(recipe, "recipe");
        Objects.requireNonNull(fetcher, "fetcher");
        Objects.requireNonNull(targetFile, "targetFile");
        validateRecipe(recipe);
        checkCancellation(cancellation);

        long expectedSize = (long) recipe.totalSectors * SECTOR_BYTES;
        byte[] header = fetcher.fetch(recipe.headerSha256);
        if (header.length != HEADER_BYTES) {
            throw new IOException("Corrupt region header blob length: " + header.length);
        }

        try (FileChannel channel = FileChannel.open(targetFile,
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS)) {
            writeFully(channel, 0L, header, 0, HEADER_BYTES, cancellation);
            // Pre-size exact length with zeros so omitted gap sectors and trailing chunk padding are 0x00.
            if (expectedSize > HEADER_BYTES) {
                channel.write(ByteBuffer.wrap(new byte[] { 0 }), expectedSize - 1L);
            }
            for (ChunkEntry chunk : recipe.chunks) {
                checkCancellation(cancellation);
                byte[] bytes = fetcher.fetch(chunk.sha256);
                if (bytes.length != chunk.storedLength) {
                    throw new IOException("Corrupt chunk blob length for slot " + chunk.slot);
                }
                writeFully(channel, (long) chunk.sectorOffset * SECTOR_BYTES,
                    bytes, 0, bytes.length, cancellation);
            }
            for (GapEntry gap : recipe.gaps) {
                checkCancellation(cancellation);
                byte[] bytes = fetcher.fetch(gap.sha256);
                int expectedGapBytes = gap.sectorCount * SECTOR_BYTES;
                if (bytes.length != expectedGapBytes) {
                    throw new IOException("Corrupt gap blob length at sector " + gap.sectorOffset);
                }
                writeFully(channel, (long) gap.sectorOffset * SECTOR_BYTES,
                    bytes, 0, bytes.length, cancellation);
            }
            if (channel.size() != expectedSize) {
                channel.truncate(expectedSize);
            }
        }
    }

    static void validateRecipe(RegionRecipe recipe) throws IOException {
        if (recipe.totalSectors < 2
                || (long) recipe.totalSectors * SECTOR_BYTES > MAX_MCA_BYTES
                || recipe.headerSha256 == null || recipe.headerSha256.length() != 64) {
            throw new IOException("Invalid region recipe bounds");
        }
        BitSet occupied = new BitSet(recipe.totalSectors);
        occupied.set(0, 2);
        if (recipe.chunks == null || recipe.gaps == null) {
            throw new IOException("Missing region recipe lists");
        }
        for (ChunkEntry chunk : recipe.chunks) {
            if (chunk == null || chunk.slot < 0 || chunk.slot >= SLOT_COUNT
                    || chunk.sectorOffset < 2 || chunk.sectorCount < 1
                    || (long) chunk.sectorOffset + chunk.sectorCount > recipe.totalSectors
                    || chunk.storedLength < 0
                    || chunk.storedLength > chunk.sectorCount * SECTOR_BYTES
                    || chunk.sha256 == null || chunk.sha256.length() != 64) {
                throw new IOException("Invalid chunk entry in region recipe");
            }
            int end = chunk.sectorOffset + chunk.sectorCount;
            int nextSet = occupied.nextSetBit(chunk.sectorOffset);
            if (nextSet >= 0 && nextSet < end) {
                throw new IOException("Overlapping chunk sector range in region recipe");
            }
            occupied.set(chunk.sectorOffset, end);
        }
        for (GapEntry gap : recipe.gaps) {
            if (gap == null || gap.sectorOffset < 2 || gap.sectorCount < 1
                    || gap.sectorCount > MAX_GAP_SECTORS_PER_SLICE
                    || (long) gap.sectorOffset + gap.sectorCount > recipe.totalSectors
                    || gap.sha256 == null || gap.sha256.length() != 64) {
                throw new IOException("Invalid gap entry in region recipe");
            }
            int end = gap.sectorOffset + gap.sectorCount;
            int nextSet = occupied.nextSetBit(gap.sectorOffset);
            if (nextSet >= 0 && nextSet < end) {
                throw new IOException("Overlapping gap sector range in region recipe");
            }
            occupied.set(gap.sectorOffset, end);
        }
    }

    static String computeChunkContentHashFromEntries(List<ChunkEntry> chunks) {
        List<ChunkEntry> sorted = new ArrayList<>(chunks);
        sorted.sort(Comparator.comparingInt(c -> c.slot));
        MessageDigest digest = sha256();
        digest.update("mca-chunks-v1\n".getBytes(StandardCharsets.UTF_8));
        for (ChunkEntry chunk : sorted) {
            String line = chunk.slot + ":" + chunk.storedLength + ":" + chunk.sha256 + "\n";
            digest.update(line.getBytes(StandardCharsets.UTF_8));
        }
        return ArchiveStore.lowercaseHex(digest.digest());
    }

    private static String computeChunkContentHash(List<ChunkSlice> chunks, MessageDigest digest) {
        digest.reset();
        digest.update("mca-chunks-v1\n".getBytes(StandardCharsets.UTF_8));
        for (ChunkSlice chunk : chunks) {
            String line = chunk.slot + ":" + chunk.storedLength + ":" + chunk.sha256 + "\n";
            digest.update(line.getBytes(StandardCharsets.UTF_8));
        }
        return ArchiveStore.lowercaseHex(digest.digest());
    }

    private static int trimmedChunkLength(byte[] sectorData) {
        int rawLen = sectorData.length;
        if (rawLen < 5) {
            return rawLen;
        }
        int payloadLen = ((sectorData[0] & 0xFF) << 24)
            | ((sectorData[1] & 0xFF) << 16)
            | ((sectorData[2] & 0xFF) << 8)
            | (sectorData[3] & 0xFF);
        int end = 4 + payloadLen;
        if (payloadLen <= 0 || end > rawLen) {
            return rawLen;
        }
        for (int i = end; i < rawLen; i++) {
            if (sectorData[i] != 0) {
                return rawLen;
            }
        }
        return end;
    }

    private static List<GapSlice> readNonZeroGaps(FileChannel channel, int totalSectors,
            BitSet occupied, MessageDigest digest, BackupCancellation cancellation)
            throws IOException {
        List<GapSlice> gaps = new ArrayList<>();
        byte[] sector = new byte[SECTOR_BYTES];
        int runStart = -1;
        List<byte[]> runBuffers = new ArrayList<>();
        for (int s = 2; s < totalSectors; s++) {
            checkCancellation(cancellation);
            if (occupied.get(s)) {
                if (runStart >= 0) {
                    gaps.add(flushGapRun(runStart, runBuffers, digest));
                    runStart = -1;
                }
                continue;
            }
            if (!readFully(channel, (long) s * SECTOR_BYTES, sector, 0, SECTOR_BYTES, cancellation)) {
                throw new IOException("Unexpected EOF reading gap sector " + s);
            }
            if (isAllZero(sector)) {
                if (runStart >= 0) {
                    gaps.add(flushGapRun(runStart, runBuffers, digest));
                    runStart = -1;
                }
                continue;
            }
            if (runStart < 0) {
                runStart = s;
            }
            runBuffers.add(sector.clone());
            if (runBuffers.size() >= MAX_GAP_SECTORS_PER_SLICE) {
                gaps.add(flushGapRun(runStart, runBuffers, digest));
                runStart = -1;
            }
        }
        if (runStart >= 0) {
            gaps.add(flushGapRun(runStart, runBuffers, digest));
        }
        return gaps;
    }

    private static GapSlice flushGapRun(int startSector, List<byte[]> sectors, MessageDigest digest) {
        int count = sectors.size();
        byte[] combined = new byte[count * SECTOR_BYTES];
        for (int i = 0; i < count; i++) {
            System.arraycopy(sectors.get(i), 0, combined, i * SECTOR_BYTES, SECTOR_BYTES);
        }
        sectors.clear();
        String sha = hex(digest, combined, 0, combined.length);
        return new GapSlice(startSector, count, sha, combined);
    }

    private static List<GapEntry> streamNonZeroGaps(FileChannel channel, int totalSectors,
            BitSet occupied, MessageDigest digest, BackupCancellation cancellation, BlobSink sink)
            throws IOException {
        List<GapEntry> gaps = new ArrayList<>();
        byte[] sector = new byte[SECTOR_BYTES];
        int runStart = -1;
        List<byte[]> runBuffers = new ArrayList<>();
        for (int s = 2; s < totalSectors; s++) {
            checkCancellation(cancellation);
            if (occupied.get(s)) {
                if (runStart >= 0) {
                    gaps.add(flushGapRunStreaming(runStart, runBuffers, digest, sink));
                    runStart = -1;
                }
                continue;
            }
            if (!readFully(channel, (long) s * SECTOR_BYTES, sector, 0, SECTOR_BYTES, cancellation)) {
                throw new IOException("Unexpected EOF reading gap sector " + s);
            }
            if (isAllZero(sector)) {
                if (runStart >= 0) {
                    gaps.add(flushGapRunStreaming(runStart, runBuffers, digest, sink));
                    runStart = -1;
                }
                continue;
            }
            if (runStart < 0) {
                runStart = s;
            }
            runBuffers.add(sector.clone());
            if (runBuffers.size() >= MAX_GAP_SECTORS_PER_SLICE) {
                gaps.add(flushGapRunStreaming(runStart, runBuffers, digest, sink));
                runStart = -1;
            }
        }
        if (runStart >= 0) {
            gaps.add(flushGapRunStreaming(runStart, runBuffers, digest, sink));
        }
        return gaps;
    }

    private static GapEntry flushGapRunStreaming(int startSector, List<byte[]> sectors,
            MessageDigest digest, BlobSink sink) throws IOException {
        int count = sectors.size();
        byte[] combined = new byte[count * SECTOR_BYTES];
        for (int i = 0; i < count; i++) {
            System.arraycopy(sectors.get(i), 0, combined, i * SECTOR_BYTES, SECTOR_BYTES);
        }
        sectors.clear();
        String sha = hex(digest, combined, 0, combined.length);
        sink.accept(sha, combined, PackStore.KIND_GAP, true);
        return new GapEntry(startSector, count, sha);
    }

    private static boolean isAllZero(byte[] data) {
        for (byte b : data) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }

    private static byte[] copyPrefix(byte[] source, int length) {
        byte[] out = new byte[length];
        System.arraycopy(source, 0, out, 0, length);
        return out;
    }

    private static boolean readFully(FileChannel channel, long position, byte[] target,
            int offset, int length, BackupCancellation cancellation) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(target, offset, length);
        long pos = position;
        while (buffer.hasRemaining()) {
            checkCancellation(cancellation);
            int read = channel.read(buffer, pos);
            if (read < 0) {
                return false;
            }
            pos += read;
        }
        return true;
    }

    private static void writeFully(FileChannel channel, long position, byte[] source,
            int offset, int length, BackupCancellation cancellation) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(source, offset, length);
        long pos = position;
        while (buffer.hasRemaining()) {
            checkCancellation(cancellation);
            int written = channel.write(buffer, pos);
            pos += written;
        }
    }

    private static String hex(MessageDigest digest, byte[] data, int offset, int length) {
        digest.reset();
        digest.update(data, offset, length);
        return ArchiveStore.lowercaseHex(digest.digest());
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

    private static final class SlotRef {
        final int slot;
        final int sectorOffset;
        final int sectorCount;

        SlotRef(int slot, int sectorOffset, int sectorCount) {
            this.slot = slot;
            this.sectorOffset = sectorOffset;
            this.sectorCount = sectorCount;
        }
    }

    static final class ChunkSlice {
        final int slot;
        final int sectorOffset;
        final int sectorCount;
        final int storedLength;
        final String sha256;
        final byte[] bytes;

        ChunkSlice(int slot, int sectorOffset, int sectorCount, int storedLength,
                   String sha256, byte[] bytes) {
            this.slot = slot;
            this.sectorOffset = sectorOffset;
            this.sectorCount = sectorCount;
            this.storedLength = storedLength;
            this.sha256 = sha256;
            this.bytes = bytes;
        }

        ChunkEntry toEntry() {
            return new ChunkEntry(slot, sectorOffset, sectorCount, storedLength, sha256);
        }
    }

    static final class GapSlice {
        final int sectorOffset;
        final int sectorCount;
        final String sha256;
        final byte[] bytes;

        GapSlice(int sectorOffset, int sectorCount, String sha256, byte[] bytes) {
            this.sectorOffset = sectorOffset;
            this.sectorCount = sectorCount;
            this.sha256 = sha256;
            this.bytes = bytes;
        }

        GapEntry toEntry() {
            return new GapEntry(sectorOffset, sectorCount, sha256);
        }
    }

    static final class SplitRegion {
        final int totalSectors;
        final String headerSha256;
        final byte[] headerBytes;
        final List<ChunkSlice> chunks;
        final List<GapSlice> gaps;
        final String chunkContentHash;

        SplitRegion(int totalSectors, String headerSha256, byte[] headerBytes,
                    List<ChunkSlice> chunks, List<GapSlice> gaps, String chunkContentHash) {
            this.totalSectors = totalSectors;
            this.headerSha256 = headerSha256;
            this.headerBytes = headerBytes;
            this.chunks = Collections.unmodifiableList(new ArrayList<>(chunks));
            this.gaps = Collections.unmodifiableList(new ArrayList<>(gaps));
            this.chunkContentHash = chunkContentHash;
        }

        RegionRecipe toRecipe() {
            List<ChunkEntry> chunkEntries = new ArrayList<>(chunks.size());
            for (ChunkSlice chunk : chunks) {
                chunkEntries.add(chunk.toEntry());
            }
            List<GapEntry> gapEntries = new ArrayList<>(gaps.size());
            for (GapSlice gap : gaps) {
                gapEntries.add(gap.toEntry());
            }
            return new RegionRecipe(totalSectors, headerSha256, chunkEntries, gapEntries);
        }
    }

    static final class ChunkEntry {
        final int slot;
        final int sectorOffset;
        final int sectorCount;
        final int storedLength;
        final String sha256;

        ChunkEntry(int slot, int sectorOffset, int sectorCount, int storedLength, String sha256) {
            this.slot = slot;
            this.sectorOffset = sectorOffset;
            this.sectorCount = sectorCount;
            this.storedLength = storedLength;
            this.sha256 = sha256;
        }
    }

    static final class GapEntry {
        final int sectorOffset;
        final int sectorCount;
        final String sha256;

        GapEntry(int sectorOffset, int sectorCount, String sha256) {
            this.sectorOffset = sectorOffset;
            this.sectorCount = sectorCount;
            this.sha256 = sha256;
        }
    }

    static final class SplitSummary {
        final int totalSectors;
        final String headerSha256;
        final RegionRecipe recipe;
        final String chunkContentHash;

        SplitSummary(int totalSectors, String headerSha256, RegionRecipe recipe,
                     String chunkContentHash) {
            this.totalSectors = totalSectors;
            this.headerSha256 = headerSha256;
            this.recipe = recipe;
            this.chunkContentHash = chunkContentHash;
        }
    }

    static final class RegionRecipe {
        final int totalSectors;
        final String headerSha256;
        final List<ChunkEntry> chunks;
        final List<GapEntry> gaps;

        RegionRecipe(int totalSectors, String headerSha256,
                     List<ChunkEntry> chunks, List<GapEntry> gaps) {
            this.totalSectors = totalSectors;
            this.headerSha256 = headerSha256;
            this.chunks = chunks == null ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(chunks));
            this.gaps = gaps == null ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(gaps));
        }
    }
}
