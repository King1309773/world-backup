package com.rlcmj.worldbackup.progress;

import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.Assert.*;

public class OperationProgressTest {
    @Test public void progressApiIsAvailableWithoutMinecraft() throws Exception {
        String[] types = {"ProgressKind", "ProgressUnit", "ProgressStatus", "ProgressStage",
            "ProgressStep", "ProgressSink", "OperationProgress", "ProgressSnapshot"};
        for (String type : types) {
            try {
                Class.forName("com.rlcmj.worldbackup.progress." + type);
            } catch (ClassNotFoundException missing) {
                fail("Missing progress API: " + type);
            }
        }
    }

    @Test public void startsQueuedWithStableIdentityAndMonotonicClockTime() {
        AtomicLong clock = new AtomicLong(123);
        OperationProgress progress = new OperationProgress(ProgressKind.BACKUP, clock::get);
        ProgressSnapshot queued = progress.snapshot();
        assertEquals(ProgressKind.BACKUP, queued.getKind());
        assertEquals(ProgressStage.QUEUED, queued.getStage());
        assertEquals(ProgressUnit.NONE, queued.getUnit());
        assertEquals(0, queued.getProcessed());
        assertEquals(-1, queued.getTotal());
        assertEquals(-1, queued.getPercent());
        assertEquals(ProgressStatus.RUNNING, queued.getStatus());
        assertFalse(queued.isTerminal());
        assertEquals(123, queued.getStartedNanos());
        assertEquals(123, queued.getUpdatedNanos());
        assertEquals(0, queued.getFinishedNanos());
        assertEquals(0, queued.getSequence());
        clock.set(456);
        progress.begin(ProgressStage.SCAN_FILES, ProgressUnit.FILES, 10);
        assertEquals(queued.getOperationId(), progress.snapshot().getOperationId());
        assertEquals(123, progress.snapshot().getStartedNanos());
        assertEquals(456, progress.snapshot().getUpdatedNanos());
    }

    @Test public void eachOperationHasItsOwnIdentityAndKind() {
        OperationProgress backup = new OperationProgress(ProgressKind.BACKUP);
        OperationProgress load = new OperationProgress(ProgressKind.LOAD);
        OperationProgress restore = new OperationProgress(ProgressKind.RESTORE);
        assertNotEquals(backup.snapshot().getOperationId(), load.snapshot().getOperationId());
        assertNotEquals(load.snapshot().getOperationId(), restore.snapshot().getOperationId());
        assertNotEquals(backup.snapshot().getOperationId(), restore.snapshot().getOperationId());
        assertEquals(ProgressKind.LOAD, load.snapshot().getKind());
        assertEquals(ProgressKind.RESTORE, restore.snapshot().getKind());
    }

    @Test public void stageChangesPublishImmediatelyAndResetStageLocalCounters() {
        AtomicLong clock = new AtomicLong(1000);
        OperationProgress progress = new OperationProgress(ProgressKind.BACKUP, clock::get);
        ProgressStep first = progress.begin(ProgressStage.HASH_FILES, ProgressUnit.BYTES, 100);
        first.complete();
        long previousSequence = progress.snapshot().getSequence();
        clock.incrementAndGet();
        progress.begin(ProgressStage.ARCHIVE_WRITE, ProgressUnit.BYTES, 40);
        ProgressSnapshot next = progress.snapshot();
        assertEquals(ProgressStage.ARCHIVE_WRITE, next.getStage());
        assertEquals(ProgressUnit.BYTES, next.getUnit());
        assertEquals(0, next.getProcessed());
        assertEquals(40, next.getTotal());
        assertEquals(0, next.getPercent());
        assertEquals(previousSequence + 1, next.getSequence());
        assertEquals(ProgressStatus.RUNNING, next.getStatus());
        assertEquals(0, next.getFinishedNanos());
    }

    @Test public void ordinaryUpdatesPublishAtMostOnceEveryTwoHundredMilliseconds() {
        AtomicLong clock = new AtomicLong(1000);
        OperationProgress progress = new OperationProgress(ProgressKind.BACKUP, clock::get);
        ProgressStep step = progress.begin(ProgressStage.STAGE_FILES, ProgressUnit.BYTES, 100);
        ProgressSnapshot initial = progress.snapshot();
        step.advance(3);
        clock.addAndGet(199999999);
        step.advance(4);
        assertSame(initial, progress.snapshot());
        clock.incrementAndGet();
        step.advance(5);
        ProgressSnapshot published = progress.snapshot();
        assertEquals(12, published.getProcessed());
        assertEquals(12, published.getPercent());
        assertEquals(initial.getSequence() + 1, published.getSequence());
        assertEquals(clock.get(), published.getUpdatedNanos());
        clock.addAndGet(199999999);
        step.advance(6);
        assertSame(published, progress.snapshot());
        clock.incrementAndGet();
        step.advance(7);
        assertEquals(25, progress.snapshot().getProcessed());
        assertEquals(published.getSequence() + 1, progress.snapshot().getSequence());
    }

    @Test public void stageCompletionPublishesImmediatelyWithoutFinishingTheOperation() {
        AtomicLong clock = new AtomicLong(1000);
        OperationProgress progress = new OperationProgress(ProgressKind.BACKUP, clock::get);
        ProgressStep step = progress.begin(ProgressStage.ARCHIVE_VERIFY, ProgressUnit.ARCHIVES, 3);
        ProgressSnapshot initial = progress.snapshot();
        step.advance(1);
        clock.incrementAndGet();
        step.complete();
        ProgressSnapshot completed = progress.snapshot();
        assertEquals(3, completed.getProcessed());
        assertEquals(100, completed.getPercent());
        assertEquals(initial.getSequence() + 1, completed.getSequence());
        assertEquals(1001, completed.getUpdatedNanos());
        assertEquals(ProgressStatus.RUNNING, completed.getStatus());
        assertEquals(0, completed.getFinishedNanos());
        assertFalse(completed.isTerminal());
        step.complete();
        step.advance(10);
        step.set(10);
        assertSame(completed, progress.snapshot());
    }

    @Test public void knownEmptyStageReachesOneHundredWhenCompleted() {
        AtomicLong clock = new AtomicLong(1);
        OperationProgress progress = new OperationProgress(ProgressKind.LOAD, clock::get);
        ProgressStep step = progress.begin(ProgressStage.READ_SAFETY_COPIES, ProgressUnit.BACKUPS, 0);
        clock.addAndGet(200000000);
        step.set(Long.MAX_VALUE);
        assertEquals(0, progress.snapshot().getProcessed());
        assertEquals(0, progress.snapshot().getPercent());
        clock.addAndGet(200000000);
        step.advance(Long.MAX_VALUE);
        assertEquals(0, progress.snapshot().getProcessed());
        assertEquals(0, progress.snapshot().getPercent());
        step.complete();
        assertEquals(0, progress.snapshot().getProcessed());
        assertEquals(0, progress.snapshot().getTotal());
        assertEquals(100, progress.snapshot().getPercent());
        assertEquals(ProgressStatus.RUNNING, progress.snapshot().getStatus());
    }

    @Test public void unknownTotalsStayUnknownEvenAfterStageCompletion() {
        AtomicLong clock = new AtomicLong(1);
        OperationProgress progress = new OperationProgress(ProgressKind.LOAD, clock::get);
        ProgressStep step = progress.begin(ProgressStage.READ_CATALOG, ProgressUnit.NONE, Long.MIN_VALUE);
        assertEquals(-1, progress.snapshot().getTotal());
        clock.addAndGet(200000000);
        step.advance(8);
        assertEquals(8, progress.snapshot().getProcessed());
        assertEquals(-1, progress.snapshot().getPercent());
        step.complete();
        assertEquals(8, progress.snapshot().getProcessed());
        assertEquals(-1, progress.snapshot().getTotal());
        assertEquals(-1, progress.snapshot().getPercent());
    }

    @Test public void countersIgnoreNegativeOrRegressiveInputs() {
        AtomicLong clock = new AtomicLong(1);
        OperationProgress progress = new OperationProgress(ProgressKind.RESTORE, clock::get);
        ProgressStep step = progress.begin(ProgressStage.RESTORE_REBUILD, ProgressUnit.FILES, 10);
        clock.addAndGet(200000000);
        step.set(4);
        ProgressSnapshot four = progress.snapshot();
        clock.addAndGet(200000000);
        step.set(3);
        step.set(Long.MIN_VALUE);
        step.advance(Long.MIN_VALUE);
        step.advance(-1);
        step.advance(0);
        assertSame(four, progress.snapshot());
        step.advance(3);
        assertEquals(7, progress.snapshot().getProcessed());
    }

    @Test public void unknownCountersSaturateRatherThanOverflow() {
        AtomicLong clock = new AtomicLong(1);
        OperationProgress progress = new OperationProgress(ProgressKind.BACKUP, clock::get);
        ProgressStep step = progress.begin(ProgressStage.SCAN_FILES, ProgressUnit.FILES, -1);
        clock.addAndGet(200000000);
        step.set(Long.MAX_VALUE - 1);
        clock.addAndGet(200000000);
        step.advance(Long.MAX_VALUE);
        assertEquals(Long.MAX_VALUE, progress.snapshot().getProcessed());
        assertEquals(-1, progress.snapshot().getPercent());
        clock.addAndGet(200000000);
        step.advance(Long.MAX_VALUE);
        assertEquals(Long.MAX_VALUE, progress.snapshot().getProcessed());
    }

    @Test public void knownCountersClampAndHugePercentagesNeverRoundUpEarly() {
        AtomicLong clock = new AtomicLong(1);
        OperationProgress progress = new OperationProgress(ProgressKind.BACKUP, clock::get);
        ProgressStep step = progress.begin(ProgressStage.HASH_FILES, ProgressUnit.BYTES, Long.MAX_VALUE);
        clock.addAndGet(200000000);
        step.set(Long.MAX_VALUE / 2);
        assertEquals(49, progress.snapshot().getPercent());
        clock.addAndGet(200000000);
        step.set(Long.MAX_VALUE - 1);
        assertEquals(99, progress.snapshot().getPercent());
        clock.addAndGet(200000000);
        step.advance(Long.MAX_VALUE);
        assertEquals(Long.MAX_VALUE, progress.snapshot().getProcessed());
        assertEquals(100, progress.snapshot().getPercent());
        ProgressStep small = progress.begin(ProgressStage.ARCHIVE_VERIFY, ProgressUnit.BYTES, 3);
        clock.addAndGet(200000000);
        small.set(Long.MAX_VALUE);
        assertEquals(3, progress.snapshot().getProcessed());
        assertEquals(100, progress.snapshot().getPercent());
    }

    @Test public void beginningAnotherStageInvalidatesAllOlderHandlesIncludingSameStage() {
        AtomicLong clock = new AtomicLong(1);
        OperationProgress progress = new OperationProgress(ProgressKind.RESTORE, clock::get);
        ProgressStep stale = progress.begin(ProgressStage.RESTORE_VERIFY_TEMP, ProgressUnit.BYTES, 100);
        progress.begin(ProgressStage.RESTORE_VERIFY_TEMP, ProgressUnit.BYTES, 20);
        ProgressSnapshot current = progress.snapshot();
        clock.addAndGet(200000000);
        stale.advance(100);
        stale.set(100);
        stale.complete();
        assertSame(current, progress.snapshot());
    }

    @Test public void successFlushesPendingCountersAndPermanentlyFreezesTheSnapshot() {
        AtomicLong clock = new AtomicLong(10);
        OperationProgress progress = new OperationProgress(ProgressKind.BACKUP, clock::get);
        ProgressStep step = progress.begin(ProgressStage.CLEANUP, ProgressUnit.FILES, -1);
        step.advance(2);
        clock.set(11);
        progress.succeed();
        ProgressSnapshot finished = progress.snapshot();
        assertEquals(2, finished.getProcessed());
        assertEquals(100, finished.getPercent());
        assertEquals(ProgressStatus.SUCCEEDED, finished.getStatus());
        assertTrue(finished.isTerminal());
        assertEquals(11, finished.getFinishedNanos());
        assertEquals(11, finished.getUpdatedNanos());
        clock.set(999999999);
        step.advance(1);
        step.set(100);
        step.complete();
        assertSame(ProgressStep.NONE, progress.begin(ProgressStage.PUBLISH, ProgressUnit.NONE, 0));
        progress.succeed();
        progress.fail();
        progress.cancel();
        assertSame(finished, progress.snapshot());
    }

    @Test public void skipFreezesTerminalSnapshotWithoutExposingOneHundredPercent() {
        AtomicLong clock = new AtomicLong(10);
        OperationProgress progress = new OperationProgress(ProgressKind.BACKUP, clock::get);
        ProgressStep step = progress.begin(ProgressStage.SCAN_FILES, ProgressUnit.FILES, 10);
        step.complete();
        assertEquals(100, progress.snapshot().getPercent());
        long sequence = progress.snapshot().getSequence();
        clock.set(25);
        progress.skip();
        ProgressSnapshot finished = progress.snapshot();
        assertEquals(ProgressStatus.SKIPPED, finished.getStatus());
        assertEquals(-1, finished.getPercent());
        assertEquals(25, finished.getFinishedNanos());
        assertEquals(sequence + 1, finished.getSequence());
        assertTrue(finished.isTerminal());
        progress.succeed();
        progress.fail();
        progress.cancel();
        progress.skip();
        step.advance(1);
        step.set(0);
        step.complete();
        assertSame(ProgressStep.NONE, progress.begin(ProgressStage.PUBLISH, ProgressUnit.NONE, 0));
        assertSame(finished, progress.snapshot());
    }

    @Test public void worldFrozenFlagMarksOnlyServerPausedSnapshotStages() {
        for (ProgressStage stage : ProgressStage.values()) {
            boolean expected = stage == ProgressStage.SAVE_WORLD
                || stage == ProgressStage.SCAN_FILES
                || stage == ProgressStage.STAGE_FILES;
            assertEquals("isWorldFrozen for " + stage, expected, stage.isWorldFrozen());
        }
    }

    @Test public void failureAndCancellationNeverExposeASuccessPercentage() {
        for (ProgressStatus terminal : new ProgressStatus[] {ProgressStatus.FAILED, ProgressStatus.CANCELLED}) {
            AtomicLong clock = new AtomicLong(10);
            OperationProgress progress = new OperationProgress(ProgressKind.RESTORE, clock::get);
            ProgressStep step = progress.begin(ProgressStage.RESTORE_ROLLBACK, ProgressUnit.FILES, 1);
            step.complete();
            assertEquals(100, progress.snapshot().getPercent());
            long sequence = progress.snapshot().getSequence();
            clock.set(11);
            if (terminal == ProgressStatus.FAILED) progress.fail(); else progress.cancel();
            ProgressSnapshot finished = progress.snapshot();
            assertEquals(terminal, finished.getStatus());
            assertEquals(-1, finished.getPercent());
            assertEquals(11, finished.getFinishedNanos());
            assertEquals(sequence + 1, finished.getSequence());
            assertTrue(finished.isTerminal());
            progress.succeed();
            progress.fail();
            progress.cancel();
            step.advance(1);
            step.set(0);
            step.complete();
            progress.begin(ProgressStage.RESTORE_VERIFY_FINAL, ProgressUnit.FILES, 2);
            assertSame(finished, progress.snapshot());
        }
    }

    @Test public void failureAndCancellationFlushCountersStillWaitingForPublication() {
        for (ProgressStatus terminal : new ProgressStatus[] {ProgressStatus.FAILED, ProgressStatus.CANCELLED}) {
            AtomicLong clock = new AtomicLong(1);
            OperationProgress progress = new OperationProgress(ProgressKind.RESTORE, clock::get);
            ProgressStep step = progress.begin(ProgressStage.RESTORE_REBUILD, ProgressUnit.FILES, 10);
            step.advance(3);
            assertEquals(0, progress.snapshot().getProcessed());
            clock.incrementAndGet();
            if (terminal == ProgressStatus.FAILED) progress.fail(); else progress.cancel();
            assertEquals(3, progress.snapshot().getProcessed());
            assertEquals(terminal, progress.snapshot().getStatus());
            assertEquals(-1, progress.snapshot().getPercent());
            assertEquals(2, progress.snapshot().getUpdatedNanos());
            assertEquals(2, progress.snapshot().getFinishedNanos());
        }
    }

    @Test public void snapshotsAlreadyPublishedAreImmutable() {
        AtomicLong clock = new AtomicLong(10);
        OperationProgress progress = new OperationProgress(ProgressKind.LOAD, clock::get);
        ProgressSnapshot queued = progress.snapshot();
        ProgressStep step = progress.begin(ProgressStage.CHECK_BACKUPS, ProgressUnit.BACKUPS, 4);
        ProgressSnapshot empty = progress.snapshot();
        clock.addAndGet(200000000);
        step.advance(3);
        ProgressSnapshot three = progress.snapshot();
        progress.succeed();
        assertEquals(ProgressStage.QUEUED, queued.getStage());
        assertEquals(-1, queued.getTotal());
        assertEquals(0, empty.getProcessed());
        assertEquals(0, empty.getPercent());
        assertEquals(3, three.getProcessed());
        assertEquals(75, three.getPercent());
        assertEquals(ProgressStatus.RUNNING, three.getStatus());
        assertEquals(0, three.getFinishedNanos());
    }

    @Test public void backwardsClockReadingsCannotMovePublishedTimesBackwards() {
        AtomicLong clock = new AtomicLong(-1000);
        OperationProgress progress = new OperationProgress(ProgressKind.RESTORE, clock::get);
        clock.set(-900);
        progress.begin(ProgressStage.RESTORE_VALIDATE, ProgressUnit.NONE, -1);
        clock.set(-1100);
        progress.fail();
        assertEquals(-1000, progress.snapshot().getStartedNanos());
        assertEquals(-900, progress.snapshot().getUpdatedNanos());
        assertEquals(-900, progress.snapshot().getFinishedNanos());
    }

    @Test public void nanoClockWraparoundPreservesThrottleElapsedTime() {
        AtomicLong clock = new AtomicLong(Long.MAX_VALUE - 100000000);
        OperationProgress progress = new OperationProgress(ProgressKind.BACKUP, clock::get);
        ProgressStep step = progress.begin(ProgressStage.HASH_FILES, ProgressUnit.BYTES, 10);
        clock.addAndGet(199999999);
        step.advance(2);
        assertEquals(0, progress.snapshot().getProcessed());
        clock.incrementAndGet();
        step.advance(1);
        assertEquals(3, progress.snapshot().getProcessed());
        assertEquals(clock.get(), progress.snapshot().getUpdatedNanos());
        clock.incrementAndGet();
        progress.succeed();
        assertTrue(progress.snapshot().isTerminal());
        assertEquals(clock.get(), progress.snapshot().getFinishedNanos());
        assertEquals(200000001, progress.snapshot().getFinishedNanos() - progress.snapshot().getStartedNanos());
    }

    @Test public void snapshotsRemainConsistentWhenReadFromAnotherThread() throws Exception {
        AtomicLong clock = new AtomicLong(1);
        OperationProgress progress = new OperationProgress(ProgressKind.BACKUP, clock::get);
        ProgressStep step = progress.begin(ProgressStage.HASH_FILES, ProgressUnit.BYTES, 1000);
        CountDownLatch firstPublished = new CountDownLatch(1);
        CountDownLatch releaseWriter = new CountDownLatch(1);
        FutureTask<Void> writer = new FutureTask<>(() -> {
            for (int i = 0; i < 1000; i++) {
                clock.addAndGet(200000000);
                step.advance(1);
                if (i == 0) {
                    firstPublished.countDown();
                    assertTrue("Reader did not release writer", releaseWriter.await(5, TimeUnit.SECONDS));
                }
            }
            progress.succeed();
            return null;
        });
        Thread thread = new Thread(writer, "progress-test-writer");
        thread.setDaemon(true);
        thread.start();
        try {
            assertTrue("Writer did not publish its first snapshot", firstPublished.await(5, TimeUnit.SECONDS));
            ProgressSnapshot active = progress.snapshot();
            assertFalse("Writer must remain active during the first read", writer.isDone());
            assertEquals(1, active.getProcessed());
            assertEquals(ProgressStatus.RUNNING, active.getStatus());
            long sequence = active.getSequence();
            releaseWriter.countDown();
            for (int i = 0; i < 1000; i++) {
                ProgressSnapshot snapshot = progress.snapshot();
                assertEquals(ProgressStage.HASH_FILES, snapshot.getStage());
                assertEquals(1000, snapshot.getTotal());
                assertEquals(1, snapshot.getStartedNanos());
                assertTrue(snapshot.getProcessed() >= 0 && snapshot.getProcessed() <= 1000);
                assertTrue(snapshot.getSequence() >= sequence);
                sequence = snapshot.getSequence();
            }
            writer.get(5, TimeUnit.SECONDS);
            assertEquals(1000, progress.snapshot().getProcessed());
            assertEquals(ProgressStatus.SUCCEEDED, progress.snapshot().getStatus());
        } finally {
            releaseWriter.countDown();
            writer.cancel(true);
            thread.join(TimeUnit.SECONDS.toMillis(5));
            assertFalse("Writer thread did not stop", thread.isAlive());
        }
    }

    @Test public void absentObserversAndStepsArePredictableNoOps() {
        assertSame(ProgressSink.NONE, ProgressSink.safe(null));
        assertSame(ProgressSink.NONE, ProgressSink.safe(ProgressSink.NONE));
        assertSame(ProgressStep.NONE, ProgressSink.NONE.begin(ProgressStage.QUEUED, ProgressUnit.NONE, -1));
        ProgressStep.NONE.advance(Long.MIN_VALUE);
        ProgressStep.NONE.set(Long.MAX_VALUE);
        ProgressStep.NONE.complete();
        ProgressSink safe = ProgressSink.safe((stage, unit, total) -> null);
        assertSame(safe, ProgressSink.safe(safe));
        assertSame(ProgressStep.NONE, safe.begin(ProgressStage.SCAN_FILES, ProgressUnit.FILES, 0));
    }

    @Test public void safeObserversReceiveTheOriginalStageAndCounterValues() {
        AtomicLong advanced = new AtomicLong();
        AtomicLong processed = new AtomicLong();
        AtomicInteger completions = new AtomicInteger();
        ProgressSink safe = ProgressSink.safe((stage, unit, total) -> {
            assertEquals(ProgressStage.RESTORE_REPLACE, stage);
            assertEquals(ProgressUnit.FILES, unit);
            assertEquals(7, total);
            return new ProgressStep() {
                @Override public void advance(long amount) { advanced.addAndGet(amount); }
                @Override public void set(long value) { processed.set(value); }
                @Override public void complete() { completions.incrementAndGet(); }
            };
        });
        ProgressStep step = safe.begin(ProgressStage.RESTORE_REPLACE, ProgressUnit.FILES, 7);
        step.advance(2);
        step.set(5);
        step.complete();
        assertEquals(2, advanced.get());
        assertEquals(5, processed.get());
        assertEquals(1, completions.get());
    }

    @Test public void observerBeginFailuresAreIsolatedAndLoggedOncePerWrapper() {
        AtomicInteger attempts = new AtomicInteger();
        try (LogCounter logs = new LogCounter()) {
            ProgressSink safe = ProgressSink.safe((stage, unit, total) -> {
                attempts.incrementAndGet();
                throw new IllegalStateException("observer begin failed");
            });
            for (int i = 0; i < 10; i++) {
                assertSame(ProgressStep.NONE, safe.begin(ProgressStage.SCAN_FILES, ProgressUnit.FILES, -1));
            }
            assertEquals(10, attempts.get());
            assertEquals(1, logs.count.get());
            ProgressSink another = ProgressSink.safe((stage, unit, total) -> {
                throw new IllegalStateException("another observer failed");
            });
            another.begin(ProgressStage.READ_CATALOG, ProgressUnit.NONE, -1);
            assertEquals(2, logs.count.get());
        }
    }

    @Test public void allStepObserverFailuresShareOneLogBudgetAcrossStages() {
        AtomicInteger attempts = new AtomicInteger();
        ProgressStep broken = new ProgressStep() {
            private void failObserver() {
                attempts.incrementAndGet();
                throw new IllegalStateException("observer step failed");
            }
            @Override public void advance(long amount) { failObserver(); }
            @Override public void set(long value) { failObserver(); }
            @Override public void complete() { failObserver(); }
        };
        try (LogCounter logs = new LogCounter()) {
            ProgressSink safe = ProgressSink.safe((stage, unit, total) -> broken);
            for (int i = 0; i < 10; i++) {
                ProgressStep step = safe.begin(ProgressStage.HASH_FILES, ProgressUnit.BYTES, 20);
                step.advance(2);
                step.set(4);
                step.complete();
            }
            assertEquals(30, attempts.get());
            assertEquals(1, logs.count.get());
        }
    }

    @Test public void beginAndStepObserverFailuresShareOneLogBudgetInEitherOrder() {
        ProgressStep broken = new ProgressStep() {
            @Override public void advance(long amount) { throw new IllegalStateException("advance failed"); }
            @Override public void set(long value) { throw new IllegalStateException("set failed"); }
            @Override public void complete() { throw new IllegalStateException("complete failed"); }
        };
        for (boolean beginFailsFirst : new boolean[] {true, false}) {
            AtomicInteger begins = new AtomicInteger();
            try (LogCounter logs = new LogCounter()) {
                ProgressSink safe = ProgressSink.safe((stage, unit, total) -> {
                    if (beginFailsFirst == (begins.incrementAndGet() == 1)) {
                        throw new IllegalStateException("begin failed");
                    }
                    return broken;
                });
                for (int i = 0; i < 2; i++) {
                    ProgressStep step = safe.begin(ProgressStage.SCAN_FILES, ProgressUnit.FILES, -1);
                    step.advance(1);
                    step.set(2);
                    step.complete();
                }
                assertEquals(1, logs.count.get());
            }
        }
    }

    @Test public void loggingHandlerRuntimeFailuresCannotEscapeTheObserverGuard() {
        Logger logger = Logger.getLogger(SafeProgressSink.class.getName());
        Handler brokenHandler = new Handler() {
            @Override public void publish(LogRecord record) { throw new IllegalStateException("logging failed"); }
            @Override public void flush() { }
            @Override public void close() { }
        };
        try (LogCounter logs = new LogCounter()) {
            logger.addHandler(brokenHandler);
            try {
                ProgressSink safe = ProgressSink.safe((stage, unit, total) -> {
                    throw new IllegalStateException("observer failed");
                });
                assertSame(ProgressStep.NONE, safe.begin(ProgressStage.PREFLIGHT, ProgressUnit.NONE, -1));
                assertSame(ProgressStep.NONE, safe.begin(ProgressStage.SCAN_FILES, ProgressUnit.FILES, -1));
                assertEquals(1, logs.count.get());
            } finally {
                logger.removeHandler(brokenHandler);
            }
        }
    }

    @Test public void observerVirtualMachineErrorsAlwaysPropagate() {
        OutOfMemoryError fatal = new OutOfMemoryError("synthetic observer error");
        ProgressSink failedBegin = ProgressSink.safe((stage, unit, total) -> { throw fatal; });
        assertSame(fatal, assertThrows(OutOfMemoryError.class,
            () -> failedBegin.begin(ProgressStage.PREFLIGHT, ProgressUnit.NONE, -1)));
        ProgressSink failedStep = ProgressSink.safe((stage, unit, total) -> new ProgressStep() {
            @Override public void advance(long amount) { throw fatal; }
            @Override public void set(long value) { throw fatal; }
            @Override public void complete() { throw fatal; }
        });
        ProgressStep step = failedStep.begin(ProgressStage.HASH_FILES, ProgressUnit.BYTES, 10);
        assertSame(fatal, assertThrows(OutOfMemoryError.class, () -> step.advance(1)));
        assertSame(fatal, assertThrows(OutOfMemoryError.class, () -> step.set(1)));
        assertSame(fatal, assertThrows(OutOfMemoryError.class, step::complete));
    }

    @Test public void percentNearLongMaxValueMatchesExactIntegerDivision() {
        long[] totals = {
            Long.MAX_VALUE,
            Long.MAX_VALUE - 99L,
            ((Long.MAX_VALUE / 100L) - 1L) * 100L + 99L,
            1000000000000000001L
        };
        for (long total : totals) {
            long[] samples = {
                0L, 1L, total / 100L, total / 100L + 1L,
                total / 2L, total / 2L + 1L,
                total - total / 100L, total - 1L, total
            };
            for (long processed : samples) {
                ProgressSnapshot snap = new ProgressSnapshot(1L, ProgressKind.BACKUP,
                    ProgressStage.ARCHIVE_WRITE, ProgressUnit.BYTES, processed, total,
                    ProgressStatus.RUNNING, 0L, 0L, 0L, 1L, false);
                int expected = java.math.BigInteger.valueOf(processed)
                    .multiply(java.math.BigInteger.valueOf(100))
                    .divide(java.math.BigInteger.valueOf(total)).intValue();
                assertEquals("processed=" + processed + " total=" + total,
                    expected, snap.getPercent());
            }
        }
    }

    private static final class LogCounter implements AutoCloseable {
        private final Logger logger = Logger.getLogger(SafeProgressSink.class.getName());
        private final Level previousLevel = logger.getLevel();
        private final AtomicInteger count = new AtomicInteger();
        private final Handler handler = new Handler() {
            @Override public void publish(LogRecord record) { count.incrementAndGet(); }
            @Override public void flush() { }
            @Override public void close() { }
        };

        private LogCounter() {
            logger.setLevel(Level.ALL);
            logger.addHandler(handler);
        }

        @Override public void close() {
            logger.removeHandler(handler);
            logger.setLevel(previousLevel);
        }
    }
}
