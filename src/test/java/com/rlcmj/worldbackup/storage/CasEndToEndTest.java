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
