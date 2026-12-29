package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.SnapshotManifest;
import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTTagCompound;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;

import static org.junit.Assert.*;

public class ChangeDetectorTest {
    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    @Test public void ignoresVolatileLevelDatTimersSessionLockLevelDatOldAndIdleStats() throws Exception {
        Path world = temp.newFolder("world").toPath();
        Files.createDirectories(world.resolve("stats"));
        Files.createDirectories(world.resolve("region"));

        writeLevelDat(world.resolve("level.dat"), 1000L, 200L, 6000L, 500, 10.0D);
        Files.write(world.resolve("level.dat_old"), "old-a".getBytes(StandardCharsets.UTF_8));
        Files.write(world.resolve("session.lock"), "lock-1".getBytes(StandardCharsets.UTF_8));
        Files.write(world.resolve("stats/p1.json"),
            "{\"stat.playOneMinute\":100,\"stat.timeSinceDeath\":50,\"stat.walkOneCm\":200}"
                .getBytes(StandardCharsets.UTF_8));
        byte[] chunk = fakeChunk(500, 1L);
        byte[] mca1 = new byte[4 * 4096];
        putLocation(mca1, 0, 2, 1);
        putTimestamp(mca1, 0, 10);
        System.arraycopy(chunk, 0, mca1, 2 * 4096, chunk.length);
        Files.write(world.resolve("region/r.0.0.mca"), mca1);

        SnapshotScanner scanner = new SnapshotScanner();
        SnapshotManifest m1 = scanner.scan(world, null, null, new BackupCancellation());
        String h1 = ChangeDetector.computeSemanticHash(world, m1, null, new BackupCancellation());

        // Mutate ONLY volatile fields, session lock, level.dat_old, idle stats, and chunk offset/timestamp
        writeLevelDat(world.resolve("level.dat"), 9999L, 8888L, 12000L, 10, 10.0D);
        Files.write(world.resolve("level.dat_old"), "old-b-changed".getBytes(StandardCharsets.UTF_8));
        Files.write(world.resolve("session.lock"), "lock-2".getBytes(StandardCharsets.UTF_8));
        Files.write(world.resolve("stats/p1.json"),
            "{\"stat.playOneMinute\":9999,\"stat.timeSinceDeath\":9999,\"stat.walkOneCm\":200}"
                .getBytes(StandardCharsets.UTF_8));
        byte[] mca2 = new byte[4 * 4096];
        putLocation(mca2, 0, 3, 1); // moved sector offset
        putTimestamp(mca2, 0, 99999);
        System.arraycopy(chunk, 0, mca2, 3 * 4096, chunk.length);
        Files.write(world.resolve("region/r.0.0.mca"), mca2);

        SnapshotManifest m2 = scanner.scan(world, null, null, new BackupCancellation());
        String h2 = ChangeDetector.computeSemanticHash(world, m2, null, new BackupCancellation());
        assertEquals("Volatile-only changes must produce identical semantic hash", h1, h2);

        // Mutate Player coordinate -> MUST differ
        writeLevelDat(world.resolve("level.dat"), 9999L, 8888L, 12000L, 10, 11.5D);
        SnapshotManifest m3 = scanner.scan(world, null, null, new BackupCancellation());
        String h3 = ChangeDetector.computeSemanticHash(world, m3, null, new BackupCancellation());
        assertNotEquals("Player position change must change semantic hash", h1, h3);

        // Restore Player coordinate, mutate real stat (stat.walkOneCm) -> MUST differ
        writeLevelDat(world.resolve("level.dat"), 9999L, 8888L, 12000L, 10, 10.0D);
        Files.write(world.resolve("stats/p1.json"),
            "{\"stat.playOneMinute\":9999,\"stat.timeSinceDeath\":9999,\"stat.walkOneCm\":201}"
                .getBytes(StandardCharsets.UTF_8));
        SnapshotManifest m4 = scanner.scan(world, null, null, new BackupCancellation());
        assertNotEquals("Real stat change must change semantic hash", h1,
            ChangeDetector.computeSemanticHash(world, m4, null, new BackupCancellation()));
    }

    @Test public void failsClosedOnCorruptLevelDatAndMalformedStatsJson() throws Exception {
        Path world = temp.newFolder("corrupt-world").toPath();
        Files.createDirectories(world.resolve("stats"));
        Files.write(world.resolve("level.dat"), "not-gzip-nbt-1".getBytes(StandardCharsets.UTF_8));
        Files.write(world.resolve("stats/p1.json"), "{broken-1".getBytes(StandardCharsets.UTF_8));

        SnapshotScanner scanner = new SnapshotScanner();
        SnapshotManifest m1 = scanner.scan(world, null, null, new BackupCancellation());
        String h1 = ChangeDetector.computeSemanticHash(world, m1, null, new BackupCancellation());

        Files.write(world.resolve("level.dat"), "not-gzip-nbt-2".getBytes(StandardCharsets.UTF_8));
        SnapshotManifest m2 = scanner.scan(world, null, null, new BackupCancellation());
        assertNotEquals(h1, ChangeDetector.computeSemanticHash(world, m2, null, new BackupCancellation()));
    }

    @Test public void ignoresIdleStatsWithNestedJsonObjectsLikeExploreAllBiomesAndSupportsInMemoryBytes()
            throws Exception {
        Path world = temp.newFolder("stats-object-world").toPath();
        Files.createDirectories(world.resolve("stats"));
        writeLevelDat(world.resolve("level.dat"), 1000L, 200L, 6000L, 500, 10.0D);

        byte[] stats1 = ("{\"stat.playOneMinute\":100,\"stat.timeSinceDeath\":50,"
            + "\"achievement.exploreAllBiomes\":{\"value\":1,\"progress\":[\"Plains\",\"Forest\"]}}")
            .getBytes(StandardCharsets.UTF_8);
        byte[] stats2 = ("{\"achievement.exploreAllBiomes\":{\"progress\":[\"Plains\",\"Forest\"],\"value\":1},"
            + "\"stat.playOneMinute\":9999,\"stat.timeSinceDeath\":7777}")
            .getBytes(StandardCharsets.UTF_8);
        byte[] stats3 = ("{\"achievement.exploreAllBiomes\":{\"progress\":[\"Plains\",\"Forest\",\"Desert\"],\"value\":1},"
            + "\"stat.playOneMinute\":9999,\"stat.timeSinceDeath\":7777}")
            .getBytes(StandardCharsets.UTF_8);

        Files.write(world.resolve("stats/p1.json"), stats1);
        SnapshotScanner scanner = new SnapshotScanner();
        SnapshotManifest m1 = scanner.scan(world, null, null, new BackupCancellation());
        String h1 = ChangeDetector.computeSemanticHash(world, m1, null, new BackupCancellation());

        Files.write(world.resolve("stats/p1.json"), stats2);
        SnapshotManifest m2 = scanner.scan(world, null, null, new BackupCancellation());
        String h2 = ChangeDetector.computeSemanticHash(world, m2, null, new BackupCancellation());
        assertEquals("Nested JSON stats (exploreAllBiomes) must still ignore volatile idle timers", h1, h2);

        Files.write(world.resolve("stats/p1.json"), stats3);
        SnapshotManifest m3 = scanner.scan(world, null, null, new BackupCancellation());
        String h3 = ChangeDetector.computeSemanticHash(world, m3, null, new BackupCancellation());
        assertNotEquals("Progress change inside nested JSON stat must change semantic hash", h1, h3);

        // In-memory byte digest matches file-based digest for both level.dat and stats/*.json
        byte[] levelBytes = Files.readAllBytes(world.resolve("level.dat"));
        String levelFromFile = ChangeDetector.fileSemanticDigest("level.dat",
            world.resolve("level.dat"), "fallback", null, new BackupCancellation());
        String levelFromBytes = ChangeDetector.fileSemanticDigestFromBytes(
            "level.dat", levelBytes, "fallback");
        assertEquals(levelFromFile, levelFromBytes);

        String statsFromFile = ChangeDetector.fileSemanticDigest("stats/p1.json",
            world.resolve("stats/p1.json"), "fallback", null, new BackupCancellation());
        String statsFromBytes = ChangeDetector.fileSemanticDigestFromBytes(
            "stats/p1.json", stats3, "fallback");
        assertEquals(statsFromFile, statsFromBytes);
    }

    @Test public void streamingStatsParserFailsClosedOnExtremeNestingInvalidUtf8AndTrailingTokens()
            throws Exception {
        // 1) 20,000 levels of nesting MUST fail closed to fallback without StackOverflowError!
        StringBuilder deep = new StringBuilder(40032);
        deep.append("{\"a\":");
        for (int i = 0; i < 20_000; i++) deep.append('[');
        for (int i = 0; i < 20_000; i++) deep.append(']');
        deep.append('}');
        assertEquals("fallback-deep", ChangeDetector.fileSemanticDigestFromBytes(
            "stats/deep.json", deep.toString().getBytes(StandardCharsets.UTF_8), "fallback-deep"));

        // 2) Invalid UTF-8 bytes MUST fail closed (never silently map two distinct byte arrays to U+FFFD)
        byte[] badUtf8A = new byte[] { '{', '"', 'k', '"', ':', '"', (byte) 0xFF, '"', '}' };
        byte[] badUtf8B = new byte[] { '{', '"', 'k', '"', ':', '"', (byte) 0xFE, '"', '}' };
        assertEquals("fb-a", ChangeDetector.fileSemanticDigestFromBytes("stats/bad.json", badUtf8A, "fb-a"));
        assertEquals("fb-b", ChangeDetector.fileSemanticDigestFromBytes("stats/bad.json", badUtf8B, "fb-b"));

        // 3) Strict JSON rejects trailing tokens & lenient comments
        assertEquals("fb-trail", ChangeDetector.fileSemanticDigestFromBytes(
            "stats/trail.json", "{\"a\":1} extra".getBytes(StandardCharsets.UTF_8), "fb-trail"));
        assertEquals("fb-comment", ChangeDetector.fileSemanticDigestFromBytes(
            "stats/comment.json", "{\"a\":1/*c*/}".getBytes(StandardCharsets.UTF_8), "fb-comment"));

        // 4) All JSON value types (null, boolean, string, number, array, object) hash deterministically
        byte[] rich1 = "{\"stat.playOneMinute\":1,\"n\":null,\"b\":true,\"s\":\"hi\",\"arr\":[1,false,null]}"
            .getBytes(StandardCharsets.UTF_8);
        byte[] rich2 = "{\"arr\":[1,false,null],\"b\":true,\"n\":null,\"s\":\"hi\",\"stat.playOneMinute\":999}"
            .getBytes(StandardCharsets.UTF_8);
        String h1 = ChangeDetector.fileSemanticDigestFromBytes("stats/rich.json", rich1, "fb1");
        String h2 = ChangeDetector.fileSemanticDigestFromBytes("stats/rich.json", rich2, "fb2");
        assertNotEquals("fb1", h1);
        assertEquals(h1, h2);
    }

    private static void writeLevelDat(Path target, long lastPlayed, long time, long dayTime,
                                      int rainTime, double playerX) throws IOException {
        NBTTagCompound data = new NBTTagCompound();
        data.setInteger("version", 19133);
        data.setString("LevelName", "Test");
        data.setLong("LastPlayed", lastPlayed);
        data.setLong("Time", time);
        data.setLong("DayTime", dayTime);
        data.setInteger("rainTime", rainTime);
        data.setInteger("thunderTime", rainTime);
        data.setInteger("clearWeatherTime", rainTime);
        NBTTagCompound player = new NBTTagCompound();
        player.setDouble("X", playerX);
        data.setTag("Player", player);
        NBTTagCompound root = new NBTTagCompound();
        root.setTag("Data", data);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        CompressedStreamTools.writeCompressed(root, out);
        Files.write(target, out.toByteArray());
    }

    private static byte[] fakeChunk(int bodySize, long seed) {
        byte[] body = new byte[bodySize];
        new Random(seed).nextBytes(body);
        byte[] out = new byte[bodySize + 5];
        int len = bodySize + 1;
        out[0] = (byte) (len >>> 24);
        out[1] = (byte) (len >>> 16);
        out[2] = (byte) (len >>> 8);
        out[3] = (byte) len;
        out[4] = 2;
        System.arraycopy(body, 0, out, 5, bodySize);
        return out;
    }

    private static void putLocation(byte[] header, int slot, int offset, int count) {
        ByteBuffer.wrap(header, slot * 4, 4).order(ByteOrder.BIG_ENDIAN)
            .putInt(((offset & 0xFFFFFF) << 8) | (count & 0xFF));
    }

    private static void putTimestamp(byte[] header, int slot, int ts) {
        ByteBuffer.wrap(header, 4096 + slot * 4, 4).order(ByteOrder.BIG_ENDIAN).putInt(ts);
    }
}
