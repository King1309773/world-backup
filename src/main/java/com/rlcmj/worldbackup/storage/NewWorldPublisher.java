package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.SnapshotManifest;
import com.rlcmj.worldbackup.progress.ProgressSink;
import com.rlcmj.worldbackup.progress.ProgressStage;
import com.rlcmj.worldbackup.progress.ProgressStep;
import com.rlcmj.worldbackup.progress.ProgressUnit;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;

/** Publishes a staged restore into {@code saves/} as a new world with same-name protection. */
final class NewWorldPublisher {
    private NewWorldPublisher() { }

    static BackupException newWorldExists(String name) {
        return new BackupException("worldbackup.error.new_world_exists", name);
    }

    static void requireAvailableNewWorld(Path saves, Path destination, String name)
            throws BackupException, IOException {
        if (existsFailClosed(destination)) throw newWorldExists(name);
        rejectCaseAlias(saves, destination, name);
    }

    private static boolean existsFailClosed(Path path) throws IOException {
        try {
            Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return true;
        } catch (NoSuchFileException missing) {
            return false;
        }
    }

    static void rejectCaseAlias(Path saves, Path destination, String name)
            throws BackupException, IOException {
        try (DirectoryStream<Path> children = Files.newDirectoryStream(saves)) {
            for (Path child : children) {
                String fileName = child.getFileName().toString();
                if (!fileName.equals(destination.getFileName().toString())
                        && fileName.equalsIgnoreCase(name)) {
                    throw newWorldExists(name);
                }
            }
        }
    }

    static void requireWindowsPublication(Path saves) throws BackupException {
        if (!"sun.nio.fs.WindowsFileSystemProvider".equals(
                saves.getFileSystem().provider().getClass().getName())) {
            throw new BackupException("worldbackup.error.new_world_publish_unsupported");
        }
    }

    static void requireUnlistedStagingRoot(Path stagingRoot, BasicFileAttributes identity)
            throws BackupException, IOException {
        RestoredTreeVerifier.requireSameDirectory(stagingRoot, identity);
        if (existsFailClosed(stagingRoot.resolve(NewWorldLevelData.FILE))
                || existsFailClosed(stagingRoot.resolve(NewWorldLevelData.BACKUP_FILE))) {
            throw RestoredTreeVerifier.pathEscape(stagingRoot);
        }
    }

    static void publishNewWorld(Path saves, BasicFileAttributes savesIdentity,
            Path destination, String name, Path temporary, BasicFileAttributes temporaryIdentity,
            BasicFileAttributes stagingRootIdentity, SnapshotManifest manifest,
            ProgressSink progress, RestoreMetrics metrics) throws BackupException, IOException {
        try (RestoreMetrics.Attempt promotion = metrics.begin(RestoreMetrics.Phase.PROMOTE)) {
            ProgressStep publishing = progress.begin(ProgressStage.RESTORE_PUBLISH_NEW, ProgressUnit.NONE, -1);
            RestoredTreeVerifier.requireSameDirectory(saves, savesIdentity);
            requireUnlistedStagingRoot(temporary.getParent(), stagingRootIdentity);
            RestoredTreeVerifier.requireSameDirectory(temporary, temporaryIdentity);
            requireAvailableNewWorld(saves, destination, name);
            RestoredTreeVerifier.verifyMeasuredTree(temporary, manifest, ProgressSink.NONE,
                ProgressStage.RESTORE_VERIFY_TEMP, metrics);
            RestoredTreeVerifier.requireSameDirectory(saves, savesIdentity);
            requireUnlistedStagingRoot(temporary.getParent(), stagingRootIdentity);
            requireAvailableNewWorld(saves, destination, name);
            if (!Files.getFileStore(temporary).equals(Files.getFileStore(saves))) {
                throw new BackupException("worldbackup.error.new_world_publish_unsupported");
            }
            RestoredTreeVerifier.requireSameDirectory(saves, savesIdentity);
            requireUnlistedStagingRoot(temporary.getParent(), stagingRootIdentity);
            RestoredTreeVerifier.requireSameDirectory(temporary, temporaryIdentity);
            // The Windows provider's default same-volume move calls MoveFileEx with flags 0.
            // ATOMIC_MOVE uses the replace-existing flag even when the caller did not ask for it.
            try {
                Files.move(temporary, destination);
            } catch (FileAlreadyExistsException collision) {
                throw newWorldExists(name);
            } catch (IOException failure) {
                if (Files.exists(temporary, LinkOption.NOFOLLOW_LINKS)
                        && Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
                    RestoredTreeVerifier.requireSameDirectory(temporary, temporaryIdentity);
                    throw newWorldExists(name);
                }
                throw failure;
            }
            promotion.succeed();
            publishing.complete();
        }
        try {
            RestoredTreeVerifier.requireSameDirectory(destination, temporaryIdentity);
            RestoredTreeVerifier.verifyMeasuredTree(destination, manifest, progress,
                ProgressStage.RESTORE_VERIFY_FINAL, metrics);
            RestoredTreeVerifier.requireSameDirectory(destination, temporaryIdentity);
            rejectCaseAlias(saves, destination, name);
        } catch (BackupException | IOException | RuntimeException failure) {
            // A published path may already have been opened or changed by another process.
            throw new BackupException("worldbackup.error.new_world_publish_verify", failure,
                destination.toString());
        }
    }
}
