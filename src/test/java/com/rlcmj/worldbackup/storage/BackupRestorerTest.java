package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupCatalog;
import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.BackupMode;
import com.rlcmj.worldbackup.core.BackupTrigger;
import com.rlcmj.worldbackup.core.BackupVersion;
import com.rlcmj.worldbackup.core.FileFingerprint;
import com.rlcmj.worldbackup.core.SnapshotManifest;
import com.rlcmj.worldbackup.progress.ProgressSink;
import com.rlcmj.worldbackup.storage.BackupRestorer.AvailabilityResult;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.CopyOption;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class BackupRestorerTest {
    private static final long RESTORE_TIME = Instant.parse("2026-10-09T01:02:03.004Z")
        .toEpochMilli();

    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void selectiveRebuildWritesOnlyTheFinalPayloadOfRepeatedModifications() throws Exception {
        Fixture fixture = fixture();
        Chain chain = fixture.chain(false);
        List<RestoreMetrics.Report> reports = new ArrayList<>();
        Path restored = fixture.measuredRestorer(new InjectedMoves(InjectedMoves.Failure.NONE),
            reports::add).restore(fixture.gameDir, fixture.savesDir, "World1", fixture.repo,
                chain.v3.getId());
        assertArrayEquals(bytes("newest"), Files.readAllBytes(restored.resolve("level.dat")));
        assertArrayEquals(bytes("added"), Files.readAllBytes(restored.resolve("added.dat")));
        assertFalse(Files.exists(restored.resolve("deleted.dat")));
        RestoreMetrics.Counters rebuilt = reports.get(0).phase(RestoreMetrics.Phase.REBUILD).counters;
        assertEquals("only final file payload bytes may be written", 11, rebuilt.writtenBytes);
        assertEquals("each final file is written once", 2, rebuilt.filesWritten);
        assertEquals("all three archives are still fully revalidated", 3, rebuilt.archivesValidated);
        assertEquals("all historical payloads plus final selected payloads are read", 32,
            rebuilt.readBytes);
    }

    @Test
    public void selectiveRebuildHandlesDeletionReappearanceTypeChangesAndEmptyFiles() throws Exception {
        Fixture fixture = fixture();
        BackupVersion v1 = fixture.contentVersion("v1", null,
            "gone", "obsolete", "reappears", "before", "as-directory/old", "old child",
            "as-file", "old file", "empty", "");
        BackupVersion v2 = fixture.contentVersion("v2", v1,
            "as-directory", "temporary file", "as-file/new", "temporary child", "empty", "");
        BackupVersion v3 = fixture.contentVersion("v3", v2,
            "reappears", "after", "as-directory/final", "final child", "as-file", "final file",
            "empty", "");
        fixture.saveCatalog(v1, v2, v3);
        List<RestoreMetrics.Report> reports = new ArrayList<>();
        Path restored = fixture.measuredRestorer(new InjectedMoves(InjectedMoves.Failure.NONE),
            reports::add).restore(fixture.gameDir, fixture.savesDir, "World1", fixture.repo, "v3");
        BackupRestorer.verifyRestoredTree(restored, v3.getManifest());
        assertArrayEquals(bytes("after"), Files.readAllBytes(restored.resolve("reappears")));
        assertArrayEquals(bytes("final child"), Files.readAllBytes(restored.resolve("as-directory/final")));
        assertArrayEquals(bytes("final file"), Files.readAllBytes(restored.resolve("as-file")));
        assertEquals(0, Files.size(restored.resolve("empty")));
        assertFalse(Files.exists(restored.resolve("gone")));
        assertFalse(Files.exists(restored.resolve("as-directory/old")));
        RestoreMetrics.Counters rebuilt = reports.get(0).phase(RestoreMetrics.Phase.REBUILD).counters;
        assertEquals(26, rebuilt.writtenBytes);
        assertEquals(4, rebuilt.filesWritten);
        assertEquals(3, rebuilt.archiveOpens);
        assertEquals("the intermediate archive has no final selected entries", 3, rebuilt.archivesValidated);
    }

    @Test
    public void selectiveRebuildOfEmptyFinalSnapshotStillValidatesEveryArchive() throws Exception {
        Fixture fixture = fixture();
        BackupVersion v1 = fixture.contentVersion("v1", null, "gone", "obsolete");
        BackupVersion v2 = fixture.contentVersion("v2", v1);
        fixture.saveCatalog(v1, v2);
        List<RestoreMetrics.Report> reports = new ArrayList<>();
        Path restored = fixture.measuredRestorer(new InjectedMoves(InjectedMoves.Failure.NONE),
            reports::add).restore(fixture.gameDir, fixture.savesDir, "World1", fixture.repo, "v2");
        BackupRestorer.verifyRestoredTree(restored, v2.getManifest());
        RestoreMetrics.Counters rebuilt = reports.get(0).phase(RestoreMetrics.Phase.REBUILD).counters;
        assertEquals(0, rebuilt.writtenBytes);
        assertEquals(0, rebuilt.filesWritten);
        assertEquals(8, rebuilt.readBytes);
        assertEquals(2, rebuilt.archivesValidated);
    }

    @Test
    public void selectiveRebuildRejectsFinalFingerprintWithoutMatchingPayloadOwner() throws Exception {
        Fixture fixture = fixture();
        BackupVersion v1 = fixture.contentVersion("v1", null, "file", "payload");
        SnapshotManifest impossible = new SnapshotManifest(v1.getManifest());
        impossible.put("file", new FileFingerprint(8, 0, impossible.get("file").getSha256()));
        new ArchiveStore().write(fixture.repo, "v2.zip", temp.newFolder().toPath(), impossible,
            Collections.emptyList(), Collections.emptyList(), new BackupCancellation());
        BackupVersion v2 = version("v2", BackupMode.INCREMENTAL, "v2.zip", "v1", "v1", true,
            impossible, Collections.emptyList(), Collections.emptyList());
        fixture.saveCatalog(v1, v2);
        List<RestoreMetrics.Report> reports = new ArrayList<>();
        BackupException error = assertThrows(BackupException.class, () -> fixture.measuredRestorer(
            new InjectedMoves(InjectedMoves.Failure.NONE), reports::add).restore(fixture.gameDir,
                fixture.savesDir, "World1", fixture.repo, "v2"));
        assertEquals("worldbackup.error.restore_chain", error.getTranslationKey());
        assertEquals(RestoreMetrics.Status.NOT_RUN, reports.get(0).phase(RestoreMetrics.Phase.REBUILD).status);
        assertArrayEquals(bytes("current"), Files.readAllBytes(fixture.world.resolve("current.dat")));
    }

    @Test
    public void selectiveRebuildAllowsTimestampOnlyChangesToInheritedPayload() throws Exception {
        Fixture fixture = fixture();
        BackupVersion v1 = fixture.contentVersion("v1", null, "file", "payload");
        SnapshotManifest current = new SnapshotManifest(v1.getManifest());
        current.put("file", new FileFingerprint(7, 123456, current.get("file").getSha256()));
        new ArchiveStore().write(fixture.repo, "v2.zip", temp.newFolder().toPath(), current,
            Collections.emptyList(), Collections.emptyList(), new BackupCancellation());
        BackupVersion v2 = version("v2", BackupMode.INCREMENTAL, "v2.zip", "v1", "v1", true,
            current, Collections.emptyList(), Collections.emptyList());
        fixture.saveCatalog(v1, v2);
        Path restored = fixture.restorer().restore(fixture.gameDir, fixture.savesDir, "World1",
            fixture.repo, "v2");
        assertArrayEquals(bytes("payload"), Files.readAllBytes(restored.resolve("file")));
    }

    @Test
    public void selectiveRebuildReopensUnselectedSourceAfterValidationBeforeProtectingWorld() throws Exception {
        Fixture fixture = fixture();
        BackupVersion v1 = fixture.contentVersion("v1", null, "gone", "obsolete");
        BackupVersion v2 = fixture.contentVersion("v2", v1);
        fixture.saveCatalog(v1, v2);
        List<RestoreMetrics.Report> reports = new ArrayList<>();
        java.util.concurrent.atomic.AtomicReference<IOException> mutation = new java.util.concurrent.atomic.AtomicReference<>();
        ProgressSink progress = (stage, unit, total) -> {
            if (stage == com.rlcmj.worldbackup.progress.ProgressStage.RESTORE_REBUILD) {
                try { Files.write(fixture.repo.resolve("v1.zip"), new byte[] { 1, 2, 3 }); }
                catch (IOException error) { mutation.set(error); }
            }
            return com.rlcmj.worldbackup.progress.ProgressStep.NONE;
        };
        BackupException error = assertThrows(BackupException.class, () -> fixture.measuredRestorer(
            new InjectedMoves(InjectedMoves.Failure.NONE), reports::add).restore(fixture.gameDir,
                fixture.savesDir, "World1", fixture.repo, "v2", progress));
        if (mutation.get() != null) throw mutation.get();
        assertEquals("worldbackup.error.archive_corrupt", error.getTranslationKey());
        assertEquals(2, reports.get(0).phase(RestoreMetrics.Phase.SOURCE_VALIDATE).counters.archivesValidated);
        assertEquals(RestoreMetrics.Status.NOT_RUN,
            reports.get(0).phase(RestoreMetrics.Phase.PROTECT_ORIGINAL).status);
        assertArrayEquals(bytes("current"), Files.readAllBytes(fixture.world.resolve("current.dat")));
    }

    @Test
    public void selectiveRebuildRejectsTemporaryDirectoryReplacementBeforeExtraction() throws Exception {
        Fixture fixture = fixture();
        Chain chain = fixture.chain(false);
        java.util.concurrent.atomic.AtomicReference<IOException> mutation = new java.util.concurrent.atomic.AtomicReference<>();
        ProgressSink progress = (stage, unit, total) -> {
            if (stage == com.rlcmj.worldbackup.progress.ProgressStage.RESTORE_REBUILD) {
                Path target = fixture.gameDir.resolve("worldbackup-tmp/World1-fixed-id");
                try {
                    Files.move(target, fixture.gameDir.resolve("displaced-temporary"));
                    Files.createDirectory(target);
                    write(target.resolve("canary"), "untouched");
                } catch (IOException error) { mutation.set(error); }
            }
            return com.rlcmj.worldbackup.progress.ProgressStep.NONE;
        };
        BackupException error = assertThrows(BackupException.class, () -> fixture.restorer().restore(
            fixture.gameDir, fixture.savesDir, "World1", fixture.repo, chain.v3.getId(), progress));
        if (mutation.get() != null) throw mutation.get();
        assertEquals("worldbackup.error.path_escape", error.getTranslationKey());
        assertFalse(Files.exists(fixture.gameDir.resolve("displaced-temporary/level.dat")));
        Path replacement = fixture.gameDir.resolve("worldbackup-tmp/World1-fixed-id");
        assertTrue("cleanup must preserve the replacement directory", Files.isDirectory(replacement));
        assertArrayEquals(bytes("untouched"), Files.readAllBytes(replacement.resolve("canary")));
        assertArrayEquals(bytes("current"), Files.readAllBytes(fixture.world.resolve("current.dat")));
    }

    @Test
    public void restoreMeasuresRealChainOnceAndAvailabilityDoesNotCreateReports() throws Exception {
        Fixture fixture = fixture();
        Chain chain = fixture.chain(false);
        List<RestoreMetrics.Report> reports = new ArrayList<>();
        BackupRestorer restorer = fixture.measuredRestorer(
            new InjectedMoves(InjectedMoves.Failure.NONE), reports::add);
        restorer.validateAvailability(fixture.repo, "World1", chain.v3.getId());
        restorer.validateAvailabilityBatch(fixture.repo, "World1", new CatalogStore().load(fixture.repo));
        assertTrue(reports.isEmpty());
        restorer.restore(fixture.gameDir, fixture.savesDir, "World1", fixture.repo, chain.v3.getId());
        assertEquals(1, reports.size());
        RestoreMetrics.Report report = reports.get(0);
        assertTrue(report.succeeded);
        assertEquals(RestoreMetrics.Status.NOT_RUN, report.phase(RestoreMetrics.Phase.ROLLBACK).status);
        for (RestoreMetrics.Phase phase : RestoreMetrics.Phase.values()) {
            if (phase != RestoreMetrics.Phase.ROLLBACK && phase != RestoreMetrics.Phase.CLEANUP
                    && phase != RestoreMetrics.Phase.RECOVERY_DISCOVERY) {
                assertEquals(phase.toString(), RestoreMetrics.Status.SUCCEEDED, report.phase(phase).status);
            }
        }
        assertEquals(RestoreMetrics.Status.NOT_RUN, report.phase(RestoreMetrics.Phase.CLEANUP).status);
        assertEquals(RestoreMetrics.Status.NOT_RUN, report.phase(RestoreMetrics.Phase.RECOVERY_DISCOVERY).status);
        // All 7 + 8 + 6 historical payload bytes remain checked in both source and rebuild stages.
        assertEquals(21, report.phase(RestoreMetrics.Phase.SOURCE_VALIDATE).counters.readBytes);
        assertEquals(5, report.phase(RestoreMetrics.Phase.SOURCE_VALIDATE).counters.filesRead);
        assertEquals(3, report.phase(RestoreMetrics.Phase.SOURCE_VALIDATE).counters.archiveOpens);
        assertEquals(3, report.phase(RestoreMetrics.Phase.SOURCE_VALIDATE).counters.archivesValidated);
        assertEquals(32, report.phase(RestoreMetrics.Phase.REBUILD).counters.readBytes);
        assertEquals(11, report.phase(RestoreMetrics.Phase.REBUILD).counters.writtenBytes);
        assertEquals(7, report.phase(RestoreMetrics.Phase.REBUILD).counters.filesRead);
        assertEquals(2, report.phase(RestoreMetrics.Phase.REBUILD).counters.filesWritten);
        assertEquals(3, report.phase(RestoreMetrics.Phase.REBUILD).counters.archivesValidated);
        assertEquals(11, report.phase(RestoreMetrics.Phase.VERIFY_TEMP).counters.readBytes);
        assertEquals(2, report.phase(RestoreMetrics.Phase.VERIFY_TEMP).counters.filesRead);
    }

    @Test
    public void corruptHiddenDependencyReportsPartialValidationWithoutProtectingWorld() throws Exception {
        Fixture fixture = fixture();
        Chain chain = fixture.chain(false);
        Files.write(fixture.repo.resolve(chain.v2.getArchiveName()), new byte[] { 1, 2, 3 });
        List<RestoreMetrics.Report> reports = new ArrayList<>();
        BackupException failure = assertThrows(BackupException.class, () -> fixture.measuredRestorer(
            new InjectedMoves(InjectedMoves.Failure.NONE), reports::add).restore(fixture.gameDir,
                fixture.savesDir, "World1", fixture.repo, chain.v3.getId()));
        assertEquals("worldbackup.error.archive_corrupt", failure.getTranslationKey());
        assertEquals(1, reports.size());
        RestoreMetrics.Report report = reports.get(0);
        assertFalse(report.succeeded);
        assertEquals(RestoreMetrics.Status.FAILED, report.phase(RestoreMetrics.Phase.SOURCE_VALIDATE).status);
        assertEquals(7, report.phase(RestoreMetrics.Phase.SOURCE_VALIDATE).counters.readBytes);
        assertEquals(1, report.phase(RestoreMetrics.Phase.SOURCE_VALIDATE).counters.archivesValidated);
        assertEquals(RestoreMetrics.Status.NOT_RUN, report.phase(RestoreMetrics.Phase.PROTECT_ORIGINAL).status);
        assertEquals(RestoreMetrics.Status.NOT_RUN, report.phase(RestoreMetrics.Phase.CLEANUP).status);
        assertArrayEquals(bytes("current"), Files.readAllBytes(fixture.world.resolve("current.dat")));
    }

    @Test
    public void promotionFailureMeasuresRollbackVerificationAndCleanup() throws Exception {
        Fixture fixture = fixture();
        Chain chain = fixture.chain(true);
        List<RestoreMetrics.Report> reports = new ArrayList<>();
        BackupException failure = assertThrows(BackupException.class, () -> fixture.measuredRestorer(
            new InjectedMoves(InjectedMoves.Failure.PROMOTION), reports::add).restore(fixture.gameDir,
                fixture.savesDir, "World1", fixture.repo, chain.v3.getId()));
        assertEquals("worldbackup.error.restore_swap", failure.getTranslationKey());
        assertEquals(1, reports.size());
        RestoreMetrics.Report report = reports.get(0);
        assertEquals(RestoreMetrics.Status.FAILED, report.phase(RestoreMetrics.Phase.PROMOTE).status);
        assertEquals(RestoreMetrics.Status.SUCCEEDED, report.phase(RestoreMetrics.Phase.ROLLBACK).status);
        assertEquals(7, report.phase(RestoreMetrics.Phase.ROLLBACK).counters.readBytes);
        assertEquals(RestoreMetrics.Status.SUCCEEDED, report.phase(RestoreMetrics.Phase.CLEANUP).status);
        assertFalse(Files.exists(fixture.gameDir.resolve("worldbackup-tmp").resolve("World1-fixed-id")));
        assertArrayEquals(bytes("current"), Files.readAllBytes(fixture.world.resolve("current.dat")));
    }

    @Test
    public void failedRollbackRetainsRepeatedRecoveryVerificationAndOriginalArguments() throws Exception {
        Fixture fixture = fixture();
        Chain chain = fixture.chain(true);
        List<RestoreMetrics.Report> reports = new ArrayList<>();
        BackupException failure = assertThrows(BackupException.class, () -> fixture.measuredRestorer(
            new InjectedMoves(InjectedMoves.Failure.PROMOTION_AND_ROLLBACK), reports::add)
            .restore(fixture.gameDir, fixture.savesDir, "World1", fixture.repo, chain.v3.getId()));
        assertEquals("worldbackup.error.restore_rollback", failure.getTranslationKey());
        assertArrayEquals(new Object[] { fixture.gameDir.resolve("worldbackup-tmp")
            .resolve("World1-fixed-id").toString() }, failure.getArguments());
        RestoreMetrics.Report report = reports.get(0);
        assertEquals(RestoreMetrics.Status.FAILED, report.phase(RestoreMetrics.Phase.ROLLBACK).status);
        assertEquals(2, report.phase(RestoreMetrics.Phase.VERIFY_TEMP).attempts.size());
        assertEquals(22, report.phase(RestoreMetrics.Phase.VERIFY_TEMP).counters.readBytes);
        assertEquals(11, report.phase(RestoreMetrics.Phase.RECOVERY_DISCOVERY).counters.readBytes);
        assertEquals(2, report.phase(RestoreMetrics.Phase.RECOVERY_DISCOVERY).counters.filesRead);
        assertEquals(RestoreMetrics.Status.NOT_RUN, report.phase(RestoreMetrics.Phase.CLEANUP).status);
    }

    @Test
    public void recoveryDiscoveryAfterProtectionFailureDoesNotClaimRollbackRan() throws Exception {
        Fixture fixture = fixture();
        Chain chain = fixture.chain(true);
        List<RestoreMetrics.Report> reports = new ArrayList<>();
        BackupException failure = assertThrows(BackupException.class, () -> fixture.measuredRestorer(
            new TamperAfterOriginalMoveOperations(OriginalMoveStage.SAFETY), reports::add)
            .restore(fixture.gameDir, fixture.savesDir, "World1", fixture.repo, chain.v3.getId()));
        assertEquals("worldbackup.error.restore_rollback", failure.getTranslationKey());
        assertArrayEquals(new Object[] { fixture.gameDir.resolve("worldbackup-tmp")
            .resolve("World1-fixed-id").toString() }, failure.getArguments());
        RestoreMetrics.Report report = reports.get(0);
        assertEquals(RestoreMetrics.Status.FAILED, report.phase(RestoreMetrics.Phase.PROTECT_ORIGINAL).status);
        assertEquals(RestoreMetrics.Status.NOT_RUN, report.phase(RestoreMetrics.Phase.ROLLBACK).status);
        assertEquals(RestoreMetrics.Status.NOT_RUN, report.phase(RestoreMetrics.Phase.PROMOTE).status);
        assertEquals(RestoreMetrics.Status.SUCCEEDED, report.phase(RestoreMetrics.Phase.RECOVERY_DISCOVERY).status);
        assertEquals(11, report.phase(RestoreMetrics.Phase.RECOVERY_DISCOVERY).counters.readBytes);
        assertEquals(2, report.phase(RestoreMetrics.Phase.RECOVERY_DISCOVERY).counters.filesRead);
        assertEquals(2, report.phase(RestoreMetrics.Phase.VERIFY_TEMP).attempts.size());
    }

    @Test
    public void recoveryVerificationRetainsSuccessThenFailureWithoutChangingSelectedSafetyPath() throws Exception {
        Fixture fixture = fixture();
        Chain chain = fixture.chain(true);
        List<RestoreMetrics.Report> reports = new ArrayList<>();
        BackupException failure = assertThrows(BackupException.class, () -> fixture.measuredRestorer(
            new RecoveryDamageOperations(fixture, RecoveryDamage.TEMP_DAMAGED), reports::add)
            .restore(fixture.gameDir, fixture.savesDir, "World1", fixture.repo, chain.v3.getId()));
        assertEquals("worldbackup.error.restore_rollback", failure.getTranslationKey());
        assertArrayEquals(new Object[] { fixture.gameDir.resolve("restore-safety")
            .resolve("World1-20261009-010203-004").toString() }, failure.getArguments());
        RestoreMetrics.PhaseReport verification = reports.get(0).phase(RestoreMetrics.Phase.VERIFY_TEMP);
        assertEquals(2, verification.attempts.size());
        assertEquals(RestoreMetrics.Status.SUCCEEDED, verification.attempts.get(0).status);
        assertEquals(RestoreMetrics.Status.FAILED, verification.attempts.get(1).status);
        assertEquals(RestoreMetrics.Status.FAILED, verification.status);
        assertEquals(23, verification.counters.readBytes);
        assertEquals(19, reports.get(0).phase(RestoreMetrics.Phase.RECOVERY_DISCOVERY).counters.readBytes);
        assertEquals(3, reports.get(0).phase(RestoreMetrics.Phase.RECOVERY_DISCOVERY).counters.filesRead);
    }

    @Test
    public void absentOriginalSkipsProtectionAndReportsOnlyActualFinalHashReads() throws Exception {
        Fixture fixture = fixture(false);
        Chain chain = fixture.chain(true);
        List<RestoreMetrics.Report> reports = new ArrayList<>();
        fixture.measuredRestorer(new InjectedMoves(InjectedMoves.Failure.NONE), reports::add)
            .restore(fixture.gameDir, fixture.savesDir, "World1", fixture.repo, chain.v3.getId());
        assertEquals(RestoreMetrics.Status.NOT_RUN,
            reports.get(0).phase(RestoreMetrics.Phase.PROTECT_ORIGINAL).status);
        assertEquals(-1, reports.get(0).phase(RestoreMetrics.Phase.PROTECT_ORIGINAL).counters.readBytes);
        assertEquals(11, reports.get(0).phase(RestoreMetrics.Phase.VERIFY_FINAL).counters.readBytes);
        assertEquals(2, reports.get(0).phase(RestoreMetrics.Phase.VERIFY_FINAL).counters.filesRead);
    }

    @Test
    public void preparationPreconditionFailureStillPublishesExactlyOneFailedReport() throws Exception {
        Fixture fixture = fixture();
        List<RestoreMetrics.Report> reports = new ArrayList<>();
        assertThrows(NullPointerException.class, () -> fixture.measuredRestorer(
            new InjectedMoves(InjectedMoves.Failure.NONE), reports::add)
            .restore(null, fixture.savesDir, "World1", fixture.repo, "v1"));
        assertEquals(1, reports.size());
        assertFalse(reports.get(0).succeeded);
        assertEquals(RestoreMetrics.Status.FAILED, reports.get(0).phase(RestoreMetrics.Phase.PREPARE).status);
        assertEquals(RestoreMetrics.Status.NOT_RUN,
            reports.get(0).phase(RestoreMetrics.Phase.SOURCE_VALIDATE).status);
    }

    @Test
    public void brokenMeasurementFactoryCannotPreventRestoreOrReplaceOriginalFailure() throws Exception {
        for (InjectedMoves.Failure mode : Arrays.asList(InjectedMoves.Failure.NONE,
                InjectedMoves.Failure.PROMOTION_AND_ROLLBACK)) {
            Fixture fixture = fixture();
            Chain chain = fixture.chain(true);
            BackupRestorer restorer = new BackupRestorer(new ArchiveStore(), new CatalogStore(),
                new InjectedMoves(mode), () -> RESTORE_TIME, () -> "fixed-id",
                () -> { throw new AssertionError("diagnostic factory"); });
            if (mode == InjectedMoves.Failure.NONE) {
                restorer.restore(fixture.gameDir, fixture.savesDir, "World1", fixture.repo, chain.v3.getId());
                assertArrayEquals(bytes("newest"), Files.readAllBytes(fixture.world.resolve("level.dat")));
            } else {
                BackupException failure = assertThrows(BackupException.class, () -> restorer.restore(
                    fixture.gameDir, fixture.savesDir, "World1", fixture.repo, chain.v3.getId()));
                assertEquals("worldbackup.error.restore_rollback", failure.getTranslationKey());
                assertArrayEquals(new Object[] { fixture.gameDir.resolve("worldbackup-tmp")
                    .resolve("World1-fixed-id").toString() }, failure.getArguments());
            }
        }
    }

    @Test
    public void measurementObserverFailuresCannotChangeSuccessOrRecoveryFailure() throws Exception {
        for (InjectedMoves.Failure mode : Arrays.asList(InjectedMoves.Failure.NONE,
                InjectedMoves.Failure.PROMOTION, InjectedMoves.Failure.PROMOTION_AND_ROLLBACK)) {
            Fixture fixture = fixture();
            Chain chain = fixture.chain(true);
            int[] reports = { 0 };
            RestoreMetrics.Observer broken = new RestoreMetrics.Observer() {
                @Override public void phaseFinished(RestoreMetrics.Phase phase,
                        RestoreMetrics.AttemptReport report) { throw new AssertionError("observer before/during promotion"); }
                @Override public void finished(RestoreMetrics.Report report) {
                    reports[0]++; throw new AssertionError("observer after publication");
                }
            };
            BackupRestorer restorer = fixture.measuredRestorer(new InjectedMoves(mode), broken);
            if (mode == InjectedMoves.Failure.NONE) {
                assertEquals(fixture.world, restorer.restore(fixture.gameDir, fixture.savesDir,
                    "World1", fixture.repo, chain.v3.getId()));
                assertArrayEquals(bytes("newest"), Files.readAllBytes(fixture.world.resolve("level.dat")));
            } else {
                BackupException failure = assertThrows(BackupException.class, () -> restorer.restore(
                    fixture.gameDir, fixture.savesDir, "World1", fixture.repo, chain.v3.getId()));
                assertEquals(mode == InjectedMoves.Failure.PROMOTION
                    ? "worldbackup.error.restore_swap" : "worldbackup.error.restore_rollback",
                    failure.getTranslationKey());
                assertArrayEquals(mode == InjectedMoves.Failure.PROMOTION ? new Object[0]
                    : new Object[] { fixture.gameDir.resolve("worldbackup-tmp")
                        .resolve("World1-fixed-id").toString() }, failure.getArguments());
            }
            assertEquals(1, reports[0]);
        }
    }

    @Test
    public void restoresBaseAndTwoDeltasAndPreservesOriginalAsSafetyCopy() throws Exception {
        Fixture fixture = fixture();
        Chain chain = fixture.chain(true);

        Path restored = fixture.restorer().restore(fixture.gameDir, fixture.savesDir,
            "World1", fixture.repo, chain.v3.getId());

        assertArrayEquals(bytes("newest"), Files.readAllBytes(restored.resolve("level.dat")));
        assertArrayEquals(bytes("added"), Files.readAllBytes(restored.resolve("added.dat")));
        assertFalse(Files.exists(restored.resolve("deleted.dat")));
        Path safety = fixture.gameDir.resolve("restore-safety")
            .resolve("World1-20261009-010203-004");
        assertArrayEquals(bytes("current"), Files.readAllBytes(safety.resolve("current.dat")));
        assertFalse(Files.exists(fixture.gameDir.resolve("worldbackup-tmp")
            .resolve("World1-fixed-id")));
    }

    @Test
    public void availabilityValidationReadsEntireDependencyChainWithoutChangingWorld()
            throws Exception {
        Fixture fixture = fixture();
        Chain chain = fixture.chain(true);
        byte[] before = Files.readAllBytes(fixture.world.resolve("current.dat"));

        fixture.restorer().validateAvailability(fixture.repo, "World1", chain.v3.getId());

        assertArrayEquals(before, Files.readAllBytes(fixture.world.resolve("current.dat")));
        Files.write(fixture.repo.resolve(chain.v2.getArchiveName()), new byte[] { 1, 2, 3 });
        BackupException error = assertThrows(BackupException.class,
            () -> fixture.restorer().validateAvailability(
                fixture.repo, "World1", chain.v3.getId()));
        assertEquals("worldbackup.error.archive_corrupt", error.getTranslationKey());
    }

    @Test
    public void batchAvailabilityValidatesSharedBaseArchiveOnlyOnce() throws Exception {
        Fixture fixture = fixture();
        Chain chain = fixture.chain(true);
        BackupCatalog catalog = new CatalogStore().load(fixture.repo);

        BackupRestorer.AvailabilityReport report = fixture.restorer()
            .validateAvailabilityBatch(fixture.repo, "World1", catalog);

        assertEquals(3, report.getValidatedArchiveCount());
        assertEquals(null, report.getErrorKey(chain.v1.getId()));
        assertEquals(null, report.getErrorKey(chain.v3.getId()));
    }

    @Test
    public void batchAvailabilityPropagatesCancellationInsteadOfMarkingArchiveUnavailable()
            throws Exception {
        Fixture fixture = fixture();
        fixture.chain(true);
        BackupCatalog catalog = new CatalogStore().load(fixture.repo);
        BackupCancellation cancellation = new BackupCancellation();
        cancellation.cancel();

        BackupException failure = assertThrows(BackupException.class,
            () -> fixture.restorer().validateAvailabilityBatch(
                fixture.repo, "World1", catalog, cancellation));

        assertEquals("worldbackup.error.cancelled", failure.getTranslationKey());
    }

    @Test
    public void batchAvailabilityHonorsCancellationForEmptyCatalog() throws Exception {
        Fixture fixture = fixture();
        BackupCatalog catalog = BackupCatalog.empty("World1", "World One");
        new CatalogStore().save(fixture.repo, catalog);
        BackupCancellation cancellation = new BackupCancellation();
        cancellation.cancel();

        BackupException failure = assertThrows(BackupException.class,
            () -> fixture.restorer().validateAvailabilityBatch(
                fixture.repo, "World1", catalog, cancellation));

        assertEquals("worldbackup.error.cancelled", failure.getTranslationKey());
    }

    @Test
    public void progressiveAvailabilityChecksNewestFirstThenIdWithoutReorderingCatalog()
            throws Exception {
        Fixture fixture = fixture();
        SnapshotManifest snapshot = manifest("level.dat", "value");
        List<BackupVersion> versions = new ArrayList<>();
        for (String id : Arrays.asList("old", "z-new", "a-new")) {
            fixture.archive(id + ".zip", snapshot, Collections.singletonList("level.dat"),
                Collections.emptyList());
            versions.add(BackupVersion.full(id, "old".equals(id) ? 10L : 20L,
                BackupTrigger.MANUAL, id + ".zip", 0L, 0L, 0L, snapshot));
        }
        fixture.saveCatalog(versions.toArray(new BackupVersion[0]));
        BackupCatalog catalog = new CatalogStore().load(fixture.repo);
        List<String> completed = new ArrayList<>();

        BackupRestorer.AvailabilityReport report = progressive(fixture.restorer(), fixture,
            catalog, new BackupCancellation(), result -> {
                assertTrue(result.isAvailable());
                assertEquals(null, result.getErrorKey());
                completed.add(result.getVersionId());
            });

        assertEquals(Arrays.asList("a-new", "z-new", "old"), completed);
        assertEquals(versions, catalog.getVersions());
        assertEquals(3, report.getValidatedArchiveCount());
        assertTrue(report.getErrorKeys().isEmpty());
    }

    @Test
    public void legacyBatchKeepsCatalogReadOrderWhileProgressiveChecksNewestFirst()
            throws Exception {
        Fixture fixture = fixture();
        SnapshotManifest snapshot = manifest("level.dat", "value");
        List<BackupVersion> versions = new ArrayList<>();
        for (String id : Arrays.asList("old", "z-new", "a-new")) {
            fixture.archive(id + ".zip", snapshot, Collections.singletonList("level.dat"),
                Collections.emptyList());
            versions.add(BackupVersion.full(id, "old".equals(id) ? 10L : 20L,
                BackupTrigger.MANUAL, id + ".zip", 0L, 0L, 0L, snapshot));
        }
        fixture.saveCatalog(versions.toArray(new BackupVersion[0]));
        BackupCatalog catalog = new CatalogStore().load(fixture.repo);
        List<String> progressiveReads = new ArrayList<>();
        List<String> legacyReads = new ArrayList<>();

        progressive(countingRestorer(new HashMap<>(), archive ->
            progressiveReads.add(archive.getFileName().toString())), fixture,
            catalog, new BackupCancellation(), result -> { });
        countingRestorer(new HashMap<>(), archive ->
            legacyReads.add(archive.getFileName().toString()))
            .validateAvailabilityBatch(fixture.repo, "World1", catalog);

        assertEquals(Arrays.asList("a-new.zip", "z-new.zip", "old.zip"), progressiveReads);
        assertEquals(Arrays.asList("old.zip", "z-new.zip", "a-new.zip"), legacyReads);
    }

    @Test
    public void progressiveAvailabilityIncludesHiddenDependenciesAndContinuesAfterFailure()
            throws Exception {
        Fixture fixture = fixture();
        Chain chain = fixture.chain(false);
        Files.write(fixture.repo.resolve(chain.v2.getArchiveName()), new byte[] { 1, 2, 3 });
        BackupVersion independent = BackupVersion.full("independent", 0L,
            BackupTrigger.MANUAL, chain.v1.getArchiveName(), 0L, 0L, 0L,
            chain.v1.getManifest());
        fixture.saveCatalog(chain.v1, chain.v2, chain.v3, independent);
        BackupCatalog catalog = new CatalogStore().load(fixture.repo);
        List<AvailabilityResult> results = new ArrayList<>();

        BackupRestorer.AvailabilityReport report = progressive(fixture.restorer(), fixture,
            catalog, new BackupCancellation(), results::add);
        BackupRestorer.AvailabilityReport batch = fixture.restorer()
            .validateAvailabilityBatch(fixture.repo, "World1", catalog);

        assertEquals(2, results.size());
        assertEquals("v3", results.get(0).getVersionId());
        assertFalse(results.get(0).isAvailable());
        assertEquals("worldbackup.error.archive_corrupt", results.get(0).getErrorKey());
        assertArrayEquals(new Object[] {chain.v2.getArchiveName()}, results.get(0).getErrorArguments());
        BackupException failure = assertThrows(BackupException.class, () ->
            fixture.restorer().validateAvailability(fixture.repo, "World1", "v3"));
        assertArrayEquals(new Object[] {chain.v2.getArchiveName()}, failure.getArguments());
        assertTrue(failure.getCause() instanceof BackupException);
        assertEquals("independent", results.get(1).getVersionId());
        assertTrue(results.get(1).isAvailable());
        assertEquals(batch.getErrorKeys(), report.getErrorKeys());
        assertEquals(batch.getValidatedArchiveCount(), report.getValidatedArchiveCount());
        assertEquals(2, report.getValidatedArchiveCount());
    }

    @Test
    public void availabilityDistinguishesMissingArchiveFromMissingIndexDependency()
            throws Exception {
        Fixture fixture = fixture();
        Chain chain = fixture.chain(false);
        Files.delete(fixture.repo.resolve(chain.v2.getArchiveName()));
        BackupVersion independent = BackupVersion.full("independent", 0L,
            BackupTrigger.MANUAL, chain.v1.getArchiveName(), 0L, 0L, 0L,
            chain.v1.getManifest());
        BackupVersion missingEntry = version("unknown-parent", BackupMode.INCREMENTAL,
            "unresolved.zip", "missing-version", "v1", true,
            chain.v3.getManifest(), chain.v3.getChangedPaths(), chain.v3.getDeletedPaths());
        fixture.saveCatalog(chain.v1, chain.v2, chain.v3, independent, missingEntry);
        List<AvailabilityResult> results = new ArrayList<>();

        BackupRestorer.AvailabilityReport report = progressive(fixture.restorer(), fixture,
            new CatalogStore().load(fixture.repo), new BackupCancellation(), results::add);

        AvailabilityResult missingArchive = report.getFailure("v3");
        assertEquals("worldbackup.error.archive_missing_named", missingArchive.getErrorKey());
        assertArrayEquals(new Object[] {chain.v2.getArchiveName()},
            missingArchive.getErrorArguments());
        assertTrue(missingArchive.getFailure().getCause() instanceof java.nio.file.NoSuchFileException);
        AvailabilityResult unresolved = report.getFailure("unknown-parent");
        assertEquals("worldbackup.error.dependency_missing", unresolved.getErrorKey());
        assertArrayEquals(new Object[] {"missing-version"}, unresolved.getErrorArguments());
        assertTrue(results.stream().anyMatch(result -> result.getVersionId().equals("independent")
            && result.isAvailable()));
    }

    @Test
    public void progressiveAvailabilityPublishesOnlyAfterEntireTargetChainWasChecked()
            throws Exception {
        Fixture fixture = fixture();
        Chain chain = fixture.chain(false);
        Files.delete(fixture.repo.resolve(chain.v3.getArchiveName()));
        List<AvailabilityResult> results = new ArrayList<>();

        progressive(fixture.restorer(), fixture, new CatalogStore().load(fixture.repo),
            new BackupCancellation(), results::add);

        assertEquals(1, results.size());
        assertEquals("v3", results.get(0).getVersionId());
        assertFalse(results.get(0).isAvailable());
        assertNotNull(results.get(0).getErrorKey());
    }

    @Test
    public void progressiveAvailabilityAcceptsNoVisibleTargets() throws Exception {
        Fixture fixture = fixture();
        BackupCatalog catalog = BackupCatalog.empty("World1", "World One");
        new CatalogStore().save(fixture.repo, catalog);
        List<AvailabilityResult> results = new ArrayList<>();

        BackupRestorer.AvailabilityReport report = progressive(fixture.restorer(), fixture,
            catalog, new BackupCancellation(), results::add);

        assertTrue(results.isEmpty());
        assertTrue(report.getErrorKeys().isEmpty());
        assertEquals(0, report.getValidatedArchiveCount());
    }

    @Test
    public void progressiveAvailabilityHonorsCancellationBeforeEmptyTargets() throws Exception {
        Fixture fixture = fixture();
        BackupCatalog catalog = BackupCatalog.empty("World1", "World One");
        new CatalogStore().save(fixture.repo, catalog);
        BackupCancellation cancellation = new BackupCancellation();
        cancellation.cancel();
        List<AvailabilityResult> results = new ArrayList<>();

        BackupException failure = assertThrows(BackupException.class,
            () -> progressive(fixture.restorer(), fixture, catalog, cancellation, results::add));

        assertEquals("worldbackup.error.cancelled", failure.getTranslationKey());
        assertTrue(results.isEmpty());
    }

    @Test
    public void progressiveAvailabilityPropagatesCancellationFromCompletedCallback()
            throws Exception {
        Fixture fixture = fixture();
        fixture.chain(true);
        BackupCatalog catalog = new CatalogStore().load(fixture.repo);
        BackupCancellation cancellation = new BackupCancellation();
        List<String> completed = new ArrayList<>();

        BackupException failure = assertThrows(BackupException.class,
            () -> progressive(fixture.restorer(), fixture, catalog, cancellation, result -> {
                completed.add(result.getVersionId());
                cancellation.cancel();
            }));

        assertEquals("worldbackup.error.cancelled", failure.getTranslationKey());
        assertEquals(Collections.singletonList("v1"), completed);
    }

    @Test
    public void progressiveAvailabilityReadsActualSharedArchivesOnce() throws Exception {
        Fixture fixture = fixture();
        fixture.chain(true);
        Map<String, Integer> reads = new HashMap<>();
        BackupRestorer restorer = countingRestorer(reads, archive -> { });
        List<AvailabilityResult> completed = new ArrayList<>();

        progressive(restorer, fixture, new CatalogStore().load(fixture.repo),
            new BackupCancellation(), completed::add);

        assertEquals(2, completed.size());
        assertEquals(3, reads.size());
        for (Integer count : reads.values()) assertEquals(Integer.valueOf(1), count);
    }

    @Test
    public void restoreRechecksHiddenDependencyAfterSuccessfulProgressiveAvailability()
            throws Exception {
        Fixture fixture = fixture();
        Chain chain = fixture.chain(false);
        byte[] original = Files.readAllBytes(fixture.world.resolve("current.dat"));
        BackupRestorer restorer = fixture.restorer();
        List<AvailabilityResult> completed = new ArrayList<>();

        BackupRestorer.AvailabilityReport report = progressive(restorer, fixture,
            new CatalogStore().load(fixture.repo), new BackupCancellation(), completed::add);

        assertEquals(3, report.getValidatedArchiveCount());
        assertTrue(report.getErrorKeys().isEmpty());
        assertEquals(1, completed.size());
        assertEquals(chain.v3.getId(), completed.get(0).getVersionId());
        assertTrue(completed.get(0).isAvailable());
        assertEquals(null, completed.get(0).getErrorKey());
        assertFalse(chain.v2.isVisible());
        Files.write(fixture.repo.resolve(chain.v2.getArchiveName()), new byte[] { 1, 2, 3 });

        BackupException failure = assertThrows(BackupException.class,
            () -> restorer.restore(fixture.gameDir, fixture.savesDir,
                "World1", fixture.repo, chain.v3.getId()));

        assertEquals("worldbackup.error.archive_corrupt", failure.getTranslationKey());
        assertArrayEquals(original, Files.readAllBytes(fixture.world.resolve("current.dat")));
        assertFalse(Files.exists(fixture.gameDir.resolve("restore-safety"),
            LinkOption.NOFOLLOW_LINKS));
        assertFalse(Files.exists(fixture.gameDir.resolve("worldbackup-tmp"),
            LinkOption.NOFOLLOW_LINKS));
    }

    @Test
    public void progressiveAvailabilityCachesCorruptHiddenAncestorAcrossVisibleTargets()
            throws Exception {
        Fixture fixture = fixture();
        Chain chain = fixture.chain(false);
        BackupVersion visibleV2 = version("v2", BackupMode.INCREMENTAL, "v2.zip", "v1", "v1",
            true, chain.v2.getManifest(), chain.v2.getChangedPaths(), chain.v2.getDeletedPaths());
        fixture.saveCatalog(chain.v1, visibleV2, chain.v3);
        Files.write(fixture.repo.resolve("v1.zip"), new byte[] { 1, 2, 3 });
        Map<String, Integer> reads = new HashMap<>();
        List<AvailabilityResult> results = new ArrayList<>();

        BackupRestorer.AvailabilityReport report = progressive(
            countingRestorer(reads, archive -> { }), fixture,
            new CatalogStore().load(fixture.repo), new BackupCancellation(), results::add);

        assertEquals(Collections.singletonMap("v1.zip", 1), reads);
        assertEquals(2, results.size());
        for (AvailabilityResult result : results) {
            assertFalse(result.isAvailable());
            assertEquals("worldbackup.error.archive_corrupt", result.getErrorKey());
        }
        assertEquals(1, report.getValidatedArchiveCount());
        assertEquals(2, report.getErrorKeys().size());
    }

    @Test
    public void progressiveAvailabilityDoesNotPublishIfCancelledAfterLastArchiveRead()
            throws Exception {
        Fixture fixture = fixture();
        fixture.chain(false);
        Map<String, Integer> reads = new HashMap<>();
        BackupCancellation cancellation = new BackupCancellation();
        BackupRestorer restorer = countingRestorer(reads, archive -> {
            if ("v3.zip".equals(archive.getFileName().toString())) cancellation.cancel();
        });
        List<AvailabilityResult> completed = new ArrayList<>();
        BackupCatalog catalog = new CatalogStore().load(fixture.repo);

        BackupException failure = assertThrows(BackupException.class,
            () -> progressive(restorer, fixture, catalog, cancellation, completed::add));

        assertEquals("worldbackup.error.cancelled", failure.getTranslationKey());
        assertEquals(3, reads.size());
        assertTrue(completed.isEmpty());
    }

    @Test
    public void availabilityResultsOfferExplicitPublicSuccessAndFailureFactories()
            throws Exception {
        Class<?> resultType = AvailabilityResult.class;
        AvailabilityResult success = AvailabilityResult.success("ready");
        AvailabilityResult failure = AvailabilityResult.failure("broken",
            "worldbackup.error.archive_corrupt");

        assertEquals("ready", success.getVersionId());
        assertTrue(success.isAvailable());
        assertEquals(null, success.getErrorKey());
        assertEquals("broken", failure.getVersionId());
        assertFalse(failure.isAvailable());
        assertEquals("worldbackup.error.archive_corrupt", failure.getErrorKey());
        assertTrue(java.lang.reflect.Modifier.isFinal(resultType.getModifiers()));
        for (java.lang.reflect.Field field : resultType.getDeclaredFields()) {
            assertTrue(java.lang.reflect.Modifier.isPrivate(field.getModifiers()));
            assertTrue(java.lang.reflect.Modifier.isFinal(field.getModifiers()));
        }
    }

    private static BackupRestorer countingRestorer(Map<String, Integer> reads,
            Consumer<Path> afterRead) throws Exception {
        ArchiveStore archives = new ArchiveStore();
        return new BackupRestorer(archives, new CatalogStore(),
            new InjectedMoves(InjectedMoves.Failure.NONE), () -> RESTORE_TIME,
            () -> "fixed-id", (archive, cancellation) -> {
                String name = archive.getFileName().toString();
                reads.put(name, reads.getOrDefault(name, 0) + 1);
                ArchiveStore.ArchiveDescription description = archives.readDescription(
                    archive, cancellation);
                afterRead.accept(archive);
                return description;
            });
    }

    private static BackupRestorer.AvailabilityReport progressive(BackupRestorer restorer,
            Fixture fixture, BackupCatalog catalog, BackupCancellation cancellation,
            Consumer<AvailabilityResult> completed) throws Exception {
        return restorer.validateAvailabilityProgressively(fixture.repo, "World1", catalog,
            cancellation, ProgressSink.NONE, completed);
    }

    @Test
    public void restoresAnOlderTargetUsingHiddenDependenciesInsteadOfLatestVersion()
            throws Exception {
        Fixture fixture = fixture();
        Chain chain = fixture.chain(false);
        BackupVersion visibleV2 = version("v2", BackupMode.INCREMENTAL, "v2.zip", "v1", "v1",
            true, chain.v2.getManifest(), chain.v2.getChangedPaths(), chain.v2.getDeletedPaths());
        SnapshotManifest v4Manifest = manifest("level.dat", "future");
        fixture.archive("v4.zip", v4Manifest, Collections.singletonList("level.dat"),
            Collections.<String>emptyList());
        BackupVersion v4 = version("v4", BackupMode.INCREMENTAL, "v4.zip", "v3", "v1",
            true, v4Manifest, Collections.singletonList("level.dat"),
            Collections.<String>emptyList());
        fixture.saveCatalog(chain.v1, visibleV2, chain.v3, v4);

        Path restored = fixture.restorer().restore(fixture.gameDir, fixture.savesDir,
            "World1", fixture.repo, "v2");

        assertArrayEquals(bytes("new"), Files.readAllBytes(restored.resolve("level.dat")));
        assertArrayEquals(bytes("added"), Files.readAllBytes(restored.resolve("added.dat")));
    }

    @Test
    public void refusesHiddenVersionAsRestoreTarget() throws Exception {
        Fixture fixture = fixture();
        Chain chain = fixture.chain(false);

        BackupException error = assertThrows(BackupException.class,
            () -> fixture.restorer().restore(fixture.gameDir, fixture.savesDir,
                "World1", fixture.repo, chain.v2.getId()));

        assertEquals("worldbackup.error.restore_chain", error.getTranslationKey());
        assertArrayEquals(bytes("current"), Files.readAllBytes(
            fixture.world.resolve("current.dat")));
    }

    @Test
    public void restoresWhenWorldDoesNotExistWithoutCreatingSafetyCopy() throws Exception {
        Fixture fixture = fixture(false);
        Chain chain = fixture.chain(true);

        Path restored = fixture.restorer().restore(fixture.gameDir, fixture.savesDir,
            "World1", fixture.repo, chain.v1.getId());

        assertArrayEquals(bytes("old"), Files.readAllBytes(restored.resolve("level.dat")));
        assertFalse(Files.exists(fixture.gameDir.resolve("restore-safety")));
    }

    @Test
    public void rejectsMissingParentCycleAndIncompatibleChainBeforeMovingWorld()
            throws Exception {
        for (String defect : Arrays.asList("missing", "cycle", "wrong-world")) {
            Fixture fixture = fixture();
            SnapshotManifest state = manifest("level.dat", "value");
            fixture.archive("delta.zip", state, Collections.singletonList("level.dat"),
                Collections.<String>emptyList());
            BackupVersion target;
            BackupCatalog catalog;
            if ("wrong-world".equals(defect)) {
                target = version("target", BackupMode.FULL, "delta.zip", null, null, true,
                    state, Collections.<String>emptyList(), Collections.<String>emptyList());
                catalog = BackupCatalog.empty("OtherWorld", "Other World");
            } else {
                String parent = "missing".equals(defect) ? "absent" : "target";
                target = version("target", BackupMode.INCREMENTAL, "delta.zip", parent, "target",
                    true, state, Collections.singletonList("level.dat"),
                    Collections.<String>emptyList());
                catalog = BackupCatalog.empty("World1", "World One");
            }
            catalog.add(target);
            new CatalogStore().save(fixture.repo, catalog);

            BackupException error = assertThrows(BackupException.class,
                () -> fixture.restorer().restore(fixture.gameDir, fixture.savesDir,
                    "World1", fixture.repo, "target"));

            assertTrue(error.getTranslationKey().startsWith("worldbackup.error."));
            assertArrayEquals(bytes("current"), Files.readAllBytes(
                fixture.world.resolve("current.dat")));
            assertFalse(Files.exists(fixture.gameDir.resolve("restore-safety")));
        }
    }

    @Test
    public void rejectsIncrementalChainWhoseBaseIdentifierDoesNotMatch() throws Exception {
        Fixture fixture = fixture();
        SnapshotManifest state = manifest("level.dat", "value");
        fixture.archive("base.zip", state, Collections.singletonList("level.dat"),
            Collections.<String>emptyList());
        fixture.archive("delta.zip", state, Collections.<String>emptyList(),
            Collections.<String>emptyList());
        BackupVersion base = version("base", BackupMode.FULL, "base.zip", null, null, false,
            state, Collections.<String>emptyList(), Collections.<String>emptyList());
        BackupVersion target = version("target", BackupMode.INCREMENTAL, "delta.zip", "base",
            "different-base", true, state, Collections.<String>emptyList(),
            Collections.<String>emptyList());
        fixture.saveCatalog(base, target);

        BackupException error = assertThrows(BackupException.class,
            () -> fixture.restorer().restore(fixture.gameDir, fixture.savesDir,
                "World1", fixture.repo, "target"));

        assertEquals("worldbackup.error.dependency_missing", error.getTranslationKey());
        assertArrayEquals(new Object[] {"different-base"}, error.getArguments());
        assertArrayEquals(bytes("current"), Files.readAllBytes(
            fixture.world.resolve("current.dat")));
    }

    @Test
    public void rejectsCorruptArchiveAndMissingDeltaPayloadBeforeMovingWorld()
            throws Exception {
        Fixture corrupt = fixture();
        Chain corruptChain = corrupt.chain(true);
        Path archive = corrupt.repo.resolve(corruptChain.v2.getArchiveName());
        byte[] encoded = Files.readAllBytes(archive);
        Files.write(archive, Arrays.copyOf(encoded, encoded.length / 2));

        BackupException corruptError = assertThrows(BackupException.class,
            () -> corrupt.restorer().restore(corrupt.gameDir, corrupt.savesDir,
                "World1", corrupt.repo, "v3"));
        assertEquals("worldbackup.error.archive_corrupt", corruptError.getTranslationKey());
        assertArrayEquals(new Object[] {corruptChain.v2.getArchiveName()},
            corruptError.getArguments());
        assertArrayEquals(bytes("current"), Files.readAllBytes(
            corrupt.world.resolve("current.dat")));

        Fixture mismatch = fixture();
        Chain mismatchChain = mismatch.chain(true);
        Files.delete(mismatch.repo.resolve("v3.zip"));
        mismatch.archive("v3.zip", mismatchChain.v3.getManifest(),
            Collections.<String>emptyList(), Collections.<String>emptyList());

        BackupException mismatchError = assertThrows(BackupException.class,
            () -> mismatch.restorer().restore(mismatch.gameDir, mismatch.savesDir,
                "World1", mismatch.repo, "v3"));
        assertEquals("worldbackup.error.restore_chain", mismatchError.getTranslationKey());
        assertArrayEquals(bytes("current"), Files.readAllBytes(
            mismatch.world.resolve("current.dat")));
    }

    @Test
    public void rejectsArchiveAndCatalogDeltaMetadataMismatchEvenIfFinalFilesMatch()
            throws Exception {
        Fixture fixture = fixture();
        SnapshotManifest state = manifest("level.dat", "value");
        fixture.archive("base.zip", state, Collections.singletonList("level.dat"),
            Collections.<String>emptyList());
        fixture.archive("delta.zip", state, Collections.<String>emptyList(),
            Collections.<String>emptyList());
        BackupVersion base = version("base", BackupMode.FULL, "base.zip", null, null, false,
            state, Collections.<String>emptyList(), Collections.<String>emptyList());
        BackupVersion inconsistent = version("target", BackupMode.INCREMENTAL, "delta.zip",
            "base", "base", true, state, Collections.<String>emptyList(),
            Collections.singletonList("ghost.dat"));
        fixture.saveCatalog(base, inconsistent);

        BackupException error = assertThrows(BackupException.class,
            () -> fixture.restorer().restore(fixture.gameDir, fixture.savesDir,
                "World1", fixture.repo, "target"));

        assertEquals("worldbackup.error.restore_chain", error.getTranslationKey());
        assertArrayEquals(bytes("current"), Files.readAllBytes(
            fixture.world.resolve("current.dat")));
    }

    @Test
    public void restoresIndependentOverwriteVersion() throws Exception {
        Fixture fixture = fixture(false);
        SnapshotManifest state = manifest("level.dat", "value");
        fixture.archive("latest.zip", state, Collections.singletonList("level.dat"),
            Collections.<String>emptyList());
        BackupVersion overwrite = version("latest", BackupMode.OVERWRITE, "latest.zip", null,
            null, true, state, Collections.<String>emptyList(),
            Collections.<String>emptyList());
        fixture.saveCatalog(overwrite);

        Path restored = fixture.restorer().restore(fixture.gameDir, fixture.savesDir,
            "World1", fixture.repo, "latest");

        assertArrayEquals(bytes("value"), Files.readAllBytes(restored.resolve("level.dat")));
    }

    @Test
    public void refusesUnsafeDeletionAndCatalogArchivePaths() throws Exception {
        Fixture fixture = fixture();
        Chain chain = fixture.chain(true);
        Path index = fixture.repo.resolve("index.json");
        String json = new String(Files.readAllBytes(index), StandardCharsets.UTF_8);
        Files.write(index, json.replace("\"deleted.dat\"", "\"../outside.dat\"")
            .getBytes(StandardCharsets.UTF_8));

        BackupException deletion = assertThrows(BackupException.class,
            () -> fixture.restorer().restore(fixture.gameDir, fixture.savesDir,
                "World1", fixture.repo, chain.v3.getId()));
        assertEquals("worldbackup.error.catalog_corrupt", deletion.getTranslationKey());
        assertArrayEquals(bytes("outside"), Files.readAllBytes(
            fixture.gameDir.resolve("outside.dat")));

        Fixture archivePath = fixture();
        Chain safe = archivePath.chain(true);
        Path archiveIndex = archivePath.repo.resolve("index.json");
        String archiveJson = new String(Files.readAllBytes(archiveIndex), StandardCharsets.UTF_8);
        Files.write(archiveIndex, archiveJson.replace("v3.zip", "../v3.zip")
            .getBytes(StandardCharsets.UTF_8));
        BackupException escaped = assertThrows(BackupException.class,
            () -> archivePath.restorer().restore(archivePath.gameDir, archivePath.savesDir,
                "World1", archivePath.repo, safe.v3.getId()));
        assertEquals("worldbackup.error.catalog_corrupt", escaped.getTranslationKey());
    }

    @Test
    public void rejectsRepositoryAndArchiveSymbolicLinks() throws Exception {
        Fixture repositoryFixture = fixture();
        Chain chain = repositoryFixture.chain(true);
        Path repositoryLink = repositoryFixture.gameDir.resolve("repo-link");
        try {
            Files.createSymbolicLink(repositoryLink, repositoryFixture.repo);
        } catch (IOException | UnsupportedOperationException | SecurityException unavailable) {
            Assume.assumeNoException("Symbolic links are unavailable", unavailable);
        }

        BackupException repositoryError = assertThrows(BackupException.class,
            () -> repositoryFixture.restorer().restore(repositoryFixture.gameDir,
                repositoryFixture.savesDir, "World1", repositoryLink, chain.v3.getId()));
        assertEquals("worldbackup.error.path_escape", repositoryError.getTranslationKey());

        Fixture archiveFixture = fixture();
        Chain archiveChain = archiveFixture.chain(true);
        Path outside = temp.newFile("outside-archive.zip").toPath();
        Files.copy(archiveFixture.repo.resolve("v3.zip"), outside,
            StandardCopyOption.REPLACE_EXISTING);
        Files.delete(archiveFixture.repo.resolve("v3.zip"));
        Files.createSymbolicLink(archiveFixture.repo.resolve("v3.zip"), outside);

        BackupException archiveError = assertThrows(BackupException.class,
            () -> archiveFixture.restorer().restore(archiveFixture.gameDir,
                archiveFixture.savesDir, "World1", archiveFixture.repo,
                archiveChain.v3.getId()));
        assertEquals("worldbackup.error.path_escape", archiveError.getTranslationKey());
    }

    @Test
    public void rejectsCatalogSymbolicLinkPointingOutsideRepository() throws Exception {
        Fixture fixture = fixture();
        Chain chain = fixture.chain(true);
        Path index = fixture.repo.resolve("index.json");
        Path outside = fixture.gameDir.resolve("outside-index.json");
        Files.copy(index, outside, StandardCopyOption.REPLACE_EXISTING);
        Files.delete(index);
        try {
            Files.createSymbolicLink(index, outside);
        } catch (IOException | UnsupportedOperationException | SecurityException unavailable) {
            Assume.assumeNoException("Symbolic links are unavailable", unavailable);
        }

        BackupException error = assertThrows(BackupException.class,
            () -> fixture.restorer().restore(fixture.gameDir, fixture.savesDir,
                "World1", fixture.repo, chain.v3.getId()));

        assertEquals("worldbackup.error.path_escape", error.getTranslationKey());
        assertArrayEquals(bytes("current"), Files.readAllBytes(
            fixture.world.resolve("current.dat")));
    }

    @Test
    public void ignoresRootSessionLockFromArchiveAndFinalManifest() throws Exception {
        Fixture fixture = fixture();
        SnapshotManifest snapshot = manifest("level.dat", "restored", "session.lock", "lock");
        fixture.archive("lock.zip", snapshot, Arrays.asList("level.dat", "session.lock"),
            Collections.<String>emptyList());
        BackupVersion version = version("lock", BackupMode.FULL, "lock.zip", null, null,
            true, snapshot, Collections.<String>emptyList(), Collections.<String>emptyList());
        fixture.saveCatalog(version);

        Path restored = fixture.restorer().restore(fixture.gameDir, fixture.savesDir,
            "World1", fixture.repo, "lock");

        assertArrayEquals(bytes("restored"), Files.readAllBytes(restored.resolve("level.dat")));
        assertFalse(Files.exists(restored.resolve("session.lock"), LinkOption.NOFOLLOW_LINKS));
    }

    @Test
    public void promotionFailureRollsBackOriginalAndCleansTemporaryWorld() throws Exception {
        Fixture fixture = fixture();
        Chain chain = fixture.chain(true);
        InjectedMoves moves = new InjectedMoves(InjectedMoves.Failure.PROMOTION);

        BackupException error = assertThrows(BackupException.class,
            () -> fixture.restorer(moves).restore(fixture.gameDir, fixture.savesDir,
                "World1", fixture.repo, chain.v3.getId()));

        assertEquals("worldbackup.error.restore_swap", error.getTranslationKey());
        assertArrayEquals(bytes("current"), Files.readAllBytes(
            fixture.world.resolve("current.dat")));
        assertFalse(Files.exists(fixture.gameDir.resolve("restore-safety")
            .resolve("World1-20261009-010203-004")));
        assertFalse(Files.exists(fixture.gameDir.resolve("worldbackup-tmp")
            .resolve("World1-fixed-id")));
    }

    @Test
    public void promotionFailureBeforeMoveWithoutOriginalIsSwapFailureAndCleansTemporary()
            throws Exception {
        Fixture fixture = fixture(false);
        Chain chain = fixture.chain(true);

        BackupException error = assertThrows(BackupException.class,
            () -> fixture.restorer(new InjectedMoves(InjectedMoves.Failure.PROMOTION))
                .restore(fixture.gameDir, fixture.savesDir, "World1", fixture.repo,
                    chain.v3.getId()));

        assertEquals("worldbackup.error.restore_swap", error.getTranslationKey());
        assertFalse(Files.exists(fixture.world, LinkOption.NOFOLLOW_LINKS));
        assertFalse(Files.exists(fixture.gameDir.resolve("worldbackup-tmp")
            .resolve("World1-fixed-id"), LinkOption.NOFOLLOW_LINKS));
    }

    @Test
    public void safetyMoveFailureLeavesOriginalUntouchedAndCleansTemporaryWorld()
            throws Exception {
        Fixture fixture = fixture();
        Chain chain = fixture.chain(true);
        InjectedMoves moves = new InjectedMoves(InjectedMoves.Failure.SAFETY);

        BackupException error = assertThrows(BackupException.class,
            () -> fixture.restorer(moves).restore(fixture.gameDir, fixture.savesDir,
                "World1", fixture.repo, chain.v3.getId()));

        assertEquals("worldbackup.error.restore_swap", error.getTranslationKey());
        assertArrayEquals(bytes("current"), Files.readAllBytes(
            fixture.world.resolve("current.dat")));
        assertFalse(Files.exists(fixture.gameDir.resolve("worldbackup-tmp")
            .resolve("World1-fixed-id")));
    }

    @Test
    public void rollbackFailurePreservesVerifiedTemporaryWorldAndReportsItsPath()
            throws Exception {
        Fixture fixture = fixture();
        Chain chain = fixture.chain(true);
        InjectedMoves moves = new InjectedMoves(InjectedMoves.Failure.PROMOTION_AND_ROLLBACK);

        BackupException error = assertThrows(BackupException.class,
            () -> fixture.restorer(moves).restore(fixture.gameDir, fixture.savesDir,
                "World1", fixture.repo, chain.v3.getId()));

        Path recovery = fixture.gameDir.resolve("worldbackup-tmp").resolve("World1-fixed-id")
            .toAbsolutePath().normalize();
        assertEquals("worldbackup.error.restore_rollback", error.getTranslationKey());
        assertTrue(Files.isDirectory(recovery));
        assertArrayEquals(bytes("newest"), Files.readAllBytes(recovery.resolve("level.dat")));
        assertNotNull(error.getCause());
        assertTrue(error.getCause().getMessage().contains(recovery.toString()));
    }

    @Test
    public void revalidatesTargetParentBeforeFallbackMoveAfterReparseReplacement()
            throws Exception {
        Fixture fixture = fixture();
        requireDirectorySymbolicLinks(fixture.gameDir);
        Chain chain = fixture.chain(true);
        Path outside = Files.createDirectories(temp.newFolder("outside-saves").toPath());
        BackupRestorer.MoveOperations race = new BackupRestorer.MoveOperations() {
            private boolean replaced;

            @Override
            public void move(Path source, Path target, CopyOption... options)
                    throws IOException {
                boolean atomic = Arrays.asList(options).contains(StandardCopyOption.ATOMIC_MOVE);
                boolean promotion = source.toString().contains("worldbackup-tmp");
                if (atomic && promotion && !replaced) {
                    replaced = true;
                    Path realSaves = fixture.gameDir.resolve("saves-before-race");
                    Files.move(fixture.savesDir, realSaves);
                    Files.createSymbolicLink(fixture.savesDir, outside);
                    throw new AtomicMoveNotSupportedException(source.toString(),
                        target.toString(), "injected parent replacement");
                }
                if (atomic) {
                    throw new AtomicMoveNotSupportedException(source.toString(),
                        target.toString(), "exercise fallback");
                }
                Files.move(source, target, options);
            }
        };

        BackupException error = assertThrows(BackupException.class,
            () -> fixture.restorer(race).restore(fixture.gameDir, fixture.savesDir,
                "World1", fixture.repo, chain.v3.getId()));

        assertEquals("worldbackup.error.restore_rollback", error.getTranslationKey());
        assertFalse(Files.exists(outside.resolve("World1"), LinkOption.NOFOLLOW_LINKS));
        assertArrayEquals(bytes("current"), Files.readAllBytes(fixture.gameDir
            .resolve("restore-safety").resolve("World1-20261009-010203-004")
            .resolve("current.dat")));
    }

    @Test
    public void safetyMoveThatCompletesBeforeThrowIsTreatedAsMoved() throws Exception {
        Fixture fixture = fixture();
        Chain chain = fixture.chain(true);

        Path restored = fixture.restorer(new ThrowAfterMoveOperations(MoveStage.SAFETY))
            .restore(fixture.gameDir, fixture.savesDir, "World1", fixture.repo,
                chain.v3.getId());

        assertArrayEquals(bytes("newest"), Files.readAllBytes(restored.resolve("level.dat")));
        assertArrayEquals(bytes("current"), Files.readAllBytes(fixture.gameDir
            .resolve("restore-safety").resolve("World1-20261009-010203-004")
            .resolve("current.dat")));
        assertFalse(Files.exists(fixture.gameDir.resolve("worldbackup-tmp")
            .resolve("World1-fixed-id"), LinkOption.NOFOLLOW_LINKS));
    }

    @Test
    public void tamperedSafetyAfterCompletedMoveStopsRestoreAndPreservesVerifiedTemporary()
            throws Exception {
        Fixture fixture = fixture();
        Chain chain = fixture.chain(true);

        BackupException error = assertThrows(BackupException.class,
            () -> fixture.restorer(new TamperAfterOriginalMoveOperations(
                OriginalMoveStage.SAFETY)).restore(fixture.gameDir, fixture.savesDir,
                    "World1", fixture.repo, chain.v3.getId()));

        Path recovery = fixture.gameDir.resolve("worldbackup-tmp")
            .resolve("World1-fixed-id").toAbsolutePath().normalize();
        assertEquals("worldbackup.error.restore_rollback", error.getTranslationKey());
        assertEquals(recovery.toString(), error.getArguments()[0]);
        assertArrayEquals(bytes("newest"), Files.readAllBytes(recovery.resolve("level.dat")));
        assertFalse(Files.exists(fixture.world, LinkOption.NOFOLLOW_LINKS));
        assertArrayEquals(bytes("tampered"), Files.readAllBytes(fixture.gameDir
            .resolve("restore-safety").resolve("World1-20261009-010203-004")
            .resolve("current.dat")));
    }

    @Test
    public void runtimeAfterSafetyMovePreservesVerifiedTemporaryRecovery() throws Exception {
        Fixture fixture = fixture();
        Chain chain = fixture.chain(true);

        BackupException error = assertThrows(BackupException.class,
            () -> fixture.restorer(new RuntimeAfterMoveOperations(MoveStage.SAFETY))
                .restore(fixture.gameDir, fixture.savesDir, "World1", fixture.repo,
                    chain.v3.getId()));

        Path recovery = fixture.gameDir.resolve("worldbackup-tmp")
            .resolve("World1-fixed-id").toAbsolutePath().normalize();
        assertEquals("worldbackup.error.restore_rollback", error.getTranslationKey());
        assertEquals(recovery.toString(), error.getArguments()[0]);
        assertArrayEquals(bytes("newest"), Files.readAllBytes(recovery.resolve("level.dat")));
    }

    @Test
    public void unsafeNameDuringOriginalAuthenticationFailsClosedAndPreservesTemporaryRecovery()
            throws Exception {
        try {
            Path probe = temp.newFolder("unsafe-name-probe").toPath()
                .resolve("unsafe\nname.dat");
            Files.write(probe, bytes("probe"));
            Files.delete(probe);
        } catch (IOException | UnsupportedOperationException | SecurityException
                 | IllegalArgumentException unavailable) {
            Assume.assumeNoException("Filesystem does not support the unsafe test name",
                unavailable);
        }

        Fixture fixture = fixture();
        Chain chain = fixture.chain(true);

        BackupException error = assertThrows(BackupException.class,
            () -> fixture.restorer(new TamperAfterOriginalMoveOperations(
                OriginalMoveStage.SAFETY_WITH_UNSAFE_NAME)).restore(fixture.gameDir,
                    fixture.savesDir, "World1", fixture.repo, chain.v3.getId()));

        Path recovery = fixture.gameDir.resolve("worldbackup-tmp")
            .resolve("World1-fixed-id").toAbsolutePath().normalize();
        assertEquals("worldbackup.error.restore_rollback", error.getTranslationKey());
        assertEquals(recovery.toString(), error.getArguments()[0]);
        assertArrayEquals(bytes("newest"), Files.readAllBytes(recovery.resolve("level.dat")));
    }

    @Test
    public void promotionMoveThatCompletesBeforeThrowIsVerifiedAndAccepted() throws Exception {
        Fixture fixture = fixture();
        Chain chain = fixture.chain(true);

        Path restored = fixture.restorer(new ThrowAfterMoveOperations(MoveStage.PROMOTION))
            .restore(fixture.gameDir, fixture.savesDir, "World1", fixture.repo,
                chain.v3.getId());

        assertArrayEquals(bytes("newest"), Files.readAllBytes(restored.resolve("level.dat")));
        assertArrayEquals(bytes("current"), Files.readAllBytes(fixture.gameDir
            .resolve("restore-safety").resolve("World1-20261009-010203-004")
            .resolve("current.dat")));
        assertFalse(Files.exists(fixture.gameDir.resolve("worldbackup-tmp")
            .resolve("World1-fixed-id"), LinkOption.NOFOLLOW_LINKS));
    }

    @Test
    public void promotedWorldIsStrictlyReverifiedBeforeItIsAccepted() throws Exception {
        Fixture fixture = fixture();
        Chain chain = fixture.chain(true);
        BackupRestorer.MoveOperations tamperingMove = new BackupRestorer.MoveOperations() {
            @Override
            public void move(Path source, Path target, CopyOption... options)
                    throws IOException {
                if (Arrays.asList(options).contains(StandardCopyOption.ATOMIC_MOVE)) {
                    throw new AtomicMoveNotSupportedException(source.toString(),
                        target.toString(), "exercise fallback");
                }
                Files.move(source, target, options);
                if (source.toString().contains("worldbackup-tmp")) {
                    Files.write(target.resolve("level.dat"), bytes("tampered"));
                }
            }
        };

        BackupException error = assertThrows(BackupException.class,
            () -> fixture.restorer(tamperingMove).restore(fixture.gameDir,
                fixture.savesDir, "World1", fixture.repo, chain.v3.getId()));

        assertEquals("worldbackup.error.restore_swap", error.getTranslationKey());
        assertArrayEquals(bytes("current"), Files.readAllBytes(
            fixture.savesDir.resolve("World1").resolve("current.dat")));
        assertFalse(Files.exists(fixture.gameDir.resolve("restore-safety")
            .resolve("World1-20261009-010203-004"), LinkOption.NOFOLLOW_LINKS));
        assertFalse(Files.exists(fixture.gameDir.resolve("worldbackup-tmp")
            .resolve("World1-fixed-id"), LinkOption.NOFOLLOW_LINKS));
    }

    @Test
    public void ambiguousPromotionPreservesAndReportsExistingVerifiedRecovery()
            throws Exception {
        Fixture fixture = fixture();
        Chain chain = fixture.chain(true);
        BackupRestorer.MoveOperations ambiguousMove = new BackupRestorer.MoveOperations() {
            @Override
            public void move(Path source, Path target, CopyOption... options)
                    throws IOException {
                if (Arrays.asList(options).contains(StandardCopyOption.ATOMIC_MOVE)) {
                    throw new AtomicMoveNotSupportedException(source.toString(),
                        target.toString(), "exercise fallback");
                }
                if (source.toString().contains("worldbackup-tmp")) {
                    Files.createDirectory(target);
                    write(target.resolve("unknown.dat"), "unknown");
                    throw new IOException("injected ambiguous promotion");
                }
                Files.move(source, target, options);
            }
        };

        BackupException error = assertThrows(BackupException.class,
            () -> fixture.restorer(ambiguousMove).restore(fixture.gameDir,
                fixture.savesDir, "World1", fixture.repo, chain.v3.getId()));

        Path recovery = fixture.gameDir.resolve("worldbackup-tmp")
            .resolve("World1-fixed-id").toAbsolutePath().normalize();
        assertEquals("worldbackup.error.restore_rollback", error.getTranslationKey());
        assertEquals(recovery.toString(), error.getArguments()[0]);
        assertTrue(Files.isDirectory(recovery, LinkOption.NOFOLLOW_LINKS));
        assertArrayEquals(bytes("newest"), Files.readAllBytes(recovery.resolve("level.dat")));
        assertTrue(Files.isDirectory(fixture.gameDir.resolve("restore-safety")
            .resolve("World1-20261009-010203-004"), LinkOption.NOFOLLOW_LINKS));
        assertTrue(Files.isDirectory(fixture.savesDir.resolve("World1"),
            LinkOption.NOFOLLOW_LINKS));
    }

    @Test
    public void invalidTemporaryRecoveryIsSkippedInFavorOfValidOriginalSafetyCopy()
            throws Exception {
        for (RecoveryDamage damage : Arrays.asList(RecoveryDamage.TEMP_DAMAGED,
                RecoveryDamage.TEMP_DELETED)) {
            assertInvalidTemporaryRecoveryPrefersSafetyCopy(fixture(), damage);
        }
    }

    @Test
    public void linkedTemporaryRecoveryIsSkippedInFavorOfValidOriginalSafetyCopy()
            throws Exception {
        Fixture fixture = fixture();
        requireDirectorySymbolicLinks(fixture.gameDir);
        assertInvalidTemporaryRecoveryPrefersSafetyCopy(fixture, RecoveryDamage.TEMP_LINK);
    }

    private void assertInvalidTemporaryRecoveryPrefersSafetyCopy(Fixture fixture,
            RecoveryDamage damage) throws Exception {
        Chain chain = fixture.chain(true);
        Path safety = fixture.gameDir.resolve("restore-safety")
            .resolve("World1-20261009-010203-004").toAbsolutePath().normalize();

        BackupException error = assertThrows(BackupException.class,
            () -> fixture.restorer(new RecoveryDamageOperations(fixture, damage))
                .restore(fixture.gameDir, fixture.savesDir, "World1", fixture.repo,
                    chain.v3.getId()));

        assertEquals(damage.name(), "worldbackup.error.restore_rollback",
            error.getTranslationKey());
        assertEquals(damage.name(), safety.toString(), error.getArguments()[0]);
        assertArrayEquals(bytes("current"),
            Files.readAllBytes(safety.resolve("current.dat")));
    }

    @Test
    public void invalidSafetyCopyIsNotReportedAsRecovery() throws Exception {
        assertInvalidSafetyCopyIsNotReportedAsRecovery(fixture(), RecoveryDamage.SAFETY_DAMAGED);
    }

    @Test
    public void linkedSafetyCopyIsNotReportedAsRecovery() throws Exception {
        Fixture fixture = fixture();
        requireDirectorySymbolicLinks(fixture.gameDir);
        assertInvalidSafetyCopyIsNotReportedAsRecovery(fixture, RecoveryDamage.SAFETY_LINK);
    }

    private void assertInvalidSafetyCopyIsNotReportedAsRecovery(Fixture fixture,
            RecoveryDamage damage) throws Exception {
        Chain chain = fixture.chain(true);

        BackupException error = assertThrows(BackupException.class,
            () -> fixture.restorer(new RecoveryDamageOperations(fixture, damage))
                .restore(fixture.gameDir, fixture.savesDir, "World1", fixture.repo,
                    chain.v3.getId()));

        assertEquals(damage.name(), "worldbackup.error.restore_rollback",
            error.getTranslationKey());
        assertEquals(damage.name(), 0, error.getArguments().length);
        assertNotNull(damage.name(), error.getCause());
        assertTrue(damage.name(),
            error.getCause().getMessage().contains("no recovery path"));
    }

    private static void requireDirectorySymbolicLinks(Path parent) throws IOException {
        Path target = Files.createDirectory(parent.resolve("symlink-capability-target"));
        Path link = parent.resolve("symlink-capability-link");
        try {
            Files.createSymbolicLink(link, target);
            assertTrue(Files.isSymbolicLink(link));
            assertTrue(Files.isDirectory(link));
        } catch (IOException | UnsupportedOperationException | SecurityException unavailable) {
            // Assumptions must run before restore, whose recovery catches runtime exceptions.
            Assume.assumeNoException("Directory symbolic links are unavailable", unavailable);
        } finally {
            Files.deleteIfExists(link);
            Files.deleteIfExists(target);
        }
    }

    @Test
    public void rollbackMoveThatCompletesBeforeThrowRestoresOriginalAndCleansTemp()
            throws Exception {
        Fixture fixture = fixture();
        Chain chain = fixture.chain(true);

        BackupException error = assertThrows(BackupException.class,
            () -> fixture.restorer(new ThrowAfterMoveOperations(MoveStage.ROLLBACK))
                .restore(fixture.gameDir, fixture.savesDir, "World1", fixture.repo,
                    chain.v3.getId()));

        assertEquals("worldbackup.error.restore_swap", error.getTranslationKey());
        assertArrayEquals(bytes("current"), Files.readAllBytes(
            fixture.savesDir.resolve("World1").resolve("current.dat")));
        assertFalse(Files.exists(fixture.gameDir.resolve("restore-safety")
            .resolve("World1-20261009-010203-004"), LinkOption.NOFOLLOW_LINKS));
        assertFalse(Files.exists(fixture.gameDir.resolve("worldbackup-tmp")
            .resolve("World1-fixed-id"), LinkOption.NOFOLLOW_LINKS));
    }

    @Test
    public void tamperedWorldAfterCompletedRollbackPreservesVerifiedTemporaryRecovery()
            throws Exception {
        Fixture fixture = fixture();
        Chain chain = fixture.chain(true);

        BackupException error = assertThrows(BackupException.class,
            () -> fixture.restorer(new TamperAfterOriginalMoveOperations(
                OriginalMoveStage.ROLLBACK)).restore(fixture.gameDir, fixture.savesDir,
                    "World1", fixture.repo, chain.v3.getId()));

        Path recovery = fixture.gameDir.resolve("worldbackup-tmp")
            .resolve("World1-fixed-id").toAbsolutePath().normalize();
        assertEquals("worldbackup.error.restore_rollback", error.getTranslationKey());
        assertEquals(recovery.toString(), error.getArguments()[0]);
        assertArrayEquals(bytes("newest"), Files.readAllBytes(recovery.resolve("level.dat")));
        assertArrayEquals(bytes("tampered"),
            Files.readAllBytes(fixture.world.resolve("current.dat")));
        assertFalse(Files.exists(fixture.gameDir.resolve("restore-safety")
            .resolve("World1-20261009-010203-004"), LinkOption.NOFOLLOW_LINKS));
    }

    @Test
    public void tamperedSafetyDuringPromotionIsRejectedBeforeSuccessfulReturn()
            throws Exception {
        Fixture fixture = fixture();
        Chain chain = fixture.chain(true);

        BackupException error = assertThrows(BackupException.class,
            () -> fixture.restorer(new TamperAfterOriginalMoveOperations(
                OriginalMoveStage.SAFETY_DURING_PROMOTION)).restore(fixture.gameDir,
                    fixture.savesDir, "World1", fixture.repo, chain.v3.getId()));

        Path recovery = fixture.gameDir.resolve("worldbackup-tmp")
            .resolve("World1-fixed-id").toAbsolutePath().normalize();
        assertEquals("worldbackup.error.restore_rollback", error.getTranslationKey());
        assertEquals(recovery.toString(), error.getArguments()[0]);
        assertArrayEquals(bytes("newest"), Files.readAllBytes(recovery.resolve("level.dat")));
        assertArrayEquals(bytes("tampered"),
            Files.readAllBytes(fixture.world.resolve("current.dat")));
    }

    @Test
    public void rootSessionLockMayChangeDuringOriginalAuthentication() throws Exception {
        Fixture fixture = fixture();
        Chain chain = fixture.chain(true);

        Path restored = fixture.restorer(new TamperAfterOriginalMoveOperations(
            OriginalMoveStage.SESSION_LOCK_DURING_PROMOTION)).restore(fixture.gameDir,
                fixture.savesDir, "World1", fixture.repo, chain.v3.getId());

        assertArrayEquals(bytes("newest"), Files.readAllBytes(restored.resolve("level.dat")));
        assertArrayEquals(bytes("live lock"), Files.readAllBytes(fixture.gameDir
            .resolve("restore-safety").resolve("World1-20261009-010203-004")
            .resolve("session.lock")));
    }

    @Test
    public void strictRestoreVerificationAcceptsNormalRegularFileTree() throws Exception {
        Path root = temp.newFolder("strict-normal").toPath();
        write(root.resolve("a.dat"), "same");
        write(root.resolve("nested/b.dat"), "other");
        write(root.resolve("session.lock"), "ignored at the world root");

        BackupRestorer.verifyRestoredTree(root,
            manifest("a.dat", "same", "nested/b.dat", "other"));
    }

    @Test
    public void strictRestoreVerificationRejectsInternalFileLinkEvenWithSameContents()
            throws Exception {
        Path root = temp.newFolder("strict-file-link").toPath();
        Path target = write(root.resolve("b.dat"), "same");
        try {
            Files.createSymbolicLink(root.resolve("a.dat"), target.getFileName());
        } catch (IOException | UnsupportedOperationException | SecurityException unavailable) {
            Assume.assumeNoException("Symbolic links are unavailable", unavailable);
        }

        BackupException error = assertThrows(BackupException.class,
            () -> BackupRestorer.verifyRestoredTree(root,
                manifest("a.dat", "same", "b.dat", "same")));

        assertEquals("worldbackup.error.restore_verify", error.getTranslationKey());
    }

    @Test
    public void strictRestoreVerificationRejectsExtraFileLink() throws Exception {
        Path root = temp.newFolder("strict-extra-file-link").toPath();
        write(root.resolve("level.dat"), "level");
        Path outsideFile = write(temp.newFolder("link-target").toPath().resolve("extra.dat"),
            "extra");
        try {
            Files.createSymbolicLink(root.resolve("extra.dat"), outsideFile);
        } catch (IOException | UnsupportedOperationException | SecurityException unavailable) {
            Assume.assumeNoException("Symbolic links are unavailable", unavailable);
        }

        BackupException error = assertThrows(BackupException.class,
            () -> BackupRestorer.verifyRestoredTree(root,
                manifest("level.dat", "level")));

        assertEquals("worldbackup.error.restore_verify", error.getTranslationKey());
    }

    @Test
    public void strictRestoreVerificationRejectsExtraDirectoryLink() throws Exception {
        Path root = temp.newFolder("strict-extra-directory-link").toPath();
        write(root.resolve("level.dat"), "level");
        Path outsideDirectory = temp.newFolder("directory-target").toPath();
        try {
            Files.createSymbolicLink(root.resolve("linked-dir"), outsideDirectory);
        } catch (IOException | UnsupportedOperationException | SecurityException unavailable) {
            Assume.assumeNoException("Symbolic links are unavailable", unavailable);
        }

        BackupException error = assertThrows(BackupException.class,
            () -> BackupRestorer.verifyRestoredTree(root,
                manifest("level.dat", "level")));

        assertEquals("worldbackup.error.restore_verify", error.getTranslationKey());
    }

    @Test
    public void strictRestoreVerificationRejectsExtraDirectory() throws Exception {
        Path root = temp.newFolder("strict-extra-directory").toPath();
        write(root.resolve("level.dat"), "level");
        Files.createDirectory(root.resolve("unexpected"));

        BackupException error = assertThrows(BackupException.class,
            () -> BackupRestorer.verifyRestoredTree(root,
                manifest("level.dat", "level")));

        assertEquals("worldbackup.error.restore_verify", error.getTranslationKey());
    }

    @Test
    public void safetyNameCollisionDoesNotOverwriteExistingCopy() throws Exception {
        Fixture fixture = fixture();
        Chain chain = fixture.chain(true);
        Path safetyRoot = Files.createDirectories(fixture.gameDir.resolve("restore-safety"));
        Path occupied = Files.createDirectories(safetyRoot.resolve("World1-20261009-010203-004"));
        write(occupied.resolve("keep.dat"), "keep");

        fixture.restorer().restore(fixture.gameDir, fixture.savesDir, "World1",
            fixture.repo, chain.v3.getId());

        assertArrayEquals(bytes("keep"), Files.readAllBytes(occupied.resolve("keep.dat")));
        assertArrayEquals(bytes("current"), Files.readAllBytes(safetyRoot
            .resolve("World1-20261009-010203-004-1").resolve("current.dat")));
    }

    @Test
    public void temporaryIdCollisionPreservesExistingDirectoryAndUsesAnotherId()
            throws Exception {
        Fixture fixture = fixture(false);
        Chain chain = fixture.chain(true);
        Path temporaryRoot = Files.createDirectories(
            fixture.gameDir.resolve("worldbackup-tmp"));
        Path occupied = Files.createDirectories(temporaryRoot.resolve("World1-fixed-id"));
        write(occupied.resolve("keep.dat"), "keep");
        List<String> ids = new ArrayList<>(Arrays.asList("fixed-id", "second-id"));
        BackupRestorer restorer = new BackupRestorer(new ArchiveStore(), new CatalogStore(),
            new InjectedMoves(InjectedMoves.Failure.NONE), () -> RESTORE_TIME,
            () -> ids.remove(0));

        restorer.restore(fixture.gameDir, fixture.savesDir, "World1", fixture.repo,
            chain.v1.getId());

        assertArrayEquals(bytes("keep"), Files.readAllBytes(occupied.resolve("keep.dat")));
        assertFalse(Files.exists(temporaryRoot.resolve("World1-second-id")));
    }

    @Test
    public void rejectsWorldTargetThatIsAFile() throws Exception {
        Fixture fixture = fixture(false);
        Chain chain = fixture.chain(true);
        write(fixture.savesDir.resolve("World1"), "not a directory");

        BackupException error = assertThrows(BackupException.class,
            () -> fixture.restorer().restore(fixture.gameDir, fixture.savesDir,
                "World1", fixture.repo, chain.v1.getId()));

        assertEquals("worldbackup.error.path_escape", error.getTranslationKey());
        assertArrayEquals(bytes("not a directory"),
            Files.readAllBytes(fixture.savesDir.resolve("World1")));
    }

    private Fixture fixture() throws Exception {
        return fixture(true);
    }

    private Fixture fixture(boolean existingWorld) throws Exception {
        Path root = temp.newFolder().toPath();
        Path gameDir = Files.createDirectories(root.resolve("game"));
        Path savesDir = Files.createDirectories(gameDir.resolve("saves"));
        Path world = savesDir.resolve("World1");
        if (existingWorld) {
            write(world.resolve("current.dat"), "current");
        }
        Path repo = Files.createDirectories(gameDir.resolve("backups").resolve("World1"));
        write(gameDir.resolve("outside.dat"), "outside");
        return new Fixture(gameDir, savesDir, world, repo);
    }

    private static BackupVersion version(String id, BackupMode mode, String archive,
                                         String parent, String base, boolean visible,
                                         SnapshotManifest manifest, List<String> changed,
                                         List<String> deleted) {
        return new BackupVersion(id, 1L, BackupTrigger.MANUAL, mode, archive, parent, base,
            visible, 0L, 0L, 0L, manifest, changed, deleted);
    }

    private static SnapshotManifest manifest(String... pathAndContents) throws Exception {
        SnapshotManifest result = new SnapshotManifest();
        for (int index = 0; index < pathAndContents.length; index += 2) {
            byte[] contents = bytes(pathAndContents[index + 1]);
            result.put(pathAndContents[index],
                new FileFingerprint(contents.length, 0L, sha256(contents)));
        }
        return result;
    }

    private static Path write(Path path, String contents) throws IOException {
        Files.createDirectories(path.getParent());
        Files.write(path, bytes(contents));
        return path;
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static String sha256(byte[] contents) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(contents);
        StringBuilder result = new StringBuilder();
        for (byte value : digest) {
            result.append(String.format("%02x", value & 0xff));
        }
        return result.toString();
    }

    private final class Fixture {
        private final Path gameDir;
        private final Path savesDir;
        private final Path world;
        private final Path repo;

        private Fixture(Path gameDir, Path savesDir, Path world, Path repo) {
            this.gameDir = gameDir;
            this.savesDir = savesDir;
            this.world = world;
            this.repo = repo;
        }

        private Chain chain(boolean visibleBase) throws Exception {
            SnapshotManifest v1Manifest = manifest("level.dat", "old", "deleted.dat", "gone");
            archive("v1.zip", v1Manifest, Arrays.asList("level.dat", "deleted.dat"),
                Collections.<String>emptyList());
            BackupVersion v1 = version("v1", BackupMode.FULL, "v1.zip", null, null,
                visibleBase, v1Manifest, Collections.<String>emptyList(),
                Collections.<String>emptyList());

            SnapshotManifest v2Manifest = manifest("level.dat", "new", "added.dat", "added");
            archive("v2.zip", v2Manifest, Arrays.asList("level.dat", "added.dat"),
                Collections.singletonList("deleted.dat"));
            BackupVersion v2 = version("v2", BackupMode.INCREMENTAL, "v2.zip", "v1", "v1",
                false, v2Manifest, Arrays.asList("level.dat", "added.dat"),
                Collections.singletonList("deleted.dat"));

            SnapshotManifest v3Manifest = manifest("level.dat", "newest", "added.dat", "added");
            archive("v3.zip", v3Manifest, Collections.singletonList("level.dat"),
                Collections.<String>emptyList());
            BackupVersion v3 = version("v3", BackupMode.INCREMENTAL, "v3.zip", "v2", "v1",
                true, v3Manifest, Collections.singletonList("level.dat"),
                Collections.<String>emptyList());
            saveCatalog(v1, v2, v3);
            return new Chain(v1, v2, v3);
        }

        private BackupVersion contentVersion(String id, BackupVersion previous,
                                             String... pathAndContents) throws Exception {
            SnapshotManifest snapshot = manifest(pathAndContents);
            SnapshotDiff diff = previous == null ? null
                : SnapshotDiff.between(previous.getManifest(), snapshot);
            List<String> included = previous == null
                ? new ArrayList<>(snapshot.getFiles().keySet()) : diff.getChangedPaths();
            List<String> deleted = previous == null ? Collections.emptyList() : diff.getDeletedPaths();
            Path source = temp.newFolder().toPath();
            for (int index = 0; index < pathAndContents.length; index += 2) {
                Path file = write(source.resolve(pathAndContents[index]), pathAndContents[index + 1]);
                Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(0L));
            }
            new ArchiveStore().write(repo, id + ".zip", source, snapshot, included, deleted,
                new BackupCancellation());
            return version(id, previous == null ? BackupMode.FULL : BackupMode.INCREMENTAL,
                id + ".zip", previous == null ? null : previous.getId(), previous == null ? null : "v1",
                true, snapshot, previous == null ? Collections.emptyList() : included, deleted);
        }

        private void archive(String name, SnapshotManifest snapshot, List<String> included,
                             List<String> deleted) throws Exception {
            Path source = Files.createDirectories(temp.newFolder().toPath().resolve("source"));
            for (String path : included) {
                FileFingerprint expected = snapshot.get(path);
                byte[] contents;
                if ("level.dat".equals(path)) {
                    contents = contentsMatching(expected, "old", "new", "newest", "future",
                        "restored", "value");
                } else if ("deleted.dat".equals(path)) {
                    contents = bytes("gone");
                } else if ("added.dat".equals(path)) {
                    contents = bytes("added");
                } else if ("session.lock".equals(path)) {
                    contents = bytes("lock");
                } else {
                    contents = bytes("restored");
                }
                Path file = write(source.resolve(path), new String(contents, StandardCharsets.UTF_8));
                Files.setLastModifiedTime(file,
                    java.nio.file.attribute.FileTime.fromMillis(expected.getModifiedTimeMillis()));
            }
            new ArchiveStore().write(repo, name, source, snapshot, included, deleted,
                new BackupCancellation());
        }

        private void saveCatalog(BackupVersion... versions) throws Exception {
            BackupCatalog catalog = BackupCatalog.empty("World1", "World One");
            for (BackupVersion version : versions) {
                catalog.add(version);
            }
            new CatalogStore().save(repo, catalog);
        }

        private BackupRestorer restorer() {
            return restorer(new InjectedMoves(InjectedMoves.Failure.NONE));
        }

        private BackupRestorer restorer(BackupRestorer.MoveOperations moves) {
            return new BackupRestorer(new ArchiveStore(), new CatalogStore(), moves,
                () -> RESTORE_TIME, () -> "fixed-id");
        }

        private BackupRestorer measuredRestorer(BackupRestorer.MoveOperations moves,
                                                RestoreMetrics.Observer observer) {
            return new BackupRestorer(new ArchiveStore(), new CatalogStore(), moves,
                () -> RESTORE_TIME, () -> "fixed-id", () -> new RestoreMetrics(System::nanoTime, observer));
        }

        private byte[] contentsMatching(FileFingerprint expected, String... candidates)
                throws Exception {
            for (String candidate : candidates) {
                byte[] contents = bytes(candidate);
                if (contents.length == expected.getSize()
                        && sha256(contents).equals(expected.getSha256())) {
                    return contents;
                }
            }
            throw new AssertionError("No fixture contents match fingerprint");
        }
    }

    private static final class Chain {
        private final BackupVersion v1;
        private final BackupVersion v2;
        private final BackupVersion v3;

        private Chain(BackupVersion v1, BackupVersion v2, BackupVersion v3) {
            this.v1 = v1;
            this.v2 = v2;
            this.v3 = v3;
        }
    }

    private static final class InjectedMoves implements BackupRestorer.MoveOperations {
        private enum Failure { NONE, SAFETY, PROMOTION, PROMOTION_AND_ROLLBACK }

        private final Failure failure;

        private InjectedMoves(Failure failure) {
            this.failure = failure;
        }

        @Override
        public void move(Path source, Path target, CopyOption... options) throws IOException {
            boolean atomic = Arrays.asList(options).contains(StandardCopyOption.ATOMIC_MOVE);
            if (atomic) {
                throw new AtomicMoveNotSupportedException(source.toString(), target.toString(),
                    "exercise same-volume fallback");
            }
            boolean toSafety = target.toString().contains("restore-safety");
            boolean fromTemporary = source.toString().contains("worldbackup-tmp");
            boolean rollback = source.toString().contains("restore-safety")
                && target.getFileName().toString().equals("World1");
            if (failure == Failure.SAFETY && toSafety
                    || (failure == Failure.PROMOTION
                        || failure == Failure.PROMOTION_AND_ROLLBACK) && fromTemporary
                    || failure == Failure.PROMOTION_AND_ROLLBACK && rollback) {
                throw new IOException("injected " + failure);
            }
            Files.move(source, target, options);
        }
    }

    private enum MoveStage { SAFETY, PROMOTION, ROLLBACK }

    private enum OriginalMoveStage {
        SAFETY, SAFETY_WITH_UNSAFE_NAME, SAFETY_DURING_PROMOTION,
        SESSION_LOCK_DURING_PROMOTION, ROLLBACK
    }

    private static final class TamperAfterOriginalMoveOperations
            implements BackupRestorer.MoveOperations {
        private final OriginalMoveStage tamperAfter;
        private Path safety;

        private TamperAfterOriginalMoveOperations(OriginalMoveStage tamperAfter) {
            this.tamperAfter = tamperAfter;
        }

        @Override
        public void move(Path source, Path target, CopyOption... options) throws IOException {
            if (Arrays.asList(options).contains(StandardCopyOption.ATOMIC_MOVE)) {
                throw new AtomicMoveNotSupportedException(source.toString(), target.toString(),
                    "exercise fallback");
            }
            boolean promotion = source.toString().contains("worldbackup-tmp");
            boolean rollback = source.toString().contains("restore-safety");
            if (promotion && tamperAfter == OriginalMoveStage.ROLLBACK) {
                throw new IOException("injected promotion failure before move");
            }
            Files.move(source, target, options);
            if (!promotion && !rollback) {
                safety = target;
            }
            if ((tamperAfter == OriginalMoveStage.SAFETY && !promotion && !rollback)
                    || (tamperAfter == OriginalMoveStage.ROLLBACK && rollback)
                    || (tamperAfter == OriginalMoveStage.SAFETY_DURING_PROMOTION
                        && promotion)) {
                Path tamperTarget = tamperAfter == OriginalMoveStage.SAFETY_DURING_PROMOTION
                    ? safety : target;
                Files.write(tamperTarget.resolve("current.dat"), bytes("tampered"));
            } else if (tamperAfter == OriginalMoveStage.SAFETY_WITH_UNSAFE_NAME
                    && !promotion && !rollback) {
                Files.write(target.resolve("current.dat"), bytes("tampered"));
                Files.write(target.resolve("unsafe\nname.dat"), bytes("unsafe"));
            } else if (tamperAfter == OriginalMoveStage.SESSION_LOCK_DURING_PROMOTION
                    && promotion) {
                Files.write(safety.resolve("session.lock"), bytes("live lock"));
            }
        }
    }

    private static final class RuntimeAfterMoveOperations
            implements BackupRestorer.MoveOperations {
        private final MoveStage throwAfter;

        private RuntimeAfterMoveOperations(MoveStage throwAfter) {
            this.throwAfter = throwAfter;
        }

        @Override
        public void move(Path source, Path target, CopyOption... options) throws IOException {
            if (Arrays.asList(options).contains(StandardCopyOption.ATOMIC_MOVE)) {
                throw new AtomicMoveNotSupportedException(source.toString(), target.toString(),
                    "exercise fallback");
            }
            Files.move(source, target, options);
            boolean safety = !source.toString().contains("worldbackup-tmp")
                && !source.toString().contains("restore-safety");
            if (throwAfter == MoveStage.SAFETY && safety) {
                throw new IllegalStateException("injected runtime after safety move");
            }
        }
    }

    private enum RecoveryDamage {
        TEMP_DAMAGED, TEMP_LINK, TEMP_DELETED, SAFETY_LINK, SAFETY_DAMAGED
    }

    private static final class RecoveryDamageOperations
            implements BackupRestorer.MoveOperations {
        private final Fixture fixture;
        private final RecoveryDamage damage;

        private RecoveryDamageOperations(Fixture fixture, RecoveryDamage damage) {
            this.fixture = fixture;
            this.damage = damage;
        }

        @Override
        public void move(Path source, Path target, CopyOption... options) throws IOException {
            if (Arrays.asList(options).contains(StandardCopyOption.ATOMIC_MOVE)) {
                throw new AtomicMoveNotSupportedException(source.toString(), target.toString(),
                    "exercise fallback");
            }
            boolean promotion = source.toString().contains("worldbackup-tmp");
            boolean rollback = source.toString().contains("restore-safety");
            if (promotion) {
                Files.createDirectory(target);
                write(target.resolve("unknown.dat"), "unknown");
                damageRecoverySource(source);
                throw new IOException("injected ambiguous promotion with " + damage);
            }
            if (rollback && damage == RecoveryDamage.TEMP_DELETED) {
                throw new IOException("injected rollback failure");
            }
            Files.move(source, target, options);
        }

        private void damageRecoverySource(Path temporary) throws IOException {
            if (damage == RecoveryDamage.TEMP_DAMAGED
                    || damage == RecoveryDamage.SAFETY_LINK
                    || damage == RecoveryDamage.SAFETY_DAMAGED) {
                Files.write(temporary.resolve("level.dat"), bytes("damaged"));
            } else {
                Files.delete(temporary.resolve("level.dat"));
                Files.delete(temporary.resolve("added.dat"));
                Files.delete(temporary);
                if (damage == RecoveryDamage.TEMP_LINK) {
                    Path target = Files.createDirectory(fixture.gameDir.resolve(
                        "invalid-temp-link-target"));
                    Files.createSymbolicLink(temporary, target);
                }
            }
            if (damage == RecoveryDamage.SAFETY_LINK) {
                Path safety = fixture.gameDir.resolve("restore-safety")
                    .resolve("World1-20261009-010203-004");
                Files.delete(safety.resolve("current.dat"));
                Files.delete(safety);
                Path target = Files.createDirectory(fixture.gameDir.resolve(
                    "invalid-safety-link-target"));
                Files.createSymbolicLink(safety, target);
            } else if (damage == RecoveryDamage.SAFETY_DAMAGED) {
                Path safety = fixture.gameDir.resolve("restore-safety")
                    .resolve("World1-20261009-010203-004");
                Files.write(safety.resolve("current.dat"), bytes("damaged"));
            }
        }
    }

    private static final class ThrowAfterMoveOperations
            implements BackupRestorer.MoveOperations {
        private final MoveStage throwAfter;

        private ThrowAfterMoveOperations(MoveStage throwAfter) {
            this.throwAfter = throwAfter;
        }

        @Override
        public void move(Path source, Path target, CopyOption... options) throws IOException {
            if (Arrays.asList(options).contains(StandardCopyOption.ATOMIC_MOVE)) {
                throw new AtomicMoveNotSupportedException(source.toString(), target.toString(),
                    "exercise fallback");
            }
            MoveStage stage = source.toString().contains("worldbackup-tmp")
                ? MoveStage.PROMOTION
                : source.toString().contains("restore-safety")
                    ? MoveStage.ROLLBACK : MoveStage.SAFETY;
            if (throwAfter == MoveStage.ROLLBACK && stage == MoveStage.PROMOTION) {
                throw new IOException("injected promotion failure before move");
            }
            Files.move(source, target, options);
            if (stage == throwAfter) {
                throw new IOException("injected " + stage + " failure after move");
            }
        }
    }
}
