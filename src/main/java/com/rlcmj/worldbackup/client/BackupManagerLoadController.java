package com.rlcmj.worldbackup.client;

import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.progress.OperationProgress;
import com.rlcmj.worldbackup.progress.ProgressKind;
import com.rlcmj.worldbackup.progress.ProgressSink;
import com.rlcmj.worldbackup.progress.ProgressSnapshot;

import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

final class BackupManagerLoadController<T> {
    private final ExecutorService worker;
    private final ClientScheduler clientScheduler;
    private final LongSupplier clock;
    private int generation;
    private BackupCancellation cancellation;
    private Future<?> future;
    private boolean loading;
    private boolean loaded;
    private OperationProgress progress;
    private Session<T> session;

    BackupManagerLoadController(ExecutorService worker, ClientScheduler clientScheduler) {
        this(worker, clientScheduler, System::nanoTime);
    }

    BackupManagerLoadController(ExecutorService worker, ClientScheduler clientScheduler,
                                LongSupplier clock) {
        this.worker = Objects.requireNonNull(worker, "worker");
        this.clientScheduler = Objects.requireNonNull(clientScheduler, "clientScheduler");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    synchronized void start(LoadOperation<T> operation, Completion<T> completion) {
        Objects.requireNonNull(operation, "operation");
        startWithProgress((cancellation, sink) -> operation.load(cancellation), completion);
    }

    synchronized void startWithProgress(ProgressLoadOperation<T> operation,
                                        Completion<T> completion) {
        Objects.requireNonNull(operation, "operation");
        startStreaming((cancellation, sink, cumulative) -> operation.load(cancellation, sink),
            value -> { }, completion);
    }

    /** Each update must be a complete, immutable cumulative value owned by the caller. */
    synchronized void startStreaming(StreamingLoadOperation<T> operation, Consumer<T> updated,
                                      Completion<T> completion) {
        Objects.requireNonNull(operation, "operation");
        Objects.requireNonNull(updated, "updated");
        Objects.requireNonNull(completion, "completion");
        cancelCurrent();
        final int requestedGeneration = ++generation;
        final BackupCancellation requestedCancellation = new BackupCancellation();
        cancellation = requestedCancellation;
        final OperationProgress requestedProgress = new OperationProgress(ProgressKind.LOAD, clock);
        final ProgressSink requestedSink = ProgressSink.safe(requestedProgress);
        progress = requestedProgress;
        loading = true;
        loaded = false;
        final Session<T> requestedSession = new Session<>(requestedGeneration, updated, completion);
        session = requestedSession;
        try {
            Future<?> submitted = worker.submit(() -> {
                T value = null;
                Throwable failure = null;
                try {
                    value = operation.load(requestedCancellation, requestedSink,
                        cumulative -> enqueueUpdate(requestedSession, cumulative));
                } catch (Throwable loadFailure) {
                    failure = loadFailure;
                }
                enqueueTerminal(requestedSession, value, failure);
            });
            // An executor and scheduler may both run inline. Their callbacks can
            // finish this load or start another before submit returns its Future.
            if (accepts(requestedSession)) future = submitted;
            else submitted.cancel(true);
        } catch (RuntimeException submissionFailure) {
            enqueueTerminal(requestedSession, null, submissionFailure);
        }
    }

    synchronized void cancel() {
        generation++;
        cancelCurrent();
        loading = false;
        loaded = false;
    }

    synchronized boolean isLoading() {
        return loading;
    }

    synchronized boolean isLoaded() {
        return loaded;
    }

    synchronized ProgressSnapshot getProgress() {
        return progress == null ? null : progress.snapshot();
    }

    /** Called by the active screen on its client update thread. */
    synchronized void retryPendingPublication() {
        Session<T> current = session;
        if (!accepts(current) || !current.hasPending()) return;
        // The scheduler might have queued a command before throwing. Keep its
        // single queue slot, but retire its ownership of any later revision.
        acceptPending(current);
    }

    private void enqueueUpdate(Session<T> requested, T value) {
        final Delivery<T> delivery;
        synchronized (this) {
            if (!accepts(requested) || requested.terminal != null) return;
            requested.update = new Publication<>(++requested.revision, value, null);
            delivery = reserveDelivery(requested);
        }
        schedule(delivery);
    }

    private void enqueueTerminal(Session<T> requested, T value, Throwable failure) {
        final Delivery<T> delivery;
        synchronized (this) {
            if (!accepts(requested) || requested.terminal != null) return;
            // A failure cannot replace metadata that has not reached the client.
            requested.terminal = new Publication<>(++requested.revision, value, failure);
            delivery = reserveDelivery(requested);
        }
        schedule(delivery);
    }

    private Delivery<T> reserveDelivery(Session<T> requested) {
        if (!accepts(requested) || requested.delivery != null || !requested.hasPending()) return null;
        Delivery<T> delivery = new Delivery<>(requested, requested.revision);
        requested.delivery = delivery;
        return delivery;
    }

    private void schedule(Delivery<T> delivery) {
        if (delivery == null) return;
        try {
            clientScheduler.schedule(() -> publish(delivery));
        } catch (RuntimeException ignored) {
            // Preserve pending values for client retry. Never restore a delivery
            // that the scheduler executed before throwing.
        }
    }

    private void publish(Delivery<T> delivery) {
        final Delivery<T> next;
        synchronized (this) {
            Session<T> requested = delivery.session;
            if (!accepts(requested) || requested.delivery != delivery) return;
            requested.delivery = null;
            if (delivery.revision > requested.acceptedRevision) acceptPending(requested);
            // A retired queued callback releases its queue slot without gaining
            // ownership of snapshots emitted after a client retry accepted it.
            next = reserveDelivery(requested);
        }
        schedule(next);
    }

    /** Invoked only by the client scheduler or the screen's client-thread retry. */
    private void acceptPending(Session<T> requested) {
        Publication<T> update = requested.update;
        requested.update = null;
        if (update != null && update.revision > requested.acceptedRevision) {
            requested.acceptedRevision = update.revision;
            requested.updated.accept(update.value);
        }
        // User callbacks may reenter cancel/start. Keeping acceptance and its
        // callbacks under the same monitor also excludes concurrent cancellation.
        if (!accepts(requested)) return;
        Publication<T> terminal = requested.terminal;
        if (terminal == null || terminal.revision <= requested.acceptedRevision) return;
        requested.terminal = null;
        requested.acceptedRevision = terminal.revision;
        future = null;
        cancellation = null;
        loading = false;
        loaded = terminal.failure == null;
        if (loaded) progress.succeed();
        else progress.fail();
        if (terminal.failure == null) requested.completion.succeeded(terminal.value);
        else requested.completion.failed(terminal.failure);
    }

    private boolean accepts(Session<T> requested) {
        return requested != null && requested == session && requested.generation == generation && loading;
    }

    private void cancelCurrent() {
        if (session != null) {
            session.update = null;
            session.terminal = null;
            session.delivery = null;
            session = null;
        }
        if (progress != null) progress.cancel();
        if (cancellation != null) {
            cancellation.cancel();
            cancellation = null;
        }
        if (future != null) {
            future.cancel(true);
            future = null;
        }
    }

    @FunctionalInterface
    interface LoadOperation<T> {
        T load(BackupCancellation cancellation) throws Exception;
    }

    @FunctionalInterface
    interface ProgressLoadOperation<T> {
        T load(BackupCancellation cancellation, ProgressSink progress) throws Exception;
    }

    @FunctionalInterface
    interface StreamingLoadOperation<T> {
        T load(BackupCancellation cancellation, ProgressSink progress, Consumer<T> cumulative) throws Exception;
    }

    private static final class Publication<T> {
        final long revision;
        final T value;
        final Throwable failure;
        Publication(long revision, T value, Throwable failure) {
            this.revision = revision;
            this.value = value;
            this.failure = failure;
        }
    }

    private static final class Session<T> {
        final int generation;
        final Consumer<T> updated;
        final Completion<T> completion;
        long revision;
        long acceptedRevision;
        Publication<T> update;
        Publication<T> terminal;
        Delivery<T> delivery;

        Session(int generation, Consumer<T> updated, Completion<T> completion) {
            this.generation = generation;
            this.updated = updated;
            this.completion = completion;
        }

        boolean hasPending() {
            return update != null || terminal != null;
        }
    }

    private static final class Delivery<T> {
        final Session<T> session;
        final long revision;

        Delivery(Session<T> session, long revision) {
            this.session = session;
            this.revision = revision;
        }
    }

    @FunctionalInterface
    interface ClientScheduler {
        void schedule(Runnable command);
    }

    interface Completion<T> {
        void succeeded(T value);
        void failed(Throwable failure);
    }
}
