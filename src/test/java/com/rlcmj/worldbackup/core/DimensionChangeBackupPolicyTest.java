package com.rlcmj.worldbackup.core;

import org.junit.Test;

import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class DimensionChangeBackupPolicyTest {
    private static final long TEN_MIN = TimeUnit.MINUTES.toNanos(10L);

    @Test
    public void neverFiresOnInitialWorldJoinEvenInNetherOrEnd() {
        DimensionChangeBackupPolicy policy = new DimensionChangeBackupPolicy();
        Object server = new Object();
        assertFalse(policy.pollShouldBackup(server, true, -1, TEN_MIN, 0L, false));
        assertFalse(policy.pollShouldBackup(server, true, -1, TEN_MIN, 1000L, false));
    }

    @Test
    public void firesOnDimensionTransitionAndEnforcesCooldown() {
        DimensionChangeBackupPolicy policy = new DimensionChangeBackupPolicy();
        Object server = new Object();

        // Join in Overworld (0)
        assertFalse(policy.pollShouldBackup(server, true, 0, TEN_MIN, 0L, false));

        // Enter Nether (-1) -> triggers!
        assertTrue(policy.pollShouldBackup(server, true, -1, TEN_MIN, 5_000L, false));

        // Rapid bounce back to Overworld (0) inside 10m cooldown -> suppressed!
        assertFalse(policy.pollShouldBackup(server, true, 0, TEN_MIN, 60_000L, false));

        // Enter End (1) after cooldown expires -> triggers!
        assertTrue(policy.pollShouldBackup(server, true, 1, TEN_MIN, 5_000L + TEN_MIN, false));
    }

    @Test
    public void busySkipsWithoutConsumingCooldownAndServerSwitchOrDisableResets() {
        DimensionChangeBackupPolicy policy = new DimensionChangeBackupPolicy();
        Object server1 = new Object();
        Object server2 = new Object();

        assertFalse(policy.pollShouldBackup(server1, true, 0, TEN_MIN, 0L, false));
        // Transition while coordinator is busy -> does not fire and does NOT consume cooldown
        assertFalse(policy.pollShouldBackup(server1, true, -1, TEN_MIN, 10_000L, true));
        // Next transition when not busy -> fires immediately
        assertTrue(policy.pollShouldBackup(server1, true, 0, TEN_MIN, 20_000L, false));

        // Switch server -> re-anchors without firing on initial dimension
        assertFalse(policy.pollShouldBackup(server2, true, 1, TEN_MIN, 25_000L, false));

        // Disable resets state; re-enable re-anchors without firing immediately
        assertFalse(policy.pollShouldBackup(server2, false, 1, TEN_MIN, 30_000L, false));
        assertFalse(policy.pollShouldBackup(server2, true, 0, TEN_MIN, 35_000L, false));
        assertTrue(policy.pollShouldBackup(server2, true, -1, TEN_MIN, 40_000L, false));

        // If coordinator rejects the request on a same-tick race, rollbackLastTrigger restores cooldown!
        policy.rollbackLastTrigger();
        assertTrue("Next transition should still fire immediately after rolled-back trigger",
            policy.pollShouldBackup(server2, true, 0, TEN_MIN, 45_000L, false));
    }
}
