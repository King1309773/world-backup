package com.rlcmj.worldbackup.core;

/**
 * Pure policy deciding when a player's dimension transition should request a cooldown-guarded
 * automatic backup. Never fires on initial world join.
 */
public final class DimensionChangeBackupPolicy {
    private Object serverIdentity;
    private boolean anchored;
    private int lastDimension;
    private boolean hasTriggered;
    private long lastTriggerNanos;
    private boolean previousHasTriggered;
    private long previousTriggerNanos;

    public boolean pollShouldBackup(Object server, boolean enabled, int currentDimension,
                                    long cooldownNanos, long nowNanos, boolean busy) {
        if (server == null || !enabled) {
            reset();
            return false;
        }
        if (server != serverIdentity || !anchored) {
            serverIdentity = server;
            lastDimension = currentDimension;
            anchored = true;
            hasTriggered = false;
            lastTriggerNanos = nowNanos;
            previousHasTriggered = false;
            previousTriggerNanos = nowNanos;
            return false;
        }
        if (currentDimension == lastDimension) {
            return false;
        }
        lastDimension = currentDimension;
        if (busy) {
            return false;
        }
        long effectiveCooldown = Math.max(0L, cooldownNanos);
        if (hasTriggered && (nowNanos - lastTriggerNanos) < effectiveCooldown) {
            return false;
        }
        previousHasTriggered = hasTriggered;
        previousTriggerNanos = lastTriggerNanos;
        hasTriggered = true;
        lastTriggerNanos = nowNanos;
        return true;
    }

    /** Restores cooldown state if a same-tick coordinator race rejected the trigger. */
    public void rollbackLastTrigger() {
        hasTriggered = previousHasTriggered;
        lastTriggerNanos = previousTriggerNanos;
    }

    public void reset() {
        serverIdentity = null;
        anchored = false;
        hasTriggered = false;
        previousHasTriggered = false;
    }
}
