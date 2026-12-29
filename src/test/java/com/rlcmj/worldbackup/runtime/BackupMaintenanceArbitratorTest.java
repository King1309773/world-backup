package com.rlcmj.worldbackup.runtime;

import com.rlcmj.worldbackup.core.BackupException;
import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

public class BackupMaintenanceArbitratorTest {

    @Test
    public void cancelsRunningCancellableMaintenanceAndCancelsOnShutdownWithoutStalling()
            throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            BackupCoordinator.Runtime runtime = new BackupCoordinator.Runtime() {
                @Override public boolean normalBackupsEnabled(Object server) { return true; }
                @Override public boolean exitBackupEnabled(Object server) { return false; }
                @Override public Object freeze(Object server) { return null; }
                @Override public void unfreeze(Object snapshot) { }
                @Override public BackupCoordinator.BackupJob createJob(Object server, Object snapshot,
                        com.rlcmj.worldbackup.core.BackupTrigger trigger) { return null; }
                @Override public com.rlcmj.worldbackup.core.BackupResult run(
                        BackupCoordinator.BackupJob job,
                        com.rlcmj.worldbackup.core.BackupCancellation c) { return null; }
                @Override public void schedule(Object server, Runnable action) { action.run(); }
                @Override public void scheduleClient(Runnable action) { action.run(); }
                @Override public void message(String key, Object... args) { }
            };
            BackupMaintenanceArbitrator arbitrator = new BackupMaintenanceArbitrator(
                new Object(), runtime, worker, System::nanoTime, () -> false);

            assertFalse(arbitrator.cancelMaintenance());
            assertNull(arbitrator.getActiveMaintenanceKind());

            // 1) Explicit cancelMaintenance() aborts in-flight cancellable task
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(1);
            AtomicReference<Throwable> failureRef = new AtomicReference<>();
            boolean accepted = arbitrator.requestCancellableMaintenance(cancellation -> {
                started.countDown();
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (System.nanoTime() < end) {
                    try {
                        cancellation.check();
                    } catch (java.io.InterruptedIOException e) {
                        throw new BackupException("worldbackup.error.cancelled", e);
                    }
                    Thread.sleep(5);
                }
                return "unexpected";
            }, new BackupCoordinator.MaintenanceCallback<String>() {
                @Override public void succeeded(String result) { done.countDown(); }
                @Override public void failed(Throwable failure) {
                    failureRef.set(failure);
                    done.countDown();
                }
            });
            assertTrue(accepted);
            assertTrue(started.await(2, TimeUnit.SECONDS));
            assertEquals(BackupCoordinator.MaintenanceKind.GENERIC,
                arbitrator.getActiveMaintenanceKind());
            assertTrue(arbitrator.cancelMaintenance());
            assertTrue(done.await(2, TimeUnit.SECONDS));
            assertTrue(failureRef.get() instanceof BackupException);
            assertEquals("worldbackup.error.cancelled",
                ((BackupException) failureRef.get()).getTranslationKey());
            assertFalse(arbitrator.isBusy());
            assertNull(arbitrator.getActiveMaintenanceKind());

            // Non-cancellable maintenance reports null active cancellable kind
            CountDownLatch startedNonCancel = new CountDownLatch(1);
            CountDownLatch releaseNonCancel = new CountDownLatch(1);
            CountDownLatch doneNonCancel = new CountDownLatch(1);
            assertTrue(arbitrator.requestMaintenance(() -> {
                startedNonCancel.countDown();
                releaseNonCancel.await(2, TimeUnit.SECONDS);
                return "ok";
            }, new BackupCoordinator.MaintenanceCallback<String>() {
                @Override public void succeeded(String result) { doneNonCancel.countDown(); }
                @Override public void failed(Throwable failure) { doneNonCancel.countDown(); }
            }));
            assertTrue(startedNonCancel.await(2, TimeUnit.SECONDS));
            assertNull("Non-cancellable maintenance must not advertise a cancellable kind",
                arbitrator.getActiveMaintenanceKind());
            releaseNonCancel.countDown();
            assertTrue(doneNonCancel.await(2, TimeUnit.SECONDS));

            // 2) Shutdown cancels in-flight cancellable maintenance immediately
            CountDownLatch started2 = new CountDownLatch(1);
            assertTrue(arbitrator.requestCancellableMaintenance(cancellation -> {
                started2.countDown();
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (System.nanoTime() < end) {
                    cancellation.check();
                    Thread.sleep(5);
                }
                return "unexpected";
            }, new BackupCoordinator.MaintenanceCallback<String>() {
                @Override public void succeeded(String result) { }
                @Override public void failed(Throwable failure) { }
            }));
            assertTrue(started2.await(2, TimeUnit.SECONDS));
            long t0 = System.nanoTime();
            BackupMaintenanceArbitrator.ShutdownSnapshot snap = arbitrator.captureForShutdown();
            assertTrue(arbitrator.awaitMaintenanceForShutdown(snap, TimeUnit.SECONDS.toNanos(2)));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertTrue("Shutdown should cancel quickly, took " + elapsedMs + "ms", elapsedMs < 1500L);
            assertFalse(arbitrator.isBusy());

            // 3) Typed cancelMaintenance(kind) never cross-cancels a different maintenance kind
            CountDownLatch startedVerify = new CountDownLatch(1);
            CountDownLatch doneVerify = new CountDownLatch(1);
            assertTrue(arbitrator.requestCancellableMaintenance(
                BackupCoordinator.MaintenanceKind.VERIFY,
                cancellation -> {
                    startedVerify.countDown();
                    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (System.nanoTime() < end) {
                        cancellation.check();
                        Thread.sleep(5);
                    }
                    return "unexpected";
                }, new BackupCoordinator.MaintenanceCallback<String>() {
                    @Override public void succeeded(String result) { doneVerify.countDown(); }
                    @Override public void failed(Throwable failure) { doneVerify.countDown(); }
                }));
            assertTrue(startedVerify.await(2, TimeUnit.SECONDS));
            assertFalse("cancelMaintenance(COMPACT) must NOT cancel a running VERIFY task",
                arbitrator.cancelMaintenance(BackupCoordinator.MaintenanceKind.COMPACT));
            assertTrue(arbitrator.isBusy());
            assertTrue("cancelMaintenance(VERIFY) must cancel the running VERIFY task",
                arbitrator.cancelMaintenance(BackupCoordinator.MaintenanceKind.VERIFY));
            assertTrue(doneVerify.await(2, TimeUnit.SECONDS));
            assertFalse(arbitrator.isBusy());
        } finally {
            worker.shutdownNow();
        }
    }
}
