package com.rlcmj.worldbackup.qa;

import java.lang.reflect.Field;

/** Dependency-free checks for the QA-only frame interval sampler. */
public final class FrameIntervalHistogramSelfTest {
    private static final long MS = 1_000_000L;
    private static int checks;

    public static void main(String[] args) throws Exception {
        emptyAndFirstFrame();
        zeroAndNegativeTimestamps();
        invalidDeltasRebase();
        signedClockWrap();
        millisecondBounds();
        overflowBucket();
        nearestRankAndExactMean();
        longStallIsRetained();
        resetRetainsPreviousFrame();
        fixedCapacity();
        sumOverflowMakesMeanUnavailable();
        System.out.println("SELF_TEST_SUCCESS checks=" + checks);
    }

    private static void emptyAndFirstFrame() {
        FrameIntervalHistogram h = new FrameIntervalHistogram();
        equal(0L, h.count(), "empty count");
        unavailable(h.meanNs(), "empty mean");
        equal(-1L, h.percentileUpperBoundNs(95), "empty p95");
        contains(h.summary(123L), "mean_ns=unavailable", "empty summary mean");
        contains(h.summary(123L), "p99_upper_ns=unavailable", "empty summary percentile");
        check(!h.recordFrame(123L), "first frame does not emit a window");
        equal(0L, h.count(), "first frame has no interval");
        equal(123L, h.windowStartNs(), "first frame starts the window");
        equal(123L, h.windowEndNs(), "first frame ends the window");
    }

    private static void zeroAndNegativeTimestamps() {
        FrameIntervalHistogram zero = new FrameIntervalHistogram();
        zero.recordFrame(0L);
        zero.recordFrame(1L);
        equal(1L, zero.count(), "zero timestamp is a real first frame");
        equal(1L, zero.maxNs(), "one nanosecond interval after zero");
        FrameIntervalHistogram negative = new FrameIntervalHistogram();
        negative.recordFrame(-10L);
        negative.recordFrame(-9L);
        equal(1L, negative.count(), "negative timestamps are valid");
        equal(-10L, negative.windowStartNs(), "negative window start retained");
    }

    private static void invalidDeltasRebase() {
        FrameIntervalHistogram h = new FrameIntervalHistogram();
        h.recordFrame(100L);
        h.recordFrame(100L);
        h.recordFrame(90L);
        equal(0L, h.count(), "nonpositive deltas do not enter histogram");
        equal(2L, h.invalidDeltaCount(), "zero and negative deltas counted");
        equal(0L, h.maxNs(), "invalid deltas do not alter maximum");
        h.recordFrame(95L);
        equal(1L, h.count(), "valid interval after invalid delta");
        equal(5L, h.maxNs(), "invalid delta rebases previous frame");
        equal(MS, h.percentileUpperBoundNs(99), "invalid deltas did not enter buckets");
    }

    private static void signedClockWrap() {
        FrameIntervalHistogram h = new FrameIntervalHistogram();
        h.recordFrame(Long.MAX_VALUE - 4L);
        h.recordFrame(Long.MIN_VALUE + 5L);
        equal(1L, h.count(), "positive subtraction across signed wrap accepted");
        equal(10L, h.maxNs(), "signed-wrap interval is ten nanoseconds");
        equal(0L, h.invalidDeltaCount(), "signed wrap is not invalid");
    }

    private static void millisecondBounds() {
        for (long delta : new long[] {1L, 999_999L, MS}) {
            FrameIntervalHistogram h = interval(delta);
            equal(MS, h.percentileUpperBoundNs(95), "submillisecond and exact millisecond upper bound");
            equal(delta, h.maxNs(), "maximum retains exact duration");
        }
        equal(2L * MS, interval(MS + 1L).percentileUpperBoundNs(99), "next bucket starts above one millisecond");
    }

    private static void overflowBucket() {
        long finiteLimit = 16_384L * MS;
        FrameIntervalHistogram finite = interval(finiteLimit);
        equal(finiteLimit, finite.percentileUpperBoundNs(99), "last finite bucket upper bound");
        equal(0L, finite.overflowBucketCount(), "finite boundary is not overflow");
        FrameIntervalHistogram overflow = interval(finiteLimit + 1L);
        equal(1L, overflow.overflowBucketCount(), "one nanosecond above boundary overflows");
        equal(finiteLimit + 1L, overflow.percentileUpperBoundNs(95), "overflow percentile uses observed maximum");
        FrameIntervalHistogram huge = interval(Long.MAX_VALUE);
        equal(1L, huge.overflowBucketCount(), "huge delta clamps before integer cast");
        equal(Long.MAX_VALUE, huge.percentileUpperBoundNs(99), "huge interval is never capped");
    }

    private static void nearestRankAndExactMean() {
        FrameIntervalHistogram h = new FrameIntervalHistogram();
        long now = 0L;
        h.recordFrame(now);
        for (int i = 0; i < 100; i++) {
            now += (i < 95 ? 1L : 20L) * MS;
            h.recordFrame(now);
        }
        equal(100L, h.count(), "all intervals sampled");
        equal(MS, h.percentileUpperBoundNs(95), "nearest-rank p95");
        equal(20L * MS, h.percentileUpperBoundNs(99), "nearest-rank p99");
        check(h.meanNs() == 1_950_000.0, "mean uses exact duration sum");
        equal(20L * MS, h.maxNs(), "exact maximum");
        String summary = h.summary(456L);
        contains(summary, "epoch_ms=456", "summary epoch");
        contains(summary, "window_start_ns=0", "summary monotonic start");
        contains(summary, "window_end_ns=195000000", "summary monotonic end");
        contains(summary, "count=100", "summary sample count");
        contains(summary, "mean_ns=1950000.0", "summary mean");
        contains(summary, "max_ns=20000000", "summary maximum");
        contains(summary, "p95_upper_ns=1000000", "summary p95 upper bound");
        contains(summary, "p99_upper_ns=20000000", "summary p99 upper bound");
        contains(summary, "invalid_delta_count=0", "summary invalid delta count");
        contains(summary, "overflow_bucket_count=0", "summary overflow bucket count");
    }

    private static void longStallIsRetained() {
        FrameIntervalHistogram h = new FrameIntervalHistogram();
        h.recordFrame(0L);
        check(!h.recordFrame(9_999_999_999L), "window is not due before ten seconds");
        check(h.recordFrame(10_000_000_000L), "window is due at ten seconds");
        FrameIntervalHistogram stalled = new FrameIntervalHistogram();
        stalled.recordFrame(0L);
        check(stalled.recordFrame(21_000_000_001L), "long stall emits on resumed frame");
        equal(1L, stalled.count(), "long stall retained as one interval");
        equal(21_000_000_001L, stalled.maxNs(), "long stall is not capped");
        equal(21_000_000_001L, stalled.percentileUpperBoundNs(99), "long stall overflow percentile remains bounded");
        FrameIntervalHistogram wrappedWindow = new FrameIntervalHistogram();
        wrappedWindow.recordFrame(Long.MAX_VALUE - 5L);
        check(wrappedWindow.recordFrame(Long.MIN_VALUE + 10_000_000_000L), "window duration handles signed wrap");
    }

    private static void resetRetainsPreviousFrame() {
        FrameIntervalHistogram h = new FrameIntervalHistogram();
        h.recordFrame(0L);
        h.recordFrame(10_000_000_000L);
        h.resetWindow();
        equal(0L, h.count(), "reset clears sample count");
        equal(0L, h.maxNs(), "reset clears maximum");
        equal(0L, h.invalidDeltaCount(), "reset clears invalid deltas");
        equal(0L, h.overflowBucketCount(), "reset clears overflow bucket");
        unavailable(h.meanNs(), "reset clears mean");
        equal(-1L, h.percentileUpperBoundNs(95), "reset clears histogram");
        equal(10_000_000_000L, h.windowStartNs(), "next window starts at last sampled frame");
        h.recordFrame(10_000_000_007L);
        equal(1L, h.count(), "boundary interval is not lost");
        equal(7L, h.maxNs(), "next interval includes time after prior sample, including logging");
    }

    private static void fixedCapacity() throws Exception {
        FrameIntervalHistogram h = new FrameIntervalHistogram();
        Field field = FrameIntervalHistogram.class.getDeclaredField("buckets");
        field.setAccessible(true);
        long[] initial = (long[]) field.get(h);
        equal(16_385L, initial.length, "fixed histogram capacity");
        h.recordFrame(0L);
        for (int i = 1; i <= 200_000; i++) {
            h.recordFrame(i * MS);
        }
        equal(200_000L, h.count(), "many frames are counted");
        check(initial == field.get(h), "many frames never replace bucket storage");
        h.resetWindow();
        check(initial == field.get(h), "reset reuses fixed storage");
    }

    private static void sumOverflowMakesMeanUnavailable() {
        FrameIntervalHistogram h = new FrameIntervalHistogram();
        h.recordFrame(0L);
        h.recordFrame(Long.MAX_VALUE - 1L);
        h.recordFrame(Long.MAX_VALUE);
        check(!Double.isNaN(h.meanNs()), "exact Long.MAX_VALUE sum remains available");
        h.recordFrame(Long.MIN_VALUE);
        equal(3L, h.count(), "sum overflow does not drop frames");
        unavailable(h.meanNs(), "overflowing duration sum makes mean unavailable");
        contains(h.summary(0L), "mean_ns=unavailable", "overflow summary mean is explicit");
        equal(Long.MAX_VALUE - 1L, h.maxNs(), "sum overflow preserves maximum");
        h.resetWindow();
        h.recordFrame(Long.MIN_VALUE + 2L);
        check(h.meanNs() == 2.0, "reset clears sum-overflow state");
    }

    private static FrameIntervalHistogram interval(long delta) {
        FrameIntervalHistogram h = new FrameIntervalHistogram();
        h.recordFrame(0L);
        h.recordFrame(delta);
        return h;
    }

    private static void equal(long expected, long actual, String message) {
        check(expected == actual, message + ": expected=" + expected + ", actual=" + actual);
    }

    private static void unavailable(double actual, String message) {
        check(Double.isNaN(actual), message);
    }

    private static void contains(String actual, String expected, String message) {
        check(actual.contains(expected), message + ": missing " + expected + " in " + actual);
    }

    private static void check(boolean condition, String message) {
        checks++;
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
