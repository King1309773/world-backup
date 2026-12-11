package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackupCatalog;
import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.BackupVersion;
import com.rlcmj.worldbackup.core.FileFingerprint;
import com.rlcmj.worldbackup.core.SnapshotManifest;

import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Writer;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Generated inputs only. Compile beside the TEST-only mechanical baseline, never into the mod JAR. */
public final class CatalogReadComparison {
    private static final String PREFIX = "catalog-read-fixtures-";
    private static final String WORLD = "生成世界-\uD83C\uDF0D";
    private static final String DISPLAY = "目录测量-\uD83D\uDE80";
    private static final String SHA = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    private static final long TIME = 1700000000000L;
    private static final long LIMIT = 64L * 1024 * 1024;
    private static final long SEED = 0x20261101L;
    private static final int SAMPLES = 3;
    private static final int UNKNOWN_COUNT = 100000;
    private static final long TIMEOUT_SECONDS = 120;
    private static final String[] MODES = {"old", "new"};
    private static final int[] PROBE_MIB = {32, 64, 128, 256, 384};

    private CatalogReadComparison() { }

    private enum Case {
        SMALL(2, 12, "OK"),
        LARGE_KNOWN(8, 8192, "OK"),
        NEAR_LIMIT(2, 12, "OK"),
        LARGE_UNKNOWN(2, 12, "OK"),
        DUPLICATE_UNKNOWN(2, 12, "worldbackup.error.catalog_corrupt"),
        INVALID_ESCAPE(2, 12, "worldbackup.error.catalog_corrupt"),
        EXCESSIVE_DEPTH(2, 12, "worldbackup.error.catalog_corrupt"),
        UNSUPPORTED_VERSION(2, 12, "worldbackup.error.catalog_version");
        final int versions;
        final int files;
        final String expected;
        Case(int versions, int files, String expected) {
            this.versions = versions; this.files = files; this.expected = expected;
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && "--self-check".equals(args[0])) {
            selfCheck(); return;
        }
        if (args.length > 0 && "--child".equals(args[0])) {
            child(args); return;
        }
        require(args.length == 2, "Expected exact build/performance and fresh child-log directory");
        parent(Paths.get(args[0]), Paths.get(args[1]));
    }

    private static void parent(Path requestedRoot, Path requestedLogs) throws Exception {
        Path repository = Paths.get("").toAbsolutePath().normalize();
        requirePlainAncestors(repository);
        Path performance = repository.resolve("build/performance");
        require(requestedRoot.isAbsolute() && requestedRoot.equals(performance), "Arbitrary performance root refused");
        requirePlainAncestors(performance);
        Path logs = requestedLogs.toAbsolutePath().normalize();
        require(logs.equals(requestedLogs) && performance.equals(logs.getParent())
            && logs.getFileName().toString().matches("catalog-read-children-[0-9a-f]{32}"), "Unowned child log root");
        requirePlainAncestors(logs);
        require(Files.isRegularFile(repository.resolve("tools/performance/CatalogReadComparison.java")), "Wrong repository");
        selfCheck();
        System.out.println("method=one warmup and three measured samples PER mode/case; each parse is an independent JVM; order alternates old/new then new/old across warmup/samples");
        System.out.println("timing=load(Path) only including UTF-8 decoding, bounds, cold JIT and class initialization; JVM startup, generation, correctness hashing/copies, printing, cleanup excluded");
        System.out.println("warmup_limit=previous child cannot warm later child JIT; warmup/generation warm OS cache; no cache flush; disk cache uncontrolled");
        System.out.println("heap=sum of HEAP MemoryPoolMXBean peak used bytes reset before load; conservative NON-SIMULTANEOUS upper bound, not instantaneous/live/physical working set; captured before postload defensive manifest copies");
        System.out.println("limits=synthetic parsing only; unknown-field and artificial-padding gains do not predict all typed catalogs; no Minecraft/FPS/UI/restore claims");
        System.out.println("runtime_java=" + System.getProperty("java.version") + " vm=" + System.getProperty("java.vm.name")
            + " parent_max_heap=" + Runtime.getRuntime().maxMemory() + " collector=UseParallelGC normal_Xmx_MiB=512 child_timeout_seconds=" + TIMEOUT_SECONDS);
        System.out.println("seed=" + SEED + " deterministic_formula_no_random=true utf16_limit=" + LIMIT);
        printClassHash(CatalogStore.class);
        printClassHash(StrictCatalogReader.class);
        printClassHash(LegacyCatalogStore.class);
        printClassHash(CatalogReadComparison.class);
        Path owned = Files.createTempDirectory(performance, PREFIX);
        requireOwned(performance, owned);
        System.out.println("owned_fixture_root=" + owned);
        List<Child> children = new ArrayList<>();
        boolean complete = false;
        int normalRows = 0;
        int probes = 0;
        int probeOom = 0;
        int probeOk = 0;
        try {
            Map<Case, Fixture> fixtures = new LinkedHashMap<>();
            for (Case kind : Case.values()) {
                Fixture fixture = generate(owned, kind);
                fixtures.put(kind, fixture);
                System.out.println("FIXTURE case=" + kind + " chars=" + fixture.chars + " UTF8bytes=" + fixture.bytes
                    + " versions=" + kind.versions + " files_per_version=" + kind.files
                    + " known_file_entries=" + (kind.versions * kind.files) + " expected=" + fixture.expected
                    + " input_SHA256=" + hashFile(fixture.index));
                printShape(kind);
                for (int sample = 0; sample <= SAMPLES; sample++) {
                    String[] order = sample % 2 == 0 ? MODES : new String[] {"new", "old"};
                    for (String mode : order) {
                        Row row = runChild(fixture, mode, 512, sample == 0 ? "WARMUP" : "MEASURED", sample, logs, children);
                        assertOutcome(row, fixture, false);
                        fixture.rows.get(mode).add(row);
                        normalRows++;
                    }
                }
                for (String mode : MODES) printSummary(fixture, mode);
            }
            for (Case kind : new Case[] {Case.NEAR_LIMIT, Case.LARGE_KNOWN, Case.LARGE_UNKNOWN}) {
                Fixture fixture = fixtures.get(kind);
                for (int heap : PROBE_MIB) {
                    for (String mode : heap % 128 == 0 ? new String[] {"new", "old"} : MODES) {
                        Row row = runChild(fixture, mode, heap, "HEAP_PROBE", 0, logs, children);
                        assertOutcome(row, fixture, true);
                        if (row.outcome.startsWith("RESOURCE_OOM")) probeOom++; else probeOk++;
                        probes++;
                    }
                }
            }
            require(probeOom > 0 && probeOk > 0, "Controlled probes produced no useful success/failure evidence");
            require(normalRows == Case.values().length * 2 * 4 && probes == 30, "Incomplete sample matrix");
            complete = true;
        } finally {
            // runChild proves termination before reading logs; this also covers interrupted waits/start failures.
            for (Child child : children) ensureExited(child);
            boolean[] exited = new boolean[children.size()];
            for (int i = 0; i < exited.length; i++) exited[i] = children.get(i).exitProved;
            try {
                if (!complete) {
                    System.err.println("PRESERVED incomplete_sample_matrix fixture_path=" + owned);
                    for (Child child : children) System.err.println("child_state log=" + child.log + " exit_proved=" + child.exitProved + " alive=" + child.process.isAlive());
                } else {
                    cleanupIfExited(exited, () -> deleteOwned(performance, owned));
                require(!Files.exists(owned, LinkOption.NOFOLLOW_LINKS), "Fixture cleanup left residual");
                System.out.println("cleanup_exact_owned_root=" + owned + " all_children_exit_proved=true residual_owned_fixture_count=0");
                }
            } catch (Throwable failure) {
                System.err.println("PRESERVED fixture_path=" + owned + " complete=" + complete);
                for (Child child : children) System.err.println("child_state log=" + child.log + " exit_proved=" + child.exitProved + " alive=" + child.process.isAlive());
                throw failure;
            }
        }
        require(complete, "Samples did not complete");
        System.out.println("CATALOG_COMPARISON_SUCCESS cases=" + Case.values().length + " warmup_rows=16 measured_rows=48 normal_rows="
            + normalRows + " probe_rows=" + probes + " probe_resource_oom=" + probeOom + " probe_success=" + probeOk
            + " correctness_checked_every_row=true children=" + children.size() + " cleanup_residual=0");
    }

    private static void printShape(Case kind) {
        String shape;
        switch (kind) {
            case LARGE_KNOWN: shape = "real typed model: eight ordered versions each repeating 8192 ordered manifest paths; full plus incremental metadata"; break;
            case NEAR_LIMIT: shape = "ARTIFICIAL exact 67108864 UTF16 chars: small known model plus trailing ASCII whitespace; Unicode prefix makes UTF8 bytes greater than character bound"; break;
            case LARGE_UNKNOWN: shape = "unknown array of 100000 small objects AND unknown object of 100000 keyed objects; Unicode, exponent numbers, boolean, null, nested arrays"; break;
            case DUPLICATE_UNKNOWN: shape = "unknown object duplicate decoded keys literal a and unicode escape u0061"; break;
            case INVALID_ESCAPE: shape = "unknown string invalid backslash q escape"; break;
            case EXCESSIVE_DEPTH: shape = "unknown value with 130 nested arrays exceeds depth128"; break;
            case UNSUPPORTED_VERSION: shape = "formatVersion 2147483648 must preserve java.lang.String argument"; break;
            default: shape = "small plausible two-version known catalog; multibyte world/file names including emoji, null parent/base and ordered changed/deleted paths";
        }
        System.out.println("SHAPE case=" + kind + " description=" + shape);
    }

    private static Fixture generate(Path owned, Case kind) throws Exception {
        Path directory = Files.createDirectory(owned.resolve(kind.name()));
        Path index = directory.resolve("index.json");
        long chars;
        try (CountingWriter out = new CountingWriter(Files.newBufferedWriter(index, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW))) {
            out.write("{\"formatVersion\":" + (kind == Case.UNSUPPORTED_VERSION ? "2147483648" : "1")
                + ",\"worldId\":\"" + WORLD + "\",\"displayName\":\"" + DISPLAY + "\",\"versions\":[");
            for (int version = 0; version < kind.versions; version++) {
                if (version > 0) out.write(",");
                out.write("{\"id\":\"v" + version + "\",\"createdAt\":" + (TIME + version)
                    + ",\"trigger\":\"MANUAL\",\"mode\":\"" + (version == 0 ? "FULL" : "INCREMENTAL")
                    + "\",\"archiveName\":\"v" + version + ".zip\",\"parentId\":" + (version == 0 ? "null" : "\"v" + (version - 1) + "\"")
                    + ",\"baseId\":" + (version == 0 ? "null" : "\"v0\"") + ",\"visible\":" + (version % 2 == 0)
                    + ",\"originalBytes\":" + originalBytes(kind.files) + ",\"archiveBytes\":" + (1000 + version)
                    + ",\"durationMillis\":" + (10 + version) + ",\"changedPaths\":[\"" + path(0) + "\",\"" + path(1)
                    + "\"],\"deletedPaths\":[\"data/已删除-\uD83D\uDE80.dat\"],\"manifest\":{\"files\":{");
                for (int file = 0; file < kind.files; file++) {
                    if (file > 0) out.write(",");
                    out.write("\"" + path(file) + "\":{\"size\":" + size(file) + ",\"modifiedTimeMillis\":"
                        + (TIME + file) + ",\"sha256\":\"" + SHA + "\"}");
                }
                out.write("}}}");
            }
            out.write("]");
            if (kind == Case.LARGE_UNKNOWN) {
                out.write(",\"unknownArray\":[");
                for (int i = 0; i < UNKNOWN_COUNT; i++) {
                    if (i != 0) out.write(",");
                    out.write("{\"text\":\"汉字-\uD83D\uDE80\",\"number\":-1.25e+10,\"flag\":true,\"nothing\":null,\"array\":[false,2e-3]}");
                }
                out.write("],\"unknownObject\":{");
                for (int i = 0; i < UNKNOWN_COUNT; i++) {
                    if (i != 0) out.write(",");
                    out.write("\"key" + i + "\":{\"value\":\"目录\",\"exponent\":3E2,\"nil\":null}");
                }
                out.write("}");
            } else if (kind == Case.DUPLICATE_UNKNOWN) {
                out.write(",\"unknown\":{\"a\":1,\"\\u0061\":2}");
            } else if (kind == Case.INVALID_ESCAPE) {
                out.write(",\"unknown\":\"bad\\q\"");
            } else if (kind == Case.EXCESSIVE_DEPTH) {
                out.write(",\"unknown\":");
                for (int i = 0; i < 130; i++) out.write("[");
                out.write("null");
                for (int i = 0; i < 130; i++) out.write("]");
            }
            out.write("}");
            if (kind == Case.NEAR_LIMIT) {
                char[] padding = new char[8192]; Arrays.fill(padding, ' ');
                while (out.chars < LIMIT) out.write(padding, 0, (int) Math.min(padding.length, LIMIT - out.chars));
            }
            chars = out.chars;
        }
        long bytes = Files.size(index);
        require(kind != Case.NEAR_LIMIT || (chars == LIMIT && bytes > LIMIT), "UTF16/UTF8 exact-limit fixture is wrong");
        String expected = kind.expected.equals("OK") ? expectedModel(kind).signature()
            : errorSignature(kind.expected, kind == Case.UNSUPPORTED_VERSION ? new Object[] {"2147483648"} : new Object[0]);
        return new Fixture(kind, index, chars, bytes, expected);
    }

    private static String path(int file) {
        return file == 0 ? "level.dat" : String.format(Locale.ROOT, "region/区块-\uD83C\uDF0D-%05d.mca", file);
    }
    private static long size(int file) { return 4096L + file; }
    private static long originalBytes(int files) { return files * 4096L + files * (files - 1L) / 2; }

    private static Model expectedModel(Case kind) throws Exception {
        Canonical out = new Canonical();
        out.number(1); out.string(WORLD); out.string(DISPLAY); out.number(kind.versions);
        for (int version = 0; version < kind.versions; version++) {
            out.string("v" + version); out.number(TIME + version); out.string("MANUAL");
            out.string(version == 0 ? "FULL" : "INCREMENTAL"); out.string("v" + version + ".zip");
            out.string(version == 0 ? null : "v" + (version - 1)); out.string(version == 0 ? null : "v0");
            out.bool(version % 2 == 0); out.number(originalBytes(kind.files)); out.number(1000 + version); out.number(10 + version);
            out.number(2); out.string(path(0)); out.string(path(1));
            out.number(1); out.string("data/已删除-\uD83D\uDE80.dat");
            out.number(kind.files);
            for (int file = 0; file < kind.files; file++) {
                out.string(path(file)); out.number(size(file)); out.number(TIME + file); out.string(SHA);
            }
        }
        return new Model(out.finish(), kind.versions, kind.versions * kind.files);
    }

    private static Model fingerprint(BackupCatalog catalog) throws Exception {
        Canonical out = new Canonical();
        out.number(catalog.getFormatVersion()); out.string(catalog.getWorldId()); out.string(catalog.getDisplayName());
        List<BackupVersion> versions = catalog.getVersions();
        out.number(versions.size());
        int fileCount = 0;
        for (BackupVersion version : versions) {
            out.string(version.getId()); out.number(version.getCreatedAt()); out.string(version.getTrigger().name());
            out.string(version.getMode().name()); out.string(version.getArchiveName()); out.string(version.getParentId());
            out.string(version.getBaseId()); out.bool(version.isVisible()); out.number(version.getOriginalBytes());
            out.number(version.getArchiveBytes()); out.number(version.getDurationMillis());
            out.strings(version.getChangedPaths()); out.strings(version.getDeletedPaths());
            // Public defensive copy is intentionally respected and occurs AFTER all parse metric capture.
            SnapshotManifest manifest = version.getManifest();
            Map<String, FileFingerprint> files = manifest.getFiles();
            out.number(files.size()); fileCount += files.size();
            for (Map.Entry<String, FileFingerprint> entry : files.entrySet()) {
                FileFingerprint fact = entry.getValue();
                out.string(entry.getKey()); out.number(fact.getSize()); out.number(fact.getModifiedTimeMillis()); out.string(fact.getSha256());
            }
        }
        return new Model(out.finish(), versions.size(), fileCount);
    }

    private static Row runChild(Fixture fixture, String mode, int heap, String phase, int sample, Path logs, List<Child> children) throws Exception {
        Path log = logs.resolve(String.format(Locale.ROOT, "%03d-%s-%s-%s-%d-%dm.log", children.size(), fixture.kind, mode, phase, sample, heap));
        Files.createFile(log);
        requirePlainNode(log, false);
        List<String> command = new ArrayList<>();
        command.add(Paths.get(System.getProperty("java.home"), "bin", "java.exe").toString());
        command.add("-Xmx" + heap + "m"); command.add("-XX:+UseParallelGC");
        String logConfiguration = System.getProperty("log4j.configurationFile");
        if (logConfiguration != null) command.add("-Dlog4j.configurationFile=" + logConfiguration);
        command.add("-cp"); command.add(System.getProperty("java.class.path"));
        command.add(CatalogReadComparison.class.getName()); command.add("--child");
        command.add(fixture.index.toString()); command.add(fixture.kind.name()); command.add(mode);
        command.add(Long.toString(fixture.chars)); command.add(Long.toString(fixture.bytes));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        Child child = new Child(process, log); children.add(child);
        boolean timedOut = false;
        try {
            if (process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) child.exitProved = true;
            else timedOut = true;
        } finally {
            ensureExited(child);
        }
        require(child.exitProved, "Owned child exit could not be proved; retained log=" + log);
        require(!timedOut, "Owned child timed out and exited after termination; log=" + log);
        require(process.exitValue() == 0, "Child failed exit=" + process.exitValue() + " log=" + log);
        require(Files.size(log) < 1024 * 1024, "Unexpected child log size");
        Row row = null;
        for (String line : Files.readAllLines(log, StandardCharsets.UTF_8)) {
            if (line.startsWith("ROW\t")) { require(row == null, "Multiple child result rows"); row = Row.parse(line); }
        }
        require(row != null, "No child result row, arbitrary failure is NOT an expected heap result: " + log);
        require(mode.equals(row.fields.get("mode")) && fixture.kind.name().equals(row.fields.get("case")), "Wrong child identity");
        require(Long.parseLong(row.fields.get("chars")) == fixture.chars && Long.parseLong(row.fields.get("UTF8bytes")) == fixture.bytes, "Child input size mismatch");
        row.fields.put("phase", phase); row.fields.put("sample", Integer.toString(sample)); row.fields.put("XmxMiB", Integer.toString(heap));
        System.out.println(row.line() + "\tchild_log=" + log);
        return row;
    }

    private static void ensureExited(Child child) {
        if (child.exitProved) return;
        boolean interrupted = Thread.interrupted();
        try {
            child.process.destroyForcibly(); // Only the exact Process created and tracked by this invocation.
            try { child.exitProved = child.process.waitFor(10, TimeUnit.SECONDS); }
            catch (InterruptedException failure) { interrupted = true; }
        } finally { if (interrupted) Thread.currentThread().interrupt(); }
    }

    private static void assertOutcome(Row row, Fixture fixture, boolean allowResourceOom) {
        if (allowResourceOom && row.outcome.startsWith("RESOURCE_OOM")) {
            require("parse".equals(row.fields.get("oomStage")) || "postload_hash".equals(row.fields.get("oomStage")), "Unclassified heap failure");
            require("true".equals(row.fields.get("oomCause")), "Heap failure without actual OutOfMemoryError evidence");
            return;
        }
        require(fixture.expected.equals(row.outcome), "Correctness mismatch case=" + fixture.kind + " expected=" + fixture.expected + " actual=" + row.outcome);
    }

    private static void child(String[] args) throws Exception {
        require(args.length == 6, "Child requires exact index path, known case/mode and sizes");
        Path index = Paths.get(args[1]);
        Case kind = Case.valueOf(args[2]);
        String mode = args[3];
        require(Arrays.asList(MODES).contains(mode), "Unknown parser mode");
        Path performance = Paths.get("").toAbsolutePath().normalize().resolve("build/performance");
        Path owned = index.getParent().getParent();
        requireOwned(performance, owned);
        require(index.isAbsolute() && index.equals(owned.resolve(kind.name()).resolve("index.json")), "Noncanonical/unowned child index");
        requirePlainAncestors(index.getParent()); requirePlainNode(index, false);
        long chars = Long.parseLong(args[4]); long bytes = Long.parseLong(args[5]);
        require(Files.size(index) == bytes, "Input byte size changed");
        List<MemoryPoolMXBean> pools = new ArrayList<>();
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) if (pool.getType() == MemoryType.HEAP) pools.add(pool);
        List<GarbageCollectorMXBean> collectors = ManagementFactory.getGarbageCollectorMXBeans();
        // Reserve is released only when a real OOM must be reported. It is fixed and identical for both modes.
        byte[] emergency = new byte[256 * 1024];
        long gcCountBefore = gcValue(collectors, false), gcTimeBefore = gcValue(collectors, true);
        for (MemoryPoolMXBean pool : pools) pool.resetPeakUsage();
        BackupCatalog result = null;
        BackupException parseFailure = null;
        boolean oom = false;
        String oomStage = "none";
        long started = System.nanoTime();
        try {
            result = "old".equals(mode) ? new LegacyCatalogStore().load(index.getParent()) : new CatalogStore().load(index.getParent());
        } catch (BackupException failure) {
            parseFailure = failure; oom = causedByOom(failure);
        } catch (OutOfMemoryError failure) { oom = true; }
        long elapsed = System.nanoTime() - started;
        if (oom) { emergency = null; oomStage = "parse"; }
        // Capture all parse metrics NOW, before model fingerprinting (which copies manifests).
        long gcCount = delta(gcCountBefore, gcValue(collectors, false));
        long gcTime = delta(gcTimeBefore, gcValue(collectors, true));
        long peak = 0;
        StringBuilder poolText = new StringBuilder();
        for (MemoryPoolMXBean pool : pools) {
            long value = pool.getPeakUsage().getUsed(); peak += value;
            if (poolText.length() > 0) poolText.append(',');
            poolText.append(pool.getName().replace(' ', '_')).append(':').append(value);
        }
        if (oom) System.gc(); // Reporting recovery only, after capturing all parse metrics.
        String outcome;
        int versions = -1, files = -1;
        if (oom) outcome = "RESOURCE_OOM";
        else if (parseFailure != null) outcome = errorSignature(parseFailure.getTranslationKey(), parseFailure.getArguments());
        else {
            try {
                Model model = fingerprint(result);
                versions = model.versions; files = model.files; outcome = model.signature();
            } catch (OutOfMemoryError failure) {
                emergency = null; oom = true; oomStage = "postload_hash"; outcome = "RESOURCE_OOM";
            }
        }
        // Keep the reserve live throughout successful parsing and hashing, independent of optimization.
        int reserveBytes = emergency == null ? 0 : emergency.length;
        System.out.println("ROW\tmode=" + mode + "\tcase=" + kind + "\tchars=" + chars + "\tUTF8bytes=" + bytes
            + "\tknownVersions=" + versions + "\tknownFiles=" + files + "\toutcome=" + outcome
            + "\telapsedNs=" + elapsed + "\tGCcount=" + gcCount + "\tGCms=" + gcTime
            + "\theapPoolPeakUpperBound=" + peak + "\theapPools=" + poolText + "\tmaxHeap=" + Runtime.getRuntime().maxMemory()
            + "\tjava=" + System.getProperty("java.version") + "\toomCause=" + oom + "\toomStage=" + oomStage
            + "\tparseError=" + (parseFailure == null ? "none" : errorSignature(parseFailure.getTranslationKey(), parseFailure.getArguments()))
            + "\temergencyReserveBytes=" + reserveBytes);
    }

    private static boolean causedByOom(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) if (current instanceof OutOfMemoryError) return true;
        return false;
    }
    private static long gcValue(List<GarbageCollectorMXBean> collectors, boolean time) {
        long sum = 0;
        for (GarbageCollectorMXBean collector : collectors) {
            long value = time ? collector.getCollectionTime() : collector.getCollectionCount();
            if (value < 0) return -1;
            sum += value;
        }
        return sum;
    }
    private static long delta(long before, long after) { return before < 0 || after < 0 ? -1 : after - before; }

    private static String errorSignature(String key, Object[] arguments) {
        StringBuilder out = new StringBuilder("ERROR~").append(key).append('~').append(arguments.length);
        for (Object argument : arguments) {
            out.append('~').append(argument == null ? "null" : argument.getClass().getName()).append(':');
            if (argument != null) out.append(Base64.getEncoder().encodeToString(argument.toString().getBytes(StandardCharsets.UTF_8)));
        }
        return out.toString();
    }

    private static void printSummary(Fixture fixture, String mode) {
        List<Row> measured = fixture.rows.get(mode).subList(1, 4);
        StringBuilder text = new StringBuilder("SUMMARY case=").append(fixture.kind).append(" mode=").append(mode).append(" measured_samples=3");
        for (String metric : new String[] {"elapsedNs", "heapPoolPeakUpperBound", "GCcount", "GCms"}) {
            long[] values = new long[measured.size()];
            for (int i = 0; i < values.length; i++) values[i] = Long.parseLong(measured.get(i).fields.get(metric));
            Arrays.sort(values);
            text.append(' ').append(metric).append("_min/median/max=").append(values[0]).append('/').append(values[1]).append('/').append(values[2]);
        }
        System.out.println(text);
    }

    private interface Cleanup { void run() throws Exception; }
    private static void cleanupIfExited(boolean[] exited, Cleanup cleanup) throws Exception {
        for (boolean proof : exited) if (!proof) throw new IllegalStateException("Unproved child exit; no cleanup invoked");
        cleanup.run();
    }
    private static void selfCheck() throws Exception {
        final int[] cleanups = {0};
        boolean rejected = false;
        try { cleanupIfExited(new boolean[] {true, false}, () -> cleanups[0]++); }
        catch (IllegalStateException expected) { rejected = true; }
        require(rejected && cleanups[0] == 0, "Cleanup ran with an unproved child exit");
        cleanupIfExited(new boolean[] {true, true}, () -> cleanups[0]++);
        require(cleanups[0] == 1, "Cleanup did not run after all exits were proved");
        Canonical left = new Canonical(); left.string(null); left.string("a");
        Canonical right = new Canonical(); right.string(""); right.string("a");
        require(!left.finish().equals(right.finish()), "Canonical hash lost null values");
        left = new Canonical(); left.strings(Arrays.asList("a", "b"));
        right = new Canonical(); right.strings(Arrays.asList("b", "a"));
        require(!left.finish().equals(right.finish()), "Canonical hash lost ordering");
        Fixture fixture = new Fixture(Case.SMALL, null, 1, 1, "expected");
        Row mismatch = Row.parse("ROW\toutcome=wrong");
        boolean mismatchRejected = false;
        try { assertOutcome(mismatch, fixture, false); } catch (AssertionError expected) { mismatchRejected = true; }
        require(mismatchRejected, "Correctness mismatch accepted");
        Row fakeOom = Row.parse("ROW\toutcome=RESOURCE_OOM\toomCause=false\toomStage=parse");
        boolean fakeRejected = false;
        try { assertOutcome(fakeOom, fixture, true); } catch (AssertionError expected) { fakeRejected = true; }
        require(fakeRejected, "Arbitrary child failure accepted as heap proof");
        require(!errorSignature("version", new Object[] {1}).equals(errorSignature("version", new Object[] {"1"})), "Error argument types lost");
        System.out.println("SELF_CHECK ownership_failed_termination_gate=PASS success_gate=PASS canonical_null_and_order=PASS mismatch_rejection=PASS false_OOM_rejection=PASS typed_error_args=PASS");
    }

    private static void requirePlainAncestors(Path path) throws IOException {
        for (Path current = path.toAbsolutePath().normalize(); current != null; current = current.getParent()) requirePlainNode(current, true);
    }
    private static void requirePlainNode(Path path, boolean directory) throws IOException {
        Path absolute = path.toAbsolutePath().normalize();
        BasicFileAttributes attrs = Files.readAttributes(absolute, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        boolean reparse = false;
        try {
            Object flags = Files.getAttribute(absolute, "dos:attributes", LinkOption.NOFOLLOW_LINKS);
            reparse = flags instanceof Number && ((((Number) flags).intValue() & 0x400) != 0);
        } catch (UnsupportedOperationException ignored) { /* Non-Windows providers have no DOS reparse flag. */ }
        if (!(directory ? attrs.isDirectory() : attrs.isRegularFile()) || attrs.isSymbolicLink() || attrs.isOther()
            || Files.isSymbolicLink(absolute) || reparse || !absolute.equals(absolute.toRealPath())) throw new IOException("Nonplain node refused: " + absolute);
    }
    private static void requireOwned(Path performance, Path owned) throws IOException {
        requirePlainAncestors(performance);
        require(owned.isAbsolute() && owned.equals(owned.normalize()) && performance.equals(owned.getParent())
            && owned.getFileName().toString().startsWith(PREFIX), "Exact owned fixture containment failed: " + owned);
        requirePlainNode(owned, true);
    }
    private static void deleteOwned(Path performance, Path owned) throws IOException {
        requireOwned(performance, owned);
        // Complete validation before deleting the first node, then revalidate during the deletion walk.
        Files.walkFileTree(owned, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult preVisitDirectory(Path path, BasicFileAttributes attrs) throws IOException {
                requirePlainNode(path, true); return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path path, BasicFileAttributes attrs) throws IOException {
                requirePlainNode(path, false); return FileVisitResult.CONTINUE;
            }
        });
        requireOwned(performance, owned);
        Files.walkFileTree(owned, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult preVisitDirectory(Path path, BasicFileAttributes attrs) throws IOException {
                requirePlainNode(path, true); return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path path, BasicFileAttributes attrs) throws IOException {
                requirePlainNode(path, false); Files.delete(path); return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path path, IOException failure) throws IOException {
                if (failure != null) throw failure;
                requirePlainNode(path, true); Files.delete(path); return FileVisitResult.CONTINUE;
            }
        });
    }

    private static void printClassHash(Class<?> type) throws Exception {
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        try (InputStream input = type.getResourceAsStream("/" + type.getName().replace('.', '/') + ".class")) {
            require(input != null, "Missing class bytes"); byte[] buffer = new byte[8192]; int count;
            while ((count = input.read(buffer)) != -1) hash.update(buffer, 0, count);
        }
        System.out.println("class_SHA256=" + type.getName() + ":" + hex(hash.digest()));
    }
    private static String hashFile(Path path) throws Exception {
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        try (InputStream input = Files.newInputStream(path)) {
            byte[] buffer = new byte[65536]; int count;
            while ((count = input.read(buffer)) != -1) hash.update(buffer, 0, count);
        }
        return hex(hash.digest());
    }
    private static String hex(byte[] bytes) {
        StringBuilder text = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) text.append(String.format(Locale.ROOT, "%02x", value & 255));
        return text.toString();
    }
    private static void require(boolean condition, String message) { if (!condition) throw new AssertionError(message); }

    private static final class CountingWriter extends Writer {
        final Writer delegate; long chars;
        CountingWriter(Writer delegate) { this.delegate = delegate; }
        @Override public void write(char[] buffer, int offset, int count) throws IOException { delegate.write(buffer, offset, count); chars += count; }
        @Override public void flush() throws IOException { delegate.flush(); }
        @Override public void close() throws IOException { delegate.close(); }
    }
    private static final class Canonical {
        final MessageDigest hash = MessageDigest.getInstance("SHA-256");
        final DataOutputStream output = new DataOutputStream(new DigestOutputStream(new OutputStream() {
            @Override public void write(int value) { }
            @Override public void write(byte[] bytes, int offset, int length) { }
        }, hash));
        Canonical() throws Exception { }
        void number(long value) throws IOException { output.writeLong(value); }
        void bool(boolean value) throws IOException { output.writeBoolean(value); }
        void string(String value) throws IOException {
            if (value == null) { output.writeInt(-1); return; }
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8); output.writeInt(bytes.length); output.write(bytes);
        }
        void strings(List<String> values) throws IOException { number(values.size()); for (String value : values) string(value); }
        String finish() throws IOException { output.flush(); return hex(hash.digest()); }
    }
    private static final class Model {
        final String digest; final int versions; final int files;
        Model(String digest, int versions, int files) { this.digest = digest; this.versions = versions; this.files = files; }
        String signature() { return "OK~" + digest + "~versions:" + versions + "~files:" + files; }
    }
    private static final class Fixture {
        final Case kind; final Path index; final long chars; final long bytes; final String expected;
        final Map<String, List<Row>> rows = new LinkedHashMap<>();
        Fixture(Case kind, Path index, long chars, long bytes, String expected) {
            this.kind = kind; this.index = index; this.chars = chars; this.bytes = bytes; this.expected = expected;
            for (String mode : MODES) rows.put(mode, new ArrayList<>());
        }
    }
    private static final class Child {
        final Process process; final Path log; boolean exitProved;
        Child(Process process, Path log) { this.process = process; this.log = log; }
    }
    private static final class Row {
        final Map<String, String> fields = new LinkedHashMap<>(); String outcome;
        static Row parse(String line) {
            require(line.startsWith("ROW\t"), "Bad row prefix"); Row row = new Row();
            for (String value : line.substring(4).split("\t")) {
                int equal = value.indexOf('='); require(equal > 0, "Bad row field");
                require(row.fields.put(value.substring(0, equal), value.substring(equal + 1)) == null, "Duplicate row field");
            }
            row.outcome = row.fields.get("outcome"); require(row.outcome != null, "Missing child outcome"); return row;
        }
        String line() {
            StringBuilder out = new StringBuilder("ROW");
            for (Map.Entry<String, String> field : fields.entrySet()) out.append('\t').append(field.getKey()).append('=').append(field.getValue());
            return out.toString();
        }
    }
}
