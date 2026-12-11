package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.CompressionProfile;
import com.rlcmj.worldbackup.core.FileFingerprint;
import com.rlcmj.worldbackup.core.SnapshotManifest;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class CompressionProfileTest {
    @Rule
    public final TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void mapsProfilesToNativeZipCompressionLevels() {
        assertArrayEquals(new CompressionProfile[] {CompressionProfile.FAST,
            CompressionProfile.BALANCED, CompressionProfile.SMALL},
            CompressionProfile.values());
        assertEquals(Deflater.BEST_SPEED, CompressionProfile.FAST.getLevel());
        assertEquals(Deflater.DEFAULT_COMPRESSION, CompressionProfile.BALANCED.getLevel());
        assertEquals(Deflater.BEST_COMPRESSION, CompressionProfile.SMALL.getLevel());
    }

    @Test
    public void roundTripsIdenticalPayloadAndMetadataAtEveryProfile() throws Exception {
        Path world = createWorld();
        SnapshotManifest snapshot = manifest(world);
        ArchiveStore store = new ArchiveStore();
        Path repo = temp.newFolder("roundtrip-repo").toPath();
        List<String> included = new ArrayList<String>(snapshot.getFiles().keySet());
        List<String> deleted = Collections.singletonList("removed.dat");

        for (CompressionProfile profile : CompressionProfile.values()) {
            Path archive = store.write(repo, profile.name() + ".zip", world, snapshot,
                included, deleted, new BackupCancellation(), profile);
            ArchiveStore.ArchiveDescription description = store.readDescription(archive,
                new BackupCancellation());
            assertEquals(snapshot, description.getSnapshot());
            assertEquals(included, description.getIncluded());
            assertEquals(deleted, description.getDeleted());
            Path restored = temp.newFolder("restored-" + profile.name()).toPath();
            store.extract(archive, restored);
            for (String relative : included) {
                assertArrayEquals(Files.readAllBytes(world.resolve(relative)),
                    Files.readAllBytes(restored.resolve(relative)));
            }
            try (ZipFile zip = new ZipFile(archive.toFile(), StandardCharsets.UTF_8)) {
                Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    assertEquals(ZipEntry.DEFLATED, entry.getMethod());
                    assertEquals(0L, entry.getTime());
                }
            }
        }
    }

    @Test
    public void appliesRequestedLevelToCompressiblePayload() throws Exception {
        Path world = createWorld();
        SnapshotManifest snapshot = manifest(world);
        Path repo = temp.newFolder("levels-repo").toPath();
        Path fast = write(new ArchiveStore(), repo, "fast.zip", world, snapshot,
            CompressionProfile.FAST);
        Path small = write(new ArchiveStore(), repo, "small.zip", world, snapshot,
            CompressionProfile.SMALL);

        assertTrue("This repeated-byte fixture must compress smaller with SMALL",
            Files.size(small) < Files.size(fast));
    }

    @Test
    public void balancedAndLegacyApiMatchNativeDefaultZipBytes() throws Exception {
        Path world = createWorld();
        SnapshotManifest snapshot = manifest(world);
        ArchiveStore store = new ArchiveStore();
        Path repo = temp.newFolder("legacy-repo").toPath();
        List<String> included = new ArrayList<String>(snapshot.getFiles().keySet());
        Path legacy = store.write(repo, "legacy.zip", world, snapshot, included,
            Collections.emptyList(), new BackupCancellation());
        Path balanced = write(store, repo, "balanced.zip", world, snapshot,
            CompressionProfile.BALANCED);

        assertArrayEquals(Files.readAllBytes(legacy), Files.readAllBytes(balanced));
        ByteArrayOutputStream expected = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(expected, StandardCharsets.UTF_8)) {
            for (String relative : included) {
                ZipEntry entry = new ZipEntry("data/" + relative);
                entry.setTime(0L);
                zip.putNextEntry(entry);
                zip.write(Files.readAllBytes(world.resolve(relative)));
                zip.closeEntry();
            }
            ZipEntry entry = new ZipEntry("manifest.json");
            entry.setTime(0L);
            zip.putNextEntry(entry);
            try (ZipFile actual = new ZipFile(legacy.toFile(), StandardCharsets.UTF_8);
                 InputStream input = actual.getInputStream(actual.getEntry("manifest.json"))) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    zip.write(buffer, 0, count);
                }
            }
            zip.closeEntry();
        }
        assertArrayEquals(expected.toByteArray(), Files.readAllBytes(balanced));
    }

    @Test
    public void cancelsEveryProfileBeforePublishingAnyArchive() throws Exception {
        Path world = createWorld();
        SnapshotManifest snapshot = manifest(world);
        Path repo = temp.newFolder("cancelled-repo").toPath();
        for (CompressionProfile profile : CompressionProfile.values()) {
            BackupCancellation cancellation = new BackupCancellation();
            cancellation.cancel();
            BackupException failure = assertThrows(BackupException.class,
                () -> new ArchiveStore().write(repo, profile.name() + ".zip", world,
                    snapshot, new ArrayList<String>(snapshot.getFiles().keySet()),
                    Collections.emptyList(), cancellation, profile));
            assertEquals("worldbackup.error.cancelled", failure.getTranslationKey());
        }
        try (java.util.stream.Stream<Path> files = Files.list(repo)) {
            assertFalse(files.findAny().isPresent());
        }
    }

    private Path createWorld() throws Exception {
        Path world = temp.newFolder().toPath();
        Files.createDirectories(world.resolve("region"));
        byte[] repeated = new byte[256 * 1024];
        Arrays.fill(repeated, (byte) 'a');
        Files.write(world.resolve("region/r.0.0.mca"), repeated);
        Files.write(world.resolve("level.dat"), "world data \u4e16\u754c".getBytes(StandardCharsets.UTF_8));
        Files.write(world.resolve("empty.dat"), new byte[0]);
        for (String relative : Arrays.asList("empty.dat", "level.dat", "region/r.0.0.mca")) {
            Files.setLastModifiedTime(world.resolve(relative), FileTime.fromMillis(1_700_000_000_000L));
        }
        return world;
    }

    private static SnapshotManifest manifest(Path world) throws Exception {
        SnapshotManifest snapshot = new SnapshotManifest();
        for (String relative : Arrays.asList("empty.dat", "level.dat", "region/r.0.0.mca")) {
            Path file = world.resolve(relative);
            byte[] contents = Files.readAllBytes(file);
            StringBuilder digest = new StringBuilder();
            for (byte value : MessageDigest.getInstance("SHA-256").digest(contents)) {
                digest.append(String.format(java.util.Locale.ROOT, "%02x", value & 0xff));
            }
            snapshot.put(relative, new FileFingerprint(contents.length,
                Files.getLastModifiedTime(file).toMillis(), digest.toString()));
        }
        return snapshot;
    }

    private static Path write(ArchiveStore store, Path repo, String name, Path world,
            SnapshotManifest snapshot, CompressionProfile profile) throws Exception {
        return store.write(repo, name, world, snapshot,
            new ArrayList<String>(snapshot.getFiles().keySet()), Collections.emptyList(),
            new BackupCancellation(), profile);
    }
}
