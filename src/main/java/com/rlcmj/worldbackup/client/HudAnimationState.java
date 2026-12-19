package com.rlcmj.worldbackup.client;

import com.rlcmj.worldbackup.progress.ProgressSnapshot;
import com.rlcmj.worldbackup.progress.ProgressStage;
import com.rlcmj.worldbackup.progress.ProgressStatus;

/**
 * Lightweight frame-to-frame interpolation for HUD progress bar fill and anti-jitter compact width.
 * Pure Java, isolated from OpenGL/Minecraft so all transitions are unit-testable.
 */
public final class HudAnimationState {
    private static final long MAX_SMOOTH_DT_NANOS = 500_000_000L;
    private static final double SMOOTHING_RATE = 14.0D;
    private static final float SNAP_EPSILON = 0.002f;

    private boolean initialized;
    private long lastOperationId;
    private ProgressStage lastStage;
    private boolean lastTerminal;
    private long lastFrameNanos;
    private float smoothedRatio;
    private int compactWidth;

    public Frame step(ProgressSnapshot snapshot, int targetCompactWidth, long nowNanos) {
        int clampedWidth = Math.max(BackupHudDisplayModel.MIN_COMPACT_WIDTH,
            Math.min(BackupHudDisplayModel.MAX_COMPACT_WIDTH, targetCompactWidth));
        float targetRatio = targetRatio(snapshot);

        if (!initialized
                || snapshot.getOperationId() != lastOperationId
                || snapshot.getStage() != lastStage
                || snapshot.isTerminal() != lastTerminal) {
            initialized = true;
            lastOperationId = snapshot.getOperationId();
            lastStage = snapshot.getStage();
            lastTerminal = snapshot.isTerminal();
            lastFrameNanos = nowNanos;
            smoothedRatio = targetRatio;
            compactWidth = clampedWidth;
            return new Frame(smoothedRatio, compactWidth);
        }

        // Hold compact box width monotonically within the same active stage to prevent digit twitch.
        compactWidth = Math.max(compactWidth, clampedWidth);

        long dtNanos = nowNanos - lastFrameNanos;
        lastFrameNanos = nowNanos;
        if (targetRatio < 0.0f || smoothedRatio < 0.0f || dtNanos <= 0L || dtNanos > MAX_SMOOTH_DT_NANOS) {
            smoothedRatio = targetRatio;
        } else {
            double dtSeconds = dtNanos / 1_000_000_000.0D;
            float alpha = (float) (1.0D - Math.exp(-dtSeconds * SMOOTHING_RATE));
            smoothedRatio = smoothedRatio + (targetRatio - smoothedRatio) * alpha;
            if (Math.abs(targetRatio - smoothedRatio) < SNAP_EPSILON) {
                smoothedRatio = targetRatio;
            }
        }
        return new Frame(smoothedRatio, compactWidth);
    }

    public void reset() {
        initialized = false;
    }

    private static float targetRatio(ProgressSnapshot snapshot) {
        ProgressStatus status = snapshot.getStatus();
        if (status == ProgressStatus.SUCCEEDED || status == ProgressStatus.SKIPPED) {
            return 1.0f;
        }
        if (snapshot.isTerminal()) {
            return 0.0f;
        }
        int percent = snapshot.getPercent();
        if (percent < 0) {
            return -1.0f;
        }
        return Math.max(0.0f, Math.min(1.0f, percent / 100.0f));
    }

    public static final class Frame {
        private final float smoothedRatio;
        private final int compactWidth;

        private Frame(float smoothedRatio, int compactWidth) {
            this.smoothedRatio = smoothedRatio;
            this.compactWidth = compactWidth;
        }

        /** Returns {@code -1.0f} when the bar is in rolling indeterminate mode. */
        public float getSmoothedRatio() {
            return smoothedRatio;
        }

        public int getCompactWidth() {
            return compactWidth;
        }
    }
}
