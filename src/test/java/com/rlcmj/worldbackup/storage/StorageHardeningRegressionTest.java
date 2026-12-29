package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupCatalog;
import com.rlcmj.worldbackup.core.BackupException;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class StorageHardeningRegressionTest {
    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void archiveStoreSourceStateRejectsReparseAndNonNumberDos() throws Exception {
        Path root = temp.newFolder("archive-source").toPath().toRealPath();
        Path region = Files.createDirectory(root.resolve("region"));
        Path file = Files.write(region.resolve("r.0.0.mca"), new byte[] { 1, 2, 3 });

        RestoredTreeVerifier.DosAttributeReader flagLeaf = p ->
            p.toAbsolutePath().normalize().equals(file) ? 0x400 : 0;
        BackupException leafErr = assertThrows(BackupException.class,
            () -> ArchiveStore.SourceState.capture(root, "region/r.0.0.mca", flagLeaf));
        assertEquals("worldbackup.error.path_escape", leafErr.getTranslationKey());

        RestoredTreeVerifier.DosAttributeReader flagDir = p ->
            p.toAbsolutePath().normalize().equals(region) ? 0x400 : 0;
        BackupException dirErr = assertThrows(BackupException.class,
            () -> ArchiveStore.SourceState.capture(root, "region/r.0.0.mca", flagDir));
        assertEquals("worldbackup.error.path_escape", dirErr.getTranslationKey());

        BackupException nullErr = assertThrows(BackupException.class,
            () -> ArchiveStore.SourceState.capture(root, "region/r.0.0.mca", p -> null));
        assertEquals("worldbackup.error.path_escape", nullErr.getTranslationKey());

        ArchiveStore.SourceState ok = ArchiveStore.SourceState.capture(
            root, "region/r.0.0.mca", p -> 0);
        ok.verify();
    }

    @Test
    public void atomicFilesCopySafeAndSelfHealRejectReparseAndNonNumberDos() throws Exception {
        Path dir = temp.newFolder("atomic-hardening").toPath().toRealPath();
        Path target = Files.write(dir.resolve("index.json"), "{}".getBytes(StandardCharsets.UTF_8));
        Path backup = Files.write(dir.resolve("index.json.bak"), "{}".getBytes(StandardCharsets.UTF_8));
        Path copied = dir.resolve("copied.json");

        assertThrows(IOException.class,
            () -> AtomicFiles.copySafe(target, copied, p -> 0x400, StandardCopyOption.REPLACE_EXISTING));
        assertThrows(IOException.class,
            () -> AtomicFiles.copySafe(target, copied, p -> null, StandardCopyOption.REPLACE_EXISTING));
        assertFalse(Files.exists(copied, LinkOption.NOFOLLOW_LINKS));

        AtomicFiles.FileOperations nioOps = new AtomicFiles.FileOperations() {
            @Override public void move(Path s, Path t, java.nio.file.CopyOption... o) throws IOException {
                Files.move(s, t, o);
            }
            @Override public void copy(Path s, Path t, java.nio.file.CopyOption... o) throws IOException {
                Files.copy(s, t, o);
            }
            @Override public boolean exists(Path p) {
                return Files.exists(p, LinkOption.NOFOLLOW_LINKS);
            }
            @Override public boolean deleteIfExists(Path p) throws IOException {
                return Files.deleteIfExists(p);
            }
        };

        assertFalse("Must refuse self-heal when backup is flagged as reparse",
            AtomicFiles.trySelfHealIdenticalBackup(target, backup, nioOps,
                p -> p.toAbsolutePath().normalize().equals(backup) ? 0x400 : 0));
        assertTrue(Files.exists(backup, LinkOption.NOFOLLOW_LINKS));

        assertFalse("Must refuse self-heal when dos:attributes returns null",
            AtomicFiles.trySelfHealIdenticalBackup(target, backup, nioOps, p -> null));
        assertTrue(Files.exists(backup, LinkOption.NOFOLLOW_LINKS));

        assertTrue("Identical regular non-reparse files self-heal cleanly",
            AtomicFiles.trySelfHealIdenticalBackup(target, backup, nioOps, p -> 0));
        assertFalse(Files.exists(backup, LinkOption.NOFOLLOW_LINKS));
    }

    @Test
    public void backupManagerServiceFailsClosedOnNullDosAndSkipsReparseInDiskInventory() throws Exception {
        Path repo = temp.newFolder("mgr-dos").toPath().toRealPath();
        BackupCatalog catalog = BackupCatalog.empty("World", "World");
        new CatalogStore().save(repo, catalog);
        Path normalFile = Files.write(repo.resolve("normal.tmp"), new byte[100]);
        Path reparseFile = Files.write(repo.resolve("reparse.tmp"), new byte[500]);

        BackupManagerService nullDosService = new BackupManagerService(
            new CatalogStore(), new RetentionPlanner(), p -> null);
        BackupException loadErr = assertThrows(BackupException.class,
            () -> nullDosService.load(repo, "World"));
        assertEquals("worldbackup.error.path_escape", loadErr.getTranslationKey());

        BackupManagerService flagReparseFile = new BackupManagerService(
            new CatalogStore(), new RetentionPlanner(),
            p -> p.toAbsolutePath().normalize().equals(reparseFile) ? 0x400 : 0);
        RepositoryStorageStats stats = flagReparseFile.measureInitialStorage(
            repo, catalog, new BackupCancellation());
        long indexSize = Files.size(repo.resolve("index.json"));
        assertEquals(indexSize + Files.size(normalFile), stats.getDiskBytes());
        assertEquals(Files.size(normalFile), stats.getReclaimableBytes());
    }

    @Test
    public void newWorldLevelDataRejectsMutationDuringRead() throws Exception {
        Path world = temp.newFolder("mutated-level").toPath().toRealPath();
        Path level = Files.write(world.resolve("level.dat"), new byte[] { 1, 2, 3 });

        NewWorldLevelData.LevelDataCodec mutatingCodec = (in, name, max) -> {
            Files.write(level, new byte[] { 1, 2, 3, 4, 5 });
            return new byte[] { 9, 9, 9 };
        };

        BackupException error = assertThrows(BackupException.class,
            () -> NewWorldLevelData.rename(world, "NewWorld", mutatingCodec, p -> 0));
        assertEquals("worldbackup.error.new_world_level_data", error.getTranslationKey());
    }

    @Test
    public void archivePublisherPublishFileStateRejectsReparseAndNonNumberDos() throws Exception {
        Path dir = temp.newFolder("publish-state").toPath().toRealPath();
        Path archive = Files.write(dir.resolve("sample.zip"), new byte[] { 1, 2, 3 });

        assertThrows(IOException.class,
            () -> ArchivePublisher.PublishFileState.capture(archive, p -> 0x400));
        assertThrows(IOException.class,
            () -> ArchivePublisher.PublishFileState.capture(archive, p -> null));
        assertThrows(IOException.class,
            () -> ArchivePublisher.PublishFileState.capture(archive, p -> "bad"));

        ArchivePublisher.PublishFileState ok = ArchivePublisher.PublishFileState.capture(
            archive, p -> 0);
        ok.verifyUnchanged();

        java.util.concurrent.atomic.AtomicReference<Object> flipFlag =
            new java.util.concurrent.atomic.AtomicReference<>(0);
        ArchivePublisher.PublishFileState flipping = ArchivePublisher.PublishFileState.capture(
            archive, p -> flipFlag.get());
        flipping.verifyUnchanged();
        flipFlag.set(0x400);
        assertThrows(IOException.class, flipping::verifyUnchanged);
        flipFlag.set(null);
        assertThrows(IOException.class, flipping::verifyUnchanged);
        flipFlag.set("bad");
        assertThrows(IOException.class, flipping::verifyUnchanged);

        ArchivePublisher.PublishFileState noDos = ArchivePublisher.PublishFileState.capture(
            archive, p -> { throw new UnsupportedOperationException("no dos"); });
        noDos.verifyUnchanged();
    }

    @Test
    public void snapshotDependencyRejectsReparseAndNonNumberDos() throws Exception {
        Path dir = temp.newFolder("dep-state").toPath().toRealPath();
        Path index = Files.write(dir.resolve("index.json"), "{}".getBytes(StandardCharsets.UTF_8));
        BackupCancellation cancel = new BackupCancellation();

        assertThrows(IOException.class, () -> SnapshotDependency.capture(
            index, cancel, com.rlcmj.worldbackup.core.BackgroundIoLimiter.unlimited(), p -> 0x400));
        assertThrows(IOException.class, () -> SnapshotDependency.capture(
            index, cancel, com.rlcmj.worldbackup.core.BackgroundIoLimiter.unlimited(), p -> null));
        assertThrows(IOException.class, () -> SnapshotDependency.capture(
            index, cancel, com.rlcmj.worldbackup.core.BackgroundIoLimiter.unlimited(), p -> "bad"));

        java.util.concurrent.atomic.AtomicReference<Object> flipFlag =
            new java.util.concurrent.atomic.AtomicReference<>(0);
        SnapshotDependency flipping = SnapshotDependency.capture(
            index, cancel, com.rlcmj.worldbackup.core.BackgroundIoLimiter.unlimited(), p -> flipFlag.get());
        flipping.verify(index, cancel);
        flipFlag.set(0x400);
        assertThrows(IOException.class, () -> flipping.verify(index, cancel));
        flipFlag.set(null);
        assertThrows(IOException.class, () -> flipping.verify(index, cancel));
        flipFlag.set("bad");
        assertThrows(IOException.class, () -> flipping.verify(index, cancel));

        SnapshotDependency ok = SnapshotDependency.capture(
            index, cancel, com.rlcmj.worldbackup.core.BackgroundIoLimiter.unlimited(),
            p -> { throw new UnsupportedOperationException("no dos"); });
        ok.verify(index, cancel);
    }

    @Test
    public void repositoryIntegrityAuditorAndManagerRejectReparseRepoIndexAndArchive() throws Exception {
        Path root = temp.newFolder("audit-reparse").toPath().toRealPath();
        Path missingRepo = root.resolve("missing-repo");
        RepositoryIntegrityAuditor.AuditReport emptyReport = new RepositoryIntegrityAuditor()
            .audit(missingRepo, "World", new BackupCancellation(),
                com.rlcmj.worldbackup.progress.ProgressSink.NONE);
        assertTrue(emptyReport.isHealthy());
        assertEquals(0, emptyReport.getTotalVisibleVersions());

        Path repo = Files.createDirectory(root.resolve("repo"));
        Path source = Files.createDirectory(root.resolve("source"));
        Files.write(source.resolve("level.dat"), new byte[] { 1, 2, 3 });
        String archiveName = "20261229-120000-000-abcdef01-full.zip";
        com.rlcmj.worldbackup.core.SnapshotManifest manifest = new SnapshotScanner()
            .scan(source, null, null, new BackupCancellation());
        new ArchiveStore().write(repo, archiveName, source, manifest,
            java.util.Collections.singletonList("level.dat"), java.util.Collections.emptyList(),
            new BackupCancellation());
        BackupCatalog catalog = BackupCatalog.empty("World", "World");
        catalog.add(new com.rlcmj.worldbackup.core.BackupVersion(
            "v1", 1000L, com.rlcmj.worldbackup.core.BackupTrigger.MANUAL,
            com.rlcmj.worldbackup.core.BackupMode.FULL, archiveName, null, null, true,
            3L, Files.size(repo.resolve(archiveName)), 10L, manifest,
            java.util.Collections.singletonList("level.dat"), java.util.Collections.emptyList()));
        new CatalogStore().save(repo, catalog);
        Path index = repo.resolve("index.json");
        Path archive = repo.resolve(archiveName);

        RepositoryIntegrityAuditor flagRepo = new RepositoryIntegrityAuditor(
            new CatalogStore(), new ArchiveStore(),
            p -> p.toAbsolutePath().normalize().equals(repo) ? 0x400 : 0);
        BackupException repoErr = assertThrows(BackupException.class,
            () -> flagRepo.audit(repo, "World", new BackupCancellation(),
                com.rlcmj.worldbackup.progress.ProgressSink.NONE));
        assertEquals("worldbackup.error.path_escape", repoErr.getTranslationKey());

        RepositoryIntegrityAuditor flagIndex = new RepositoryIntegrityAuditor(
            new CatalogStore(), new ArchiveStore(),
            p -> p.toAbsolutePath().normalize().equals(index) ? 0x400 : 0);
        BackupException indexErr = assertThrows(BackupException.class,
            () -> flagIndex.audit(repo, "World", new BackupCancellation(),
                com.rlcmj.worldbackup.progress.ProgressSink.NONE));
        assertEquals("worldbackup.error.path_escape", indexErr.getTranslationKey());

        RepositoryIntegrityAuditor flagArchive = new RepositoryIntegrityAuditor(
            new CatalogStore(), new ArchiveStore(),
            p -> p.toAbsolutePath().normalize().equals(archive) ? 0x400 : 0);
        RepositoryIntegrityAuditor.AuditReport archiveReport = flagArchive.audit(
            repo, "World", new BackupCancellation(),
            com.rlcmj.worldbackup.progress.ProgressSink.NONE);
        assertFalse("Reparse legacy archive must be marked corrupt by auditor", archiveReport.isHealthy());
        assertEquals(java.util.Collections.singletonList("v1"), archiveReport.getCorruptVersionIds());

        // BackupManagerService forwards dosReader to auditIntegrity and fails closed in compact/storage
        BackupManagerService nullDosManager = new BackupManagerService(
            new CatalogStore(), new RetentionPlanner(), p -> null);
        BackupException mgrAuditErr = assertThrows(BackupException.class,
            () -> nullDosManager.auditIntegrity(repo, "World", new BackupCancellation(),
                com.rlcmj.worldbackup.progress.ProgressSink.NONE));
        assertEquals("worldbackup.error.path_escape", mgrAuditErr.getTranslationKey());
        BackupException mgrCompactErr = assertThrows(BackupException.class,
            () -> nullDosManager.compact(repo, "World"));
        assertEquals("worldbackup.error.path_escape", mgrCompactErr.getTranslationKey());
    }
}
