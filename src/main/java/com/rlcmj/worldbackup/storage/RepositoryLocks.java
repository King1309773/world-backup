package com.rlcmj.worldbackup.storage;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * JVM-wide per-repository read/write locks shared across backups, restores, metadata edits,
 * deletions, and progressive backup-list validation.
 *
 * <p>Lock ordering invariant: callers that also acquire {@code BackupRepository.BACKUP_LOCK}
 * always acquire {@code BACKUP_LOCK} before acquiring a lock from this registry. Read/restore
 * callers never acquire {@code BACKUP_LOCK}, keeping the lock graph strictly acyclic.</p>
 */
public final class RepositoryLocks {
    private static final ConcurrentHashMap<Path, ReentrantReadWriteLock> LOCKS =
        new ConcurrentHashMap<>();

    private RepositoryLocks() { }

    public static Lock readLock(Path repository) {
        return lockFor(repository).readLock();
    }

    public static Lock writeLock(Path repository) {
        return lockFor(repository).writeLock();
    }

    private static ReentrantReadWriteLock lockFor(Path repository) {
        Path key = canonicalKey(Objects.requireNonNull(repository, "repository"));
        return LOCKS.computeIfAbsent(key, ignored -> new ReentrantReadWriteLock(true));
    }

    private static Path canonicalKey(Path repository) {
        Path normalized = repository.toAbsolutePath().normalize();
        try {
            return normalized.toRealPath();
        } catch (IOException | RuntimeException absentOrUnavailable) {
            return normalized;
        }
    }
}
