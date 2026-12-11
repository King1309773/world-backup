package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupException;
import java.nio.file.*;
import java.util.UUID;

/** Test-only bridge to the real archive reader; production visibility stays narrow. */
public final class BackupListTestReaders {
    private BackupListTestReaders() { }
    @FunctionalInterface public interface ReadObserver {
        void accept(Path archive, BackupCancellation cancellation) throws BackupException;
    }
    public static BackupRestorer observing(ReadObserver before) {
        return observing(before, (archive, cancellation) -> { });
    }

    public static BackupRestorer observing(ReadObserver before, ReadObserver after) {
        ArchiveStore archives = new ArchiveStore();
        return new BackupRestorer(archives, new CatalogStore(),
            (source, target, options) -> Files.move(source, target, options),
            System::currentTimeMillis, () -> UUID.randomUUID().toString(),
            (archive, cancellation) -> {
                before.accept(archive, cancellation);
                ArchiveStore.ArchiveDescription description = archives.readDescription(archive, cancellation);
                after.accept(archive, cancellation);
                return description;
            });
    }
}
