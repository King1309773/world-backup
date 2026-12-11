package com.rlcmj.worldbackup.core;

import org.junit.After;
import org.junit.Test;

import java.io.InterruptedIOException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class BackgroundIoLimiterTest {
    private static final long MIB = 1024L * 1024L;
    private static final long BURST = 64L * 1024L;

    @After
    public void clearTestInterrupt() {
        Thread.interrupted();
    }

    @Test
    public void oneMiBAtOneMiBPerSecondAllowsOnlyTheInitial64KiBBurst() throws Exception {
        FakeTime time = new FakeTime();
        BackgroundIoLimiter limiter = time.limiter(1);

        limiter.acquire(MIB, new BackupCancellation());

        assertEquals(937_500_000L, time.elapsed);
        assertTrue(time.waitCalls > 0);
        assertTrue(time.maxWait <= 50_000_000L);
        assertTrue(time.minWait > 0);
    }

    @Test
    public void initialBurstIsFreeButTheNextByteWaits() throws Exception {
        FakeTime time = new FakeTime();
        BackgroundIoLimiter limiter = time.limiter(1);
        limiter.acquire(BURST, null);
        assertEquals(0, time.waitCalls);

        limiter.acquire(1, null);

        assertEquals(954L, time.elapsed);
    }

    @Test
    public void defaultZeroAndNegativeRatesNeverWaitOrReadTheClock() throws Exception {
        for (int rate : new int[] {0, -1, Integer.MIN_VALUE}) {
            FakeTime time = new FakeTime();
            BackgroundIoLimiter limiter = time.limiter(rate);

            limiter.acquire(Long.MAX_VALUE, null);

            assertEquals(0, time.waitCalls);
            assertEquals(0, time.clockReads);
        }
    }

    @Test
    public void unlimitedFactoriesPreserveCallerCancellationAndInterruptPolicy() throws Exception {
        BackupCancellation cancelled = new BackupCancellation();
        cancelled.cancel();
        Thread.currentThread().interrupt();

        BackgroundIoLimiter.unlimited().acquire(Long.MAX_VALUE, cancelled);
        BackgroundIoLimiter.fromMiBPerSecond(0).acquire(MIB, null);
        BackgroundIoLimiter.fromMiBPerSecond(Integer.MIN_VALUE).acquire(MIB, null);

        assertTrue(Thread.currentThread().isInterrupted());
    }

    @Test
    public void zeroWorkDoesNotWaitOrSpendTheInitialBurst() throws Exception {
        FakeTime time = new FakeTime();
        BackgroundIoLimiter limiter = time.limiter(1);

        limiter.acquire(0, null);
        limiter.acquire(BURST, null);

        assertEquals(0, time.waitCalls);
    }

    @Test
    public void negativeWorkIsRejectedForBothLimitedAndUnlimitedBudgets() {
        assertThrows(IllegalArgumentException.class,
            () -> BackgroundIoLimiter.unlimited().acquire(-1, null));
        assertThrows(IllegalArgumentException.class,
            () -> new FakeTime().limiter(1).acquire(Long.MIN_VALUE, null));
    }

    @Test
    public void maximumAndOutOfRangeRatesUseTheSameSafe1024MiBBudget() throws Exception {
        for (int rate : new int[] {1024, 1025, Integer.MAX_VALUE}) {
            FakeTime time = new FakeTime();

            time.limiter(rate).acquire(MIB, null);

            assertTrue(time.elapsed >= 915_528L);
            // A full bucket may discard less than one nanosecond's rounded
            // surplus per 64 KiB refill in order to keep the burst bounded.
            assertTrue(time.elapsed <= 915_528L + MIB / BURST);
            assertTrue(time.minWait > 0);
            assertTrue(time.maxWait <= 50_000_000L);
        }
    }

    @Test
    public void longIdleCreditIsCappedWithoutMultiplicationOverflow() throws Exception {
        FakeTime time = new FakeTime();
        BackgroundIoLimiter limiter = time.limiter(1);
        limiter.acquire(BURST, null);
        time.now = Long.MAX_VALUE;

        limiter.acquire(2 * BURST, null);

        assertEquals(62_500_000L, time.elapsed);
        assertEquals(2, time.waitCalls);
    }

    @Test
    public void monotonicClockWrapKeepsElapsedTimeAndRateCorrect() throws Exception {
        FakeTime time = new FakeTime();
        time.now = Long.MAX_VALUE - 5_000_000L;

        time.limiter(1).acquire(MIB, null);

        assertEquals(937_500_000L, time.elapsed);
        assertTrue(time.now < 0);
    }

    @Test
    public void hugeLogicalRequestStartsWithBoundedSafeChunksAndRemainsCancellable() {
        FakeTime time = new FakeTime();
        BackupCancellation cancellation = new BackupCancellation();
        time.duringWait = cancellation::cancel;

        assertThrows(InterruptedIOException.class,
            () -> time.limiter(Integer.MAX_VALUE).acquire(Long.MAX_VALUE, cancellation));

        assertEquals(1, time.waitCalls);
        assertEquals(61_036L, time.maxWait);
    }

    @Test
    public void alreadyCancelledWorkDoesNotWaitOrCharge() throws Exception {
        FakeTime time = new FakeTime();
        BackgroundIoLimiter limiter = time.limiter(1);
        BackupCancellation cancellation = new BackupCancellation();
        cancellation.cancel();

        assertThrows(InterruptedIOException.class, () -> limiter.acquire(BURST, cancellation));
        limiter.acquire(BURST, null);

        assertEquals(0, time.waitCalls);
    }

    @Test
    public void cancellationDuringWaitStopsBeforeChargingThatChunk() throws Exception {
        FakeTime time = new FakeTime();
        BackgroundIoLimiter limiter = time.limiter(1);
        BackupCancellation cancellation = new BackupCancellation();
        limiter.acquire(BURST, null);
        time.duringWait = cancellation::cancel;

        assertThrows(InterruptedIOException.class, () -> limiter.acquire(BURST, cancellation));
        assertEquals(50_000_000L, time.elapsed);
        time.duringWait = null;
        limiter.acquire(BURST, null);

        assertEquals(62_500_000L, time.elapsed);
    }

    @Test
    public void cancellationObservedDuringClockReadIsCheckedBeforeCharging() throws Exception {
        FakeTime time = new FakeTime();
        BackgroundIoLimiter limiter = time.limiter(1);
        BackupCancellation cancellation = new BackupCancellation();
        time.duringClockRead = cancellation::cancel;

        assertThrows(InterruptedIOException.class, () -> limiter.acquire(BURST, cancellation));
        time.duringClockRead = null;
        limiter.acquire(BURST, null);

        assertEquals(0, time.waitCalls);
    }

    @Test
    public void interruptedWaitIsTranslatedAndReassertsTheInterrupt() {
        FakeTime time = new FakeTime();
        InterruptedException interrupted = new InterruptedException("test waiter interruption");
        time.interruptedWait = interrupted;

        InterruptedIOException failure = assertThrows(InterruptedIOException.class,
            () -> time.limiter(1).acquire(BURST + 1, null));

        assertSame(interrupted, failure.getCause());
        assertTrue(Thread.currentThread().isInterrupted());
        assertEquals(1, time.waitCalls);
    }

    @Test
    public void existingInterruptIsDetectedWithoutClearingItEvenWithoutCancellationToken() {
        FakeTime time = new FakeTime();
        BackgroundIoLimiter limiter = time.limiter(1);
        Thread.currentThread().interrupt();

        assertThrows(InterruptedIOException.class, () -> limiter.acquire(1, null));

        assertTrue(Thread.currentThread().isInterrupted());
        assertEquals(0, time.waitCalls);
    }

    @Test
    public void interruptSetDuringWaitIsDetectedWithoutClearingIt() {
        FakeTime time = new FakeTime();
        time.duringWait = () -> Thread.currentThread().interrupt();

        assertThrows(InterruptedIOException.class,
            () -> time.limiter(1).acquire(BURST + 1, null));

        assertTrue(Thread.currentThread().isInterrupted());
        assertEquals(1, time.waitCalls);
    }

    @Test
    public void oversleepNeverCreatesMoreThan64KiBOfIdleCredit() throws Exception {
        FakeTime time = new FakeTime();
        time.extraWaitElapsed = 3_600_000_000_000L;
        BackgroundIoLimiter limiter = time.limiter(1);
        limiter.acquire(BURST, null);

        limiter.acquire(1, null);
        limiter.acquire(BURST, null);

        assertEquals(2, time.waitCalls);
        assertEquals(954L, time.maxWait);
    }

    @Test
    public void returningEarlyFromAWaitDoesNotMintCredit() throws Exception {
        FakeTime time = new FakeTime();
        time.zeroElapsedWaits = 1;

        time.limiter(1).acquire(BURST + 1, null);

        assertEquals(2, time.waitCalls);
        assertEquals(954L, time.elapsed);
    }

    @Test
    public void fractionalByteCreditSurvivesRepeatedSmallAcquires() throws Exception {
        FakeTime time = new FakeTime();
        BackgroundIoLimiter limiter = time.limiter(1);
        limiter.acquire(BURST, null);

        for (int i = 0; i < 100; i++) limiter.acquire(1, null);

        assertEquals(95_368L, time.elapsed);
    }

    @Test
    public void separateTasksEachReceiveTheirOwnInitialBudget() throws Exception {
        FakeTime time = new FakeTime();
        BackgroundIoLimiter firstTask = time.limiter(1);
        BackgroundIoLimiter secondTask = time.limiter(1);

        firstTask.acquire(BURST, null);
        secondTask.acquire(BURST, null);

        assertEquals(0, time.waitCalls);
        firstTask.acquire(1, null);
        assertEquals(954L, time.elapsed);
    }

    @Test
    public void phasesUsingTheSameTaskObjectShareOneBudget() throws Exception {
        FakeTime time = new FakeTime();
        BackgroundIoLimiter taskBudget = time.limiter(1);

        taskBudget.acquire(BURST / 2, null);
        taskBudget.acquire(BURST / 2 + 1, null);

        assertEquals(954L, time.elapsed);
    }

    private static final class FakeTime
            implements BackgroundIoLimiter.NanoClock, BackgroundIoLimiter.Waiter {
        private long now;
        private long elapsed;
        private long maxWait;
        private long minWait = Long.MAX_VALUE;
        private long extraWaitElapsed;
        private int waitCalls;
        private int clockReads;
        private int zeroElapsedWaits;
        private Runnable duringWait;
        private Runnable duringClockRead;
        private InterruptedException interruptedWait;

        private BackgroundIoLimiter limiter(int rate) {
            return new BackgroundIoLimiter(rate, this, this);
        }

        @Override
        public long nanoTime() {
            clockReads++;
            if (duringClockRead != null) duringClockRead.run();
            return now;
        }

        @Override
        public void awaitNanos(long nanos) throws InterruptedException {
            assertTrue("wait must be positive", nanos > 0);
            assertTrue("wait must remain responsive", nanos <= 50_000_000L);
            waitCalls++;
            maxWait = Math.max(maxWait, nanos);
            minWait = Math.min(minWait, nanos);
            if (interruptedWait != null) throw interruptedWait;
            if (zeroElapsedWaits > 0) {
                zeroElapsedWaits--;
            } else {
                long advance = nanos + extraWaitElapsed;
                now += advance;
                elapsed += advance;
            }
            if (duringWait != null) duringWait.run();
        }
    }
}
