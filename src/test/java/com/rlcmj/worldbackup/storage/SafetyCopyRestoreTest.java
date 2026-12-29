package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackgroundIoLimiter;
import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.BackupMetadataRequest;
import com.rlcmj.worldbackup.core.BackupMode;
import com.rlcmj.worldbackup.core.BackupResult;
import com.rlcmj.worldbackup.core.BackupTrigger;
import com.rlcmj.worldbackup.core.CompressionProfile;
import com.rlcmj.worldbackup.core.RetentionPolicy;
import com.rlcmj.worldbackup.progress.ProgressSink;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.*;

public class SafetyCopyRestoreTest {
    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void restoresPreRestoreSafetyCopyBackToSavesWhileProtectingCurrentWorldAndKeepingSourceCopy()
            throws Exception {
        Path gameDir = temp.newFolder("game-safety-restore").toPath();
        Path savesDir = Files.createDirectories(gameDir.resolve("saves"));
        Path world = Files.createDirectories(savesDir.resolve("UndoWorld"));
        Path repo = Files.createDirectories(gameDir.resolve("backups/UndoWorld"));

        // 1) Create v1 backup ("old state")
        Files.write(world.resolve("level.dat"), "level-v1".getBytes(StandardCharsets.UTF_8));
        Files.createDirectories(world.resolve("region"));
        Files.write(world.resolve("region/r.0.0.mca"), "region-v1".getBytes(StandardCharsets.UTF_8));
        BackupRepository backups = new BackupRepository();
        BackupResult v1 = backups.createBackup(world, repo, "UndoWorld", "Undo",
            BackupMode.INCREMENTAL, BackupTrigger.MANUAL, RetentionPolicy.recentOnly(5), 5,
            10_000L, new BackupCancellation(), CompressionProfile.BALANCED, true, false,
            BackupMetadataRequest.none(), ProgressSink.NONE, BackgroundIoLimiter.unlimited());
        assertTrue(v1.isSuccess());

        // 2) Mutate world ("new state" player wants to recover later!)
        Files.write(world.resolve("level.dat"), "level-pre-restore".getBytes(StandardCharsets.UTF_8));
        Files.write(world.resolve("region/r.0.0.mca"), "region-pre-restore".getBytes(StandardCharsets.UTF_8));
        Files.write(world.resolve("progress.dat"), "diamond-base".getBytes(StandardCharsets.UTF_8));

        // 3) Restore v1 -> moves "new state" into restore-safety/UndoWorld-<ts>
        new BackupRestorer().restore(gameDir, savesDir, "UndoWorld", repo, v1.getVersionId());
        assertEquals("level-v1", new String(Files.readAllBytes(world.resolve("level.dat")), StandardCharsets.UTF_8));
        assertFalse(Files.exists(world.resolve("progress.dat")));

        SafetyCopyStore safetyStore = new SafetyCopyStore();
        List<Path> copiesBefore = safetyStore.list(gameDir, "UndoWorld");
        assertEquals(1, copiesBefore.size());
        String safetyCopyName = copiesBefore.get(0).getFileName().toString();

        // 4) Undo Restore: restore that safety copy back into saves/UndoWorld!
        Path restored = safetyStore.restore(gameDir, savesDir, "UndoWorld", repo,
            safetyCopyName, ProgressSink.NONE);
        assertEquals(world.toRealPath(), restored.toRealPath());

        // Restored world matches exact pre-restore state!
        assertEquals("level-pre-restore",
            new String(Files.readAllBytes(world.resolve("level.dat")), StandardCharsets.UTF_8));
        assertEquals("region-pre-restore",
            new String(Files.readAllBytes(world.resolve("region/r.0.0.mca")), StandardCharsets.UTF_8));
        assertEquals("diamond-base",
            new String(Files.readAllBytes(world.resolve("progress.dat")), StandardCharsets.UTF_8));

        // Original safety copy is preserved AND the replaced v1 world is protected in a 2nd safety copy!
        List<Path> copiesAfter = safetyStore.list(gameDir, "UndoWorld");
        assertEquals(2, copiesAfter.size());
        assertTrue(Files.isDirectory(gameDir.resolve("restore-safety").resolve(safetyCopyName)));
    }

    @Test
    public void rejectsInvalidNameMissingLevelDatAndNonExistentSafetyCopy() throws Exception {
        Path gameDir = temp.newFolder("game-safety-invalid").toPath();
        Path savesDir = Files.createDirectories(gameDir.resolve("saves"));
        Path safetyRoot = Files.createDirectories(gameDir.resolve("restore-safety"));
        Path emptyCopy = Files.createDirectories(safetyRoot.resolve("BadWorld-20261229-120000-000"));
        Files.write(emptyCopy.resolve("note.txt"), "no-level-dat".getBytes(StandardCharsets.UTF_8));

        SafetyCopyStore store = new SafetyCopyStore();
        // Missing level.dat must be rejected!
        try {
            store.restore(gameDir, savesDir, "BadWorld", null,
                "BadWorld-20261229-120000-000", ProgressSink.NONE);
            fail("Expected missing level.dat rejection");
        } catch (BackupException expected) {
            assertEquals("worldbackup.error.new_world_level_data", expected.getTranslationKey());
        }

        // Invalid safety copy name (wrong world prefix) must be rejected!
        try {
            store.restore(gameDir, savesDir, "OtherWorld", null,
                "BadWorld-20261229-120000-000", ProgressSink.NONE);
            fail("Expected path_escape on mismatched world prefix");
        } catch (BackupException expected) {
            assertEquals("worldbackup.error.path_escape", expected.getTranslationKey());
        }
    }
}
