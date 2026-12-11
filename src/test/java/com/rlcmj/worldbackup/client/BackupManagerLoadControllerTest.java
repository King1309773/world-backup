package com.rlcmj.worldbackup.client;

import com.rlcmj.worldbackup.core.BackupCancellation;
import org.junit.After;
import org.junit.Test;

import java.util.Queue;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import com.rlcmj.worldbackup.progress.ProgressStatus;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class BackupManagerLoadControllerTest {
    private final ExecutorService worker = Executors.newSingleThreadExecutor();

    @After public void stopWorker() {
        worker.shutdownNow();
    }

    @Test
    public void blockingLoadStartsQuicklyAndPublishesOnlyOnClientScheduler() throws Exception {
        Queue<Runnable> clientTasks = new ConcurrentLinkedQueue<>();
        BackupManagerLoadController<String> controller =
            new BackupManagerLoadController<>(worker, clientTasks::add);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<String> published = new AtomicReference<>();
        AtomicReference<Thread> callbackThread = new AtomicReference<>();

        long started = System.nanoTime();
        controller.start(cancellation -> {
            entered.countDown();
            release.await();
            return "loaded";
        }, completion(published, callbackThread));

        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 500L);
        assertTrue(entered.await(2, TimeUnit.SECONDS));
        assertTrue(controller.isLoading());
        assertFalse(controller.isLoaded());
        assertEquals(null, published.get());

        release.countDown();
        await(() -> !clientTasks.isEmpty());
        assertEquals(null, published.get());
        Thread clientThread = Thread.currentThread();
        clientTasks.remove().run();

        assertEquals("loaded", published.get());
        assertEquals(clientThread, callbackThread.get());
        assertFalse(controller.isLoading());
        assertTrue(controller.isLoaded());
    }

    @Test
    public void cancelledOldGenerationCannotOverwriteNewResult() throws Exception {
        Queue<Runnable> clientTasks = new ConcurrentLinkedQueue<>();
        BackupManagerLoadController<String> controller =
            new BackupManagerLoadController<>(worker, clientTasks::add);
        CountDownLatch oldEntered = new CountDownLatch(1);
        AtomicReference<String> published = new AtomicReference<>();

        controller.start(cancellation -> {
            oldEntered.countDown();
            while (!cancellation.isCancelled()) Thread.yield();
            return "old";
        }, completion(published, new AtomicReference<Thread>()));
        assertTrue(oldEntered.await(2, TimeUnit.SECONDS));

        controller.start(cancellation -> "new",
            completion(published, new AtomicReference<Thread>()));
        // A cancelled worker may be discarded before it asks for a client task.
        worker.submit(() -> { }).get(2, TimeUnit.SECONDS);
        await(() -> !clientTasks.isEmpty());
        while (!clientTasks.isEmpty()) clientTasks.remove().run();

        assertEquals("new", published.get());
        assertTrue(controller.isLoaded());
    }

    @Test
    public void failedLoadCanReloadAndPublishCurrentDiskState() throws Exception {
        Queue<Runnable> clientTasks = new ConcurrentLinkedQueue<>();
        BackupManagerLoadController<String> controller =
            new BackupManagerLoadController<>(worker, clientTasks::add);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicReference<String> published = new AtomicReference<>();
        controller.start(cancellation -> {
            throw new java.io.IOException("delete failed");
        }, new BackupManagerLoadController.Completion<String>() {
            @Override public void succeeded(String value) { published.set(value); }
            @Override public void failed(Throwable thrown) { failure.set(thrown); }
        });
        await(() -> !clientTasks.isEmpty());
        clientTasks.remove().run();
        assertFalse(controller.isLoaded());
        assertEquals("delete failed", failure.get().getMessage());

        controller.start(cancellation -> "actual-disk-state",
            completion(published, new AtomicReference<Thread>()));
        await(() -> !clientTasks.isEmpty());
        clientTasks.remove().run();

        assertTrue(controller.isLoaded());
        assertEquals("actual-disk-state", published.get());
    }

    @Test
    public void streamingMetadataPublishesWhileWorkerRemainsBlocked() throws Exception {
        Queue<Runnable> client = new ConcurrentLinkedQueue<>();
        AtomicLong clock = new AtomicLong(100);
        BackupManagerLoadController<String> controller = new BackupManagerLoadController<>(worker, client::add, clock::get);
        CountDownLatch emitted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<String> metadata = new AtomicReference<>();
        AtomicReference<String> result = new AtomicReference<>();
        AtomicReference<Thread> updateThread = new AtomicReference<>();
        controller.startStreaming((cancel, sink, cumulative) -> {
            cumulative.accept("metadata");
            emitted.countDown();
            release.await();
            return "validated";
        }, value -> { metadata.set(value); updateThread.set(Thread.currentThread()); },
            completion(result, new AtomicReference<Thread>()));

        assertTrue(emitted.await(2, TimeUnit.SECONDS));
        assertEquals(null, metadata.get());
        client.remove().run();
        assertEquals("metadata", metadata.get());
        assertEquals(Thread.currentThread(), updateThread.get());
        assertTrue(controller.isLoading());
        assertFalse(controller.isLoaded());
        assertEquals(ProgressStatus.RUNNING, controller.getProgress().getStatus());
        clock.set(200);
        assertEquals(100, controller.getProgress().getStartedNanos());
        assertEquals(0, controller.getProgress().getFinishedNanos());
        assertEquals(null, result.get());

        clock.set(300);
        release.countDown();
        worker.submit(() -> { }).get(2, TimeUnit.SECONDS);
        drain(client);
        assertEquals("validated", result.get());
        assertFalse(controller.isLoading());
        assertTrue(controller.isLoaded());
        assertEquals(300, controller.getProgress().getFinishedNanos());
    }

    @Test
    public void manyStreamingSnapshotsShareOneDeliveryAndRetainTerminalResult() throws Exception {
        Queue<Runnable> client = new ConcurrentLinkedQueue<>();
        AtomicInteger schedules = new AtomicInteger();
        BackupManagerLoadController<String> controller = new BackupManagerLoadController<>(worker,
            task -> { schedules.incrementAndGet(); client.add(task); });
        Queue<String> events = new ConcurrentLinkedQueue<>();
        controller.startStreaming((cancel, sink, cumulative) -> {
            for (int i = 0; i < 10000; i++) cumulative.accept("metadata-" + i);
            return "validated";
        }, value -> events.add("update:" + value), recordingCompletion(events));
        worker.submit(() -> { }).get(2, TimeUnit.SECONDS);

        assertEquals(1, schedules.get());
        assertEquals(1, client.size());
        assertTrue(events.isEmpty());
        assertTrue(controller.isLoading());
        client.remove().run();
        assertEquals(Arrays.asList("update:metadata-9999", "success:validated"), new ArrayList<>(events));
        assertTrue(controller.isLoaded());
    }

    @Test
    public void repeatedClientRetriesKeepOnlyOneOutstandingScheduledDelivery() throws Exception {
        Queue<Runnable> client = new ConcurrentLinkedQueue<>();
        AtomicInteger schedules = new AtomicInteger();
        BackupManagerLoadController<String> controller = new BackupManagerLoadController<>(worker,
            task -> { schedules.incrementAndGet(); client.add(task); });
        Semaphore emitted = new Semaphore(0);
        Semaphore resume = new Semaphore(0);
        Queue<String> events = new ConcurrentLinkedQueue<>();
        controller.startStreaming((cancel, sink, cumulative) -> {
            for (int i = 0; i < 200; i++) {
                cumulative.accept("metadata-" + i);
                emitted.release();
                resume.acquire();
            }
            return "validated";
        }, value -> events.add("update:" + value), recordingCompletion(events));
        for (int i = 0; i < 200; i++) {
            assertTrue(emitted.tryAcquire(2, TimeUnit.SECONDS));
            controller.retryPendingPublication();
            assertEquals(i + 1, events.size());
            assertEquals(1, schedules.get());
            assertEquals(1, client.size());
            assertTrue(controller.isLoading());
            resume.release();
        }
        worker.submit(() -> { }).get(2, TimeUnit.SECONDS);
        controller.retryPendingPublication();
        assertEquals(201, events.size());
        assertTrue(controller.isLoaded());
        client.remove().run();
        controller.retryPendingPublication();
        assertEquals(201, events.size());
    }

    @Test
    public void rejectedSchedulerRetainsLatestMetadataAndTerminalForClientRetry() throws Exception {
        AtomicInteger schedules = new AtomicInteger();
        BackupManagerLoadController<String> controller = new BackupManagerLoadController<>(worker,
            task -> { schedules.incrementAndGet(); throw new RejectedExecutionException(); });
        Queue<String> events = new ConcurrentLinkedQueue<>();
        controller.startStreaming((cancel, sink, cumulative) -> {
            for (int i = 0; i < 10000; i++) cumulative.accept("metadata-" + i);
            return "validated";
        }, value -> events.add("update:" + value), recordingCompletion(events));
        worker.submit(() -> { }).get(2, TimeUnit.SECONDS);

        assertEquals(1, schedules.get());
        assertTrue(events.isEmpty());
        assertEquals(ProgressStatus.RUNNING, controller.getProgress().getStatus());
        controller.retryPendingPublication();
        controller.retryPendingPublication();
        assertEquals(Arrays.asList("update:metadata-9999", "success:validated"), new ArrayList<>(events));
        assertEquals(ProgressStatus.SUCCEEDED, controller.getProgress().getStatus());
    }

    @Test
    public void executeThenThrowCannotRepeatAcceptedMetadataOrStealNewerRevision() throws Exception {
        Queue<Runnable> client = new ConcurrentLinkedQueue<>();
        AtomicInteger schedules = new AtomicInteger();
        AtomicReference<Runnable> accepted = new AtomicReference<>();
        BackupManagerLoadController<String> controller = new BackupManagerLoadController<>(worker, task -> {
            if (schedules.incrementAndGet() == 1) {
                accepted.set(task);
                task.run();
                throw new RejectedExecutionException();
            }
            client.add(task);
        });
        Queue<String> events = new ConcurrentLinkedQueue<>();
        controller.startStreaming((cancel, sink, cumulative) -> {
            cumulative.accept("first");
            cumulative.accept("second");
            return "validated";
        }, value -> events.add("update:" + value), recordingCompletion(events));
        worker.submit(() -> { }).get(2, TimeUnit.SECONDS);

        assertEquals(Arrays.asList("update:first"), new ArrayList<>(events));
        accepted.get().run();
        assertEquals(Arrays.asList("update:first"), new ArrayList<>(events));
        controller.retryPendingPublication();
        drain(client);
        assertEquals(Arrays.asList("update:first", "update:second", "success:validated"), new ArrayList<>(events));
    }

    @Test
    public void staleQueuedDeliveryAfterRetryCannotAcceptNewerMetadata() throws Exception {
        Queue<Runnable> client = new ConcurrentLinkedQueue<>();
        BackupManagerLoadController<String> controller = new BackupManagerLoadController<>(worker, client::add);
        CountDownLatch first = new CountDownLatch(1);
        CountDownLatch next = new CountDownLatch(1);
        CountDownLatch second = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        Queue<String> events = new ConcurrentLinkedQueue<>();
        controller.startStreaming((cancel, sink, cumulative) -> {
            cumulative.accept("first");
            first.countDown();
            next.await();
            cumulative.accept("second");
            second.countDown();
            finish.await();
            return "validated";
        }, value -> events.add("update:" + value), recordingCompletion(events));
        assertTrue(first.await(2, TimeUnit.SECONDS));
        Runnable stale = client.remove();
        controller.retryPendingPublication();
        next.countDown();
        assertTrue(second.await(2, TimeUnit.SECONDS));

        stale.run();
        assertEquals(Arrays.asList("update:first"), new ArrayList<>(events));
        assertEquals(1, client.size());
        client.remove().run();
        assertEquals(Arrays.asList("update:first", "update:second"), new ArrayList<>(events));
        assertTrue(controller.isLoading());
        finish.countDown();
        worker.submit(() -> { }).get(2, TimeUnit.SECONDS);
        drain(client);
        assertEquals(Arrays.asList("update:first", "update:second", "success:validated"), new ArrayList<>(events));
    }

    @Test
    public void cancellingAfterMetadataStillInterruptsWorkerAndRejectsLateUpdates() throws Exception {
        Queue<Runnable> client = new ConcurrentLinkedQueue<>();
        BackupManagerLoadController<String> controller = new BackupManagerLoadController<>(worker, client::add);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch blocked = new CountDownLatch(1);
        AtomicReference<BackupCancellation> token = new AtomicReference<>();
        AtomicBoolean interrupted = new AtomicBoolean();
        Queue<String> events = new ConcurrentLinkedQueue<>();
        controller.startStreaming((cancel, sink, cumulative) -> {
            token.set(cancel);
            cumulative.accept("metadata");
            entered.countDown();
            try { blocked.await(); }
            catch (InterruptedException expected) { interrupted.set(true); }
            cumulative.accept("late");
            return "late-terminal";
        }, value -> events.add("update:" + value), recordingCompletion(events));
        assertTrue(entered.await(2, TimeUnit.SECONDS));
        client.remove().run();

        controller.cancel();
        worker.submit(() -> { }).get(2, TimeUnit.SECONDS);
        assertTrue(token.get().isCancelled());
        assertTrue(interrupted.get());
        drain(client);
        controller.retryPendingPublication();
        assertEquals(Arrays.asList("update:metadata"), new ArrayList<>(events));
        assertFalse(controller.isLoading());
        assertFalse(controller.isLoaded());
        assertEquals(ProgressStatus.CANCELLED, controller.getProgress().getStatus());
    }

    @Test
    public void newGenerationRejectsOldUpdatesAndTerminalWhenQueueRunsInReverse() throws Exception {
        Queue<Runnable> client = new ConcurrentLinkedQueue<>();
        BackupManagerLoadController<String> controller = new BackupManagerLoadController<>(worker, client::add);
        Queue<String> events = new ConcurrentLinkedQueue<>();
        controller.startStreaming((cancel, sink, cumulative) -> {
            cumulative.accept("old-metadata"); return "old-result";
        }, value -> events.add("update:" + value), recordingCompletion(events));
        worker.submit(() -> { }).get(2, TimeUnit.SECONDS);
        controller.startStreaming((cancel, sink, cumulative) -> {
            cumulative.accept("new-metadata"); return "new-result";
        }, value -> events.add("update:" + value), recordingCompletion(events));
        worker.submit(() -> { }).get(2, TimeUnit.SECONDS);

        List<Runnable> tasks = new ArrayList<>(client);
        assertEquals(2, tasks.size());
        tasks.get(1).run();
        tasks.get(0).run();
        controller.retryPendingPublication();
        assertEquals(Arrays.asList("update:new-metadata", "success:new-result"), new ArrayList<>(events));
        assertTrue(controller.isLoaded());
    }

    @Test
    public void failureBeforeClientDrainPublishesRetainedMetadataBeforeFailure() throws Exception {
        Queue<Runnable> client = new ConcurrentLinkedQueue<>();
        BackupManagerLoadController<String> controller = new BackupManagerLoadController<>(worker, client::add);
        Queue<String> events = new ConcurrentLinkedQueue<>();
        controller.startStreaming((cancel, sink, cumulative) -> {
            cumulative.accept("first");
            cumulative.accept("latest");
            throw new java.io.IOException("validation failed");
        }, value -> events.add("update:" + value), recordingCompletion(events));
        worker.submit(() -> { }).get(2, TimeUnit.SECONDS);
        assertEquals(1, client.size());
        assertEquals(ProgressStatus.RUNNING, controller.getProgress().getStatus());

        client.remove().run();
        assertEquals(Arrays.asList("update:latest", "failure:validation failed"), new ArrayList<>(events));
        assertFalse(controller.isLoaded());
        assertFalse(controller.isLoading());
        assertEquals(ProgressStatus.FAILED, controller.getProgress().getStatus());
    }

    @Test
    public void failureAfterAcceptedMetadataLeavesCallerMetadataAvailable() throws Exception {
        Queue<Runnable> client = new ConcurrentLinkedQueue<>();
        BackupManagerLoadController<String> controller = new BackupManagerLoadController<>(worker, client::add);
        CountDownLatch emitted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<String> metadata = new AtomicReference<>();
        Queue<String> events = new ConcurrentLinkedQueue<>();
        controller.startStreaming((cancel, sink, cumulative) -> {
            cumulative.accept("metadata"); emitted.countDown(); release.await();
            throw new java.io.IOException("validation failed");
        }, metadata::set, recordingCompletion(events));
        assertTrue(emitted.await(2, TimeUnit.SECONDS));
        client.remove().run();
        release.countDown();
        worker.submit(() -> { }).get(2, TimeUnit.SECONDS);
        drain(client);

        assertEquals("metadata", metadata.get());
        assertEquals(Arrays.asList("failure:validation failed"), new ArrayList<>(events));
        assertEquals(ProgressStatus.FAILED, controller.getProgress().getStatus());
    }

    @Test
    public void updateCallbackStartingNewGenerationSuppressesOldTerminalCallback() throws Exception {
        Queue<Runnable> client = new ConcurrentLinkedQueue<>();
        BackupManagerLoadController<String> controller = new BackupManagerLoadController<>(worker, client::add);
        Queue<String> events = new ConcurrentLinkedQueue<>();
        controller.startStreaming((cancel, sink, cumulative) -> {
            cumulative.accept("old-metadata"); return "old-result";
        }, value -> {
            events.add("update:" + value);
            controller.start(cancel -> "new-result", recordingCompletion(events));
        }, recordingCompletion(events));
        worker.submit(() -> { }).get(2, TimeUnit.SECONDS);
        client.remove().run();
        worker.submit(() -> { }).get(2, TimeUnit.SECONDS);
        drain(client);
        assertEquals(Arrays.asList("update:old-metadata", "success:new-result"), new ArrayList<>(events));
    }

    private static BackupManagerLoadController.Completion<String> recordingCompletion(Queue<String> events) {
        return new BackupManagerLoadController.Completion<String>() {
            @Override public void succeeded(String value) { events.add("success:" + value); }
            @Override public void failed(Throwable failure) { events.add("failure:" + failure.getMessage()); }
        };
    }

    private static void drain(Queue<Runnable> client) {
        while (!client.isEmpty()) client.remove().run();
    }

    private static BackupManagerLoadController.Completion<String> completion(
            AtomicReference<String> published, AtomicReference<Thread> callbackThread) {
        return new BackupManagerLoadController.Completion<String>() {
            @Override public void succeeded(String value) {
                callbackThread.set(Thread.currentThread());
                published.set(value);
            }

            @Override public void failed(Throwable failure) {
                throw new AssertionError(failure);
            }
        };
    }

    private static void await(Check condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!condition.ok() && System.nanoTime() < deadline) Thread.yield();
        assertTrue(condition.ok());
    }

    private interface Check { boolean ok(); }
}
