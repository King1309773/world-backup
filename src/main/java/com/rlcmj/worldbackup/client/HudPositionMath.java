package com.rlcmj.worldbackup.client;

import com.rlcmj.worldbackup.config.BackupProgressPosition;
import com.rlcmj.worldbackup.config.ConfigSnapshot;

/**
 * Pure coordinate math translating dragged HUD rectangles into the nearest screen-corner anchor
 * plus clamped pixel offsets, with optional magnetic snapping to the default 8px corner margin.
 */
public final class HudPositionMath {
    public static final int SNAP_RADIUS = 6;
    private static final int TOOLBAR_CLEARANCE = 12;

    private HudPositionMath() { }

    public static Placement resolve(int viewportWidth, int viewportHeight,
                                    int dragLeft, int dragTop,
                                    int panelWidth, int panelHeight,
                                    boolean magneticSnap) {
        int screenW = Math.max(0, viewportWidth);
        int screenH = Math.max(0, viewportHeight);
        ProgressDisplayModel.Bounds probe = ProgressDisplayModel.layout(
            screenW, screenH, panelWidth, panelHeight, BackupProgressPosition.TOP_LEFT);
        int w = probe.getWidth();
        int h = probe.getHeight();
        int maxLeft = Math.max(0, screenW - w);
        int maxTop = Math.max(0, screenH - h);
        int clampedLeft = clampToRange(dragLeft, maxLeft);
        int clampedTop = clampToRange(dragTop, maxTop);

        boolean right = (clampedLeft * 2L + w) > screenW;
        boolean bottom = (clampedTop * 2L + h) > screenH;
        BackupProgressPosition corner = bottom
            ? (right ? BackupProgressPosition.BOTTOM_RIGHT : BackupProgressPosition.BOTTOM_LEFT)
            : (right ? BackupProgressPosition.TOP_RIGHT : BackupProgressPosition.TOP_LEFT);

        ProgressDisplayModel.Bounds anchored = ProgressDisplayModel.layout(
            screenW, screenH, panelWidth, panelHeight, corner);
        int offsetX = ConfigSnapshot.clampDisplayOffset(clampedLeft - anchored.getLeft());
        int offsetY = ConfigSnapshot.clampDisplayOffset(clampedTop - anchored.getTop());
        if (magneticSnap) {
            if (Math.abs(offsetX) <= SNAP_RADIUS) offsetX = 0;
            if (Math.abs(offsetY) <= SNAP_RADIUS) offsetY = 0;
        }
        int finalLeft = shifted(anchored.getLeft(), offsetX, maxLeft);
        int finalTop = shifted(anchored.getTop(), offsetY, maxTop);
        return new Placement(corner, offsetX, offsetY, finalLeft, finalTop);
    }

    public static Placement nudge(int viewportWidth, int viewportHeight,
                                  BackupProgressPosition currentPos,
                                  int offsetX, int offsetY,
                                  int panelWidth, int panelHeight,
                                  int dx, int dy) {
        int screenW = Math.max(0, viewportWidth);
        int screenH = Math.max(0, viewportHeight);
        ProgressDisplayModel.Bounds anchored = ProgressDisplayModel.layout(
            screenW, screenH, panelWidth, panelHeight, currentPos);
        int maxLeft = Math.max(0, screenW - anchored.getWidth());
        int maxTop = Math.max(0, screenH - anchored.getHeight());
        int curLeft = shifted(anchored.getLeft(), offsetX, maxLeft);
        int curTop = shifted(anchored.getTop(), offsetY, maxTop);
        int targetLeft = (int) Math.max(0L, Math.min((long) maxLeft, (long) curLeft + dx));
        int targetTop = (int) Math.max(0L, Math.min((long) maxTop, (long) curTop + dy));
        return resolve(screenW, screenH, targetLeft, targetTop, panelWidth, panelHeight, false);
    }

    public static boolean shouldFlipToolbarToTop(int viewportHeight,
                                                 int toolbarTop, int toolbarHeight,
                                                 int hudTop, int hudHeight) {
        if (viewportHeight < toolbarHeight * 2) return false;
        int zoneTop = toolbarTop - TOOLBAR_CLEARANCE;
        int zoneBottom = toolbarTop + toolbarHeight + TOOLBAR_CLEARANCE;
        return hudTop + hudHeight > zoneTop && hudTop < zoneBottom;
    }

    private static int clampToRange(int value, int maximum) {
        return (int) Math.max(0L, Math.min((long) maximum, (long) value));
    }

    private static int shifted(int anchored, int offset, int maximum) {
        long shifted = (long) anchored + ConfigSnapshot.clampDisplayOffset(offset);
        return (int) Math.max(0L, Math.min((long) maximum, shifted));
    }

    public static final class Placement {
        private final BackupProgressPosition position;
        private final int offsetX;
        private final int offsetY;
        private final int left;
        private final int top;

        private Placement(BackupProgressPosition position, int offsetX, int offsetY,
                          int left, int top) {
            this.position = position;
            this.offsetX = offsetX;
            this.offsetY = offsetY;
            this.left = left;
            this.top = top;
        }

        public BackupProgressPosition getPosition() { return position; }
        public int getOffsetX() { return offsetX; }
        public int getOffsetY() { return offsetY; }
        public int getLeft() { return left; }
        public int getTop() { return top; }
    }
}
