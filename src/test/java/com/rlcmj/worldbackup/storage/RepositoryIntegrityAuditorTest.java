package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackgroundIoLimiter;
import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupCatalog;
import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.BackupMetadataRequest;
import com.rlcmj.worldbackup.core.BackupMode;
import com.rlcmj.worldbackup.core.BackupResult;
import com.rlcmj.worldbackup.core.BackupTrigger;
import com.rlcmj.worldbackup.core.BackupVersion;
import com.rlcmj.worldbackup.core.CompressionProfile;
import com.rlcmj.worldbackup.core.RetentionPolicy;
import com.rlcmj.worldbackup.progress.ProgressSink;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.channels.FileChannel;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.Random;
import java.util.Set;

import static org.junit.Assert.*;

public class RepositoryIntegrityAuditorTest {
    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void auditsHealthyMixedCasAndLegacyRepoAndDeduplicatesSharedBlobVerification()
            throws Exception {
        Path world = temp.newFolder("world-mixed").toPath();
        Path repo = temp.newFolder("repo-mixed").toPath();
        BackupRepository backups = new BackupRepository();

        Files.write(world.resolve("level.dat"), randomBytes(512, 1L));
        Files.createDirectories(world.resolve("data"));
        Files.write(world.resolve("data/shared.bin"), randomBytes(4096, 2L));

        // 1) Legacy FULL
        BackupResult r1 = backups.createBackup(world, repo, "AuditWorld", "Audit",
            BackupMode.INCREMENTAL, BackupTrigger.MANUAL, RetentionPolicy.recentOnly(10), 5,
            10_000L, new BackupCancellation(), CompressionProfile.BALANCED, false, false,
            BackupMetadataRequest.none(), ProgressSink.NONE, BackgroundIoLimiter.unlimited());
        assertTrue(r1.isSuccess());

        // 2) Legacy INCREMENTAL
        Files.write(world.resolve("level.dat"), randomBytes(512, 3L));
        BackupResult r2 = backups.createBackup(world, repo, "AuditWorld", "Audit",
            BackupMode.INCREMENTAL, BackupTrigger.MANUAL, RetentionPolicy.recentOnly(10), 5,
            20_000L, new BackupCancellation(), CompressionProfile.BALANCED, false, false,
            BackupMetadataRequest.none(), ProgressSink.NONE, BackgroundIoLimiter.unlimited());
        assertTrue(r2.isSuccess());

        // 3) CAS v3
        Files.write(world.resolve("level.dat"), randomBytes(512, 4L));
        BackupResult r3 = backups.createBackup(world, repo, "AuditWorld", "Audit",
            BackupMode.INCREMENTAL, BackupTrigger.MANUAL, RetentionPolicy.recentOnly(10), 5,
            30_000L, new BackupCancellation(), CompressionProfile.BALANCED, true, false,
            BackupMetadataRequest.none(), ProgressSink.NONE, BackgroundIoLimiter.unlimited());
        assertTrue(r3.isSuccess());

        // 4) CAS v4 sharing data/shared.bin with v3
        Files.write(world.resolve("level.dat"), randomBytes(512, 5L));
        BackupResult r4 = backups.createBackup(world, repo, "AuditWorld", "Audit",
            BackupMode.INCREMENTAL, BackupTrigger.MANUAL, RetentionPolicy.recentOnly(10), 5,
            40_000L, new BackupCancellation(), CompressionProfile.BALANCED, true, false,
            BackupMetadataRequest.none(), ProgressSink.NONE, BackgroundIoLimiter.unlimited());
        assertTrue(r4.isSuccess());

        // Count distinct CAS blobs referenced across v3 + v4
        BackupManagerService service = new BackupManagerService();
        BackupCatalog catalog = service.load(repo, "AuditWorld");
        Set<String> distinctCasBlobs = new HashSet<>();
        for (BackupVersion v : catalog.getVersions()) {
            if (v.isCas()) {
                CasRecipeStore.CasRecipe recipe = CasRecipeStore.readVerified(
                    repo, v.getArchiveName(), v.getRecipeSha256(), new BackupCancellation());
                distinctCasBlobs.addAll(CasRecipeStore.collectReferencedBlobs(recipe));
            }
        }
        assertEquals(3, distinctCasBlobs.size()); // shared.bin + level.dat(v3) + level.dat(v4)

        RepositoryIntegrityAuditor.AuditReport report = service.auditIntegrity(
            repo, "AuditWorld", new BackupCancellation(), ProgressSink.NONE);

        assertTrue(report.isHealthy());
        assertEquals(4, report.getTotalVisibleVersions());
        assertEquals(4, report.getHealthyVersions());
        assertEquals(0, report.getCorruptVersions());
        assertTrue(report.getCorruptVersionIds().isEmpty());
        assertTrue(report.getCorruptPacks().isEmpty());
        assertEquals(distinctCasBlobs.size(), report.getVerifiedBlobs());
        assertEquals(2, report.getVerifiedArchives());
        assertTrue(report.getTotalPacksScanned() >= 1);
        assertTrue(report.getTotalBytesHashed() > 0L);
    }

    @Test
    public void detectsSilentPayloadBitrotInsideValidPackFooterAndIsolatesAffectedVersions()
            throws Exception {
        Path world = temp.newFolder("world-bitrot").toPath();
        Path repo = temp.newFolder("repo-bitrot").toPath();
        BackupRepository backups = new BackupRepository();

        // v1
        Files.write(world.resolve("level.dat"), randomBytes(512, 10L));
        BackupResult v1 = backups.createBackup(world, repo, "BitrotWorld", "Bitrot",
            BackupMode.INCREMENTAL, BackupTrigger.MANUAL, RetentionPolicy.recentOnly(10), 5,
            10_000L, new BackupCancellation(), CompressionProfile.BALANCED, true, false,
            BackupMetadataRequest.none(), ProgressSink.NONE, BackgroundIoLimiter.unlimited());
        assertTrue(v1.isSuccess());

        // v2 with a distinct file whose payload we will flip
        Files.write(world.resolve("level.dat"), randomBytes(512, 11L));
        Files.write(world.resolve("unique-v2.dat"), randomBytes(2048, 12L));
        BackupResult v2 = backups.createBackup(world, repo, "BitrotWorld", "Bitrot",
            BackupMode.INCREMENTAL, BackupTrigger.MANUAL, RetentionPolicy.recentOnly(10), 5,
            20_000L, new BackupCancellation(), CompressionProfile.BALANCED, true, false,
            BackupMetadataRequest.none(), ProgressSink.NONE, BackgroundIoLimiter.unlimited());
        assertTrue(v2.isSuccess());

        // Find the blob for unique-v2.dat and flip 1 byte inside its payload (footer/index stay valid!)
        BackupCatalog catalog = new BackupManagerService().load(repo, "BitrotWorld");
        BackupVersion version2 = catalog.getVersions().get(1);
        CasRecipeStore.CasRecipe recipe2 = CasRecipeStore.readVerified(
            repo, version2.getArchiveName(), version2.getRecipeSha256(), new BackupCancellation());
        String targetSha = recipe2.entries.get("unique-v2.dat").sha256;
        PackStore.PackIndex packIndex = PackStore.openIndex(repo, new BackupCancellation());
        assertTrue(packIndex.getCorruptPacks().isEmpty());
        PackStore.PackLocation loc = packIndex.locate(targetSha);
        assertNotNull(loc);

        Path packPath = repo.resolve(PackStore.PACKS_DIR).resolve(loc.packName);
        try (FileChannel ch = FileChannel.open(packPath, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            ByteBuffer one = ByteBuffer.allocate(1);
            assertEquals(1, ch.read(one, loc.offset));
            one.flip();
            one.put(0, (byte) (one.get(0) ^ 0xFF));
            ch.write(one, loc.offset);
        }

        // Shallow PackStore.openIndex still sees 0 corrupt packs (header/index/footer SHA-256 intact)
        assertTrue(PackStore.openIndex(repo, new BackupCancellation()).getCorruptPacks().isEmpty());

        // Deep integrity audit MUST catch silent payload bitrot!
        RepositoryIntegrityAuditor.AuditReport report = new BackupManagerService().auditIntegrity(
            repo, "BitrotWorld", new BackupCancellation(), ProgressSink.NONE);

        assertFalse(report.isHealthy());
        assertEquals(2, report.getTotalVisibleVersions());
        assertEquals(1, report.getHealthyVersions());
        assertEquals(1, report.getCorruptVersions());
        assertEquals(java.util.Collections.singletonList(v2.getVersionId()), report.getCorruptVersionIds());
        assertEquals(java.util.Collections.singletonList(loc.packName), report.getCorruptPacks());
    }

    @Test
    public void detectsCorruptLegacyZipAndCorruptCasRecipeAndHonorsCancellation() throws Exception {
        Path world = temp.newFolder("world-corrupt").toPath();
        Path repo = temp.newFolder("repo-corrupt").toPath();
        BackupRepository backups = new BackupRepository();

        Files.write(world.resolve("level.dat"), "legacy-v1".getBytes(StandardCharsets.UTF_8));
        BackupResult legacy = backups.createBackup(world, repo, "CorruptWorld", "Corrupt",
            BackupMode.INCREMENTAL, BackupTrigger.MANUAL, RetentionPolicy.recentOnly(10), 5,
            10_000L, new BackupCancellation(), CompressionProfile.BALANCED, false, false,
            BackupMetadataRequest.none(), ProgressSink.NONE, BackgroundIoLimiter.unlimited());
        assertTrue(legacy.isSuccess());

        Files.write(world.resolve("level.dat"), "cas-v2".getBytes(StandardCharsets.UTF_8));
        BackupResult cas = backups.createBackup(world, repo, "CorruptWorld", "Corrupt",
            BackupMode.INCREMENTAL, BackupTrigger.MANUAL, RetentionPolicy.recentOnly(10), 5,
            20_000L, new BackupCancellation(), CompressionProfile.BALANCED, true, false,
            BackupMetadataRequest.none(), ProgressSink.NONE, BackgroundIoLimiter.unlimited());
        assertTrue(cas.isSuccess());

        BackupManagerService service = new BackupManagerService();
        BackupCatalog catalog = service.load(repo, "CorruptWorld");
        // Corrupt both legacy zip and CAS recipe
        Files.write(repo.resolve(catalog.getVersions().get(0).getArchiveName()),
            "corrupted-zip".getBytes(StandardCharsets.UTF_8));
        Files.write(repo.resolve(CasRecipeStore.SNAPSHOTS_DIR)
                .resolve(catalog.getVersions().get(1).getArchiveName()),
            "corrupted-recipe".getBytes(StandardCharsets.UTF_8));

        RepositoryIntegrityAuditor.AuditReport report = service.auditIntegrity(
            repo, "CorruptWorld", new BackupCancellation(), ProgressSink.NONE);
        assertFalse(report.isHealthy());
        assertEquals(2, report.getCorruptVersions());
        assertTrue(report.getCorruptVersionIds().contains(legacy.getVersionId()));
        assertTrue(report.getCorruptVersionIds().contains(cas.getVersionId()));

        // Cancellation check
        BackupCancellation cancelled = new BackupCancellation();
        cancelled.cancel();
        try {
            service.auditIntegrity(repo, "CorruptWorld", cancelled, ProgressSink.NONE);
            fail("Expected cancellation BackupException");
        } catch (BackupException expected) {
            assertEquals("worldbackup.error.cancelled", expected.getTranslationKey());
        }
    }

    @Test
    public void rejectsCasVersionWhoseManifestDiffersFromVerifiedRecipeAndReportsUnrelatedCorruptPack()
            throws Exception {
        Path world = temp.newFolder("world-parity").toPath();
        Path repo = temp.newFolder("repo-parity").toPath();
        BackupRepository backups = new BackupRepository();

        Files.write(world.resolve("level.dat"), randomBytes(512, 31L));
        BackupResult v1 = backups.createBackup(world, repo, "ParityWorld", "Parity",
            BackupMode.INCREMENTAL, BackupTrigger.MANUAL, RetentionPolicy.recentOnly(10), 5,
            10_000L, new BackupCancellation(), CompressionProfile.BALANCED, true, false,
            BackupMetadataRequest.none(), ProgressSink.NONE, BackgroundIoLimiter.unlimited());
        assertTrue(v1.isSuccess());

        // 1) Drop an unrelated corrupt pack into packs/ -> 0 corrupt versions, 1 corrupt pack, !isHealthy()
        Path strayCorruptPack = repo.resolve(PackStore.PACKS_DIR).resolve("pack-zzz-corrupt.wbpk");
        Files.write(strayCorruptPack, "not-a-valid-pack".getBytes(StandardCharsets.UTF_8));
        BackupManagerService service = new BackupManagerService();
        RepositoryIntegrityAuditor.AuditReport unrelated = service.auditIntegrity(
            repo, "ParityWorld", new BackupCancellation(), ProgressSink.NONE);
        assertFalse(unrelated.isHealthy());
        assertEquals(1, unrelated.getHealthyVersions());
        assertEquals(0, unrelated.getCorruptVersions());
        assertEquals(java.util.Collections.singletonList("pack-zzz-corrupt.wbpk"),
            unrelated.getCorruptPacks());
        Files.delete(strayCorruptPack);

        // 2) Mutate catalog manifest file size while keeping recipe + pack blobs valid -> MUST fail parity!
        CatalogStore store = new CatalogStore();
        BackupCatalog catalog = store.load(repo, new BackupCancellation());
        BackupVersion orig = catalog.getVersions().get(0);
        com.rlcmj.worldbackup.core.SnapshotManifest tampered = new com.rlcmj.worldbackup.core.SnapshotManifest();
        com.rlcmj.worldbackup.core.FileFingerprint realFp = orig.getManifest().get("level.dat");
        tampered.put("level.dat", new com.rlcmj.worldbackup.core.FileFingerprint(
            realFp.getSize() + 1L, realFp.getModifiedTimeMillis(), realFp.getSha256()));
        BackupCatalog rewritten = BackupCatalog.empty(catalog.getWorldId(), catalog.getDisplayName(),
            catalog.getFormatVersion());
        rewritten.add(BackupVersion.cas(orig.getId(), orig.getCreatedAt(), orig.getTrigger(),
            orig.getArchiveName(), orig.getOriginalBytes() + 1L,
            orig.getArchiveBytes(), orig.getDurationMillis(), tampered,
            orig.getRecipeSha256(), orig.getSemanticHash()));
        store.save(repo, rewritten, new BackupCancellation());

        RepositoryIntegrityAuditor.AuditReport mismatch = service.auditIntegrity(
            repo, "ParityWorld", new BackupCancellation(), ProgressSink.NONE);
        assertFalse(mismatch.isHealthy());
        assertEquals(0, mismatch.getHealthyVersions());
        assertEquals(1, mismatch.getCorruptVersions());
        assertEquals(java.util.Collections.singletonList(v1.getVersionId()),
            mismatch.getCorruptVersionIds());
    }

    private static byte[] randomBytes(int length, long seed) {
        byte[] data = new byte[length];
        new Random(seed).nextBytes(data);
        return data;
    }
}
