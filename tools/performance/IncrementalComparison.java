package com.rlcmj.worldbackup.runtime;

import com.rlcmj.worldbackup.config.ConfigSnapshot;
import com.rlcmj.worldbackup.config.WorldBackupConfig;
import com.rlcmj.worldbackup.core.*;
import com.rlcmj.worldbackup.storage.*;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.*;

/** Measures staging only using a no-op fake server, not Minecraft pause/FPS. */
public final class IncrementalComparison {
    public static void main(String[] args) throws Exception {
        Path output = Paths.get(args[0]).toAbsolutePath().normalize();
        Files.createDirectories(output);
        Path sandbox = Files.createTempDirectory(output, "incremental-");
        try {
            for (int changedPercent : new int[] {0, 1, 100}) run(sandbox, changedPercent);
        } finally {
            deleteOwned(sandbox);
            System.out.println("incremental_cleaned=" + !Files.exists(sandbox));
        }
    }

    private static void run(Path sandbox, int changedPercent) throws Exception {
        Path game = Files.createDirectory(sandbox.resolve("changed-" + changedPercent));
        Path source = Files.createDirectories(game.resolve("saves/world"));
        Path repository = game.resolve("backups/world");
        Random random = new Random(10419);
        byte[] buffer = new byte[1024 * 1024];
        List<Path> files = new ArrayList<>();
        for (int file = 0; file < 576; file++) {
            Path path = source.resolve(String.format(Locale.ROOT, "file-%04d.dat", file));
            random.nextBytes(buffer);
            try (OutputStream stream = Files.newOutputStream(path)) {
                stream.write(buffer, 0, file < 64 ? buffer.length : 16 * 1024);
            }
            Files.setLastModifiedTime(path, FileTime.fromMillis(1_234_567_890_000L));
            files.add(path);
        }
        BackupRepository backups = new BackupRepository();
        backups.createBackup(source, repository, "world", "benchmark", BackupMode.INCREMENTAL,
            BackupTrigger.MANUAL, 10, 5, System.currentTimeMillis());
        Collections.shuffle(files, new Random(91));
        int changedCount = files.size() * changedPercent / 100;
        long changedBytes = 0L;
        for (int file = 0; file < changedCount; file++) {
            Path path = files.get(file);
            changedBytes += Files.size(path);
            try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ,
                    StandardOpenOption.WRITE)) {
                ByteBuffer first = ByteBuffer.allocate(1);
                if (channel.read(first) != 1) throw new AssertionError("Empty benchmark input");
                first.flip();
                byte flipped = (byte) (first.get() ^ 0x7f);
                channel.position(0L);
                if (channel.write(ByteBuffer.wrap(new byte[] {flipped})) != 1) {
                    throw new AssertionError("Benchmark input mutation was incomplete");
                }
            }
            Files.setLastModifiedTime(path, FileTime.fromMillis(1_234_567_892_000L));
        }
        WorldBackupConfig.mode = BackupMode.INCREMENTAL;
        WorldBackupConfig.backupPath = "backups";
        WorldBackupConfig.incrementalSnapshotEnabled = true;
        ConfigSnapshot config = ConfigSnapshot.capture(game, source);
        WorldSnapshotController controller = new WorldSnapshotController(game);
        for (int round = 1; round <= 3; round++) {
            boolean sparseFirst = round % 2 == 0;
            for (boolean sparse : new boolean[] {sparseFirst, !sparseFirst}) {
                long started = System.nanoTime();
                SnapshotPlan plan = sparse ? backups.preflight(source, repository,
                    "world", "benchmark", config, new BackupCancellation()) : null;
                long preflight = sparse ? System.nanoTime() - started : 0L;
                if (sparse && !plan.isSparse()) throw new AssertionError("Expected sparse plan");
                WorldSnapshotController.Prepared prepared = prepare(controller, source);
                WorldSnapshotController.Handle handle = null;
                started = System.nanoTime();
                try {
                    handle = sparse
                        ? controller.stage(prepared, new BackupCancellation(),
                            Collections.singleton(repository), plan)
                        : controller.stage(prepared, new BackupCancellation(),
                            Collections.singleton(repository));
                    long elapsed = System.nanoTime() - started;
                    final long[] staged = {0L, 0L};
                    Files.walkFileTree(handle.getWorldDirectory(), new SimpleFileVisitor<Path>() {
                        @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                            staged[0]++;
                            staged[1] += attrs.size();
                            return FileVisitResult.CONTINUE;
                        }
                    });
                    if (staged[0] != (sparse ? changedCount : 576)
                            || staged[1] != (sparse ? changedBytes : 75497472L)) {
                        throw new AssertionError("Physical staged payload differs from candidate set");
                    }
                    System.out.printf(Locale.ROOT,
                        "incremental changed_percent=%d changed_files=%d run=%d mode=%s source_files=576 source_bytes=75497472 staged_files=%d staged_bytes=%d preflight_ms=%.3f stage_ms=%.3f%n",
                        changedPercent, changedCount, round, sparse ? "sparse" : "full",
                        staged[0], staged[1], preflight / 1_000_000.0, elapsed / 1_000_000.0);
                    System.out.flush();
                } finally {
                    if (handle != null) controller.unfreeze(handle);
                    else controller.releaseWorlds(prepared);
                }
            }
        }
        SnapshotManifest expected = new SnapshotScanner().scan(source, null, null,
            new BackupCancellation());
        long started = System.nanoTime();
        SnapshotPlan plan = backups.preflight(source, repository, "world", "benchmark",
            config, new BackupCancellation());
        long preflight = System.nanoTime() - started;
        WorldSnapshotController.Prepared prepared = prepare(controller, source);
        WorldSnapshotController.Handle handle = controller.stage(prepared,
            new BackupCancellation(), Collections.singleton(repository), plan);
        BackupResult result;
        try {
            controller.releaseWorlds(handle);
            started = System.nanoTime();
            result = backups.createBackup(handle.getSnapshotInput(), plan, BackupTrigger.MANUAL,
                System.currentTimeMillis(), new BackupCancellation());
            long archive = System.nanoTime() - started;
            BackupVersion recorded = null;
            for (BackupVersion version : new CatalogStore().load(repository).getVersions()) {
                if (version.getId().equals(result.getVersionId())) recorded = version;
            }
            if (recorded == null || !recorded.getManifest().equals(expected)) {
                throw new AssertionError("Archived manifest (including mtime) differs");
            }
            started = System.nanoTime();
            Path restored = new BackupRestorer().restore(game, game.resolve("saves"),
                "world", repository, result.getVersionId());
            SnapshotManifest actual = new SnapshotScanner().scan(restored, null, null,
                new BackupCancellation());
            if (!actual.getFiles().keySet().equals(expected.getFiles().keySet())) {
                throw new AssertionError("Restored file inventory differs");
            }
            int changedTimes = 0;
            for (String relative : expected.getFiles().keySet()) {
                FileFingerprint before = expected.get(relative);
                FileFingerprint after = actual.get(relative);
                if (before.getSize() != after.getSize()
                        || !before.getSha256().equals(after.getSha256())) {
                    throw new AssertionError("Restored bytes differ at " + relative);
                }
                if (before.getModifiedTimeMillis() != after.getModifiedTimeMillis()) changedTimes++;
            }
            System.out.printf(Locale.ROOT,
                "incremental_transaction changed_percent=%d preflight_ms=%.3f archive_ms=%.3f restore_and_check_ms=%.3f restore_mtime_differences=%d archived_metadata_verified=true content_verified=true%n",
                changedPercent, preflight / 1_000_000.0, archive / 1_000_000.0,
                (System.nanoTime() - started) / 1_000_000.0, changedTimes);
        } finally {
            controller.unfreeze(handle);
        }
        deleteOwned(game);
    }

    private static WorldSnapshotController.Prepared prepare(WorldSnapshotController controller,
            Path source) throws Exception {
        WorldSnapshotController.SnapshotServer server = new WorldSnapshotController.SnapshotServer() {
            public void requireServerThread() { }
            public void saveAllWorlds() { }
            public void saveAllPlayers() { }
            public List<WorldSnapshotController.SnapshotWorld> worlds() { return Collections.emptyList(); }
            public Path worldDirectory() { return source; }
            public boolean isRunning() { return true; }
        };
        Method method = WorldSnapshotController.class.getDeclaredMethod("prepareInitialized",
            WorldSnapshotController.SnapshotServer.class, BackupCancellation.class);
        method.setAccessible(true);
        return (WorldSnapshotController.Prepared) method.invoke(controller, server,
            new BackupCancellation());
    }

    private static void deleteOwned(Path owned) throws Exception {
        Files.walkFileTree(owned, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
                    throws java.io.IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path dir,
                    java.io.IOException failure) throws java.io.IOException {
                if (failure != null) throw failure;
                Files.delete(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
