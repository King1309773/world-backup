package com.rlcmj.worldbackup.runtime;

import com.rlcmj.worldbackup.progress.OperationProgress;
import com.rlcmj.worldbackup.progress.ProgressKind;
import com.rlcmj.worldbackup.progress.ProgressSink;
import com.rlcmj.worldbackup.progress.ProgressSnapshot;

import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/** Arbitrates single-flight restore and repository maintenance requests with client callback delivery. */
final class BackupMaintenanceArbitrator {
    private final Object arbitration;
    private final BackupCoordinator.Runtime runtime;
    private final ExecutorService worker;
    private final BackupCoordinator.NanoClock clock;
    private final BooleanSupplier backupBusy;

    private final AtomicBoolean restoreActive = new AtomicBoolean();
    private final AtomicReference<ActiveMaintenance> maintenance = new AtomicReference<>();
    private final ConcurrentLinkedQueue<Runnable> pendingClientCallbacks =
        new ConcurrentLinkedQueue<>();
    private volatile OperationProgress lastRestoreProgress;

    BackupMaintenanceArbitrator(Object arbitration, BackupCoordinator.Runtime runtime,
            ExecutorService worker, BackupCoordinator.NanoClock clock, BooleanSupplier backupBusy) {
        this.arbitration = Objects.requireNonNull(arbitration, "arbitration");
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.worker = Objects.requireNonNull(worker, "worker");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.backupBusy = Objects.requireNonNull(backupBusy, "backupBusy");
    }

    boolean requestRestore(BackupCoordinator.ProgressRestoreOperation operation,
                           BackupCoordinator.RestoreCallback callback) {
        Objects.requireNonNull(operation, "operation");
        Objects.requireNonNull(callback, "callback");
        final OperationProgress progress;
        synchronized (arbitration) {
            if (backupBusy.getAsBoolean() || maintenance.get() != null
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

    <T> boolean requestMaintenance(BackupCoordinator.MaintenanceOperation<T> operation,
                                   BackupCoordinator.MaintenanceCallback<T> callback) {
        Objects.requireNonNull(operation, "operation");
        Objects.requireNonNull(callback, "callback");
        ActiveMaintenance candidate = new ActiveMaintenance();
        synchronized (arbitration) {
            if (backupBusy.getAsBoolean() || restoreActive.get()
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

    boolean isRestoreActive() {
        return restoreActive.get();
    }

    boolean isBusy() {
        return restoreActive.get() || maintenance.get() != null;
    }

    ProgressSnapshot getRestoreProgress() {
        OperationProgress progress = lastRestoreProgress;
        return progress == null ? null : progress.snapshot();
    }

    void retryClientCallbacks() {
        Runnable callback;
        while ((callback = pendingClientCallbacks.poll()) != null) callback.run();
    }

    ShutdownSnapshot captureForShutdown() {
        return new ShutdownSnapshot(restoreActive.get(), maintenance.get());
    }

    boolean awaitMaintenanceForShutdown(ShutdownSnapshot snapshot, long shutdownWaitNanos) {
        if (snapshot.restoreActive) {
            return false;
        }
        if (snapshot.maintenance != null) {
            try {
                snapshot.maintenance.workerDone.get(shutdownWaitNanos, TimeUnit.NANOSECONDS);
                snapshot.maintenance.terminal.compareAndSet(false, true);
                maintenance.compareAndSet(snapshot.maintenance, null);
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                return false;
            } catch (ExecutionException | TimeoutException failure) {
                return false;
            }
        }
        return true;
    }

    static final class ShutdownSnapshot {
        private final boolean restoreActive;
        private final ActiveMaintenance maintenance;

        private ShutdownSnapshot(boolean restoreActive, ActiveMaintenance maintenance) {
            this.restoreActive = restoreActive;
            this.maintenance = maintenance;
        }
    }

    private static final class ActiveMaintenance {
        private final CompletableFuture<Void> workerDone = new CompletableFuture<>();
        private final AtomicBoolean terminal = new AtomicBoolean();
        private final AtomicBoolean callbackDelivered = new AtomicBoolean();
        private volatile Runnable completion;
    }
}
