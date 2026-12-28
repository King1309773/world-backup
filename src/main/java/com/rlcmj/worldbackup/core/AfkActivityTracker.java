package com.rlcmj.worldbackup.core;

/**
 * Pure single-player AFK idle tracker used to pause scheduled backup countdowns while the
 * player is stationary and idle for longer than the configured threshold.
 */
public final class AfkActivityTracker {
    private static final double POSITION_EPSILON = 1.0e-4D;
    private static final float ROTATION_EPSILON = 1.0e-3F;

    private Object serverIdentity;
    private boolean anchored;
    private double lastX;
    private double lastY;
    private double lastZ;
    private float lastYaw;
    private float lastPitch;
    private long lastTickNanos;
    private long idleNanos;
    private boolean afk;

    /**
     * Updates activity state on a client tick and returns {@code true} when scheduled backups
     * should be considered AFK-paused.
     */
    public boolean update(Object server, boolean loaded, boolean gamePaused,
                          double x, double y, double z, float yaw, float pitch,
                          boolean activeInteraction, long thresholdNanos, long nowNanos) {
        if (server == null || !loaded || thresholdNanos <= 0L) {
            reset();
            return false;
        }
        if (server != serverIdentity || !anchored) {
            anchor(server, x, y, z, yaw, pitch, nowNanos);
            return false;
        }
        if (gamePaused) {
            lastTickNanos = nowNanos;
            return afk;
        }
        boolean moved = Math.abs(x - lastX) > POSITION_EPSILON
            || Math.abs(y - lastY) > POSITION_EPSILON
            || Math.abs(z - lastZ) > POSITION_EPSILON
            || Math.abs(yaw - lastYaw) > ROTATION_EPSILON
            || Math.abs(pitch - lastPitch) > ROTATION_EPSILON;
        if (moved || activeInteraction) {
            lastX = x;
            lastY = y;
            lastZ = z;
            lastYaw = yaw;
            lastPitch = pitch;
            lastTickNanos = nowNanos;
            idleNanos = 0L;
            afk = false;
            return false;
        }
        long elapsed = nowNanos - lastTickNanos;
        lastTickNanos = nowNanos;
        if (elapsed > 0L) {
            idleNanos = idleNanos > Long.MAX_VALUE - elapsed ? Long.MAX_VALUE : idleNanos + elapsed;
        }
        afk = idleNanos >= thresholdNanos;
        return afk;
    }

    public boolean isAfk(Object server) {
        return anchored && server != null && server == serverIdentity && afk;
    }

    public void reset() {
        serverIdentity = null;
        anchored = false;
        idleNanos = 0L;
        afk = false;
    }

    private void anchor(Object server, double x, double y, double z,
                        float yaw, float pitch, long nowNanos) {
        this.serverIdentity = server;
        this.anchored = true;
        this.lastX = x;
        this.lastY = y;
        this.lastZ = z;
        this.lastYaw = yaw;
        this.lastPitch = pitch;
        this.lastTickNanos = nowNanos;
        this.idleNanos = 0L;
        this.afk = false;
    }
}
