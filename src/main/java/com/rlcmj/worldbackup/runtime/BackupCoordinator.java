package com.rlcmj.worldbackup.runtime;

import com.rlcmj.worldbackup.config.ConfigSnapshot;
import com.rlcmj.worldbackup.config.WorldBackupConfig;
import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackgroundIoLimiter;
import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.BackupMode;
import com.rlcmj.worldbackup.core.BackupResult;
import com.rlcmj.worldbackup.core.BackupTrigger;
import com.rlcmj.worldbackup.core.CompressionProfile;
import com.rlcmj.worldbackup.storage.BackupRepository;
import com.rlcmj.worldbackup.storage.SnapshotInput;
import com.rlcmj.worldbackup.storage.SnapshotPlan;
import com.rlcmj.worldbackup.progress.OperationProgress;
import com.rlcmj.worldbackup.progress.ProgressKind;
import com.rlcmj.worldbackup.progress.ProgressSink;
import com.rlcmj.worldbackup.progress.ProgressSnapshot;
import com.rlcmj.worldbackup.progress.ProgressStage;
import com.rlcmj.worldbackup.progress.ProgressUnit;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.text.TextComponentTranslation;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.lang.ref.WeakReference;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public final class BackupCoordinator {
    private static final Logger LOGGER = LogManager.getLogger("World Backup");
    private static final long DEFAULT_TIMEOUT_NANOS = TimeUnit.MINUTES.toNanos(30);
    private static final long DEFAULT_SHUTDOWN_WAIT_NANOS = TimeUnit.SECONDS.toNanos(30);
    private static final int MAX_FINISH_CLEANUP_ATTEMPTS = 3;

    private final Runtime runtime;
    private final ExecutorService worker;
    private final ExecutorService stagingWorker;
    private final Watchdog watchdog;
    private final NanoClock clock;
    private final long timeoutNanos;
    private final long shutdownWaitNanos;
    private final AtomicReference<ActiveBackup> active = new AtomicReference<>();
    private final AtomicBoolean restoreActive = new AtomicBoolean();
    private final AtomicReference<ActiveMaintenance> maintenance = new AtomicReference<>();
    private final AtomicBoolean shutdownArbitrating = new AtomicBoolean();
    private final ConcurrentLinkedQueue<Runnable> pendingClientCallbacks =
        new ConcurrentLinkedQueue<>();
    private final Object arbitration = new Object();
    private volatile BackupProgress lastBackupProgress;
    private volatile OperationProgress lastRestoreProgress;

    public interface ClientBridge {
        Path gameDir();
        void scheduleClient(Runnable command);
        void sendMessage(String key, Object... arguments);

        ClientBridge HEADLESS = new ClientBridge() {
            @Override public Path gameDir() {
                return java.nio.file.Paths.get(".").toAbsolutePath().normalize();
            }
            @Override public void scheduleClient(Runnable command) { command.run(); }
            @Override public void sendMessage(String key, Object... arguments) { }
        };
    }

    public BackupCoordinator() {
        this(ClientBridge.HEADLESS);
    }

    public BackupCoordinator(ClientBridge clientBridge) {
        this(new MinecraftRuntime(clientBridge), newDaemonExecutor("World Backup Worker"),
            new ScheduledWatchdog(), System::nanoTime, DEFAULT_TIMEOUT_NANOS,
            DEFAULT_SHUTDOWN_WAIT_NANOS);
    }

    BackupCoordinator(Runtime runtime, ExecutorService worker, Watchdog watchdog,
                      NanoClock clock, long timeoutNanos, long shutdownWaitNanos) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.worker = Objects.requireNonNull(worker, "worker");
        this.stagingWorker = newDaemonExecutor("World Backup Staging");
        this.watchdog = Objects.requireNonNull(watchdog, "watchdog");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.timeoutNanos = timeoutNanos;
        this.shutdownWaitNanos = shutdownWaitNanos;
    }

    public boolean request(MinecraftServer server, BackupTrigger trigger) {
        return request((Object) server, trigger);
    }

    public boolean requestSilently(MinecraftServer server, BackupTrigger trigger) {
        return requestSilently((Object) server, trigger);
    }

    boolean request(Object server, BackupTrigger trigger) {
        return request(server, trigger, true);
    }

    boolean requestSilently(Object server, BackupTrigger trigger) {
        return request(server, trigger, false);
    }

    private boolean request(Object server, BackupTrigger trigger, boolean notifyBusy) {
        Objects.requireNonNull(server, "server");
        Objects.requireNonNull(trigger, "trigger");
        if (!runtime.normalBackupsEnabled(server)) {
            runtime.message("worldbackup.message.disabled");
            return false;
        }
        ActiveBackup candidate = new ActiveBackup(server, trigger, clock.nanoTime());
        synchronized (arbitration) {
            if (restoreActive.get() || maintenance.get() != null || shutdownArbitrating.get()
                    || !active.compareAndSet(null, candidate)) {
                if (notifyBusy) runtime.message("worldbackup.message.busy");
                return false;
            }
            candidate.progress = new BackupProgress(server, clock);
            lastBackupProgress = candidate.progress;
        }
        runtime.message("worldbackup.message.start");
        try {
            candidate.watchdog = watchdog.schedule(() -> timeout(candidate), timeoutNanos);
            runtime.schedule(server, () -> captureAndStart(candidate));
        } catch (Throwable schedulingFailure) {
            candidate.preflightDone.complete(null);
            candidate.preparationDone.complete(null);
            candidate.stageDone.complete(null);
            candidate.workerDone.complete(null);
            failBeforeWorker(candidate, schedulingFailure);
        }
        return true;
    }

    public boolean requestRestore(RestoreOperation operation, RestoreCallback callback) {
        Objects.requireNonNull(operation, "operation");
        return requestRestore(progress -> operation.run(), callback);
    }

    public boolean requestRestore(ProgressRestoreOperation operation, RestoreCallback callback) {
        Objects.requireNonNull(operation, "operation");
        Objects.requireNonNull(callback, "callback");
        final OperationProgress progress;
        synchronized (arbitration) {
            if (active.get() != null || maintenance.get() != null || shutdownArbitrating.get()
                    || !restoreActive.compareAndSet(false, true)) {
                runtime.message("worldbackup.message.busy");
                return false;
            }
            progress = new OperationProgress(ProgressKind.RESTORE, clock::nanoTime);
            lastRestoreProgress = progress;
        }
        final ProgressSink sink = ProgressSink.safe(progress);
        final AtomicBoolean delivered = new AtomicBoolean();
        try {
            worker.submit(() -> {
                Path restored = null;
                Throwable failure = null;
                try {
                    restored = operation.run(sink);
                } catch (Throwable restoreFailure) {
                    failure = restoreFailure;
                }
                final Path completedPath = restored;
                final Throwable completedFailure = failure;
                Runnable completion = () -> {
                    if (!delivered.compareAndSet(false, true)) return;
                    restoreActive.set(false);
                    if (completedFailure == null) progress.succeed(); else progress.fail();
                    if (completedFailure == null) callback.succeeded(completedPath);
                    else callback.failed(completedFailure);
                };
                try {
                    runtime.scheduleClient(completion);
                } catch (Throwable schedulingFailure) {
                    pendingClientCallbacks.add(completion);
                }
            });
        } catch (Throwable submissionFailure) {
            if (delivered.compareAndSet(false, true)) {
                restoreActive.set(false);
                progress.fail();
                callback.failed(submissionFailure);
            }
            return false;
        }
        return true;
    }

    public boolean isBusy() {
        synchronized (arbitration) {
            return active.get() != null || restoreActive.get()
                || maintenance.get() != null || shutdownArbitrating.get();
        }
    }

    public boolean isRestoreActive() {
        return restoreActive.get();
    }

    public ProgressSnapshot getBackupProgress(MinecraftServer server) {
        return getBackupProgress((Object) server);
    }

    ProgressSnapshot getBackupProgress(Object server) {
        BackupProgress progress = lastBackupProgress;
        return server != null && progress != null && progress.origin.get() == server
            ? progress.operation.snapshot() : null;
    }

    public ProgressSnapshot getRestoreProgress() {
        OperationProgress progress = lastRestoreProgress;
        return progress == null ? null : progress.snapshot();
    }

    public <T> boolean requestMaintenance(MaintenanceOperation<T> operation,
                                          MaintenanceCallback<T> callback) {
        Objects.requireNonNull(operation, "operation");
        Objects.requireNonNull(callback, "callback");
        ActiveMaintenance candidate = new ActiveMaintenance();
        synchronized (arbitration) {
            if (active.get() != null || restoreActive.get()
                    || shutdownArbitrating.get()
                    || !maintenance.compareAndSet(null, candidate)) {
                runtime.message("worldbackup.message.busy");
                return false;
            }
        }
        try {
            worker.submit(() -> {
                T result = null;
                Throwable failure = null;
                try {
                    result = operation.run();
                } catch (Throwable operationFailure) {
                    failure = operationFailure;
                }
                final T completedResult = result;
                final Throwable completedFailure = failure;
                candidate.completion = () -> {
                    if (completedFailure == null) callback.succeeded(completedResult);
                    else callback.failed(completedFailure);
                };
                Runnable completion = () -> finishMaintenance(candidate);
                try {
                    runtime.scheduleClient(completion);
                } catch (Throwable schedulingFailure) {
                    pendingClientCallbacks.add(completion);
                } finally {
                    // Signals the whole worker action, including publishing (or safely
                    // queueing) its terminal callback. Shutdown may rely on this to
                    // begin an EXIT backup without racing repository maintenance.
                    candidate.workerDone.complete(null);
                }
            });
        } catch (Throwable submissionFailure) {
            candidate.workerDone.complete(null);
            candidate.terminal.set(true);
            maintenance.compareAndSet(candidate, null);
            callback.failed(submissionFailure);
            return false;
        }
        return true;
    }

    private void finishMaintenance(ActiveMaintenance candidate) {
        candidate.terminal.compareAndSet(false, true);
        maintenance.compareAndSet(candidate, null);
        if (candidate.callbackDelivered.compareAndSet(false, true)) {
            Runnable completion = candidate.completion;
            if (completion != null) completion.run();
        }
    }

    public void retryClientCallbacks() {
        Runnable callback;
        while ((callback = pendingClientCallbacks.poll()) != null) callback.run();
    }

    @FunctionalInterface
    public interface RestoreOperation { Path run() throws Exception; }

    @FunctionalInterface
    public interface ProgressRestoreOperation { Path run(ProgressSink progress) throws Exception; }

    public interface RestoreCallback {
        void succeeded(Path restored);
        void failed(Throwable failure);
    }

    @FunctionalInterface
    public interface MaintenanceOperation<T> { T run() throws Exception; }

    public interface MaintenanceCallback<T> {
        void succeeded(T result);
        void failed(Throwable failure);
    }

    public void onServerStopping(MinecraftServer server) {
        onServerStopping((Object) server);
    }

    void onServerStopping(Object server) {
        ActiveMaintenance stoppingMaintenance;
        boolean stoppingRestore;
        synchronized (arbitration) {
            if (!shutdownArbitrating.compareAndSet(false, true)) {
                runtime.message("worldbackup.message.exit_skipped_busy");
                return;
            }
            stoppingRestore = restoreActive.get();
            stoppingMaintenance = maintenance.get();
        }
        try {
            if (stoppingRestore) {
                runtime.message("worldbackup.message.exit_skipped_busy");
                return;
            }
            if (stoppingMaintenance != null) {
                try {
                    stoppingMaintenance.workerDone.get(shutdownWaitNanos,
                        TimeUnit.NANOSECONDS);
                    stoppingMaintenance.terminal.compareAndSet(false, true);
                    maintenance.compareAndSet(stoppingMaintenance, null);
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    runtime.message("worldbackup.message.exit_skipped_busy");
                    return;
                } catch (ExecutionException | TimeoutException failure) {
                    runtime.message("worldbackup.message.exit_skipped_busy");
                    return;
                }
            }
            ActiveBackup current = active.get();
            Object snapshot = null;
            boolean ownsActive = current != null && current.server == server
                && current.shutdown.compareAndSet(false, true);
            if (current != null && !ownsActive) {
                runtime.message("worldbackup.message.exit_skipped_busy");
                return;
            }
            long startedNanos = ownsActive ? current.startedNanos : clock.nanoTime();
            BackupResult exitResult = null;
            BackupProgress exitProgress = null;
            Throwable failure = null;
            boolean cleanupDeferred = false;
            try {
                if (ownsActive) {
                    current.cancelWatchdog();
                    current.cancelQueuedPreparation();
                    current.stageResult.completeExceptionally(
                        new CancellationException("Server stopping"));
                    cancelWorker(current);
                    snapshot = current.snapshot;
                    try {
                        waitForCleanup(current);
                        snapshot = current.snapshot;
                        if (!current.worldsReleased) releaseActiveWorlds(current);
                        if (snapshot != null && current.worldsReleased) {
                            current.progress.begin(ProgressStage.CLEANUP);
                            runtime.cleanupSnapshot(snapshot);
                            current.snapshot = null;
                            snapshot = null;
                        }
                        current.progress.operation.cancel();
                    } catch (TimeoutException | InterruptedException waitFailure) {
                        if (waitFailure instanceof InterruptedException) {
                            Thread.currentThread().interrupt();
                        }
                        failure = waitFailure;
                        cleanupDeferred = true;
                        deferCleanupAndRelease(current, snapshot);
                        if (!current.worldsReleased) {
                            try {
                                releaseActiveWorlds(current);
                            } catch (Throwable releaseFailure) {
                                failure.addSuppressed(releaseFailure);
                            }
                        }
                    }
                }
                if (!cleanupDeferred && runtime.exitBackupEnabled(server)) {
                    exitProgress = new BackupProgress(server, clock);
                    lastBackupProgress = exitProgress;
                    exitProgress.begin(ProgressStage.PREFLIGHT);
                    Object context = runtime.captureBackupContext(server, BackupTrigger.EXIT,
                        exitProgress.sink);
                    exitProgress.begin(ProgressStage.SAVE_WORLD);
                    if (snapshot == null) snapshot = runtime.freeze(server, context, exitProgress.sink);
                    BackupJob job = runtime.createJob(server, snapshot, BackupTrigger.EXIT,
                        context, null);
                    exitResult = runtime.run(job, new BackupCancellation(), exitProgress.sink);
                }
            } catch (Throwable operationFailure) {
                failure = operationFailure;
            } finally {
                if (snapshot != null && !cleanupDeferred) {
                    try {
                        if (exitProgress != null) exitProgress.begin(ProgressStage.CLEANUP);
                        else if (ownsActive) current.progress.begin(ProgressStage.CLEANUP);
                        runtime.unfreeze(snapshot);
                    } catch (Throwable cleanupFailure) {
                        if (failure == null) failure = cleanupFailure;
                        else failure.addSuppressed(cleanupFailure);
                    }
                }
                if (ownsActive && !cleanupDeferred) {
                    if (failure != null) current.progress.operation.fail();
                    else current.progress.operation.cancel();
                    current.finished.set(true);
                    active.compareAndSet(current, null);
                }
            }
            if (exitProgress != null) {
                if (failure == null && exitResult != null && exitResult.isSuccess()) {
                    exitProgress.operation.succeed();
                } else exitProgress.operation.fail();
            }
            if (failure != null) {
                LOGGER.error("Exit backup failed after {} s", secondsSince(startedNanos), failure);
                runtime.message("worldbackup.message.failure", secondsSince(startedNanos),
                    errorComponent(failure));
            } else if (exitResult != null && exitResult.isSuccess()) {
                runtime.message("worldbackup.message.success", secondsSince(startedNanos));
            } else if (exitResult != null) {
                LOGGER.error("Exit backup failed after {} s: {}", secondsSince(startedNanos),
                    exitResult.getErrorKey());
                runtime.message("worldbackup.message.failure", secondsSince(startedNanos),
                    new TextComponentTranslation(exitResult.getErrorKey()));
            }
        } finally {
            shutdownArbitrating.set(false);
        }
    }

    private void releaseActiveWorlds(ActiveBackup backup) throws Exception {
        if (backup.worldsReleased) return;
        if (backup.snapshot != null) runtime.releaseWorlds(backup.snapshot);
        else if (backup.prepared != null) runtime.releasePrepared(backup.prepared);
        backup.worldsReleased = true;
    }

    boolean isActive() {
        return active.get() != null;
    }

    public void retryPending(MinecraftServer server) {
        retryPending((Object) server);
    }

    void retryPending(Object server) {
        ActiveBackup current = active.get();
        if (current == null || current.server != server || !current.finishPending.get()) return;
        dispatchFinish(current);
    }

    private void captureAndStart(ActiveBackup backup) {
        if (!backup.preflightState.compareAndSet(ActiveBackup.PREFLIGHT_QUEUED,
                ActiveBackup.PREFLIGHT_CAPTURING)) return;
        Throwable failure = null;
        boolean legacy = false;
        boolean submitted = false;
        boolean consumeCaptureInterrupt = false;
        try {
            if (backup.shutdown.get() || backup.terminal.get()) return;
            backup.startPreparation(Thread.currentThread());
            try {
                backup.progress.begin(ProgressStage.PREFLIGHT);
                backup.context = runtime.captureBackupContext(backup.server, backup.trigger,
                    backup.progress.sink);
            } finally {
                consumeCaptureInterrupt = backup.finishPreparation(Thread.currentThread());
            }
            synchronized (backup) {
                if (backup.shutdown.get() || backup.terminal.get()) return;
                if (backup.context == null) {
                    legacy = true;
                } else {
                    backup.preflightState.set(ActiveBackup.PREFLIGHT_VALIDATION_QUEUED);
                    backup.preflightTask = stagingWorker.submit(() -> preflight(backup));
                    submitted = true;
                }
            }
        } catch (Throwable captureFailure) {
            failure = captureFailure;
        } finally {
            if (consumeCaptureInterrupt) Thread.interrupted();
            if (!submitted) {
                backup.preflightState.set(ActiveBackup.PREFLIGHT_DONE);
                backup.preflightDone.complete(null);
                if (!legacy) backup.cancelQueuedPreparation();
            }
        }
        if (failure != null) failBeforeWorker(backup, failure);
        else if (legacy) begin(backup);
    }

    private void preflight(ActiveBackup backup) {
        if (!backup.preflightState.compareAndSet(ActiveBackup.PREFLIGHT_VALIDATION_QUEUED,
                ActiveBackup.PREFLIGHT_VALIDATING)) return;
        Throwable failure = null;
        backup.preflightThread = Thread.currentThread();
        try {
            backup.cancellation.check();
            backup.plan = runtime.preflight(backup.context, backup.cancellation, backup.progress.sink);
            backup.cancellation.check();
            synchronized (backup) {
                if (!backup.shutdown.get() && !backup.terminal.get()) {
                    runtime.schedule(backup.server, () -> begin(backup));
                }
            }
        } catch (Throwable validationFailure) {
            failure = validationFailure;
        } finally {
            backup.preflightThread = null;
            backup.preflightState.set(ActiveBackup.PREFLIGHT_DONE);
            backup.preflightDone.complete(null);
            if (failure != null || backup.shutdown.get() || backup.terminal.get()) {
                backup.cancelQueuedPreparation();
            }
        }
        if (failure != null) failBeforeWorker(backup, failure);
    }

    private void begin(ActiveBackup backup) {
        if (!backup.preparationState.compareAndSet(ActiveBackup.PREPARATION_QUEUED,
                ActiveBackup.PREPARATION_CLAIMED)) return;
        if (backup.shutdown.get() || backup.terminal.get()) {
            backup.stageDone.complete(null);
            backup.workerDone.complete(null);
            backup.preparationDone.complete(null);
            return;
        }
        boolean consumePreparationInterrupt = false;
        try {
            backup.startPreparation(Thread.currentThread());
            try {
                backup.progress.begin(ProgressStage.SAVE_WORLD);
                backup.prepared = runtime.prepareSnapshot(backup.server,
                    backup.cancellation, backup.progress.sink);
            } finally {
                consumePreparationInterrupt =
                    backup.finishPreparation(Thread.currentThread());
            }
            backup.stageTask = stagingWorker.submit(() -> stageSnapshot(backup));
            backup.snapshot = awaitStaging(backup);
            if (backup.terminal.get() || backup.shutdown.get()) {
                releasePreparedWorlds(backup);
                backup.workerDone.complete(null);
                return;
            }
            backup.job = runtime.createJob(backup.server, backup.snapshot, backup.trigger,
                backup.context, backup.plan);
            if (backup.terminal.get() || backup.shutdown.get()) {
                backup.workerDone.complete(null);
                return;
            }
            backup.progress.begin(ProgressStage.RESUME_WORLD);
            runtime.releaseWorlds(backup.snapshot);
            backup.worldsReleased = true;
            if (backup.terminal.get() || backup.shutdown.get()) {
                backup.workerDone.complete(null);
                return;
            }
            backup.workerTask = worker.submit(() -> runWorker(backup));
        } catch (Throwable failure) {
            if (backup.stageTask == null) backup.stageDone.complete(null);
            releasePreparedWorlds(backup, failure);
            if (backup.workerTask == null) backup.workerDone.complete(null);
            if (!backup.terminal.get()) failBeforeWorker(backup, failure);
        } finally {
            if (consumePreparationInterrupt) {
                // Preparation rollback has completed on this server thread. Consume only
                // the interrupt attributed to our watchdog before returning to its loop.
                // Java has one interrupt bit and cannot distinguish an exactly concurrent
                // external interrupt; the synchronized handshake prevents our watchdog from
                // delivering a late interrupt after the preparation cleanup boundary.
                Thread.interrupted();
            }
            backup.preparationDone.complete(null);
        }
    }

    private void stageSnapshot(ActiveBackup backup) {
        Object staged = null;
        backup.stageThread = Thread.currentThread();
        try {
            staged = runtime.stageSnapshot(backup.prepared, backup.cancellation,
                backup.context, backup.plan, backup.progress.sink);
            if (!backup.stageResult.complete(staged)) {
                runtime.cleanupSnapshot(staged);
            }
        } catch (Throwable failure) {
            backup.stageResult.completeExceptionally(failure);
            if (staged != null) {
                try {
                    runtime.cleanupSnapshot(staged);
                } catch (Throwable cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
            }
        } finally {
            backup.stageThread = null;
            backup.stageDone.complete(null);
        }
    }

    private Object awaitStaging(ActiveBackup backup) throws Exception {
        try {
            return backup.stageResult.get();
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            if (cause instanceof Error) throw (Error) cause;
            throw new IllegalStateException(cause);
        } catch (CancellationException failure) {
            throw new InterruptedException("Snapshot staging cancelled");
        }
    }

    private void releasePreparedWorlds(ActiveBackup backup) throws Exception {
        if (backup.prepared == null || backup.worldsReleased) return;
        runtime.releasePrepared(backup.prepared);
        backup.worldsReleased = true;
    }

    private void releasePreparedWorlds(ActiveBackup backup, Throwable primary) {
        try {
            releasePreparedWorlds(backup);
        } catch (Throwable releaseFailure) {
            primary.addSuppressed(releaseFailure);
        }
    }

    private void runWorker(ActiveBackup backup) {
        if (!backup.workerState.compareAndSet(ActiveBackup.WORKER_PENDING,
                ActiveBackup.WORKER_RUNNING)) {
            backup.workerDone.complete(null);
            return;
        }
        try {
            BackupResult result = runtime.run(backup.job, backup.cancellation, backup.progress.sink);
            backup.result.complete(result);
            if (!backup.shutdown.get() && backup.terminal.compareAndSet(false, true)) {
                scheduleFinish(backup, result, null, false);
            }
        } catch (Throwable failure) {
            backup.result.completeExceptionally(failure);
            if (!backup.shutdown.get() && backup.terminal.compareAndSet(false, true)) {
                scheduleFinish(backup, null, failure, false);
            }
        } finally {
            backup.workerState.set(ActiveBackup.WORKER_DONE);
            backup.workerDone.complete(null);
        }
    }

    private void timeout(ActiveBackup backup) {
        synchronized (backup) {
            if (backup.shutdown.get() || !backup.terminal.compareAndSet(false, true)) return;
        }
        backup.stageResult.completeExceptionally(new TimeoutException("Snapshot timed out"));
        backup.cancelQueuedPreparation();
        cancelWorker(backup);
        CompletableFuture.allOf(backup.preflightDone, backup.preparationDone)
            .whenComplete((prepared, preparationFailure) -> {
            if (backup.workerTask == null) backup.workerDone.complete(null);
            CompletableFuture.allOf(backup.stageDone, backup.workerDone)
                .whenComplete((ignored, cleanupFailure) ->
                    scheduleFinish(backup, null, null, true));
        });
    }

    private void cancelWorker(ActiveBackup backup) {
        backup.cancellation.cancel();
        boolean cancelledBeforeStart = backup.workerState.compareAndSet(
            ActiveBackup.WORKER_PENDING, ActiveBackup.WORKER_CANCELLED);
        Future<?> task = backup.workerTask;
        if (task != null) task.cancel(true);
        backup.cancelQueuedPreflight();
        Future<?> validation = backup.preflightTask;
        if (validation != null) validation.cancel(true);
        Thread preflight = backup.preflightThread;
        if (preflight != null) preflight.interrupt();
        Thread staging = backup.stageThread;
        if (staging != null) staging.interrupt();
        backup.interruptPreparation();
        if (cancelledBeforeStart && task != null) {
            backup.workerDone.complete(null);
        }
    }

    private void scheduleFinish(ActiveBackup backup, BackupResult result,
                                Throwable failure, boolean timedOut) {
        backup.cancelWatchdog();
        backup.completion = new Completion(result, failure, timedOut);
        backup.finishPending.set(true);
        dispatchFinish(backup);
    }

    private void dispatchFinish(ActiveBackup backup) {
        if (!backup.finishPending.compareAndSet(true, false)) return;
        Completion completion = backup.completion;
        try {
            runtime.schedule(backup.server,
                () -> finish(backup, completion.result, completion.failure,
                    completion.timedOut));
        } catch (Throwable schedulingFailure) {
            if (completion.failure == null) completion.failure = schedulingFailure;
            backup.finishPending.set(true);
        }
    }

    private void finish(ActiveBackup backup, BackupResult result,
                        Throwable failure, boolean timedOut) {
        // Shutdown owns cancellation, cleanup and terminal publication after takeover.
        // An already queued normal completion must not race that cleanup or EXIT.
        if (backup.finished.get() || backup.shutdown.get()) return;
        if (!backup.finishRunning.compareAndSet(false, true)) {
            backup.finishPending.set(true);
            return;
        }
        backup.cancelWatchdog();
        try {
            Completion completion = backup.completion;
            if (completion == null) {
                completion = new Completion(result, failure, timedOut);
                backup.completion = completion;
            }
            try {
                backup.progress.begin(ProgressStage.CLEANUP);
                if (backup.snapshot != null) runtime.unfreeze(backup.snapshot);
            } catch (Throwable cleanupFailure) {
                if (completion.failure == null) completion.failure = cleanupFailure;
                if (backup.finishCleanupAttempts.incrementAndGet() < MAX_FINISH_CLEANUP_ATTEMPTS) {
                    backup.finishPending.set(true);
                    return;
                }
                LOGGER.error("Backup cleanup failed after {} attempts; releasing coordinator",
                    MAX_FINISH_CLEANUP_ATTEMPTS, cleanupFailure);
            }
            if (!backup.finished.compareAndSet(false, true)) return;
            if (!completion.timedOut && completion.failure == null && completion.result != null
                    && completion.result.isSuccess()) backup.progress.operation.succeed();
            else backup.progress.operation.fail();
            active.compareAndSet(backup, null);
            String elapsed = secondsSince(backup.startedNanos);
            if (completion.timedOut) {
                LOGGER.warn("Backup timed out after {} s", elapsed);
                runtime.message("worldbackup.error.timeout", elapsed);
            } else if (completion.failure != null) {
                LOGGER.error("Backup failed after {} s", elapsed, completion.failure);
                runtime.message("worldbackup.message.failure", elapsed,
                    errorComponent(completion.failure));
            } else if (completion.result != null && completion.result.isSuccess()) {
                runtime.message("worldbackup.message.success", elapsed);
            } else {
                String key = completion.result == null ? "worldbackup.error.archive_write"
                    : completion.result.getErrorKey();
                LOGGER.error("Backup failed after {} s: {}", elapsed, key);
                runtime.message("worldbackup.message.failure", elapsed,
                    new TextComponentTranslation(key));
            }
        } finally {
            backup.finishRunning.set(false);
        }
    }

    private void failBeforeWorker(ActiveBackup backup, Throwable failure) {
        if (!backup.shutdown.get() && backup.terminal.compareAndSet(false, true)) {
            finish(backup, null, failure, false);
        }
    }

    private void waitForCleanup(ActiveBackup backup)
            throws InterruptedException, ExecutionException, TimeoutException {
        long deadline = System.nanoTime() + shutdownWaitNanos;
        awaitCleanupPhase(backup.preflightDone, deadline);
        awaitCleanupPhase(backup.preparationDone, deadline);
        awaitCleanupPhase(backup.stageDone, deadline);
        awaitCleanupPhase(backup.workerDone, deadline);
    }

    private static void awaitCleanupPhase(CompletableFuture<Void> phase, long deadline)
            throws InterruptedException, ExecutionException, TimeoutException {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0L) throw new TimeoutException("Snapshot cleanup timed out");
        phase.get(remaining, TimeUnit.NANOSECONDS);
    }

    private void deferCleanupAndRelease(ActiveBackup backup, Object snapshot) {
        CompletableFuture.allOf(backup.preflightDone, backup.preparationDone,
                backup.stageDone, backup.workerDone)
            .whenComplete((ignored, workerFailure) -> {
                try {
                    worker.submit(() -> retryDeferredCleanup(backup, snapshot));
                } catch (Throwable rejected) {
                    runtime.message("worldbackup.message.failure",
                        secondsSince(backup.startedNanos), errorComponent(rejected));
                    backup.progress.operation.fail();
                    backup.finished.set(true);
                    active.compareAndSet(backup, null);
                }
            });
    }

    private void retryDeferredCleanup(ActiveBackup backup, Object fallbackSnapshot) {
        Object snapshot = backup.snapshot != null ? backup.snapshot : fallbackSnapshot;
        Throwable lastFailure = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                backup.progress.begin(ProgressStage.CLEANUP);
                if (snapshot != null) runtime.cleanupSnapshot(snapshot);
                lastFailure = null;
                break;
            } catch (Throwable cleanupFailure) {
                lastFailure = cleanupFailure;
                if (attempt < 2) {
                    try {
                        Thread.sleep(25L * (attempt + 1));
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        }
        if (lastFailure != null) {
            LOGGER.warn("Deferred snapshot cleanup failed", lastFailure);
            runtime.message("worldbackup.message.failure",
                secondsSince(backup.startedNanos), errorComponent(lastFailure));
        }
        if (lastFailure == null) backup.progress.operation.cancel();
        else backup.progress.operation.fail();
        backup.finished.set(true);
        active.compareAndSet(backup, null);
    }

    private String secondsSince(long startedNanos) {
        long elapsed = Math.max(0L, clock.nanoTime() - startedNanos);
        return String.format(Locale.ROOT, "%.1f", elapsed / 1_000_000_000.0D);
    }

    private static Object errorComponent(Throwable failure) {
        if (failure instanceof BackupException) {
            BackupException backup = (BackupException) failure;
            return new TextComponentTranslation(backup.getTranslationKey(),
                backup.getArguments());
        }
        return new TextComponentTranslation("worldbackup.error.archive_write");
    }

    private static ExecutorService newDaemonExecutor(String name) {
        return Executors.newSingleThreadExecutor(command -> {
            Thread thread = new Thread(command, name);
            thread.setDaemon(true);
            return thread;
        });
    }

    static final class BackupJob {
        final Path worldRoot;
        final Path repository;
        final String worldId;
        final String displayName;
        final BackupMode mode;
        final BackupTrigger trigger;
        final int maxVersions;
        final int incrementsPerBase;
        final long startedAtMillis;
        final CompressionProfile compressionProfile;
        final SnapshotInput snapshotInput;
        final SnapshotPlan snapshotPlan;
        final BackgroundIoLimiter backgroundIo;

        BackupJob(Path worldRoot, Path repository, String worldId, String displayName,
                  BackupMode mode, BackupTrigger trigger, int maxVersions,
                  int incrementsPerBase, long startedAtMillis) {
            this(worldRoot, repository, worldId, displayName, mode, trigger, maxVersions,
                incrementsPerBase, startedAtMillis, CompressionProfile.BALANCED, null, null);
        }

        BackupJob(Path worldRoot, Path repository, String worldId, String displayName,
                  BackupMode mode, BackupTrigger trigger, int maxVersions,
                  int incrementsPerBase, long startedAtMillis,
                  CompressionProfile compressionProfile, SnapshotInput snapshotInput,
                  SnapshotPlan snapshotPlan) {
            this(worldRoot, repository, worldId, displayName, mode, trigger, maxVersions,
                incrementsPerBase, startedAtMillis, compressionProfile, snapshotInput, snapshotPlan,
                BackgroundIoLimiter.unlimited());
        }

        BackupJob(Path worldRoot, Path repository, String worldId, String displayName,
                  BackupMode mode, BackupTrigger trigger, int maxVersions,
                  int incrementsPerBase, long startedAtMillis,
                  CompressionProfile compressionProfile, SnapshotInput snapshotInput,
                  SnapshotPlan snapshotPlan, BackgroundIoLimiter backgroundIo) {
            this.worldRoot = worldRoot;
            this.repository = repository;
            this.worldId = worldId;
            this.displayName = displayName;
            this.mode = mode;
            this.trigger = trigger;
            this.maxVersions = maxVersions;
            this.incrementsPerBase = incrementsPerBase;
            this.startedAtMillis = startedAtMillis;
            this.compressionProfile = Objects.requireNonNull(compressionProfile,
                "compressionProfile");
            this.snapshotInput = snapshotInput;
            this.snapshotPlan = snapshotPlan;
            this.backgroundIo = trigger == BackupTrigger.EXIT ? BackgroundIoLimiter.unlimited()
                : Objects.requireNonNull(backgroundIo, "backgroundIo");
        }

        BackupResult run(BackupRepository backups, BackupCancellation cancellation, ProgressSink progress)
                throws BackupException {
            if (snapshotPlan != null) {
                return backups.createBackup(snapshotInput, snapshotPlan, trigger,
                    startedAtMillis, cancellation, progress, backgroundIo);
            }
            return backups.createBackup(worldRoot, repository, worldId, displayName, mode, trigger,
                maxVersions, incrementsPerBase, startedAtMillis, cancellation, compressionProfile,
                progress, backgroundIo);
        }
    }

    static final class BackupContext {
        final Path sourceWorld;
        final Path repository;
        final String worldId;
        final String displayName;
        final ConfigSnapshot config;
        final long startedAtMillis;
        final BackgroundIoLimiter backgroundIo;

        BackupContext(Path sourceWorld, Path repository, String worldId,
                      String displayName, ConfigSnapshot config, long startedAtMillis) {
            this(sourceWorld, repository, worldId, displayName, config, startedAtMillis,
                BackgroundIoLimiter.unlimited());
        }

        BackupContext(Path sourceWorld, Path repository, String worldId,
                String displayName, ConfigSnapshot config, long startedAtMillis, BackupTrigger trigger) {
            this(sourceWorld, repository, worldId, displayName, config, startedAtMillis,
                trigger == BackupTrigger.EXIT ? BackgroundIoLimiter.unlimited()
                    : BackgroundIoLimiter.fromMiBPerSecond(config.getBackgroundIoLimitMiBPerSecond()));
        }

        BackupContext(Path sourceWorld, Path repository, String worldId,
                String displayName, ConfigSnapshot config, long startedAtMillis,
                BackgroundIoLimiter backgroundIo) {
            this.sourceWorld = Objects.requireNonNull(sourceWorld, "sourceWorld")
                .toAbsolutePath().normalize();
            this.repository = Objects.requireNonNull(repository, "repository")
                .toAbsolutePath().normalize();
            this.worldId = Objects.requireNonNull(worldId, "worldId");
            this.displayName = Objects.requireNonNull(displayName, "displayName");
            this.config = Objects.requireNonNull(config, "config");
            this.startedAtMillis = startedAtMillis;
            this.backgroundIo = Objects.requireNonNull(backgroundIo, "backgroundIo");
        }

        SnapshotPlan preflight(BackupRepository backups, BackupCancellation cancellation,
                                ProgressSink progress) throws BackupException {
            return backups.preflight(sourceWorld, repository, worldId, displayName, config,
                cancellation, progress, backgroundIo);
        }

        BackupJob createJob(Path detachedWorld, SnapshotInput input, SnapshotPlan plan,
                            BackupTrigger trigger) {
            return new BackupJob(detachedWorld, repository, worldId, displayName, config.getMode(),
                trigger, config.getMaxVersions(), config.getIncrementsPerBase(), startedAtMillis,
                config.getCompressionProfile(trigger), input, plan, backgroundIo);
        }
    }

    interface Runtime {
        boolean normalBackupsEnabled(Object server);
        boolean exitBackupEnabled(Object server);
        Object freeze(Object server) throws Exception;
        default Object captureBackupContext(Object server, BackupTrigger trigger)
                throws Exception { return null; }
        default Object captureBackupContext(Object server, BackupTrigger trigger, ProgressSink progress)
                throws Exception { return captureBackupContext(server, trigger); }
        default Object preflight(Object context, BackupCancellation cancellation)
                throws Exception {
            cancellation.check();
            return null;
        }
        default Object preflight(Object context, BackupCancellation cancellation, ProgressSink progress)
                throws Exception { return preflight(context, cancellation); }
        default Object freeze(Object server, Object context) throws Exception {
            return freeze(server);
        }
        default Object freeze(Object server, Object context, ProgressSink progress) throws Exception {
            return freeze(server, context);
        }
        default Object prepareSnapshot(Object server) throws Exception {
            return freeze(server);
        }
        default Object prepareSnapshot(Object server,
                                       BackupCancellation cancellation) throws Exception {
            cancellation.check();
            Object prepared = prepareSnapshot(server);
            cancellation.check();
            return prepared;
        }
        default Object prepareSnapshot(Object server, BackupCancellation cancellation,
                                       ProgressSink progress) throws Exception {
            return prepareSnapshot(server, cancellation);
        }
        default Object stageSnapshot(Object prepared,
                                     BackupCancellation cancellation) throws Exception {
            cancellation.check();
            return prepared;
        }
        default Object stageSnapshot(Object prepared, BackupCancellation cancellation,
                                     Object context, Object plan) throws Exception {
            return stageSnapshot(prepared, cancellation);
        }
        default Object stageSnapshot(Object prepared, BackupCancellation cancellation,
                Object context, Object plan, ProgressSink progress) throws Exception {
            return stageSnapshot(prepared, cancellation, context, plan);
        }
        default void releasePrepared(Object prepared) throws Exception {
            releaseWorlds(prepared);
        }
        void unfreeze(Object snapshot) throws Exception;
        default void releaseWorlds(Object snapshot) throws Exception {
            unfreeze(snapshot);
        }
        default void cleanupSnapshot(Object snapshot) throws Exception { }
        BackupJob createJob(Object server, Object snapshot, BackupTrigger trigger)
            throws Exception;
        default BackupJob createJob(Object server, Object snapshot, BackupTrigger trigger,
                                    Object context, Object plan) throws Exception {
            return createJob(server, snapshot, trigger);
        }
        BackupResult run(BackupJob job, BackupCancellation cancellation) throws Exception;
        default BackupResult run(BackupJob job, BackupCancellation cancellation, ProgressSink progress)
                throws Exception { return run(job, cancellation); }
        void schedule(Object server, Runnable command);
        default void scheduleClient(Runnable command) { command.run(); }
        void message(String key, Object... arguments);
    }

    interface NanoClock { long nanoTime(); }
    interface Cancellable { void cancel(); }
    interface Watchdog { Cancellable schedule(Runnable command, long delayNanos); }

    private static final class ActiveBackup {
        private static final int PREFLIGHT_QUEUED = 0;
        private static final int PREFLIGHT_CAPTURING = 1;
        private static final int PREFLIGHT_VALIDATION_QUEUED = 2;
        private static final int PREFLIGHT_VALIDATING = 3;
        private static final int PREFLIGHT_CANCELLED = 4;
        private static final int PREFLIGHT_DONE = 5;
        private static final int WORKER_PENDING = 0;
        private static final int WORKER_RUNNING = 1;
        private static final int WORKER_CANCELLED = 2;
        private static final int WORKER_DONE = 3;
        private static final int PREPARATION_QUEUED = 0;
        private static final int PREPARATION_CLAIMED = 1;
        private static final int PREPARATION_CANCELLED = 2;

        private final Object server;
        private final BackupTrigger trigger;
        private final long startedNanos;
        private final BackupCancellation cancellation = new BackupCancellation();
        private final CompletableFuture<BackupResult> result = new CompletableFuture<>();
        private final CompletableFuture<Void> preflightDone = new CompletableFuture<>();
        private final CompletableFuture<Void> preparationDone = new CompletableFuture<>();
        private final CompletableFuture<Object> stageResult = new CompletableFuture<>();
        private final CompletableFuture<Void> stageDone = new CompletableFuture<>();
        private final CompletableFuture<Void> workerDone = new CompletableFuture<>();
        private final AtomicBoolean terminal = new AtomicBoolean();
        private final AtomicInteger workerState = new AtomicInteger(WORKER_PENDING);
        private final AtomicInteger preparationState =
            new AtomicInteger(PREPARATION_QUEUED);
        private final AtomicInteger preflightState = new AtomicInteger(PREFLIGHT_QUEUED);
        private final AtomicBoolean shutdown = new AtomicBoolean();
        private final AtomicBoolean finished = new AtomicBoolean();
        private final AtomicBoolean finishRunning = new AtomicBoolean();
        private final AtomicBoolean finishPending = new AtomicBoolean();
        private final AtomicInteger finishCleanupAttempts = new AtomicInteger();
        private volatile Object snapshot;
        private volatile Object context;
        private volatile Object plan;
        private volatile Object prepared;
        private volatile BackupJob job;
        private volatile Future<?> workerTask;
        private volatile Future<?> stageTask;
        private volatile Future<?> preflightTask;
        private volatile Thread preflightThread;
        private Thread preparationThread;
        private boolean preparationInterruptedOnEntry;
        private boolean preparationInterruptOwned;
        private volatile Thread stageThread;
        private volatile Cancellable watchdog;
        private volatile Completion completion;
        private volatile boolean worldsReleased;
        private volatile BackupProgress progress;

        private synchronized void cancelQueuedPreflight() {
            int state = preflightState.get();
            if (state != PREFLIGHT_QUEUED && state != PREFLIGHT_VALIDATION_QUEUED) return;
            if (preflightState.compareAndSet(state, PREFLIGHT_CANCELLED)) {
                preflightDone.complete(null);
            }
        }

        private boolean cancelQueuedPreparation() {
            if (!preparationState.compareAndSet(PREPARATION_QUEUED,
                    PREPARATION_CANCELLED)) return false;
            preparationDone.complete(null);
            stageDone.complete(null);
            workerDone.complete(null);
            return true;
        }

        private synchronized void startPreparation(Thread thread) {
            preparationThread = thread;
            preparationInterruptedOnEntry = thread.isInterrupted();
            preparationInterruptOwned = false;
        }

        private synchronized void interruptPreparation() {
            Thread thread = preparationThread;
            if (thread == null) return;
            preparationInterruptOwned = true;
            thread.interrupt();
        }

        private synchronized boolean finishPreparation(Thread thread) {
            if (preparationThread != thread) return false;
            preparationThread = null;
            boolean consume = preparationInterruptOwned
                && !preparationInterruptedOnEntry;
            preparationInterruptOwned = false;
            preparationInterruptedOnEntry = false;
            return consume;
        }

        private ActiveBackup(Object server, BackupTrigger trigger, long startedNanos) {
            this.server = server;
            this.trigger = trigger;
            this.startedNanos = startedNanos;
        }

        private void cancelWatchdog() {
            Cancellable current = watchdog;
            if (current != null) current.cancel();
        }
    }

    private static final class ActiveMaintenance {
        private final CompletableFuture<Void> workerDone = new CompletableFuture<>();
        private final AtomicBoolean terminal = new AtomicBoolean();
        private final AtomicBoolean callbackDelivered = new AtomicBoolean();
        private volatile Runnable completion;
    }

    private static final class BackupProgress {
        final WeakReference<Object> origin;
        final OperationProgress operation;
        final ProgressSink sink;
        BackupProgress(Object server, NanoClock clock) {
            origin = new WeakReference<>(server);
            operation = new OperationProgress(ProgressKind.BACKUP, clock::nanoTime);
            sink = ProgressSink.safe(operation);
        }
        void begin(ProgressStage stage) { sink.begin(stage, ProgressUnit.NONE, -1); }
    }

    private static final class Completion {
        private final BackupResult result;
        private volatile Throwable failure;
        private final boolean timedOut;

        private Completion(BackupResult result, Throwable failure, boolean timedOut) {
            this.result = result;
            this.failure = failure;
            this.timedOut = timedOut;
        }
    }

    private static final class ScheduledWatchdog implements Watchdog {
        private final ScheduledExecutorService scheduler = newWatchdogExecutor();

        @Override public Cancellable schedule(Runnable command, long delayNanos) {
            ScheduledFuture<?> future = scheduler.schedule(command, delayNanos,
                TimeUnit.NANOSECONDS);
            return () -> future.cancel(false);
        }
    }

    static ScheduledThreadPoolExecutor newWatchdogExecutor() {
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1,
            command -> {
                Thread thread = new Thread(command, "World Backup Watchdog");
                thread.setDaemon(true);
                return thread;
            });
        scheduler.setRemoveOnCancelPolicy(true);
        return scheduler;
    }

    private static final class MinecraftRuntime implements Runtime {
        private final ClientBridge clientBridge;
        private final WorldSnapshotController snapshots;
        private final BackupRepository repository = new BackupRepository();

        private MinecraftRuntime(ClientBridge clientBridge) {
            this.clientBridge = Objects.requireNonNull(clientBridge, "clientBridge");
            this.snapshots = new WorldSnapshotController(clientBridge.gameDir());
        }

        @Override public boolean normalBackupsEnabled(Object server) {
            return WorldBackupConfig.enabled;
        }
        @Override public boolean exitBackupEnabled(Object server) {
            return WorldBackupConfig.enabled && WorldBackupConfig.exitEnabled;
        }
        @Override public Object freeze(Object server) throws Exception {
            return snapshots.freeze((MinecraftServer) server);
        }
        @Override public Object captureBackupContext(Object server, BackupTrigger trigger)
                throws Exception {
            MinecraftServer minecraftServer = (MinecraftServer) server;
            if (!minecraftServer.isCallingFromMinecraftThread()) {
                throw new IllegalStateException("Backup context requires the server thread");
            }
            Path sourceWorld = minecraftServer.worlds[0].getSaveHandler()
                .getWorldDirectory().toPath().toAbsolutePath().normalize();
            Path game = clientBridge.gameDir();
            ConfigSnapshot config = ConfigSnapshot.capture(game, sourceWorld);
            String worldId = sourceWorld.getFileName().toString();
            Path repositoryPath = config.getBackupRoot().resolve(worldId);
            if (com.rlcmj.worldbackup.core.PathRelations.overlaps(repositoryPath,
                    game.resolve(".worldbackup-staging"))) {
                throw new BackupException("worldbackup.error.backup_path_reserved",
                    repositoryPath.toString());
            }
            return new BackupContext(sourceWorld, repositoryPath, worldId,
                minecraftServer.getWorldName(), config, System.currentTimeMillis(), trigger);
        }
        @Override public Object preflight(Object captured, BackupCancellation cancellation)
                throws Exception {
            return preflight(captured, cancellation, ProgressSink.NONE);
        }
        @Override public Object preflight(Object captured, BackupCancellation cancellation,
                                          ProgressSink progress) throws Exception {
            BackupContext context = (BackupContext) captured;
            long started = System.nanoTime();
            try {
                return context.preflight(repository, cancellation, progress);
            } finally {
                SnapshotTimings.phase("preflight", started);
            }
        }
        @Override public Object freeze(Object server, Object captured) throws Exception {
            return freeze(server, captured, ProgressSink.NONE);
        }
        @Override public Object freeze(Object server, Object captured, ProgressSink progress)
                throws Exception {
            BackupContext context = (BackupContext) captured;
            BackupCancellation cancellation = new BackupCancellation();
            WorldSnapshotController.Prepared prepared =
                snapshots.prepare((MinecraftServer) server, cancellation);
            try {
                return stagePrepared(prepared, cancellation, context, null, progress);
            } catch (Exception | Error failure) {
                try {
                    snapshots.releaseWorlds(prepared);
                } catch (Exception | Error releaseFailure) {
                    failure.addSuppressed(releaseFailure);
                }
                throw failure;
            }
        }
        @Override public Object prepareSnapshot(Object server,
                                                BackupCancellation cancellation)
                throws Exception {
            return snapshots.prepare((MinecraftServer) server, cancellation);
        }
        @Override public Object stageSnapshot(Object prepared, BackupCancellation cancellation,
                                              Object captured, Object plan)
                throws Exception {
            return stageSnapshot(prepared, cancellation, captured, plan, ProgressSink.NONE);
        }
        @Override public Object stageSnapshot(Object prepared, BackupCancellation cancellation,
                Object captured, Object plan, ProgressSink progress) throws Exception {
            return stagePrepared((WorldSnapshotController.Prepared) prepared, cancellation,
                (BackupContext) captured, (SnapshotPlan) plan, progress);
        }
        private Object stagePrepared(WorldSnapshotController.Prepared prepared,
                                     BackupCancellation cancellation, BackupContext context,
                                     SnapshotPlan plan, ProgressSink progress) throws Exception {
            if (!prepared.getSourceWorldDirectory().equals(context.sourceWorld)) {
                throw new IllegalStateException("Prepared world differs from captured world");
            }
            if (plan == null) {
                return snapshots.stage(prepared, cancellation,
                    java.util.Collections.singleton(context.repository), null, progress);
            }
            if (plan.getConfig() != context.config
                    || !plan.getRepository().equals(context.repository)) {
                throw new IllegalStateException("Snapshot plan differs from captured context");
            }
            return snapshots.stage(prepared, cancellation,
                java.util.Collections.singleton(context.repository), plan, progress);
        }
        @Override public void releasePrepared(Object prepared) throws Exception {
            snapshots.releaseWorlds((WorldSnapshotController.Prepared) prepared);
        }
        @Override public void unfreeze(Object snapshot) throws Exception {
            snapshots.unfreeze((WorldSnapshotController.Handle) snapshot);
        }
        @Override public void releaseWorlds(Object snapshot) throws Exception {
            snapshots.releaseWorlds((WorldSnapshotController.Handle) snapshot);
        }
        @Override public void cleanupSnapshot(Object snapshot) throws Exception {
            snapshots.cleanup((WorldSnapshotController.Handle) snapshot);
        }
        @Override public BackupJob createJob(Object server, Object snapshot,
                                             BackupTrigger trigger) throws Exception {
            return createJob(server, snapshot, trigger,
                captureBackupContext(server, trigger), null);
        }
        @Override public BackupJob createJob(Object server, Object snapshot,
                                             BackupTrigger trigger, Object captured,
                                             Object preflightPlan) throws Exception {
            BackupContext context = (BackupContext) captured;
            WorldSnapshotController.Handle handle =
                (WorldSnapshotController.Handle) snapshot;
            if (!handle.getSourceWorldDirectory().equals(context.sourceWorld)) {
                throw new IllegalStateException("Staged world differs from captured world");
            }
            SnapshotPlan plan = (SnapshotPlan) preflightPlan;
            return context.createJob(handle.getWorldDirectory(),
                plan == null ? null : handle.getSnapshotInput(), plan, trigger);
        }
        @Override public BackupResult run(BackupJob job, BackupCancellation cancellation)
                throws Exception {
            return run(job, cancellation, ProgressSink.NONE);
        }
        @Override public BackupResult run(BackupJob job, BackupCancellation cancellation,
                                           ProgressSink progress) throws Exception {
            long started = System.nanoTime();
            try {
                return job.run(repository, cancellation, progress);
            } finally {
                SnapshotTimings.phase("archive-transaction", started);
            }
        }
        @Override public void schedule(Object server, Runnable command) {
            ((MinecraftServer) server).addScheduledTask(command);
        }
        @Override public void scheduleClient(Runnable command) {
            clientBridge.scheduleClient(command);
        }
        @Override public void message(String key, Object... arguments) {
            clientBridge.sendMessage(key, arguments);
        }
    }
}
