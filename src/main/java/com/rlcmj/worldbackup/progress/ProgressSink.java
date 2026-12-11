package com.rlcmj.worldbackup.progress;

/** Optional stage reporting, independent of Minecraft and the storage implementation. */
public interface ProgressSink {
    ProgressSink NONE = (stage, unit, total) -> ProgressStep.NONE;

    /** A negative total means that this stage has no known denominator. */
    ProgressStep begin(ProgressStage stage, ProgressUnit unit, long total);

    /** Null observers become NONE; runtime observer failures are isolated and logged once. */
    static ProgressSink safe(ProgressSink sink) {
        return SafeProgressSink.wrap(sink);
    }
}
