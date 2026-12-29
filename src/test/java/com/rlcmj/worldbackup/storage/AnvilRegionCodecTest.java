package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackupCancellation;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;

import static org.junit.Assert.*;

public class AnvilRegionCodecTest {
    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    @Test public void roundTripsMultiChunkRegionByteForByteWithZeroTrimmingAndGaps() throws Exception {
        byte[] chunkA = fakeChunkPayload(1200, 1L);
        byte[] chunkB = fakeChunkPayload(5000, 2L);
        byte[] dirtyChunk = fakeChunkPayload(1000, 3L);
        byte[] dirtyTail = new byte[4096];
        System.arraycopy(dirtyChunk, 0, dirtyTail, 0, dirtyChunk.length);
        dirtyTail[4095] = 0x5A; // non-zero trailing byte must survive verbatim

        byte[] region = new byte[8 * 4096];
        putLocation(region, 0, 2, 1);
        putTimestamp(region, 0, 1111);
        System.arraycopy(chunkA, 0, region, 2 * 4096, chunkA.length);
        // sector 3 is all-zero gap (must be omitted)
        // sector 4 is non-zero gap (must be preserved)
        region[4 * 4096 + 77] = (byte) 0xAB;
        putLocation(region, 17, 5, 2);
        putTimestamp(region, 17, 2222);
        System.arraycopy(chunkB, 0, region, 5 * 4096, chunkB.length);
        putLocation(region, 1023, 7, 1);
        System.arraycopy(dirtyTail, 0, region, 7 * 4096, dirtyTail.length);

        Path source = temp.newFile("r.0.0.mca").toPath();
        Files.write(source, region);

        AnvilRegionCodec.SplitRegion split = AnvilRegionCodec.split(source, new BackupCancellation());
        assertNotNull(split);
        assertEquals(8, split.totalSectors);
        assertEquals(3, split.chunks.size());
        assertEquals(chunkA.length, split.chunks.get(0).storedLength); // zero-trimmed
        assertEquals(chunkB.length, split.chunks.get(1).storedLength); // zero-trimmed
        assertEquals(4096, split.chunks.get(2).storedLength); // non-zero trailing byte kept
        assertEquals(1, split.gaps.size());
        assertEquals(4, split.gaps.get(0).sectorOffset);

        Map<String, byte[]> blobs = new HashMap<>();
        blobs.put(split.headerSha256, split.headerBytes);
        for (AnvilRegionCodec.ChunkSlice c : split.chunks) blobs.put(c.sha256, c.bytes);
        for (AnvilRegionCodec.GapSlice g : split.gaps) blobs.put(g.sha256, g.bytes);

        Path restored = temp.getRoot().toPath().resolve("restored.mca");
        AnvilRegionCodec.reconstruct(split.toRecipe(), blobs::get, restored, new BackupCancellation());
        assertArrayEquals(region, Files.readAllBytes(restored));
    }

    @Test public void relocatingChunksAndChangingTimestampsPreservesChunkHashesAndContentHash()
            throws Exception {
        byte[] chunkA = fakeChunkPayload(1500, 42L);
        byte[] chunkB = fakeChunkPayload(2300, 99L);

        byte[] r1 = new byte[5 * 4096];
        putLocation(r1, 5, 2, 1);
        putTimestamp(r1, 5, 100);
        System.arraycopy(chunkA, 0, r1, 2 * 4096, chunkA.length);
        putLocation(r1, 9, 3, 1);
        putTimestamp(r1, 9, 200);
        System.arraycopy(chunkB, 0, r1, 3 * 4096, chunkB.length);

        byte[] r2 = new byte[6 * 4096];
        putLocation(r2, 5, 4, 1); // moved!
        putTimestamp(r2, 5, 999999);
        System.arraycopy(chunkA, 0, r2, 4 * 4096, chunkA.length);
        putLocation(r2, 9, 2, 1); // swapped!
        putTimestamp(r2, 9, 888888);
        System.arraycopy(chunkB, 0, r2, 2 * 4096, chunkB.length);

        Path p1 = temp.newFile("a.mca").toPath();
        Path p2 = temp.newFile("b.mca").toPath();
        Files.write(p1, r1);
        Files.write(p2, r2);

        AnvilRegionCodec.SplitRegion s1 = AnvilRegionCodec.split(p1, new BackupCancellation());
        AnvilRegionCodec.SplitRegion s2 = AnvilRegionCodec.split(p2, new BackupCancellation());
        assertNotNull(s1);
        assertNotNull(s2);
        assertEquals(s1.chunkContentHash, s2.chunkContentHash);
        assertEquals(s1.chunks.get(0).sha256, s2.chunks.get(0).sha256);
        assertEquals(s1.chunks.get(1).sha256, s2.chunks.get(1).sha256);
        assertNotEquals(s1.headerSha256, s2.headerSha256);
        assertEquals(s1.chunkContentHash,
            AnvilRegionCodec.computeChunkContentHashFromEntries(s1.toRecipe().chunks));
    }

    @Test public void returnsNullForInvalidTruncatedOverlappingAndOutOfBoundsRegions() throws Exception {
        Path tooSmall = temp.newFile("small.mca").toPath();
        Files.write(tooSmall, new byte[4096]);
        assertNull(AnvilRegionCodec.split(tooSmall, new BackupCancellation()));

        Path unaligned = temp.newFile("unaligned.mca").toPath();
        Files.write(unaligned, new byte[8192 + 123]);
        assertNull(AnvilRegionCodec.split(unaligned, new BackupCancellation()));

        byte[] badOffset = new byte[4 * 4096];
        putLocation(badOffset, 0, 1, 1); // overlaps header!
        Path pBadOffset = temp.newFile("bad-offset.mca").toPath();
        Files.write(pBadOffset, badOffset);
        assertNull(AnvilRegionCodec.split(pBadOffset, new BackupCancellation()));

        byte[] oob = new byte[4 * 4096];
        putLocation(oob, 0, 3, 2); // exceeds 4 sectors
        Path pOob = temp.newFile("oob.mca").toPath();
        Files.write(pOob, oob);
        assertNull(AnvilRegionCodec.split(pOob, new BackupCancellation()));

        byte[] overlap = new byte[6 * 4096];
        putLocation(overlap, 0, 2, 2);
        putLocation(overlap, 1, 3, 2); // overlaps sector 3!
        Path pOverlap = temp.newFile("overlap.mca").toPath();
        Files.write(pOverlap, overlap);
        assertNull(AnvilRegionCodec.split(pOverlap, new BackupCancellation()));
        assertNull(AnvilRegionCodec.splitStreaming(pOverlap, new BackupCancellation(),
            AnvilRegionCodec.BlobSink.DISCARD));
        assertNull(AnvilRegionCodec.computeChunkContentHash(pOverlap, new BackupCancellation()));
    }

    @Test public void splitStreamingMatchesSplitRecipeAndContentHashWithoutRetainingPayloads()
            throws Exception {
        byte[] chunkA = fakeChunkPayload(1200, 11L);
        byte[] chunkB = fakeChunkPayload(5000, 22L);
        byte[] region = new byte[7 * 4096];
        putLocation(region, 12, 2, 1);
        putTimestamp(region, 12, 333);
        System.arraycopy(chunkA, 0, region, 2 * 4096, chunkA.length);
        // sector 3 is non-zero gap
        region[3 * 4096 + 15] = (byte) 0x7E;
        putLocation(region, 3, 4, 2);
        putTimestamp(region, 3, 444);
        System.arraycopy(chunkB, 0, region, 4 * 4096, chunkB.length);

        Path source = temp.newFile("stream.mca").toPath();
        Files.write(source, region);

        AnvilRegionCodec.SplitRegion buffered = AnvilRegionCodec.split(source, new BackupCancellation());
        assertNotNull(buffered);

        Map<String, byte[]> streamedBlobs = new HashMap<>();
        AnvilRegionCodec.SplitSummary summary = AnvilRegionCodec.splitStreaming(
            source, new BackupCancellation(), (sha, bytes, kind, compressible) -> {
                assertFalse("Empty hash", sha.isEmpty());
                streamedBlobs.put(sha, bytes.clone());
            });
        assertNotNull(summary);
        assertEquals(buffered.chunkContentHash, summary.chunkContentHash);
        assertEquals(buffered.chunkContentHash,
            AnvilRegionCodec.computeChunkContentHash(source, new BackupCancellation()));
        assertEquals(buffered.headerSha256, summary.recipe.headerSha256);
        assertEquals(buffered.totalSectors, summary.recipe.totalSectors);
        assertEquals(buffered.chunks.size(), summary.recipe.chunks.size());
        assertEquals(buffered.gaps.size(), summary.recipe.gaps.size());
        // Recipe chunks must be sorted by slot just like SplitRegion.toRecipe()
        assertEquals(3, summary.recipe.chunks.get(0).slot);
        assertEquals(12, summary.recipe.chunks.get(1).slot);

        Path restored = temp.getRoot().toPath().resolve("stream-restored.mca");
        AnvilRegionCodec.reconstruct(summary.recipe, streamedBlobs::get, restored,
            new BackupCancellation());
        assertArrayEquals(region, Files.readAllBytes(restored));
    }

    private static byte[] fakeChunkPayload(int bodySize, long seed) throws IOException {
        byte[] body = new byte[bodySize];
        new Random(seed).nextBytes(body);
        ByteArrayOutputStream out = new ByteArrayOutputStream(bodySize + 5);
        int length = bodySize + 1;
        out.write((length >>> 24) & 0xFF);
        out.write((length >>> 16) & 0xFF);
        out.write((length >>> 8) & 0xFF);
        out.write(length & 0xFF);
        out.write(2); // zlib scheme
        out.write(body);
        return out.toByteArray();
    }

    private static void putLocation(byte[] header, int slot, int sectorOffset, int sectorCount) {
        int val = ((sectorOffset & 0xFFFFFF) << 8) | (sectorCount & 0xFF);
        ByteBuffer.wrap(header, slot * 4, 4).order(ByteOrder.BIG_ENDIAN).putInt(val);
    }

    private static void putTimestamp(byte[] header, int slot, int ts) {
        ByteBuffer.wrap(header, 4096 + slot * 4, 4).order(ByteOrder.BIG_ENDIAN).putInt(ts);
    }
}
