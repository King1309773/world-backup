package com.rlcmj.worldbackup.client;

import com.rlcmj.worldbackup.core.*;
import com.rlcmj.worldbackup.progress.*;
import com.rlcmj.worldbackup.storage.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.junit.Assert.*;

public class BackupManagerListLoaderTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    @After public void close() { worker.shutdownNow(); }

    @Test public void realFirstArchiveBlocksAfterMetadataAndEachResultUnlocksOnlyItsRow() throws Exception {
        Path repo = repository("blocking", "World", "new", "old");
        CountDownLatch firstRead = new CountDownLatch(1), releaseFirst = new CountDownLatch(1);
        CountDownLatch secondRead = new CountDownLatch(1), releaseSecond = new CountDownLatch(1);
        AtomicInteger reads = new AtomicInteger();
        BackupRestorer restorer = BackupListTestReaders.observing((archive, cancel) -> {
            int number = reads.incrementAndGet();
            (number == 1 ? firstRead : secondRead).countDown();
            awaitLatch(number == 1 ? releaseFirst : releaseSecond);
        });
        BackupManagerListLoader loader = new BackupManagerListLoader(new BackupManagerService(), restorer);
        Queue<Runnable> client = new ConcurrentLinkedQueue<>();
        BackupManagerLoadController<BackupListState> controller = new BackupManagerLoadController<>(worker, client::add);
        AtomicReference<BackupListState> shown = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        controller.startStreaming((cancel, progress, updated) -> loader.loadBackups(repo, "World", cancel, progress, updated),
            shown::set, completion(shown, failure));
        assertTrue(firstRead.await(2, TimeUnit.SECONDS));
        drain(client);
        assertNotNull(shown.get());
        assertEquals(0, shown.get().getCheckedCount());
        assertFalse(shown.get().isRecoverable("new"));
        assertFalse(controller.isLoaded());
        releaseFirst.countDown();
        assertTrue(secondRead.await(2, TimeUnit.SECONDS));
        drain(client);
        assertTrue(shown.get().isRecoverable("new"));
        assertFalse(shown.get().isChecked("old"));
        assertEquals(1, shown.get().getCheckedCount());
        assertFalse(controller.isLoaded());
        releaseSecond.countDown();
        worker.submit(() -> { }).get(2, TimeUnit.SECONDS);
        drain(client);
        assertNull(failure.get());
        assertTrue(controller.isLoaded());
        assertEquals(2, shown.get().getCheckedCount());
    }

    @Test public void loadUsesOneBatchCacheForHiddenDependenciesAndFreshCacheOnReload() throws Exception {
        Path repo = temp.newFolder("shared").toPath();
        Path source = temp.newFolder("source-shared").toPath();
        BackupCatalog catalog = BackupCatalog.empty("World", "World");
        catalog.add(BackupListStateTest.version("base", 1, false));
        for (String id : Arrays.asList("a", "b")) {
            catalog.add(new BackupVersion(id, 2, BackupTrigger.MANUAL, BackupMode.INCREMENTAL,
                id + ".zip", "base", "base", true, 0, 0, 0, new SnapshotManifest(),
                Collections.emptyList(), Collections.emptyList()));
        }
        for (BackupVersion version : catalog.getVersions()) writeArchive(repo, source, version.getArchiveName());
        new CatalogStore().save(repo, catalog);
        AtomicInteger reads = new AtomicInteger();
        BackupManagerListLoader loader = new BackupManagerListLoader(new BackupManagerService(),
            BackupListTestReaders.observing((archive, cancel) -> reads.incrementAndGet()));
        List<BackupListState> updates = new ArrayList<>();
        BackupListState result = loader.loadBackups(repo, "World", new BackupCancellation(), ProgressSink.NONE, updates::add);
        assertEquals(3, reads.get());
        assertEquals(3, updates.size());
        assertEquals("a", updates.get(1).getVersions().get(0).getId());
        assertTrue(updates.get(1).isRecoverable("a"));
        assertFalse(updates.get(1).isChecked("b"));
        assertEquals(2, result.getTotalCount());
        assertEquals(2, result.getCheckedCount());
        loader.loadBackups(repo, "World", new BackupCancellation(), ProgressSink.NONE, state -> { });
        assertEquals(6, reads.get());
    }

    @Test public void failureAfterFirstResultKeepsAcceptedMetadataAndOutcomeButNeverCompletesLoad() throws Exception {
        Path repo = repository("partial", "World", "new", "old");
        AtomicInteger reads = new AtomicInteger();
        BackupManagerListLoader loader = new BackupManagerListLoader(new BackupManagerService(),
            BackupListTestReaders.observing((archive, cancel) -> {
                if (reads.incrementAndGet() == 2) throw new IllegalStateException("reader failed");
            }));
        Queue<Runnable> client = new ConcurrentLinkedQueue<>();
        BackupManagerLoadController<BackupListState> controller = new BackupManagerLoadController<>(worker, client::add);
        AtomicReference<BackupListState> shown = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        controller.startStreaming((cancel, progress, updated) -> loader.loadBackups(repo, "World", cancel, progress, updated),
            shown::set, completion(shown, failure));
        worker.submit(() -> { }).get(2, TimeUnit.SECONDS);
        drain(client);
        assertNotNull(failure.get());
        assertEquals(2, shown.get().getVersions().size());
        assertTrue(shown.get().isRecoverable("new"));
        assertFalse(shown.get().isChecked("old"));
        assertFalse(controller.isLoaded());
    }

    @Test public void corruptMismatchedAndNonregularIndexesFailBeforePublishingMetadata() throws Exception {
        Path corrupt = temp.newFolder("corrupt").toPath();
        Files.write(corrupt.resolve("index.json"), "invalid".getBytes(StandardCharsets.UTF_8));
        Path mismatch = repository("mismatch", "Other", "a");
        Path directory = temp.newFolder("directory-index").toPath();
        Files.createDirectory(directory.resolve("index.json"));
        Path fileRepo = Files.write(temp.getRoot().toPath().resolve("file-repo"), new byte[] { 1 });
        for (Path repo : Arrays.asList(corrupt, mismatch, directory, fileRepo)) {
            List<BackupListState> updates = new ArrayList<>();
            assertThrows(BackupException.class, () -> new BackupManagerListLoader().loadBackups(repo,
                "World", new BackupCancellation(), ProgressSink.NONE, updates::add));
            assertTrue(updates.isEmpty());
        }
    }

    @Test public void symbolicIndexIsRejectedBeforeMetadataEvenWhenItsTargetIsValid() throws Exception {
        Path target = repository("target", "World", "a");
        Path linked = temp.newFolder("linked").toPath();
        try { Files.createSymbolicLink(linked.resolve("index.json"), target.resolve("index.json")); }
        catch (java.io.IOException | UnsupportedOperationException | SecurityException unavailable) {
            Assume.assumeNoException("Symbolic links unavailable", unavailable);
        }
        List<BackupListState> updates = new ArrayList<>();
        assertThrows(BackupException.class, () -> new BackupManagerListLoader().loadBackups(linked,
            "World", new BackupCancellation(), ProgressSink.NONE, updates::add));
        assertTrue(updates.isEmpty());
    }

    @Test public void legitimateMissingRepositoryOrIndexAndEmptyCatalogPublishEmptyWithoutArchiveReads() throws Exception {
        Path existing = temp.newFolder("missing-index").toPath();
        Path empty = repository("empty", "World");
        AtomicInteger reads = new AtomicInteger();
        BackupManagerListLoader loader = new BackupManagerListLoader(new BackupManagerService(),
            BackupListTestReaders.observing((archive, cancel) -> reads.incrementAndGet()));
        for (Path repo : Arrays.asList(existing, temp.getRoot().toPath().resolve("missing-repo"), empty)) {
            List<BackupListState> updates = new ArrayList<>();
            BackupListState result = loader.loadBackups(repo, "World", new BackupCancellation(), ProgressSink.NONE, updates::add);
            assertEquals(1, updates.size());
            assertEquals(0, result.getTotalCount());
        }
        assertEquals(0, reads.get());
    }

    @Test public void cancellationBeforeLoadPublishesNothing() throws Exception {
        BackupCancellation cancellation = new BackupCancellation();
        cancellation.cancel();
        List<BackupListState> updates = new ArrayList<>();
        BackupException failure = assertThrows(BackupException.class, () -> new BackupManagerListLoader().loadBackups(
            temp.getRoot().toPath().resolve("missing"), "World", cancellation, ProgressSink.NONE, updates::add));
        assertEquals("worldbackup.error.cancelled", failure.getTranslationKey());
        assertTrue(updates.isEmpty());
    }

    @Test public void closeDuringBlockedRealArchiveRejectsLateOutcomesAndConfirmationReturnStartsFreshLoad() throws Exception {
        Path repo = repository("close-blocked", "World", "a");
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        BackupManagerListLoader loader = new BackupManagerListLoader(new BackupManagerService(),
            BackupListTestReaders.observing((archive, cancel) -> { entered.countDown(); awaitLatch(release); }));
        Queue<Runnable> client = new ConcurrentLinkedQueue<>();
        BackupManagerLoadController<BackupListState> controller = new BackupManagerLoadController<>(worker, client::add);
        AtomicReference<BackupListState> shown = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        controller.startStreaming((cancel, progress, updated) -> loader.loadBackups(repo, "World", cancel, progress, updated),
            shown::set, completion(shown, failure));
        assertTrue(entered.await(2, TimeUnit.SECONDS));
        drain(client);
        BackupListState old = shown.get();
        long operationId = controller.getProgress().getOperationId();
        controller.cancel();
        release.countDown();
        worker.submit(() -> { }).get(2, TimeUnit.SECONDS);
        drain(client);
        assertSame(old, shown.get());
        assertEquals(0, old.getCheckedCount());
        assertNull(failure.get());
        assertFalse(controller.isLoaded());
        controller.startStreaming((cancel, progress, updated) -> new BackupManagerListLoader().loadBackups(
            repo, "World", cancel, progress, updated), shown::set, completion(shown, failure));
        worker.submit(() -> { }).get(2, TimeUnit.SECONDS);
        drain(client);
        assertNotEquals(operationId, controller.getProgress().getOperationId());
        assertTrue(controller.isLoaded());
        assertTrue(shown.get().isRecoverable("a"));
    }

    @Test public void corruptArchiveCompletesOnlyItsExplicitUnavailableResult() throws Exception {
        Path repo = repository("bad-archive", "World", "new", "old");
        Files.write(repo.resolve("new.zip"), new byte[] {1, 2, 3});
        List<BackupListState> states = new ArrayList<>();
        BackupListState last = new BackupManagerListLoader().loadBackups(repo, "World",
            new BackupCancellation(), ProgressSink.NONE, states::add);
        assertEquals(3, states.size());
        assertEquals(1, states.get(1).getCheckedCount());
        assertTrue(states.get(1).isChecked("new"));
        assertFalse(states.get(1).isRecoverable("new"));
        assertNotNull(states.get(1).getErrorKey("new"));
        assertFalse(states.get(1).isChecked("old"));
        assertEquals(2, last.getCheckedCount());
        assertTrue(last.isRecoverable("old"));
    }

    @Test public void changingSelectionPrioritizesOnlyTheNextArchive() throws Exception {
        Path repo = repository("priority", "World", "a", "b", "c", "d");
        checkSelectionPriority(repo, false);
        checkSelectionPriority(repo, true);
    }

    private void checkSelectionPriority(Path repo, boolean prioritize) throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        CountDownLatch earlierRead = new CountDownLatch(1), releaseEarlier = new CountDownLatch(1);
        List<String> reads = new ArrayList<>();
        AtomicReference<BackupListState> shown = new AtomicReference<>();
        BackupManagerListLoader loader = new BackupManagerListLoader(new BackupManagerService(),
            BackupListTestReaders.observing((archive, cancel) -> {
                reads.add(archive.getFileName().toString());
                if (reads.size() == 1) {
                    entered.countDown();
                    awaitLatch(release);
                }
                if ("b.zip".equals(archive.getFileName().toString())) {
                    earlierRead.countDown();
                    awaitLatch(releaseEarlier);
                }
            }));
        BackupManagerListLoader.Session session = new BackupManagerListLoader.Session();
        Future<BackupListState> result = worker.submit(() -> loader.loadBackups(repo, "World",
            new BackupCancellation(), ProgressSink.NONE, shown::set, session));
        assertTrue(entered.await(2, TimeUnit.SECONDS));
        if (prioritize) {
            session.prefer("c");
            session.prefer("d");
        }
        release.countDown();
        assertTrue(earlierRead.await(2, TimeUnit.SECONDS));
        try {
            assertTrue(shown.get().isRecoverable("a"));
            assertEquals(prioritize, GuiBackupManager.backupRestoreEnabled(
                shown.get().isRecoverable("d"), true, false, true, false));
            assertFalse(shown.get().isChecked("b"));
        } finally {
            releaseEarlier.countDown();
        }
        assertEquals(4, result.get(2, TimeUnit.SECONDS).getCheckedCount());
        assertEquals(prioritize ? Arrays.asList("a.zip", "d.zip", "b.zip", "c.zip")
            : Arrays.asList("a.zip", "b.zip", "c.zip", "d.zip"), reads);
    }

    @Test public void resumeReauthenticatesBeforeReusingCompletedResults() throws Exception {
        Path repo = repository("resume", "World", "a", "b");
        List<String> reads = new ArrayList<>();
        BackupManagerListLoader loader = new BackupManagerListLoader(new BackupManagerService(),
            BackupListTestReaders.observing((archive, cancel) ->
                reads.add(archive.getFileName().toString())));
        BackupManagerListLoader.Session session = new BackupManagerListLoader.Session();
        BackupCancellation first = new BackupCancellation();
        assertThrows(BackupException.class, () -> loader.loadBackups(repo, "World", first,
            ProgressSink.NONE, state -> { if (state.isChecked("a")) first.cancel(); }, session));
        List<BackupListState> updates = new ArrayList<>();
        loader.loadBackups(repo, "World", new BackupCancellation(), ProgressSink.NONE, updates::add, session);
        assertEquals(Arrays.asList("a.zip", "b.zip"), reads);
        assertTrue(updates.get(0).isRecoverable("a"));
        assertFalse(updates.get(0).isChecked("b"));

        Path index = repo.resolve("index.json");
        java.nio.file.attribute.FileTime mtime = Files.getLastModifiedTime(index);
        byte[] bytes = Files.readAllBytes(index);
        // Alter whitespace inside the valid JSON without changing its length or time.
        for (int i = 1; i < bytes.length - 1; i++) {
            if (bytes[i] == '\n') {
                bytes[i] = '\r';
                break;
            }
        }
        Files.write(index, bytes);
        Files.setLastModifiedTime(index, mtime);
        updates.clear();
        loader.loadBackups(repo, "World", new BackupCancellation(), ProgressSink.NONE, updates::add, session);
        assertEquals(Arrays.asList("a.zip", "b.zip", "a.zip", "b.zip"), reads);
        assertEquals(0, updates.get(0).getCheckedCount());
    }

    @Test public void resumeDropsAnArchiveReadThatReturnsAfterPreviousGenerationCancels() throws Exception {
        Path repo = repository("resume-late", "World", "a", "b");
        CountDownLatch lateRead = new CountDownLatch(1), releaseLateRead = new CountDownLatch(1);
        List<String> reads = new ArrayList<>();
        BackupManagerListLoader loader = new BackupManagerListLoader(new BackupManagerService(),
            BackupListTestReaders.observing((archive, cancel) -> reads.add(archive.getFileName().toString()),
                (archive, cancel) -> {
                    if (reads.size() != 2) return;
                    lateRead.countDown();
                    try { awaitLatch(releaseLateRead); }
                    catch (BackupException interrupted) {
                        // The instrumented archive reader still returns its completed read.
                    }
                }));
        Queue<Runnable> client = new ConcurrentLinkedQueue<>();
        BackupManagerLoadController<BackupListState> controller =
            new BackupManagerLoadController<>(worker, client::add);
        AtomicReference<BackupListState> shown = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        BackupManagerListLoader.Session session = new BackupManagerListLoader.Session();
        BackupManagerLoadController.StreamingLoadOperation<BackupListState> load =
            (cancel, progress, updated) -> loader.loadBackups(repo, "World", cancel, progress, updated, session);
        controller.startStreaming(load, shown::set, completion(shown, failure));
        assertTrue(lateRead.await(2, TimeUnit.SECONDS));
        drain(client);
        assertTrue(shown.get().isRecoverable("a"));
        assertFalse(shown.get().isChecked("b"));
        long priorOperation = controller.getProgress().getOperationId();
        controller.cancel();
        releaseLateRead.countDown();
        controller.startStreaming(load, shown::set, completion(shown, failure));
        worker.submit(() -> { }).get(2, TimeUnit.SECONDS);
        drain(client);
        assertNull(failure.get());
        assertNotEquals(priorOperation, controller.getProgress().getOperationId());
        assertTrue(controller.isLoaded());
        assertEquals(Arrays.asList("a.zip", "b.zip", "b.zip"), reads);
        assertEquals(2, shown.get().getCheckedCount());
    }

    @Test public void changingRepositoryOrWorldAndFailedChecksDiscardPriorResults() throws Exception {
        Path repo = repository("original", "World", "a", "b");
        Path alternate = repository("alternate", "World", "a", "b");
        BackupManagerListLoader loader = new BackupManagerListLoader();
        BackupManagerListLoader.Session session = new BackupManagerListLoader.Session();
        List<BackupListState> updates = new ArrayList<>();
        loader.loadBackups(repo, "World", new BackupCancellation(), ProgressSink.NONE, updates::add, session);

        updates.clear();
        loader.loadBackups(alternate, "World", new BackupCancellation(), ProgressSink.NONE, updates::add, session);
        assertEquals(0, updates.get(0).getCheckedCount());

        updates.clear();
        assertThrows(BackupException.class, () -> loader.loadBackups(alternate, "Other", new BackupCancellation(),
            ProgressSink.NONE, updates::add, session));
        assertTrue(updates.isEmpty());

        Path archive = alternate.resolve("b.zip");
        byte[] bytes = Files.readAllBytes(archive);
        Files.write(archive, new byte[] {1, 2, 3});
        BackupListState failed = loader.loadBackups(alternate, "World", new BackupCancellation(),
            ProgressSink.NONE, updates::add, session);
        assertEquals(0, updates.get(0).getCheckedCount());
        assertTrue(failed.isChecked("b"));
        assertFalse(failed.isRecoverable("b"));

        updates.clear();
        Files.write(archive, bytes);
        BackupListState repaired = loader.loadBackups(alternate, "World", new BackupCancellation(),
            ProgressSink.NONE, updates::add, session);
        assertEquals(0, updates.get(0).getCheckedCount());
        assertTrue(repaired.isRecoverable("b"));
    }

    @Test public void restoredListAvailabilityDoesNotAuthorizeDamagedArchive() throws Exception {
        Path repo = repository("advisory", "World", "a");
        BackupManagerListLoader loader = new BackupManagerListLoader();
        BackupManagerListLoader.Session session = new BackupManagerListLoader.Session();
        loader.loadBackups(repo, "World", new BackupCancellation(), ProgressSink.NONE, state -> { }, session);
        Files.write(repo.resolve("a.zip"), new byte[] {1, 2, 3});
        assertTrue(loader.loadBackups(repo, "World", new BackupCancellation(), ProgressSink.NONE,
            state -> { }, session).isRecoverable("a"));

        Path game = temp.newFolder("game").toPath();
        Path saves = Files.createDirectory(game.resolve("saves"));
        Path world = Files.createDirectory(saves.resolve("World"));
        Path original = Files.write(world.resolve("existing.dat"), new byte[] {4});
        BackupException failure = assertThrows(BackupException.class,
            () -> new BackupRestorer().restore(game, saves, "World", repo, "a"));
        assertEquals("worldbackup.error.archive_corrupt", failure.getTranslationKey());
        assertArrayEquals(new byte[] {4}, Files.readAllBytes(original));
    }

    @Test public void cancellationFromFinalResultStillAllowsResumeWithoutArchiveReads() throws Exception {
        Path repo = repository("resume-complete", "World", "a");
        AtomicInteger reads = new AtomicInteger();
        BackupManagerListLoader loader = new BackupManagerListLoader(new BackupManagerService(),
            BackupListTestReaders.observing((archive, cancel) -> reads.incrementAndGet()));
        BackupManagerListLoader.Session session = new BackupManagerListLoader.Session();
        BackupCancellation first = new BackupCancellation();
        BackupException cancelled = assertThrows(BackupException.class, () -> loader.loadBackups(
            repo, "World", first, ProgressSink.NONE,
            state -> { if (state.isChecked("a")) first.cancel(); }, session));
        assertEquals("worldbackup.error.cancelled", cancelled.getTranslationKey());

        List<BackupListState> updates = new ArrayList<>();
        BackupListState result = loader.loadBackups(repo, "World", new BackupCancellation(),
            ProgressSink.NONE, updates::add, session);
        assertEquals(1, reads.get());
        assertEquals(1, updates.size());
        assertTrue(result.isRecoverable("a"));
    }

    @Test public void progressiveCasLoadPublishesInitialDiskStatsImmediatelyAndReclaimableStatsOnCompletion() throws Exception {
        Path repo = temp.newFolder("cas-progressive").toPath();
        byte[] live = new byte[4096];
        byte[] dead = new byte[2048];
        new Random(33L).nextBytes(live);
        new Random(34L).nextBytes(dead);
        String shaLive = PackStoreTestHelper.writeCasFixture(repo, "World", "v1", live, dead);

        List<BackupListState> updates = new ArrayList<>();
        BackupListState finalState = new BackupManagerListLoader().loadBackups(repo, "World",
            new BackupCancellation(), ProgressSink.NONE, updates::add);
        assertFalse(updates.isEmpty());
        BackupListState firstPublished = updates.get(0);
        assertTrue(firstPublished.getStorageStats().isMeasured());
        assertTrue(firstPublished.getStorageStats().getDiskBytes() > 6000L);
        assertFalse("Initial CAS publication must not wait for recipe verification",
            firstPublished.getStorageStats().isReclaimableKnown());

        BackupListState lastStreamed = updates.get(updates.size() - 1);
        assertTrue(lastStreamed.getStorageStats().isReclaimableKnown());
        assertEquals(dead.length, lastStreamed.getStorageStats().getReclaimableBytes());

        assertTrue(finalState.isRecoverable("v1"));
        assertTrue(finalState.getStorageStats().isReclaimableKnown());
        assertEquals(dead.length, finalState.getStorageStats().getReclaimableBytes());
        assertNotNull(shaLive);
    }

    @Test public void concurrentCatalogMutationDuringValidationSkipsStaleReclaimableEstimate() throws Exception {
        Path repo = temp.newFolder("cas-concurrent").toPath();
        byte[] live1 = new byte[2048];
        byte[] dead1 = new byte[1024];
        new Random(51L).nextBytes(live1);
        new Random(52L).nextBytes(dead1);
        PackStoreTestHelper.writeCasFixture(repo, "World", "v1", live1, dead1);

        BackupListState finalState = new BackupManagerListLoader().loadBackups(repo, "World",
            new BackupCancellation(), ProgressSink.NONE, state -> {
                if (state.isChecked("v1")) {
                    try {
                        // Simulate a concurrent backup committing v2 to index.json right before postLock!
                        byte[] live2 = new byte[4096];
                        new Random(53L).nextBytes(live2);
                        PackStoreTestHelper.appendSecondCasVersion(repo, "World", "v2", live2);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
            });
        assertFalse("Must not classify newly committed pack blobs as dead against stale catalog",
            finalState.getStorageStats().isReclaimableKnown());
    }

    @Test public void hasCatalogFailsClosedOnNullOrNonNumberDosAttributes() throws Exception {
        Path repo = repository("dos-fail-closed", "World", "v1");
        BackupException nullErr = assertThrows(BackupException.class,
            () -> BackupManagerListLoader.hasCatalog(repo, p -> null));
        assertEquals("worldbackup.error.path_escape", nullErr.getTranslationKey());

        BackupException strErr = assertThrows(BackupException.class,
            () -> BackupManagerListLoader.hasCatalog(repo, p -> "unexpected"));
        assertEquals("worldbackup.error.path_escape", strErr.getTranslationKey());

        assertTrue("UnsupportedOperationException indicates non-DOS FS and must allow regular repo",
            BackupManagerListLoader.hasCatalog(repo, p -> {
                throw new UnsupportedOperationException("no dos");
            }));
    }

    private Path repository(String folder, String worldId, String... ids) throws Exception {
        Path repo = temp.newFolder(folder).toPath(), source = temp.newFolder(folder + "-source").toPath();
        BackupCatalog catalog = BackupCatalog.empty(worldId, worldId);
        long time = ids.length;
        for (String id : ids) {
            BackupVersion version = BackupListStateTest.version(id, time--, true);
            catalog.add(version);
            writeArchive(repo, source, version.getArchiveName());
        }
        new CatalogStore().save(repo, catalog);
        return repo;
    }
    private static void writeArchive(Path repo, Path source, String name) throws Exception {
        new ArchiveStore().write(repo, name, source, new SnapshotManifest(),
            Collections.emptyList(), Collections.emptyList(), new BackupCancellation());
    }
    private static void awaitLatch(CountDownLatch latch) throws BackupException {
        try { if (!latch.await(2, TimeUnit.SECONDS)) throw new AssertionError("reader not released"); }
        catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new BackupException("worldbackup.error.cancelled", failure); }
    }
    private static void drain(Queue<Runnable> client) { while (!client.isEmpty()) client.remove().run(); }
    private static BackupManagerLoadController.Completion<BackupListState> completion(
            AtomicReference<BackupListState> value, AtomicReference<Throwable> error) {
        return new BackupManagerLoadController.Completion<BackupListState>() {
            public void succeeded(BackupListState result) { value.set(result); }
            public void failed(Throwable failure) { error.set(failure); }
        };
    }
}
