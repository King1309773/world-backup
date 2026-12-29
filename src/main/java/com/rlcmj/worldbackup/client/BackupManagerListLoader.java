package com.rlcmj.worldbackup.client;

import com.rlcmj.worldbackup.core.*;
import com.rlcmj.worldbackup.progress.*;
import com.rlcmj.worldbackup.storage.BackupManagerService;
import com.rlcmj.worldbackup.storage.BackupRestorer;
import com.rlcmj.worldbackup.storage.CatalogStore;
import com.rlcmj.worldbackup.storage.RepositoryLocks;
import com.rlcmj.worldbackup.storage.RepositoryStorageStats;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Collections;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Lock;
import java.util.function.Consumer;

/** Worker-only catalog authentication followed by one progressively checked batch. */
final class BackupManagerListLoader {
    private final BackupManagerService manager;
    private final BackupRestorer restorer;

    BackupManagerListLoader() { this(new BackupManagerService(), new BackupRestorer()); }
    BackupManagerListLoader(BackupManagerService manager, BackupRestorer restorer) {
        this.manager = Objects.requireNonNull(manager, "manager");
        this.restorer = Objects.requireNonNull(restorer, "restorer");
    }

    BackupListState loadBackups(Path repository, String worldId, BackupCancellation cancellation,
                               ProgressSink progress, Consumer<BackupListState> updated)
            throws BackupException {
        return loadBackups(repository, worldId, cancellation, progress, updated, new Session());
    }

    BackupListState loadBackups(Path repository, String worldId, BackupCancellation cancellation,
            ProgressSink progress, Consumer<BackupListState> updated, Session session)
            throws BackupException {
        try {
            return loadSession(repository, worldId, cancellation, progress, updated, session);
        } catch (BackupException failure) {
            if (!"worldbackup.error.cancelled".equals(failure.getTranslationKey())) session.clear();
            throw failure;
        } catch (RuntimeException | Error failure) {
            session.clear();
            throw failure;
        }
    }

    private BackupListState loadSession(Path repository, String worldId, BackupCancellation cancellation,
            ProgressSink progress, Consumer<BackupListState> updated, Session session)
            throws BackupException {
        Objects.requireNonNull(updated, "updated");
        progress = ProgressSink.safe(progress);
        ProgressStep catalogRead = progress.begin(ProgressStage.READ_CATALOG, ProgressUnit.NONE, -1);
        checkCancellation(cancellation);
        try { PortablePaths.requireSafeBasename(worldId); }
        catch (RuntimeException failure) { throw new BackupException("worldbackup.error.path_escape", failure); }
        Lock readLock = RepositoryLocks.readLock(repository);
        readLock.lock();
        try {
            if (!hasCatalog(repository)) {
                session.clear();
                checkCancellation(cancellation);
                RepositoryStorageStats emptyStats = manager.measureInitialStorage(repository, null, cancellation);
                catalogRead.complete();
                BackupListState empty = BackupListState.backups(repository, Collections.emptyList())
                    .withStorageStats(emptyStats);
                readLock.unlock();
                readLock = null;
                updated.accept(empty);
                checkCancellation(cancellation);
                progress.begin(ProgressStage.CHECK_BACKUPS, ProgressUnit.BACKUPS, 0).complete();
                return empty;
            }
            Path requestedRepository = repository.toAbsolutePath().normalize();
            if (session.stamped == null || !requestedRepository.equals(session.repository)
                    || !worldId.equals(session.stamped.getCatalog().getWorldId())
                    || session.availability.hasFailures()
                    || !manager.matchesStamp(requestedRepository, session.stamped, cancellation)) {
                session.clear();
                session.stamped = manager.loadStamped(requestedRepository, worldId, cancellation);
                session.repository = requestedRepository;
                RepositoryStorageStats initialStats = manager.measureInitialStorage(
                    requestedRepository, session.stamped.getCatalog(), cancellation);
                session.state = BackupListState.backups(repository, session.stamped.getCatalog().getVersions())
                    .withStorageStats(initialStats);
            }
        } finally {
            if (readLock != null) readLock.unlock();
        }
        checkCancellation(cancellation);
        catalogRead.complete();
        updated.accept(session.state);
        checkCancellation(cancellation);
        restorer.validateAvailabilityProgressively(repository, worldId, session.stamped.getCatalog(),
            cancellation, progress,
            result -> {
                session.state = session.state.withResult(result);
                updated.accept(session.state);
            }, session.availability, session.preferred::get);
        checkCancellation(cancellation);
        if (!session.state.getStorageStats().isReclaimableKnown()) {
            boolean published = false;
            Lock postLock = RepositoryLocks.readLock(repository);
            postLock.lock();
            try {
                if (manager.matchesStamp(session.repository, session.stamped, cancellation)) {
                    RepositoryStorageStats completedStats = manager.measureCompletedStorage(
                        session.repository,
                        session.stamped.getCatalog(),
                        session.availability.getReferencedCasBlobs(),
                        session.availability.getFirstFailedCasArchive(),
                        cancellation);
                    session.state = session.state.withStorageStats(completedStats);
                    published = true;
                }
            } finally {
                postLock.unlock();
            }
            if (published) {
                updated.accept(session.state);
            }
        }
        return session.state;
    }

    /** A single executor owns the cached values. Only the selection is shared with the UI. */
    static final class Session {
        private final AtomicReference<String> preferred = new AtomicReference<>();
        private CatalogStore.StampedCatalog stamped;
        private Path repository;
        private BackupListState state;
        private BackupRestorer.AvailabilitySession availability = new BackupRestorer.AvailabilitySession();

        void prefer(String versionId) { preferred.set(versionId); }

        private void clear() {
            stamped = null;
            repository = null;
            state = null;
            availability = new BackupRestorer.AvailabilitySession();
        }
    }

    @FunctionalInterface
    interface DosAttributeReader {
        Object read(Path path) throws IOException;
    }

    static boolean hasCatalog(Path repository) throws BackupException {
        return hasCatalog(repository, path -> Files.getAttribute(path, "dos:attributes",
            LinkOption.NOFOLLOW_LINKS));
    }

    static boolean hasCatalog(Path repository, DosAttributeReader dosAttributes)
            throws BackupException {
        try {
            BasicFileAttributes repo;
            try { repo = Files.readAttributes(repository, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); }
            catch (NoSuchFileException absent) { return false; }
            if (!repo.isDirectory() || repo.isOther() || repo.isSymbolicLink()
                    || isWindowsReparsePoint(repository, dosAttributes)) {
                throw new IOException("unsafe repository");
            }
            Path indexPath = repository.resolve("index.json");
            BasicFileAttributes index;
            try { index = Files.readAttributes(indexPath, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); }
            catch (NoSuchFileException absent) { return false; }
            if (!index.isRegularFile() || index.isOther() || index.isSymbolicLink()
                    || isWindowsReparsePoint(indexPath, dosAttributes)) {
                throw new IOException("unsafe catalog");
            }
            return true;
        } catch (IOException | RuntimeException failure) {
            throw new BackupException("worldbackup.error.path_escape", failure);
        }
    }

    private static boolean isWindowsReparsePoint(Path path, DosAttributeReader dosAttributes)
            throws IOException {
        try {
            Object flags = dosAttributes.read(path);
            if (!(flags instanceof Number)) {
                return true;
            }
            return (((Number) flags).intValue() & 0x400) != 0;
        } catch (UnsupportedOperationException unsupported) {
            return false;
        }
    }

    private static void checkCancellation(BackupCancellation cancellation) throws BackupException {
        try { cancellation.check(); }
        catch (java.io.InterruptedIOException failure) { throw new BackupException("worldbackup.error.cancelled", failure); }
    }
}
