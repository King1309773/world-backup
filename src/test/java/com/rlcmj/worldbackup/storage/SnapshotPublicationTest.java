package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.*;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.Assert.*;

public class SnapshotPublicationTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private Path world;
    private Path repo;
    private SnapshotPlan plan;
    private SnapshotInput input;
    private byte[] originalIndex;

    @Before public void setup() throws Exception {
        world = temp.newFolder("world").toPath();
        repo = temp.newFolder("repo").toPath();
        Files.write(world.resolve("same.dat"), "same".getBytes(StandardCharsets.UTF_8));
        BackupRepository repository = new BackupRepository();
        repository.createBackup(world, repo, "World1", "World", BackupMode.FULL,
            BackupTrigger.MANUAL, 10, 5, System.currentTimeMillis());
        plan = repository.preflight(world, repo, "World1", "World", BackupMode.INCREMENTAL,
            true, 10, 5, CompressionProfile.BALANCED, new BackupCancellation());
        input = new SnapshotInput(temp.newFolder("stage").toPath(), plan.getParentManifest(),
            Collections.singleton("same.dat"), Collections.emptySet(), plan);
        originalIndex = Files.readAllBytes(repo.resolve("index.json"));
    }

    @Test public void parentMutationAfterIndexSerializationIsRejectedAtActualGuard() throws Exception {
        BackupVersion base = new CatalogStore().load(repo).getVersions().get(0);
        Path archive = repo.resolve(base.getArchiveName());
        CatalogStore store = new CatalogStore((target, writer, guard) ->
            AtomicFiles.write(target, output -> {
                writer.accept(output);
                Files.write(archive, new byte[] { 0 }, StandardOpenOption.APPEND);
            }, guard));
        BackupException failure = assertThrows(BackupException.class, () -> write(store,
            new BackupCancellation()));
        assertEquals("worldbackup.error.restore_chain", failure.getTranslationKey());
        assertArrayEquals(originalIndex, Files.readAllBytes(repo.resolve("index.json")));
        assertOnlyOriginalArchiveAndNoTransactionArtifacts();
    }

    @Test public void indexReplacementAfterBackupPreparationIsPreservedWhenGuardRejects() throws Exception {
        Path externalRepo = temp.newFolder("external-index").toPath();
        new CatalogStore().save(externalRepo, BackupCatalog.empty("World1", "External index"));
        byte[] externalIndex = Files.readAllBytes(externalRepo.resolve("index.json"));
        AtomicBoolean backupPrepared = new AtomicBoolean();
        CatalogStore store = new CatalogStore((target, writer, guard) ->
            AtomicFiles.write(target, writer, interceptGuard(guard, () -> {
                backupPrepared.set(Files.exists(target.resolveSibling("index.json.bak")));
                Files.write(target, externalIndex);
            })));
        BackupException failure = assertThrows(BackupException.class, () -> write(store,
            new BackupCancellation()));
        assertEquals("worldbackup.error.restore_chain", failure.getTranslationKey());
        assertTrue("mutation must run after the rollback backup is prepared", backupPrepared.get());
        assertArrayEquals(externalIndex, Files.readAllBytes(repo.resolve("index.json")));
        assertOnlyOriginalArchiveAndNoTransactionArtifacts();
    }

    @Test public void rejectedGuardNeverRollsBackOverAnExternalTarget() throws Exception {
        Path target = temp.newFolder("guard-rejection").toPath().resolve("index.json");
        Files.write(target, "original".getBytes(StandardCharsets.UTF_8));
        AtomicFiles.PublishGuard rejection = new AtomicFiles.PublishGuard() {
            @Override public void publish(AtomicFiles.IOAction action) throws IOException {
                throw new IOException("guard rejected");
            }
            @Override public void publish(AtomicFiles.IOAction action, AtomicFiles.IOAction rollback)
                    throws IOException {
                assertTrue(Files.exists(target.resolveSibling("index.json.bak")));
                Files.write(target, "external".getBytes(StandardCharsets.UTF_8));
                throw new IOException("guard rejected before publication started");
            }
            @Override public boolean supportsRollback() { return true; }
        };
        assertThrows(IOException.class, () -> AtomicFiles.write(target,
            output -> output.write("candidate".getBytes(StandardCharsets.UTF_8)), rejection));
        assertEquals("external", new String(Files.readAllBytes(target), StandardCharsets.UTF_8));
        assertFalse(Files.exists(target.resolveSibling("index.json.bak")));
        assertFalse(Files.exists(target.resolveSibling("index.json.tmp")));
    }

    @Test public void rejectedGuardPreservesAnExternalTargetCreatedAfterAbsentOriginal() throws Exception {
        Path target = temp.newFolder("absent-original").toPath().resolve("index.json");
        AtomicFiles.PublishGuard rejection = new AtomicFiles.PublishGuard() {
            @Override public void publish(AtomicFiles.IOAction action) throws IOException {
                throw new IOException("guard rejected");
            }
            @Override public void publish(AtomicFiles.IOAction action, AtomicFiles.IOAction rollback)
                    throws IOException {
                Files.write(target, "external".getBytes(StandardCharsets.UTF_8));
                throw new IOException("guard rejected before publication started");
            }
            @Override public boolean supportsRollback() { return true; }
        };
        assertThrows(IOException.class, () -> AtomicFiles.write(target,
            output -> output.write("candidate".getBytes(StandardCharsets.UTF_8)), rejection));
        assertTrue(Files.exists(target));
        assertEquals("external", new String(Files.readAllBytes(target), StandardCharsets.UTF_8));
        assertFalse(Files.exists(target.resolveSibling("index.json.tmp")));
    }

    @Test public void cancellationRemainsResponsiveDuringActualGuardRevalidation() throws Exception {
        BackupCancellation cancellation = new BackupCancellation();
        AtomicBoolean atGuard = new AtomicBoolean();
        CountDownLatch validating = new CountDownLatch(1);
        CountDownLatch releaseValidation = new CountDownLatch(1);
        CatalogStore store = new CatalogStore((target, writer, guard) ->
            AtomicFiles.write(target, writer, interceptGuard(guard, () -> atGuard.set(true))),
            CatalogStore.MAX_INDEX_CHARS, () -> {
                if (atGuard.get()) {
                    validating.countDown();
                    try { releaseValidation.await(); }
                    catch (InterruptedException failure) {
                        Thread.currentThread().interrupt();
                        throw new java.io.InterruptedIOException("test interrupted");
                    }
                }
            });
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread operation = new Thread(() -> {
            try { write(store, cancellation); }
            catch (Throwable caught) { failure.set(caught); }
        }, "planned-final-validation");
        operation.start();
        try {
            assertTrue("final guard never revalidated catalog", validating.await(3, TimeUnit.SECONDS));
            long started = System.nanoTime();
            cancellation.cancel();
            assertTrue("cancel waited for guard validation", System.nanoTime() - started
                < TimeUnit.SECONDS.toNanos(1));
            assertTrue("running guard work must finish before the operation ends", operation.isAlive());
        } finally {
            cancellation.cancel();
            releaseValidation.countDown();
            operation.join(5000);
        }
        assertFalse(operation.isAlive());
        assertTrue(failure.get() instanceof BackupException);
        assertEquals("worldbackup.error.cancelled", ((BackupException) failure.get()).getTranslationKey());
        assertArrayEquals(originalIndex, Files.readAllBytes(repo.resolve("index.json")));
        assertOnlyOriginalArchiveAndNoTransactionArtifacts();
    }

    @Test public void validationPreservesOriginalFailureAndFailedCleanupRecoveryArtifact() throws Exception {
        Throwable cause = new IllegalStateException("specific validation cause");
        BackupException expected = new BackupException("worldbackup.error.snapshot_plan", cause, "detail");
        CatalogStore store = new CatalogStore((target, writer, guard) ->
            AtomicFiles.write(target, writer, guard, new AtomicFiles.FileOperations() {
                @Override public void move(Path from, Path to, java.nio.file.CopyOption... options)
                        throws IOException { Files.move(from, to, options); }
                @Override public void copy(Path from, Path to, java.nio.file.CopyOption... options)
                        throws IOException { Files.copy(from, to, options); }
                @Override public boolean exists(Path path) { return Files.exists(path); }
                @Override public boolean deleteIfExists(Path path) throws IOException {
                    if (path.getFileName().toString().endsWith(".bak")) {
                        throw new IOException("backup cleanup failed");
                    }
                    return Files.deleteIfExists(path);
                }
            }));
        BackupException actual = assertThrows(BackupException.class, () -> store.save(repo,
            BackupCatalog.empty("World1", "Candidate"), new BackupCancellation(), () -> {
                throw expected;
            }));
        assertSame(expected, actual);
        assertSame(cause, actual.getCause());
        assertArrayEquals(new Object[] { "detail" }, actual.getArguments());
        assertEquals(1, actual.getSuppressed().length);
        assertEquals("backup cleanup failed", actual.getSuppressed()[0].getMessage());
        assertArrayEquals(originalIndex, Files.readAllBytes(repo.resolve("index.json")));
        assertArrayEquals(originalIndex, Files.readAllBytes(repo.resolve("index.json.bak")));
        assertFalse(Files.exists(repo.resolve("index.json.tmp")));
    }

    @Test public void oneArgumentGuardAlsoRunsValidationAndPreservesItsFailure() throws Exception {
        AtomicBoolean published = new AtomicBoolean();
        BackupException expected = new BackupException("worldbackup.error.snapshot_plan");
        CatalogStore store = new CatalogStore((target, writer, guard) ->
            guard.publish(() -> published.set(true)));
        BackupException actual = assertThrows(BackupException.class, () -> store.save(repo,
            BackupCatalog.empty("World1", "Candidate"), new BackupCancellation(), () -> {
                throw expected;
            }));
        assertSame(expected, actual);
        assertFalse(published.get());
    }

    private static AtomicFiles.PublishGuard interceptGuard(AtomicFiles.PublishGuard original,
                                                         AtomicFiles.IOAction before) {
        return new AtomicFiles.PublishGuard() {
            @Override public void publish(AtomicFiles.IOAction action) throws IOException {
                before.run();
                original.publish(action);
            }
            @Override public void publish(AtomicFiles.IOAction action, AtomicFiles.IOAction rollback)
                    throws IOException {
                before.run();
                original.publish(action, rollback);
            }
            @Override public boolean supportsRollback() { return original.supportsRollback(); }
        };
    }

    private void write(CatalogStore store, BackupCancellation cancellation) throws Exception {
        BackupRepository writer = new BackupRepository(new ArchiveStore(), store,
            new SnapshotScanner(), new RetentionPlanner(), path -> Long.MAX_VALUE,
            System::currentTimeMillis, () -> "abcdef04");
        writer.createBackup(input, plan, BackupTrigger.MANUAL, System.currentTimeMillis(), cancellation);
    }

    private void assertOnlyOriginalArchiveAndNoTransactionArtifacts() throws IOException {
        try (java.util.stream.Stream<Path> files = Files.list(repo)) {
            assertEquals(1L, files.filter(path -> path.toString().endsWith(".zip")).count());
        }
        assertFalse(Files.exists(repo.resolve("index.json.tmp")));
        assertFalse(Files.exists(repo.resolve("index.json.bak")));
    }
}
