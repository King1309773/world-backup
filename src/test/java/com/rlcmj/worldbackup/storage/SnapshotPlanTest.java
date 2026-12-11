package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.Assert.*;

public class SnapshotPlanTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private Path world;
    private Path repo;
    private BackupRepository repository;
    @Before public void setup() throws Exception {
        world = temp.newFolder("world").toPath();
        repo = temp.newFolder("repo").toPath();
        Files.write(world.resolve("same.dat"), "same".getBytes(StandardCharsets.UTF_8));
        repository = new BackupRepository();
        backup();
    }
    @Test public void planIsDefensiveAndFullFallbacksAreExplicit() throws Exception {
        SnapshotPlan plan = plan(true, BackupMode.INCREMENTAL, 5);
        assertNotNull(plan);
        assertTrue(plan.isSparse());
        plan.getParentManifest().put("unexpected", new FileFingerprint(0, 0, "hash"));
        assertNull(plan.getParentManifest().get("unexpected"));
        assertFalse(plan(false, BackupMode.INCREMENTAL, 5).isSparse());
        assertFalse(plan(true, BackupMode.FULL, 5).isSparse());
        assertFalse(plan(true, BackupMode.OVERWRITE, 5).isSparse());
        Path empty = temp.newFolder("empty-repository").toPath();
        assertFalse(repository.preflight(world, empty, "World1", "World", BackupMode.INCREMENTAL,
            true, 10, 5, CompressionProfile.BALANCED, new BackupCancellation()).isSparse());
    }
    @Test public void damagedPayloadAndMissingDependencyFallBackBeforeFreeze() throws Exception {
        BackupVersion parent = new CatalogStore().load(repo).getVersions().get(0);
        Files.write(repo.resolve(parent.getArchiveName()), new byte[] {1, 2, 3});
        assertFalse(plan(true, BackupMode.INCREMENTAL, 5).isSparse());
        Files.delete(repo.resolve(parent.getArchiveName()));
        assertFalse(plan(true, BackupMode.INCREMENTAL, 5).isSparse());
    }
    @Test public void wrongBaseAndCatalogTransitionsAreRejectedBeforeFreeze() throws Exception {
        repository.createBackup(world, repo, "World1", "World", BackupMode.INCREMENTAL,
            BackupTrigger.MANUAL, 10, 5, System.currentTimeMillis());
        BackupCatalog catalog = new CatalogStore().load(repo);
        BackupVersion delta = catalog.getVersions().get(1);
        BackupCatalog broken = BackupCatalog.empty("World1", "World");
        broken.add(catalog.getVersions().get(0));
        broken.add(new BackupVersion(delta.getId(), delta.getCreatedAt(), delta.getTrigger(),
            delta.getMode(), delta.getArchiveName(), delta.getParentId(), "wrong-base", true,
            delta.getOriginalBytes(), delta.getArchiveBytes(), delta.getDurationMillis(),
            delta.getManifest(), delta.getChangedPaths(), delta.getDeletedPaths()));
        new CatalogStore().save(repo, broken);
        assertFalse(plan(true, BackupMode.INCREMENTAL, 5).isSparse());
        BackupCatalog badTransition = BackupCatalog.empty("World1", "World");
        badTransition.add(catalog.getVersions().get(0));
        badTransition.add(new BackupVersion(delta.getId(), delta.getCreatedAt(), delta.getTrigger(),
            delta.getMode(), delta.getArchiveName(), delta.getParentId(), delta.getBaseId(), true,
            delta.getOriginalBytes(), delta.getArchiveBytes(), delta.getDurationMillis(),
            delta.getManifest(), Collections.singleton("same.dat"), delta.getDeletedPaths()));
        new CatalogStore().save(repo, badTransition);
        assertFalse(plan(true, BackupMode.INCREMENTAL, 5).isSparse());
    }
    @Test public void cancellationBeforeOrDuringValidationNeverBecomesFullFallback() throws Exception {
        BackupCancellation cancelled = new BackupCancellation();
        cancelled.cancel();
        BackupException failure = assertThrows(BackupException.class, () -> repository.preflight(
            world, repo, "World1", "World", BackupMode.INCREMENTAL, true, 10, 5,
            CompressionProfile.BALANCED, cancelled));
        assertEquals("worldbackup.error.cancelled", failure.getTranslationKey());
    }
    @Test public void staleCatalogAndChangedOrMissingParentPreservePriorRecoveryPoints() throws Exception {
        SnapshotPlan plan = plan(true, BackupMode.INCREMENTAL, 5);
        Path staged = temp.newFolder("stage").toPath();
        SnapshotInput input = new SnapshotInput(staged, plan.getParentManifest(),
            Collections.singleton("same.dat"), Collections.emptySet(), plan);
        byte[] index = Files.readAllBytes(repo.resolve("index.json"));
        BackupVersion parent = new CatalogStore().load(repo).getVersions().get(0);
        Path archive = repo.resolve(parent.getArchiveName());
        byte[] original = Files.readAllBytes(archive);
        byte[] mutated = original.clone();
        mutated[mutated.length / 2] ^= 1;
        Files.write(archive, mutated);
        assertThrows(BackupException.class, () -> repository.createBackup(input, plan,
            BackupTrigger.MANUAL, System.currentTimeMillis(), new BackupCancellation()));
        assertArrayEquals(index, Files.readAllBytes(repo.resolve("index.json")));
        Files.write(archive, original);
        final SnapshotPlan bound = plan(true, BackupMode.INCREMENTAL, 5);
        SnapshotInput rebound = new SnapshotInput(staged, bound.getParentManifest(),
            Collections.singleton("same.dat"), Collections.emptySet(), bound);
        backup();
        byte[] changedIndex = Files.readAllBytes(repo.resolve("index.json"));
        assertThrows(BackupException.class, () -> repository.createBackup(rebound, bound,
            BackupTrigger.MANUAL, System.currentTimeMillis(), new BackupCancellation()));
        assertArrayEquals(changedIndex, Files.readAllBytes(repo.resolve("index.json")));
    }
    @Test public void malformedCoverageAndUnlistedPayloadCannotEraseInheritedFiles() throws Exception {
        SnapshotPlan plan = plan(true, BackupMode.INCREMENTAL, 5);
        Path staged = temp.newFolder("malformed-stage").toPath();
        SnapshotInput missingCoverage = new SnapshotInput(staged, new SnapshotManifest(),
            Collections.singleton("same.dat"), Collections.emptySet(), plan);
        assertThrows(BackupException.class, () -> repository.createBackup(missingCoverage, plan,
            BackupTrigger.MANUAL, System.currentTimeMillis(), new BackupCancellation()));
        Files.write(staged.resolve("unlisted.dat"), new byte[] {1});
        SnapshotInput unlisted = new SnapshotInput(staged, plan.getParentManifest(),
            Collections.singleton("same.dat"), Collections.emptySet(), plan);
        assertThrows(BackupException.class, () -> repository.createBackup(unlisted, plan,
            BackupTrigger.MANUAL, System.currentTimeMillis(), new BackupCancellation()));
        assertEquals(1, new CatalogStore().load(repo).getVersions().size());
    }
    @Test public void rotationAndInvalidChainStayFullWhenWrittenFromDetachedInput() throws Exception {
        repository.createBackup(world, repo, "World1", "World", BackupMode.INCREMENTAL,
            BackupTrigger.MANUAL, 10, 5, System.currentTimeMillis());
        SnapshotPlan rotation = plan(true, BackupMode.INCREMENTAL, 1);
        assertFalse(rotation.isSparse());
        Path stage = temp.newFolder("rotation-stage").toPath();
        Files.copy(world.resolve("same.dat"), stage.resolve("same.dat"));
        SnapshotInput full = new SnapshotInput(stage, new SnapshotManifest(),
            Collections.singleton("same.dat"), Collections.singleton("same.dat"), rotation);
        repository.createBackup(full, rotation, BackupTrigger.MANUAL,
            System.currentTimeMillis(), new BackupCancellation());
        BackupVersion created = new CatalogStore().load(repo).getVersions().get(2);
        assertEquals(BackupMode.FULL, created.getMode());
        assertNull(created.getParentId());
    }
    @Test public void removedParentAfterPreflightFailsWithoutPublishing() throws Exception {
        SnapshotPlan plan = plan(true, BackupMode.INCREMENTAL, 5);
        BackupVersion parent = new CatalogStore().load(repo).getVersions().get(0);
        Files.delete(repo.resolve(parent.getArchiveName()));
        byte[] before = Files.readAllBytes(repo.resolve("index.json"));
        SnapshotInput input = new SnapshotInput(temp.newFolder("missing-stage").toPath(),
            plan.getParentManifest(), Collections.singleton("same.dat"), Collections.emptySet(), plan);
        assertThrows(BackupException.class, () -> repository.createBackup(input, plan,
            BackupTrigger.MANUAL, System.currentTimeMillis(), new BackupCancellation()));
        assertArrayEquals(before, Files.readAllBytes(repo.resolve("index.json")));
    }

    @Test public void duplicateVersionIdsFailBeforeFreezeWithoutChangingCatalog() throws Exception {
        BackupCatalog original = new CatalogStore().load(repo);
        BackupCatalog duplicate = BackupCatalog.empty("World1", "World");
        BackupVersion base = original.getVersions().get(0);
        duplicate.add(base);
        duplicate.add(base);
        new CatalogStore().save(repo, duplicate);
        byte[] before = Files.readAllBytes(repo.resolve("index.json"));
        BackupException failure = assertThrows(BackupException.class,
            () -> plan(true, BackupMode.INCREMENTAL, 5));
        assertEquals("worldbackup.error.catalog_corrupt", failure.getTranslationKey());
        assertArrayEquals(before, Files.readAllBytes(repo.resolve("index.json")));
        assertEquals(2, new CatalogStore().load(repo).getVersions().size());
    }
    @Test public void cyclicDependenciesSelectIndependentFullBeforeFreeze() throws Exception {
        BackupVersion base = new CatalogStore().load(repo).getVersions().get(0);
        BackupCatalog cycle = BackupCatalog.empty("World1", "World");
        cycle.add(new BackupVersion(base.getId(), base.getCreatedAt(), base.getTrigger(),
            BackupMode.INCREMENTAL, base.getArchiveName(), base.getId(), base.getId(), true,
            base.getOriginalBytes(), base.getArchiveBytes(), base.getDurationMillis(),
            base.getManifest(), Collections.emptyList(), Collections.emptyList()));
        new CatalogStore().save(repo, cycle);
        assertFalse(plan(true, BackupMode.INCREMENTAL, 5).isSparse());
    }

    @Test public void legacyExitRejectsDuplicateIdsInEveryModeBeforeCleanup() throws Exception {
        BackupVersion base = new CatalogStore().load(repo).getVersions().get(0);
        BackupCatalog duplicate = BackupCatalog.empty("World1", "World");
        duplicate.add(base);
        duplicate.add(base);
        new CatalogStore().save(repo, duplicate);
        Path orphan = Files.write(repo.resolve("20231114-221320-123-deadbeef-full.zip"),
            new byte[] {7});
        byte[] before = Files.readAllBytes(repo.resolve("index.json"));
        byte[] archiveBefore = Files.readAllBytes(repo.resolve(base.getArchiveName()));
        for (BackupMode mode : BackupMode.values()) {
            BackupException failure = assertThrows(BackupException.class, () ->
                repository.createBackup(world, repo, "World1", "World", mode,
                    BackupTrigger.EXIT, 10, 5, System.currentTimeMillis(),
                    new BackupCancellation(), CompressionProfile.BALANCED));
            assertEquals("worldbackup.error.catalog_corrupt", failure.getTranslationKey());
            assertArrayEquals(before, Files.readAllBytes(repo.resolve("index.json")));
            assertArrayEquals(archiveBefore, Files.readAllBytes(repo.resolve(base.getArchiveName())));
            assertArrayEquals(new byte[] {7}, Files.readAllBytes(orphan));
            try (java.util.stream.Stream<Path> files = Files.list(repo)) {
                assertEquals("corrupt catalog must not create or remove repository files", 3L,
                    files.count());
            }
        }
    }

    @Test public void baseMutationDuringDeltaPublicationIsCaughtBeforeCatalogCommit() throws Exception {
        repository.createBackup(world, repo, "World1", "World", BackupMode.INCREMENTAL,
            BackupTrigger.MANUAL, 10, 5, System.currentTimeMillis());
        BackupCatalog catalog = new CatalogStore().load(repo);
        Path base = repo.resolve(catalog.getVersions().get(0).getArchiveName());
        SnapshotPlan plan = plan(true, BackupMode.INCREMENTAL, 5);
        byte[] index = Files.readAllBytes(repo.resolve("index.json"));
        ArchiveStore archives = new ArchiveStore(new ArchiveStore.PublishOperations() {
            @Override public void move(Path source, Path target, java.nio.file.CopyOption... options)
                    throws java.io.IOException {
                Files.move(source, target, options);
                Files.write(base, new byte[] { 0 }, StandardOpenOption.APPEND);
            }
            @Override public java.io.OutputStream newOutputStream(Path target,
                    java.nio.file.OpenOption... options) throws java.io.IOException {
                return Files.newOutputStream(target, options);
            }
            @Override public void beforeFallbackMove(Path source) { }
        });
        BackupRepository writer = new BackupRepository(archives, new CatalogStore(),
            new SnapshotScanner(), new RetentionPlanner(), path -> Long.MAX_VALUE,
            System::currentTimeMillis, () -> "abcdef01");
        SnapshotInput input = new SnapshotInput(temp.newFolder("during-publication").toPath(),
            plan.getParentManifest(), Collections.singleton("same.dat"), Collections.emptySet(), plan);
        assertThrows(BackupException.class, () -> writer.createBackup(input, plan,
            BackupTrigger.MANUAL, System.currentTimeMillis(), new BackupCancellation()));
        assertArrayEquals(index, Files.readAllBytes(repo.resolve("index.json")));
        try (java.util.stream.Stream<Path> files = Files.list(repo)) {
            assertEquals(2L, files.filter(path -> path.toString().endsWith(".zip")).count());
        }
    }

    @Test public void cancellationWhileArchivePayloadIsBeingValidatedCannotSelectFull() throws Exception {
        byte[] large = new byte[16 * 1024 * 1024];
        new Random(77).nextBytes(large);
        Files.write(world.resolve("large.dat"), large);
        backup();
        BackupCancellation cancellation = new BackupCancellation();
        java.util.concurrent.atomic.AtomicReference<Throwable> failure = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<SnapshotPlan> result = new java.util.concurrent.atomic.AtomicReference<>();
        Thread validation = new Thread(() -> {
            try {
                result.set(repository.preflight(world, repo, "World1", "World", BackupMode.INCREMENTAL,
                    true, 10, 5, CompressionProfile.BALANCED, cancellation));
            } catch (Throwable caught) { failure.set(caught); }
        }, "preflight-cancellation-test");
        validation.start();
        boolean observedValidation = false;
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        try {
            while (validation.isAlive() && System.nanoTime() < deadline) {
                for (StackTraceElement frame : validation.getStackTrace()) {
                    if (frame.getClassName().equals(ArchiveStore.class.getName())) {
                        observedValidation = true;
                        cancellation.cancel();
                        break;
                    }
                }
                if (observedValidation) break;
                Thread.yield();
            }
            assertTrue("validation must enter ArchiveStore before cancellation", observedValidation);
        } finally {
            cancellation.cancel();
            validation.join(10000);
        }
        assertFalse(validation.isAlive());
        assertNull("cancelled validation cannot return a FULL plan", result.get());
        assertTrue(failure.get() instanceof BackupException);
        assertEquals("worldbackup.error.cancelled", ((BackupException) failure.get()).getTranslationKey());
    }

    @Test public void cancellationInsideCatalogParsingStopsBeforeFurtherValues() throws Exception {
        BackupCancellation cancellation = new BackupCancellation();
        AtomicInteger values = new AtomicInteger();
        CatalogStore observed = new CatalogStore((target, writer, guard) ->
            AtomicFiles.write(target, writer, guard), CatalogStore.MAX_INDEX_CHARS,
            () -> {
                if (values.incrementAndGet() == 2) cancellation.cancel();
            });
        BackupRepository planning = new BackupRepository(new ArchiveStore(), observed,
            new SnapshotScanner(), new RetentionPlanner(), path -> Long.MAX_VALUE,
            System::currentTimeMillis, () -> "abcdef02");
        BackupException failure = assertThrows(BackupException.class, () -> planning.preflight(
            world, repo, "World1", "World", BackupMode.INCREMENTAL, true, 10, 5,
            CompressionProfile.BALANCED, cancellation));
        assertEquals("worldbackup.error.cancelled", failure.getTranslationKey());
        assertTrue("cancelled catalog parse kept consuming values: " + values.get(), values.get() <= 3);
    }

    @Test public void cancellationInsideCommitCatalogRecheckStopsBeforeFurtherValues() throws Exception {
        SnapshotPlan plan = plan(true, BackupMode.INCREMENTAL, 5);
        BackupCancellation cancellation = new BackupCancellation();
        AtomicInteger values = new AtomicInteger();
        CatalogStore observed = new CatalogStore((target, writer, guard) ->
            AtomicFiles.write(target, writer, guard), CatalogStore.MAX_INDEX_CHARS,
            () -> {
                if (values.incrementAndGet() == 2) cancellation.cancel();
            });
        BackupRepository writer = new BackupRepository(new ArchiveStore(), observed,
            new SnapshotScanner(), new RetentionPlanner(), path -> Long.MAX_VALUE,
            System::currentTimeMillis, () -> "abcdef03");
        SnapshotInput input = new SnapshotInput(temp.newFolder("cancel-recheck").toPath(),
            plan.getParentManifest(), Collections.singleton("same.dat"), Collections.emptySet(), plan);
        BackupException failure = assertThrows(BackupException.class, () -> writer.createBackup(
            input, plan, BackupTrigger.MANUAL, System.currentTimeMillis(), cancellation));
        assertEquals("worldbackup.error.cancelled", failure.getTranslationKey());
        assertTrue("cancelled catalog recheck kept consuming values: " + values.get(), values.get() <= 3);
        assertEquals(1, new CatalogStore().load(repo).getVersions().size());
    }

    @Test public void unboundSnapshotInputCannotBeCommittedWithAPlan() throws Exception {
        SnapshotPlan plan = plan(true, BackupMode.INCREMENTAL, 5);
        SnapshotInput unbound = new SnapshotInput(temp.newFolder("unbound").toPath(),
            plan.getParentManifest(), Collections.singleton("same.dat"), Collections.emptySet());
        byte[] before = Files.readAllBytes(repo.resolve("index.json"));
        BackupException failure = assertThrows(BackupException.class, () -> repository.createBackup(
            unbound, plan, BackupTrigger.MANUAL, System.currentTimeMillis(), new BackupCancellation()));
        assertEquals("worldbackup.error.snapshot_plan", failure.getTranslationKey());
        assertArrayEquals(before, Files.readAllBytes(repo.resolve("index.json")));
    }
    private SnapshotPlan plan(boolean enabled, BackupMode mode, int increments) throws Exception {
        return repository.preflight(world, repo, "World1", "World", mode, enabled, 10,
            increments, CompressionProfile.BALANCED, new BackupCancellation());
    }
    private void backup() throws Exception {
        repository.createBackup(world, repo, "World1", "World", BackupMode.FULL,
            BackupTrigger.MANUAL, 10, 5, System.currentTimeMillis());
    }
}
