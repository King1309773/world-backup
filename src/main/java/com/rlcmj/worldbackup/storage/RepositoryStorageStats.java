package com.rlcmj.worldbackup.storage;

/**
 * Immutable repository disk usage, deduplication/compression savings, and reclaimable space metrics.
 */
public final class RepositoryStorageStats {
    private static final RepositoryStorageStats UNKNOWN =
        new RepositoryStorageStats(false, 0L, 0L, false, 0L, null);

    private final boolean measured;
    private final long diskBytes;
    private final long logicalBytes;
    private final boolean reclaimableKnown;
    private final long reclaimableBytes;
    private final String blockingArchiveName;

    private RepositoryStorageStats(boolean measured, long diskBytes, long logicalBytes,
                                   boolean reclaimableKnown, long reclaimableBytes,
                                   String blockingArchiveName) {
        this.measured = measured;
        this.diskBytes = Math.max(0L, diskBytes);
        this.logicalBytes = Math.max(0L, logicalBytes);
        this.reclaimableKnown = reclaimableKnown;
        this.reclaimableBytes = reclaimableKnown ? Math.max(0L, reclaimableBytes) : 0L;
        this.blockingArchiveName = blockingArchiveName;
    }

    public static RepositoryStorageStats unknown() {
        return UNKNOWN;
    }

    public static RepositoryStorageStats initial(long diskBytes, long logicalBytes,
                                                 boolean reclaimableKnown, long reclaimableBytes) {
        return new RepositoryStorageStats(true, diskBytes, logicalBytes,
            reclaimableKnown, reclaimableBytes, null);
    }

    public static RepositoryStorageStats complete(long diskBytes, long logicalBytes,
                                                  long reclaimableBytes, String blockingArchiveName) {
        boolean known = blockingArchiveName == null;
        return new RepositoryStorageStats(true, diskBytes, logicalBytes,
            known, known ? reclaimableBytes : 0L, blockingArchiveName);
    }

    public boolean isMeasured() {
        return measured;
    }

    public long getDiskBytes() {
        return diskBytes;
    }

    public long getLogicalBytes() {
        return logicalBytes;
    }

    public boolean isReclaimableKnown() {
        return reclaimableKnown;
    }

    public long getReclaimableBytes() {
        return reclaimableBytes;
    }

    public String getBlockingArchiveName() {
        return blockingArchiveName;
    }

    public int getSavedPercent() {
        if (!measured || logicalBytes <= 0L || diskBytes >= logicalBytes) {
            return 0;
        }
        int pct = (int) Math.round(((double) (logicalBytes - diskBytes) * 100.0D) / (double) logicalBytes);
        return Math.max(0, Math.min(99, pct));
    }
}
