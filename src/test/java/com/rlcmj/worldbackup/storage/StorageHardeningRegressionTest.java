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
}
