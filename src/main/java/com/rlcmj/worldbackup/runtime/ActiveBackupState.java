package com.rlcmj.worldbackup.runtime;

import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupMetadataRequest;
import com.rlcmj.worldbackup.core.BackupResult;
import com.rlcmj.worldbackup.core.BackupTrigger;
import com.rlcmj.worldbackup.progress.OperationProgress;
import com.rlcmj.worldbackup.progress.ProgressKind;
import com.rlcmj.worldbackup.progress.ProgressSink;
import com.rlcmj.worldbackup.progress.ProgressStage;
import com.rlcmj.worldbackup.progress.ProgressUnit;

import java.lang.ref.WeakReference;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Holds per-backup lifecycle state, phase barriers, and preparation interrupt ownership. */
final class ActiveBackupState {
    static final int PREFLIGHT_QUEUED = 0;
    static final int PREFLIGHT_CAPTURING = 1;
    static final int PREFLIGHT_VALIDATION_QUEUED = 2;
    static final int PREFLIGHT_VALIDATING = 3;
    static final int PREFLIGHT_CANCELLED = 4;
    static final int PREFLIGHT_DONE = 5;
    static final int WORKER_PENDING = 0;
    static final int WORKER_RUNNING = 1;
    static final int WORKER_CANCELLED = 2;
    static final int WORKER_DONE = 3;
    static final int PREPARATION_QUEUED = 0;
    static final int PREPARATION_CLAIMED = 1;
    static final int PREPARATION_CANCELLED = 2;

    final Object server;
    final BackupTrigger trigger;
    final long startedNanos;
    final BackupMetadataRequest metadataRequest;
    final BackupCancellation cancellation = new BackupCancellation();
    final CompletableFuture<BackupResult> result = new CompletableFuture<>();
    final CompletableFuture<Void> preflightDone = new CompletableFuture<>();
    final CompletableFuture<Void> preparationDone = new CompletableFuture<>();
    final CompletableFuture<Object> stageResult = new CompletableFuture<>();
    final CompletableFuture<Void> stageDone = new CompletableFuture<>();
    final CompletableFuture<Void> workerDone = new CompletableFuture<>();
    final AtomicBoolean terminal = new AtomicBoolean();
    final AtomicInteger workerState = new AtomicInteger(WORKER_PENDING);
    final AtomicInteger preparationState = new AtomicInteger(PREPARATION_QUEUED);
    final AtomicInteger preflightState = new AtomicInteger(PREFLIGHT_QUEUED);
    final AtomicBoolean shutdown = new AtomicBoolean();
    final AtomicBoolean finished = new AtomicBoolean();
    final AtomicBoolean finishRunning = new AtomicBoolean();
    final AtomicBoolean finishPending = new AtomicBoolean();
    final AtomicInteger finishCleanupAttempts = new AtomicInteger();

    volatile Object snapshot;
    volatile Object context;
    volatile Object plan;
    volatile Object prepared;
    volatile BackupCoordinator.BackupJob job;
    volatile Future<?> workerTask;
    volatile Future<?> stageTask;
    volatile Future<?> preflightTask;
    volatile Thread preflightThread;
    private Thread preparationThread;
    private boolean preparationInterruptedOnEntry;
    private boolean preparationInterruptOwned;
    volatile Thread stageThread;
    volatile BackupCoordinator.Cancellable watchdog;
    volatile Completion completion;
    volatile boolean worldsReleased;
    volatile BackupProgress progress;

    ActiveBackupState(Object server, BackupTrigger trigger, long startedNanos) {
        this(server, trigger, startedNanos, BackupMetadataRequest.none());
    }

    ActiveBackupState(Object server, BackupTrigger trigger, long startedNanos,
                      BackupMetadataRequest metadataRequest) {
        this.server = server;
        this.trigger = trigger;
        this.startedNanos = startedNanos;
        this.metadataRequest = metadataRequest == null
            ? BackupMetadataRequest.none() : metadataRequest;
    }

    synchronized void cancelQueuedPreflight() {
        int state = preflightState.get();
        if (state != PREFLIGHT_QUEUED && state != PREFLIGHT_VALIDATION_QUEUED) return;
        if (preflightState.compareAndSet(state, PREFLIGHT_CANCELLED)) {
            preflightDone.complete(null);
        }
    }

    boolean cancelQueuedPreparation() {
        if (!preparationState.compareAndSet(PREPARATION_QUEUED, PREPARATION_CANCELLED)) return false;
        preparationDone.complete(null);
        stageDone.complete(null);
        workerDone.complete(null);
        return true;
    }

    synchronized void startPreparation(Thread thread) {
        preparationThread = thread;
        preparationInterruptedOnEntry = thread.isInterrupted();
        preparationInterruptOwned = false;
    }

    synchronized void interruptPreparation() {
        Thread thread = preparationThread;
        if (thread == null) return;
        preparationInterruptOwned = true;
        thread.interrupt();
    }

    synchronized boolean finishPreparation(Thread thread) {
        if (preparationThread != thread) return false;
        preparationThread = null;
        boolean consume = preparationInterruptOwned && !preparationInterruptedOnEntry;
        preparationInterruptOwned = false;
        preparationInterruptedOnEntry = false;
        return consume;
    }

    void cancelWatchdog() {
        BackupCoordinator.Cancellable current = watchdog;
        if (current != null) current.cancel();
    }

    static final class BackupProgress {
        final WeakReference<Object> origin;
        final OperationProgress operation;
        final ProgressSink sink;

        BackupProgress(Object server, BackupCoordinator.NanoClock clock) {
            origin = new WeakReference<>(server);
            operation = new OperationProgress(ProgressKind.BACKUP, clock::nanoTime);
            sink = ProgressSink.safe(operation);
        }

        void begin(ProgressStage stage) {
            sink.begin(stage, ProgressUnit.NONE, -1);
        }
    }

    static final class Completion {
        final BackupResult result;
        volatile Throwable failure;
        final boolean timedOut;

        Completion(BackupResult result, Throwable failure, boolean timedOut) {
            this.result = result;
            this.failure = failure;
            this.timedOut = timedOut;
        }
    }
}
