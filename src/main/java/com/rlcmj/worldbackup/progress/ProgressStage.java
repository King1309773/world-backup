package com.rlcmj.worldbackup.progress;

public enum ProgressStage {
    QUEUED, PREFLIGHT, SAVE_WORLD, SCAN_FILES, STAGE_FILES, RESUME_WORLD,
    HASH_FILES, ARCHIVE_WRITE, ARCHIVE_VERIFY, PUBLISH, CLEANUP, READ_CATALOG,
    CHECK_BACKUPS, READ_SAFETY_COPIES, RESTORE_VALIDATE, RESTORE_REBUILD,
    RESTORE_VERIFY_TEMP, RESTORE_PROTECT_CURRENT, RESTORE_REPLACE,
    RESTORE_VERIFY_FINAL, RESTORE_VERIFY_SAFETY, RESTORE_ROLLBACK, RESTORE_PUBLISH_NEW;

    /** True during server-paused snapshot capture before the integrated server resumes ticking. */
    public boolean isWorldFrozen() {
        return this == SAVE_WORLD || this == SCAN_FILES || this == STAGE_FILES;
    }
}
