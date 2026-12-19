package com.rlcmj.worldbackup.runtime;

import org.junit.Test;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;
import com.rlcmj.worldbackup.storage.BackupRepository;
import com.rlcmj.worldbackup.storage.SnapshotPlan;
import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupMode;
import com.rlcmj.worldbackup.core.BackupResult;
import com.rlcmj.worldbackup.core.BackupTrigger;
import com.rlcmj.worldbackup.core.CompressionProfile;
import com.rlcmj.worldbackup.progress.ProgressSink;
import com.rlcmj.worldbackup.progress.ProgressSnapshot;
import com.rlcmj.worldbackup.progress.ProgressStage;
import com.rlcmj.worldbackup.progress.ProgressStatus;
import com.rlcmj.worldbackup.progress.ProgressStep;
import com.rlcmj.worldbackup.progress.ProgressUnit;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.Assert.*;

public class BackupProgressTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    @Test public void coordinatorExposesAcceptedBackupProgress() {
        boolean present = java.util.Arrays.stream(BackupCoordinator.class.getDeclaredMethods())
            .anyMatch(method -> method.getName().equals("getBackupProgress"));
        assertTrue("accepted backup progress API is missing", present);
    }

    @Test public void acceptedBackupKeepsOneSessionUntilCleanupAndFiltersServerIdentity() throws Exception {
        QueueWorker worker = new QueueWorker();
        RecordingRuntime runtime = new RecordingRuntime();
        BackupCoordinator coordinator = coordinator(runtime, worker);
        Object server = new Object();
        assertTrue(coordinator.request(server, BackupTrigger.MANUAL));
        await(() -> !worker.tasks.isEmpty());
        ProgressSnapshot running = coordinator.getBackupProgress(server);
        assertFalse(running.isTerminal());
        assertNull(coordinator.getBackupProgress(new Object()));
        assertNull(coordinator.getBackupProgress((Object) null));
        assertFalse(coordinator.request(new Object(), BackupTrigger.MANUAL));
        assertEquals(running.getOperationId(), coordinator.getBackupProgress(server).getOperationId());
        runtime.beforeCleanup = () -> assertFalse(coordinator.getBackupProgress(server).isTerminal());
        worker.runNext();
        assertEquals(ProgressStatus.SUCCEEDED, coordinator.getBackupProgress(server).getStatus());
        assertFalse(coordinator.isBusy());
        assertTrue(runtime.sinks.size() >= 4);
        for (ProgressSink sink : runtime.sinks) assertSame(runtime.sinks.get(0), sink);
        ProgressSink old = runtime.sinks.get(0);
        assertTrue(coordinator.request(server, BackupTrigger.WORLD_LOAD));
        await(() -> !worker.tasks.isEmpty());
        long next = coordinator.getBackupProgress(server).getOperationId();
        old.begin(ProgressStage.ARCHIVE_WRITE, ProgressUnit.BYTES, 999).complete();
        assertNotEquals(running.getOperationId(), next);
        assertEquals(next, coordinator.getBackupProgress(server).getOperationId());
        runtime.beforeCleanup = () -> { };
        worker.runNext();
        runtime.enabled = false;
        assertFalse(coordinator.request(server, BackupTrigger.MANUAL));
        assertEquals(next, coordinator.getBackupProgress(server).getOperationId());
    }

    @Test public void cleanupRetryStaysRunningAndOnlyAcceptedRetryPublishesFailure() throws Exception {
        QueueWorker worker = new QueueWorker();
        RecordingRuntime runtime = new RecordingRuntime();
        BackupCoordinator coordinator = coordinator(runtime, worker);
        Object server = new Object();
        runtime.cleanupFailures = 1;
        coordinator.request(server, BackupTrigger.MANUAL);
        await(() -> !worker.tasks.isEmpty());
        worker.runNext();
        assertTrue(coordinator.isBusy());
        assertEquals(ProgressStage.CLEANUP, coordinator.getBackupProgress(server).getStage());
        assertFalse(coordinator.getBackupProgress(server).isTerminal());
        coordinator.retryPending(server);
        assertEquals(ProgressStatus.FAILED, coordinator.getBackupProgress(server).getStatus());
        assertFalse(coordinator.isBusy());
    }

    @Test public void queuedWatchdogAndCompletionSchedulingFailureNeverPublishEarlySuccess() throws Exception {
        QueueWorker worker = new QueueWorker();
        RecordingRuntime runtime = new RecordingRuntime();
        AtomicReference<Runnable> timeout = new AtomicReference<>();
        BackupCoordinator coordinator = new BackupCoordinator(runtime, worker,
            (command, delay) -> { timeout.set(command); return () -> { }; },
            System::nanoTime, TimeUnit.MINUTES.toNanos(30), TimeUnit.SECONDS.toNanos(2));
        Object server = new Object();
        runtime.deferServer = true;
        assertTrue(coordinator.request(server, BackupTrigger.MANUAL));
        timeout.get().run();
        assertFalse(coordinator.getBackupProgress(server).isTerminal());
        runtime.serverCallbacks.remove().run();
        runtime.serverCallbacks.remove().run();
        assertEquals(ProgressStatus.FAILED, coordinator.getBackupProgress(server).getStatus());
        runtime.deferServer = false;
        assertTrue(coordinator.request(server, BackupTrigger.MANUAL));
        await(() -> !worker.tasks.isEmpty());
        runtime.rejectServer = true;
        worker.runNext();
        assertFalse(coordinator.getBackupProgress(server).isTerminal());
        runtime.rejectServer = false;
        coordinator.retryPending(server);
        assertEquals(ProgressStatus.FAILED, coordinator.getBackupProgress(server).getStatus());
    }

    @Test public void restoreTerminalWaitsForClientAndDuplicateOldCallbackCannotClearNewRestore() {
        QueueWorker worker = new QueueWorker();
        RecordingRuntime runtime = new RecordingRuntime();
        BackupCoordinator coordinator = coordinator(runtime, worker);
        runtime.executeClientThenThrow = true;
        int[] delivered = {0};
        assertTrue(coordinator.requestRestore(progress -> {
            progress.begin(ProgressStage.RESTORE_VALIDATE, ProgressUnit.ARCHIVES, 1).complete();
            assertFalse(coordinator.getRestoreProgress().isTerminal());
            return Paths.get("first");
        }, new BackupCoordinator.RestoreCallback() {
            @Override public void succeeded(Path path) {
                delivered[0]++;
                assertEquals(ProgressStatus.SUCCEEDED, coordinator.getRestoreProgress().getStatus());
                runtime.executeClientThenThrow = false;
                assertTrue(coordinator.requestRestore(sink -> Paths.get("next"), callback()));
            }
            @Override public void failed(Throwable failure) { throw new AssertionError(failure); }
        }));
        worker.runNext();
        long next = coordinator.getRestoreProgress().getOperationId();
        assertTrue(coordinator.isRestoreActive());
        coordinator.retryClientCallbacks();
        assertEquals(1, delivered[0]);
        assertTrue(coordinator.isRestoreActive());
        assertEquals(next, coordinator.getRestoreProgress().getOperationId());
        worker.runNext();
        assertFalse(coordinator.getRestoreProgress().isTerminal());
        assertTrue(coordinator.isRestoreActive());
        runtime.clientCallbacks.remove().run();
        assertEquals(ProgressStatus.SUCCEEDED, coordinator.getRestoreProgress().getStatus());
        assertFalse(coordinator.isRestoreActive());
    }

    @Test public void skippedAutomaticAndExitBackupsPublishSkippedTerminalStatusAndTriggerMessages() throws Exception {
        QueueWorker worker = new QueueWorker();
        RecordingRuntime runtime = new RecordingRuntime();
        runtime.customResult = BackupResult.skipped("v1", 5L, 0L);
        BackupCoordinator coordinator = coordinator(runtime, worker);
        Object server = new Object();

        assertTrue(coordinator.request(server, BackupTrigger.SCHEDULED));
        await(() -> !worker.tasks.isEmpty());
        worker.runNext();
        ProgressSnapshot scheduled = coordinator.getBackupProgress(server);
        assertEquals(ProgressStatus.SKIPPED, scheduled.getStatus());
        assertEquals(-1, scheduled.getPercent());
        assertTrue(runtime.triggerMessages.contains("SCHEDULED:worldbackup.message.start"));
        assertTrue(runtime.triggerMessages.contains("SCHEDULED:worldbackup.message.skipped_unchanged"));

        coordinator.onServerStopping(server);
        ProgressSnapshot exit = coordinator.getBackupProgress(server);
        assertEquals(ProgressStatus.SKIPPED, exit.getStatus());
        assertEquals(-1, exit.getPercent());
        assertTrue(runtime.triggerMessages.contains("EXIT:worldbackup.message.skipped_unchanged"));
    }

    @Test public void synchronousExitOwnsItsSessionAndSkippedExitLeavesLastResult() {
        QueueWorker worker = new QueueWorker();
        RecordingRuntime runtime = new RecordingRuntime();
        BackupCoordinator coordinator = coordinator(runtime, worker);
        Object server = new Object();
        runtime.beforeCleanup = () -> assertFalse(coordinator.getBackupProgress(server).isTerminal());
        coordinator.onServerStopping(server);
        ProgressSnapshot exit = coordinator.getBackupProgress(server);
        assertEquals(ProgressStatus.SUCCEEDED, exit.getStatus());
        runtime.enabled = false;
        coordinator.onServerStopping(server);
        assertEquals(exit.getOperationId(), coordinator.getBackupProgress(server).getOperationId());
    }

    @Test public void sparseStageCountsOnlySelectedBytesIncludingCustomCopierAndEmptyFiles() throws Exception {
        Path game = temp.newFolder("sparse").toPath();
        Path world = Files.createDirectory(game.resolve("world"));
        Path repo = Files.createDirectory(game.resolve("repo"));
        Files.write(world.resolve("same"), new byte[1000]);
        Files.write(world.resolve("change"), new byte[10]);
        BackupRepository repository = new BackupRepository();
        repository.createBackup(world, repo, "world", "World", BackupMode.INCREMENTAL,
            BackupTrigger.MANUAL, 10, 5, System.currentTimeMillis());
        Files.write(world.resolve("change"), new byte[17]);
        Files.write(world.resolve("empty"), new byte[0]);
        SnapshotPlan plan = repository.preflight(world, repo, "world", "World",
            BackupMode.INCREMENTAL, true, 10, 5, CompressionProfile.BALANCED,
            new BackupCancellation());
        assertTrue(plan.isSparse());
        long[] total = {-1}, copied = {0}, observed = {0};
        ProgressSink sink = (stage, unit, bytes) -> {
            if (stage == ProgressStage.STAGE_FILES) total[0] = bytes;
            return new ProgressStep() {
                @Override public void advance(long amount) {
                    if (stage == ProgressStage.STAGE_FILES) copied[0] += amount;
                    if (stage == ProgressStage.SCAN_FILES) observed[0] += amount;
                }
                @Override public void set(long value) {
                    if (stage == ProgressStage.STAGE_FILES) copied[0] = value;
                }
                @Override public void complete() { }
            };
        };
        WorldSnapshotController.StagedSnapshot staged = new WorldSnapshotController.NioSnapshotStager(
            game.resolve("staging"), store -> Long.MAX_VALUE, (source, target) -> Files.copy(source, target))
            .stage(world, new BackupCancellation(), Collections.singleton(repo), plan, sink);
        try {
            assertEquals(17, total[0]); assertEquals(17, copied[0]);
            assertEquals(3, observed[0]);
            assertTrue(Files.exists(staged.root().resolve("empty")));
            assertFalse(Files.exists(staged.root().resolve("same")));
        } finally { staged.close(); }
    }

    @Test public void transferFallbackReportsEachWrittenByteExactlyOnce() throws Exception {
        Path game = temp.newFolder("copy").toPath();
        byte[] payload = new byte[196613];
        Path source = Files.write(game.resolve("source"), payload);
        long[] bytes = {0}; int[] advances = {0};
        ProgressStep step = new ProgressStep() {
            @Override public void advance(long amount) { bytes[0] += amount; advances[0]++; }
            @Override public void set(long value) { }
            @Override public void complete() { }
        };
        SnapshotFileCopier.copy(source, game.resolve("target"), new BackupCancellation(),
            (input, offset, count, output) -> 0L, step);
        assertEquals(payload.length, bytes[0]);
        assertEquals(4, advances[0]);
        assertArrayEquals(payload, Files.readAllBytes(game.resolve("target")));
    }

    @Test public void deferredShutdownKeepsRunningUntilWorkerAndCleanupReallyEnd() throws Exception {
        deferredCleanup(0, false, ProgressStatus.CANCELLED);
    }

    @Test public void exhaustedDeferredCleanupFailsWhenOwnershipIsAbandoned() throws Exception {
        deferredCleanup(3, false, ProgressStatus.FAILED);
    }

    @Test public void rejectedDeferredCleanupFailsWhenOwnershipIsAbandoned() throws Exception {
        deferredCleanup(0, true, ProgressStatus.FAILED);
    }

    private void deferredCleanup(int cleanupFailures, boolean rejectCleanup, ProgressStatus expected)
            throws Exception {
        QueueWorker worker = new QueueWorker();
        RecordingRuntime runtime = new RecordingRuntime();
        runtime.blockRun = true;
        runtime.snapshotCleanupFailures = cleanupFailures;
        BackupCoordinator coordinator = new BackupCoordinator(runtime, worker,
            (command, delay) -> () -> { }, System::nanoTime, TimeUnit.MINUTES.toNanos(30),
            TimeUnit.MILLISECONDS.toNanos(1));
        Object server = new Object();
        coordinator.request(server, BackupTrigger.MANUAL);
        await(() -> !worker.tasks.isEmpty());
        Thread running = new Thread(worker::runNext);
        running.start();
        try {
            assertTrue(runtime.runEntered.await(3, TimeUnit.SECONDS));
            long id = coordinator.getBackupProgress(server).getOperationId();
            assertEquals(100, coordinator.getBackupProgress(server).getPercent());
            assertFalse(coordinator.getBackupProgress(server).isTerminal());
            coordinator.onServerStopping(server);
            assertTrue(coordinator.isBusy());
            assertEquals(id, coordinator.getBackupProgress(server).getOperationId());
            assertFalse(coordinator.getBackupProgress(server).isTerminal());
            runtime.beforeCleanup = () -> assertFalse(coordinator.getBackupProgress(server).isTerminal());
            worker.reject = rejectCleanup;
            runtime.runRelease.countDown();
            running.join(3000);
            assertFalse(running.isAlive());
            if (!rejectCleanup) {
                await(() -> !worker.tasks.isEmpty());
                worker.runNext();
            }
            assertEquals(expected, coordinator.getBackupProgress(server).getStatus());
            assertFalse(coordinator.isBusy());
            assertEquals(Collections.singletonList(BackupTrigger.MANUAL), runtime.triggers);
        } finally { runtime.runRelease.countDown(); running.join(3000); }
    }

    @Test public void oldQueuedFinishCannotReplaceSynchronousExitSession() throws Exception {
        QueueWorker worker = new QueueWorker();
        RecordingRuntime runtime = new RecordingRuntime();
        BackupCoordinator coordinator = coordinator(runtime, worker);
        Object server = new Object();
        coordinator.request(server, BackupTrigger.MANUAL);
        await(() -> !worker.tasks.isEmpty());
        ProgressSink old = runtime.sinks.get(0);
        long oldId = coordinator.getBackupProgress(server).getOperationId();
        runtime.deferServer = true;
        worker.runNext();
        assertFalse(coordinator.getBackupProgress(server).isTerminal());
        runtime.beforeExitRun = () -> {
            long exitId = coordinator.getBackupProgress(server).getOperationId();
            assertNotEquals(oldId, exitId);
            int messages = runtime.messages.size();
            runtime.serverCallbacks.remove().run();
            assertEquals("superseded normal completion must be ignored", messages, runtime.messages.size());
            old.begin(ProgressStage.ARCHIVE_WRITE, ProgressUnit.BYTES, 999).complete();
            assertEquals(exitId, coordinator.getBackupProgress(server).getOperationId());
            assertFalse(coordinator.getBackupProgress(server).isTerminal());
        };
        coordinator.onServerStopping(server);
        assertEquals(ProgressStatus.SUCCEEDED, coordinator.getBackupProgress(server).getStatus());
        assertNotEquals(oldId, coordinator.getBackupProgress(server).getOperationId());
    }

    @Test public void restoreSubmissionRejectionFailsSynchronouslyAndBusyRejectionDoesNotReplaceProgress() {
        QueueWorker worker = new QueueWorker();
        RecordingRuntime runtime = new RecordingRuntime();
        BackupCoordinator coordinator = coordinator(runtime, worker);
        assertTrue(coordinator.requestRestore(progress -> Paths.get("first"), callback()));
        long id = coordinator.getRestoreProgress().getOperationId();
        assertFalse(coordinator.requestRestore(progress -> Paths.get("busy"), callback()));
        assertEquals(id, coordinator.getRestoreProgress().getOperationId());
        worker.runNext();
        runtime.clientCallbacks.remove().run();
        worker.reject = true;
        int[] failed = {0};
        assertFalse(coordinator.requestRestore(progress -> Paths.get("rejected"),
            new BackupCoordinator.RestoreCallback() {
                @Override public void succeeded(Path path) { fail("submission must fail"); }
                @Override public void failed(Throwable failure) { failed[0]++; }
            }));
        assertEquals(1, failed[0]);
        assertFalse(coordinator.isRestoreActive());
        assertEquals(ProgressStatus.FAILED, coordinator.getRestoreProgress().getStatus());
    }

    @Test public void completedServerReferenceIsWeakAndClearedOriginNeverMatches() throws Exception {
        QueueWorker worker = new QueueWorker();
        RecordingRuntime runtime = new RecordingRuntime();
        BackupCoordinator coordinator = coordinator(runtime, worker);
        Object server = new Object();
        coordinator.onServerStopping(server);
        java.lang.reflect.Field last = BackupCoordinator.class.getDeclaredField("lastBackupProgress");
        last.setAccessible(true);
        Object retained = last.get(coordinator);
        java.lang.reflect.Field origin = retained.getClass().getDeclaredField("origin");
        origin.setAccessible(true);
        java.lang.ref.WeakReference<?> reference = (java.lang.ref.WeakReference<?>) origin.get(retained);
        assertSame(server, reference.get());
        reference.clear();
        assertNull(coordinator.getBackupProgress(server));
        assertNull(coordinator.getBackupProgress((Object) null));
    }

    @Test public void shutdownOwnsTerminalPublicationBeforeOldSnapshotCleanupReturns() throws Exception {
        QueueWorker worker = new QueueWorker();
        RecordingRuntime runtime = new RecordingRuntime();
        BackupCoordinator coordinator = coordinator(runtime, worker);
        Object server = new Object();
        coordinator.request(server, BackupTrigger.MANUAL);
        await(() -> !worker.tasks.isEmpty());
        runtime.deferServer = true;
        worker.runNext();
        AtomicReference<ProgressSnapshot> duringCleanup = new AtomicReference<>();
        runtime.beforeSnapshotCleanup = () -> {
            runtime.serverCallbacks.remove().run();
            duringCleanup.set(coordinator.getBackupProgress(server));
        };
        coordinator.onServerStopping(server);
        assertEquals(ProgressStatus.RUNNING, duringCleanup.get().getStatus());
        assertEquals(ProgressStatus.SUCCEEDED, coordinator.getBackupProgress(server).getStatus());
        assertNotEquals(duringCleanup.get().getOperationId(), coordinator.getBackupProgress(server).getOperationId());
    }

    @Test public void capturedContextPreflightQueuesServerContinuationWithSameSink() throws Exception {
        QueueWorker worker = new QueueWorker();
        RecordingRuntime runtime = new RecordingRuntime();
        runtime.captureContext = true;
        BackupCoordinator coordinator = coordinator(runtime, worker);
        Object server = new Object();
        coordinator.request(server, BackupTrigger.MANUAL);
        await(() -> !runtime.serverCallbacks.isEmpty());
        assertEquals(ProgressStage.PREFLIGHT, coordinator.getBackupProgress(server).getStage());
        runtime.serverCallbacks.remove().run();
        await(() -> !worker.tasks.isEmpty());
        worker.runNext();
        assertEquals(5, runtime.sinks.size());
        for (ProgressSink sink : runtime.sinks) assertSame(runtime.sinks.get(0), sink);
        assertEquals(ProgressStatus.SUCCEEDED, coordinator.getBackupProgress(server).getStatus());
    }

    @Test public void directCopyReportsBoundedChunksAndEmptyCopyReportsNoBytes() throws Exception {
        Path game = temp.newFolder("direct").toPath();
        byte[] payload = new byte[9 * 1024 * 1024 + 17];
        Path source = Files.write(game.resolve("source"), payload);
        long[] bytes = {0}, largest = {0};
        ProgressStep step = new ProgressStep() {
            @Override public void advance(long amount) {
                bytes[0] += amount; largest[0] = Math.max(largest[0], amount);
            }
            @Override public void set(long value) { }
            @Override public void complete() { }
        };
        SnapshotFileCopier.copy(source, game.resolve("target"), new BackupCancellation(), step);
        assertEquals(payload.length, bytes[0]);
        assertTrue(largest[0] > 0 && largest[0] <= 8L * 1024 * 1024);
        Path empty = Files.write(game.resolve("empty"), new byte[0]);
        SnapshotFileCopier.copy(empty, game.resolve("empty-target"), new BackupCancellation(), step);
        assertEquals(payload.length, bytes[0]);
        assertEquals(0, Files.size(game.resolve("empty-target")));
    }

    @Test public void throwingSnapshotObserverCannotPreventStagingOrCleanup() throws Exception {
        Path game = temp.newFolder("broken-step").toPath();
        Path world = Files.createDirectory(game.resolve("world"));
        Files.write(world.resolve("payload"), new byte[33]);
        ProgressSink broken = (stage, unit, total) -> new ProgressStep() {
            @Override public void advance(long amount) { throw new IllegalStateException("observer"); }
            @Override public void set(long value) { throw new IllegalStateException("observer"); }
            @Override public void complete() { throw new IllegalStateException("observer"); }
        };
        WorldSnapshotController.StagedSnapshot staged = new WorldSnapshotController.NioSnapshotStager(
            game.resolve("staging")).stage(world, new BackupCancellation(), Collections.emptySet(),
                null, broken);
        Path detached = staged.root();
        assertEquals(33, Files.size(detached.resolve("payload")));
        staged.close();
        assertFalse(Files.exists(detached));
    }

    @Test public void skippedExitWhileRestoreRunsDoesNotCreateBackupProgress() {
        QueueWorker worker = new QueueWorker();
        RecordingRuntime runtime = new RecordingRuntime();
        BackupCoordinator coordinator = coordinator(runtime, worker);
        Object server = new Object();
        coordinator.requestRestore(progress -> Paths.get("restore"), callback());
        coordinator.onServerStopping(server);
        assertNull(coordinator.getBackupProgress(server));
        assertFalse(coordinator.getRestoreProgress().isTerminal());
        worker.runNext(); runtime.clientCallbacks.remove().run();
    }

    @Test public void failedRestoreRemainsRunningUntilAcceptedClientFailureCallback() {
        QueueWorker worker = new QueueWorker();
        RecordingRuntime runtime = new RecordingRuntime();
        BackupCoordinator coordinator = coordinator(runtime, worker);
        int[] failed = {0};
        coordinator.requestRestore(progress -> { throw new java.io.IOException("restore"); },
            new BackupCoordinator.RestoreCallback() {
                @Override public void succeeded(Path path) { fail("restore failed"); }
                @Override public void failed(Throwable failure) {
                    assertEquals(ProgressStatus.FAILED, coordinator.getRestoreProgress().getStatus());
                    failed[0]++;
                }
            });
        worker.runNext();
        assertTrue(coordinator.isRestoreActive());
        assertFalse(coordinator.getRestoreProgress().isTerminal());
        runtime.clientCallbacks.remove().run();
        assertEquals(1, failed[0]);
        assertFalse(coordinator.isRestoreActive());
    }

    @Test public void throwingRestoreCallbackIsNotDeliveredAgainByRetry() {
        QueueWorker worker = new QueueWorker();
        RecordingRuntime runtime = new RecordingRuntime();
        BackupCoordinator coordinator = coordinator(runtime, worker);
        runtime.executeClientThenThrow = true;
        int[] delivered = {0};
        coordinator.requestRestore(progress -> Paths.get("restored"),
            new BackupCoordinator.RestoreCallback() {
                @Override public void succeeded(Path path) {
                    delivered[0]++; throw new IllegalStateException("callback");
                }
                @Override public void failed(Throwable failure) { fail("restore succeeded"); }
            });
        worker.runNext();
        coordinator.retryClientCallbacks();
        assertEquals(1, delivered[0]);
        assertEquals(ProgressStatus.SUCCEEDED, coordinator.getRestoreProgress().getStatus());
        assertFalse(coordinator.isRestoreActive());
    }

    private static BackupCoordinator.RestoreCallback callback() {
        return new BackupCoordinator.RestoreCallback() {
            @Override public void succeeded(Path path) { }
            @Override public void failed(Throwable failure) { throw new AssertionError(failure); }
        };
    }
    private static BackupCoordinator coordinator(RecordingRuntime runtime, QueueWorker worker) {
        return new BackupCoordinator(runtime, worker, (command, delay) -> () -> { },
            System::nanoTime, TimeUnit.MINUTES.toNanos(30), TimeUnit.SECONDS.toNanos(2));
    }
    private static void await(BooleanSupplier ready) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!ready.getAsBoolean() && System.nanoTime() < deadline) Thread.yield();
        assertTrue("worker was not submitted", ready.getAsBoolean());
    }
    static final class QueueWorker extends AbstractExecutorService {
        final Queue<Runnable> tasks = new ConcurrentLinkedQueue<>();
        boolean reject;
        @Override public void execute(Runnable command) {
            if (reject) throw new RejectedExecutionException();
            tasks.add(command);
        }
        void runNext() { tasks.remove().run(); }
        @Override public void shutdown() { }
        @Override public List<Runnable> shutdownNow() { return Collections.emptyList(); }
        @Override public boolean isShutdown() { return false; }
        @Override public boolean isTerminated() { return false; }
        @Override public boolean awaitTermination(long t, TimeUnit u) { return true; }
    }
    static final class RecordingRuntime implements BackupCoordinator.Runtime {
        final List<ProgressSink> sinks = new CopyOnWriteArrayList<>();
        final Queue<Runnable> serverCallbacks = new ConcurrentLinkedQueue<>();
        final Queue<Runnable> clientCallbacks = new ConcurrentLinkedQueue<>();
        boolean enabled = true, deferServer, rejectServer, executeClientThenThrow, captureContext;
        boolean blockRun;
        final CountDownLatch runEntered = new CountDownLatch(1), runRelease = new CountDownLatch(1);
        final List<BackupTrigger> triggers = new CopyOnWriteArrayList<>();
        final List<String> messages = new CopyOnWriteArrayList<>();
        final List<String> triggerMessages = new CopyOnWriteArrayList<>();
        BackupResult customResult;
        int cleanupFailures, snapshotCleanupFailures;
        Runnable beforeCleanup = () -> { };
        Runnable beforeExitRun = () -> { };
        Runnable beforeSnapshotCleanup = () -> { };
        @Override public boolean normalBackupsEnabled(Object server) { return enabled; }
        @Override public boolean exitBackupEnabled(Object server) { return enabled; }
        @Override public Object captureBackupContext(Object server, BackupTrigger trigger) {
            return captureContext ? server : null;
        }
        @Override public Object captureBackupContext(Object server, BackupTrigger trigger, ProgressSink sink) {
            sinks.add(sink); return captureBackupContext(server, trigger);
        }
        @Override public Object preflight(Object context, BackupCancellation cancel, ProgressSink sink) {
            sinks.add(sink); return context;
        }
        @Override public Object freeze(Object server) { return server; }
        @Override public Object prepareSnapshot(Object server, BackupCancellation cancel, ProgressSink sink) {
            sinks.add(sink); return server;
        }
        @Override public Object stageSnapshot(Object prepared, BackupCancellation cancel,
                                              Object context, Object plan, ProgressSink sink) {
            sinks.add(sink); return prepared;
        }
        @Override public void unfreeze(Object snapshot) {
            beforeCleanup.run();
            if (cleanupFailures-- > 0) throw new IllegalStateException("cleanup");
        }
        @Override public void releaseWorlds(Object snapshot) { }
        @Override public void cleanupSnapshot(Object snapshot) {
            beforeCleanup.run(); beforeSnapshotCleanup.run();
            if (snapshotCleanupFailures-- > 0) throw new IllegalStateException("snapshot cleanup");
        }
        @Override public BackupCoordinator.BackupJob createJob(Object server, Object snapshot,
                                                               BackupTrigger trigger) {
            return new BackupCoordinator.BackupJob(Paths.get("world"), Paths.get("repo"),
                "world", "World", BackupMode.FULL, trigger, 10, 5, 0);
        }
        @Override public BackupResult run(BackupCoordinator.BackupJob job, BackupCancellation cancel) {
            return customResult != null ? customResult : BackupResult.success("version", 0, 0, 0);
        }
        @Override public BackupResult run(BackupCoordinator.BackupJob job,
                                          BackupCancellation cancel, ProgressSink sink) {
            sinks.add(sink);
            sink.begin(ProgressStage.ARCHIVE_WRITE, ProgressUnit.BYTES, 1).complete();
            triggers.add(job.trigger);
            if (job.trigger == BackupTrigger.EXIT) beforeExitRun.run();
            if (blockRun && job.trigger != BackupTrigger.EXIT) {
                runEntered.countDown();
                boolean done = false;
                while (!done) {
                    try { runRelease.await(); done = true; } catch (InterruptedException ignored) { }
                }
            }
            return run(job, cancel);
        }
        @Override public void schedule(Object server, Runnable command) {
            if (rejectServer) throw new RejectedExecutionException();
            if (deferServer || captureContext && Thread.currentThread().getName().equals("World Backup Staging")) {
                serverCallbacks.add(command);
            } else command.run();
        }
        @Override public void scheduleClient(Runnable command) {
            if (executeClientThenThrow) { command.run(); throw new RejectedExecutionException(); }
            clientCallbacks.add(command);
        }
        @Override public void message(String key, Object... args) { messages.add(key); }
        @Override public void backupMessage(BackupTrigger trigger, String key, Object... args) {
            triggerMessages.add((trigger == null ? "NULL" : trigger.name()) + ":" + key);
            message(key, args);
        }
    }
}
