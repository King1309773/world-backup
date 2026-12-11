package com.rlcmj.worldbackup.core;

/** Deterministic clock bridge for exercising the real task budget in integration tests. */
public final class BackgroundIoTestBudgets {
    private BackgroundIoTestBudgets() { }

    public static final class Budget {
        public final BackgroundIoLimiter limiter;
        public long nanos;
        public int waits;
        public Runnable onWait = () -> { };

        public Budget() {
            limiter = new BackgroundIoLimiter(1, () -> nanos, delay -> {
                waits++;
                onWait.run();
                nanos += delay;
            });
        }
    }
}
