package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackgroundIoLimiter;
import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.CompressionProfile;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.Assert.*;

public class PackReadSessionFailoverTest {
    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void readSessionReusesChannelsWithBoundedLruAndClosesAllHandlesCleanly()
            throws Exception {
        Path repo = temp.newFolder("repo-lru").toPath();
        Map<String, byte[]> expected = new LinkedHashMap<>();

        // Write 12 separate packs so we exceed a small LRU channel cap (4)
        for (int i = 0; i < 12; i++) {
            byte[] payload = ("pack-content-repetitive-compressible-" + i + "-"
                + new String(new char[1024]).replace('\0', (char) ('A' + i)))
                .getBytes(StandardCharsets.UTF_8);
            String sha = PackStore.sha256Hex(payload);
            expected.put(sha, payload);
            try (PackStore.PackWriteSession writer = PackStore.openWriter(
                    repo, PackStore.PackIndex.empty(), CompressionProfile.BALANCED,
                    new BackupCancellation(), BackgroundIoLimiter.unlimited())) {
                writer.putIfAbsent(sha, payload, PackStore.KIND_FILE, true);
                writer.commit();
            }
        }

        PackStore.PackIndex index = PackStore.openIndex(repo, new BackupCancellation());
        assertEquals(12, index.getSummaries().size());

        try (PackStore.PackReadSession session = PackStore.openReadSession(repo, 4)) {
            for (int pass = 0; pass < 2; pass++) {
                for (Map.Entry<String, byte[]> entry : expected.entrySet()) {
                    byte[] actual = session.readBlobWithFailover(index, entry.getKey(),
                        new BackupCancellation(), BackgroundIoLimiter.unlimited());
                    assertArrayEquals(entry.getValue(), actual);
                    assertTrue("Open channel count must stay <= LRU cap 4, got "
                        + session.getOpenChannelCount(), session.getOpenChannelCount() <= 4);
                }
            }
            assertEquals(4, session.getOpenChannelCount());
        }

        // Verify zero leaked Windows file handles by deleting every pack cleanly
        Path packsDir = repo.resolve(PackStore.PACKS_DIR);
        for (String packName : index.getSummaries().keySet()) {
            assertTrue("Should delete closed pack " + packName,
                Files.deleteIfExists(packsDir.resolve(packName)));
        }
    }

    @Test
    public void readBlobWithFailoverRecoversFromCorruptPrimaryReplicaUsingHealthyAlternatePack()
            throws Exception {
        Path repo = temp.newFolder("repo-failover").toPath();
        byte[] payload = new byte[4096];
        new Random(1110L).nextBytes(payload);
        String sha = PackStore.sha256Hex(payload);

        // Write the SAME blob into two distinct packs by passing empty existingIndex on second write
        List<Path> firstPacks;
        try (PackStore.PackWriteSession w1 = PackStore.openWriter(
                repo, PackStore.PackIndex.empty(), CompressionProfile.BALANCED,
                new BackupCancellation(), BackgroundIoLimiter.unlimited())) {
            w1.putIfAbsent(sha, payload, PackStore.KIND_CHUNK, false);
            firstPacks = w1.commit();
        }
        List<Path> secondPacks;
        try (PackStore.PackWriteSession w2 = PackStore.openWriter(
                repo, PackStore.PackIndex.empty(), CompressionProfile.BALANCED,
                new BackupCancellation(), BackgroundIoLimiter.unlimited())) {
            w2.putIfAbsent(sha, payload, PackStore.KIND_CHUNK, false);
            secondPacks = w2.commit();
        }
        assertEquals(1, firstPacks.size());
        assertEquals(1, secondPacks.size());

        PackStore.PackIndex index = PackStore.openIndex(repo, new BackupCancellation());
        List<PackStore.PackLocation> allLocs = index.locateAll(sha);
        assertEquals("Expected 2 replicas across 2 packs", 2, allLocs.size());

        // Corrupt 1 byte inside the primary replica's payload (leaving footer/index intact)
        PackStore.PackLocation primary = allLocs.get(0);
        Path primaryPack = repo.resolve(PackStore.PACKS_DIR).resolve(primary.packName);
        try (FileChannel ch = FileChannel.open(primaryPack, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            ByteBuffer one = ByteBuffer.allocate(1);
            assertEquals(1, ch.read(one, primary.offset));
            one.flip();
            one.put(0, (byte) (one.get(0) ^ 0xFF));
            ch.write(one, primary.offset);
        }

        try (PackStore.PackReadSession session = PackStore.openReadSession(repo)) {
            // Direct read of primary MUST fail with archive_corrupt
            try {
                session.readBlob(primary, sha, new BackupCancellation(), BackgroundIoLimiter.unlimited());
                fail("Expected corrupt primary read to fail");
            } catch (BackupException expectedFailure) {
                assertEquals("worldbackup.error.archive_corrupt", expectedFailure.getTranslationKey());
            }

            // Failover read MUST transparently succeed using the healthy alternate replica!
            byte[] recovered = session.readBlobWithFailover(index, sha,
                new BackupCancellation(), BackgroundIoLimiter.unlimited());
            assertArrayEquals(payload, recovered);
        }
    }

    @Test
    public void reusableDeflaterAndInflaterRoundTripMixedBlobsByteExact() throws Exception {
        Path repo = temp.newFolder("repo-codec").toPath();
        Random rng = new Random(2026L);
        Map<String, byte[]> blobs = new LinkedHashMap<>();
        blobs.put(PackStore.sha256Hex(new byte[0]), new byte[0]);
        byte[] boundary32 = new byte[32];
        rng.nextBytes(boundary32);
        blobs.put(PackStore.sha256Hex(boundary32), boundary32);
        byte[] compressible = new byte[65536];
        for (int i = 0; i < compressible.length; i++) {
            compressible[i] = (byte) (i % 13);
        }
        blobs.put(PackStore.sha256Hex(compressible), compressible);
        byte[] randomLarge = new byte[128 * 1024];
        rng.nextBytes(randomLarge);
        blobs.put(PackStore.sha256Hex(randomLarge), randomLarge);

        try (PackStore.PackWriteSession writer = PackStore.openWriter(
                repo, PackStore.PackIndex.empty(), CompressionProfile.SMALL,
                new BackupCancellation(), BackgroundIoLimiter.unlimited())) {
            for (Map.Entry<String, byte[]> entry : blobs.entrySet()) {
                writer.putIfAbsent(entry.getKey(), entry.getValue(), PackStore.KIND_FILE, true);
            }
            writer.commit();
        }

        PackStore.PackIndex index = PackStore.openIndex(repo, new BackupCancellation());
        try (PackStore.PackReadSession session = PackStore.openReadSession(repo)) {
            for (Map.Entry<String, byte[]> entry : blobs.entrySet()) {
                byte[] actual = session.readBlobWithFailover(index, entry.getKey(),
                    new BackupCancellation(), BackgroundIoLimiter.unlimited());
                assertArrayEquals(entry.getValue(), actual);
            }
        }
    }

    @Test
    public void restorerAndExporterFailOverToHealthyDuplicatePackWhileAuditorStillReportsCorruptReplica()
            throws Exception {
        Path gameDir = temp.newFolder("game-e2e-failover").toPath();
        Path savesDir = Files.createDirectories(gameDir.resolve("saves"));
        Path world = Files.createDirectories(savesDir.resolve("FailoverWorld"));
        Path repo = Files.createDirectories(gameDir.resolve("backups/FailoverWorld"));

        byte[] levelDat = new byte[1024];
        new Random(991L).nextBytes(levelDat);
        byte[] dataBin = new byte[8192];
        new Random(992L).nextBytes(dataBin);
        Files.write(world.resolve("level.dat"), levelDat);
        Files.write(world.resolve("extra.dat"), dataBin);

        BackupRepository backups = new BackupRepository();
        com.rlcmj.worldbackup.core.BackupResult created = backups.createBackup(
            world, repo, "FailoverWorld", "Failover",
            com.rlcmj.worldbackup.core.BackupMode.INCREMENTAL,
            com.rlcmj.worldbackup.core.BackupTrigger.MANUAL,
            com.rlcmj.worldbackup.core.RetentionPolicy.recentOnly(5), 5,
            10_000L, new BackupCancellation(), CompressionProfile.BALANCED, true, false,
            com.rlcmj.worldbackup.core.BackupMetadataRequest.none(),
            com.rlcmj.worldbackup.progress.ProgressSink.NONE, BackgroundIoLimiter.unlimited());
        assertTrue(created.isSuccess());

        // Write a duplicate healthy copy of extra.dat's blob into a second pack!
        String extraSha = PackStore.sha256Hex(dataBin);
        try (PackStore.PackWriteSession dupWriter = PackStore.openWriter(
                repo, PackStore.PackIndex.empty(), CompressionProfile.BALANCED,
                new BackupCancellation(), BackgroundIoLimiter.unlimited())) {
            dupWriter.putIfAbsent(extraSha, dataBin, PackStore.KIND_FILE, false);
            dupWriter.commit();
        }

        PackStore.PackIndex index = PackStore.openIndex(repo, new BackupCancellation());
        List<PackStore.PackLocation> locs = index.locateAll(extraSha);
        assertEquals(2, locs.size());

        // Corrupt 1 byte inside the lexicographically primary replica's payload!
        PackStore.PackLocation primary = locs.get(0);
        Path primaryPath = repo.resolve(PackStore.PACKS_DIR).resolve(primary.packName);
        try (FileChannel ch = FileChannel.open(primaryPath, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            ByteBuffer one = ByteBuffer.allocate(1);
            assertEquals(1, ch.read(one, primary.offset));
            one.flip();
            one.put(0, (byte) (one.get(0) ^ 0xFF));
            ch.write(one, primary.offset);
        }

        // 1) WorldZipExporter MUST fail over to the healthy duplicate replica and succeed!
        WorldZipExporter.ExportResult exported = new WorldZipExporter().exportWorldZip(
            gameDir, "FailoverWorld", repo, created.getVersionId(),
            new BackupCancellation(), com.rlcmj.worldbackup.progress.ProgressSink.NONE);
        assertTrue(Files.isRegularFile(exported.getZipPath()));

        // 2) BackupRestorer MUST fail over to the healthy duplicate replica and restore exact bytes!
        Files.write(world.resolve("extra.dat"), "clobbered".getBytes(StandardCharsets.UTF_8));
        new BackupRestorer().restore(gameDir, savesDir, "FailoverWorld", repo, created.getVersionId());
        assertArrayEquals(dataBin, Files.readAllBytes(world.resolve("extra.dat")));

        // 3) RepositoryIntegrityAuditor MUST still catch the corrupt replica pack and flag !isHealthy()!
        RepositoryIntegrityAuditor.AuditReport audit = new BackupManagerService().auditIntegrity(
            repo, "FailoverWorld", new BackupCancellation(),
            com.rlcmj.worldbackup.progress.ProgressSink.NONE);
        assertFalse(audit.isHealthy());
        assertTrue("Auditor must report corrupt primary pack " + primary.packName,
            audit.getCorruptPacks().contains(primary.packName));
        assertEquals("Version remains recoverable via healthy duplicate replica", 0,
            audit.getCorruptVersions());
    }

    @Test
    public void deflatedFailoverResetsInflaterAfterErrorRejectsTruncatedAndOversizedAndMatchesFreshDeflate()
            throws Exception {
        Path repo = temp.newFolder("repo-deflate-failover").toPath();
        byte[] compressible = new byte[16384];
        for (int i = 0; i < compressible.length; i++) {
            compressible[i] = (byte) ((i / 17) % 29);
        }
        String sha = PackStore.sha256Hex(compressible);

        // 1) Verify reusable deflateWith produces byte-identical output to fresh PackStore.deflate
        byte[] freshDeflated = PackStore.deflate(compressible, CompressionProfile.BALANCED.getLevel());
        java.util.zip.Deflater reusableDeflater = new java.util.zip.Deflater(
            CompressionProfile.BALANCED.getLevel(), false);
        try {
            byte[] scratch = new byte[4096];
            byte[] first = PackStore.deflateWith(reusableDeflater, compressible, scratch);
            byte[] second = PackStore.deflateWith(reusableDeflater, compressible, scratch);
            assertArrayEquals(freshDeflated, first);
            assertArrayEquals(freshDeflated, second);
        } finally {
            reusableDeflater.end();
        }

        // 2) Write compressible (CODEC_DEFLATE) blob to TWO packs and corrupt primary deflated stream
        try (PackStore.PackWriteSession w1 = PackStore.openWriter(
                repo, PackStore.PackIndex.empty(), CompressionProfile.BALANCED,
                new BackupCancellation(), BackgroundIoLimiter.unlimited())) {
            w1.putIfAbsent(sha, compressible, PackStore.KIND_FILE, true);
            w1.commit();
        }
        try (PackStore.PackWriteSession w2 = PackStore.openWriter(
                repo, PackStore.PackIndex.empty(), CompressionProfile.BALANCED,
                new BackupCancellation(), BackgroundIoLimiter.unlimited())) {
            w2.putIfAbsent(sha, compressible, PackStore.KIND_FILE, true);
            w2.commit();
        }

        PackStore.PackIndex index = PackStore.openIndex(repo, new BackupCancellation());
        List<PackStore.PackLocation> locs = index.locateAll(sha);
        assertEquals(2, locs.size());
        assertEquals(PackStore.CODEC_DEFLATE, locs.get(0).codec);
        assertEquals(PackStore.CODEC_DEFLATE, locs.get(1).codec);

        // Corrupt the zlib header/stream of primary pack so Inflater throws DataFormatException mid-stream
        PackStore.PackLocation primary = locs.get(0);
        Path primaryPack = repo.resolve(PackStore.PACKS_DIR).resolve(primary.packName);
        try (FileChannel ch = FileChannel.open(primaryPack, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            ByteBuffer two = ByteBuffer.wrap(new byte[] { (byte) 0xFF, (byte) 0xFF });
            ch.write(two, primary.offset);
        }

        // 3) Reused Inflater inside PackReadSession MUST reject truncated & oversized streams,
        //    reset cleanly, fail over from corrupt deflated primary to healthy deflated alternate,
        //    AND release handles cleanly even on mid-read cancellation!
        try (PackStore.PackReadSession session = PackStore.openReadSession(repo)) {
            byte[] truncated = java.util.Arrays.copyOf(freshDeflated, Math.max(1, freshDeflated.length / 2));
            try {
                session.inflateAndVerifyStored(truncated, PackStore.CODEC_DEFLATE,
                    compressible.length, sha, new BackupCancellation());
                fail("Expected truncated deflated stream to fail");
            } catch (BackupException expected) {
                assertEquals("worldbackup.error.archive_corrupt", expected.getTranslationKey());
            }

            try {
                session.inflateAndVerifyStored(freshDeflated, PackStore.CODEC_DEFLATE,
                    compressible.length - 1, sha, new BackupCancellation());
                fail("Expected oversized deflated stream to fail");
            } catch (BackupException expected) {
                assertEquals("worldbackup.error.archive_corrupt", expected.getTranslationKey());
            }

            // Failover across CODEC_DEFLATE primary error -> healthy alternate MUST succeed!
            byte[] recovered = session.readBlobWithFailover(index, sha,
                new BackupCancellation(), BackgroundIoLimiter.unlimited());
            assertArrayEquals(compressible, recovered);

            // Cancelled read throws cancelled cleanly
            BackupCancellation cancelled = new BackupCancellation();
            cancelled.cancel();
            try {
                session.readBlobWithFailover(index, sha, cancelled, BackgroundIoLimiter.unlimited());
                fail("Expected cancelled exception");
            } catch (BackupException expected) {
                assertEquals("worldbackup.error.cancelled", expected.getTranslationKey());
            }
        }
        // Verify zero leaked OS handles on Windows after error + cancellation paths
        for (String packName : index.getSummaries().keySet()) {
            assertTrue("Pack should be deletable after closed session: " + packName,
                Files.deleteIfExists(repo.resolve(PackStore.PACKS_DIR).resolve(packName)));
        }
    }
}
