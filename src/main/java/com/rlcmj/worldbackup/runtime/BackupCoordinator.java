package com.rlcmj.worldbackup.runtime;

import com.rlcmj.worldbackup.config.ConfigSnapshot;
import com.rlcmj.worldbackup.core.BackgroundIoLimiter;
import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.BackupMetadataRequest;
import com.rlcmj.worldbackup.core.BackupMode;
import com.rlcmj.worldbackup.core.BackupQuotaWarning;
import com.rlcmj.worldbackup.core.BackupResult;
import com.rlcmj.worldbackup.core.BackupTrigger;
import com.rlcmj.worldbackup.core.CompressionProfile;
import com.rlcmj.worldbackup.core.PathExclusionMatcher;
import com.rlcmj.worldbackup.core.RetentionPolicy;
import com.rlcmj.worldbackup.progress.ProgressSink;
import com.rlcmj.worldbackup.progress.ProgressSnapshot;
import com.rlcmj.worldbackup.progress.ProgressStage;
import com.rlcmj.worldbackup.storage.BackupRepository;
import com.rlcmj.worldbackup.storage.SnapshotInput;
import com.rlcmj.worldbackup.storage.SnapshotPlan;
import com.rlcmj.worldbackup.storage.WorldZipExporter;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.text.TextComponentTranslation;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.nio.file.Path;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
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
    private final AtomicReference<ActiveBackupState> active = new AtomicReference<>();
    private final AtomicBoolean shutdownArbitrating = new AtomicBoolean();
    private final Object arbitration = new Object();
    private final BackupMaintenanceArbitrator maintenanceArbitrator;
    private volatile ActiveBackupState.BackupProgress lastBackupProgress;

    public interface ClientBridge {
        Path gameDir();
        void scheduleClient(Runnable command);
        void sendMessage(String key, Object... arguments);
        default void sendBackupMessage(BackupTrigger trigger, String key, Object... arguments) {
            sendMessage(key, arguments);
        }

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
        this(new MinecraftBackupRuntime(clientBridge), newDaemonExecutor("World Backup Worker"),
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
        this.maintenanceArbitrator = new BackupMaintenanceArbitrator(
            arbitration, this.runtime, this.worker, this.clock,
            () -> active.get() != null || shutdownArbitrating.get());
    }

    public boolean request(MinecraftServer server, BackupTrigger trigger) {
        return request((Object) server, trigger);
    }

    public boolean requestMilestone(MinecraftServer server, String label) {
        return requestMilestone((Object) server, label);
    }

    boolean requestMilestone(Object server, String label) {
        Objects.requireNonNull(server, "server");
        BackupMetadataRequest metadata = BackupMetadataRequest.milestone(label);
        return request(server, BackupTrigger.MANUAL, true, metadata);
    }

    public boolean requestSilently(MinecraftServer server, BackupTrigger trigger) {
        return requestSilently((Object) server, trigger);
    }

    boolean request(Object server, BackupTrigger trigger) {
        return request(server, trigger, true, BackupMetadataRequest.none());
    }

    boolean requestSilently(Object server, BackupTrigger trigger) {
        return request(server, trigger, false, BackupMetadataRequest.none());
    }

    private boolean request(Object server, BackupTrigger trigger, boolean notifyBusy,
                            BackupMetadataRequest metadataRequest) {
        Objects.requireNonNull(server, "server");
        Objects.requireNonNull(trigger, "trigger");
        BackupMetadataRequest effectiveMetadata = metadataRequest == null
            ? BackupMetadataRequest.none() : metadataRequest;
        if (!runtime.normalBackupsEnabled(server)) {
            runtime.backupMessage(trigger, "worldbackup.message.disabled");
            return false;
        }
        ActiveBackupState candidate = new ActiveBackupState(server, trigger, clock.nanoTime(),
            effectiveMetadata);
        synchronized (arbitration) {
            if (maintenanceArbitrator.isBusy() || shutdownArbitrating.get()
                    || !active.compareAndSet(null, candidate)) {
                if (notifyBusy) runtime.backupMessage(trigger, "worldbackup.message.busy");
                return false;
            }
            candidate.progress = new ActiveBackupState.BackupProgress(server, clock);
            lastBackupProgress = candidate.progress;
        }
        runtime.backupMessage(trigger, "worldbackup.message.start");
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
        return maintenanceArbitrator.requestRestore(operation, callback);
    }

    public boolean isBusy() {
        synchronized (arbitration) {
            return active.get() != null || maintenanceArbitrator.isBusy()
                || shutdownArbitrating.get();
        }
    }

    public boolean isRestoreActive() {
        return maintenanceArbitrator.isRestoreActive();
    }

    public ProgressSnapshot getBackupProgress(MinecraftServer server) {
        return getBackupProgress((Object) server);
    }

    ProgressSnapshot getBackupProgress(Object server) {
        ActiveBackupState.BackupProgress progress = lastBackupProgress;
        return server != null && progress != null && progress.origin.get() == server
            ? progress.operation.snapshot() : null;
    }

    public ProgressSnapshot getRestoreProgress() {
        return maintenanceArbitrator.getRestoreProgress();
    }

    public <T> boolean requestMaintenance(MaintenanceOperation<T> operation,
                                          MaintenanceCallback<T> callback) {
        return maintenanceArbitrator.requestMaintenance(operation, callback);
    }

    public <T> boolean requestCancellableMaintenance(CancellableMaintenanceOperation<T> operation,
                                                     MaintenanceCallback<T> callback) {
        return requestCancellableMaintenance(MaintenanceKind.GENERIC, operation, callback);
    }

    public <T> boolean requestCancellableMaintenance(MaintenanceKind kind,
                                                     CancellableMaintenanceOperation<T> operation,
                                                     MaintenanceCallback<T> callback) {
        return maintenanceArbitrator.requestCancellableMaintenance(kind, operation, callback);
    }

    public boolean cancelMaintenance() {
        return maintenanceArbitrator.cancelMaintenance();
    }

    public boolean cancelMaintenance(MaintenanceKind kind) {
        return maintenanceArbitrator.cancelMaintenance(kind);
    }

    public MaintenanceKind getActiveMaintenanceKind() {
        return maintenanceArbitrator.getActiveMaintenanceKind();
    }

    public boolean requestExport(ProgressExportOperation operation, ExportCallback callback) {
        return maintenanceArbitrator.requestExport(operation, callback);
    }

    public boolean cancelExport() {
        return maintenanceArbitrator.cancelExport();
    }

    public boolean isExportActive() {
        return maintenanceArbitrator.isExportActive();
    }

    public ProgressSnapshot getExportProgress() {
        return maintenanceArbitrator.getExportProgress();
    }

    public void retryClientCallbacks() {
        maintenanceArbitrator.retryClientCallbacks();
    }

    @FunctionalInterface
    public interface RestoreOperation { Path run() throws Exception; }

    @FunctionalInterface
    public interface ProgressRestoreOperation { Path run(ProgressSink progress) throws Exception; }

    public interface RestoreCallback {
        void succeeded(Path restored);
        void failed(Throwable failure);
    }

    public enum MaintenanceKind {
        GENERIC,
        COMPACT,
        MIGRATE,
        VERIFY
    }

    @FunctionalInterface
    public interface MaintenanceOperation<T> { T run() throws Exception; }

    @FunctionalInterface
    public interface CancellableMaintenanceOperation<T> {
        T run(BackupCancellation cancellation) throws Exception;
    }

    public interface MaintenanceCallback<T> {
        void succeeded(T result);
        void failed(Throwable failure);
    }

    @FunctionalInterface
    public interface ProgressExportOperation {
        WorldZipExporter.ExportResult run(BackupCancellation cancellation, ProgressSink progress)
            throws Exception;
    }

    public interface ExportCallback {
        void succeeded(WorldZipExporter.ExportResult result);
        void failed(Throwable failure);
        default void cancelled() {
            failed(new BackupException("worldbackup.error.cancelled"));
        }
    }

    public void onServerStopping(MinecraftServer server) {
        onServerStopping((Object) server);
    }

    void onServerStopping(Object server) {
        BackupMaintenanceArbitrator.ShutdownSnapshot maintenanceSnapshot;
        synchronized (arbitration) {
            if (!shutdownArbitrating.compareAndSet(false, true)) {
                runtime.message("worldbackup.message.exit_skipped_busy");
                return;
            }
            maintenanceSnapshot = maintenanceArbitrator.captureForShutdown();
        }
        try {
            if (!maintenanceArbitrator.awaitMaintenanceForShutdown(
                    maintenanceSnapshot, shutdownWaitNanos)) {
                runtime.message("worldbackup.message.exit_skipped_busy");
                return;
            }
            ActiveBackupState current = active.get();
            Object snapshot = null;
            boolean ownsActive = current != null && current.server == server
                && current.shutdown.compareAndSet(false, true);
            if (current != null && !ownsActive) {
                runtime.message("worldbackup.message.exit_skipped_busy");
                return;
            }
            long startedNanos = ownsActive ? current.startedNanos : clock.nanoTime();
            BackupResult exitResult = null;
            ActiveBackupState.BackupProgress exitProgress = null;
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
                    exitProgress = new ActiveBackupState.BackupProgress(server, clock);
                    lastBackupProgress = exitProgress;
                    exitProgress.begin(ProgressStage.PREFLIGHT);
                    Object context = runtime.captureBackupContext(server, BackupTrigger.EXIT,
                        exitProgress.sink);
                    exitProgress.begin(ProgressStage.SAVE_WORLD);
                    if (snapshot == null) {
                        snapshot = runtime.freeze(server, context, exitProgress.sink);
                    }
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
                if (failure == null && exitResult != null && exitResult.isSkipped()) {
                    exitProgress.operation.skip();
                } else if (failure == null && exitResult != null && exitResult.isSuccess()) {
                    exitProgress.operation.succeed();
                } else exitProgress.operation.fail();
            }
            if (failure != null) {
                LOGGER.error("Exit backup failed after {} s", secondsSince(startedNanos), failure);
                runtime.backupMessage(BackupTrigger.EXIT, "worldbackup.message.failure",
                    secondsSince(startedNanos), errorComponent(failure));
            } else if (exitResult != null && exitResult.isSkipped()) {
                LOGGER.info("Exit backup skipped after {} s (no substantial changes since {})",
                    secondsSince(startedNanos), exitResult.getVersionId());
                runtime.backupMessage(BackupTrigger.EXIT, "worldbackup.message.skipped_unchanged");
            } else if (exitResult != null && exitResult.isSuccess()) {
                runtime.backupMessage(BackupTrigger.EXIT, "worldbackup.message.success",
                    secondsSince(startedNanos));
                emitQuotaWarning(BackupTrigger.EXIT, exitResult.getQuotaWarning());
            } else if (exitResult != null) {
                LOGGER.error("Exit backup failed after {} s: {}", secondsSince(startedNanos),
                    exitResult.getErrorKey());
                runtime.backupMessage(BackupTrigger.EXIT, "worldbackup.message.failure",
                    secondsSince(startedNanos),
                    new TextComponentTranslation(exitResult.getErrorKey()));
            }
        } finally {
            shutdownArbitrating.set(false);
        }
    }

    private void releaseActiveWorlds(ActiveBackupState backup) throws Exception {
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
        ActiveBackupState current = active.get();
        if (current == null || current.server != server || !current.finishPending.get()) return;
        dispatchFinish(current);
    }

    private void captureAndStart(ActiveBackupState backup) {
        if (!backup.preflightState.compareAndSet(ActiveBackupState.PREFLIGHT_QUEUED,
                ActiveBackupState.PREFLIGHT_CAPTURING)) return;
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
                    backup.metadataRequest, backup.progress.sink);
            } finally {
                consumeCaptureInterrupt = backup.finishPreparation(Thread.currentThread());
            }
            synchronized (backup) {
                if (backup.shutdown.get() || backup.terminal.get()) return;
                if (backup.context == null) {
                    legacy = true;
                } else {
                    backup.preflightState.set(ActiveBackupState.PREFLIGHT_VALIDATION_QUEUED);
                    backup.preflightTask = stagingWorker.submit(() -> preflight(backup));
                    submitted = true;
                }
            }
        } catch (Throwable captureFailure) {
            failure = captureFailure;
        } finally {
            if (consumeCaptureInterrupt) Thread.interrupted();
            if (!submitted) {
                backup.preflightState.set(ActiveBackupState.PREFLIGHT_DONE);
                backup.preflightDone.complete(null);
                if (!legacy) backup.cancelQueuedPreparation();
            }
        }
        if (failure != null) failBeforeWorker(backup, failure);
        else if (legacy) begin(backup);
    }

    private void preflight(ActiveBackupState backup) {
        if (!backup.preflightState.compareAndSet(ActiveBackupState.PREFLIGHT_VALIDATION_QUEUED,
                ActiveBackupState.PREFLIGHT_VALIDATING)) return;
        Throwable failure = null;
        backup.preflightThread = Thread.currentThread();
        try {
            backup.cancellation.check();
            backup.plan = runtime.preflight(backup.context, backup.cancellation,
                backup.progress.sink);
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
            backup.preflightState.set(ActiveBackupState.PREFLIGHT_DONE);
            backup.preflightDone.complete(null);
            if (failure != null || backup.shutdown.get() || backup.terminal.get()) {
                backup.cancelQueuedPreparation();
            }
        }
        if (failure != null) failBeforeWorker(backup, failure);
    }

    private void begin(ActiveBackupState backup) {
        if (!backup.preparationState.compareAndSet(ActiveBackupState.PREPARATION_QUEUED,
                ActiveBackupState.PREPARATION_CLAIMED)) return;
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
                Thread.interrupted();
            }
            backup.preparationDone.complete(null);
        }
    }

    private void stageSnapshot(ActiveBackupState backup) {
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

    private Object awaitStaging(ActiveBackupState backup) throws Exception {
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

    private void releasePreparedWorlds(ActiveBackupState backup) throws Exception {
        if (backup.prepared == null || backup.worldsReleased) return;
        runtime.releasePrepared(backup.prepared);
        backup.worldsReleased = true;
    }

    private void releasePreparedWorlds(ActiveBackupState backup, Throwable primary) {
        try {
            releasePreparedWorlds(backup);
        } catch (Throwable releaseFailure) {
            primary.addSuppressed(releaseFailure);
        }
    }

    private void runWorker(ActiveBackupState backup) {
        if (!backup.workerState.compareAndSet(ActiveBackupState.WORKER_PENDING,
                ActiveBackupState.WORKER_RUNNING)) {
            backup.workerDone.complete(null);
            return;
        }
        try {
            BackupResult result = runtime.run(backup.job, backup.cancellation,
                backup.progress.sink);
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
            backup.workerState.set(ActiveBackupState.WORKER_DONE);
            backup.workerDone.complete(null);
        }
    }

    private void timeout(ActiveBackupState backup) {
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

    private void cancelWorker(ActiveBackupState backup) {
        backup.cancellation.cancel();
        boolean cancelledBeforeStart = backup.workerState.compareAndSet(
            ActiveBackupState.WORKER_PENDING, ActiveBackupState.WORKER_CANCELLED);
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

    private void scheduleFinish(ActiveBackupState backup, BackupResult result,
                                Throwable failure, boolean timedOut) {
        backup.cancelWatchdog();
        backup.completion = new ActiveBackupState.Completion(result, failure, timedOut);
        backup.finishPending.set(true);
        dispatchFinish(backup);
    }

    private void dispatchFinish(ActiveBackupState backup) {
        if (!backup.finishPending.compareAndSet(true, false)) return;
        ActiveBackupState.Completion completion = backup.completion;
        try {
            runtime.schedule(backup.server,
                () -> finish(backup, completion.result, completion.failure,
                    completion.timedOut));
        } catch (Throwable schedulingFailure) {
            if (completion.failure == null) completion.failure = schedulingFailure;
            backup.finishPending.set(true);
        }
    }

    private void finish(ActiveBackupState backup, BackupResult result,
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
            ActiveBackupState.Completion completion = backup.completion;
            if (completion == null) {
                completion = new ActiveBackupState.Completion(result, failure, timedOut);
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
                    && completion.result.isSkipped()) backup.progress.operation.skip();
            else if (!completion.timedOut && completion.failure == null && completion.result != null
                    && completion.result.isSuccess()) backup.progress.operation.succeed();
            else backup.progress.operation.fail();
            active.compareAndSet(backup, null);
            String elapsed = secondsSince(backup.startedNanos);
            if (completion.timedOut) {
                LOGGER.warn("Backup timed out after {} s", elapsed);
                runtime.backupMessage(backup.trigger, "worldbackup.error.timeout", elapsed);
            } else if (completion.failure != null) {
                LOGGER.error("Backup failed after {} s", elapsed, completion.failure);
                runtime.backupMessage(backup.trigger, "worldbackup.message.failure", elapsed,
                    errorComponent(completion.failure));
            } else if (completion.result != null && completion.result.isSkipped()) {
                LOGGER.info("Backup skipped after {} s (no substantial changes since {})",
                    elapsed, completion.result.getVersionId());
                runtime.backupMessage(backup.trigger, "worldbackup.message.skipped_unchanged");
            } else if (completion.result != null && completion.result.isSuccess()) {
                boolean isMilestone = !backup.metadataRequest.isNone()
                    || completion.result.isPinned();
                if (isMilestone) {
                    String label = !completion.result.getLabel().isEmpty()
                        ? completion.result.getLabel()
                        : backup.metadataRequest.getLabel();
                    if (!label.isEmpty()) {
                        runtime.backupMessage(backup.trigger,
                            "worldbackup.message.milestone_success", elapsed, label);
                    } else {
                        runtime.backupMessage(backup.trigger,
                            "worldbackup.message.milestone_success_unnamed", elapsed);
                    }
                } else {
                    runtime.backupMessage(backup.trigger, "worldbackup.message.success", elapsed);
                }
                emitQuotaWarning(backup.trigger, completion.result.getQuotaWarning());
            } else {
                String key = completion.result == null ? "worldbackup.error.archive_write"
                    : completion.result.getErrorKey();
                LOGGER.error("Backup failed after {} s: {}", elapsed, key);
                runtime.backupMessage(backup.trigger, "worldbackup.message.failure", elapsed,
                    new TextComponentTranslation(key));
            }
        } finally {
            backup.finishRunning.set(false);
        }
    }

    private void emitQuotaWarning(BackupTrigger trigger, BackupQuotaWarning warning) {
        if (warning == BackupQuotaWarning.EXCEEDED_BY_PROTECTED_BACKUPS) {
            runtime.backupMessage(trigger, "worldbackup.message.quota_exceeded_protected");
        } else if (warning == BackupQuotaWarning.BLOCKED_BY_CORRUPT_ARCHIVE) {
            runtime.backupMessage(trigger, "worldbackup.message.quota_blocked_corrupt");
        }
    }

    private void failBeforeWorker(ActiveBackupState backup, Throwable failure) {
        if (!backup.shutdown.get() && backup.terminal.compareAndSet(false, true)) {
            finish(backup, null, failure, false);
        }
    }

    private void waitForCleanup(ActiveBackupState backup)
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

    private void deferCleanupAndRelease(ActiveBackupState backup, Object snapshot) {
        CompletableFuture.allOf(backup.preflightDone, backup.preparationDone,
                backup.stageDone, backup.workerDone)
            .whenComplete((ignored, workerFailure) -> {
                try {
                    worker.submit(() -> retryDeferredCleanup(backup, snapshot));
                } catch (Throwable rejected) {
                    runtime.backupMessage(backup.trigger, "worldbackup.message.failure",
                        secondsSince(backup.startedNanos), errorComponent(rejected));
                    backup.progress.operation.fail();
                    backup.finished.set(true);
                    active.compareAndSet(backup, null);
                }
            });
    }

    private void retryDeferredCleanup(ActiveBackupState backup, Object fallbackSnapshot) {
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
            runtime.backupMessage(backup.trigger, "worldbackup.message.failure",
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
        final boolean useCas;
        final boolean skipUnchanged;
        final RetentionPolicy retentionPolicy;
        final BackupMetadataRequest metadataRequest;
        final PathExclusionMatcher pathExclusion;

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
            this(worldRoot, repository, worldId, displayName, mode, trigger, maxVersions,
                incrementsPerBase, startedAtMillis, compressionProfile, snapshotInput, snapshotPlan,
                backgroundIo, false, false);
        }

        BackupJob(Path worldRoot, Path repository, String worldId, String displayName,
                  BackupMode mode, BackupTrigger trigger, int maxVersions,
                  int incrementsPerBase, long startedAtMillis,
                  CompressionProfile compressionProfile, SnapshotInput snapshotInput,
                  SnapshotPlan snapshotPlan, BackgroundIoLimiter backgroundIo,
                  boolean useCas, boolean skipUnchanged) {
            this(worldRoot, repository, worldId, displayName, mode, trigger, maxVersions,
                incrementsPerBase, startedAtMillis, compressionProfile, snapshotInput, snapshotPlan,
                backgroundIo, useCas, skipUnchanged,
                RetentionPolicy.recentOnly(Math.max(1, maxVersions)),
                BackupMetadataRequest.none());
        }

        BackupJob(Path worldRoot, Path repository, String worldId, String displayName,
                  BackupMode mode, BackupTrigger trigger, int maxVersions,
                  int incrementsPerBase, long startedAtMillis,
                  CompressionProfile compressionProfile, SnapshotInput snapshotInput,
                  SnapshotPlan snapshotPlan, BackgroundIoLimiter backgroundIo,
                  boolean useCas, boolean skipUnchanged,
                  RetentionPolicy retentionPolicy, BackupMetadataRequest metadataRequest) {
            this(worldRoot, repository, worldId, displayName, mode, trigger, maxVersions,
                incrementsPerBase, startedAtMillis, compressionProfile, snapshotInput, snapshotPlan,
                backgroundIo, useCas, skipUnchanged, retentionPolicy, metadataRequest,
                PathExclusionMatcher.NONE);
        }

        BackupJob(Path worldRoot, Path repository, String worldId, String displayName,
                  BackupMode mode, BackupTrigger trigger, int maxVersions,
                  int incrementsPerBase, long startedAtMillis,
                  CompressionProfile compressionProfile, SnapshotInput snapshotInput,
                  SnapshotPlan snapshotPlan, BackgroundIoLimiter backgroundIo,
                  boolean useCas, boolean skipUnchanged,
                  RetentionPolicy retentionPolicy, BackupMetadataRequest metadataRequest,
                  PathExclusionMatcher pathExclusion) {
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
            this.useCas = useCas;
            this.skipUnchanged = skipUnchanged;
            this.retentionPolicy = retentionPolicy == null
                ? RetentionPolicy.recentOnly(Math.max(1, maxVersions)) : retentionPolicy;
            this.metadataRequest = metadataRequest == null
                ? BackupMetadataRequest.none() : metadataRequest;
            this.pathExclusion = pathExclusion == null
                ? PathExclusionMatcher.NONE : pathExclusion;
        }

        BackupResult run(BackupRepository backups, BackupCancellation cancellation,
                         ProgressSink progress) throws BackupException {
            if (snapshotPlan != null) {
                return backups.createBackup(snapshotInput, snapshotPlan, trigger,
                    startedAtMillis, cancellation, progress, backgroundIo);
            }
            return backups.createBackup(worldRoot, repository, worldId, displayName, mode, trigger,
                retentionPolicy, incrementsPerBase, startedAtMillis, cancellation,
                compressionProfile, useCas, skipUnchanged, metadataRequest, pathExclusion,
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
        final BackupMetadataRequest metadataRequest;

        BackupContext(Path sourceWorld, Path repository, String worldId,
                      String displayName, ConfigSnapshot config, long startedAtMillis) {
            this(sourceWorld, repository, worldId, displayName, config, startedAtMillis,
                BackgroundIoLimiter.unlimited(), BackupMetadataRequest.none());
        }

        BackupContext(Path sourceWorld, Path repository, String worldId,
                String displayName, ConfigSnapshot config, long startedAtMillis,
                BackupTrigger trigger) {
            this(sourceWorld, repository, worldId, displayName, config, startedAtMillis,
                trigger, BackupMetadataRequest.none());
        }

        BackupContext(Path sourceWorld, Path repository, String worldId,
                String displayName, ConfigSnapshot config, long startedAtMillis,
                BackupTrigger trigger, BackupMetadataRequest metadataRequest) {
            this(sourceWorld, repository, worldId, displayName, config, startedAtMillis,
                trigger == BackupTrigger.EXIT ? BackgroundIoLimiter.unlimited()
                    : BackgroundIoLimiter.fromMiBPerSecond(
                        config.getBackgroundIoLimitMiBPerSecond()),
                metadataRequest);
        }

        BackupContext(Path sourceWorld, Path repository, String worldId,
                String displayName, ConfigSnapshot config, long startedAtMillis,
                BackgroundIoLimiter backgroundIo) {
            this(sourceWorld, repository, worldId, displayName, config, startedAtMillis,
                backgroundIo, BackupMetadataRequest.none());
        }

        BackupContext(Path sourceWorld, Path repository, String worldId,
                String displayName, ConfigSnapshot config, long startedAtMillis,
                BackgroundIoLimiter backgroundIo, BackupMetadataRequest metadataRequest) {
            this.sourceWorld = Objects.requireNonNull(sourceWorld, "sourceWorld")
                .toAbsolutePath().normalize();
            this.repository = Objects.requireNonNull(repository, "repository")
                .toAbsolutePath().normalize();
            this.worldId = Objects.requireNonNull(worldId, "worldId");
            this.displayName = Objects.requireNonNull(displayName, "displayName");
            this.config = Objects.requireNonNull(config, "config");
            this.startedAtMillis = startedAtMillis;
            this.backgroundIo = Objects.requireNonNull(backgroundIo, "backgroundIo");
            this.metadataRequest = metadataRequest == null
                ? BackupMetadataRequest.none() : metadataRequest;
        }

        SnapshotPlan preflight(BackupRepository backups, BackupCancellation cancellation,
                               ProgressSink progress) throws BackupException {
            return backups.preflight(sourceWorld, repository, worldId, displayName, config,
                metadataRequest, cancellation, progress, backgroundIo);
        }

        BackupJob createJob(Path detachedWorld, SnapshotInput input, SnapshotPlan plan,
                            BackupTrigger trigger) {
            return new BackupJob(detachedWorld, repository, worldId, displayName, config.getMode(),
                trigger, config.getMaxVersions(), config.getIncrementsPerBase(), startedAtMillis,
                config.getCompressionProfile(trigger), input, plan, backgroundIo,
                config.getMode() == BackupMode.INCREMENTAL && config.isChunkDeduplicationEnabled(),
                !metadataRequest.isPinned() && config.isSkipUnchangedBackups(),
                config.getRetentionPolicy(), metadataRequest, config.getPathExclusion());
        }
    }

    interface Runtime {
        boolean normalBackupsEnabled(Object server);
        boolean exitBackupEnabled(Object server);
        Object freeze(Object server) throws Exception;
        default Object captureBackupContext(Object server, BackupTrigger trigger)
                throws Exception { return null; }
        default Object captureBackupContext(Object server, BackupTrigger trigger,
                                            ProgressSink progress) throws Exception {
            return captureBackupContext(server, trigger);
        }
        default Object captureBackupContext(Object server, BackupTrigger trigger,
                                            BackupMetadataRequest metadata,
                                            ProgressSink progress) throws Exception {
            return captureBackupContext(server, trigger, progress);
        }
        default Object preflight(Object context, BackupCancellation cancellation)
                throws Exception {
            cancellation.check();
            return null;
        }
        default Object preflight(Object context, BackupCancellation cancellation,
                                 ProgressSink progress) throws Exception {
            return preflight(context, cancellation);
        }
        default Object freeze(Object server, Object context) throws Exception {
            return freeze(server);
        }
        default Object freeze(Object server, Object context, ProgressSink progress)
                throws Exception {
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
        default BackupResult run(BackupJob job, BackupCancellation cancellation,
                                 ProgressSink progress) throws Exception {
            return run(job, cancellation);
        }
        void schedule(Object server, Runnable command);
        default void scheduleClient(Runnable command) { command.run(); }
        void message(String key, Object... arguments);
        default void backupMessage(BackupTrigger trigger, String key, Object... arguments) {
            message(key, arguments);
        }
    }

    interface NanoClock { long nanoTime(); }
    interface Cancellable { void cancel(); }
    interface Watchdog { Cancellable schedule(Runnable command, long delayNanos); }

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
}
