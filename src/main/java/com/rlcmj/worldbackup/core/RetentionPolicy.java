package com.rlcmj.worldbackup.core;

import java.time.ZoneId;
import java.util.Objects;

/**
 * Immutable Grandfather-Father-Son (recent + daily + ISO weekly) retention and per-world disk quota policy.
 */
public final class RetentionPolicy {
    private final int maxRecent;
    private final int dailyCount;
    private final int weeklyCount;
    private final long maxRepositoryBytes;
    private final ZoneId zoneId;

    private RetentionPolicy(int maxRecent, int dailyCount, int weeklyCount,
                            long maxRepositoryBytes, ZoneId zoneId) {
        if (maxRecent < 1) {
            throw new IllegalArgumentException("maxRecent must be at least 1");
        }
        if (dailyCount < 0) {
            throw new IllegalArgumentException("dailyCount must not be negative");
        }
        if (weeklyCount < 0) {
            throw new IllegalArgumentException("weeklyCount must not be negative");
        }
        if (maxRepositoryBytes < 0L) {
            throw new IllegalArgumentException("maxRepositoryBytes must not be negative");
        }
        this.maxRecent = maxRecent;
        this.dailyCount = dailyCount;
        this.weeklyCount = weeklyCount;
        this.maxRepositoryBytes = maxRepositoryBytes;
        this.zoneId = Objects.requireNonNull(zoneId, "zoneId");
    }

    public static RetentionPolicy recentOnly(int maxRecent) {
        return new RetentionPolicy(maxRecent, 0, 0, 0L, ZoneId.systemDefault());
    }

    public static RetentionPolicy of(int maxRecent, int dailyCount, int weeklyCount,
                                     long maxRepositoryBytes, ZoneId zoneId) {
        return new RetentionPolicy(maxRecent, dailyCount, weeklyCount, maxRepositoryBytes,
            zoneId == null ? ZoneId.systemDefault() : zoneId);
    }

    public int getMaxRecent() {
        return maxRecent;
    }

    public int getDailyCount() {
        return dailyCount;
    }

    public int getWeeklyCount() {
        return weeklyCount;
    }

    public long getMaxRepositoryBytes() {
        return maxRepositoryBytes;
    }

    public ZoneId getZoneId() {
        return zoneId;
    }
}
