package com.rlcmj.worldbackup.core;

import org.junit.Test;

import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class AfkActivityTrackerTest {
    private static final long FIVE_MIN = TimeUnit.MINUTES.toNanos(5L);

    @Test
    public void disabledWhenThresholdZeroOrUnloaded() {
        AfkActivityTracker tracker = new AfkActivityTracker();
        Object server = new Object();
        assertFalse(tracker.update(server, true, false, 0, 64, 0, 0f, 0f, false, 0L, 0L));
        assertFalse(tracker.update(server, true, false, 0, 64, 0, 0f, 0f, false, 0L, FIVE_MIN * 2));
        assertFalse(tracker.isAfk(server));
        assertFalse(tracker.update(null, false, false, 0, 64, 0, 0f, 0f, false, FIVE_MIN, FIVE_MIN * 3));
    }

    @Test
    public void entersAfkAfterThresholdAndExitsImmediatelyOnMovementRotationOrInteraction() {
        AfkActivityTracker tracker = new AfkActivityTracker();
        Object server = new Object();

        assertFalse(tracker.update(server, true, false, 10.0, 64.0, -5.0, 45f, 10f, false, FIVE_MIN, 0L));
        assertFalse(tracker.update(server, true, false, 10.0, 64.0, -5.0, 45f, 10f, false, FIVE_MIN, FIVE_MIN - 1L));
        assertTrue(tracker.update(server, true, false, 10.0, 64.0, -5.0, 45f, 10f, false, FIVE_MIN, FIVE_MIN));
        assertTrue(tracker.isAfk(server));

        // Position movement clears AFK
        assertFalse(tracker.update(server, true, false, 10.5, 64.0, -5.0, 45f, 10f, false, FIVE_MIN, FIVE_MIN + 100L));
        assertFalse(tracker.isAfk(server));

        // Reach AFK again, then rotate camera
        assertTrue(tracker.update(server, true, false, 10.5, 64.0, -5.0, 45f, 10f, false, FIVE_MIN, 2 * FIVE_MIN + 100L));
        assertFalse(tracker.update(server, true, false, 10.5, 64.0, -5.0, 50f, 10f, false, FIVE_MIN, 2 * FIVE_MIN + 200L));

        // Reach AFK again, then interact (swing/click)
        assertTrue(tracker.update(server, true, false, 10.5, 64.0, -5.0, 50f, 10f, false, FIVE_MIN, 3 * FIVE_MIN + 200L));
        assertFalse(tracker.update(server, true, false, 10.5, 64.0, -5.0, 50f, 10f, true, FIVE_MIN, 3 * FIVE_MIN + 300L));
    }

    @Test
    public void escPauseFreezesIdleClockAndServerSwitchResetsState() {
        AfkActivityTracker tracker = new AfkActivityTracker();
        Object server1 = new Object();
        Object server2 = new Object();

        // Advance 3 minutes unpaused
        long threeMin = TimeUnit.MINUTES.toNanos(3L);
        assertFalse(tracker.update(server1, true, false, 0, 64, 0, 0f, 0f, false, FIVE_MIN, 0L));
        assertFalse(tracker.update(server1, true, false, 0, 64, 0, 0f, 0f, false, FIVE_MIN, threeMin));

        // Pause in Esc for 10 minutes -> must NOT advance idle clock!
        long thirteenMin = TimeUnit.MINUTES.toNanos(13L);
        assertFalse(tracker.update(server1, true, true, 0, 64, 0, 0f, 0f, false, FIVE_MIN, thirteenMin));
        assertFalse(tracker.isAfk(server1));

        // Unpause: still needs 2 more unpaused minutes to hit 5 min
        long fourteenMin = TimeUnit.MINUTES.toNanos(14L);
        assertFalse(tracker.update(server1, true, false, 0, 64, 0, 0f, 0f, false, FIVE_MIN, fourteenMin));
        long fifteenMin = TimeUnit.MINUTES.toNanos(15L);
        assertTrue(tracker.update(server1, true, false, 0, 64, 0, 0f, 0f, false, FIVE_MIN, fifteenMin));

        // Switching server resets AFK immediately
        assertFalse(tracker.update(server2, true, false, 0, 64, 0, 0f, 0f, false, FIVE_MIN, fifteenMin + 10L));
        assertFalse(tracker.isAfk(server2));
    }
}
