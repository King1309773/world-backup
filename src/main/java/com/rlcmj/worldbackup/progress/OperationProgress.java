package com.rlcmj.worldbackup.progress;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/** One operation, with stage-local counts and immutable snapshots for readers. */
public final class OperationProgress implements ProgressSink {
    private static final long PUBLISH_INTERVAL_NANOS = 200000000L;
    private static final AtomicLong NEXT_ID = new AtomicLong();

    private final long operationId = NEXT_ID.incrementAndGet();
    private final ProgressKind kind;
    private final LongSupplier nanoClock;
    private final long startedNanos;
    private volatile ProgressSnapshot snapshot;

    // Mutations are guarded by this operation; readers only need the volatile snapshot.
    private ProgressStage stage = ProgressStage.QUEUED;
    private ProgressUnit unit = ProgressUnit.NONE;
    private ProgressStatus status = ProgressStatus.RUNNING;
    private long processed;
    private long total = -1;
    private boolean stageCompleted;
    private Object activeToken;
    private long sampledNanos;
    private long publishedNanos;
    private long sequence;

    public OperationProgress(ProgressKind kind) {
        this(kind, System::nanoTime);
    }

    public OperationProgress(ProgressKind kind, LongSupplier nanoClock) {
        this.kind = Objects.requireNonNull(kind, "kind");
        this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
        startedNanos = nanoClock.getAsLong();
        sampledNanos = publishedNanos = startedNanos;
        snapshot = newSnapshot(startedNanos);
    }

    @Override public synchronized ProgressStep begin(ProgressStage stage, ProgressUnit unit, long total) {
        if (status != ProgressStatus.RUNNING) return ProgressStep.NONE;
        Objects.requireNonNull(stage, "stage");
        Objects.requireNonNull(unit, "unit");
        this.stage = stage;
        this.unit = unit;
        this.total = total < 0 ? -1 : total;
        processed = 0;
        stageCompleted = false;
        final Object token = new Object();
        activeToken = token;
        publish(sampleNanos());
        return new ProgressStep() {
            @Override public void advance(long amount) { update(token, amount, false); }
            @Override public void set(long value) { update(token, value, true); }
            @Override public void complete() { completeStage(token); }
        };
    }

    public ProgressSnapshot snapshot() {
        return snapshot;
    }

    public void succeed() { finish(ProgressStatus.SUCCEEDED); }
    public void skip() { finish(ProgressStatus.SKIPPED); }
    public void fail() { finish(ProgressStatus.FAILED); }
    public void cancel() { finish(ProgressStatus.CANCELLED); }

    private synchronized void update(Object token, long value, boolean absolute) {
        if (!accepts(token) || value < 0 || (!absolute && value == 0)) return;
        long next = absolute ? value : saturatedAdd(processed, value);
        if (total >= 0) next = Math.min(next, total);
        if (next <= processed) return;
        processed = next;
        long now = sampleNanos();
        if (now - publishedNanos >= PUBLISH_INTERVAL_NANOS) publish(now);
    }

    private synchronized void completeStage(Object token) {
        if (!accepts(token)) return;
        if (total >= 0) processed = total;
        stageCompleted = true;
        publish(sampleNanos());
    }

    private boolean accepts(Object token) {
        return status == ProgressStatus.RUNNING && !stageCompleted && token == activeToken;
    }

    private synchronized void finish(ProgressStatus terminalStatus) {
        if (status != ProgressStatus.RUNNING) return;
        status = terminalStatus;
        activeToken = null;
        publish(sampleNanos());
    }

    private long sampleNanos() {
        long now = nanoClock.getAsLong();
        // Subtraction preserves elapsed time across System.nanoTime's signed wrap.
        if (now - sampledNanos >= 0) sampledNanos = now;
        return sampledNanos;
    }

    private void publish(long now) {
        publishedNanos = now;
        sequence = saturatedAdd(sequence, 1);
        snapshot = newSnapshot(now);
    }

    private ProgressSnapshot newSnapshot(long now) {
        return new ProgressSnapshot(operationId, kind, stage, unit, processed, total, status,
            startedNanos, now, status == ProgressStatus.RUNNING ? 0 : now, sequence, stageCompleted);
    }

    private static long saturatedAdd(long left, long right) {
        return right > Long.MAX_VALUE - left ? Long.MAX_VALUE : left + right;
    }
}
