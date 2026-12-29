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
import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTTagCompound;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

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

        byte[] levelV1 = validLevelDatBytes("UndoWorld-v1");
        byte[] levelPreRestore = validLevelDatBytes("UndoWorld-pre-restore");

        // 1) Create v1 backup ("old state")
        Files.write(world.resolve("level.dat"), levelV1);
        Files.createDirectories(world.resolve("region"));
        Files.write(world.resolve("region/r.0.0.mca"), "region-v1".getBytes(StandardCharsets.UTF_8));
        BackupRepository backups = new BackupRepository();
        BackupResult v1 = backups.createBackup(world, repo, "UndoWorld", "Undo",
            BackupMode.INCREMENTAL, BackupTrigger.MANUAL, RetentionPolicy.recentOnly(5), 5,
            10_000L, new BackupCancellation(), CompressionProfile.BALANCED, true, false,
            BackupMetadataRequest.none(), ProgressSink.NONE, BackgroundIoLimiter.unlimited());
        assertTrue(v1.isSuccess());

        // 2) Mutate world ("new state" player wants to recover later!)
        Files.write(world.resolve("level.dat"), levelPreRestore);
        Files.write(world.resolve("region/r.0.0.mca"), "region-pre-restore".getBytes(StandardCharsets.UTF_8));
        Files.write(world.resolve("progress.dat"), "diamond-base".getBytes(StandardCharsets.UTF_8));

        // 3) Restore v1 -> moves "new state" into restore-safety/UndoWorld-<ts>
        new BackupRestorer().restore(gameDir, savesDir, "UndoWorld", repo, v1.getVersionId());
        assertArrayEquals(levelV1, Files.readAllBytes(world.resolve("level.dat")));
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
        assertArrayEquals(levelPreRestore, Files.readAllBytes(world.resolve("level.dat")));
        assertEquals("region-pre-restore",
            new String(Files.readAllBytes(world.resolve("region/r.0.0.mca")), StandardCharsets.UTF_8));
        assertEquals("diamond-base",
            new String(Files.readAllBytes(world.resolve("progress.dat")), StandardCharsets.UTF_8));

        // Original safety copy is preserved AND the replaced v1 world is protected in a 2nd safety copy!
        List<Path> copiesAfter = safetyStore.list(gameDir, "UndoWorld");
        assertEquals(2, copiesAfter.size());
        assertTrue(Files.isDirectory(gameDir.resolve("restore-safety").resolve(safetyCopyName)));
        assertNoTempLeftovers(gameDir.resolve("worldbackup-tmp"));
    }

    @Test
    public void restoresSafetyCopyIntoMissingSavesFolderCleanly() throws Exception {
        Path gameDir = temp.newFolder("game-safety-missing-world").toPath();
        Path savesDir = Files.createDirectories(gameDir.resolve("saves"));
        Path safetyRoot = Files.createDirectories(gameDir.resolve("restore-safety"));
        Path copy = Files.createDirectories(safetyRoot.resolve("DeletedWorld-20261229-120000-000"));
        byte[] levelBytes = validLevelDatBytes("DeletedWorld");
        Files.write(copy.resolve("level.dat"), levelBytes);

        SafetyCopyStore store = new SafetyCopyStore();
        Path restored = store.restore(gameDir, savesDir, "DeletedWorld", null,
            "DeletedWorld-20261229-120000-000", ProgressSink.NONE);
        assertTrue(Files.isDirectory(restored));
        assertArrayEquals(levelBytes, Files.readAllBytes(restored.resolve("level.dat")));
        assertNoTempLeftovers(gameDir.resolve("worldbackup-tmp"));
    }

    @Test
    public void rejectsInvalidLevelDatInvalidNamesAndWindowsReparsePoints() throws Exception {
        Path gameDir = temp.newFolder("game-safety-invalid").toPath();
        Path savesDir = Files.createDirectories(gameDir.resolve("saves"));
        Path safetyRoot = Files.createDirectories(gameDir.resolve("restore-safety"));
        Path copy = Files.createDirectories(safetyRoot.resolve("BadWorld-20261229-120000-000"));
        Files.write(copy.resolve("note.txt"), "no-level-dat".getBytes(StandardCharsets.UTF_8));

        SafetyCopyStore store = new SafetyCopyStore();
        // 1) Missing level.dat -> worldbackup.error.safety_level_data
        try {
            store.restore(gameDir, savesDir, "BadWorld", null,
                "BadWorld-20261229-120000-000", ProgressSink.NONE);
            fail("Expected missing level.dat rejection");
        } catch (BackupException expected) {
            assertEquals("worldbackup.error.safety_level_data", expected.getTranslationKey());
        }

        // 2) Corrupt (non-gzip) level.dat -> worldbackup.error.safety_level_data
        Files.write(copy.resolve("level.dat"), "corrupt-not-nbt".getBytes(StandardCharsets.UTF_8));
        try {
            store.restore(gameDir, savesDir, "BadWorld", null,
                "BadWorld-20261229-120000-000", ProgressSink.NONE);
            fail("Expected corrupt level.dat rejection");
        } catch (BackupException expected) {
            assertEquals("worldbackup.error.safety_level_data", expected.getTranslationKey());
        }

        // 3) Invalid safety copy name (wrong world prefix & impossible timestamp & traversal)
        for (String badName : new String[] {
                "OtherWorld-20261229-120000-000",
                "BadWorld-20260230-120000-000",
                "..\\BadWorld-20261229-120000-000" }) {
            try {
                store.restore(gameDir, savesDir, "BadWorld", null, badName, ProgressSink.NONE);
                fail("Expected path_escape for " + badName);
            } catch (BackupException expected) {
                assertEquals("worldbackup.error.path_escape", expected.getTranslationKey());
            }
        }

        // 4) Windows 0x400 reparse point inside safety copy rejected!
        Files.write(copy.resolve("level.dat"), validLevelDatBytes("BadWorld"));
        Path targetFile = copy.resolve("note.txt").toAbsolutePath().normalize();
        SafetyCopyStore reparseStore = new SafetyCopyStore(
            path -> path.toAbsolutePath().normalize().equals(targetFile) ? 0x400 : 0);
        try {
            reparseStore.restore(gameDir, savesDir, "BadWorld", null,
                "BadWorld-20261229-120000-000", ProgressSink.NONE);
            fail("Expected path_escape on reparse point");
        } catch (BackupException expected) {
            assertEquals("worldbackup.error.path_escape", expected.getTranslationKey());
        }
    }

    @Test
    public void rollsBackOnSwapFailureAndPreservesTemporaryOnRollbackFailure() throws Exception {
        // 1) Swap fails moving staged temp into saves/<world> -> automatic rollback restores original & deletes temp
        Path gameDir1 = temp.newFolder("game-swap-rollback").toPath();
        Path savesDir1 = Files.createDirectories(gameDir1.resolve("saves"));
        Path world1 = Files.createDirectories(savesDir1.resolve("RollWorld"));
        byte[] origLevel = validLevelDatBytes("Original");
        byte[] copyLevel = validLevelDatBytes("SafetyCopy");
        Files.write(world1.resolve("level.dat"), origLevel);
        Path safety1 = Files.createDirectories(gameDir1.resolve("restore-safety/RollWorld-20261229-120000-000"));
        Files.write(safety1.resolve("level.dat"), copyLevel);

        AtomicInteger moveCount1 = new AtomicInteger();
        SafetyCopyStore rollbackOkStore = new SafetyCopyStore(
            path -> 0, target -> { }, () -> UUID.randomUUID().toString(),
            (src, dst, opts) -> {
                int call = moveCount1.incrementAndGet();
                if (call == 2) {
                    throw new IOException("simulated promote failure");
                }
                Files.move(src, dst, opts);
            }, System::currentTimeMillis);
        try {
            rollbackOkStore.restore(gameDir1, savesDir1, "RollWorld", null,
                "RollWorld-20261229-120000-000", ProgressSink.NONE);
            fail("Expected restore_swap failure");
        } catch (BackupException expected) {
            assertEquals("worldbackup.error.restore_swap", expected.getTranslationKey());
        }
        assertArrayEquals("Original world must be rolled back intact",
            origLevel, Files.readAllBytes(world1.resolve("level.dat")));
        assertNoTempLeftovers(gameDir1.resolve("worldbackup-tmp"));

        // 2) Both promote AND rollback move fail -> worldbackup.error.restore_rollback MUST preserve temporary!
        Path gameDir2 = temp.newFolder("game-catastrophic-rollback").toPath();
        Path savesDir2 = Files.createDirectories(gameDir2.resolve("saves"));
        Path world2 = Files.createDirectories(savesDir2.resolve("CatWorld"));
        Files.write(world2.resolve("level.dat"), origLevel);
        Path safety2 = Files.createDirectories(gameDir2.resolve("restore-safety/CatWorld-20261229-120000-000"));
        Files.write(safety2.resolve("level.dat"), copyLevel);

        AtomicInteger moveCount2 = new AtomicInteger();
        SafetyCopyStore rollbackFailStore = new SafetyCopyStore(
            path -> 0, target -> { }, () -> UUID.randomUUID().toString(),
            (src, dst, opts) -> {
                int call = moveCount2.incrementAndGet();
                if (call >= 2) {
                    throw new IOException("simulated promote & rollback failure #" + call);
                }
                Files.move(src, dst, opts);
            }, System::currentTimeMillis);
        try {
            rollbackFailStore.restore(gameDir2, savesDir2, "CatWorld", null,
                "CatWorld-20261229-120000-000", ProgressSink.NONE);
            fail("Expected restore_rollback failure");
        } catch (BackupException expected) {
            assertEquals("worldbackup.error.restore_rollback", expected.getTranslationKey());
            assertTrue("Expected verified recovery path argument", expected.getArguments().length >= 1);
            Path recoveryPath = Paths.get(String.valueOf(expected.getArguments()[0]));
            assertTrue("Verified recovery path MUST remain on disk: " + recoveryPath,
                Files.isDirectory(recoveryPath));
            assertArrayEquals(copyLevel, Files.readAllBytes(recoveryPath.resolve("level.dat")));
        }
    }

    private static byte[] validLevelDatBytes(String levelName) throws IOException {
        NBTTagCompound data = new NBTTagCompound();
        data.setString("LevelName", levelName);
        NBTTagCompound root = new NBTTagCompound();
        root.setTag("Data", data);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        CompressedStreamTools.writeCompressed(root, out);
        return out.toByteArray();
    }

    private static void assertNoTempLeftovers(Path tmpRoot) throws IOException {
        if (!Files.exists(tmpRoot)) return;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(tmpRoot)) {
            assertFalse("Expected no temp staging directories left behind", stream.iterator().hasNext());
        }
    }
}
