package com.rlcmj.worldbackup.progress;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Keeps optional observers from interrupting storage or world cleanup. */
final class SafeProgressSink implements ProgressSink {
    private static final Logger LOGGER = Logger.getLogger(SafeProgressSink.class.getName());
    private final ProgressSink delegate;
    private final AtomicBoolean warned = new AtomicBoolean();

    private SafeProgressSink(ProgressSink delegate) {
        this.delegate = delegate;
    }

    static ProgressSink wrap(ProgressSink sink) {
        if (sink == null || sink == ProgressSink.NONE) return ProgressSink.NONE;
        return sink instanceof SafeProgressSink ? sink : new SafeProgressSink(sink);
    }

    @Override public ProgressStep begin(ProgressStage stage, ProgressUnit unit, long total) {
        final ProgressStep step;
        try {
            step = delegate.begin(stage, unit, total);
        } catch (RuntimeException failure) {
            warnOnce(failure);
            return ProgressStep.NONE;
        }
        if (step == null || step == ProgressStep.NONE) return ProgressStep.NONE;
        return new ProgressStep() {
            @Override public void advance(long amount) {
                try { step.advance(amount); } catch (RuntimeException failure) { warnOnce(failure); }
            }
            @Override public void set(long processed) {
                try { step.set(processed); } catch (RuntimeException failure) { warnOnce(failure); }
            }
            @Override public void complete() {
                try { step.complete(); } catch (RuntimeException failure) { warnOnce(failure); }
            }
        };
    }

    private void warnOnce(RuntimeException failure) {
        if (!warned.compareAndSet(false, true)) return;
        try {
            LOGGER.log(Level.WARNING, "Progress observer failed; further observer failures are suppressed.", failure);
        } catch (RuntimeException loggingFailure) {
            // A logging handler is also optional observer code. Errors still propagate.
        }
    }
}
