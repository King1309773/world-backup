package com.rlcmj.worldbackup.progress;

import java.math.BigInteger;

/** A stable value that can be retained or read from any thread. Times are raw nanoTime values. */
public final class ProgressSnapshot {
    private static final BigInteger HUNDRED = BigInteger.valueOf(100);

    private final long operationId;
    private final ProgressKind kind;
    private final ProgressStage stage;
    private final ProgressUnit unit;
    private final long processed;
    private final long total;
    private final ProgressStatus status;
    private final long startedNanos;
    private final long updatedNanos;
    private final long finishedNanos;
    private final long sequence;
    private final boolean stageCompleted;

    ProgressSnapshot(long operationId, ProgressKind kind, ProgressStage stage, ProgressUnit unit,
                     long processed, long total, ProgressStatus status, long startedNanos,
                     long updatedNanos, long finishedNanos, long sequence, boolean stageCompleted) {
        this.operationId = operationId;
        this.kind = kind;
        this.stage = stage;
        this.unit = unit;
        this.processed = processed;
        this.total = total;
        this.status = status;
        this.startedNanos = startedNanos;
        this.updatedNanos = updatedNanos;
        this.finishedNanos = finishedNanos;
        this.sequence = sequence;
        this.stageCompleted = stageCompleted;
    }

    public long getOperationId() { return operationId; }
    public ProgressKind getKind() { return kind; }
    public ProgressStage getStage() { return stage; }
    public ProgressUnit getUnit() { return unit; }
    public long getProcessed() { return processed; }
    /** Returns -1 when the current stage has no known total. */
    public long getTotal() { return total; }
    public ProgressStatus getStatus() { return status; }
    public long getStartedNanos() { return startedNanos; }
    public long getUpdatedNanos() { return updatedNanos; }
    /** Only meaningful when isTerminal() is true; a running operation returns zero. */
    public long getFinishedNanos() { return finishedNanos; }
    public long getSequence() { return sequence; }
    public boolean isTerminal() { return status != ProgressStatus.RUNNING; }

    /** Current-stage percentage, never an estimate of whole-operation completion. */
    public int getPercent() {
        if (status == ProgressStatus.SUCCEEDED) return 100;
        if (status != ProgressStatus.RUNNING || total < 0) return -1;
        if (total == 0) return stageCompleted ? 100 : 0;
        // Integer arithmetic avoids overflow and premature 100% near Long.MAX_VALUE.
        return BigInteger.valueOf(processed).multiply(HUNDRED)
            .divide(BigInteger.valueOf(total)).intValue();
    }
}
