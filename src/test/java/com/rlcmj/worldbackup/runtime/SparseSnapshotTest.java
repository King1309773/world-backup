package com.rlcmj.worldbackup.runtime;

import com.rlcmj.worldbackup.core.*;
import com.rlcmj.worldbackup.storage.*;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static org.junit.Assert.*;

public class SparseSnapshotTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Test public void sparsePreflightApiIsAvailableBeforeWorldFreeze() throws Exception {
        assertNotNull("incremental preflight is required before freezing worlds",
            Arrays.stream(BackupRepository.class.getMethods())
                .filter(method -> method.getName().equals("preflight"))
                .findFirst().orElse(null));
    }

    @Test public void baseThenSparseStagesOnlyCandidatesAndRestoresAddChangeDeleteRename() throws Exception {
        Path game = temp.newFolder("game").toPath();
        Path world = Files.createDirectories(game.resolve("saves/World1"));
        Path repo = Files.createDirectories(game.resolve("backups/World1"));
        put(world, "same.dat", "unchanged");
        put(world, "change.dat", "old");
        put(world, "delete.dat", "deleted");
        put(world, "rename.dat", "renamed");
        BackupRepository repository = new BackupRepository();
        create(repository, world, repo);
        put(world, "change.dat", "different");
        put(world, "new/empty.dat", "");
        Files.delete(world.resolve("delete.dat"));
        Files.move(world.resolve("rename.dat"), world.resolve("renamed.dat"));
        SnapshotPlan plan = plan(repository, world, repo);
        assertNotNull("preflight returns a bound plan", plan);
        assertTrue(plan.isSparse());
        WorldSnapshotController.StagedSnapshot staged = new WorldSnapshotController.NioSnapshotStager(
            game.resolve(".worldbackup-staging")).stage(world, new BackupCancellation(),
                Collections.singleton(repo), plan);
        try {
            assertFalse(Files.exists(staged.root().resolve("same.dat")));
            assertTrue(Files.exists(staged.root().resolve("new/empty.dat")));
            assertEquals(Files.getLastModifiedTime(world.resolve("change.dat")),
                Files.getLastModifiedTime(staged.root().resolve("change.dat")));
            assertEquals(3L, staged.metrics().getFiles());
            assertEquals(1L, staged.metrics().getReusedFiles());
            // All live reads have ended. The worker must need only the detached input.
            put(world, "same.dat", "later-live-save");
            BackupResult result = repository.createBackup(staged.input(), plan,
                BackupTrigger.MANUAL, System.currentTimeMillis(), new BackupCancellation());
            new BackupRestorer().restore(game, game.resolve("saves"), "World1", repo,
                result.getVersionId());
            assertEquals("unchanged", text(world, "same.dat"));
            assertEquals("different", text(world, "change.dat"));
            assertEquals("renamed", text(world, "renamed.dat"));
            assertEquals("", text(world, "new/empty.dat"));
            assertFalse(Files.exists(world.resolve("delete.dat")));
            assertFalse(Files.exists(world.resolve("rename.dat")));
        } finally { staged.close(); }
    }

    @Test public void inheritedMutationDuringCandidateCopyFailsAndCleans() throws Exception {
        Path game = temp.newFolder("mutation").toPath();
        Path world = Files.createDirectories(game.resolve("world"));
        Path repo = Files.createDirectories(game.resolve("repo"));
        put(world, "same.dat", "same");
        put(world, "new.dat", "old");
        BackupRepository repository = new BackupRepository();
        create(repository, world, repo);
        put(world, "new.dat", "new-long");
        SnapshotPlan plan = plan(repository, world, repo);
        WorldSnapshotController.NioSnapshotStager stager = new WorldSnapshotController.NioSnapshotStager(
            game.resolve("stage"), store -> Long.MAX_VALUE, (source, target) -> {
                Files.copy(source, target);
                put(world, "same.dat", "mutated-long");
            });
        assertThrows(java.io.IOException.class, () -> stager.stage(world,
            new BackupCancellation(), Collections.singleton(repo), plan));
        try (java.util.stream.Stream<Path> children = Files.list(game.resolve("stage"))) {
            assertEquals(0L, children.count());
        }
    }

    @Test public void noChangeSparseUsesHeadroomOnlyAndCarriesCompleteInventory() throws Exception {
        Path game = temp.newFolder("no-change").toPath();
        Path world = Files.createDirectories(game.resolve("world"));
        Path repo = Files.createDirectories(game.resolve("repo"));
        put(world, "same.dat", "same");
        BackupRepository repository = new BackupRepository();
        create(repository, world, repo);
        SnapshotPlan plan = plan(repository, world, repo);
        WorldSnapshotController.StagedSnapshot staged = new WorldSnapshotController.NioSnapshotStager(
            game.resolve("stage"), store -> 64L * 1024 * 1024, (source, target) -> {
                throw new AssertionError("unchanged file copied");
            }).stage(world, new BackupCancellation(), Collections.singleton(repo), plan);
        try {
            assertEquals(0L, staged.metrics().getFiles());
            assertEquals(1L, staged.metrics().getReusedFiles());
            assertEquals(Collections.singleton("same.dat"), staged.input().getObservedPaths());
            assertEquals(0, staged.input().getStagedPaths().size());
            repository.createBackup(staged.input(), plan, BackupTrigger.MANUAL,
                System.currentTimeMillis(), new BackupCancellation());
        } finally { staged.close(); }
        BackupVersion delta = new CatalogStore().load(repo).getVersions().get(1);
        assertEquals(BackupMode.INCREMENTAL, delta.getMode());
        assertTrue(delta.getChangedPaths().isEmpty());
    }

    @Test public void metadataOnlyCandidateKeepsNewManifestAndOmitsUnchangedPayload() throws Exception {
        Path game = temp.newFolder("metadata").toPath();
        Path world = Files.createDirectories(game.resolve("world"));
        Path repo = Files.createDirectories(game.resolve("repo"));
        put(world, "same.dat", "same");
        BackupRepository repository = new BackupRepository();
        create(repository, world, repo);
        long modified = Files.getLastModifiedTime(world.resolve("same.dat")).toMillis() + 2000;
        Files.setLastModifiedTime(world.resolve("same.dat"), FileTime.fromMillis(modified));
        SnapshotPlan plan = plan(repository, world, repo);
        WorldSnapshotController.StagedSnapshot staged = new WorldSnapshotController.NioSnapshotStager(
            game.resolve("stage")).stage(world, new BackupCancellation(), Collections.singleton(repo), plan);
        try {
            assertEquals(1L, staged.metrics().getCopiedFiles());
            assertEquals(0L, staged.metrics().getReusedFiles());
            repository.createBackup(staged.input(), plan, BackupTrigger.MANUAL,
                System.currentTimeMillis(), new BackupCancellation());
        } finally { staged.close(); }
        BackupVersion delta = new CatalogStore().load(repo).getVersions().get(1);
        assertEquals(modified, delta.getManifest().get("same.dat").getModifiedTimeMillis());
        assertTrue(delta.getChangedPaths().isEmpty());
        try (java.util.zip.ZipFile archive = new java.util.zip.ZipFile(repo.resolve(delta.getArchiveName()).toFile())) {
            assertEquals(1, archive.size());
            assertNotNull(archive.getEntry("manifest.json"));
        }
    }

    @Test public void sparseCancellationDuringCopyCleansAndKeepsPreviousCatalog() throws Exception {
        Path game = temp.newFolder("cancel-sparse").toPath();
        Path world = Files.createDirectories(game.resolve("world"));
        Path repo = Files.createDirectories(game.resolve("repo"));
        put(world, "same.dat", "same");
        BackupRepository repository = new BackupRepository();
        create(repository, world, repo);
        put(world, "new.dat", "new");
        SnapshotPlan plan = plan(repository, world, repo);
        BackupCancellation cancellation = new BackupCancellation();
        WorldSnapshotController.NioSnapshotStager stager = new WorldSnapshotController.NioSnapshotStager(
            game.resolve("stage"), store -> Long.MAX_VALUE, (source, target) -> {
                Files.copy(source, target);
                cancellation.cancel();
            });
        assertThrows(java.io.InterruptedIOException.class, () -> stager.stage(world,
            cancellation, Collections.singleton(repo), plan));
        try (java.util.stream.Stream<Path> children = Files.list(game.resolve("stage"))) {
            assertEquals(0L, children.count());
        }
        assertEquals(1, new CatalogStore().load(repo).getVersions().size());
    }

    @Test public void inheritedDirectoryReplacementDuringCopyIsRejected() throws Exception {
        Path game = temp.newFolder("directory-swap").toPath();
        Path world = Files.createDirectories(game.resolve("world"));
        Path repo = Files.createDirectories(game.resolve("repo"));
        put(world, "old/unchanged.dat", "same");
        BackupRepository repository = new BackupRepository();
        create(repository, world, repo);
        put(world, "new.dat", "new");
        SnapshotPlan plan = plan(repository, world, repo);
        WorldSnapshotController.NioSnapshotStager stager = new WorldSnapshotController.NioSnapshotStager(
            game.resolve("stage"), store -> Long.MAX_VALUE, (source, target) -> {
                Files.copy(source, target);
                Files.move(world.resolve("old"), game.resolve("original-old"));
                put(world, "old/unchanged.dat", "same");
            });
        assertThrows(java.io.IOException.class, () -> stager.stage(world,
            new BackupCancellation(), Collections.singleton(repo), plan));
    }

    @Test public void successiveSparseDeltasRetainHiddenDependenciesAndRestoreLatestBytes() throws Exception {
        Path game = temp.newFolder("multi-generation").toPath();
        Path world = Files.createDirectories(game.resolve("saves/World1"));
        Path repo = Files.createDirectories(game.resolve("repo"));
        put(world, "same.dat", "same");
        put(world, "rename.dat", "rename-bytes");
        put(world, "delete.dat", "delete-bytes");
        BackupRepository repository = new BackupRepository();
        repository.createBackup(world, repo, "World1", "World", BackupMode.FULL,
            BackupTrigger.MANUAL, 1, 5, System.currentTimeMillis());
        String latest = null;
        for (int generation = 0; generation < 3; generation++) {
            if (generation == 1) {
                put(world, "new.dat", "new-bytes");
                Files.delete(world.resolve("delete.dat"));
                Files.move(world.resolve("rename.dat"), world.resolve("renamed.dat"));
            } else if (generation == 2) {
                put(world, "new.dat", "final-new-bytes");
            }
            SnapshotPlan plan = repository.preflight(world, repo, "World1", "World",
                BackupMode.INCREMENTAL, true, 1, 5, CompressionProfile.BALANCED,
                new BackupCancellation());
            assertTrue(plan.isSparse());
            WorldSnapshotController.StagedSnapshot staged = new WorldSnapshotController.NioSnapshotStager(
                game.resolve("stage")).stage(world, new BackupCancellation(), Collections.singleton(repo), plan);
            try {
                assertFalse(Files.exists(staged.root().resolve("same.dat")));
                latest = repository.createBackup(staged.input(), plan, BackupTrigger.MANUAL,
                    System.currentTimeMillis(), new BackupCancellation()).getVersionId();
            } finally { staged.close(); }
        }
        BackupCatalog catalog = new CatalogStore().load(repo);
        assertEquals(4, catalog.getVersions().size());
        assertEquals(1L, catalog.getVersions().stream().filter(BackupVersion::isVisible).count());
        String baseId = catalog.getVersions().get(0).getId();
        for (int index = 1; index < 4; index++) {
            BackupVersion version = catalog.getVersions().get(index);
            assertEquals(baseId, version.getBaseId());
            assertEquals(catalog.getVersions().get(index - 1).getId(), version.getParentId());
        }
        put(world, "same.dat", "later-live-save");
        new BackupRestorer().restore(game, game.resolve("saves"), "World1", repo, latest);
        assertEquals("same", text(world, "same.dat"));
        assertEquals("rename-bytes", text(world, "renamed.dat"));
        assertEquals("final-new-bytes", text(world, "new.dat"));
        assertFalse(Files.exists(world.resolve("rename.dat")));
        assertFalse(Files.exists(world.resolve("delete.dat")));
    }

    @Test public void stagedInputCannotBeSilentlyRebasedOntoAnEquivalentFreshPlan() throws Exception {
        Path game = temp.newFolder("plan-binding").toPath();
        Path world = Files.createDirectories(game.resolve("world"));
        Path repo = Files.createDirectories(game.resolve("repo"));
        put(world, "same.dat", "same");
        BackupRepository repository = new BackupRepository();
        create(repository, world, repo);
        SnapshotPlan original = plan(repository, world, repo);
        WorldSnapshotController.StagedSnapshot staged = new WorldSnapshotController.NioSnapshotStager(
            game.resolve("stage")).stage(world, new BackupCancellation(), Collections.singleton(repo), original);
        try {
            SnapshotPlan equivalent = plan(repository, world, repo);
            byte[] before = Files.readAllBytes(repo.resolve("index.json"));
            BackupException failure = assertThrows(BackupException.class, () -> repository.createBackup(
                staged.input(), equivalent, BackupTrigger.MANUAL, System.currentTimeMillis(), new BackupCancellation()));
            assertEquals("worldbackup.error.snapshot_plan", failure.getTranslationKey());
            assertArrayEquals(before, Files.readAllBytes(repo.resolve("index.json")));
        } finally { staged.close(); }
    }

    private static SnapshotPlan plan(BackupRepository repository, Path world, Path repo) throws Exception {
        return repository.preflight(world, repo, "World1", "World", BackupMode.INCREMENTAL,
            true, 20, 5, CompressionProfile.FAST, new BackupCancellation());
    }
    private static void create(BackupRepository repository, Path world, Path repo) throws Exception {
        repository.createBackup(world, repo, "World1", "World", BackupMode.FULL,
            BackupTrigger.MANUAL, 20, 5, System.currentTimeMillis());
    }
    private static void put(Path world, String path, String value) throws java.io.IOException {
        Path target = world.resolve(path);
        Files.createDirectories(target.getParent());
        Files.write(target, value.getBytes(StandardCharsets.UTF_8));
    }
    private static String text(Path world, String path) throws Exception {
        return new String(Files.readAllBytes(world.resolve(path)), StandardCharsets.UTF_8);
    }
}
