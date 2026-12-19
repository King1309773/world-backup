package com.rlcmj.worldbackup.runtime;

import com.rlcmj.worldbackup.config.*;
import com.rlcmj.worldbackup.core.*;
import com.rlcmj.worldbackup.core.BackgroundIoTestBudgets.Budget;
import com.rlcmj.worldbackup.progress.ProgressSink;
import com.rlcmj.worldbackup.storage.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.junit.Assert.*;

public class BackgroundIoRuntimeTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private int previousRate;
    private boolean previousDedup;
    @Before public void remember() {
        previousRate = WorldBackupConfig.backgroundIoLimitMiBPerSecond;
        previousDedup = WorldBackupConfig.chunkDeduplicationEnabled;
    }
    @After public void restore() {
        WorldBackupConfig.backgroundIoLimitMiBPerSecond = previousRate;
        WorldBackupConfig.chunkDeduplicationEnabled = previousDedup;
    }

    @Test public void capturedConfigControlsBudgetAndOldContextDefaultsUnlimited() throws Exception {
        Path game = temp.newFolder("game").toPath();
        Path world = temp.newFolder("world").toPath();
        WorldBackupConfig.backgroundIoLimitMiBPerSecond = 7;
        ConfigSnapshot config = ConfigSnapshot.capture(game, world);
        BackupCoordinator.BackupContext normal = new BackupCoordinator.BackupContext(world,
            game.resolve("repo"), "world", "World", config, 0L, BackupTrigger.MANUAL);
        WorldBackupConfig.backgroundIoLimitMiBPerSecond = 0;
        BackupCoordinator.BackupContext exit = new BackupCoordinator.BackupContext(world,
            game.resolve("repo"), "world", "World", config, 0L, BackupTrigger.EXIT);
        BackupCoordinator.BackupContext old = new BackupCoordinator.BackupContext(world,
            game.resolve("repo"), "world", "World", config, 0L);
        assertEquals(7L * 1024 * 1024, rate(normal.backgroundIo));
        assertEquals(0L, rate(exit.backgroundIo));
        assertEquals(0L, rate(old.backgroundIo));
    }

    @Test public void productionContextHelpersShareBudgetAcrossRealPreflightAndRepositoryJob()
            throws Exception {
        Path game = temp.newFolder("game").toPath();
        Path world = temp.newFolder("world").toPath();
        Path repo = temp.newFolder("repo").toPath();
        byte[] payload = new byte[256 * 1024];
        new Random(27).nextBytes(payload);
        Files.write(world.resolve("payload.dat"), payload);
        BackupRepository repository = new BackupRepository();
        repository.createBackup(world, repo, "world", "World", BackupMode.FULL, BackupTrigger.MANUAL, 10, 5, 0L);
        WorldBackupConfig.backgroundIoLimitMiBPerSecond = 1;
        WorldBackupConfig.chunkDeduplicationEnabled = false;
        ConfigSnapshot config = ConfigSnapshot.capture(game, world);
        Budget tracked = new Budget();
        BackupCoordinator.BackupContext context = new BackupCoordinator.BackupContext(world, repo,
            "world", "World", config, 0L, tracked.limiter);
        SnapshotPlan plan = context.preflight(repository, new BackupCancellation(), ProgressSink.NONE);
        assertTrue("real preflight must spend the captured budget", tracked.waits > 0);
        int preflightWaits = tracked.waits;
        Path stage = temp.newFolder("stage").toPath();
        Files.copy(world.resolve("payload.dat"), stage.resolve("payload.dat"), StandardCopyOption.COPY_ATTRIBUTES);
        SnapshotInput input = new SnapshotInput(stage, new SnapshotManifest(), Collections.singleton("payload.dat"),
            Collections.singleton("payload.dat"), plan);
        WorldBackupConfig.backgroundIoLimitMiBPerSecond = 0;
        BackupCoordinator.BackupJob job = context.createJob(stage, input, plan, BackupTrigger.MANUAL);
        assertSame(tracked.limiter, job.backgroundIo);
        job.run(repository, new BackupCancellation(), ProgressSink.NONE);
        assertTrue(tracked.waits > preflightWaits);
        BackupCoordinator.BackupJob exit = context.createJob(stage, input, plan, BackupTrigger.EXIT);
        assertEquals(0L, rate(exit.backgroundIo));
    }

    @Test public void shutdownJoinsLimitedRepositoryWorkerBeforeRunningUnlimitedExit() throws Exception {
        Path world = temp.newFolder("world").toPath();
        Path repo = temp.newFolder("repo").toPath();
        byte[] payload = new byte[256 * 1024];
        new Random(81).nextBytes(payload);
        Files.write(world.resolve("payload.dat"), payload);
        Budget tracked = new Budget();
        CountDownLatch waiting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch cancellationSeen = new CountDownLatch(1);
        AtomicBoolean normalEnded = new AtomicBoolean();
        AtomicBoolean exitAfterJoin = new AtomicBoolean();
        AtomicInteger exits = new AtomicInteger();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        tracked.onWait = () -> {
            waiting.countDown();
            while (release.getCount() != 0) {
                try { release.await(); }
                catch (InterruptedException cancelled) { cancellationSeen.countDown(); }
            }
        };
        BackupRepository backups = new BackupRepository();
        ExecutorService worker = Executors.newSingleThreadExecutor();
        ExecutorService serverExecutor = Executors.newSingleThreadExecutor();
        BackupCoordinator.Runtime runtime = new BackupCoordinator.Runtime() {
            public boolean normalBackupsEnabled(Object server) { return true; }
            public boolean exitBackupEnabled(Object server) { return true; }
            public Object freeze(Object server) { return world; }
            public void unfreeze(Object snapshot) { }
            public BackupCoordinator.BackupJob createJob(Object server, Object snapshot, BackupTrigger trigger) {
                return new BackupCoordinator.BackupJob(world, repo, "world", "World", BackupMode.FULL,
                    trigger, 10, 5, 0L, CompressionProfile.BALANCED, null, null, tracked.limiter);
            }
            public BackupResult run(BackupCoordinator.BackupJob job, BackupCancellation cancellation)
                    throws Exception {
                if (job.trigger == BackupTrigger.EXIT) {
                    exits.incrementAndGet();
                    exitAfterJoin.set(normalEnded.get() && rate(job.backgroundIo) == 0L);
                    return job.run(backups, cancellation, ProgressSink.NONE);
                }
                try { return job.run(backups, cancellation, ProgressSink.NONE); }
                finally { normalEnded.set(true); }
            }
            public void schedule(Object server, Runnable command) { serverExecutor.submit(command); }
            public void message(String key, Object... arguments) { }
        };
        BackupCoordinator coordinator = new BackupCoordinator(runtime, worker, (command, delay) -> () -> { },
            System::nanoTime, TimeUnit.MINUTES.toNanos(30), TimeUnit.SECONDS.toNanos(3));
        Field stagingField = BackupCoordinator.class.getDeclaredField("stagingWorker");
        stagingField.setAccessible(true);
        ExecutorService staging = (ExecutorService) stagingField.get(coordinator);
        Object server = new Object();
        Thread shutdown = new Thread(() -> {
            try { coordinator.onServerStopping(server); }
            catch (Throwable problem) { failure.set(problem); }
        });
        try {
            assertTrue(coordinator.request(server, BackupTrigger.MANUAL));
            assertTrue("limited worker never waited", waiting.await(3, TimeUnit.SECONDS));
            shutdown.start();
            assertTrue("shutdown did not cancel worker", cancellationSeen.await(2, TimeUnit.SECONDS));
            assertEquals("EXIT must wait for the actual worker return", 0, exits.get());
            assertFalse(normalEnded.get());
            release.countDown();
            shutdown.join(4000L);
            assertFalse(shutdown.isAlive());
            assertNull(failure.get());
            assertTrue(normalEnded.get());
            assertTrue(exitAfterJoin.get());
            assertEquals(1, exits.get());
            assertFalse(coordinator.isActive());
            assertEquals(1, new CatalogStore().load(repo).getVersions().size());
            assertEquals(BackupTrigger.EXIT, new CatalogStore().load(repo).getVersions().get(0).getTrigger());
        } finally {
            release.countDown();
            shutdown.join(4000L);
            worker.shutdownNow();
            serverExecutor.shutdownNow();
            staging.shutdownNow();
        }
    }

    private static long rate(BackgroundIoLimiter limiter) throws Exception {
        Field field = BackgroundIoLimiter.class.getDeclaredField("bytesPerSecond");
        field.setAccessible(true);
        return field.getLong(limiter);
    }
}
