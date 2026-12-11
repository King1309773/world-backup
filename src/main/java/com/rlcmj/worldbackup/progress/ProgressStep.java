package com.rlcmj.worldbackup.progress;

/** Handle for exactly one stage; complete() ends the stage, not the operation. */
public interface ProgressStep {
    ProgressStep NONE = new ProgressStep() {
        @Override public void advance(long amount) { }
        @Override public void set(long processed) { }
        @Override public void complete() { }
    };

    /** Adds a nonnegative amount, saturating at the known total or Long.MAX_VALUE. */
    void advance(long amount);
    /** Reports an absolute count without allowing a stage's count to regress. */
    void set(long processed);
    void complete();
}
