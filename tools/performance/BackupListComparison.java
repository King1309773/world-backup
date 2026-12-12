package com.rlcmj.worldbackup.client;

import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupCatalog;
import com.rlcmj.worldbackup.core.BackupMode;
import com.rlcmj.worldbackup.core.BackupTrigger;
import com.rlcmj.worldbackup.core.BackupVersion;
import com.rlcmj.worldbackup.core.CompressionProfile;
import com.rlcmj.worldbackup.core.FileFingerprint;
import com.rlcmj.worldbackup.core.SnapshotManifest;
import com.rlcmj.worldbackup.storage.ArchiveStore;
import com.rlcmj.worldbackup.storage.BackupListReaderProbe;
import com.rlcmj.worldbackup.storage.BackupManagerService;
import com.rlcmj.worldbackup.storage.BackupRestorer;
import com.rlcmj.worldbackup.storage.CatalogStore;
import com.rlcmj.worldbackup.storage.SnapshotDiff;
import com.rlcmj.worldbackup.storage.SnapshotScanner;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/** Warm/cache-uncontrolled synthetic comparison; never opens Minecraft or user worlds. */
public final class BackupListComparison {
    private static final String WORLD_ID = "BenchmarkWorld";
    private static final long FIXED_MTIME = 1_700_000_000_000L;
    private static final int BASE_BYTES = 16 * 1024 * 1024;
    private static final int MEASURED_RUNS = 3;
    private static final long TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(60);

    public static void main(String[] args) throws Exception {
        boolean ownershipCheck = args.length == 2 && "--self-check-ownership".equals(args[1]);
        if (args.length != 1 && !ownershipCheck) {
            throw new IllegalArgumentException("Expected build/performance path and optional --self-check-ownership");
        }
        Path expectedRoot = Paths.get("").toAbsolutePath().normalize().resolve("build/performance");
        Path performanceRoot = Paths.get(args[0]).toAbsolutePath().normalize();
        require(performanceRoot.equals(expectedRoot), "Fixture root must be this repository's build/performance");
        Files.createDirectories(performanceRoot);
        requirePlainDirectory(performanceRoot);
        if (ownershipCheck) {
            proveCleanupWaitsForWorker(performanceRoot);
            return;
        }
        System.out.println("backup_list_environment=warm/cache-uncontrolled; archive generation already warms cache; no OS cache flush; no Minecraft/FPS/in-game claims");
        System.out.println("backup_list_method=one warmup and three measured runs per mode; alternating baseline/progressive order; fixture creation and archive writes excluded");
        System.out.println("backup_list_baseline=synthetic source-level reconstruction of previous presentation flow; not a measurement of the old JAR or Minecraft client");
        System.out.println("backup_list_notes=baseline initial metadata callback is NA; client timestamps are real main-thread queue acceptance; coalesced metadata is allowed; linear newest check needs the entire chain");
        System.out.println("raw\tcase\tphase\titeration\tmode\tworker_catalog_ready_ms\tworker_initial_metadata_ms\tfirst_client_list_ms\tfirst_valid_client_ms\tworker_complete_ms\tterminal_client_ms\tarchive_reads\treads_at_first_valid\tmetadata_coalesced");
        int cases = 0;
        for (boolean linear : new boolean[] { false, true }) {
            for (int visible : new int[] { 3, 20 }) {
                for (int payload : new int[] { 64 * 1024, 1024 * 1024 }) {
                    runCase(performanceRoot, linear, visible, payload);
                    cases++;
                }
            }
        }
        runCase(performanceRoot, false, 20, 1024, 1024);
        cases++;
        proveErrorAgreement(performanceRoot);
        System.out.println("backup_list_success=true cases=" + cases + " measured_runs="
            + cases * MEASURED_RUNS * 2 + " blocked_reader_proofs=" + cases
            + " error_agreement_proofs=1 generated_fixtures_cleaned=true");
    }

    private static void runCase(Path root, boolean linear, int visible, int payload) throws Exception {
        runCase(root, linear, visible, payload, 1);
    }

    private static void runCase(Path root, boolean linear, int visible, int payload,
                                int fileCount) throws Exception {
        Path owned = Files.createTempDirectory(root, "backup-list-");
        String name = (linear ? "linear" : "full") + "-n" + visible + "-"
            + (fileCount > 1 ? fileCount + "x" : "") + payload / 1024 + "KiB";
        Fixture fixture = null;
        try {
            fixture = createFixture(owned, name, linear, visible, payload, fileCount);
            System.out.printf(Locale.ROOT,
                "fixture\t%s\tvisible=%d\tarchives=%d\thidden_base_bytes=%d\tfiles_per_payload=%d\tpayload_bytes_per_file=%d\tarchive_bytes=%d\tindex_bytes=%d%n",
                name, visible, fixture.archiveCount, linear ? BASE_BYTES : 0,
                fileCount, payload, fixture.archiveBytes, Files.size(fixture.repository.resolve("index.json")));
            proveMetadataWhileReaderBlocked(fixture);
            List<Measurement> measured = new ArrayList<>();
            for (int iteration = 0; iteration <= MEASURED_RUNS; iteration++) {
                Measurement baseline;
                Measurement progressive;
                if (iteration % 2 == 0) {
                    baseline = measure(fixture, false);
                    progressive = measure(fixture, true);
                } else {
                    progressive = measure(fixture, true);
                    baseline = measure(fixture, false);
                }
                assertAgreement(fixture, baseline, progressive);
                require(baseline.errors.isEmpty() && progressive.errors.isEmpty(),
                    "Nominal generated fixture was rejected by availability validation");
                require(baseline.firstValid >= baseline.started && progressive.firstValid >= progressive.started,
                    "Nominal generated fixture never became recoverable on the client");
                printRaw(fixture, iteration, iteration % 2 == 0 ? baseline : progressive);
                printRaw(fixture, iteration, iteration % 2 == 0 ? progressive : baseline);
                if (iteration != 0) {
                    measured.add(baseline);
                    measured.add(progressive);
                }
            }
            printSummary(name, measured, false);
            printSummary(name, measured, true);
        } finally {
            cleanupFixture(root, owned, fixture, BackupListComparison::deleteOwned);
            require(!Files.exists(owned, LinkOption.NOFOLLOW_LINKS), "Fixture cleanup failed");
            System.out.println("fixture_cleaned\t" + name + "\ttrue");
        }
    }

    private static Fixture createFixture(Path owned, String name, boolean linear,
                                         int visible, int payload) throws Exception {
        return createFixture(owned, name, linear, visible, payload, 1);
    }

    private static Fixture createFixture(Path owned, String name, boolean linear,
                                         int visible, int payload, int fileCount) throws Exception {
        require(!linear || fileCount == 1, "Linear fixtures update one payload file per delta");
        Path source = Files.createDirectory(owned.resolve("source"));
        Path repository = Files.createDirectory(owned.resolve("repository"));
        BackupCatalog catalog = BackupCatalog.empty(WORLD_ID, "Synthetic");
        ArchiveStore archives = new ArchiveStore();
        SnapshotScanner scanner = new SnapshotScanner();
        List<Path> paths = new ArrayList<>();
        long archiveBytes = 0;
        SnapshotManifest previous = null;
        String parent = null;
        if (linear) {
            writeRandom(source.resolve("base.bin"), BASE_BYTES, 91017L);
            previous = scanner.scan(source, null, null, new BackupCancellation());
            Path archive = writeArchive(archives, repository, "hidden-base.zip", source,
                previous, new ArrayList<>(previous.getFiles().keySet()), Collections.emptyList());
            catalog.add(new BackupVersion("base", FIXED_MTIME, BackupTrigger.MANUAL,
                BackupMode.FULL, archive.getFileName().toString(), null, null, false,
                bytes(previous), Files.size(archive), 0, previous,
                Collections.emptyList(), Collections.emptyList()));
            paths.add(archive);
            archiveBytes += Files.size(archive);
            parent = "base";
        }
        for (int number = 1; number <= visible; number++) {
            // Each delta updates one region-sized file while retaining the hidden full base.
            if (fileCount == 1) {
                writeRandom(source.resolve("region.bin"), payload, 10419L + number);
            } else {
                for (int file = 0; file < fileCount; file++) {
                    writeRandom(source.resolve(String.format(Locale.ROOT, "file-%04d.bin", file)),
                        payload, 10419L + number * 100_000L + file);
                }
            }
            // Always scan with previous=NULL: fixture generation does not reuse mtime/hash caches.
            SnapshotManifest manifest = scanner.scan(source, null, null, new BackupCancellation());
            String id = String.format(Locale.ROOT, "v%03d", number);
            String archiveName = id + ".zip";
            List<String> changed;
            List<String> deleted;
            if (linear) {
                SnapshotDiff diff = SnapshotDiff.between(previous, manifest);
                changed = diff.getChangedPaths();
                deleted = diff.getDeletedPaths();
                require(changed.equals(Collections.singletonList("region.bin")), "Unexpected linear delta");
            } else {
                changed = new ArrayList<>(manifest.getFiles().keySet());
                deleted = Collections.emptyList();
            }
            Path archive = writeArchive(archives, repository, archiveName, source,
                manifest, changed, deleted);
            BackupVersion version = linear
                ? new BackupVersion(id, FIXED_MTIME + number, BackupTrigger.MANUAL,
                    BackupMode.INCREMENTAL, archiveName, parent, "base", true,
                    bytes(manifest), Files.size(archive), 0, manifest, changed, deleted)
                : BackupVersion.full(id, FIXED_MTIME + number, BackupTrigger.MANUAL,
                    archiveName, bytes(manifest), Files.size(archive), 0, manifest);
            catalog.add(version); // Legacy catalog order is oldest first.
            paths.add(archive);
            archiveBytes += Files.size(archive);
            previous = manifest;
            parent = id;
        }
        new CatalogStore().save(repository, catalog);
        require(paths.size() == visible + (linear ? 1 : 0), "Fixture archive count mismatch");
        require(archiveBytes + BASE_BYTES + (long) payload * fileCount < 1_000_000_000L,
            "Fixture exceeds transient size budget");
        return new Fixture(name, repository, visible, paths, archiveBytes, linear);
    }

    private static Path writeArchive(ArchiveStore store, Path repository, String name,
            Path source, SnapshotManifest manifest, List<String> changed, List<String> deleted)
            throws Exception {
        Path archive = store.write(repository, name, source, manifest, changed, deleted,
            new BackupCancellation(), CompressionProfile.BALANCED);
        // ArchiveStore.write already verifies its published archive; this explicit check is untimed.
        require(store.readDescription(archive, new BackupCancellation()).getSnapshot().equals(manifest),
            "Generated archive does not match its snapshot");
        return archive;
    }

    private static Measurement measure(Fixture fixture, boolean progressive) throws Exception {
        BackupListReaderProbe probe = new BackupListReaderProbe(false);
        Session session = new Session(fixture, progressive, probe);
        try {
            session.start();
            session.pumpToTerminal();
            Measurement result = session.result();
            probe.assertExactlyOneReadPerArchive(fixture.archiveCount);
            require(result.terminal.getTotalCount() == fixture.visible, "Wrong visible count");
            require(result.terminal.getCheckedCount() == fixture.visible, "Not all targets checked");
            for (BackupVersion version : result.terminal.getVersions()) {
                require(result.terminal.isChecked(version.getId()), "Unchecked terminal target");
            }
            if (progressive) {
                require(result.initialMetadata >= result.started, "Missing initial metadata callback");
                require(result.initialMetadata <= result.workerComplete, "Metadata after worker completion");
                if (fixture.linear && result.errors.isEmpty()) {
                    require(result.readsAtFirstValid == fixture.archiveCount,
                        "Newest linear target should validate the entire chain before becoming recoverable");
                }
            } else {
                require(result.initialMetadata < 0, "Baseline unexpectedly published metadata");
                require(result.firstList == result.terminalAccepted, "Baseline list accepted before terminal");
            }
            return result;
        } finally {
            session.close();
        }
    }

    private static void proveMetadataWhileReaderBlocked(Fixture fixture) throws Exception {
        BackupListReaderProbe probe = new BackupListReaderProbe(true);
        Session session = new Session(fixture, true, probe);
        try {
            session.start();
            require(probe.awaitFirstRead(10, TimeUnit.SECONDS), "Reader did not reach blocking seam");
            Runnable callback = session.client.poll(10, TimeUnit.SECONDS);
            require(callback != null, "Metadata was not scheduled before blocked read");
            callback.run();
            require(probe.isFirstReadBlocked(), "Reader escaped proof gate");
            require(probe.getReadCount() == 0, "Archive read began before proof metadata acceptance");
            require(session.firstList >= session.started, "Client did not accept metadata while reader blocked");
            require(session.latest != null && session.latest.getCheckedCount() == 0,
                "Blocked-reader metadata already marked a target checked");
            require(!session.done && session.controller.isLoading(), "Load completed while reader blocked");
            probe.releaseFirstRead();
            session.pumpToTerminal();
            probe.assertExactlyOneReadPerArchive(fixture.archiveCount);
            System.out.println("blocked_reader_proof\t" + fixture.name
                + "\tmetadata_accepted=true\tactual_reads_while_blocked=0\tchecked_while_blocked=0");
        } finally {
            probe.releaseFirstRead();
            session.close();
        }
    }

    private static void proveErrorAgreement(Path root) throws Exception {
        Path owned = Files.createTempDirectory(root, "backup-list-");
        Fixture fixture = null;
        try {
            fixture = createFixture(owned, "corrupt-error-proof", false, 3, 64 * 1024);
            Files.write(fixture.archives.get(1), new byte[] { 1, 2, 3, 4 });
            Measurement baseline = measure(fixture, false);
            Measurement progressive = measure(fixture, true);
            assertAgreement(fixture, baseline, progressive);
            require(baseline.errors.size() == 1
                && "worldbackup.error.archive_corrupt".equals(baseline.errors.get("v002")),
                "Corrupt generated archive did not produce the expected error mapping");
            System.out.println("error_agreement_proof\tcorrupt_generated_archive\tchecked=3\tarchive_reads=3\terrors={v002=worldbackup.error.archive_corrupt}");
        } finally {
            cleanupFixture(root, owned, fixture, BackupListComparison::deleteOwned);
            require(!Files.exists(owned, LinkOption.NOFOLLOW_LINKS), "Error fixture cleanup failed");
        }
    }

    private static void proveCleanupWaitsForWorker(Path root) throws Exception {
        Path owned = Files.createTempDirectory(root, "backup-list-");
        Fixture fixture = null;
        Session blockedSession = null;
        ExecutorService blockedWorker = Executors.newSingleThreadExecutor();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            fixture = createFixture(owned, "ownership-proof", false, 1, 1024);
            // Exercise normal session shutdown and both real load paths before the injected failure.
            Measurement baseline = measure(fixture, false);
            Measurement progressive = measure(fixture, true);
            assertAgreement(fixture, baseline, progressive);
            require(baseline.errors.isEmpty() && progressive.errors.isEmpty(), "Smoke fixture was rejected");
            proveMetadataWhileReaderBlocked(fixture);
            blockedSession = new Session(fixture, true, new BackupListReaderProbe(false), blockedWorker);
            blockedWorker.submit(() -> {
                entered.countDown();
                boolean released = false;
                while (!released) {
                    try { release.await(); released = true; }
                    catch (InterruptedException ignored) { /* Intentionally outlive shutdownNow. */ }
                }
            });
            require(entered.await(10, TimeUnit.SECONDS), "Injected worker did not start");
            boolean closeFailed = false;
            try { blockedSession.close(0, TimeUnit.NANOSECONDS); }
            catch (AssertionError expected) { closeFailed = true; }
            require(closeFailed && !blockedWorker.isTerminated(), "Injected worker did not reproduce failed termination");
            AtomicInteger cleanupCalls = new AtomicInteger();
            boolean cleanupRefused = false;
            try {
                cleanupFixture(root, owned, fixture, (ignoredRoot, ignoredOwned) -> cleanupCalls.incrementAndGet());
            } catch (AssertionError expected) {
                cleanupRefused = true;
                require(expected.getMessage().contains(owned.toAbsolutePath().normalize().toString()),
                    "Cleanup failure did not identify the retained fixture");
            }
            require(cleanupCalls.get() == 0, "Cleanup was invoked while worker termination was unproven");
            require(cleanupRefused, "Fixture owner did not refuse cleanup after failed termination");
            require(Files.isDirectory(owned, LinkOption.NOFOLLOW_LINKS), "Unterminated worker fixture was removed");
            System.out.println("ownership_proof\ttermination_failure_observed=true\tcleanup_observer_calls=0\tfixture_retained=true");
        } finally {
            // Even the red test must stop its injected worker before deleting its exact owned fixture.
            release.countDown();
            if (blockedSession != null) blockedSession.close();
            else blockedWorker.shutdownNow();
            require(blockedWorker.awaitTermination(10, TimeUnit.SECONDS), "Proof worker did not terminate");
            cleanupFixture(root, owned, fixture, BackupListComparison::deleteOwned);
            require(!Files.exists(owned, LinkOption.NOFOLLOW_LINKS), "Proof fixture cleanup failed");
            System.out.println("ownership_proof_cleanup\tworker_terminated=true\tfixture_cleaned=true\tpath=" + owned);
        }
        System.out.println("backup_list_ownership_success=true normal_load_smoke=true no_live_test_workers=true generated_fixture_cleaned=true");
    }

    @FunctionalInterface
    private interface FixtureCleanup {
        void delete(Path root, Path owned) throws IOException;
    }

    /** A small ownership record; retaining it must not retain earlier parsed catalogs. */
    private static final class WorkerLease {
        boolean terminationProven;
    }

    private static void cleanupFixture(Path root, Path owned, Fixture fixture, FixtureCleanup cleanup)
            throws IOException {
        if (fixture != null) {
            Path target = owned.toAbsolutePath().normalize();
            require(fixture.repository.getParent().equals(target), "Wrong fixture owner for cleanup");
            for (WorkerLease lease : fixture.workerLeases) {
                if (!lease.terminationProven) {
                    System.err.println("fixture_retained\tpath=" + target
                        + "\treason=worker_termination_not_proven");
                    throw new AssertionError("Refusing fixture cleanup until every worker has terminated: " + target);
                }
            }
        }
        cleanup.delete(root, owned);
    }

    private static void assertAgreement(Fixture fixture, Measurement baseline, Measurement progressive) {
        require(ids(baseline.terminal).equals(ids(progressive.terminal)), "Terminal version IDs disagree");
        require(baseline.terminal.getCheckedCount() == progressive.terminal.getCheckedCount(),
            "Terminal checked counts disagree");
        require(baseline.errors.equals(progressive.errors), "Terminal error maps disagree");
        require(baseline.archiveReads == progressive.archiveReads
            && baseline.archiveReads == fixture.archiveCount, "Read counts changed or cache was lost");
        require(baseline.terminal.getRepository().equals(progressive.terminal.getRepository()),
            "Terminal repository paths disagree");
    }

    private static final class Session {
        final Fixture fixture;
        final boolean progressive;
        final BackupListReaderProbe probe;
        final Thread clientThread = Thread.currentThread();
        final ExecutorService worker;
        final LinkedBlockingQueue<Runnable> client = new LinkedBlockingQueue<>();
        final BackupManagerLoadController<BackupListState> controller;
        final AtomicLong catalogReady = new AtomicLong(-1);
        final AtomicLong initialMetadata = new AtomicLong(-1);
        final AtomicLong workerComplete = new AtomicLong(-1);
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final WorkerLease lease = new WorkerLease();
        long started;
        long firstList = -1;
        long firstValid = -1;
        long terminalAccepted = -1;
        int readsAtFirstValid = -1;
        boolean acceptedInitialMetadata;
        boolean done;
        BackupListState latest;
        BackupListState terminal;

        Session(Fixture fixture, boolean progressive, BackupListReaderProbe probe) {
            this(fixture, progressive, probe, Executors.newSingleThreadExecutor());
        }

        Session(Fixture fixture, boolean progressive, BackupListReaderProbe probe, ExecutorService worker) {
            this.fixture = fixture;
            this.progressive = progressive;
            this.probe = probe;
            this.worker = worker;
            this.controller = new BackupManagerLoadController<>(worker, client::add);
            fixture.workerLeases.add(lease);
        }

        void start() {
            started = System.nanoTime();
            BackupManagerLoadController.Completion<BackupListState> completion =
                new BackupManagerLoadController.Completion<BackupListState>() {
                    public void succeeded(BackupListState value) {
                        terminalAccepted = System.nanoTime();
                        accept(value, terminalAccepted);
                        terminal = value;
                        done = true;
                    }
                    public void failed(Throwable error) {
                        failure.set(error);
                        done = true;
                    }
                };
            if (progressive) {
                BackupManagerListLoader loader = new BackupManagerListLoader(
                    new BackupManagerService(), probe.getRestorer());
                controller.startStreaming((cancel, progress, updated) -> {
                    try {
                        return loader.loadBackups(fixture.repository, WORLD_ID, cancel, progress, state -> {
                            long now = System.nanoTime();
                            if (initialMetadata.compareAndSet(-1, now)) {
                                require(state.getCheckedCount() == 0, "First callback was not unchecked metadata");
                                require(probe.getReadCount() == 0, "Initial metadata followed an archive read");
                                catalogReady.set(now);
                            }
                            updated.accept(state);
                        });
                    } finally {
                        workerComplete.set(System.nanoTime());
                    }
                }, state -> accept(state, System.nanoTime()), completion);
            } else {
                controller.startWithProgress((cancel, progress) -> {
                    try {
                        BackupCatalog catalog = new BackupManagerService().load(
                            fixture.repository, WORLD_ID, cancel);
                        catalogReady.set(System.nanoTime());
                        BackupRestorer.AvailabilityReport report = probe.getRestorer()
                            .validateAvailabilityBatch(fixture.repository, WORLD_ID, catalog, cancel, progress);
                        BackupListState result = BackupListState.backups(fixture.repository, catalog.getVersions());
                        for (BackupVersion version : catalog.getVersions()) {
                            if (!version.isVisible()) continue;
                            String error = report.getErrorKey(version.getId());
                            result = result.withResult(error == null
                                ? BackupRestorer.AvailabilityResult.success(version.getId())
                                : BackupRestorer.AvailabilityResult.failure(version.getId(), error));
                        }
                        require(report.getValidatedArchiveCount() == probe.getReadCount(),
                            "Batch reported archive count differs from actual reader calls");
                        return result;
                    } finally {
                        workerComplete.set(System.nanoTime());
                    }
                }, completion);
            }
        }

        void accept(BackupListState value, long acceptedAt) {
            require(Thread.currentThread() == clientThread, "Client callback ran on the worker thread");
            if (firstList < 0) firstList = acceptedAt;
            if (value.getCheckedCount() == 0) acceptedInitialMetadata = true;
            latest = value;
            if (firstValid < 0) {
                for (BackupVersion version : value.getVersions()) {
                    if (value.isRecoverable(version.getId())) {
                        firstValid = acceptedAt;
                        readsAtFirstValid = probe.getReadCount();
                        break;
                    }
                }
            }
        }

        void pumpToTerminal() throws Exception {
            long deadline = System.nanoTime() + TIMEOUT_NANOS;
            while (!done) {
                long remaining = deadline - System.nanoTime();
                require(remaining > 0, "Timed out waiting for client terminal acceptance");
                Runnable callback = client.poll(Math.min(remaining, TimeUnit.SECONDS.toNanos(1)),
                    TimeUnit.NANOSECONDS);
                if (callback != null) callback.run();
            }
            if (failure.get() != null) throw new AssertionError("Load failed", failure.get());
            require(controller.isLoaded() && !controller.isLoading(), "Controller did not accept terminal state");
            require(terminal != null && workerComplete.get() >= started, "Missing worker or terminal timestamp");
        }

        Measurement result() {
            return new Measurement(progressive, started, catalogReady.get(), initialMetadata.get(),
                firstList, firstValid, workerComplete.get(), terminalAccepted, probe.getReadCount(),
                readsAtFirstValid, progressive && !acceptedInitialMetadata, terminal);
        }

        void close() throws InterruptedException {
            close(10, TimeUnit.SECONDS);
        }

        void close(long timeout, TimeUnit unit) throws InterruptedException {
            probe.releaseFirstRead();
            controller.cancel();
            worker.shutdownNow();
            require(worker.awaitTermination(timeout, unit), "Worker did not terminate before cleanup");
            lease.terminationProven = true;
        }
    }

    private static final class Measurement {
        final boolean progressive;
        final long started, catalogReady, initialMetadata, firstList, firstValid;
        final long workerComplete, terminalAccepted;
        final int archiveReads, readsAtFirstValid;
        final boolean metadataCoalesced;
        final BackupListState terminal;
        final Map<String, String> errors = new LinkedHashMap<>();

        Measurement(boolean progressive, long started, long catalogReady, long initialMetadata,
                long firstList, long firstValid, long workerComplete, long terminalAccepted,
                int archiveReads, int readsAtFirstValid, boolean metadataCoalesced, BackupListState terminal) {
            this.progressive = progressive;
            this.started = started;
            this.catalogReady = catalogReady;
            this.initialMetadata = initialMetadata;
            this.firstList = firstList;
            this.firstValid = firstValid;
            this.workerComplete = workerComplete;
            this.terminalAccepted = terminalAccepted;
            this.archiveReads = archiveReads;
            this.readsAtFirstValid = readsAtFirstValid;
            this.metadataCoalesced = metadataCoalesced;
            this.terminal = terminal;
            for (BackupVersion version : terminal.getVersions()) {
                String error = terminal.getErrorKey(version.getId());
                if (error != null) errors.put(version.getId(), error);
            }
        }

        long[] times() {
            return new long[] { catalogReady, initialMetadata, firstList, firstValid,
                workerComplete, terminalAccepted };
        }
    }

    private static final class Fixture {
        final String name;
        final Path repository;
        final int visible, archiveCount;
        final List<Path> archives;
        final List<WorkerLease> workerLeases = new ArrayList<>();
        final long archiveBytes;
        final boolean linear;
        Fixture(String name, Path repository, int visible, List<Path> archives,
                long archiveBytes, boolean linear) {
            this.name = name;
            this.repository = repository;
            this.visible = visible;
            this.archives = archives;
            this.archiveCount = archives.size();
            this.archiveBytes = archiveBytes;
            this.linear = linear;
        }
    }

    private static void printRaw(Fixture fixture, int iteration, Measurement value) {
        System.out.printf(Locale.ROOT,
            "raw\t%s\t%s\t%d\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%d\t%d\t%s%n",
            fixture.name, iteration == 0 ? "warmup" : "measured", iteration,
            value.progressive ? "progressive" : "baseline", elapsed(value, value.catalogReady),
            elapsed(value, value.initialMetadata), elapsed(value, value.firstList),
            elapsed(value, value.firstValid), elapsed(value, value.workerComplete),
            elapsed(value, value.terminalAccepted), value.archiveReads,
            value.readsAtFirstValid, value.metadataCoalesced);
        System.out.flush();
    }

    private static void printSummary(String name, List<Measurement> values, boolean progressive) {
        String[] names = { "worker_catalog_ready", "worker_initial_metadata", "first_client_list",
            "first_valid_client", "worker_complete", "terminal_client" };
        for (int metric = 0; metric < names.length; metric++) {
            List<Long> sorted = new ArrayList<>();
            int coalesced = 0;
            for (Measurement value : values) {
                if (value.progressive != progressive) continue;
                if (value.metadataCoalesced) coalesced++;
                long time = value.times()[metric];
                if (time >= 0) sorted.add(time - value.started);
            }
            Collections.sort(sorted);
            String median = sorted.isEmpty() ? "NA" : millis(sorted.get(sorted.size() / 2));
            String min = sorted.isEmpty() ? "NA" : millis(sorted.get(0));
            String max = sorted.isEmpty() ? "NA" : millis(sorted.get(sorted.size() - 1));
            System.out.printf(Locale.ROOT,
                "summary\t%s\t%s\t%s\tmedian_ms=%s\tmin_ms=%s\tmax_ms=%s\tmeasured_runs=%d\tcoalesced_runs=%d%n",
                name, progressive ? "progressive" : "baseline", names[metric], median, min, max,
                MEASURED_RUNS, coalesced);
        }
    }

    private static String elapsed(Measurement measurement, long timestamp) {
        return timestamp < 0 ? "NA" : millis(timestamp - measurement.started);
    }
    private static String millis(long nanos) { return String.format(Locale.ROOT, "%.3f", nanos / 1_000_000.0); }
    private static List<String> ids(BackupListState state) {
        List<String> result = new ArrayList<>();
        for (BackupVersion version : state.getVersions()) result.add(version.getId());
        return result;
    }
    private static long bytes(SnapshotManifest manifest) {
        long result = 0;
        for (FileFingerprint fingerprint : manifest.getFiles().values()) result += fingerprint.getSize();
        return result;
    }
    private static void writeRandom(Path target, int size, long seed) throws IOException {
        Random random = new Random(seed);
        byte[] buffer = new byte[Math.min(size, 64 * 1024)];
        try (OutputStream stream = Files.newOutputStream(target)) {
            int remaining = size;
            while (remaining > 0) {
                random.nextBytes(buffer);
                int count = Math.min(remaining, buffer.length);
                stream.write(buffer, 0, count);
                remaining -= count;
            }
        }
        Files.setLastModifiedTime(target, FileTime.fromMillis(FIXED_MTIME));
    }

    private static void requirePlainDirectory(Path directory) throws IOException {
        Path absolute = directory.toAbsolutePath().normalize();
        BasicFileAttributes attributes = Files.readAttributes(absolute,
            BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isDirectory() || attributes.isSymbolicLink() || attributes.isOther()
                || !absolute.toRealPath().equals(absolute)) {
            throw new IOException("Refusing nonplain directory: " + absolute);
        }
    }

    private static void deleteOwned(Path root, Path owned) throws IOException {
        Path absoluteRoot = root.toAbsolutePath().normalize();
        Path target = owned.toAbsolutePath().normalize();
        // Validate the precise owned absolute target before every recursive cleanup.
        requirePlainDirectory(absoluteRoot);
        if (target.equals(absoluteRoot) || !target.startsWith(absoluteRoot)
                || !Objects.equals(target.getParent(), absoluteRoot)
                || !target.getFileName().toString().startsWith("backup-list-")) {
            throw new IOException("Refusing cleanup outside exact owned fixture: " + target);
        }
        requirePlainDirectory(target);
        // No FOLLOW_LINKS: validate every visited directory to reject junctions too.
        Files.walkFileTree(target, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attrs)
                    throws IOException {
                requirePlainDirectory(directory);
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (!file.toAbsolutePath().normalize().startsWith(target)) {
                    throw new IOException("Cleanup file escaped fixture");
                }
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path directory, IOException failure)
                    throws IOException {
                if (failure != null) throw failure;
                Files.delete(directory);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
