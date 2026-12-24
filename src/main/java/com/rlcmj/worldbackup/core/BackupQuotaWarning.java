package com.rlcmj.worldbackup.core;

/**
 * Non-fatal post-backup disk quota outcome when repository size remains above the configured cap.
 */
public enum BackupQuotaWarning {
    NONE,
    EXCEEDED_BY_PROTECTED_BACKUPS,
    BLOCKED_BY_CORRUPT_ARCHIVE
}
