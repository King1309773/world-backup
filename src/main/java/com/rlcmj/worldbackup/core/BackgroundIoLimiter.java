package com.rlcmj.worldbackup.core;

import java.io.InterruptedIOException;
import java.util.Objects;

/**
 * One task's logical stream-throughput budget. Pass the same instance between
 * that task's sequential phases; concurrent use is not supported. This does not
 * limit aggregate physical disk traffic, compression CPU work, or frame rate.
 */
public final class BackgroundIoLimiter {
    private static final long NANOS_PER_SECOND = 1_000_000_000L;
    private static final long BYTES_PER_MIB = 1024L * 1024L;
    private static final long MAX_BURST_BYTES = 64L * 1024L;
    private static final long MAX_CREDIT = MAX_BURST_BYTES * NANOS_PER_SECOND;
    private static final long MAX_WAIT_NANOS = 50_000_000L;

    private final long bytesPerSecond;
    private final NanoClock clock;
    private final Waiter waiter;
    // Byte-nanosecond units preserve fractional-byte credit without floating point.
    private long credit = MAX_CREDIT;
    private long lastRefillNanos;

    public static BackgroundIoLimiter unlimited() {
        return fromMiBPerSecond(0);
    }

    /** Rates are clamped to 0..1024 MiB/s, matching captured configuration. */
    public static BackgroundIoLimiter fromMiBPerSecond(int rate) {
        return new BackgroundIoLimiter(rate, System::nanoTime,
            nanos -> Thread.sleep(nanos / 1_000_000L, (int) (nanos % 1_000_000L)));
    }

    BackgroundIoLimiter(int rate, NanoClock clock, Waiter waiter) {
        this.bytesPerSecond = Math.max(0, Math.min(1024, rate)) * BYTES_PER_MIB;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.waiter = Objects.requireNonNull(waiter, "waiter");
        if (bytesPerSecond != 0) lastRefillNanos = clock.nanoTime();
    }

    /**
     * Charges actual logical bytes. Unlimited budgets leave cancellation and
     * interruption policy to the caller, as legacy unmetered paths did.
     */
    public void acquire(long logicalBytes, BackupCancellation cancellation)
            throws InterruptedIOException {
        if (logicalBytes < 0) throw new IllegalArgumentException("logicalBytes must not be negative");
        if (bytesPerSecond == 0 || logicalBytes == 0) return;

        long remaining = logicalBytes;
        while (remaining > 0) {
            long chunk = Math.min(remaining, MAX_BURST_BYTES);
            long charge = chunk * NANOS_PER_SECOND;
            while (true) {
                check(cancellation);
                refill();
                check(cancellation);
                if (credit >= charge) {
                    credit -= charge;
                    check(cancellation);
                    break;
                }
                long waitNanos = Math.min(MAX_WAIT_NANOS,
                    divideRoundingUp(charge - credit, bytesPerSecond));
                check(cancellation);
                try {
                    waiter.awaitNanos(waitNanos);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    InterruptedIOException failure = new InterruptedIOException(
                        "Interrupted while limiting background IO");
                    failure.initCause(interrupted);
                    throw failure;
                }
                check(cancellation);
            }
            remaining -= chunk;
        }
    }

    private void refill() {
        long now = clock.nanoTime();
        // Subtraction also handles System.nanoTime's signed wraparound.
        long elapsed = now - lastRefillNanos;
        if (elapsed <= 0) return;
        lastRefillNanos = now;
        long missing = MAX_CREDIT - credit;
        // Cap before multiplying: even a very long idle cannot overflow or bank
        // more than 64 KiB. The other branch's product is strictly below missing.
        if (elapsed >= divideRoundingUp(missing, bytesPerSecond)) {
            credit = MAX_CREDIT;
        } else {
            credit += elapsed * bytesPerSecond;
        }
    }

    private static long divideRoundingUp(long numerator, long denominator) {
        return numerator / denominator + (numerator % denominator == 0 ? 0 : 1);
    }

    private static void check(BackupCancellation cancellation) throws InterruptedIOException {
        if (cancellation != null) {
            cancellation.check();
        } else if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("Background IO interrupted");
        }
    }

    @FunctionalInterface
    interface NanoClock {
        long nanoTime();
    }

    @FunctionalInterface
    interface Waiter {
        void awaitNanos(long nanos) throws InterruptedException;
    }
}
