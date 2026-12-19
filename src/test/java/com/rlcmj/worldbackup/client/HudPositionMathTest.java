package com.rlcmj.worldbackup.client;

import com.rlcmj.worldbackup.config.BackupProgressPosition;
import com.rlcmj.worldbackup.config.BackupProgressStyle;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class HudPositionMathTest {
    @Test
    public void resolvesNearestQuadrantAndExactZeroOffsetAtAllFourDefaultMargins() {
        for (int[] size : new int[][] { {136, 22}, {232, 50}, {68, 6} }) {
            int w = size[0], h = size[1];
            HudPositionMath.Placement tl = HudPositionMath.resolve(640, 480, 8, 8, w, h, true);
            assertEquals(BackupProgressPosition.TOP_LEFT, tl.getPosition());
            assertEquals(0, tl.getOffsetX());
            assertEquals(0, tl.getOffsetY());

            HudPositionMath.Placement tr = HudPositionMath.resolve(640, 480, 640 - 8 - w, 8, w, h, true);
            assertEquals(BackupProgressPosition.TOP_RIGHT, tr.getPosition());
            assertEquals(0, tr.getOffsetX());
            assertEquals(0, tr.getOffsetY());

            HudPositionMath.Placement bl = HudPositionMath.resolve(640, 480, 8, 480 - 8 - h, w, h, true);
            assertEquals(BackupProgressPosition.BOTTOM_LEFT, bl.getPosition());
            assertEquals(0, bl.getOffsetX());
            assertEquals(0, bl.getOffsetY());

            HudPositionMath.Placement br = HudPositionMath.resolve(640, 480, 640 - 8 - w, 480 - 8 - h, w, h, true);
            assertEquals(BackupProgressPosition.BOTTOM_RIGHT, br.getPosition());
            assertEquals(0, br.getOffsetX());
            assertEquals(0, br.getOffsetY());
        }
    }

    @Test
    public void roundTripsWithAdaptiveLayoutAcrossRightAndBottomAnchors() {
        int panelW = 144, panelH = 22;
        int[][] samples = {
            {0, 0}, {19, 31}, {240, 120}, {460, 18}, {380, 410}, {600, 470}, {-50, 999}
        };
        for (int[] xy : samples) {
            HudPositionMath.Placement placed = HudPositionMath.resolve(
                640, 480, xy[0], xy[1], panelW, panelH, false);
            BackupHudDisplayModel.Layout adaptive = BackupHudDisplayModel.adaptiveLayout(
                640, 480, 9, BackupProgressStyle.COMPACT,
                placed.getPosition(), placed.getOffsetX(), placed.getOffsetY(), panelW, false);
            assertEquals(placed.getLeft(), adaptive.getLeft());
            assertEquals(placed.getTop(), adaptive.getTop());
        }
    }

    @Test
    public void magneticSnapPullsWithinSixPixelsAndBypassesWhenDisabled() {
        // Default TOP_LEFT is (8, 8); dragging to (13, 2) gives raw offset (+5, -6).
        HudPositionMath.Placement snapped = HudPositionMath.resolve(640, 480, 13, 2, 136, 22, true);
        assertEquals(BackupProgressPosition.TOP_LEFT, snapped.getPosition());
        assertEquals(0, snapped.getOffsetX());
        assertEquals(0, snapped.getOffsetY());
        assertEquals(8, snapped.getLeft());
        assertEquals(8, snapped.getTop());

        HudPositionMath.Placement free = HudPositionMath.resolve(640, 480, 13, 2, 136, 22, false);
        assertEquals(5, free.getOffsetX());
        assertEquals(-6, free.getOffsetY());
        assertEquals(13, free.getLeft());
        assertEquals(2, free.getTop());

        // 7px away does not snap even when magneticSnap is true.
        HudPositionMath.Placement outsideSnap = HudPositionMath.resolve(640, 480, 15, 15, 136, 22, true);
        assertEquals(7, outsideSnap.getOffsetX());
        assertEquals(7, outsideSnap.getOffsetY());
    }

    @Test
    public void nudgeMovesByExactDeltaBypassesMagnetAndClampsAtViewportEdges() {
        HudPositionMath.Placement onePx = HudPositionMath.nudge(
            640, 480, BackupProgressPosition.TOP_LEFT, 0, 0, 136, 22, 1, 0);
        assertEquals(1, onePx.getOffsetX());
        assertEquals(0, onePx.getOffsetY());
        assertEquals(9, onePx.getLeft());

        HudPositionMath.Placement clamped = HudPositionMath.nudge(
            640, 480, BackupProgressPosition.BOTTOM_RIGHT, 0, 0, 136, 22, 500, 500);
        assertEquals(640 - 136, clamped.getLeft());
        assertEquals(480 - 22, clamped.getTop());
    }

    @Test
    public void toolbarFlipsToTopWhenDraggedHudOverlapsBottomControlZone() {
        assertFalse(HudPositionMath.shouldFlipToolbarToTop(480, 390, 52, 8, 22));
        assertTrue(HudPositionMath.shouldFlipToolbarToTop(480, 390, 52, 385, 22));
    }
}
