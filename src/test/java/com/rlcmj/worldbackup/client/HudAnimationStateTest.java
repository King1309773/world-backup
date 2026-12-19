package com.rlcmj.worldbackup.client;

import com.rlcmj.worldbackup.progress.OperationProgress;
import com.rlcmj.worldbackup.progress.ProgressKind;
import com.rlcmj.worldbackup.progress.ProgressStage;
import com.rlcmj.worldbackup.progress.ProgressStep;
import com.rlcmj.worldbackup.progress.ProgressUnit;
import org.junit.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class HudAnimationStateTest {
    @Test
    public void smoothlyInterpolatesForwardWithinSameStageAndSnapsOnStageOrOperationChange() {
        AtomicLong clock = new AtomicLong(1_000_000_000L);
        OperationProgress op = new OperationProgress(ProgressKind.BACKUP, clock::get);
        ProgressStep stageFiles = op.begin(ProgressStage.STAGE_FILES, ProgressUnit.FILES, 100);
        HudAnimationState anim = new HudAnimationState();

        HudAnimationState.Frame f0 = anim.step(op.snapshot(), 136, clock.get());
        assertEquals(0.0f, f0.getSmoothedRatio(), 0.001f);
        assertEquals(136, f0.getCompactWidth());

        clock.addAndGet(200_000_000L);
        stageFiles.set(80);
        // 16 ms frame step: moves smoothly toward 0.80 without jumping all the way immediately.
        HudAnimationState.Frame f1 = anim.step(op.snapshot(), 136, clock.get() - 184_000_000L);
        assertTrue("Expected partial step toward 0.80, got " + f1.getSmoothedRatio(),
            f1.getSmoothedRatio() > 0.10f && f1.getSmoothedRatio() < 0.70f);

        // Finish stage at 100% and advance 1 second (> 500ms snap threshold) -> reaches 1.0
        stageFiles.complete();
        clock.addAndGet(1_000_000_000L);
        HudAnimationState.Frame fDone = anim.step(op.snapshot(), 144, clock.get());
        assertEquals(1.0f, fDone.getSmoothedRatio(), 0.001f);
        assertEquals(144, fDone.getCompactWidth());

        // Transition to next stage at 0% with shorter text: MUST snap ratio to 0.0 (no backward slide!)
        // and allow compactWidth to reset to the new stage's target width.
        op.begin(ProgressStage.HASH_FILES, ProgressUnit.BYTES, 100);
        clock.addAndGet(16_000_000L);
        HudAnimationState.Frame nextStage = anim.step(op.snapshot(), 112, clock.get());
        assertEquals(0.0f, nextStage.getSmoothedRatio(), 0.001f);
        assertEquals(112, nextStage.getCompactWidth());
    }

    @Test
    public void holdsCompactWidthMonotonicallyWithinStageToEliminateDigitJitter() {
        AtomicLong clock = new AtomicLong(0L);
        OperationProgress op = new OperationProgress(ProgressKind.BACKUP, clock::get);
        op.begin(ProgressStage.ARCHIVE_WRITE, ProgressUnit.BYTES, 100);
        HudAnimationState anim = new HudAnimationState();

        assertEquals(128, anim.step(op.snapshot(), 128, 10_000_000L).getCompactWidth());
        // Narrower glyph on next tenths-of-second tick must NOT shrink the box mid-stage.
        assertEquals(128, anim.step(op.snapshot(), 120, 26_000_000L).getCompactWidth());
        // Wider text (e.g. 9.9s -> 10.0s) expands smoothly and holds.
        assertEquals(136, anim.step(op.snapshot(), 136, 42_000_000L).getCompactWidth());
        assertEquals(136, anim.step(op.snapshot(), 128, 58_000_000L).getCompactWidth());

        // Terminal transition allows shrinking cleanly to short terminal outcome caption.
        clock.set(100_000_000L);
        op.skip();
        assertEquals(104, anim.step(op.snapshot(), 104, 116_000_000L).getCompactWidth());
        assertEquals(1.0f, anim.step(op.snapshot(), 104, 132_000_000L).getSmoothedRatio(), 0.001f);
    }

    @Test
    public void handlesNegativeAndHugeFrameDeltasWithoutNaNOrOvershoot() {
        AtomicLong clock = new AtomicLong(500_000_000L);
        OperationProgress op = new OperationProgress(ProgressKind.BACKUP, clock::get);
        ProgressStep step = op.begin(ProgressStage.ARCHIVE_WRITE, ProgressUnit.BYTES, 100);
        HudAnimationState anim = new HudAnimationState();
        anim.step(op.snapshot(), 120, 500_000_000L);

        clock.addAndGet(200_000_000L);
        step.set(50);
        // Backwards frame timestamp snaps safely to 0.50 without NaN.
        HudAnimationState.Frame backwards = anim.step(op.snapshot(), 120, 400_000_000L);
        assertEquals(0.50f, backwards.getSmoothedRatio(), 0.001f);
    }
}
