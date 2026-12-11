package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.progress.ProgressSink;
import com.rlcmj.worldbackup.progress.*;
import com.rlcmj.worldbackup.core.*;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

import static org.junit.Assert.*;

public class RestoreProgressTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    @Test public void restorerAcceptsAnOperationScopedProgressSink() {
        boolean found = false;
        for (java.lang.reflect.Method method : BackupRestorer.class.getDeclaredMethods()) {
            Class<?>[] parameters = method.getParameterTypes();
            if ("restore".equals(method.getName()) && parameters.length == 6
                    && parameters[0] == Path.class && parameters[5] == ProgressSink.class) found = true;
        }
        assertTrue("restore must expose its progress overload", found);
    }

    @Test public void realChainCountsArchivesAndStreamsVerificationWithoutRootLock() throws Exception {
        Fixture f = new Fixture(true);
        Recording sink = new Recording();
        OperationProgress operation = new OperationProgress(ProgressKind.RESTORE);
        Path restored = f.restorer(null).restore(f.game, f.saves, "World", f.repo, "v3", sink.and(operation));
        assertEquals(f.payload(3), new String(Files.readAllBytes(restored.resolve("level.dat")), StandardCharsets.UTF_8));
        assertFalse(Files.exists(restored.resolve("session.lock")));
        assertEquals(ProgressStatus.RUNNING, operation.snapshot().getStatus());
        Event rebuild = sink.first(ProgressStage.RESTORE_REBUILD);
        assertEquals(ProgressUnit.ARCHIVES, rebuild.unit);
        assertEquals(3, rebuild.total);
        assertEquals(3, rebuild.work);
        assertTrue(rebuild.complete);
        assertEquals(Arrays.asList(ProgressStage.RESTORE_VALIDATE, ProgressStage.RESTORE_REBUILD,
            ProgressStage.RESTORE_VERIFY_TEMP, ProgressStage.RESTORE_PROTECT_CURRENT,
            ProgressStage.RESTORE_REPLACE, ProgressStage.RESTORE_VERIFY_SAFETY,
            ProgressStage.RESTORE_REPLACE, ProgressStage.RESTORE_VERIFY_FINAL,
            ProgressStage.RESTORE_VERIFY_SAFETY), sink.stages());
        for (ProgressStage stage : new ProgressStage[] { ProgressStage.RESTORE_VERIFY_TEMP, ProgressStage.RESTORE_VERIFY_FINAL }) {
            assertEquals(f.payload(3).length(), sink.first(stage).work);
            assertTrue(sink.first(stage).advances >= 3);
            assertTrue(sink.first(stage).complete);
        }
        assertEquals("current".length(), sink.first(ProgressStage.RESTORE_PROTECT_CURRENT).work);
        assertEquals(2, sink.events(ProgressStage.RESTORE_VERIFY_SAFETY).size());
    }

    @Test public void olderTargetUsesOnlyItsActualChainAndMissingOriginalSkipsProtection() throws Exception {
        Fixture f = new Fixture(false);
        Recording sink = new Recording();
        f.restorer(null).restore(f.game, f.saves, "World", f.repo, "v2", sink);
        assertEquals(2, sink.first(ProgressStage.RESTORE_REBUILD).total);
        assertEquals(2, sink.first(ProgressStage.RESTORE_REBUILD).work);
        assertTrue(sink.events(ProgressStage.RESTORE_PROTECT_CURRENT).isEmpty());
        assertTrue(sink.events(ProgressStage.RESTORE_VERIFY_SAFETY).isEmpty());
    }

    @Test public void batchCountsVisibleCompletedTargetsAndPreservesSharedInspectionCache() throws Exception {
        Fixture f = new Fixture(false);
        Recording sink = new Recording();
        BackupRestorer.AvailabilityReport report = f.restorer(null).validateAvailabilityBatch(f.repo,
            "World", f.catalog, new BackupCancellation(), sink);
        assertEquals(3, report.getValidatedArchiveCount());
        assertEquals(2, sink.first(ProgressStage.CHECK_BACKUPS).total);
        assertEquals(2, sink.first(ProgressStage.CHECK_BACKUPS).work);
        Files.write(f.repo.resolve("v3.zip"), new byte[] { 1 });
        Recording unavailable = new Recording();
        report = f.restorer(null).validateAvailabilityBatch(f.repo, "World", f.catalog,
            new BackupCancellation(), unavailable);
        assertNotNull(report.getErrorKey("v3"));
        assertEquals(2, unavailable.first(ProgressStage.CHECK_BACKUPS).work);
        assertTrue(unavailable.first(ProgressStage.CHECK_BACKUPS).complete);
    }

    @Test public void emptyBatchHasZeroTotalAndCancelledTargetDoesNotAdvance() throws Exception {
        Fixture f = new Fixture(false);
        Recording empty = new Recording();
        f.restorer(null).validateAvailabilityBatch(f.repo, "World", BackupCatalog.empty("World", "World"),
            new BackupCancellation(), empty);
        assertEquals(0, empty.first(ProgressStage.CHECK_BACKUPS).total);
        assertEquals(0, empty.first(ProgressStage.CHECK_BACKUPS).work);
        BackupCancellation cancel = new BackupCancellation();
        Recording sink = new Recording();
        ProgressSink cancels = (stage, unit, total) -> {
            ProgressStep step = sink.begin(stage, unit, total);
            cancel.cancel();
            return step;
        };
        BackupException failure = assertThrows(BackupException.class, () -> f.restorer(null)
            .validateAvailabilityBatch(f.repo, "World", f.catalog, cancel, cancels));
        assertEquals("worldbackup.error.cancelled", failure.getTranslationKey());
        assertEquals(0, sink.first(ProgressStage.CHECK_BACKUPS).work);
        assertFalse(sink.first(ProgressStage.CHECK_BACKUPS).complete);
    }

    @Test public void rollbackStillFailsAndAuthenticatesOriginalWithProgress() throws Exception {
        Fixture f = new Fixture(true);
        Recording sink = new Recording();
        BackupRestorer.MoveOperations moves = (from, to, options) -> {
            if (from.getParent().getFileName().toString().equals("worldbackup-tmp")) throw new IOException("promotion");
            Files.move(from, to, options);
        };
        BackupException failure = assertThrows(BackupException.class, () -> f.restorer(moves)
            .restore(f.game, f.saves, "World", f.repo, "v3", sink));
        assertEquals("worldbackup.error.restore_swap", failure.getTranslationKey());
        assertEquals("current", new String(Files.readAllBytes(f.world.resolve("current.dat")), StandardCharsets.UTF_8));
        assertNotNull(sink.first(ProgressStage.RESTORE_ROLLBACK));
        assertEquals(2, sink.events(ProgressStage.RESTORE_VERIFY_SAFETY).size());
    }

    @Test public void recoveryReadsRemainReportedAndTamperedSafetyCannotPass() throws Exception {
        Fixture f = new Fixture(true);
        Recording sink = new Recording();
        BackupRestorer.MoveOperations moves = (from, to, options) -> {
            Files.move(from, to, options);
            if (to.getParent().getFileName().toString().equals("restore-safety")) {
                Files.write(to.resolve("current.dat"), "tampered".getBytes(StandardCharsets.UTF_8));
            }
        };
        BackupException failure = assertThrows(BackupException.class, () -> f.restorer(moves)
            .restore(f.game, f.saves, "World", f.repo, "v3", sink));
        assertEquals("worldbackup.error.restore_rollback", failure.getTranslationKey());
        assertTrue(failure.getArguments()[0].toString().contains("worldbackup-tmp"));
        assertNotNull(sink.first(ProgressStage.RESTORE_VERIFY_SAFETY));
        assertEquals(2, sink.events(ProgressStage.RESTORE_VERIFY_TEMP).size());
    }

    @Test public void unexpectedFileAndDirectoryStillFailStrictFinalVerification() throws Exception {
        for (boolean directory : new boolean[] { false, true }) {
            Fixture f = new Fixture(false);
            Recording sink = new Recording();
            BackupRestorer.MoveOperations moves = (from, to, options) -> {
                Files.move(from, to, options);
                if (to.equals(f.world)) {
                    if (directory) Files.createDirectory(to.resolve("unexpected"));
                    else Files.write(to.resolve("unexpected"), new byte[] { 1, 2, 3 });
                }
            };
            BackupException failure = assertThrows(BackupException.class, () -> f.restorer(moves)
                .restore(f.game, f.saves, "World", f.repo, "v3", sink));
            assertEquals("worldbackup.error.restore_rollback", failure.getTranslationKey());
            assertFalse(sink.first(ProgressStage.RESTORE_VERIFY_FINAL).complete);
        }
    }

    @Test public void ordinaryBeginAdvanceCompleteFailuresDoNotAlterRestoreOrRollbackRecoveryPath() throws Exception {
        for (int mode : new int[] { 0, 1, 3 }) {
            final int throwMode = mode;
            ProgressSink broken = (stage, unit, total) -> {
                if (throwMode == 0) throw new IllegalStateException("begin");
                return new ProgressStep() {
                    public void advance(long value) { if (throwMode == 1) throw new IllegalStateException("advance"); }
                    public void set(long value) { if (throwMode == 2) throw new IllegalStateException("set"); }
                    public void complete() { if (throwMode == 3) throw new IllegalStateException("complete"); }
                };
            };
            Fixture success = new Fixture(true);
            assertEquals(success.world, success.restorer(null).restore(success.game, success.saves,
                "World", success.repo, "v3", broken));
            Fixture failure = new Fixture(true);
            BackupRestorer.MoveOperations moves = (from, to, options) -> {
                if (from.getParent().getFileName().toString().equals("worldbackup-tmp")
                        || from.getParent().getFileName().toString().equals("restore-safety")) throw new IOException("blocked");
                Files.move(from, to, options);
            };
            BackupException error = assertThrows(BackupException.class, () -> failure.restorer(moves)
                .restore(failure.game, failure.saves, "World", failure.repo, "v3", broken));
            assertEquals("worldbackup.error.restore_rollback", error.getTranslationKey());
            assertEquals(failure.game.resolve("worldbackup-tmp").resolve("World-test-id").toString(),
                error.getArguments()[0]);
        }
    }

    @Test public void fallbackRecoveryAuthenticatesOriginalSafetyAfterRejectingDamagedTemporary() throws Exception {
        Fixture f = new Fixture(true);
        Recording sink = new Recording();
        BackupRestorer.MoveOperations moves = (from, to, options) -> {
            if (from.getParent().getFileName().toString().equals("worldbackup-tmp")) {
                Files.write(from.resolve("level.dat"), new byte[] { 8 });
                throw new IOException("promotion blocked");
            }
            if (from.getParent().getFileName().toString().equals("restore-safety")) throw new IOException("rollback blocked");
            Files.move(from, to, options);
        };
        BackupException failure = assertThrows(BackupException.class, () -> f.restorer(moves)
            .restore(f.game, f.saves, "World", f.repo, "v3", sink));
        assertEquals("worldbackup.error.restore_rollback", failure.getTranslationKey());
        assertTrue(failure.getArguments()[0].toString().contains("restore-safety"));
        assertEquals(2, sink.events(ProgressStage.RESTORE_VERIFY_TEMP).size());
        List<Event> checks = sink.events(ProgressStage.RESTORE_VERIFY_SAFETY);
        assertEquals(2, checks.size());
        assertTrue(checks.get(1).complete);
        assertEquals("current".length(), checks.get(1).work);
    }

    private final class Fixture {
        final Path game, saves, world, repo;
        final BackupCatalog catalog = BackupCatalog.empty("World", "World");
        Fixture(boolean original) throws Exception {
            game = temp.newFolder().toPath(); saves = Files.createDirectory(game.resolve("saves"));
            world = saves.resolve("World"); repo = Files.createDirectory(game.resolve("backups"));
            if (original) { Files.createDirectory(world); Files.write(world.resolve("current.dat"), "current".getBytes(StandardCharsets.UTF_8)); }
            for (int n = 1; n <= 3; n++) {
                Path source = temp.newFolder().toPath();
                Files.write(source.resolve("level.dat"), payload(n).getBytes(StandardCharsets.UTF_8));
                Files.write(source.resolve("session.lock"), new byte[] { 1, 2, 3, 4 });
                SnapshotManifest manifest = new SnapshotManifest();
                for (String path : Arrays.asList("level.dat", "session.lock")) {
                    byte[] contents = Files.readAllBytes(source.resolve(path));
                    StringBuilder digest = new StringBuilder();
                    for (byte b : MessageDigest.getInstance("SHA-256").digest(contents)) digest.append(String.format("%02x", b & 255));
                    manifest.put(path, new FileFingerprint(contents.length, 0, digest.toString()));
                    Files.setLastModifiedTime(source.resolve(path), java.nio.file.attribute.FileTime.fromMillis(0));
                }
                List<String> included = n == 1 ? Arrays.asList("level.dat", "session.lock") : Collections.singletonList("level.dat");
                new ArchiveStore().write(repo, "v" + n + ".zip", source, manifest, included,
                    Collections.emptyList(), new BackupCancellation());
                catalog.add(new BackupVersion("v" + n, n, BackupTrigger.MANUAL,
                    n == 1 ? BackupMode.FULL : BackupMode.INCREMENTAL, "v" + n + ".zip",
                    n == 1 ? null : "v" + (n - 1), n == 1 ? null : "v1", n != 1,
                    0, 0, 0, manifest, n == 1 ? Collections.emptyList() : included, Collections.emptyList()));
            }
            new CatalogStore().save(repo, catalog);
        }
        String payload(int version) { char[] chars = new char[17000 + version]; Arrays.fill(chars, (char) ('a' + version)); return new String(chars); }
        BackupRestorer restorer(BackupRestorer.MoveOperations moves) {
            return new BackupRestorer(new ArchiveStore(), new CatalogStore(),
                moves == null ? (from, to, options) -> Files.move(from, to, options) : moves,
                () -> 0L, () -> "test-id");
        }
    }
    private static final class Event {
        final ProgressStage stage; final ProgressUnit unit; final long total;
        long work; int advances; boolean complete;
        Event(ProgressStage stage, ProgressUnit unit, long total) { this.stage = stage; this.unit = unit; this.total = total; }
    }
    private static final class Recording implements ProgressSink {
        final List<Event> recorded = new ArrayList<>();
        public ProgressStep begin(ProgressStage stage, ProgressUnit unit, long total) {
            Event event = new Event(stage, unit, total); recorded.add(event);
            return new ProgressStep() {
                public void advance(long amount) { event.work += amount; event.advances++; }
                public void set(long amount) { event.work = amount; }
                public void complete() { event.complete = true; }
            };
        }
        Event first(ProgressStage stage) { return events(stage).get(0); }
        List<Event> events(ProgressStage stage) { List<Event> result = new ArrayList<>(); for (Event event : recorded) if (event.stage == stage) result.add(event); return result; }
        List<ProgressStage> stages() { List<ProgressStage> result = new ArrayList<>(); for (Event event : recorded) result.add(event.stage); return result; }
        ProgressSink and(ProgressSink other) { return (stage, unit, total) -> {
            ProgressStep one = begin(stage, unit, total), two = other.begin(stage, unit, total);
            return new ProgressStep() {
                public void advance(long n) { one.advance(n); two.advance(n); }
                public void set(long n) { one.set(n); two.set(n); }
                public void complete() { one.complete(); two.complete(); }
            };
        }; }
    }
}
