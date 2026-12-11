package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackupException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Tool-only observer of real archive-description reads; never bypasses validation. */
public final class BackupListReaderProbe {
    private final AtomicInteger attempts = new AtomicInteger();
    private final AtomicInteger reads = new AtomicInteger();
    private final Map<Path, AtomicInteger> readsByArchive = new ConcurrentHashMap<>();
    private final CountDownLatch firstEntered = new CountDownLatch(1);
    private final CountDownLatch releaseFirst;
    private final BackupRestorer restorer;

    public BackupListReaderProbe(boolean blockFirstRead) {
        releaseFirst = new CountDownLatch(blockFirstRead ? 1 : 0);
        ArchiveStore archives = new ArchiveStore();
        restorer = new BackupRestorer(archives, new CatalogStore(),
            (source, target, options) -> Files.move(source, target, options),
            System::currentTimeMillis, () -> UUID.randomUUID().toString(),
            (archive, cancellation) -> {
                if (attempts.incrementAndGet() == 1) {
                    firstEntered.countDown();
                    try {
                        if (!releaseFirst.await(30, TimeUnit.SECONDS)) {
                            throw new AssertionError("Blocked archive reader was not released");
                        }
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new BackupException("worldbackup.error.cancelled", interrupted);
                    }
                }
                Path key = archive.toAbsolutePath().normalize();
                readsByArchive.computeIfAbsent(key, ignored -> new AtomicInteger()).incrementAndGet();
                reads.incrementAndGet();
                return archives.readDescription(archive, cancellation);
            });
    }

    public BackupRestorer getRestorer() { return restorer; }
    public int getReadCount() { return reads.get(); }
    public boolean isFirstReadBlocked() {
        return firstEntered.getCount() == 0 && releaseFirst.getCount() != 0;
    }
    public boolean awaitFirstRead(long timeout, TimeUnit unit) throws InterruptedException {
        return firstEntered.await(timeout, unit);
    }
    public void releaseFirstRead() { releaseFirst.countDown(); }

    public void assertExactlyOneReadPerArchive(int expected) {
        if (reads.get() != expected || readsByArchive.size() != expected) {
            throw new AssertionError("Expected " + expected + " unique real archive reads, got "
                + reads.get() + " reads of " + readsByArchive.size() + " archives");
        }
        for (Map.Entry<Path, AtomicInteger> entry : readsByArchive.entrySet()) {
            if (entry.getValue().get() != 1) {
                throw new AssertionError("Batch cache reread " + entry.getKey());
            }
        }
    }
}
