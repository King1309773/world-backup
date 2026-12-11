package com.rlcmj.worldbackup.qa;

import java.util.Arrays;

/** QA-only sampler. All durations come from consecutive render-END timestamps. */
final class FrameIntervalHistogram {
    private static final long WINDOW_NS = 10_000_000_000L;
    private static final long BUCKET_NS = 1_000_000L;
    private static final int OVERFLOW_BUCKET = 16_384;
    private final long[] buckets = new long[OVERFLOW_BUCKET + 1];
    private boolean seen;
    private long previousNs;
    private long windowStartNs;
    private long count;
    private long durationSumNs;
    private boolean durationSumOverflow;
    private long maxNs;
    private long invalidDeltaCount;

    /** No per-frame allocation, formatting, logging, or growing storage. */
    boolean recordFrame(long now) {
        if (!seen) {
            seen = true;
            previousNs = now;
            windowStartNs = now;
            return false;
        }
        // Signed subtraction also handles a normal System.nanoTime wrap.
        long delta = now - previousNs;
        previousNs = now;
        if (delta <= 0L) {
            invalidDeltaCount++;
        } else {
            int bucket = (int) Math.min(16_384L, (delta - 1L) / BUCKET_NS);
            buckets[bucket]++;
            count++;
            if (delta > maxNs) {
                maxNs = delta;
            }
            if (!durationSumOverflow) {
                if (durationSumNs > Long.MAX_VALUE - delta) {
                    durationSumOverflow = true;
                } else {
                    durationSumNs += delta;
                }
            }
        }
        // A resumed frame retains a long stall before asking for a summary.
        return now - windowStartNs >= WINDOW_NS;
    }

    long count() { return count; }
    long maxNs() { return maxNs; }
    long invalidDeltaCount() { return invalidDeltaCount; }
    long overflowBucketCount() { return buckets[OVERFLOW_BUCKET]; }
    long windowStartNs() { return windowStartNs; }
    long windowEndNs() { return previousNs; }

    double meanNs() {
        return count == 0L || durationSumOverflow ? Double.NaN : durationSumNs / (double) count;
    }

    /** Nearest-rank upper bound; -1 explicitly represents an empty sample. */
    long percentileUpperBoundNs(int percentile) {
        if (percentile < 1 || percentile > 100) {
            throw new IllegalArgumentException("Percentile must be between 1 and 100");
        }
        if (count == 0L) {
            return -1L;
        }
        // Compute ceil(count * percentile / 100) without multiplying count.
        long rank = (count / 100L) * percentile + ((count % 100L) * percentile + 99L) / 100L;
        long cumulative = 0L;
        for (int bucket = 0; bucket < buckets.length; bucket++) {
            cumulative += buckets[bucket];
            if (cumulative >= rank) {
                return bucket == OVERFLOW_BUCKET ? maxNs : (bucket + 1L) * BUCKET_NS;
            }
        }
        throw new IllegalStateException("Histogram sample count is inconsistent");
    }

    /** Keep the previous timestamp so summary/logging time enters the next interval. */
    void resetWindow() {
        Arrays.fill(buckets, 0L);
        windowStartNs = previousNs;
        count = 0L;
        durationSumNs = 0L;
        durationSumOverflow = false;
        maxNs = 0L;
        invalidDeltaCount = 0L;
    }

    /** Called only when emitting a summary, never for an ordinary frame. */
    String summary(long epochMs) {
        double mean = meanNs();
        return "WORLD_BACKUP_QA_FRAME_INTERVAL"
                + " window_start_ns=" + windowStartNs
                + " window_end_ns=" + previousNs
                + " epoch_ms=" + epochMs
                + " count=" + count
                + " mean_ns=" + (Double.isNaN(mean) ? "unavailable" : Double.toString(mean))
                + " max_ns=" + (count == 0L ? "unavailable" : Long.toString(maxNs))
                + " p95_upper_ns=" + availableBound(percentileUpperBoundNs(95))
                + " p99_upper_ns=" + availableBound(percentileUpperBoundNs(99))
                + " invalid_delta_count=" + invalidDeltaCount
                + " overflow_bucket_count=" + overflowBucketCount();
    }

    private static String availableBound(long bound) {
        return bound < 0L ? "unavailable" : Long.toString(bound);
    }
}
