package com.rlcmj.worldbackup.client;

import org.junit.Test;
import org.junit.After;
import com.rlcmj.worldbackup.progress.*;
import java.util.Queue;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static org.junit.Assert.*;

public class BackupManagerProgressTest {
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    @After public void close() { worker.shutdownNow(); }
    @Test public void loadControllerAcceptsAnOperationScopedProgressSink() {
        boolean found = false;
        for (java.lang.reflect.Method method : BackupManagerLoadController.class.getDeclaredMethods()) {
            if ("startWithProgress".equals(method.getName())) found = true;
        }
        assertTrue("manager loading must expose startWithProgress", found);
    }

    @Test public void workerResultWaitsForClientPublicationAndPollingDoesNotResetClock() throws Exception {
        Queue<Runnable> client = new ConcurrentLinkedQueue<>();
        AtomicLong clock = new AtomicLong(100);
        BackupManagerLoadController<String> controller = new BackupManagerLoadController<>(worker, client::add, clock::get);
        AtomicReference<String> value = new AtomicReference<>();
        controller.startWithProgress((cancel, sink) -> {
            sink.begin(ProgressStage.READ_CATALOG, ProgressUnit.NONE, -1).complete();
            return "ready";
        }, completion(value));
        long id = controller.getProgress().getOperationId();
        await(() -> !client.isEmpty());
        assertEquals(ProgressStatus.RUNNING, controller.getProgress().getStatus());
        assertEquals(null, value.get());
        clock.set(200);
        assertEquals(100, controller.getProgress().getStartedNanos());
        assertEquals(id, controller.getProgress().getOperationId());
        client.remove().run();
        assertEquals("ready", value.get());
        assertEquals(ProgressStatus.SUCCEEDED, controller.getProgress().getStatus());
        controller.cancel();
        clock.set(300);
        controller.startWithProgress((cancel, sink) -> "again", completion(value));
        assertNotEquals(id, controller.getProgress().getOperationId());
        assertEquals(300, controller.getProgress().getStartedNanos());
    }

    @Test public void workerFailureIsRunningUntilClientPublishesFailure() throws Exception {
        Queue<Runnable> client = new ConcurrentLinkedQueue<>();
        BackupManagerLoadController<String> controller = new BackupManagerLoadController<>(worker, client::add);
        AtomicReference<Throwable> received = new AtomicReference<>();
        controller.startWithProgress((cancel, sink) -> { throw new java.io.IOException("bad catalog"); },
            new BackupManagerLoadController.Completion<String>() {
                public void succeeded(String value) { fail("must fail"); }
                public void failed(Throwable error) { received.set(error); }
            });
        await(() -> !client.isEmpty());
        assertEquals(ProgressStatus.RUNNING, controller.getProgress().getStatus());
        client.remove().run();
        assertEquals("bad catalog", received.get().getMessage());
        assertEquals(ProgressStatus.FAILED, controller.getProgress().getStatus());
    }

    @Test public void ordinaryTelemetryMistakesCannotTurnSuccessfulLoadIntoFailure() throws Exception {
        Queue<Runnable> client = new ConcurrentLinkedQueue<>();
        BackupManagerLoadController<String> controller = new BackupManagerLoadController<>(worker, client::add);
        AtomicReference<String> value = new AtomicReference<>();
        controller.startWithProgress((cancel, sink) -> {
            sink.begin(null, ProgressUnit.NONE, -1).complete();
            return "loaded";
        }, completion(value));
        await(() -> !client.isEmpty());
        client.remove().run();
        assertEquals("loaded", value.get());
        assertEquals(ProgressStatus.SUCCEEDED, controller.getProgress().getStatus());
    }

    @Test public void cancelledGenerationRejectsLateSinkAndQueuedCallback() throws Exception {
        Queue<Runnable> client = new ConcurrentLinkedQueue<>();
        BackupManagerLoadController<String> controller = new BackupManagerLoadController<>(worker, client::add);
        AtomicReference<ProgressSink> oldSink = new AtomicReference<>();
        AtomicReference<String> value = new AtomicReference<>();
        controller.startWithProgress((cancel, sink) -> { oldSink.set(sink); return "old"; }, completion(value));
        await(() -> !client.isEmpty());
        ProgressSnapshot old = controller.getProgress();
        controller.cancel();
        controller.startWithProgress((cancel, sink) -> {
            sink.begin(ProgressStage.CHECK_BACKUPS, ProgressUnit.BACKUPS, 0).complete(); return "new";
        }, completion(value));
        await(() -> client.size() == 2);
        oldSink.get().begin(ProgressStage.READ_CATALOG, ProgressUnit.NONE, -1).complete();
        while (!client.isEmpty()) client.remove().run();
        assertNotEquals(old.getOperationId(), controller.getProgress().getOperationId());
        assertEquals("new", value.get());
        assertEquals(ProgressStage.CHECK_BACKUPS, controller.getProgress().getStage());
    }

    @Test public void rejectedSchedulerRetainsPublicationForClientRetryAndCloseInvalidatesIt() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        BackupManagerLoadController<String> controller = new BackupManagerLoadController<>(worker,
            task -> { attempts.incrementAndGet(); throw new RejectedExecutionException(); });
        AtomicReference<String> value = new AtomicReference<>();
        controller.startWithProgress((cancel, sink) -> "ready", completion(value));
        await(() -> attempts.get() == 1);
        assertEquals(ProgressStatus.RUNNING, controller.getProgress().getStatus());
        assertNull(value.get());
        controller.retryPendingPublication();
        controller.retryPendingPublication();
        assertEquals("ready", value.get());
        assertTrue(controller.isLoaded());
        controller.startWithProgress((cancel, sink) -> "closed", completion(value));
        await(() -> attempts.get() == 2);
        controller.cancel();
        controller.retryPendingPublication();
        assertEquals("ready", value.get());
        assertEquals(ProgressStatus.CANCELLED, controller.getProgress().getStatus());
    }

    @Test public void schedulerExecuteThenThrowCannotRedeliverOrOverwriteNewGeneration() throws Exception {
        AtomicInteger callbacks = new AtomicInteger();
        AtomicInteger schedules = new AtomicInteger();
        AtomicReference<Runnable> oldPublication = new AtomicReference<>();
        Queue<Runnable> nextClient = new ConcurrentLinkedQueue<>();
        CountDownLatch delivered = new CountDownLatch(1);
        BackupManagerLoadController<String> controller = new BackupManagerLoadController<>(worker,
            task -> {
                if (schedules.incrementAndGet() == 1) {
                    oldPublication.set(task);
                    task.run();
                    throw new RejectedExecutionException();
                }
                nextClient.add(task);
            });
        controller.startWithProgress((cancel, sink) -> "ready", new BackupManagerLoadController.Completion<String>() {
            public void succeeded(String value) { callbacks.incrementAndGet(); delivered.countDown(); }
            public void failed(Throwable failure) { fail(); }
        });
        assertTrue(delivered.await(2, TimeUnit.SECONDS));
        worker.submit(() -> { }).get(2, TimeUnit.SECONDS);
        controller.retryPendingPublication();
        assertEquals(1, callbacks.get());
        assertEquals(ProgressStatus.SUCCEEDED, controller.getProgress().getStatus());
        AtomicReference<String> second = new AtomicReference<>();
        controller.startWithProgress((cancel, sink) -> "next", completion(second));
        await(() -> !nextClient.isEmpty());
        long newId = controller.getProgress().getOperationId();
        oldPublication.get().run();
        assertEquals(newId, controller.getProgress().getOperationId());
        assertEquals(ProgressStatus.RUNNING, controller.getProgress().getStatus());
        assertNull(second.get());
        nextClient.remove().run();
        controller.retryPendingPublication();
        assertEquals("next", second.get());
        assertEquals(1, callbacks.get());
    }

    @Test public void restoreResultSurvivesReloadAndReloadFailureSeparately() {
        GuiBackupManager.StatusState state = new GuiBackupManager.StatusState();
        state.completed("worldbackup.message.restore_success", new Object[0]);
        state.status("gui.worldbackup.status.loading", new Object[0]);
        assertEquals("worldbackup.message.restore_success", state.completedKey);
        state.status("worldbackup.error.archive_corrupt", new Object[] { "detail" });
        assertEquals("worldbackup.message.restore_success", state.completedKey);
        assertEquals("worldbackup.error.archive_corrupt", state.key);
        assertEquals("detail", state.arguments[0]);
    }

    @Test public void loadingAndConfirmationPanelsFitBeforeFooterAcrossSizes() {
        for (int width : new int[] { 200, 320, 432, 854 }) {
            for (int height : new int[] { 100, 180, 240, 480 }) {
                int top = GuiBackupManager.loadingPanelTop(9, true);
                int panel = GuiBackupManager.loadingPanelHeight(width, height, 9, true);
                assertTrue(top >= 34);
                assertTrue(panel >= 0);
                if (panel > 0) assertTrue(top + panel <= GuiBackupManager.statusTop(width, height) - 3);
                int[] layout = GuiRestoreConfirm.contentLayout(height, 9);
                assertTrue(layout[0] >= 0);
                assertTrue(layout[1] >= layout[0] + 3 * 12);
                assertTrue(layout[2] >= 0);
                assertTrue(layout[1] + layout[2] <= layout[3] - 4);
                assertTrue(layout[3] + 20 <= height);
            }
        }
    }

    @Test public void wrappedConfirmationReservesEveryTextLineBeforeFittingPanelAndButtons() {
        for (int textLines : new int[] { 3, 5, 8, 12 }) {
            int[] layout = GuiRestoreConfirm.contentLayout(240, 9, textLines);
            assertTrue(layout[1] >= layout[0] + textLines * 12);
            assertTrue(layout[1] + layout[2] <= layout[3] - 4);
            assertTrue(layout[3] + 20 <= 240);
            assertTrue(layout[2] <= ProgressDisplayModel.height(9));
        }
    }

    @Test public void tinyWindowCannotPlaceWrappedTextOrPanelOverConfirmationButtons() {
        int[] layout = GuiRestoreConfirm.contentLayout(100, 9, 10);
        assertTrue("clipped confirmation content must end before the buttons", layout[1] <= layout[3] - 4);
        assertEquals(0, layout[2]);
        assertFalse(GuiRestoreConfirm.confirmationFits(100, 9, 10));
        assertTrue(GuiRestoreConfirm.confirmationFits(240, 9, 10));
        assertTrue(layout[4] <= layout[3] - 12);
        assertTrue(GuiRestoreConfirm.textLineVisible(layout[0], 9, layout[4]));
        assertFalse(GuiRestoreConfirm.textLineVisible(layout[0] + 9 * 12, 9, layout[4]));
    }

    @Test public void clippedConfirmationHasLocalizedResizeGuidance() throws Exception {
        for (String language : new String[] { "en_us", "zh_cn" }) {
            String text = new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(
                "src/main/resources/assets/worldbackup/lang/" + language + ".lang")),
                java.nio.charset.StandardCharsets.UTF_8);
            assertTrue(text.matches("(?s).*gui\\.worldbackup\\.confirm_restore\\.resize=[^\\r\\n]+.*"));
        }
    }

    private static BackupManagerLoadController.Completion<String> completion(AtomicReference<String> value) {
        return new BackupManagerLoadController.Completion<String>() {
            public void succeeded(String result) { value.set(result); }
            public void failed(Throwable failure) { throw new AssertionError(failure); }
        };
    }
    private static void await(java.util.function.BooleanSupplier ready) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!ready.getAsBoolean() && System.nanoTime() < deadline) Thread.yield();
        assertTrue(ready.getAsBoolean());
    }
}
