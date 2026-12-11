package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupMode;
import com.rlcmj.worldbackup.core.BackupResult;
import com.rlcmj.worldbackup.core.BackupTrigger;
import com.rlcmj.worldbackup.core.CompressionProfile;
import com.rlcmj.worldbackup.progress.ProgressSink;
import com.rlcmj.worldbackup.progress.ProgressStage;
import com.rlcmj.worldbackup.progress.ProgressStep;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

/** Measures the storage path used at exit, after the world snapshot is staged. */
public final class ExitBackupComparison {
    private static final String WORLD = "ExitBenchmark";
    private static final int MIB = 1024 * 1024;

    private ExitBackupComparison() { }

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("Expected build/performance path");
        Path root = Paths.get("").toAbsolutePath().normalize().resolve("build").resolve("performance");
        if (!root.equals(Paths.get(args[0]).toAbsolutePath().normalize())
                || !root.equals(root.toRealPath())) {
            throw new IllegalArgumentException("Expected canonical project build/performance path");
        }
        Path owned = Files.createTempDirectory(root, "exit-backup-");
        try {
            for (boolean mixed : new boolean[] { false, true }) {
                for (int round = 0; round < 5; round++) {
                    CompressionProfile[] order = round % 2 == 0
                        ? new CompressionProfile[] { CompressionProfile.BALANCED, CompressionProfile.FAST }
                        : new CompressionProfile[] { CompressionProfile.FAST, CompressionProfile.BALANCED };
                    for (CompressionProfile profile : order) {
                        Path trial = Files.createTempDirectory(owned, "trial-");
                        try {
                            measure(trial, mixed, round, profile);
                        } finally {
                            deleteOwned(owned, trial);
                        }
                    }
                }
            }
        } finally {
            deleteOwned(root, owned);
        }
        if (Files.exists(owned, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Owned fixtures remain");
        System.out.println("EXIT_BACKUP_COMPARISON_SUCCESS measured=16 warmups=4 residual=0");
    }

    private static void measure(Path trial, boolean mixed, int round, CompressionProfile profile)
            throws Exception {
        Path world = Files.createDirectory(trial.resolve("world"));
        Path repo = Files.createDirectory(trial.resolve("backups"));
        write(world.resolve("level.dat"), 2, false, 8492L);
        new BackupRepository().createBackup(world, repo, WORLD, WORLD, BackupMode.INCREMENTAL,
            BackupTrigger.MANUAL, 10, 5, System.currentTimeMillis(), new BackupCancellation());
        write(world.resolve("region-data.bin"), 64, mixed, 3694L);

        Timing timing = new Timing();
        CatalogStore store = new CatalogStore((target, writer, guard) -> {
            long started = System.nanoTime();
            AtomicFiles.write(target, writer, guard);
            timing.indexNanos += System.nanoTime() - started;
        });
        BackupRepository repository = new BackupRepository(new ArchiveStore(), store,
            new SnapshotScanner(), new RetentionPlanner(), path -> Files.getFileStore(path).getUsableSpace(),
            System::currentTimeMillis, () -> "93fd9bc1");
        long started = System.nanoTime();
        BackupResult backup = repository.createBackup(world, repo, WORLD, WORLD, BackupMode.INCREMENTAL,
            BackupTrigger.EXIT, 10, 5, System.currentTimeMillis(), new BackupCancellation(), profile, timing);
        long total = System.nanoTime() - started;
        if (!backup.isSuccess() || timing.indexNanos <= 0L) throw new AssertionError("Exit backup incomplete");
        new BackupRestorer().validateAvailability(repo, WORLD, backup.getVersionId());

        long hash = timing.get(ProgressStage.HASH_FILES);
        long write = timing.get(ProgressStage.ARCHIVE_WRITE);
        long verify = timing.get(ProgressStage.ARCHIVE_VERIFY);
        long other = total - hash - write - verify - timing.indexNanos;
        if (other < 0) throw new AssertionError("Measured phases overlapped");
        System.out.printf(Locale.ROOT,
            "exit_backup case=%s round=%d warmup=%s profile=%s archive_bytes=%d total_ms=%.3f "
                + "scan_hash_ms=%.3f zip_write_ms=%.3f zip_verify_ms=%.3f index_commit_ms=%.3f other_ms=%.3f%n",
            mixed ? "mixed" : "random", round, round == 0, profile, backup.getArchiveBytes(),
            ms(total), ms(hash), ms(write), ms(verify), ms(timing.indexNanos), ms(other));
        System.out.flush();
    }

    private static void write(Path target, int mib, boolean mixed, long seed) throws IOException {
        byte[] block = new byte[MIB];
        Random random = new Random(seed);
        try (OutputStream output = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE)) {
            for (int index = 0; index < mib; index++) {
                random.nextBytes(block);
                if (mixed && index % 4 != 0) {
                    for (int offset = 4096; offset < block.length; offset += 4096) {
                        System.arraycopy(block, 0, block, offset, 4096);
                    }
                }
                output.write(block);
            }
        }
    }

    private static void deleteOwned(Path parent, Path child) throws IOException {
        if (!parent.equals(child.getParent()) || !child.equals(child.toRealPath())) {
            throw new IOException("Unexpected fixture location: " + child);
        }
        Files.walkFileTree(child, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
                    throws IOException {
                if (!attrs.isRegularFile() || attrs.isOther()) throw new IOException("Unexpected fixture file");
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attrs)
                    throws IOException {
                if (!directory.equals(directory.toRealPath()) || attrs.isOther()) {
                    throw new IOException("Unexpected fixture directory");
                }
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

    private static double ms(long nanos) { return nanos / 1_000_000.0; }

    private static final class Timing implements ProgressSink {
        private final Map<ProgressStage, Long> values = new EnumMap<>(ProgressStage.class);
        long indexNanos;

        @Override public ProgressStep begin(ProgressStage stage,
                com.rlcmj.worldbackup.progress.ProgressUnit unit, long total) {
            if (stage != ProgressStage.HASH_FILES && stage != ProgressStage.ARCHIVE_WRITE
                    && stage != ProgressStage.ARCHIVE_VERIFY) return ProgressStep.NONE;
            long now = System.nanoTime();
            return new ProgressStep() {
                @Override public void advance(long amount) { }
                @Override public void set(long processed) { }
                @Override public void complete() { values.put(stage, System.nanoTime() - now); }
            };
        }

        long get(ProgressStage stage) {
            Long value = values.get(stage);
            if (value == null) throw new AssertionError("Missing stage: " + stage);
            return value;
        }
    }
}
