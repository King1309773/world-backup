package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackgroundIoLimiter;
import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.CompressionProfile;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;

import static org.junit.Assert.*;

public class PackStoreTest {
    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    @Test public void writesDeduplicatesRollsOverAndReadsBlobsWithIntegrityChecks() throws Exception {
        Path repo = temp.newFolder("repo").toPath();
        byte[] compressible = repeatText("minecraft-region-header-data-", 300);
        byte[] randomA = randomBytes(16000, 1L);
        byte[] randomB = randomBytes(16000, 2L);
        String shaComp = PackStore.sha256Hex(compressible);
        String shaA = PackStore.sha256Hex(randomA);
        String shaB = PackStore.sha256Hex(randomB);

        List<Path> committed;
        try (PackStore.PackWriteSession writer = PackStore.openWriter(repo, PackStore.PackIndex.empty(),
                CompressionProfile.BALANCED, 20000L, new BackupCancellation(),
                BackgroundIoLimiter.unlimited())) {
            assertTrue(writer.putIfAbsent(shaComp, compressible, PackStore.KIND_HEADER, true) > 0L);
            assertEquals(0L, writer.putIfAbsent(shaComp, compressible, PackStore.KIND_HEADER, true));
            assertTrue(writer.putIfAbsent(shaA, randomA, PackStore.KIND_CHUNK, false) > 0L);
            assertTrue(writer.putIfAbsent(shaB, randomB, PackStore.KIND_CHUNK, false) > 0L);
            committed = writer.commit();
        }
        assertTrue("Expected pack rollover across small soft max", committed.size() >= 2);

        PackStore.PackIndex index = PackStore.openIndex(repo, new BackupCancellation());
        assertTrue(index.getCorruptPacks().isEmpty());
        assertTrue(index.contains(shaComp));
        assertTrue(index.contains(shaA));
        assertTrue(index.contains(shaB));
        assertEquals(PackStore.CODEC_DEFLATE, index.locate(shaComp).codec);
        assertEquals(PackStore.CODEC_STORED, index.locate(shaA).codec);

        assertArrayEquals(compressible, PackStore.readBlob(repo, index.locate(shaComp), shaComp,
            new BackupCancellation(), BackgroundIoLimiter.unlimited()));
        assertArrayEquals(randomA, PackStore.readBlob(repo, index.locate(shaA), shaA,
            new BackupCancellation(), BackgroundIoLimiter.unlimited()));
        assertArrayEquals(randomB, PackStore.readBlob(repo, index.locate(shaB), shaB,
            new BackupCancellation(), BackgroundIoLimiter.unlimited()));
    }

    @Test public void detectsCorruptFooterAndTamperedBlobPayload() throws Exception {
        Path repo = temp.newFolder("corrupt-repo").toPath();
        byte[] payload = randomBytes(4096, 7L);
        String sha = PackStore.sha256Hex(payload);
        Path pack;
        try (PackStore.PackWriteSession writer = PackStore.openWriter(repo, PackStore.PackIndex.empty(),
                CompressionProfile.BALANCED, new BackupCancellation(), BackgroundIoLimiter.unlimited())) {
            writer.putIfAbsent(sha, payload, PackStore.KIND_CHUNK, false);
            pack = writer.commit().get(0);
        }

        // Tamper 1 byte inside payload (footer stays valid!) -> readBlob must reject with archive_corrupt
        byte[] bytes = Files.readAllBytes(pack);
        bytes[PackStore.HEADER_BYTES + 10] ^= 0x01;
        Files.write(pack, bytes);
        PackStore.PackIndex index = PackStore.openIndex(repo, new BackupCancellation());
        assertTrue(index.getCorruptPacks().isEmpty());
        try {
            PackStore.readBlob(repo, index.locate(sha), sha, new BackupCancellation(),
                BackgroundIoLimiter.unlimited());
            fail("Expected corrupt blob exception");
        } catch (BackupException expected) {
            assertEquals("worldbackup.error.archive_corrupt", expected.getTranslationKey());
        }

        // Now tamper footer byte -> openIndex must quarantine pack in corruptPacks
        bytes[bytes.length - 1] ^= 0x01;
        Files.write(pack, bytes);
        PackStore.PackIndex afterFooterTamper = PackStore.openIndex(repo, new BackupCancellation());
        assertFalse(afterFooterTamper.contains(sha));
        assertTrue(afterFooterTamper.getCorruptPacks().contains(pack.getFileName().toString()));
    }

    @Test public void shouldCompressSkipsGzipMagicAndCompressedExtensions() {
        assertFalse(PackStore.shouldCompress("level.dat", new byte[] { 0x1F, (byte) 0x8B, 0x08 }));
        assertFalse(PackStore.shouldCompress("assets/icon.png", new byte[] { 1, 2, 3 }));
        assertFalse(PackStore.shouldCompress("region/r.0.0.mca", new byte[] { 1, 2, 3 }));
        assertTrue(PackStore.shouldCompress("stats/player.json", "{\"a\":1}".getBytes(StandardCharsets.UTF_8)));
    }

    @Test public void resolvePacksAndSnapshotsRejectWindowsReparsePointOnRepoAndUse64KiBChunks()
            throws Exception {
        assertEquals(65536, PackStore.IO_CHUNK_BYTES);
        Path repo = temp.newFolder("reparse-repo").toPath().toRealPath();
        Files.createDirectories(repo.resolve(PackStore.PACKS_DIR));
        Files.createDirectories(repo.resolve(CasRecipeStore.SNAPSHOTS_DIR));

        assertEquals(repo.resolve(PackStore.PACKS_DIR),
            PackStore.resolvePacksDir(repo, false, p -> 0));
        assertEquals(repo.resolve(CasRecipeStore.SNAPSHOTS_DIR),
            CasRecipeStore.resolveSnapshotsDir(repo, false, p -> 0));

        try {
            PackStore.resolvePacksDir(repo, false, p -> p.equals(repo) ? 0x400 : 0);
            fail("Expected path_escape when repo itself is a Windows reparse point");
        } catch (BackupException expected) {
            assertEquals("worldbackup.error.path_escape", expected.getTranslationKey());
        }

        try {
            CasRecipeStore.resolveSnapshotsDir(repo, false, p -> p.equals(repo) ? 0x400 : 0);
            fail("Expected path_escape when repo itself is a Windows reparse point");
        } catch (BackupException expected) {
            assertEquals("worldbackup.error.path_escape", expected.getTranslationKey());
        }
    }

    private static byte[] repeatText(String part, int count) {
        StringBuilder sb = new StringBuilder(part.length() * count);
        for (int i = 0; i < count; i++) sb.append(part);
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] randomBytes(int len, long seed) {
        byte[] out = new byte[len];
        new Random(seed).nextBytes(out);
        return out;
    }
}
