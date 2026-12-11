package com.rlcmj.worldbackup.runtime;

import com.rlcmj.worldbackup.config.ConfigSnapshot;
import com.rlcmj.worldbackup.config.WorldBackupConfig;
import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupMode;
import com.rlcmj.worldbackup.core.BackupResult;
import com.rlcmj.worldbackup.core.BackupTrigger;
import com.rlcmj.worldbackup.core.CompressionProfile;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.*;

public class BackupCoordinatorPreflightTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    private final List<ExecutorService> executors = new ArrayList<>();
    private final List<PreflightRuntime> runtimes = new ArrayList<>();

    @After public void stopExecutors() {
        for (PreflightRuntime runtime : runtimes) {
            runtime.captureRelease.countDown();
            runtime.preflightRelease.countDown();
        }
        for (ExecutorService executor : executors) executor.shutdownNow();
    }

    @Test public void capturesOnServerThenValidatesInBackgroundBeforePreparing() throws Exception {
        PreflightRuntime runtime = new PreflightRuntime();
        runtime.blockPreflight = true;
        BackupCoordinator coordinator = coordinator(runtime, new ManualWatchdog(), 2000L);
        Thread serverThread = Thread.currentThread();

        assertTrue(coordinator.request(new Object(), BackupTrigger.MANUAL));
        assertTrue("preflight never started", runtime.preflightEntered.await(2, TimeUnit.SECONDS));
        assertSame(serverThread, runtime.captureThread);
        assertNotSame(serverThread, runtime.preflightThread);
        assertEquals(0, runtime.prepareCalls);
        assertTrue(coordinator.isBusy());

        runtime.preflightRelease.countDown();
        await(() -> !coordinator.isActive());
        assertEquals(1, runtime.captureCalls);
        assertEquals(1, runtime.prepareCalls);
        assertSame(runtime.capturedContext, runtime.stagedContext);
        assertSame(runtime.plan, runtime.stagedPlan);
        assertSame(runtime.capturedContext, runtime.jobContext);
        assertSame(runtime.plan, runtime.jobPlan);
    }

    @Test public void failedPreflightNeverPreparesWorld() throws Exception {
        PreflightRuntime runtime = new PreflightRuntime();
        runtime.failPreflight = true;
        BackupCoordinator coordinator = coordinator(runtime, new ManualWatchdog(), 2000L);

        assertTrue(coordinator.request(new Object(), BackupTrigger.MANUAL));
        await(() -> !coordinator.isActive() && runtime.messages.size() >= 2);

        assertEquals(1, runtime.preflightCalls);
        assertEquals(0, runtime.prepareCalls);
        assertTrue(runtime.triggers.isEmpty());
        assertEquals("worldbackup.message.failure", runtime.lastMessage());
    }

    @Test public void timeoutRetainsOwnershipUntilUncooperativeValidationActuallyReturns()
            throws Exception {
        PreflightRuntime runtime = new PreflightRuntime();
        runtime.blockPreflight = true;
        ManualWatchdog watchdog = new ManualWatchdog();
        BackupCoordinator coordinator = coordinator(runtime, watchdog, 2000L);
        Object server = new Object();
        assertTrue(coordinator.request(server, BackupTrigger.MANUAL));
        assertTrue(runtime.preflightEntered.await(2, TimeUnit.SECONDS));

        watchdog.fire();
        assertTrue(coordinator.isActive());
        assertFalse(coordinator.request(server, BackupTrigger.MANUAL));
        assertEquals(0, runtime.prepareCalls);

        runtime.preflightRelease.countDown();
        await(() -> !coordinator.isActive()
            && "worldbackup.error.timeout".equals(runtime.lastMessage()));
        assertEquals(0, runtime.prepareCalls);
        assertTrue(runtime.triggers.isEmpty());
        assertEquals("worldbackup.error.timeout", runtime.lastMessage());
    }

    @Test public void timeoutWhileCaptureRunsKeepsOwnershipAndPreventsValidation() throws Exception {
        PreflightRuntime runtime = new PreflightRuntime();
        runtime.blockCapture = true;
        ManualWatchdog watchdog = new ManualWatchdog();
        BackupCoordinator coordinator = coordinator(runtime, watchdog, 2000L);
        Thread requester = new Thread(() -> coordinator.request(new Object(), BackupTrigger.MANUAL));
        requester.start();
        try {
            assertTrue(runtime.captureEntered.await(2, TimeUnit.SECONDS));
            watchdog.fire();
            assertTrue(coordinator.isActive());
            assertEquals(0, runtime.preflightCalls);

            runtime.captureRelease.countDown();
            requester.join(2000L);
            await(() -> !coordinator.isActive());
            assertFalse(requester.isAlive());
            assertEquals(0, runtime.preflightCalls);
            assertEquals(0, runtime.prepareCalls);
        } finally {
            runtime.captureRelease.countDown();
            requester.join(2000L);
        }
    }

    @Test public void lateServerContinuationCannotPrepareAfterTimeout() throws Exception {
        PreflightRuntime runtime = new PreflightRuntime();
        runtime.deferContinuation = true;
        ManualWatchdog watchdog = new ManualWatchdog();
        BackupCoordinator coordinator = coordinator(runtime, watchdog, 2000L);
        assertTrue(coordinator.request(new Object(), BackupTrigger.MANUAL));
        assertTrue(runtime.continuationReady.await(2, TimeUnit.SECONDS));

        watchdog.fire();
        await(() -> !coordinator.isActive());
        runtime.continuation.run();

        assertEquals(0, runtime.prepareCalls);
        assertTrue(runtime.triggers.isEmpty());
    }

    @Test public void shutdownDeclinesExitUntilUncooperativePreflightReallyEnds() throws Exception {
        PreflightRuntime runtime = new PreflightRuntime();
        runtime.blockPreflight = true;
        BackupCoordinator coordinator = coordinator(runtime, new ManualWatchdog(), 30L);
        Object server = new Object();
        assertTrue(coordinator.request(server, BackupTrigger.MANUAL));
        assertTrue(runtime.preflightEntered.await(2, TimeUnit.SECONDS));

        coordinator.onServerStopping(server);

        assertTrue(coordinator.isActive());
        assertEquals(0, runtime.freezeCalls);
        assertEquals(0, runtime.prepareCalls);
        assertTrue(runtime.triggers.isEmpty());
        coordinator.onServerStopping(server);
        assertTrue(coordinator.isActive());
        assertEquals(0, runtime.freezeCalls);
        assertTrue(runtime.triggers.isEmpty());
        runtime.preflightRelease.countDown();
        await(() -> !coordinator.isActive());
        assertEquals(0, runtime.prepareCalls);
        assertTrue(runtime.triggers.isEmpty());
    }

    @Test public void continuationSubmissionFailureClearsWithoutFreezing() throws Exception {
        PreflightRuntime runtime = new PreflightRuntime();
        runtime.rejectContinuation = true;
        BackupCoordinator coordinator = coordinator(runtime, new ManualWatchdog(), 2000L);

        assertTrue(coordinator.request(new Object(), BackupTrigger.MANUAL));
        await(() -> !coordinator.isActive() && runtime.messages.size() >= 2);

        assertEquals(1, runtime.preflightCalls);
        assertEquals(0, runtime.prepareCalls);
        assertEquals("worldbackup.message.failure", runtime.lastMessage());
    }

    @Test public void validationSubmissionFailureCompletesAllOwnershipBarriers() throws Exception {
        PreflightRuntime runtime = new PreflightRuntime();
        BackupCoordinator coordinator = coordinator(runtime, new ManualWatchdog(), 30L);
        stagingWorker(coordinator).shutdownNow();

        assertTrue(coordinator.request(new Object(), BackupTrigger.MANUAL));
        await(() -> !coordinator.isActive() && runtime.messages.size() >= 2);

        assertEquals(1, runtime.captureCalls);
        assertEquals(0, runtime.preflightCalls);
        assertEquals(0, runtime.prepareCalls);
        assertEquals("worldbackup.message.failure", runtime.lastMessage());
    }

    @Test public void shutdownCancelsQueuedValidationAndLateWrapperNeverValidates() throws Exception {
        PreflightRuntime runtime = new PreflightRuntime();
        BackupCoordinator coordinator = coordinator(runtime, new ManualWatchdog(), 2000L);
        CountDownLatch occupied = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService staging = stagingWorker(coordinator);
        staging.submit(() -> {
            occupied.countDown();
            try { release.await(); }
            catch (InterruptedException ignored) { }
        });
        assertTrue(occupied.await(2, TimeUnit.SECONDS));
        Object server = new Object();
        try {
            assertTrue(coordinator.request(server, BackupTrigger.MANUAL));
            coordinator.onServerStopping(server);
            assertFalse(coordinator.isActive());
            assertEquals(0, runtime.preflightCalls);
            assertEquals(0, runtime.prepareCalls);
            assertEquals(Collections.singletonList(BackupTrigger.EXIT), runtime.triggers);
        } finally {
            release.countDown();
        }
        staging.submit(() -> { }).get(2, TimeUnit.SECONDS);
        assertEquals(0, runtime.preflightCalls);
        assertEquals(0, runtime.prepareCalls);
    }

    @Test public void claimedValidationWrapperCannotTouchRepositoryAfterExit() throws Exception {
        PreflightRuntime runtime = new PreflightRuntime();
        BackupCoordinator coordinator = coordinator(runtime, new ManualWatchdog(), 2000L);
        ClaimedExecutor staging = new ClaimedExecutor();
        executors.add(staging);
        java.lang.reflect.Field field = BackupCoordinator.class.getDeclaredField("stagingWorker");
        field.setAccessible(true);
        field.set(coordinator, staging);
        Object server = new Object();
        try {
            assertTrue(coordinator.request(server, BackupTrigger.MANUAL));
            assertTrue(staging.claimed.await(2, TimeUnit.SECONDS));

            coordinator.onServerStopping(server);

            assertFalse(coordinator.isActive());
            assertEquals(Collections.singletonList(BackupTrigger.EXIT), runtime.triggers);
            assertEquals(0, runtime.preflightCalls);
            staging.allowDelegate.countDown();
            assertTrue(staging.returned.await(2, TimeUnit.SECONDS));
            assertEquals(0, runtime.preflightCalls);
            assertEquals(0, runtime.prepareCalls);
            assertEquals(Collections.singletonList(BackupTrigger.EXIT), runtime.triggers);
        } finally {
            staging.allowDelegate.countDown();
        }
    }

    @Test public void exitCapturesOnceAndUsesFullFreezeWithoutPreflight() throws Exception {
        PreflightRuntime runtime = new PreflightRuntime();
        BackupCoordinator coordinator = coordinator(runtime, new ManualWatchdog(), 2000L);

        coordinator.onServerStopping(new Object());

        assertEquals(1, runtime.captureCalls);
        assertEquals(0, runtime.preflightCalls);
        assertEquals(1, runtime.freezeCalls);
        assertSame(runtime.capturedContext, runtime.exitContext);
        assertSame(runtime.capturedContext, runtime.jobContext);
        assertNull(runtime.jobPlan);
        assertEquals(Collections.singletonList(BackupTrigger.EXIT), runtime.triggers);
    }

    @Test public void configurationEditedDuringValidationCannotChangeStagingOrArchiveJob()
            throws Exception {
        BackupMode previousMode = WorldBackupConfig.mode;
        CompressionProfile previousProfile = WorldBackupConfig.compressionProfile;
        String previousPath = WorldBackupConfig.backupPath;
        boolean previousIncremental = WorldBackupConfig.incrementalSnapshotEnabled;
        int previousVersions = WorldBackupConfig.maxVersions;
        int previousIncrements = WorldBackupConfig.incrementsPerBase;
        PreflightRuntime runtime = null;
        try {
            WorldBackupConfig.mode = BackupMode.INCREMENTAL;
            WorldBackupConfig.compressionProfile = CompressionProfile.FAST;
            WorldBackupConfig.backupPath = "backups-original";
            WorldBackupConfig.incrementalSnapshotEnabled = true;
            WorldBackupConfig.maxVersions = 6;
            WorldBackupConfig.incrementsPerBase = 3;
            Path game = temporary.newFolder("game").toPath();
            Path source = temporary.newFolder("world").toPath();
            ConfigSnapshot config = ConfigSnapshot.capture(game, source);
            BackupCoordinator.BackupContext context = new BackupCoordinator.BackupContext(
                source, config.getBackupRoot().resolve("world"), "world", "World", config, 42L);
            runtime = new PreflightRuntime(context);
            runtime.blockPreflight = true;
            BackupCoordinator coordinator = coordinator(runtime, new ManualWatchdog(), 2000L);
            assertTrue(coordinator.request(new Object(), BackupTrigger.MANUAL));
            assertTrue(runtime.preflightEntered.await(2, TimeUnit.SECONDS));

            WorldBackupConfig.mode = BackupMode.OVERWRITE;
            WorldBackupConfig.compressionProfile = CompressionProfile.SMALL;
            WorldBackupConfig.backupPath = "backups-changed";
            WorldBackupConfig.incrementalSnapshotEnabled = false;
            WorldBackupConfig.maxVersions = 99;
            WorldBackupConfig.incrementsPerBase = 99;
            runtime.preflightRelease.countDown();
            await(() -> !coordinator.isActive());

            assertSame(context, runtime.stagedContext);
            assertSame(context, runtime.jobContext);
            assertEquals(1, runtime.captureCalls);
            assertEquals(config.getBackupRoot().resolve("world"), runtime.lastJob.repository);
            assertEquals(BackupMode.INCREMENTAL, runtime.lastJob.mode);
            assertEquals(CompressionProfile.FAST, runtime.lastJob.compressionProfile);
            assertEquals(6, runtime.lastJob.maxVersions);
            assertEquals(3, runtime.lastJob.incrementsPerBase);
            assertEquals(42L, runtime.lastJob.startedAtMillis);
            assertTrue(context.config.isIncrementalSnapshotEnabled());
        } finally {
            if (runtime != null) runtime.preflightRelease.countDown();
            WorldBackupConfig.mode = previousMode;
            WorldBackupConfig.compressionProfile = previousProfile;
            WorldBackupConfig.backupPath = previousPath;
            WorldBackupConfig.incrementalSnapshotEnabled = previousIncremental;
            WorldBackupConfig.maxVersions = previousVersions;
            WorldBackupConfig.incrementsPerBase = previousIncrements;
        }
    }

    private BackupCoordinator coordinator(PreflightRuntime runtime, ManualWatchdog watchdog,
                                           long shutdownWaitMillis) throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        executors.add(worker);
        runtimes.add(runtime);
        runtime.serverExecutor = Executors.newSingleThreadExecutor();
        executors.add(runtime.serverExecutor);
        BackupCoordinator coordinator = new BackupCoordinator(runtime, worker, watchdog, System::nanoTime,
            TimeUnit.MINUTES.toNanos(30L), TimeUnit.MILLISECONDS.toNanos(shutdownWaitMillis));
        executors.add(stagingWorker(coordinator));
        return coordinator;
    }

    private static void await(Check condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3L);
        while (!condition.ok() && System.nanoTime() < deadline) Thread.sleep(5L);
        assertTrue(condition.ok());
    }

    private static ExecutorService stagingWorker(BackupCoordinator coordinator) throws Exception {
        java.lang.reflect.Field field = BackupCoordinator.class.getDeclaredField("stagingWorker");
        field.setAccessible(true);
        return (ExecutorService) field.get(coordinator);
    }

    private interface Check { boolean ok(); }

    private static final class ManualWatchdog implements BackupCoordinator.Watchdog {
        private Runnable command;
        @Override public BackupCoordinator.Cancellable schedule(Runnable command, long delay) {
            this.command = command;
            return () -> { };
        }
        void fire() { command.run(); }
    }

    /** Models an executor that has claimed a wrapper before cancellation reaches it. */
    private static final class ClaimedExecutor extends AbstractExecutorService {
        final CountDownLatch claimed = new CountDownLatch(1);
        final CountDownLatch allowDelegate = new CountDownLatch(1);
        final CountDownLatch returned = new CountDownLatch(1);
        final AtomicBoolean shutdown = new AtomicBoolean();

        @Override public Future<?> submit(Runnable task) {
            CompletableFuture<Void> result = new CompletableFuture<>();
            Thread thread = new Thread(() -> {
                claimed.countDown();
                boolean waiting = true;
                while (waiting) {
                    try {
                        allowDelegate.await();
                        waiting = false;
                    } catch (InterruptedException ignored) { }
                }
                try {
                    // Cancellation of the Future does not prove this wrapper has returned.
                    task.run();
                    result.complete(null);
                } catch (Throwable failure) {
                    result.completeExceptionally(failure);
                } finally {
                    returned.countDown();
                }
            }, "claimed-preflight-wrapper");
            thread.setDaemon(true);
            thread.start();
            return result;
        }
        @Override public void execute(Runnable task) { submit(task); }
        @Override public void shutdown() { shutdown.set(true); }
        @Override public List<Runnable> shutdownNow() {
            shutdown.set(true);
            allowDelegate.countDown();
            return Collections.emptyList();
        }
        @Override public boolean isShutdown() { return shutdown.get(); }
        @Override public boolean isTerminated() {
            return shutdown.get() && returned.getCount() == 0L;
        }
        @Override public boolean awaitTermination(long timeout, TimeUnit unit)
                throws InterruptedException {
            return returned.await(timeout, unit) && shutdown.get();
        }
    }

    private static final class PreflightRuntime implements BackupCoordinator.Runtime {
        final Object capturedContext;
        final Object plan = new Object();
        final CountDownLatch preflightEntered = new CountDownLatch(1);
        final CountDownLatch preflightRelease = new CountDownLatch(1);
        final CountDownLatch captureEntered = new CountDownLatch(1);
        final CountDownLatch captureRelease = new CountDownLatch(1);
        final CountDownLatch continuationReady = new CountDownLatch(1);
        final List<BackupTrigger> triggers = Collections.synchronizedList(new ArrayList<>());
        final List<String> messages = Collections.synchronizedList(new ArrayList<>());
        volatile boolean blockPreflight;
        volatile boolean blockCapture;
        volatile boolean failPreflight;
        volatile boolean deferContinuation;
        volatile boolean rejectContinuation;
        volatile int captureCalls;
        volatile int preflightCalls;
        volatile int prepareCalls;
        volatile int freezeCalls;
        volatile int schedules;
        volatile Thread captureThread;
        volatile Thread preflightThread;
        volatile Object stagedContext;
        volatile Object stagedPlan;
        volatile Object jobContext;
        volatile Object jobPlan;
        volatile Object exitContext;
        volatile Runnable continuation;
        volatile ExecutorService serverExecutor;
        volatile BackupCoordinator.BackupJob lastJob;

        private PreflightRuntime() { this(new Object()); }
        private PreflightRuntime(Object capturedContext) { this.capturedContext = capturedContext; }

        public Object captureBackupContext(Object server, BackupTrigger trigger) {
            captureCalls++;
            captureThread = Thread.currentThread();
            captureEntered.countDown();
            while (blockCapture && captureRelease.getCount() != 0L) {
                try { captureRelease.await(); }
                catch (InterruptedException ignored) { }
            }
            return capturedContext;
        }
        public Object preflight(Object context, BackupCancellation cancellation) throws Exception {
            preflightCalls++;
            preflightThread = Thread.currentThread();
            preflightEntered.countDown();
            while (blockPreflight && preflightRelease.getCount() != 0L) {
                try { preflightRelease.await(); }
                catch (InterruptedException ignored) { }
            }
            if (failPreflight) throw new IllegalStateException("preflight failed");
            return plan;
        }
        @Override public boolean normalBackupsEnabled(Object server) { return true; }
        @Override public boolean exitBackupEnabled(Object server) { return true; }
        @Override public Object freeze(Object server) {
            freezeCalls++;
            return new Object();
        }
        public Object freeze(Object server, Object context) {
            exitContext = context;
            return freeze(server);
        }
        @Override public Object prepareSnapshot(Object server) {
            prepareCalls++;
            return new Object();
        }
        public Object stageSnapshot(Object prepared, BackupCancellation cancellation,
                                    Object context, Object preflightPlan) {
            stagedContext = context;
            stagedPlan = preflightPlan;
            return prepared;
        }
        @Override public void unfreeze(Object snapshot) { }
        @Override public BackupCoordinator.BackupJob createJob(Object server, Object snapshot,
                                                                BackupTrigger trigger) {
            return new BackupCoordinator.BackupJob(Paths.get("world"), Paths.get("repo"),
                "world", "World", BackupMode.FULL, trigger, 10, 5, 0L);
        }
        public BackupCoordinator.BackupJob createJob(Object server, Object snapshot,
                BackupTrigger trigger, Object context, Object preflightPlan) {
            jobContext = context;
            jobPlan = preflightPlan;
            if (context instanceof BackupCoordinator.BackupContext) {
                BackupCoordinator.BackupContext captured = (BackupCoordinator.BackupContext) context;
                ConfigSnapshot config = captured.config;
                return new BackupCoordinator.BackupJob(Paths.get("world"), captured.repository,
                    captured.worldId, captured.displayName, config.getMode(), trigger,
                    config.getMaxVersions(), config.getIncrementsPerBase(), captured.startedAtMillis,
                    config.getCompressionProfile(), null, null);
            }
            return createJob(server, snapshot, trigger);
        }
        @Override public BackupResult run(BackupCoordinator.BackupJob job,
                                          BackupCancellation cancellation) {
            triggers.add(job.trigger);
            lastJob = job;
            return BackupResult.success("version", 0L, 0L, 0L);
        }
        @Override public void schedule(Object server, Runnable command) {
            schedules++;
            if (schedules == 2 && (deferContinuation || rejectContinuation)) {
                if (rejectContinuation) throw new IllegalStateException("server closed");
                continuation = command;
                continuationReady.countDown();
                return;
            }
            if (schedules == 1) command.run();
            else serverExecutor.submit(command);
        }
        @Override public void message(String key, Object... arguments) { messages.add(key); }
        String lastMessage() { return messages.get(messages.size() - 1); }
    }
}
