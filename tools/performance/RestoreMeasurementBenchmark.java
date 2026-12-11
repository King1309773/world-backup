package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupCatalog;
import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.BackupMode;
import com.rlcmj.worldbackup.core.BackupTrigger;
import com.rlcmj.worldbackup.core.BackupVersion;
import com.rlcmj.worldbackup.core.CompressionProfile;
import com.rlcmj.worldbackup.core.FileFingerprint;
import com.rlcmj.worldbackup.core.SnapshotManifest;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** Tool-only, synchronous baseline: exclusively generated data, no Minecraft runtime. */
public final class RestoreMeasurementBenchmark {
    private static final String WORLD = "World1";
    private static final long SEED = 0x524C434D4A2026L;
    private static final long MTIME = 1_700_000_000_000L;
    private static final long RESTORE_TIME = MTIME + 100_000L;
    private static final int MEASURED_RUNS = 3;
    private static final String OWNED_PREFIX = "restore-measurement-";
    private static final EnumSet<RestoreMetrics.Phase> NORMAL_PHASES = EnumSet.of(
        RestoreMetrics.Phase.PREPARE, RestoreMetrics.Phase.SOURCE_VALIDATE,
        RestoreMetrics.Phase.REBUILD, RestoreMetrics.Phase.VERIFY_TEMP,
        RestoreMetrics.Phase.PROTECT_ORIGINAL, RestoreMetrics.Phase.PROMOTE,
        RestoreMetrics.Phase.VERIFY_FINAL);

    private RestoreMeasurementBenchmark() { }

    public static void main(String[] args) throws Exception {
        require(args.length == 1, "Exactly the repository build/performance root is required");
        Path repository = Paths.get("").toAbsolutePath().normalize();
        requirePlainAncestors(repository);
        Path expected = repository.resolve("build").resolve("performance");
        Path requested = Paths.get(args[0]).toAbsolutePath().normalize();
        require(requested.equals(expected), "Refusing arbitrary input root: " + requested);
        requirePlainAncestors(expected);
        require(expected.toRealPath().equals(requested), "Input root must be canonical");
        require(Files.isRegularFile(repository.resolve(
            "src/main/java/com/rlcmj/worldbackup/storage/BackupRestorer.java")),
            "Run from the source repository through run-restore-measurement.ps1");

        System.out.println("restore_measurement_baseline=current algorithm only; no old/new speedup claim");
        System.out.println("method=one generation-warm warmup plus three measured restores per case; warm/cache-uncontrolled; fixed_seed=" + SEED);
        System.out.println("excluded=fixture generation, archive writes/checks, fresh original creation, correctness hashing, printing, per-run cleanup; collector overhead included");
        System.out.println("limits=not native Minecraft, FPS, cold-disk, or old-JAR measurement; no OS cache flush; synchronous; no workers");
        System.out.println("counters=actual uncompressed payload/file-hash streams; not metadata or physical IO; archive validation means internal CRC/SHA/manifest completion");
        System.out.println("aggregation=outer timer and Report total are independent totals; nested phase durations/counters MUST NOT be summed; NOT_RUN/unknown=NA");
        System.out.println("runtime_java=" + System.getProperty("java.version") + " vm=" + System.getProperty("java.vm.name"));

        Path owned = Files.createTempDirectory(expected, OWNED_PREFIX);
        requireOwned(expected, owned);
        System.out.println("owned_fixture_root=" + owned);
        boolean completed = false;
        try {
            int runCleanups = 0;
            for (Case kind : Case.values()) runCleanups += runCase(expected, owned, kind);
            require(runCleanups == 24, "Every verified warmup/measured tree must be released before the next run");
            corruptHiddenProof(owned);
            rollbackProof(owned);
            completed = true;
        } finally {
            // There are no workers or child processes that could still use these files.
            try {
                deleteOwned(expected, owned);
                int residual = Files.exists(owned, LinkOption.NOFOLLOW_LINKS) ? 1 : 0;
                System.out.println("cleanup_owned_root=" + owned + " synchronous=true residual_owned_fixture_count=" + residual);
                require(residual == 0, "Owned fixture still exists");
            } catch (Throwable cleanupFailure) {
                System.err.println("CLEANUP_FAILED preserved_fixture_path=" + owned);
                throw cleanupFailure;
            }
        }
        require(completed, "Benchmark did not complete");
        System.out.println("RESTORE_MEASUREMENT_SUCCESS cases=6 warmups=6 measured_samples=18 failure_proofs=2 run_cleanups=24 cleanup_residual=0");
    }

    private enum Case {
        INDEPENDENT_FULL("independent-full", 0),
        BASE_PLUS_2("base-plus-2-deltas", 2),
        BASE_PLUS_10("base-plus-10-deltas", 10),
        REWRITE_8M("same-8MiB-rewritten-5-deltas", 5),
        MANY_SMALL("2048-files-1KiB", 0),
        REAPPEAR("deletion-then-reappearance-2-deltas", 2);
        final String label;
        final int deltas;
        Case(String label, int deltas) { this.label = label; this.deltas = deltas; }
    }

    private static int runCase(Path performanceRoot, Path owned, Case kind) throws Exception {
        Fixture fixture = generate(Files.createDirectory(owned.resolve(kind.label)), kind);
        printFixture(fixture);
        List<Sample> measured = new ArrayList<>();
        for (int run = 0; run <= MEASURED_RUNS; run++) {
            Original original = freshOriginal(fixture.root, "run-" + run);
            Collector collector = new Collector();
            BackupRestorer restorer = restorer(collector, Files::move, "run-" + run);
            long started = System.nanoTime();
            Path restored = restorer.restore(original.game, original.saves, WORLD,
                fixture.repository, fixture.target);
            long outerNanos = System.nanoTime() - started;
            // Every validation below is outside the restore-only measured interval.
            RestoreMetrics.Report report = collector.single(true);
            require(restored.equals(original.world), "Restore returned an unexpected final path");
            verifyTree(restored, fixture.expected);
            Path safety = onlyDirectory(original.game.resolve("restore-safety"));
            verifyTree(safety, original.expected);
            require(Arrays.equals(Files.readAllBytes(safety.resolve("original-safety.txt")),
                original.marker), "Original safety file changed");
            requireNoChildren(original.game.resolve("worldbackup-tmp"));
            verifyNormalMetrics(fixture, original, report, outerNanos);
            Sample sample = new Sample(outerNanos, report);
            printSample(fixture.kind.label, run == 0 ? "WARMUP" : "MEASURED", run, sample);
            if (run > 0) measured.add(sample);
            deleteRun(performanceRoot, owned, fixture, original.game, run);
        }
        printSummary(fixture.kind.label, measured);
        return MEASURED_RUNS + 1;
    }

    private static Fixture generate(Path root, Case kind) throws Exception {
        Path source = Files.createDirectory(root.resolve("generated-source"));
        Path repository = Files.createDirectory(root.resolve("repository"));
        BackupCatalog catalog = BackupCatalog.empty(WORLD, "Generated restore measurement");
        ArchiveStore store = new ArchiveStore();
        SnapshotScanner scanner = new SnapshotScanner();
        List<ArchiveFact> archives = new ArrayList<>();
        if (kind == Case.MANY_SMALL) {
            for (int file = 0; file < 2048; file++) {
                String name = file == 0 ? "level.dat" : String.format(Locale.ROOT, "data/file-%04d.bin", file);
                writeRandom(source.resolve(name), 1024, SEED + file, MTIME);
            }
        } else {
            writeRandom(source.resolve("level.dat"), 4096, SEED, MTIME);
            if (kind == Case.INDEPENDENT_FULL) {
                writeRandom(source.resolve("region/r.0.0.mca"), 2 * 1024 * 1024, SEED + 1, MTIME);
            } else if (kind == Case.REWRITE_8M) {
                writeRandom(source.resolve("region/r.0.0.mca"), 8 * 1024 * 1024, SEED + 1, MTIME);
            } else if (kind == Case.REAPPEAR) {
                writeRandom(source.resolve("data/stable.bin"), 256 * 1024, SEED + 1, MTIME);
                writeRandom(source.resolve("data/reappears.bin"), 64 * 1024, SEED + 2, MTIME);
            } else {
                writeRandom(source.resolve("data/stable.bin"), 1024 * 1024, SEED + 1, MTIME);
                writeRandom(source.resolve("region/r.0.0.mca"), 256 * 1024, SEED + 2, MTIME);
            }
        }
        SnapshotManifest previous = null;
        String parent = null;
        for (int version = 0; version <= kind.deltas; version++) {
            if (version > 0) {
                if (kind == Case.REAPPEAR) {
                    if (version == 1) Files.delete(source.resolve("data/reappears.bin"));
                    else writeRandom(source.resolve("data/reappears.bin"), 64 * 1024,
                        SEED + 100 + version, MTIME + version * 2000L);
                } else {
                    writeRandom(source.resolve("region/r.0.0.mca"),
                        kind == Case.REWRITE_8M ? 8 * 1024 * 1024 : 256 * 1024,
                        SEED + 100 + version, MTIME + version * 2000L);
                }
            }
            // Never reuse historic fingerprints, even for a same-size rewrite.
            SnapshotManifest manifest = scanner.scan(source, null, null, new BackupCancellation());
            List<String> included = version == 0 ? new ArrayList<>(manifest.getFiles().keySet())
                : SnapshotDiff.between(previous, manifest).getChangedPaths();
            List<String> deleted = version == 0 ? Collections.emptyList()
                : SnapshotDiff.between(previous, manifest).getDeletedPaths();
            if (version > 0) {
                if (kind == Case.REAPPEAR && version == 1) {
                    require(included.isEmpty() && deleted.equals(Collections.singletonList("data/reappears.bin")),
                        "Deletion fixture must contain the deletion only");
                } else {
                    require(included.equals(Collections.singletonList(kind == Case.REAPPEAR
                        ? "data/reappears.bin" : "region/r.0.0.mca")) && deleted.isEmpty(),
                        "Delta fixture must contain exactly the rewritten/reappearing payload");
                }
            }
            String id = "v" + version;
            String archiveName = id + ".zip";
            Path archive = store.write(repository, archiveName, source, manifest, included,
                deleted, new BackupCancellation(), CompressionProfile.BALANCED);
            ArchiveStore.ArchiveDescription description = store.readDescription(archive, new BackupCancellation());
            require(description.getSnapshot().equals(manifest)
                && new TreeSet<>(description.getIncluded()).equals(new TreeSet<>(included))
                && new TreeSet<>(description.getDeleted()).equals(new TreeSet<>(deleted)),
                "Generated archive did not validate against its manifest");
            long payload = 0;
            for (String path : included) payload += manifest.get(path).getSize();
            archives.add(new ArchiveFact(archive, Files.size(archive), payload, included.size(), deleted.size()));
            catalog.add(new BackupVersion(id, MTIME + version * 2000L, BackupTrigger.MANUAL,
                version == 0 ? BackupMode.FULL : BackupMode.INCREMENTAL, archiveName,
                parent, version == 0 ? null : "v0", version == kind.deltas,
                bytes(manifest), Files.size(archive), 0, manifest,
                version == 0 ? Collections.emptyList() : included, deleted));
            previous = manifest;
            parent = id;
        }
        new CatalogStore().save(repository, catalog);
        require(new CatalogStore().load(repository).equals(catalog), "Generated catalog round trip failed");
        require(archives.size() == kind.deltas + 1, "Wrong chain length");
        if (kind == Case.MANY_SMALL) require(previous.getFiles().size() == 2048 && bytes(previous) == 2097152,
            "Many-small fixture must be exactly 2048 files of 1KiB");
        verifyTree(source, previous);
        return new Fixture(root, kind, repository, parent, previous, archives);
    }

    private static Original freshOriginal(Path root, String name) throws Exception {
        Path game = Files.createDirectory(root.resolve(name));
        Path saves = Files.createDirectory(game.resolve("saves"));
        Path world = Files.createDirectory(saves.resolve(WORLD));
        byte[] marker = "Generated original world: retain this safety file exactly.\n".getBytes(StandardCharsets.UTF_8);
        Files.write(world.resolve("original-safety.txt"), marker);
        Files.setLastModifiedTime(world.resolve("original-safety.txt"), FileTime.fromMillis(MTIME));
        writeRandom(world.resolve("data/original.bin"), 64 * 1024, SEED + 999, MTIME);
        SnapshotManifest expected = new SnapshotScanner().scan(world, null, null, new BackupCancellation());
        verifyTree(world, expected);
        return new Original(game, saves, world, marker, expected);
    }

    private static BackupRestorer restorer(Collector collector, BackupRestorer.MoveOperations moves, String id) {
        return new BackupRestorer(new ArchiveStore(), new CatalogStore(), moves,
            () -> RESTORE_TIME, () -> id, () -> new RestoreMetrics(System::nanoTime, collector));
    }

    private static void verifyNormalMetrics(Fixture fixture, Original original,
            RestoreMetrics.Report report, long outerNanos) {
        verifyReport(report);
        require(report.elapsedNanos >= 0 && outerNanos >= report.elapsedNanos, "Invalid independent total clocks");
        for (RestoreMetrics.Phase phase : RestoreMetrics.Phase.values()) {
            expectStatus(report, phase, NORMAL_PHASES.contains(phase)
                ? RestoreMetrics.Status.SUCCEEDED : RestoreMetrics.Status.NOT_RUN);
        }
        long payloadBytes = fixture.payloadBytes();
        long payloadFiles = fixture.payloadFiles();
        expectArchiveCounters(report.phase(RestoreMetrics.Phase.SOURCE_VALIDATE).counters,
            fixture.archives.size(), payloadBytes, 0, payloadFiles, 0);
        expectArchiveCounters(report.phase(RestoreMetrics.Phase.REBUILD).counters,
            fixture.archives.size(), 2 * payloadBytes, payloadBytes, 2 * payloadFiles, payloadFiles);
        expectTreeCounters(report.phase(RestoreMetrics.Phase.VERIFY_TEMP).counters,
            bytes(fixture.expected), fixture.expected.getFiles().size());
        expectTreeCounters(report.phase(RestoreMetrics.Phase.PROTECT_ORIGINAL).counters,
            2 * bytes(original.expected), 2 * original.expected.getFiles().size());
        expectTreeCounters(report.phase(RestoreMetrics.Phase.VERIFY_FINAL).counters,
            bytes(fixture.expected) + bytes(original.expected),
            fixture.expected.getFiles().size() + original.expected.getFiles().size());
        expectUnknown(report.phase(RestoreMetrics.Phase.PREPARE).counters);
        expectUnknown(report.phase(RestoreMetrics.Phase.PROMOTE).counters);
    }

    private static void verifyReport(RestoreMetrics.Report report) {
        require(report.elapsedNanos >= 0, "Report total clock is unknown");
        require(report.phases.size() == RestoreMetrics.Phase.values().length, "Missing phase report");
        for (RestoreMetrics.Phase phase : RestoreMetrics.Phase.values()) {
            RestoreMetrics.PhaseReport value = report.phase(phase);
            long[] counters = values(value.counters);
            for (long counter : counters) require(counter >= -1, "Invalid counter sentinel");
            if (value.status == RestoreMetrics.Status.NOT_RUN) {
                require(value.attempts.isEmpty(), "NOT_RUN has attempts");
                expectUnknown(value.counters);
            } else {
                require(value.elapsedNanos >= 0 && value.elapsedNanos <= report.elapsedNanos,
                    "Phase duration is outside the operation clock");
                require(value.attempts.size() == 1, "Generated scenario unexpectedly retried phase " + phase);
                require(value.attempts.get(0).status == value.status, "Attempt/phase status mismatch");
            }
            if (value.counters.archiveOpens >= 0 && value.counters.archivesValidated >= 0) {
                require(value.counters.archiveOpens >= value.counters.archivesValidated,
                    "Archive validation completion exceeds opens");
            }
        }
    }

    private static void expectArchiveCounters(RestoreMetrics.Counters c, long archives,
            long reads, long writes, long readFiles, long writtenFiles) {
        require(Arrays.equals(values(c), new long[] { archives, archives, reads, writes, readFiles, writtenFiles }),
            "Archive payload/read-completion counters differ: " + counterText(c));
    }

    private static void expectTreeCounters(RestoreMetrics.Counters c, long reads, long files) {
        require(Arrays.equals(values(c), new long[] { -1, -1, reads, -1, files, -1 }),
            "Tree hash counters or unknown dimensions differ: " + counterText(c));
    }

    private static void expectUnknown(RestoreMetrics.Counters c) {
        require(Arrays.equals(values(c), new long[] { -1, -1, -1, -1, -1, -1 }),
            "Unobserved counters must remain unknown: " + counterText(c));
    }

    private static void expectStatus(RestoreMetrics.Report report, RestoreMetrics.Phase phase,
            RestoreMetrics.Status status) {
        require(report.phase(phase).status == status, "Unexpected " + phase + " status: " + report.phase(phase).status);
    }

    private static void corruptHiddenProof(Path owned) throws Exception {
        Fixture fixture = generate(Files.createDirectory(owned.resolve("proof-corrupt-hidden")), Case.BASE_PLUS_2);
        Original original = freshOriginal(fixture.root, "original");
        Path safety = Files.createDirectory(original.game.resolve("restore-safety"));
        Path temporary = Files.createDirectory(original.game.resolve("worldbackup-tmp"));
        Files.write(safety.resolve("existing-safety-sentinel.txt"), new byte[] { 11, 12 });
        Files.write(temporary.resolve("existing-temp-sentinel.txt"), new byte[] { 21, 22 });
        Tree before = readTree(original.game);
        BackupCatalog catalog = new CatalogStore().load(fixture.repository);
        require(!catalog.getVersions().get(0).isVisible(), "Corruption proof base must be hidden");
        Files.write(fixture.archives.get(0).path, new byte[] { 1, 2, 3, 4 });
        Collector collector = new Collector();
        BackupException failure = expectFailure(restorer(collector, Files::move, "corrupt-proof"), original, fixture);
        require("worldbackup.error.archive_corrupt".equals(failure.getTranslationKey()), "Wrong hidden corruption error");
        RestoreMetrics.Report report = collector.single(false);
        verifyReport(report);
        expectStatus(report, RestoreMetrics.Phase.PREPARE, RestoreMetrics.Status.SUCCEEDED);
        expectStatus(report, RestoreMetrics.Phase.SOURCE_VALIDATE, RestoreMetrics.Status.FAILED);
        for (RestoreMetrics.Phase phase : RestoreMetrics.Phase.values()) {
            if (phase != RestoreMetrics.Phase.PREPARE && phase != RestoreMetrics.Phase.SOURCE_VALIDATE)
                expectStatus(report, phase, RestoreMetrics.Status.NOT_RUN);
        }
        require(before.equals(readTree(original.game)), "Corrupt hidden archive changed original/safety/temp state");
        verifyTree(original.world, original.expected);
        require(report.phase(RestoreMetrics.Phase.SOURCE_VALIDATE).counters.archivesValidated == 0,
            "Corrupt archive must not count as completed validation");
        printReport("proof-corrupt-hidden", "UNTIMED_PROOF", 0, report);
        System.out.println("PROOF_OK hidden_archive_corrupt=true key=" + failure.getTranslationKey()
            + " original_preserved=true safety_temp_unchanged=true completed_validations=0");
    }

    private static void rollbackProof(Path owned) throws Exception {
        Fixture fixture = generate(Files.createDirectory(owned.resolve("proof-promotion-rollback")), Case.INDEPENDENT_FULL);
        Original original = freshOriginal(fixture.root, "original");
        int[] promotionAttempts = { 0 };
        int[] rollbackMoves = { 0 };
        BackupRestorer.MoveOperations moves = (source, target, options) -> {
            if (source.getParent().equals(original.game.resolve("worldbackup-tmp"))) {
                promotionAttempts[0]++;
                throw new IOException("Generated proof: promotion failure before move");
            }
            if (source.getParent().equals(original.game.resolve("restore-safety"))) rollbackMoves[0]++;
            Files.move(source, target, options);
        };
        Collector collector = new Collector();
        BackupException failure = expectFailure(restorer(collector, moves, "rollback-proof"), original, fixture);
        require("worldbackup.error.restore_swap".equals(failure.getTranslationKey()), "Wrong promotion failure error");
        require(promotionAttempts[0] == 1 && rollbackMoves[0] == 1, "Actual promotion/rollback moves were not exercised");
        RestoreMetrics.Report report = collector.single(false);
        verifyReport(report);
        for (RestoreMetrics.Phase phase : RestoreMetrics.Phase.values()) {
            RestoreMetrics.Status expected = phase == RestoreMetrics.Phase.PROMOTE ? RestoreMetrics.Status.FAILED
                : phase == RestoreMetrics.Phase.VERIFY_FINAL || phase == RestoreMetrics.Phase.RECOVERY_DISCOVERY
                    ? RestoreMetrics.Status.NOT_RUN : RestoreMetrics.Status.SUCCEEDED;
            expectStatus(report, phase, expected);
        }
        verifyTree(original.world, original.expected);
        require(Arrays.equals(Files.readAllBytes(original.world.resolve("original-safety.txt")), original.marker),
            "Rollback did not preserve original safety file content");
        requireNoChildren(original.game.resolve("worldbackup-tmp"));
        requireNoChildren(original.game.resolve("restore-safety"));
        expectTreeCounters(report.phase(RestoreMetrics.Phase.ROLLBACK).counters,
            bytes(original.expected), original.expected.getFiles().size());
        printReport("proof-promotion-rollback", "UNTIMED_PROOF", 0, report);
        System.out.println("PROOF_OK promotion_failure=true key=" + failure.getTranslationKey()
            + " promotion_attempts=1 actual_rollback_moves=1 promote=FAILED rollback=SUCCEEDED original_preserved=true temp_children=0 safety_children=0");
    }

    private static BackupException expectFailure(BackupRestorer restorer, Original original, Fixture fixture) throws Exception {
        try { restorer.restore(original.game, original.saves, WORLD, fixture.repository, fixture.target); }
        catch (BackupException expected) { return expected; }
        throw new AssertionError("Generated failure proof unexpectedly restored successfully");
    }

    private static void printFixture(Fixture fixture) throws Exception {
        System.out.println("CASE name=" + fixture.kind.label + " chain_length=" + fixture.archives.size()
            + " final_tree_bytes=" + bytes(fixture.expected) + " final_file_count=" + fixture.expected.getFiles().size()
            + " correctness_sha256=" + treeDigest(fixture.expected) + " payload_bytes_across_chain=" + fixture.payloadBytes()
            + " payload_files_across_chain=" + fixture.payloadFiles());
        long total = 0;
        for (ArchiveFact archive : fixture.archives) {
            total += archive.size;
            System.out.println("ARCHIVE case=" + fixture.kind.label + " name=" + archive.path.getFileName()
                + " actual_archive_bytes=" + archive.size + " actual_uncompressed_payload_bytes=" + archive.payloadBytes
                + " included_files=" + archive.files + " deleted_paths=" + archive.deleted);
        }
        System.out.println("ARCHIVES_TOTAL case=" + fixture.kind.label + " actual_archive_bytes=" + total);
    }

    private static void printSample(String name, String mode, int run, Sample sample) {
        System.out.println("RAW case=" + name + " mode=" + mode + " run=" + run
            + " outer_elapsed_ns=" + sample.outerNanos + " report_total_ns=" + sample.report.elapsedNanos
            + " succeeded=" + sample.report.succeeded + " correctness=PASS original_safety=PASS temp_children=0");
        printReport(name, mode, run, sample.report);
    }

    private static void printReport(String name, String mode, int run, RestoreMetrics.Report report) {
        for (RestoreMetrics.Phase phase : RestoreMetrics.Phase.values()) {
            RestoreMetrics.PhaseReport value = report.phase(phase);
            System.out.println("PHASE case=" + name + " mode=" + mode + " run=" + run + " phase=" + phase
                + " status=" + value.status + " elapsed_ns=" + (value.status == RestoreMetrics.Status.NOT_RUN ? "NA" : number(value.elapsedNanos))
                + " attempts=" + value.attempts.size() + " " + counterText(value.counters));
        }
    }

    private static void printSummary(String name, List<Sample> samples) {
        require(samples.size() == MEASURED_RUNS, "Summary must contain exactly three measured samples");
        long[] outer = new long[samples.size()];
        long[] total = new long[samples.size()];
        for (int i = 0; i < samples.size(); i++) { outer[i] = samples.get(i).outerNanos; total[i] = samples.get(i).report.elapsedNanos; }
        System.out.println("SUMMARY case=" + name + " measured_samples=" + samples.size()
            + " units=ns order=median/min/max outer_elapsed=" + stats(outer) + " report_total=" + stats(total));
        for (RestoreMetrics.Phase phase : RestoreMetrics.Phase.values()) {
            long[] elapsed = new long[samples.size()];
            long[][] counters = new long[6][samples.size()];
            RestoreMetrics.Status status = samples.get(0).report.phase(phase).status;
            for (int i = 0; i < samples.size(); i++) {
                RestoreMetrics.PhaseReport value = samples.get(i).report.phase(phase);
                require(value.status == status, "Inconsistent measured phase statuses");
                elapsed[i] = status == RestoreMetrics.Status.NOT_RUN ? -1 : value.elapsedNanos;
                long[] values = values(value.counters);
                for (int counter = 0; counter < values.length; counter++) counters[counter][i] = values[counter];
            }
            System.out.println("SUMMARY_PHASE case=" + name + " phase=" + phase + " status=" + status
                + " elapsed_ns=" + stats(elapsed) + " archive_opens=" + stats(counters[0])
                + " archives_validated=" + stats(counters[1]) + " read_bytes=" + stats(counters[2])
                + " written_bytes=" + stats(counters[3]) + " files_read=" + stats(counters[4])
                + " files_written=" + stats(counters[5]));
        }
    }

    private static String stats(long[] source) {
        for (long value : source) if (value < 0) return "NA";
        long[] sorted = source.clone();
        Arrays.sort(sorted);
        return sorted[sorted.length / 2] + "/" + sorted[0] + "/" + sorted[sorted.length - 1];
    }
    private static String number(long value) { return value < 0 ? "NA" : Long.toString(value); }
    private static long[] values(RestoreMetrics.Counters c) {
        return new long[] { c.archiveOpens, c.archivesValidated, c.readBytes, c.writtenBytes, c.filesRead, c.filesWritten };
    }
    private static String counterText(RestoreMetrics.Counters c) {
        return "archive_opens=" + number(c.archiveOpens) + " archives_validated=" + number(c.archivesValidated)
            + " read_bytes=" + number(c.readBytes) + " written_bytes=" + number(c.writtenBytes)
            + " files_read=" + number(c.filesRead) + " files_written=" + number(c.filesWritten);
    }

    private static void verifyTree(Path root, SnapshotManifest expected) throws Exception {
        Tree actual = readTree(root);
        Map<String, String> wanted = new TreeMap<>();
        for (Map.Entry<String, FileFingerprint> file : expected.getFiles().entrySet())
            wanted.put(file.getKey(), file.getValue().getSize() + ":" + file.getValue().getSha256());
        require(actual.files.equals(wanted), "Final path set/content SHA differs from expected manifest at " + root);
        require(actual.directories.equals(parentDirectories(wanted.keySet())), "Unexpected directory path set at " + root);
    }

    private static Tree readTree(Path root) throws Exception {
        requirePlainNode(root, true);
        Map<String, String> files = new TreeMap<>();
        Set<String> directories = new TreeSet<>();
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attrs) throws IOException {
                requirePlainNode(directory, true);
                if (!directory.equals(root)) directories.add(relative(root, directory));
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                requirePlainNode(file, false);
                files.put(relative(root, file), Files.size(file) + ":" + sha256(file));
                return FileVisitResult.CONTINUE;
            }
        });
        return new Tree(files, directories);
    }

    private static Set<String> parentDirectories(Set<String> files) {
        Set<String> result = new TreeSet<>();
        for (String file : files) {
            int slash = file.lastIndexOf('/');
            while (slash >= 0) { result.add(file.substring(0, slash)); slash = file.lastIndexOf('/', slash - 1); }
        }
        return result;
    }
    private static String relative(Path root, Path file) { return root.relativize(file).toString().replace('\\', '/'); }
    private static String sha256(Path file) throws IOException {
        MessageDigest digest = digest();
        byte[] buffer = new byte[64 * 1024];
        try (InputStream input = Files.newInputStream(file)) {
            int count;
            while ((count = input.read(buffer)) != -1) digest.update(buffer, 0, count);
        }
        return hex(digest.digest());
    }
    private static String treeDigest(SnapshotManifest manifest) {
        MessageDigest digest = digest();
        for (Map.Entry<String, FileFingerprint> file : new TreeMap<>(manifest.getFiles()).entrySet()) {
            String row = file.getKey() + "\u0000" + file.getValue().getSize() + "\u0000" + file.getValue().getSha256() + "\n";
            digest.update(row.getBytes(StandardCharsets.UTF_8));
        }
        return hex(digest.digest());
    }
    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (java.security.NoSuchAlgorithmException failure) { throw new AssertionError(failure); }
    }
    private static String hex(byte[] bytes) {
        StringBuilder text = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) text.append(String.format(Locale.ROOT, "%02x", value & 255));
        return text.toString();
    }
    private static long bytes(SnapshotManifest manifest) {
        long total = 0;
        for (FileFingerprint file : manifest.getFiles().values()) total += file.getSize();
        return total;
    }
    private static void writeRandom(Path target, int size, long seed, long mtime) throws IOException {
        Files.createDirectories(target.getParent());
        Random random = new Random(seed);
        byte[] buffer = new byte[Math.min(size, 64 * 1024)];
        try (OutputStream output = Files.newOutputStream(target)) {
            for (int remaining = size; remaining > 0;) {
                random.nextBytes(buffer);
                int count = Math.min(remaining, buffer.length);
                output.write(buffer, 0, count);
                remaining -= count;
            }
        }
        Files.setLastModifiedTime(target, FileTime.fromMillis(mtime));
    }

    private static Path onlyDirectory(Path root) throws IOException {
        requirePlainNode(root, true);
        Path result = null;
        try (DirectoryStream<Path> children = Files.newDirectoryStream(root)) {
            for (Path child : children) { require(result == null, "Expected exactly one safety directory"); result = child; }
        }
        require(result != null, "Missing original safety directory");
        requirePlainNode(result, true);
        return result;
    }
    private static void requireNoChildren(Path root) throws IOException {
        requirePlainNode(root, true);
        try (DirectoryStream<Path> children = Files.newDirectoryStream(root)) {
            require(!children.iterator().hasNext(), "Unintended leftover child under " + root);
        }
    }
    private static void requirePlainAncestors(Path requested) throws IOException {
        Path absolute = requested.toAbsolutePath().normalize();
        for (Path current = absolute; current != null; current = current.getParent()) requirePlainNode(current, true);
    }
    private static void requirePlainNode(Path node, boolean directory) throws IOException {
        Path absolute = node.toAbsolutePath().normalize();
        BasicFileAttributes attrs = Files.readAttributes(absolute, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        boolean reparse = false;
        try {
            Object flags = Files.getAttribute(absolute, "dos:attributes", LinkOption.NOFOLLOW_LINKS);
            reparse = flags instanceof Number && ((((Number) flags).intValue() & 0x400) != 0);
        } catch (UnsupportedOperationException ignored) { /* Non-Windows providers need no DOS check. */ }
        if (!(directory ? attrs.isDirectory() : attrs.isRegularFile()) || attrs.isSymbolicLink()
                || attrs.isOther() || Files.isSymbolicLink(absolute) || reparse
                || !absolute.equals(absolute.toRealPath())) throw new IOException("Refusing nonplain node: " + absolute);
    }
    private static void requireOwned(Path root, Path owned) throws IOException {
        requirePlainAncestors(root);
        Path target = owned.toAbsolutePath().normalize();
        if (target.equals(root) || !target.startsWith(root) || !root.equals(target.getParent())
                || !target.getFileName().toString().startsWith(OWNED_PREFIX))
            throw new IOException("Refusing cleanup outside precise owned fixture: " + target);
        requirePlainNode(target, true);
    }
    private static void deleteOwned(Path root, Path owned) throws IOException {
        requireOwned(root, owned);
        deletePlainTree(owned);
    }
    private static void deleteRun(Path performanceRoot, Path owned, Fixture fixture,
            Path runRoot, int run) throws IOException {
        requireOwned(performanceRoot, owned);
        Path expectedCase = owned.resolve(fixture.kind.label);
        Path expectedRun = expectedCase.resolve("run-" + run);
        if (run < 0 || run > MEASURED_RUNS || !fixture.root.equals(expectedCase)
                || !runRoot.equals(expectedRun) || runRoot.equals(owned)
                || !runRoot.startsWith(owned) || !runRoot.getParent().equals(expectedCase))
            throw new IOException("Refusing cleanup outside exact generated run: " + runRoot);
        requirePlainAncestors(expectedCase);
        requirePlainNode(expectedRun, true);
        deletePlainTree(expectedRun);
        int residual = Files.exists(expectedRun, LinkOption.NOFOLLOW_LINKS) ? 1 : 0;
        System.out.println("cleanup_run case=" + fixture.kind.label + " run=" + run
            + " exact_owned_run=" + expectedRun + " residual_run_tree_count=" + residual);
        require(residual == 0, "Generated run tree still exists after cleanup");
    }
    private static void deletePlainTree(Path target) throws IOException {
        requirePlainNode(target, true);
        // Validate the complete owned tree before deleting anything; never follow links.
        Files.walkFileTree(target, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attrs) throws IOException {
                requirePlainNode(directory, true); return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                requirePlainNode(file, false); return FileVisitResult.CONTINUE;
            }
        });
        requirePlainAncestors(target);
        Files.walkFileTree(target, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attrs) throws IOException {
                requirePlainNode(directory, true); return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                requirePlainNode(file, false); Files.delete(file); return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path directory, IOException failure) throws IOException {
                if (failure != null) throw failure;
                requirePlainNode(directory, true); Files.delete(directory); return FileVisitResult.CONTINUE;
            }
        });
    }
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static final class Collector implements RestoreMetrics.Observer {
        final List<RestoreMetrics.Report> reports = new ArrayList<>();
        @Override public void finished(RestoreMetrics.Report report) { reports.add(report); }
        RestoreMetrics.Report single(boolean success) {
            require(reports.size() == 1, "Expected exactly one metrics publication");
            require(reports.get(0).succeeded == success, "Metrics success disagrees with restore outcome");
            return reports.get(0);
        }
    }
    private static final class Fixture {
        final Path root, repository;
        final Case kind;
        final String target;
        final SnapshotManifest expected;
        final List<ArchiveFact> archives;
        Fixture(Path root, Case kind, Path repository, String target, SnapshotManifest expected, List<ArchiveFact> archives) {
            this.root = root; this.kind = kind; this.repository = repository; this.target = target;
            this.expected = expected; this.archives = archives;
        }
        long payloadBytes() { long total = 0; for (ArchiveFact archive : archives) total += archive.payloadBytes; return total; }
        long payloadFiles() { long total = 0; for (ArchiveFact archive : archives) total += archive.files; return total; }
    }
    private static final class ArchiveFact {
        final Path path;
        final long size, payloadBytes;
        final int files, deleted;
        ArchiveFact(Path path, long size, long payloadBytes, int files, int deleted) {
            this.path = path; this.size = size; this.payloadBytes = payloadBytes; this.files = files; this.deleted = deleted;
        }
    }
    private static final class Original {
        final Path game, saves, world;
        final byte[] marker;
        final SnapshotManifest expected;
        Original(Path game, Path saves, Path world, byte[] marker, SnapshotManifest expected) {
            this.game = game; this.saves = saves; this.world = world; this.marker = marker; this.expected = expected;
        }
    }
    private static final class Sample {
        final long outerNanos;
        final RestoreMetrics.Report report;
        Sample(long outerNanos, RestoreMetrics.Report report) { this.outerNanos = outerNanos; this.report = report; }
    }
    private static final class Tree {
        final Map<String, String> files;
        final Set<String> directories;
        Tree(Map<String, String> files, Set<String> directories) { this.files = files; this.directories = directories; }
        @Override public boolean equals(Object other) {
            return other instanceof Tree && files.equals(((Tree) other).files) && directories.equals(((Tree) other).directories);
        }
        @Override public int hashCode() { return files.hashCode() * 31 + directories.hashCode(); }
    }
}
