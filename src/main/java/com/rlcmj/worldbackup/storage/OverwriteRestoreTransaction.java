package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.FileFingerprint;
import com.rlcmj.worldbackup.core.SnapshotManifest;
import com.rlcmj.worldbackup.progress.ProgressSink;
import com.rlcmj.worldbackup.progress.ProgressStage;
import com.rlcmj.worldbackup.progress.ProgressStep;
import com.rlcmj.worldbackup.progress.ProgressUnit;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Executes overwrite-restore safety copy protection, atomic swap, rollback, and recovery discovery. */
final class OverwriteRestoreTransaction {
    private static final DateTimeFormatter SAFETY_TIMESTAMP = DateTimeFormatter
        .ofPattern("yyyyMMdd-HHmmss-SSS", Locale.ROOT).withZone(ZoneOffset.UTC);

    private enum MoveState { COMPLETED, NOT_MOVED, AMBIGUOUS }

    private static final class DirectoryIdentity {
        private final Object fileKey;
        private final FileTime creationTime;
        private final Map<String, FileFingerprint> files;
        private final Set<String> directories;

        private DirectoryIdentity(Object fileKey, FileTime creationTime,
                                  Map<String, FileFingerprint> files, Set<String> directories) {
            this.fileKey = fileKey;
            this.creationTime = creationTime;
            this.files = files;
            this.directories = directories;
        }
    }

    private static final class RecoveryCandidate {
        private final Path path;
        private final Path expectedParent;
        private final DirectoryIdentity originalIdentity;
        private final ProgressStage verificationStage;

        private RecoveryCandidate(Path path, Path expectedParent,
                                  DirectoryIdentity originalIdentity,
                                  ProgressStage verificationStage) {
            this.path = path;
            this.expectedParent = expectedParent;
            this.originalIdentity = originalIdentity;
            this.verificationStage = verificationStage;
        }

        private static RecoveryCandidate restored(Path path, ProgressStage stage) {
            return new RecoveryCandidate(path, path == null ? null : path.getParent(), null, stage);
        }

        private static RecoveryCandidate original(Path path, Path expectedParent,
                                                  DirectoryIdentity identity) {
            return new RecoveryCandidate(path, expectedParent, identity,
                ProgressStage.RESTORE_VERIFY_SAFETY);
        }
    }

    private final BackupRestorer.MoveOperations moves;
    private final BackupRestorer.Clock clock;

    OverwriteRestoreTransaction(BackupRestorer.MoveOperations moves, BackupRestorer.Clock clock) {
        this.moves = Objects.requireNonNull(moves, "moves");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    Path swap(Path game, Path world, Path temporary, String worldId,
              SnapshotManifest targetManifest, ProgressSink progress, RestoreMetrics metrics)
            throws BackupException {
        Path safety = null;
        Path safetyRoot = null;
        DirectoryIdentity originalIdentity = null;
        boolean originalMoved = false;
        if (Files.exists(world, LinkOption.NOFOLLOW_LINKS)) {
            try (RestoreMetrics.Attempt protection = metrics.begin(RestoreMetrics.Phase.PROTECT_ORIGINAL)) {
                boolean safetyMoveCompleted = false;
                try {
                    safetyRoot = RestoredTreeVerifier.createSafeDirectory(game, "restore-safety");
                    safety = uniqueSafetyPath(safetyRoot, worldId);
                    originalIdentity = captureDirectoryIdentity(world, progress, protection.treeObserver());
                    ProgressStep protectionMove = progress.begin(ProgressStage.RESTORE_REPLACE, ProgressUnit.NONE, -1);
                    moveSameVolume(world, safety);
                    protectionMove.complete();
                    safetyMoveCompleted = true;
                    if (!isVerifiedOriginal(safety, safetyRoot, originalIdentity, progress,
                            protection.treeObserver())) {
                        throw new IOException("Moved safety copy failed original-world "
                            + "identity verification: " + safety);
                    }
                } catch (IOException | RuntimeException safetyFailure) {
                    if (!safetyMoveCompleted
                            && isVerifiedOriginal(world, world.getParent(), originalIdentity,
                                progress, protection.treeObserver())) {
                        throw new BackupException("worldbackup.error.restore_swap", safetyFailure);
                    }
                    throw recoveryFailure(safetyFailure, null, targetManifest, progress, metrics,
                        RecoveryCandidate.restored(temporary, ProgressStage.RESTORE_VERIFY_TEMP),
                        RecoveryCandidate.original(safety, safetyRoot, originalIdentity),
                        RecoveryCandidate.original(world, world.getParent(), originalIdentity));
                }
                originalMoved = true;
                protection.succeed();
            }
        }
        try {
            try (RestoreMetrics.Attempt promotion = metrics.begin(RestoreMetrics.Phase.PROMOTE)) {
                ProgressStep replacement = progress.begin(ProgressStage.RESTORE_REPLACE, ProgressUnit.NONE, -1);
                moveSameVolume(temporary, world);
                replacement.complete();
                promotion.succeed();
            }
            try (RestoreMetrics.Attempt verification = metrics.begin(RestoreMetrics.Phase.VERIFY_FINAL)) {
                RestoredTreeVerifier.verifyRestoredTree(world, targetManifest, progress,
                    ProgressStage.RESTORE_VERIFY_FINAL, verification.treeObserver());
                if (originalMoved
                        && !isVerifiedOriginal(safety, safetyRoot, originalIdentity, progress,
                            verification.treeObserver())) {
                    throw new IOException("Safety copy changed before restore completion: "
                        + safety);
                }
                verification.succeed();
            }
            return world;
        } catch (IOException | BackupException | RuntimeException promotionFailure) {
            if (!originalMoved) {
                if (observeMove(temporary, world) == MoveState.NOT_MOVED) {
                    throw new BackupException("worldbackup.error.restore_swap", promotionFailure);
                }
                throw recoveryFailure(promotionFailure, null, targetManifest, progress, metrics,
                    RecoveryCandidate.restored(temporary, ProgressStage.RESTORE_VERIFY_TEMP),
                    RecoveryCandidate.restored(world, ProgressStage.RESTORE_VERIFY_FINAL));
            }
            try (RestoreMetrics.Attempt recovery = metrics.begin(RestoreMetrics.Phase.ROLLBACK)) {
                ProgressStep rollback = progress.begin(ProgressStage.RESTORE_ROLLBACK, ProgressUnit.NONE, -1);
                if (Files.exists(world, LinkOption.NOFOLLOW_LINKS)) {
                    if (Files.exists(temporary, LinkOption.NOFOLLOW_LINKS)) {
                        throw new IOException("Cannot preserve promoted world because both "
                            + world + " and " + temporary + " exist");
                    }
                    moveSameVolume(world, temporary);
                }
                moveSameVolume(safety, world);
                rollback.complete();
                if (!isVerifiedOriginal(world, world.getParent(), originalIdentity, progress,
                        recovery.treeObserver())) {
                    throw new IOException("Rolled-back world failed original-world "
                        + "identity verification: " + world);
                }
                recovery.succeed();
            } catch (IOException | RuntimeException rollbackFailure) {
                throw recoveryFailure(promotionFailure, rollbackFailure, targetManifest, progress, metrics,
                    RecoveryCandidate.restored(temporary, ProgressStage.RESTORE_VERIFY_TEMP),
                    RecoveryCandidate.original(safety, safetyRoot, originalIdentity),
                    RecoveryCandidate.original(world, world.getParent(), originalIdentity),
                    RecoveryCandidate.restored(world, ProgressStage.RESTORE_VERIFY_FINAL));
            }
            throw new BackupException("worldbackup.error.restore_swap", promotionFailure);
        }
    }

    private static BackupException recoveryFailure(Throwable primary, Throwable secondary,
                                                    SnapshotManifest targetManifest,
                                                    ProgressSink progress, RestoreMetrics metrics,
                                                    RecoveryCandidate... candidates) {
        Path recoveryPath;
        try (RestoreMetrics.Attempt recovery = metrics.begin(RestoreMetrics.Phase.RECOVERY_DISCOVERY)) {
            recoveryPath = firstVerifiedRecovery(targetManifest, progress, metrics,
                recovery.treeObserver(), candidates);
            if (recoveryPath != null) recovery.succeed();
        }
        String detail = recoveryPath == null
            ? "Restore rollback failed; no recovery path could be confirmed"
            : "Restore rollback failed; recovery remains at " + recoveryPath;
        IOException recovery = new IOException(detail, primary);
        if (secondary != null) {
            recovery.addSuppressed(secondary);
        }
        return recoveryPath == null
            ? new BackupException("worldbackup.error.restore_rollback", recovery)
            : new BackupException("worldbackup.error.restore_rollback", recovery,
                recoveryPath.toString());
    }

    private static Path firstVerifiedRecovery(SnapshotManifest targetManifest,
                                              ProgressSink progress, RestoreMetrics metrics,
                                              ArchiveStore.PayloadObserver observer,
                                              RecoveryCandidate... candidates) {
        for (RecoveryCandidate candidate : candidates) {
            try {
                if (candidate == null || candidate.path == null
                        || !Files.exists(candidate.path, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                Path absolute = candidate.path.toAbsolutePath().normalize();
                if (!hasTrustedParent(absolute, candidate.expectedParent)) {
                    continue;
                }
                if (candidate.originalIdentity == null) {
                    RestoredTreeVerifier.verifyMeasuredTree(absolute, targetManifest, progress,
                        candidate.verificationStage, metrics, observer);
                    return absolute;
                }
                if (isVerifiedOriginal(absolute, candidate.expectedParent,
                        candidate.originalIdentity, progress, observer)) {
                    return absolute;
                }
            } catch (BackupException | RuntimeException invalidRecovery) {
                // Untrusted recovery candidates fail closed; inspect the next candidate.
            }
        }
        return null;
    }

    private static boolean hasTrustedParent(Path candidate, Path expectedParent) {
        if (expectedParent == null) {
            return false;
        }
        try {
            Path parent = RestoredTreeVerifier.requireDirectory(expectedParent);
            return !RestoredTreeVerifier.isWindowsReparsePoint(parent)
                && candidate.getParent().equals(parent);
        } catch (BackupException | IOException invalidParent) {
            return false;
        }
    }

    private static boolean isVerifiedOriginal(Path candidate, Path expectedParent,
            DirectoryIdentity identity, ProgressSink progress,
            ArchiveStore.PayloadObserver observer) {
        try {
            return candidate != null && identity != null
                && Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)
                && hasTrustedParent(candidate.toAbsolutePath().normalize(), expectedParent)
                && matchesDirectoryIdentity(candidate, identity, progress, observer);
        } catch (RuntimeException invalidDirectory) {
            return false;
        }
    }

    private static DirectoryIdentity captureDirectoryIdentity(Path directory, ProgressSink progress,
                                                              ArchiveStore.PayloadObserver observer)
            throws BackupException, IOException {
        ProgressStep protectedCurrent = progress.begin(ProgressStage.RESTORE_PROTECT_CURRENT, ProgressUnit.BYTES, -1);
        Path verified = RestoredTreeVerifier.requireDirectory(directory);
        BasicFileAttributes attributes = Files.readAttributes(verified,
            BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (RestoredTreeVerifier.isWindowsReparsePoint(verified)) {
            throw RestoredTreeVerifier.pathEscape(directory);
        }
        Map<String, FileFingerprint> files = new HashMap<>();
        Set<String> directories = new HashSet<>();
        Files.walkFileTree(verified,
            EnumSet.noneOf(java.nio.file.FileVisitOption.class), Integer.MAX_VALUE,
            RestoredTreeVerifier.strictVerificationVisitor(
                verified, files, directories, protectedCurrent, observer));
        protectedCurrent.complete();
        return new DirectoryIdentity(attributes.fileKey(), attributes.creationTime(), files,
            directories);
    }

    private static boolean matchesDirectoryIdentity(Path directory, DirectoryIdentity expected,
            ProgressSink progress, ArchiveStore.PayloadObserver observer) {
        ProgressStep verifiedSafety = progress.begin(ProgressStage.RESTORE_VERIFY_SAFETY, ProgressUnit.BYTES, -1);
        try {
            Path verified = RestoredTreeVerifier.requireDirectory(directory);
            if (RestoredTreeVerifier.isWindowsReparsePoint(verified)) {
                return false;
            }
            BasicFileAttributes attributes = Files.readAttributes(verified,
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            Object observedKey = attributes.fileKey();
            boolean sameRoot = expected.fileKey != null && observedKey != null
                ? expected.fileKey.equals(observedKey)
                : expected.creationTime.equals(attributes.creationTime());
            if (!sameRoot) {
                return false;
            }
            Map<String, FileFingerprint> files = new HashMap<>();
            Set<String> directories = new HashSet<>();
            Files.walkFileTree(verified,
                EnumSet.noneOf(java.nio.file.FileVisitOption.class), Integer.MAX_VALUE,
                RestoredTreeVerifier.strictVerificationVisitor(
                    verified, files, directories, verifiedSafety, observer));
            boolean matches = expected.directories.equals(directories)
                && sameFingerprints(expected.files, files);
            if (matches) verifiedSafety.complete();
            return matches;
        } catch (BackupException | IOException | RuntimeException invalidDirectory) {
            return false;
        }
    }

    private static boolean sameFingerprints(Map<String, FileFingerprint> expected,
                                            Map<String, FileFingerprint> actual) {
        if (!expected.keySet().equals(actual.keySet())) {
            return false;
        }
        for (Map.Entry<String, FileFingerprint> entry : expected.entrySet()) {
            FileFingerprint observed = actual.get(entry.getKey());
            FileFingerprint wanted = entry.getValue();
            if (observed == null || observed.getSize() != wanted.getSize()
                    || !observed.getSha256().equals(wanted.getSha256())) {
                return false;
            }
        }
        return true;
    }

    private Path uniqueSafetyPath(Path safetyRoot, String worldId) throws BackupException {
        long now = clock.currentTimeMillis();
        if (now < 0L) {
            throw new BackupException("worldbackup.error.restore_swap");
        }
        String prefix = worldId + "-" + SAFETY_TIMESTAMP.format(Instant.ofEpochMilli(now));
        for (int attempt = 0; attempt < 1000; attempt++) {
            String name = attempt == 0 ? prefix : prefix + "-" + attempt;
            Path candidate = safetyRoot.resolve(name).normalize();
            RestoredTreeVerifier.requireDirectChild(safetyRoot, candidate, name);
            if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
                return candidate;
            }
        }
        throw new BackupException("worldbackup.error.restore_swap");
    }

    private void moveSameVolume(Path source, Path target) throws IOException {
        validateMovePaths(source, target);
        try {
            moves.move(source, target, StandardCopyOption.ATOMIC_MOVE);
            requireCompletedMove(source, target, null);
            return;
        } catch (IOException atomicFailure) {
            MoveState state = observeMove(source, target);
            if (state == MoveState.COMPLETED) {
                return;
            }
            if (!(atomicFailure instanceof AtomicMoveNotSupportedException)
                    || state == MoveState.AMBIGUOUS) {
                throw moveFailure(source, target, state, atomicFailure);
            }
        }

        validateMovePaths(source, target);
        try {
            moves.move(source, target);
            requireCompletedMove(source, target, null);
        } catch (IOException fallbackFailure) {
            MoveState state = observeMove(source, target);
            if (state == MoveState.COMPLETED) {
                return;
            }
            throw moveFailure(source, target, state, fallbackFailure);
        }
    }

    private static void requireCompletedMove(Path source, Path target, IOException cause)
            throws IOException {
        MoveState state = observeMove(source, target);
        if (state != MoveState.COMPLETED) {
            throw moveFailure(source, target, state, cause);
        }
    }

    private static MoveState observeMove(Path source, Path target) {
        boolean sourceExists = Files.exists(source, LinkOption.NOFOLLOW_LINKS);
        boolean targetExists = Files.exists(target, LinkOption.NOFOLLOW_LINKS);
        if (!sourceExists && targetExists) {
            return MoveState.COMPLETED;
        }
        if (sourceExists && !targetExists) {
            return MoveState.NOT_MOVED;
        }
        return MoveState.AMBIGUOUS;
    }

    private static IOException moveFailure(Path source, Path target, MoveState state,
                                           IOException cause) {
        return new IOException("Move ended in " + state + " state (source=" + source
            + ", target=" + target + ")", cause);
    }

    private static void validateMovePaths(Path source, Path target) throws IOException {
        try {
            RestoredTreeVerifier.requireDirectory(source.getParent());
            RestoredTreeVerifier.requireDirectory(target.getParent());
            RestoredTreeVerifier.requireDirectory(source);
        } catch (BackupException unsafe) {
            throw new IOException("Move path failed safety validation", unsafe);
        }
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new FileAlreadyExistsException(target.toString());
        }
    }
}
