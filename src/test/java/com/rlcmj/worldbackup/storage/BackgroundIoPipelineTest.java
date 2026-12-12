package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.*;
import com.rlcmj.worldbackup.core.BackgroundIoTestBudgets.Budget;
import com.rlcmj.worldbackup.progress.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.stream.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.Assert.*;

/** Generated payloads run through the same detached repository/archive pipeline as runtime. */
public class BackgroundIoPipelineTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private static final int SIZE = 256 * 1024;
    private Path world, repo;
    private final BackupRepository repository = new BackupRepository();

    @Before public void setup() throws Exception {
        world = temp.newFolder("world").toPath();
        repo = temp.newFolder("repo").toPath();
        byte[] bytes = new byte[SIZE];
        new Random(731).nextBytes(bytes);
        Files.write(world.resolve("payload.dat"), bytes);
    }

    @Test public void fullDetachedBackupChargesHashCompressionReadbackAndStagingFingerprintOnce()
            throws Exception {
        Budget budget = new Budget();
        Set<String> passes = observePasses(budget);
        SnapshotPlan plan = preflight(BackupMode.FULL, budget, new BackupCancellation());
        assertEquals("metadata-only preflight must be free", 0, budget.waits);
        create(input(plan), plan, BackupTrigger.MANUAL, budget, new BackupCancellation());
        BackupVersion created = versions().get(0);
        assertCharged(budget, 3L * SIZE + Files.size(repo.resolve(created.getArchiveName())));
        assertTrue(passes.toString(), passes.containsAll(Arrays.asList("hash", "compress", "readback", "baseline")));
    }

    @Test public void incrementalPreflightAndJobShareOneBudgetIncludingDependencyPasses()
            throws Exception {
        repository.createBackup(world, repo, "world", "World", BackupMode.FULL,
            BackupTrigger.MANUAL, 10, 5, 0L);
        long parentSize = Files.size(repo.resolve(versions().get(0).getArchiveName()));
        Budget budget = new Budget();
        SnapshotPlan plan = preflight(BackupMode.INCREMENTAL, budget, new BackupCancellation());
        assertTrue(plan.isSparse());
        assertCharged(budget, 2L * parentSize + SIZE);
        int preflightWaits = budget.waits;
        byte[] changed = Files.readAllBytes(world.resolve("payload.dat"));
        changed[0] ^= 1;
        Files.write(world.resolve("payload.dat"), changed);
        create(input(plan), plan, BackupTrigger.SCHEDULED, budget, new BackupCancellation());
        BackupVersion delta = versions().get(1);
        assertEquals(BackupMode.INCREMENTAL, delta.getMode());
        assertTrue(budget.waits > preflightWaits);
        // Three dependency fingerprints, one chain payload read, then hash/compress/readback.
        // The catalog publication guard repeats validation without spending this budget.
        assertCharged(budget, 3L * parentSize + 4L * SIZE
            + Files.size(repo.resolve(delta.getArchiveName())));
    }

    @Test public void cancellationDuringDetachedHashPreservesIndexPointsAndCleansTemporaryFiles()
            throws Exception { cancellationAt("hash"); }

    @Test public void cancellationDuringCompressionPreservesIndexPointsAndCleansTemporaryFiles()
            throws Exception { cancellationAt("compress"); }

    @Test public void cancellationDuringDependencyFingerprintDoesNotFallBackToFull() throws Exception {
        repository.createBackup(world, repo, "world", "World", BackupMode.FULL,
            BackupTrigger.MANUAL, 10, 5, 0L);
        byte[] index = Files.readAllBytes(repo.resolve("index.json"));
        List<String> before = files();
        Budget budget = new Budget();
        BackupCancellation cancellation = new BackupCancellation();
        budget.onWait = cancellation::cancel;
        BackupException failure = assertThrows(BackupException.class,
            () -> preflight(BackupMode.INCREMENTAL, budget, cancellation));
        assertEquals("worldbackup.error.cancelled", failure.getTranslationKey());
        assertTrue(budget.waits > 0);
        assertArrayEquals(index, Files.readAllBytes(repo.resolve("index.json")));
        assertEquals(before, files());
    }

    @Test public void exitDetachedJobIgnoresLimitedBudgetEvenWithNormalTaskPlan() throws Exception {
        Budget budget = new Budget();
        SnapshotPlan plan = preflight(BackupMode.FULL, budget, new BackupCancellation());
        budget.onWait = () -> { throw new AssertionError("EXIT spent background budget"); };
        create(input(plan), plan, BackupTrigger.EXIT, budget, new BackupCancellation());
        assertEquals(0, budget.waits);
        assertEquals(BackupTrigger.EXIT, versions().get(0).getTrigger());
    }

    @Test public void exitCanReuseDetachedInputAfterNormalTaskCancelsWhileLimited() throws Exception {
        repository.createBackup(world, repo, "world", "World", BackupMode.FULL,
            BackupTrigger.MANUAL, 10, 5, 0L);
        Budget budget = new Budget();
        SnapshotPlan plan = preflight(BackupMode.INCREMENTAL, budget, new BackupCancellation());
        SnapshotInput staged = input(plan);
        BackupCancellation cancellation = new BackupCancellation();
        budget.onWait = () -> { if ("hash".equals(pass())) cancellation.cancel(); };
        assertEquals("worldbackup.error.cancelled", assertThrows(BackupException.class,
            () -> create(staged, plan, BackupTrigger.MANUAL, budget, cancellation)).getTranslationKey());
        int waits = budget.waits;
        budget.onWait = () -> { throw new AssertionError("reused EXIT waited"); };
        create(staged, plan, BackupTrigger.EXIT, budget, new BackupCancellation());
        assertEquals(waits, budget.waits);
        assertEquals(BackupTrigger.EXIT, versions().get(1).getTrigger());
    }

    @Test public void cancellationDuringChainPayloadValidationPropagatesWithoutFullFallback() throws Exception {
        repository.createBackup(world, repo, "world", "World", BackupMode.FULL,
            BackupTrigger.MANUAL, 10, 5, 0L);
        byte[] index = Files.readAllBytes(repo.resolve("index.json"));
        List<String> before = files();
        Budget budget = new Budget();
        BackupCancellation cancellation = new BackupCancellation();
        budget.onWait = () -> { if ("readback".equals(pass())) cancellation.cancel(); };
        BackupException failure = assertThrows(BackupException.class,
            () -> preflight(BackupMode.INCREMENTAL, budget, cancellation));
        assertEquals("worldbackup.error.cancelled", failure.getTranslationKey());
        assertArrayEquals(index, Files.readAllBytes(repo.resolve("index.json")));
        assertEquals(before, files());
    }

    @Test public void unlimitedAndLimitedGeneratedFullAndDeltaHaveIdenticalCatalogsAndArchiveBytes()
            throws Exception {
        Path unlimitedRepo = temp.newFolder("unlimited").toPath();
        Path limitedRepo = temp.newFolder("limited").toPath();
        BackupRepository unlimited = fixedRepository();
        BackupRepository limited = fixedRepository();
        for (int task = 0; task < 2; task++) {
            if (task != 0) {
                byte[] changed = Files.readAllBytes(world.resolve("payload.dat"));
                changed[0] ^= 7;
                Files.write(world.resolve("payload.dat"), changed);
            }
            Budget tracked = new Budget();
            SnapshotPlan plainPlan = unlimited.preflight(world, unlimitedRepo, "world", "World",
                BackupMode.INCREMENTAL, true, 10, 5, CompressionProfile.BALANCED, new BackupCancellation());
            SnapshotPlan limitedPlan = limited.preflight(world, limitedRepo, "world", "World",
                BackupMode.INCREMENTAL, true, 10, 5, CompressionProfile.BALANCED, new BackupCancellation(), tracked.limiter);
            unlimited.createBackup(input(plainPlan), plainPlan, BackupTrigger.MANUAL, 0L, new BackupCancellation());
            limited.createBackup(input(limitedPlan), limitedPlan, BackupTrigger.MANUAL, 0L,
                new BackupCancellation(), ProgressSink.NONE, tracked.limiter);
            BackupCatalog plain = new CatalogStore().load(unlimitedRepo);
            BackupCatalog throttled = new CatalogStore().load(limitedRepo);
            assertEquals(plain, throttled);
            assertArrayEquals(Files.readAllBytes(unlimitedRepo.resolve("index.json")),
                Files.readAllBytes(limitedRepo.resolve("index.json")));
            for (BackupVersion version : plain.getVersions()) {
                assertArrayEquals(Files.readAllBytes(unlimitedRepo.resolve(version.getArchiveName())),
                    Files.readAllBytes(limitedRepo.resolve(version.getArchiveName())));
            }
            BackupVersion created = throttled.getVersions().get(task);
            long charged = 3L * SIZE + Files.size(limitedRepo.resolve(created.getArchiveName()));
            if (task != 0) charged += 3L * Files.size(limitedRepo.resolve(throttled.getVersions().get(0).getArchiveName())) + SIZE;
            assertCharged(tracked, charged);
            System.out.println("background-io comparison mode=" + created.getMode() + " logicalBytes=" + charged
                + " virtualElapsedNanos=" + tracked.nanos + " virtualWaits=" + tracked.waits
                + " identicalCatalogAndArchiveBytes=true generatedPayloadBytes=" + SIZE);
        }
    }

    private BackupRepository fixedRepository() {
        AtomicInteger ids = new AtomicInteger();
        return new BackupRepository(new ArchiveStore(), new CatalogStore(), new SnapshotScanner(),
            new RetentionPlanner(), path -> Long.MAX_VALUE, () -> 1700000000000L,
            () -> String.format(Locale.ROOT, "%08x", ids.incrementAndGet()));
    }

    @Test public void legacyExplicitBudgetChargesParentValidationAndPayloadButExitIsUnlimited()
            throws Exception {
        Budget budget = new Budget();
        legacy(BackupMode.FULL, BackupTrigger.MANUAL, budget);
        assertCharged(budget, 3L * SIZE + Files.size(repo.resolve(versions().get(0).getArchiveName())));
        Budget delta = new Budget();
        legacy(BackupMode.INCREMENTAL, BackupTrigger.MANUAL, delta);
        long archive = Files.size(repo.resolve(versions().get(1).getArchiveName()));
        // Parent is validated once in findParent and reused by inspectChain; unchanged scan reuses hash.
        assertCharged(delta, SIZE + archive);
        Budget exit = new Budget();
        exit.onWait = () -> { throw new AssertionError("EXIT spent background budget"); };
        legacy(BackupMode.FULL, BackupTrigger.EXIT, exit);
        assertEquals(0, exit.waits);
    }

    @Test public void archiveFallbackPublicationAndProtectiveCopiesRemainUnmetered() throws Exception {
        ArchiveStore archives = new ArchiveStore(new ArchiveStore.PublishOperations() {
            public void move(Path source, Path target, CopyOption... options) throws IOException {
                if (Arrays.asList(options).contains(StandardCopyOption.ATOMIC_MOVE))
                    throw new AtomicMoveNotSupportedException(source.toString(), target.toString(), "test");
                Files.move(source, target, options);
            }
            public OutputStream newOutputStream(Path path, OpenOption... options) throws IOException {
                return Files.newOutputStream(path, options);
            }
            public void beforeFallbackMove(Path source) { }
        });
        SnapshotManifest manifest = new SnapshotScanner().scan(world, null, null, new BackupCancellation());
        Budget budget = new Budget();
        Path archive = archiveWrite(archives, manifest, budget);
        assertCharged(budget, 2L * SIZE + Files.size(archive));
        archives.readDescription(archive, new BackupCancellation());
        Path target = temp.newFolder("restored").toPath();
        archives.extract(archive, target);
        assertArrayEquals(Files.readAllBytes(world.resolve("payload.dat")),
            Files.readAllBytes(target.resolve("payload.dat")));
        assertCharged(budget, 2L * SIZE + Files.size(archive));
    }

    private void cancellationAt(String pass) throws Exception {
        repository.createBackup(world, repo, "world", "World", BackupMode.FULL,
            BackupTrigger.MANUAL, 10, 5, 0L);
        byte[] index = Files.readAllBytes(repo.resolve("index.json"));
        List<String> before = files();
        Budget budget = new Budget();
        SnapshotPlan plan = preflight(BackupMode.FULL, budget, new BackupCancellation());
        BackupCancellation cancellation = new BackupCancellation();
        budget.onWait = () -> { if (pass.equals(pass())) cancellation.cancel(); };
        BackupException failure = assertThrows(BackupException.class,
            () -> create(input(plan), plan, BackupTrigger.MANUAL, budget, cancellation));
        assertEquals("worldbackup.error.cancelled", failure.getTranslationKey());
        assertTrue(budget.waits > 0);
        assertArrayEquals(index, Files.readAllBytes(repo.resolve("index.json")));
        assertEquals(before, files());
    }

    private Set<String> observePasses(Budget budget) {
        Set<String> passes = new HashSet<>();
        budget.onWait = () -> passes.add(pass());
        return passes;
    }

    private static String pass() {
        for (StackTraceElement frame : Thread.currentThread().getStackTrace()) {
            if (frame.getClassName().contains("ArchiveStore$ArchiveBaseline")) return "baseline";
            if (frame.getMethodName().equals("writeZip")) return "compress";
            if (frame.getClassName().contains("SnapshotScanner")) return "hash";
            if (frame.getClassName().endsWith("SnapshotDependency")) return "dependency";
            if (frame.getMethodName().equals("openValidatedArchive")) return "readback";
        }
        return "unknown";
    }

    private static void assertCharged(Budget budget, long bytes) {
        long expected = (bytes - 65536L) * 1_000_000_000L / (1024L * 1024L);
        assertTrue("expected charged bytes=" + bytes + ", elapsed nanos=" + budget.nanos,
            Math.abs(expected - budget.nanos) < 1000L);
        assertTrue("fixture must exhaust burst", budget.waits > 0);
    }

    private SnapshotInput input(SnapshotPlan plan) throws Exception {
        Path staged = temp.newFolder().toPath();
        Files.copy(world.resolve("payload.dat"), staged.resolve("payload.dat"), StandardCopyOption.COPY_ATTRIBUTES);
        return new SnapshotInput(staged, new SnapshotManifest(), Collections.singleton("payload.dat"),
            Collections.singleton("payload.dat"), plan);
    }

    private List<BackupVersion> versions() throws Exception { return new CatalogStore().load(repo).getVersions(); }
    private List<String> files() throws Exception {
        try (Stream<Path> stream = Files.list(repo)) {
            return stream.map(path -> path.getFileName().toString()).sorted().collect(Collectors.toList());
        }
    }

    private SnapshotPlan preflight(BackupMode mode, Budget budget, BackupCancellation cancellation) throws Exception {
        return repository.preflight(world, repo, "world", "World", mode, true, 10, 5,
            CompressionProfile.BALANCED, cancellation, budget.limiter);
    }
    private void create(SnapshotInput input, SnapshotPlan plan, BackupTrigger trigger,
                        Budget budget, BackupCancellation cancellation) throws Exception {
        repository.createBackup(input, plan, trigger, 0L, cancellation, ProgressSink.NONE, budget.limiter);
    }
    private void legacy(BackupMode mode, BackupTrigger trigger, Budget budget) throws Exception {
        repository.createBackup(world, repo, "world", "World", mode, trigger, 10, 5, 0L,
            new BackupCancellation(), CompressionProfile.BALANCED, ProgressSink.NONE, budget.limiter);
    }
    private Path archiveWrite(ArchiveStore archives, SnapshotManifest manifest, Budget budget) throws Exception {
        return archives.write(repo, "archive.zip", world, manifest,
            Collections.singletonList("payload.dat"), Collections.emptyList(), new BackupCancellation(),
            CompressionProfile.BALANCED, ProgressSink.NONE, budget.limiter);
    }
}
