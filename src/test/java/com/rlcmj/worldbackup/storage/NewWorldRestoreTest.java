package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupCatalog;
import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.BackupMode;
import com.rlcmj.worldbackup.core.BackupTrigger;
import com.rlcmj.worldbackup.core.BackupVersion;
import com.rlcmj.worldbackup.core.FileFingerprint;
import com.rlcmj.worldbackup.core.SnapshotManifest;
import com.rlcmj.worldbackup.progress.ProgressSink;
import com.rlcmj.worldbackup.progress.ProgressStage;
import com.rlcmj.worldbackup.progress.ProgressStep;
import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTTagCompound;
import org.junit.Rule;
import org.junit.Before;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

public class NewWorldRestoreTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder();

    @Before public void useSupportedWindowsProvider() {
        assumeTrue("Windows no-replace directory publication",
            "sun.nio.fs.WindowsFileSystemProvider".equals(
                folder.getRoot().toPath().getFileSystem().provider().getClass().getName()));
    }

    @Test
    public void restoresIncrementalSnapshotWithNewDisplayNameAndKeepsOriginal() throws Exception {
        Fixture fixture = new Fixture();
        byte[] archive = Files.readAllBytes(fixture.repository.resolve("target.zip"));
        List<ProgressStage> stages = new ArrayList<>();
        Path destination = fixture.saves.resolve("探索 🌳");
        Path restored = fixture.restore("探索 🌳", (stage, unit, total) -> {
            stages.add(stage);
            if (stage == ProgressStage.RESTORE_PUBLISH_NEW) {
                assertFalse(Files.exists(destination));
                assertFalse(Files.exists(fixture.stagingRoot.resolve("level.dat")));
                assertFalse(Files.exists(fixture.stagingRoot.resolve("level.dat_old")));
            }
            if (stage == ProgressStage.RESTORE_VERIFY_FINAL) {
                assertTrue(Files.isRegularFile(destination.resolve("level.dat")));
                assertTrue(Files.isRegularFile(destination.resolve("level.dat_old")));
                assertTrue(Files.isRegularFile(destination.resolve("region/r.0.0.mca")));
            }
            return ProgressStep.NONE;
        });

        assertEquals(fixture.saves.resolve("探索 🌳"), restored);
        NBTTagCompound level;
        try (InputStream input = Files.newInputStream(restored.resolve("level.dat"))) {
            level = CompressedStreamTools.readCompressed(input);
        }
        assertEquals("探索 🌳", level.getCompoundTag("Data").getString("LevelName"));
        assertEquals(19133, level.getCompoundTag("Data").getInteger("version"));
        assertEquals(123L, level.getCompoundTag("Data").getLong("RandomSeed"));
        assertEquals("forge marker", level.getCompoundTag("FML").getString("marker"));
        assertArrayEquals(fixture.oldLevel, Files.readAllBytes(restored.resolve("level.dat_old")));
        assertArrayEquals(bytes("target region"), Files.readAllBytes(restored.resolve("region/r.0.0.mca")));
        assertFalse(Files.exists(restored.resolve("session.lock")));
        assertArrayEquals(archive, Files.readAllBytes(fixture.repository.resolve("target.zip")));
        assertTrue(stages.indexOf(ProgressStage.RESTORE_VERIFY_TEMP)
            < stages.indexOf(ProgressStage.RESTORE_PUBLISH_NEW));
        assertTrue(stages.indexOf(ProgressStage.RESTORE_PUBLISH_NEW)
            < stages.indexOf(ProgressStage.RESTORE_VERIFY_FINAL));
        fixture.assertOriginalPreserved();
        fixture.assertScratchCount(0);
    }

    @Test
    public void rejectsUnsafeNamesAndAnExistingCaseInsensitiveMatch() throws Exception {
        Fixture fixture = new Fixture();
        for (String invalid : Arrays.asList("", " ", "..", "../Outside", "A\\B",
                "C:outside", "con.world", "COM¹", "LPT².txt", "A.", "A ", "A\uD800", "\uDC00A",
                "bad\u202Ename", "A§b", ".WorldBackup-Restore",
                String.join("", Collections.nCopies(61, "🌳")))) {
            BackupException problem = assertThrows(BackupException.class,
                () -> fixture.restore(invalid, ProgressSink.NONE));
            assertEquals("worldbackup.error.new_world_name", problem.getTranslationKey());
            assertEquals(0, problem.getArguments().length);
        }
        BackupException duplicate = assertThrows(BackupException.class,
            () -> fixture.restore("world1", ProgressSink.NONE));
        assertEquals("worldbackup.error.new_world_exists", duplicate.getTranslationKey());
        assertArrayEquals(new Object[] {"world1"}, duplicate.getArguments());
        fixture.assertOriginalPreserved();
        fixture.assertScratchCount(0);
    }

    @Test
    public void preservesAnEmptyDestinationCreatedAtPublishTimeAndSupportsRetry() throws Exception {
        Fixture fixture = new Fixture();
        Path race = fixture.saves.resolve("Race");
        BackupException duplicate = assertThrows(BackupException.class,
            () -> fixture.restore("Race", (stage, unit, total) -> {
                if (stage == ProgressStage.RESTORE_PUBLISH_NEW) {
                    try {
                        Files.createDirectory(race);
                    } catch (Exception failure) {
                        throw new AssertionError(failure);
                    }
                }
                return ProgressStep.NONE;
            }));
        assertEquals("worldbackup.error.new_world_exists", duplicate.getTranslationKey());
        try (Stream<Path> children = Files.list(race)) {
            assertEquals(0, children.count());
        }
        assertTrue(Files.isDirectory(fixture.restore("Renamed", ProgressSink.NONE)));
        fixture.assertOriginalPreserved();
        fixture.assertScratchCount(1);
    }

    @Test
    public void corruptArchiveCannotPublishOrModifyOriginal() throws Exception {
        Fixture fixture = new Fixture();
        Files.write(fixture.repository.resolve("base.zip"), bytes("not an archive"));
        assertThrows(BackupException.class, () -> fixture.restore("New", ProgressSink.NONE));
        assertFalse(Files.exists(fixture.saves.resolve("New")));
        fixture.assertOriginalPreserved();
        fixture.assertScratchCount(0);
    }

    @Test
    public void malformedLevelDataCannotPublishOrModifyOriginal() throws Exception {
        Fixture fixture = new Fixture(false);
        BackupException error = assertThrows(BackupException.class,
            () -> fixture.restore("New", ProgressSink.NONE));
        assertEquals("worldbackup.error.new_world_level_data", error.getTranslationKey());
        assertFalse(Files.exists(fixture.saves.resolve("New")));
        fixture.assertOriginalPreserved();
        fixture.assertScratchCount(1);
    }

    @Test
    public void rejectsLevelDataWithNoWorldListCompatibleVersion() throws Exception {
        Fixture fixture = new Fixture(true, 0);
        BackupException error = assertThrows(BackupException.class,
            () -> fixture.restore("New", ProgressSink.NONE));
        assertEquals("worldbackup.error.new_world_level_data", error.getTranslationKey());
        assertFalse(Files.exists(fixture.saves.resolve("New")));
        fixture.assertOriginalPreserved();
        fixture.assertScratchCount(1);
    }

    @Test
    public void corruptedStagingAndForeignScratchAreRetainedWithoutPublishing() throws Exception {
        Fixture fixture = new Fixture();
        Path destination = fixture.saves.resolve("New");
        BackupException error = assertThrows(BackupException.class, () -> fixture.restore("New",
            (stage, unit, total) -> {
                if (stage == ProgressStage.RESTORE_PUBLISH_NEW) {
                    assertFalse(Files.exists(destination));
                    try {
                        Files.write(fixture.scratch().resolve("region/r.0.0.mca"), bytes("tampered"));
                        Files.write(fixture.scratch().resolve("foreign.dat"), bytes("foreign"));
                    } catch (Exception failure) {
                        throw new AssertionError(failure);
                    }
                }
                return ProgressStep.NONE;
            }));
        assertEquals("worldbackup.error.restore_verify", error.getTranslationKey());
        assertFalse(Files.exists(destination));
        assertArrayEquals(bytes("foreign"), Files.readAllBytes(fixture.scratch().resolve("foreign.dat")));
        fixture.assertOriginalPreserved();
        fixture.assertScratchCount(1);
    }

    @Test
    public void verifiesOriginalStagedLevelBeforeEditingItsName() throws Exception {
        Fixture fixture = new Fixture();
        BackupException error = assertThrows(BackupException.class,
            () -> fixture.restore("New", (stage, unit, total) -> {
                if (stage == ProgressStage.RESTORE_VERIFY_TEMP) {
                    try {
                        fixture.writeLevel(fixture.scratch().resolve("level.dat"), "Tampered");
                    } catch (Exception failure) {
                        throw new AssertionError(failure);
                    }
                }
                return ProgressStep.NONE;
            }));
        assertEquals("worldbackup.error.restore_verify", error.getTranslationKey());
        assertFalse(Files.exists(fixture.saves.resolve("New")));
        fixture.assertOriginalPreserved();
        fixture.assertScratchCount(1);
    }

    @Test
    public void finalVerificationFailurePreservesForeignFilesInClaimedDestination() throws Exception {
        Fixture fixture = new Fixture();
        Path destination = fixture.saves.resolve("New");
        BackupException error = assertThrows(BackupException.class,
            () -> fixture.restore("New", (stage, unit, total) -> {
                if (stage == ProgressStage.RESTORE_VERIFY_FINAL) {
                    try {
                        Files.write(destination.resolve("foreign.dat"), bytes("foreign"));
                    } catch (Exception failure) {
                        throw new AssertionError(failure);
                    }
                }
                return ProgressStep.NONE;
            }));
        assertEquals("worldbackup.error.new_world_publish_verify", error.getTranslationKey());
        assertArrayEquals(new Object[] {destination.toString()}, error.getArguments());
        assertArrayEquals(bytes("foreign"), Files.readAllBytes(destination.resolve("foreign.dat")));
        assertTrue(Files.exists(destination.resolve("level.dat")));
        assertTrue(Files.exists(destination.resolve("region")));
        fixture.assertOriginalPreserved();
        fixture.assertScratchCount(0);
    }

    @Test
    public void rollbackDoesNotRemoveAReplacementDestination() throws Exception {
        Fixture fixture = new Fixture();
        Path destination = fixture.saves.resolve("New");
        Path moved = fixture.game.resolve("moved");
        assertThrows(BackupException.class,
            () -> fixture.restore("New", (stage, unit, total) -> {
                if (stage == ProgressStage.RESTORE_VERIFY_FINAL) {
                    try {
                        Files.move(destination, moved);
                        Files.createDirectory(destination);
                        Files.write(destination.resolve("foreign.dat"), bytes("foreign"));
                    } catch (Exception failure) {
                        throw new AssertionError(failure);
                    }
                }
                return ProgressStep.NONE;
            }));
        assertArrayEquals(bytes("foreign"), Files.readAllBytes(destination.resolve("foreign.dat")));
        assertTrue(Files.isRegularFile(moved.resolve("level.dat"), LinkOption.NOFOLLOW_LINKS));
        fixture.assertOriginalPreserved();
        fixture.assertScratchCount(0);
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private final class Fixture {
        private final Path game = folder.newFolder().toPath();
        private final Path saves = Files.createDirectory(game.resolve("saves"));
        private final Path stagingRoot = saves.resolve(NewWorldName.STAGING_DIRECTORY);
        private final Path original = Files.createDirectory(saves.resolve("World1"));
        private final Path repository = Files.createDirectory(game.resolve("backup"));
        private final byte[] oldLevel;

        private Fixture() throws Exception {
            this(true);
        }

        private Fixture(boolean validLevelData) throws Exception {
            this(validLevelData, 19133);
        }

        private Fixture(boolean validLevelData, int saveVersion) throws Exception {
            Files.write(original.resolve("current.dat"), bytes("current world"));
            Path source = folder.newFolder().toPath();
            Files.createDirectory(source.resolve("region"));
            writeLevel(source.resolve("level.dat_old"), "Old name");
            oldLevel = Files.readAllBytes(source.resolve("level.dat_old"));
            if (validLevelData) {
                writeLevel(source.resolve("level.dat"), "Original display name", saveVersion);
            } else {
                Files.write(source.resolve("level.dat"), bytes("not NBT"));
            }
            Files.write(source.resolve("session.lock"), bytes("old lock"));
            Files.write(source.resolve("region/r.0.0.mca"), bytes("base region"));
            List<String> all = Arrays.asList("level.dat", "level.dat_old", "region/r.0.0.mca", "session.lock");
            List<String> changed = Collections.singletonList("region/r.0.0.mca");
            BackupVersion base = version(source, all, all, true);
            Files.write(source.resolve("region/r.0.0.mca"), bytes("target region"));
            BackupVersion target = version(source, all, changed, false);
            BackupCatalog catalog = BackupCatalog.empty("World1", "Original display name");
            catalog.add(base);
            catalog.add(target);
            new CatalogStore().save(repository, catalog);
        }

        private Path restore(String name, ProgressSink progress) throws BackupException {
            return new BackupRestorer().restoreAsNewWorld(game, saves, "World1", repository,
                "target", name, progress);
        }

        private BackupVersion version(Path source, List<String> all, List<String> included,
                                      boolean full) throws Exception {
            String id = full ? "base" : "target";
            SnapshotManifest manifest = new SnapshotManifest();
            for (String path : all) {
                Path file = source.resolve(path);
                byte[] content = Files.readAllBytes(file);
                byte[] sha256 = MessageDigest.getInstance("SHA-256").digest(content);
                StringBuilder hex = new StringBuilder();
                for (byte value : sha256) hex.append(String.format("%02x", value & 0xff));
                manifest.put(path, new FileFingerprint(content.length,
                    Files.getLastModifiedTime(file).toMillis(), hex.toString()));
            }
            new ArchiveStore().write(repository, id + ".zip", source, manifest, included,
                Collections.emptyList(), new BackupCancellation());
            return new BackupVersion(id, 1L, BackupTrigger.MANUAL,
                full ? BackupMode.FULL : BackupMode.INCREMENTAL, id + ".zip",
                full ? null : "base", full ? null : "base", true, 0L, 0L, 0L, manifest,
                full ? Collections.emptyList() : included, Collections.emptyList());
        }

        private void assertOriginalPreserved() throws Exception {
            assertArrayEquals(bytes("current world"), Files.readAllBytes(original.resolve("current.dat")));
            assertFalse(Files.exists(game.resolve("restore-safety")));
        }

        private Path scratch() throws Exception {
            try (Stream<Path> children = Files.list(stagingRoot)) {
                return children.findFirst().get();
            }
        }

        private void assertScratchCount(long expected) throws Exception {
            if (!Files.isDirectory(stagingRoot)) {
                assertEquals(0, expected);
                return;
            }
            try (Stream<Path> children = Files.list(stagingRoot)) {
                assertEquals(expected, children.count());
            }
        }

        private void writeLevel(Path file, String name) throws Exception {
            writeLevel(file, name, 19133);
        }

        private void writeLevel(Path file, String name, int saveVersion) throws Exception {
            NBTTagCompound root = new NBTTagCompound();
            NBTTagCompound data = new NBTTagCompound();
            data.setString("LevelName", name);
            data.setLong("RandomSeed", 123L);
            if (saveVersion != 0) data.setInteger("version", saveVersion);
            root.setTag("Data", data);
            NBTTagCompound forge = new NBTTagCompound();
            forge.setString("marker", "forge marker");
            root.setTag("FML", forge);
            try (OutputStream output = Files.newOutputStream(file)) {
                CompressedStreamTools.writeCompressed(root, output);
            }
        }
    }

    @Test
    public void rejectsCraftedLevelDataWithNbtSizeTrackerIntegerOverflow() throws Exception {
        Path world = folder.newFolder("nbt-overflow-world").toPath();
        Path level = world.resolve("level.dat");
        // Craft a complete GZIPped 256 MiB NBT payload (4x MAX_NBT_BYTES = 64 MiB) whose
        // NBTTagIntArray length (0x04000000 = 67,108,864 ints = 256 MiB) overflows 32-bit
        // signed arithmetic `32 * length` to Integer.MIN_VALUE inside NBTTagIntArray.read,
        // driving NBTSizeTracker.read negative and bypassing the 64 MiB cap completely!
        try (java.io.DataOutputStream out = new java.io.DataOutputStream(
                new java.util.zip.GZIPOutputStream(Files.newOutputStream(level)))) {
            out.writeByte(10); // TAG_Compound (root)
            out.writeUTF("");
            out.writeByte(10); // TAG_Compound ("Data")
            out.writeUTF("Data");
            out.writeByte(3); // TAG_Int ("version")
            out.writeUTF("version");
            out.writeInt(19133);
            out.writeByte(8); // TAG_String ("LevelName")
            out.writeUTF("LevelName");
            out.writeUTF("Old");
            out.writeByte(0); // TAG_End ("Data")
            out.writeByte(11); // TAG_Int_Array ("overflow")
            out.writeUTF("overflow");
            int ints = 0x04000000; // 67,108,864 * 4 bytes = 256 MiB (> 64 MiB limit!)
            out.writeInt(ints);
            byte[] zeros = new byte[65536];
            long remaining = (long) ints * 4L;
            while (remaining > 0L) {
                int chunk = (int) Math.min(zeros.length, remaining);
                out.write(zeros, 0, chunk);
                remaining -= chunk;
            }
            out.writeByte(0); // TAG_End (root)
        }

        BackupException error = assertThrows(BackupException.class,
            () -> NewWorldLevelData.rename(world, "SafeWorld"));

        assertEquals("worldbackup.error.new_world_level_data", error.getTranslationKey());
    }

    @Test
    public void rejectsReparsePointWorldOrLevelDatOnNewWorldRename() throws Exception {
        Path world = folder.newFolder("reparse-level-world").toPath().toRealPath();
        Path level = world.resolve("level.dat");
        Files.write(level, new byte[] { 1, 2, 3 });
        NewWorldLevelData.LevelDataCodec passthrough = (in, name, max) -> new byte[] { 4, 5, 6 };

        RestoredTreeVerifier.DosAttributeReader flagLevel = p ->
            p.toAbsolutePath().normalize().equals(level) ? 0x400 : 0;
        BackupException levelErr = assertThrows(BackupException.class,
            () -> NewWorldLevelData.rename(world, "SafeWorld", passthrough, flagLevel));
        assertEquals("worldbackup.error.path_escape", levelErr.getTranslationKey());

        RestoredTreeVerifier.DosAttributeReader flagWorld = p ->
            p.toAbsolutePath().normalize().equals(world) ? 0x400 : 0;
        BackupException worldErr = assertThrows(BackupException.class,
            () -> NewWorldLevelData.rename(world, "SafeWorld", passthrough, flagWorld));
        assertEquals("worldbackup.error.path_escape", worldErr.getTranslationKey());

        // Non-number dos:attributes also fails closed
        BackupException nullDosErr = assertThrows(BackupException.class,
            () -> NewWorldLevelData.rename(world, "SafeWorld", passthrough, p -> null));
        assertEquals("worldbackup.error.path_escape", nullDosErr.getTranslationKey());
    }
}
