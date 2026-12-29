package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackupException;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class RestoreStagingStoreTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void listsAndDeletesAllRestoreStagingEntriesAndCleansEmptyRoot() throws Exception {
        Path game = temp.newFolder("game").toPath();
        Path stagingRoot = Files.createDirectories(game.resolve("saves/.worldbackup-restore"));
        Path first = Files.createDirectories(stagingRoot.resolve("restore-100"));
        Files.write(first.resolve("level.dat"), "data".getBytes(StandardCharsets.UTF_8));
        Path second = Files.createDirectories(stagingRoot.resolve("restore-200"));
        Path nested = Files.createDirectories(second.resolve("region"));
        Files.write(nested.resolve("r.0.0.mca"), "region".getBytes(StandardCharsets.UTF_8));

        RestoreStagingStore store = new RestoreStagingStore();
        List<Path> listed = store.list(game);
        assertEquals(2, listed.size());
        assertEquals("restore-200", listed.get(0).getFileName().toString());
        assertEquals("restore-100", listed.get(1).getFileName().toString());

        int deleted = store.deleteAll(game);
        assertEquals(2, deleted);
        assertFalse(Files.exists(first));
        assertFalse(Files.exists(second));
        assertFalse(Files.exists(stagingRoot));
        assertTrue(store.list(game).isEmpty());
    }

    @Test
    public void ignoresNonRestoreNamesAndRejectsTraversalOrInvalidDeleteNames() throws Exception {
        Path game = temp.newFolder("game-invalid").toPath();
        Path stagingRoot = Files.createDirectories(game.resolve("saves/.worldbackup-restore"));
        Path foreign = Files.createDirectories(stagingRoot.resolve("keep-me"));
        Path valid = Files.createDirectories(stagingRoot.resolve("restore-abc"));

        RestoreStagingStore store = new RestoreStagingStore();
        assertEquals(1, store.list(game).size());
        assertThrows(BackupException.class, () -> store.delete(game, "keep-me"));
        assertThrows(BackupException.class, () -> store.delete(game, "../saves"));
        assertThrows(BackupException.class, () -> store.delete(game, ".deleting-restore-abc"));

        assertEquals(1, store.deleteAll(game));
        assertFalse(Files.exists(valid));
        assertTrue("Non-restore sibling must remain untouched", Files.isDirectory(foreign));
        assertTrue("Non-empty root must remain when unrelated files exist", Files.isDirectory(stagingRoot));
    }

    @Test
    public void refusesSymlinkOrWindowsReparsePointInsideStagingTree() throws Exception {
        Path game = temp.newFolder("game-link").toPath();
        Path outside = temp.newFolder("outside").toPath();
        Path canary = Files.write(outside.resolve("canary.dat"), "safe".getBytes(StandardCharsets.UTF_8));
        Path stagingRoot = Files.createDirectories(game.resolve("saves/.worldbackup-restore"));
        Path entry = Files.createDirectories(stagingRoot.resolve("restore-link"));
        try {
            Files.createSymbolicLink(entry.resolve("escape"), outside);
        } catch (IOException | UnsupportedOperationException | SecurityException unavailable) {
            Assume.assumeNoException("Symbolic links are unavailable", unavailable);
        }

        RestoreStagingStore store = new RestoreStagingStore();
        BackupException error = assertThrows(BackupException.class,
            () -> store.delete(game, "restore-link"));
        assertEquals("worldbackup.error.path_escape", error.getTranslationKey());
        assertTrue(Files.exists(canary));

        Path reparseEntry = Files.createDirectories(stagingRoot.resolve("restore-reparse"));
        RestoreStagingStore reparseStore = new RestoreStagingStore(
            path -> path.equals(reparseEntry) ? 0x400 : 0, () -> "fixed-id");
        BackupException reparseError = assertThrows(BackupException.class,
            () -> reparseStore.delete(game, "restore-reparse"));
        assertEquals("worldbackup.error.path_escape", reparseError.getTranslationKey());
    }

    @Test
    public void failsClosedWhenDosAttributeProbeThrowsIoExceptionOrReturnsLongFlags() throws Exception {
        Path game = temp.newFolder("game-dos-fail").toPath();
        Path stagingRoot = Files.createDirectories(game.resolve("saves/.worldbackup-restore"));
        Path entry = Files.createDirectories(stagingRoot.resolve("restore-io"));

        RestoreStagingStore ioFailStore = new RestoreStagingStore(
            path -> { throw new IOException("attribute read failed"); }, () -> "fixed-id");
        BackupException listErr = assertThrows(BackupException.class, () -> ioFailStore.list(game));
        assertEquals("worldbackup.error.path_escape", listErr.getTranslationKey());
        BackupException delErr = assertThrows(BackupException.class,
            () -> ioFailStore.delete(game, "restore-io"));
        assertEquals("worldbackup.error.path_escape", delErr.getTranslationKey());

        RestoreStagingStore longFlagStore = new RestoreStagingStore(
            path -> path.equals(entry) ? Long.valueOf(0x400L) : Long.valueOf(0L), () -> "fixed-id");
        BackupException longErr = assertThrows(BackupException.class,
            () -> longFlagStore.delete(game, "restore-io"));
        assertEquals("worldbackup.error.path_escape", longErr.getTranslationKey());

        // Null or non-Number DOS attribute result MUST also fail closed
        RestoreStagingStore nullAttrStore = new RestoreStagingStore(path -> null, () -> "fixed-id");
        BackupException nullErr = assertThrows(BackupException.class, () -> nullAttrStore.list(game));
        assertEquals("worldbackup.error.path_escape", nullErr.getTranslationKey());

        // PackCompactor.deleteRegularQuietly rejects non-direct children & directories
        Path outsideDir = temp.newFolder("compactor-outside").toPath().toRealPath();
        Path expectedDir = temp.newFolder("compactor-expected").toPath().toRealPath();
        Path outsideFile = Files.write(outsideDir.resolve("keep.wbpk"), new byte[] { 1, 2, 3 });
        Path insideFile = Files.write(expectedDir.resolve("drop.wbpk"), new byte[] { 1, 2, 3 });
        assertFalse(PackCompactor.deleteRegularQuietly(expectedDir, outsideFile));
        assertTrue(Files.exists(outsideFile));
        assertTrue(PackCompactor.deleteRegularQuietly(expectedDir, insideFile));
        assertFalse(Files.exists(insideFile));
    }
}
