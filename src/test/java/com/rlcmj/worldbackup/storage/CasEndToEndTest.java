package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackgroundIoLimiter;
import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupCatalog;
import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.BackupMode;
import com.rlcmj.worldbackup.core.BackupResult;
import com.rlcmj.worldbackup.core.BackupTrigger;
import com.rlcmj.worldbackup.core.BackupVersion;
import com.rlcmj.worldbackup.core.CompressionProfile;
import com.rlcmj.worldbackup.progress.ProgressSink;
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
import java.util.stream.Stream;

import static org.junit.Assert.*;

public class CasEndToEndTest {
    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    @Test public void tenMcaBackupsDeduplicateChunksDramaticallyAndSkipUnchangedAutoBackups() throws Exception {
        Path gameDir = temp.newFolder("game").toPath();
        Path saves = Files.createDirectories(gameDir.resolve("saves"));
        Path world = Files.createDirectories(saves.resolve("MyWorld"));
        Files.createDirectories(world.resolve("region"));
        Files.createDirectories(world.resolve("stats"));
        Path repo = gameDir.resolve("backups").resolve("MyWorld");

        writeLevelDat(world.resolve("level.dat"), "MyWorld", 100L, 1.0D);
        Files.write(world.resolve("stats/p1.json"),
            "{\"stat.playOneMinute\":10,\"stat.walkOneCm\":50}".getBytes(StandardCharsets.UTF_8));
        // 4 region files with 64 random 8 KiB-ish chunks each (~2 MiB total logical world)
        for (int r = 0; r < 4; r++) {
            Files.write(world.resolve("region/r." + r + ".0.mca"), buildRegion(64, 1000L + r));
        }
        long logicalBytes = dirSize(world);

        BackupRepository backups = new BackupRepository();
        long t = 1_700_000_000_000L;
        BackupResult first = backups.createBackup(world, repo, "MyWorld", "MyWorld",
            BackupMode.INCREMENTAL, BackupTrigger.MANUAL, 10, 5, t,
            new BackupCancellation(), CompressionProfile.BALANCED, true, true,
            ProgressSink.NONE, BackgroundIoLimiter.unlimited());
        assertTrue(first.isSuccess());
        assertFalse(first.isSkipped());

        // Auto backup with only volatile clock & idle stat change -> MUST SKIP!
        writeLevelDat(world.resolve("level.dat"), "MyWorld", 9999L, 1.0D);
        Files.write(world.resolve("stats/p1.json"),
            "{\"stat.playOneMinute\":9999,\"stat.walkOneCm\":50}".getBytes(StandardCharsets.UTF_8));
        BackupResult autoSkipped = backups.createBackup(world, repo, "MyWorld", "MyWorld",
            BackupMode.INCREMENTAL, BackupTrigger.SCHEDULED, 10, 5, t + 1000L,
            new BackupCancellation(), CompressionProfile.BALANCED, true, true,
            ProgressSink.NONE, BackgroundIoLimiter.unlimited());
        assertTrue(autoSkipped.isSuccess());
        assertTrue(autoSkipped.isSkipped());
        assertEquals(0L, autoSkipped.getArchiveBytes());
        assertEquals(first.getVersionId(), autoSkipped.getVersionId());

        // MANUAL backup with no change -> MUST NOT skip!
        BackupResult manualForced = backups.createBackup(world, repo, "MyWorld", "MyWorld",
            BackupMode.INCREMENTAL, BackupTrigger.MANUAL, 10, 5, t + 2000L,
            new BackupCancellation(), CompressionProfile.BALANCED, true, true,
            ProgressSink.NONE, BackgroundIoLimiter.unlimited());
        assertTrue(manualForced.isSuccess());
        assertFalse(manualForced.isSkipped());

        // Run 8 more backups modifying only 2 chunks in region/r.0.0.mca each time (past incrementsPerBase=5!)
        for (int i = 0; i < 8; i++) {
            Path r0 = world.resolve("region/r.0.0.mca");
            byte[] region = Files.readAllBytes(r0);
            byte[] modA = fakeChunk(5000, 5000L + i * 2);
            byte[] modB = fakeChunk(5000, 5001L + i * 2);
            System.arraycopy(modA, 0, region, 2 * 4096, modA.length);
            System.arraycopy(modB, 0, region, 4 * 4096, modB.length);
            Files.write(r0, region);

            BackupResult next = backups.createBackup(world, repo, "MyWorld", "MyWorld",
                BackupMode.INCREMENTAL, BackupTrigger.SCHEDULED, 10, 5, t + (3 + i) * 1000L,
                new BackupCancellation(), CompressionProfile.BALANCED, true, true,
                ProgressSink.NONE, BackgroundIoLimiter.unlimited());
            assertTrue(next.isSuccess());
            assertFalse(next.isSkipped());
        }

        long repoDiskBytes = dirSize(repo);
        // Without chunk dedup, 10 full/delta copies of r.0.0.mca (~512 KiB) + 2 full bases would be > 8 MiB.
        // With chunk dedup, total disk usage should stay well below 2x the single logical world size!
        assertTrue("Expected dramatic dedup savings: repo=" + repoDiskBytes + " logical=" + logicalBytes,
            repoDiskBytes < (long) (logicalBytes * 1.6D));

        BackupCatalog catalog = new CatalogStore().load(repo);
        assertEquals(BackupCatalog.CAS_FORMAT_VERSION, catalog.getFormatVersion());
        assertEquals(10, catalog.getVersions().size());

        // Verify metadata edit preserves formatVersion=3 and pinning works
        BackupManagerService manager = new BackupManagerService();
        BackupVersion latest = catalog.getVersions().get(catalog.getVersions().size() - 1);
        BackupCatalog edited = manager.updateMetadata(repo, "MyWorld", latest.getId(), "Milestone", true);
        assertEquals(BackupCatalog.CAS_FORMAT_VERSION, edited.getFormatVersion());

        // Verify byte-exact new-world restore & overwrite restore
        byte[] expectedR0 = Files.readAllBytes(world.resolve("region/r.0.0.mca"));
        BackupRestorer restorer = new BackupRestorer();
        Path copy = restorer.restoreAsNewWorld(gameDir, saves, "MyWorld", repo, latest.getId(),
            "MyWorldCopy", ProgressSink.NONE);
        assertArrayEquals(expectedR0, Files.readAllBytes(copy.resolve("region/r.0.0.mca")));

        // Corrupt original world and overwrite-restore from latest CAS snapshot
        Files.write(world.resolve("region/r.0.0.mca"), "corrupt".getBytes(StandardCharsets.UTF_8));
        restorer.restore(gameDir, saves, "MyWorld", repo, latest.getId(), ProgressSink.NONE);
        assertArrayEquals(expectedR0, Files.readAllBytes(world.resolve("region/r.0.0.mca")));
        assertEquals(1, new SafetyCopyStore().list(gameDir, "MyWorld").size());

        // Progressive availability check passes for all 10 CAS versions
        BackupRestorer.AvailabilityReport report = restorer.validateAvailabilityBatch(
            repo, "MyWorld", edited);
        assertTrue(report.getErrorKeys().isEmpty());

        // Verify corrupting a pack that backs `latest` fails availability with archive_corrupt, and next CAS backup self-heals!
        CasRecipeStore.CasRecipe latestRecipe = CasRecipeStore.readVerified(
            repo, latest.getArchiveName(), latest.getRecipeSha256(), new BackupCancellation());
        PackStore.PackIndex packIndex = PackStore.openIndex(repo, new BackupCancellation());
        String anyLatestBlob = CasRecipeStore.collectReferencedBlobs(latestRecipe).iterator().next();
        Path latestPack = repo.resolve("packs").resolve(packIndex.locate(anyLatestBlob).packName);
        byte[] packBytes = Files.readAllBytes(latestPack);
        packBytes[packBytes.length - 1] ^= 0x1; // corrupt footer
        Files.write(latestPack, packBytes);

        try {
            restorer.validateAvailability(repo, "MyWorld", latest.getId());
            fail("Expected corrupt pack rejection");
        } catch (BackupException expected) {
            assertEquals("worldbackup.error.archive_corrupt", expected.getTranslationKey());
        }

        // Next backup must self-heal by writing fresh healthy blobs
        BackupResult healed = backups.createBackup(world, repo, "MyWorld", "MyWorld",
            BackupMode.INCREMENTAL, BackupTrigger.MANUAL, 10, 5, t + 20_000L,
            new BackupCancellation(), CompressionProfile.BALANCED, true, true,
            ProgressSink.NONE, BackgroundIoLimiter.unlimited());
        assertTrue(healed.isSuccess());
        restorer.validateAvailability(repo, "MyWorld", healed.getVersionId());
    }

    @Test public void mixedFormat2ZipAndFormat3CasCatalogCoexistCleanly() throws Exception {
        Path gameDir = temp.newFolder("mixed-game").toPath();
        Path saves = Files.createDirectories(gameDir.resolve("saves"));
        Path world = Files.createDirectories(saves.resolve("MixedWorld"));
        Path repo = gameDir.resolve("backups").resolve("MixedWorld");
        Files.write(world.resolve("data.txt"), "legacy-state".getBytes(StandardCharsets.UTF_8));
        writeLevelDat(world.resolve("level.dat"), "MixedWorld", 10L, 0.0D);

        BackupRepository backups = new BackupRepository();
        long t = 1_700_000_100_000L;
        BackupResult zipRes = backups.createBackup(world, repo, "MixedWorld", "MixedWorld",
            BackupMode.FULL, BackupTrigger.MANUAL, 10, 5, t,
            new BackupCancellation(), CompressionProfile.BALANCED, false, false,
            ProgressSink.NONE, BackgroundIoLimiter.unlimited());
        assertEquals(BackupCatalog.FORMAT_VERSION, new CatalogStore().load(repo).getFormatVersion());

        Files.write(world.resolve("data.txt"), "cas-state".getBytes(StandardCharsets.UTF_8));
        BackupResult casRes = backups.createBackup(world, repo, "MixedWorld", "MixedWorld",
            BackupMode.INCREMENTAL, BackupTrigger.MANUAL, 10, 5, t + 1000L,
            new BackupCancellation(), CompressionProfile.BALANCED, true, true,
            ProgressSink.NONE, BackgroundIoLimiter.unlimited());
        BackupCatalog mixed = new CatalogStore().load(repo);
        assertEquals(BackupCatalog.CAS_FORMAT_VERSION, mixed.getFormatVersion());
        assertEquals(2, mixed.getVersions().size());

        BackupRestorer restorer = new BackupRestorer();
        assertTrue(restorer.validateAvailabilityBatch(repo, "MixedWorld", mixed).getErrorKeys().isEmpty());

        // Restore legacy ZIP backup cleanly from format-3 catalog
        Path oldCopy = restorer.restoreAsNewWorld(gameDir, saves, "MixedWorld", repo,
            zipRes.getVersionId(), "OldCopy", ProgressSink.NONE);
        assertEquals("legacy-state",
            new String(Files.readAllBytes(oldCopy.resolve("data.txt")), StandardCharsets.UTF_8));

        // Restore CAS backup cleanly from format-3 catalog
        Path newCopy = restorer.restoreAsNewWorld(gameDir, saves, "MixedWorld", repo,
            casRes.getVersionId(), "NewCopy", ProgressSink.NONE);
        assertEquals("cas-state",
            new String(Files.readAllBytes(newCopy.resolve("data.txt")), StandardCharsets.UTF_8));

        // Delete CAS version and ensure legacy ZIP remains valid
        BackupManagerService manager = new BackupManagerService();
        BackupManagerService.DeleteResult del = manager.delete(repo, "MixedWorld", casRes.getVersionId());
        assertTrue(del.getWarnings().isEmpty());
        restorer.validateAvailability(repo, "MixedWorld", zipRes.getVersionId());
    }

    @Test public void streamingCasSpoolerSpillsToPacksAndRollsBackCleanlyOnSkipOrLowSpace() throws Exception {
        Path gameDir = temp.newFolder("stream-cas-game").toPath();
        Path saves = Files.createDirectories(gameDir.resolve("saves"));
        Path world = Files.createDirectories(saves.resolve("StreamWorld"));
        Files.createDirectories(world.resolve("region"));
        Path repo = gameDir.resolve("backups").resolve("StreamWorld");

        writeLevelDat(world.resolve("level.dat"), "StreamWorld", 100L, 1.0D);
        // Build a region with 8 chunks (~64 KiB) + 2 trailing non-zero gap sectors -> exceeds 4 KiB spool threshold!
        byte[] region = buildRegion(8, 777L);
        byte[] expanded = new byte[region.length + 2 * 4096];
        System.arraycopy(region, 0, expanded, 0, region.length);
        for (int i = region.length; i < expanded.length; i++) {
            expanded[i] = (byte) ((i * 31) ^ 0x5A);
        }
        Files.write(world.resolve("region/r.0.0.mca"), expanded);
        byte[] extraData = new byte[24 * 1024];
        new Random(999L).nextBytes(extraData);
        Files.write(world.resolve("data.bin"), extraData);

        java.util.concurrent.atomic.AtomicLong usableSpace = new java.util.concurrent.atomic.AtomicLong(
            512L * 1024L * 1024L);
        java.util.concurrent.atomic.AtomicInteger spaceProbeCalls = new java.util.concurrent.atomic.AtomicInteger();
        BackupRepository streamingRepo = new BackupRepository(
            new ArchiveStore(), new CatalogStore(), new SnapshotScanner(), new RetentionPlanner(),
            path -> {
                spaceProbeCalls.incrementAndGet();
                return usableSpace.get();
            }, System::currentTimeMillis,
            () -> String.format(java.util.Locale.ROOT, "%08x", new Random().nextInt()),
            16384L);

        // Verify a failed initial spill on a fresh repo cleans up the empty newly-created packs/ directory too!
        usableSpace.set(64L * 1024L * 1024L + 1024L);
        try {
            streamingRepo.createBackup(world, repo, "StreamWorld", "StreamWorld",
                BackupMode.INCREMENTAL, BackupTrigger.MANUAL, 10, 5, 1_700_099_000_000L,
                new BackupCancellation(), CompressionProfile.BALANCED, true, true,
                ProgressSink.NONE, BackgroundIoLimiter.unlimited());
            fail("Expected disk space error on initial spill");
        } catch (BackupException expected) {
            assertEquals("worldbackup.error.disk_space_archive", expected.getTranslationKey());
        }
        assertFalse("Fresh failed spill must not leave empty packs/ directory behind",
            Files.exists(repo.resolve("packs")));

        usableSpace.set(512L * 1024L * 1024L);
        spaceProbeCalls.set(0);

        long t = 1_700_100_000_000L;
        java.util.concurrent.atomic.AtomicLong writeProgressCalls = new java.util.concurrent.atomic.AtomicLong();
        ProgressSink progress = (stage, unit, total) -> new com.rlcmj.worldbackup.progress.ProgressStep() {
            @Override public void advance(long delta) {
                if (stage == com.rlcmj.worldbackup.progress.ProgressStage.ARCHIVE_WRITE && delta > 0L) {
                    writeProgressCalls.incrementAndGet();
                }
            }
            @Override public void set(long value) { }
            @Override public void complete() { }
        };

        BackupResult first = streamingRepo.createBackup(world, repo, "StreamWorld", "StreamWorld",
            BackupMode.INCREMENTAL, BackupTrigger.MANUAL, 10, 5, t,
            new BackupCancellation(), CompressionProfile.BALANCED, true, true,
            progress, BackgroundIoLimiter.unlimited());
        assertTrue(first.isSuccess());
        assertFalse(first.isSkipped());
        assertTrue("Expected incremental ARCHIVE_WRITE progress updates", writeProgressCalls.get() >= 2L);
        assertTrue("Space probing must be batched (not 1-per-blob), got " + spaceProbeCalls.get(),
            spaceProbeCalls.get() <= 10);

        // Verify byte-exact restore from streamed CAS backup
        Path restored = new BackupRestorer().restoreAsNewWorld(
            gameDir, saves, "StreamWorld", repo, first.getVersionId(), "StreamRestored", ProgressSink.NONE);
        assertArrayEquals(expanded, Files.readAllBytes(restored.resolve("region/r.0.0.mca")));
        assertArrayEquals(extraData, Files.readAllBytes(restored.resolve("data.bin")));

        long packCountBeforeSkip;
        try (Stream<Path> packs = Files.list(repo.resolve("packs"))) {
            packCountBeforeSkip = packs.count();
        }
        assertTrue(packCountBeforeSkip >= 1L);

        // Modify ONLY non-zero gap sectors (> 8 KiB, exceeding 4 KiB spool threshold!) while keeping
        // chunk content hash & level.dat semantic hash identical -> spills temp pack then skips!
        for (int i = region.length; i < expanded.length; i++) {
            expanded[i] = (byte) ((i * 17) ^ 0xA5);
        }
        Files.write(world.resolve("region/r.0.0.mca"), expanded);
        BackupResult skipped = streamingRepo.createBackup(world, repo, "StreamWorld", "StreamWorld",
            BackupMode.INCREMENTAL, BackupTrigger.SCHEDULED, 10, 5, t + 1000L,
            new BackupCancellation(), CompressionProfile.BALANCED, true, true,
            ProgressSink.NONE, BackgroundIoLimiter.unlimited());
        assertTrue(skipped.isSuccess());
        assertTrue("Expected skipUnchanged even after spooler spilled gap bytes", skipped.isSkipped());

        // Zero stray .tmp or extra .wbpk packs must remain after rollback on skip!
        try (Stream<Path> packs = Files.list(repo.resolve("packs"))) {
            java.util.List<Path> entries = packs.collect(java.util.stream.Collectors.toList());
            assertEquals("No extra packs or .tmp files should remain after skipped spill",
                packCountBeforeSkip, entries.size());
            for (Path p : entries) {
                assertFalse("Stray temp pack: " + p, p.getFileName().toString().endsWith(".tmp"));
            }
        }

        // Now modify data.bin with genuinely new random bytes and simulate low disk space -> must fail cleanly & roll back!
        byte[] moreData = new byte[32 * 1024];
        new Random(1234L).nextBytes(moreData);
        Files.write(world.resolve("data.bin"), moreData);
        usableSpace.set(64L * 1024L * 1024L + 1024L); // just above 64 MiB reserve, too small for 4 KiB+ spill!
        try {
            streamingRepo.createBackup(world, repo, "StreamWorld", "StreamWorld",
                BackupMode.INCREMENTAL, BackupTrigger.MANUAL, 10, 5, t + 2000L,
                new BackupCancellation(), CompressionProfile.BALANCED, true, true,
                ProgressSink.NONE, BackgroundIoLimiter.unlimited());
            fail("Expected disk space error during streaming spill");
        } catch (BackupException expected) {
            assertEquals("worldbackup.error.disk_space_archive", expected.getTranslationKey());
        }
        try (Stream<Path> packs = Files.list(repo.resolve("packs"))) {
            java.util.List<Path> entries = packs.collect(java.util.stream.Collectors.toList());
            assertEquals("Failed spill must clean up all temp/rolled packs",
                packCountBeforeSkip, entries.size());
        }
    }

    private static byte[] buildRegion(int chunkCount, long seed) {
        byte[] region = new byte[(2 + chunkCount * 2) * 4096];
        for (int i = 0; i < chunkCount; i++) {
            int offset = 2 + i * 2;
            byte[] chunk = fakeChunk(5000, seed * 1000L + i);
            ByteBuffer.wrap(region, i * 4, 4).order(ByteOrder.BIG_ENDIAN)
                .putInt(((offset & 0xFFFFFF) << 8) | 2);
            System.arraycopy(chunk, 0, region, offset * 4096, chunk.length);
        }
        return region;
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

    private static void writeLevelDat(Path target, String name, long time, double x) throws IOException {
        NBTTagCompound data = new NBTTagCompound();
        data.setInteger("version", 19133);
        data.setString("LevelName", name);
        data.setLong("LastPlayed", time);
        data.setLong("Time", time);
        data.setLong("DayTime", time);
        NBTTagCompound player = new NBTTagCompound();
        player.setDouble("X", x);
        data.setTag("Player", player);
        NBTTagCompound root = new NBTTagCompound();
        root.setTag("Data", data);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        CompressedStreamTools.writeCompressed(root, out);
        Files.write(target, out.toByteArray());
    }

    private static long dirSize(Path root) throws IOException {
        try (Stream<Path> s = Files.walk(root)) {
            return s.filter(Files::isRegularFile).mapToLong(p -> {
                try { return Files.size(p); } catch (IOException e) { return 0L; }
            }).sum();
        }
    }
}
