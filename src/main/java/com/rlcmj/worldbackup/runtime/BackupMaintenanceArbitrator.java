package com.rlcmj.worldbackup.runtime;

import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.progress.OperationProgress;
import com.rlcmj.worldbackup.progress.ProgressKind;
import com.rlcmj.worldbackup.progress.ProgressSink;
import com.rlcmj.worldbackup.progress.ProgressSnapshot;
import com.rlcmj.worldbackup.storage.WorldZipExporter;

import java.io.InterruptedIOException;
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
    private final AtomicReference<ActiveExport> activeExport = new AtomicReference<>();
    private final ConcurrentLinkedQueue<Runnable> pendingClientCallbacks =
        new ConcurrentLinkedQueue<>();
    private volatile OperationProgress lastRestoreProgress;
    private volatile OperationProgress lastExportProgress;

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
                    || activeExport.get() != null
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
        return requestMaintenanceInternal(BackupCoordinator.MaintenanceKind.GENERIC,
            null, ignored -> operation.run(), callback);
    }

    <T> boolean requestCancellableMaintenance(
            BackupCoordinator.CancellableMaintenanceOperation<T> operation,
            BackupCoordinator.MaintenanceCallback<T> callback) {
        return requestCancellableMaintenance(BackupCoordinator.MaintenanceKind.GENERIC,
            operation, callback);
    }

    <T> boolean requestCancellableMaintenance(
            BackupCoordinator.MaintenanceKind kind,
            BackupCoordinator.CancellableMaintenanceOperation<T> operation,
            BackupCoordinator.MaintenanceCallback<T> callback) {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(operation, "operation");
        return requestMaintenanceInternal(kind, new BackupCancellation(), operation, callback);
    }

    private <T> boolean requestMaintenanceInternal(
            BackupCoordinator.MaintenanceKind kind,
            BackupCancellation cancellation,
            BackupCoordinator.CancellableMaintenanceOperation<T> operation,
            BackupCoordinator.MaintenanceCallback<T> callback) {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(operation, "operation");
        Objects.requireNonNull(callback, "callback");
        ActiveMaintenance candidate = new ActiveMaintenance(kind, cancellation);
        synchronized (arbitration) {
            if (backupBusy.getAsBoolean() || restoreActive.get()
                    || activeExport.get() != null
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
                    result = operation.run(cancellation);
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

    boolean cancelMaintenance() {
        ActiveMaintenance current = maintenance.get();
        if (current == null || current.cancellation == null) {
            return false;
        }
        current.cancellation.cancel();
        return true;
    }

    boolean cancelMaintenance(BackupCoordinator.MaintenanceKind expectedKind) {
        Objects.requireNonNull(expectedKind, "expectedKind");
        ActiveMaintenance current = maintenance.get();
        if (current == null || current.cancellation == null || current.kind != expectedKind) {
            return false;
        }
        current.cancellation.cancel();
        return true;
    }

    BackupCoordinator.MaintenanceKind getActiveMaintenanceKind() {
        ActiveMaintenance current = maintenance.get();
        return current != null && current.cancellation != null ? current.kind : null;
    }

    boolean requestExport(BackupCoordinator.ProgressExportOperation operation,
                          BackupCoordinator.ExportCallback callback) {
        Objects.requireNonNull(operation, "operation");
        Objects.requireNonNull(callback, "callback");
        final ActiveExport candidate = new ActiveExport();
        final OperationProgress progress;
        synchronized (arbitration) {
            if (backupBusy.getAsBoolean() || restoreActive.get() || maintenance.get() != null
                    || !activeExport.compareAndSet(null, candidate)) {
                runtime.message("worldbackup.message.busy");
                return false;
            }
            progress = new OperationProgress(ProgressKind.EXPORT, clock::nanoTime);
            lastExportProgress = progress;
        }
        final ProgressSink sink = ProgressSink.safe(progress);
        try {
            worker.submit(() -> {
                WorldZipExporter.ExportResult result = null;
                Throwable failure = null;
                try {
                    result = operation.run(candidate.cancellation, sink);
                } catch (Throwable exportFailure) {
                    failure = exportFailure;
                }
                final WorldZipExporter.ExportResult completedResult = result;
                final Throwable completedFailure = failure;
                final boolean cancelled = completedFailure != null
                    && (isCancellationFailure(completedFailure)
                        || candidate.cancellation.isCancelled());
                candidate.completion = () -> {
                    if (completedFailure == null) {
                        progress.succeed();
                        callback.succeeded(completedResult);
                    } else if (cancelled) {
                        progress.cancel();
                        callback.cancelled();
                    } else {
                        progress.fail();
                        callback.failed(completedFailure);
                    }
                };
                Runnable completion = () -> finishExport(candidate);
                try {
                    runtime.scheduleClient(completion);
                } catch (Throwable schedulingFailure) {
                    pendingClientCallbacks.add(completion);
                } finally {
                    candidate.workerDone.complete(null);
                }
            });
        } catch (Throwable submissionFailure) {
            candidate.workerDone.complete(null);
            candidate.terminal.set(true);
            activeExport.compareAndSet(candidate, null);
            progress.fail();
            callback.failed(submissionFailure);
            return false;
        }
        return true;
    }

    private void finishExport(ActiveExport candidate) {
        candidate.terminal.compareAndSet(false, true);
        activeExport.compareAndSet(candidate, null);
        if (candidate.callbackDelivered.compareAndSet(false, true)) {
            Runnable completion = candidate.completion;
            if (completion != null) completion.run();
        }
    }

    private static boolean isCancellationFailure(Throwable failure) {
        for (Throwable cursor = failure; cursor != null; cursor = cursor.getCause()) {
            if (cursor instanceof InterruptedIOException
                    || cursor instanceof InterruptedException) {
                return true;
            }
            if (cursor instanceof BackupException
                    && "worldbackup.error.cancelled".equals(
                        ((BackupException) cursor).getTranslationKey())) {
                return true;
            }
        }
        return false;
    }

    boolean cancelExport() {
        ActiveExport current = activeExport.get();
        if (current == null) {
            return false;
        }
        current.cancellation.cancel();
        return true;
    }

    boolean isExportActive() {
        return activeExport.get() != null;
    }

    ProgressSnapshot getExportProgress() {
        OperationProgress progress = lastExportProgress;
        return progress == null ? null : progress.snapshot();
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
        return restoreActive.get() || maintenance.get() != null || activeExport.get() != null;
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
        return new ShutdownSnapshot(restoreActive.get(), maintenance.get(), activeExport.get());
    }

    boolean awaitMaintenanceForShutdown(ShutdownSnapshot snapshot, long shutdownWaitNanos) {
        if (snapshot.restoreActive) {
            return false;
        }
        long deadline = System.nanoTime() + Math.max(0L, shutdownWaitNanos);
        if (snapshot.export != null) {
            snapshot.export.cancellation.cancel();
            try {
                long remaining = Math.max(1L, deadline - System.nanoTime());
                snapshot.export.workerDone.get(remaining, TimeUnit.NANOSECONDS);
                snapshot.export.terminal.compareAndSet(false, true);
                activeExport.compareAndSet(snapshot.export, null);
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                return false;
            } catch (ExecutionException | TimeoutException failure) {
                return false;
            }
        }
        if (snapshot.maintenance != null) {
            if (snapshot.maintenance.cancellation != null) {
                snapshot.maintenance.cancellation.cancel();
            }
            try {
                long remaining = Math.max(1L, deadline - System.nanoTime());
                snapshot.maintenance.workerDone.get(remaining, TimeUnit.NANOSECONDS);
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
        private final ActiveExport export;

        private ShutdownSnapshot(boolean restoreActive, ActiveMaintenance maintenance,
                                 ActiveExport export) {
            this.restoreActive = restoreActive;
            this.maintenance = maintenance;
            this.export = export;
        }
    }

    private static final class ActiveExport {
        private final BackupCancellation cancellation = new BackupCancellation();
        private final CompletableFuture<Void> workerDone = new CompletableFuture<>();
        private final AtomicBoolean terminal = new AtomicBoolean();
        private final AtomicBoolean callbackDelivered = new AtomicBoolean();
        private volatile Runnable completion;
    }

    private static final class ActiveMaintenance {
        private final BackupCoordinator.MaintenanceKind kind;
        private final BackupCancellation cancellation;
        private final CompletableFuture<Void> workerDone = new CompletableFuture<>();
        private final AtomicBoolean terminal = new AtomicBoolean();
        private final AtomicBoolean callbackDelivered = new AtomicBoolean();
        private volatile Runnable completion;

        private ActiveMaintenance(BackupCoordinator.MaintenanceKind kind,
                                  BackupCancellation cancellation) {
            this.kind = kind;
            this.cancellation = cancellation;
        }
    }
}
