package com.rlcmj.worldbackup.benchmark;

import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.CompressionProfile;
import com.rlcmj.worldbackup.core.SnapshotManifest;
import com.rlcmj.worldbackup.storage.ArchiveStore;
import com.rlcmj.worldbackup.storage.SnapshotScanner;
import java.io.OutputStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Locale;
import java.util.Random;

/** Synthetic benchmark only; does not load Minecraft or user worlds. */
public final class CompressionComparison {
    public static void main(String[] args) throws Exception {
        Path output = Paths.get(args[0]).toAbsolutePath().normalize();
        Files.createDirectories(output);
        Path sandbox = Files.createTempDirectory(output, "compression-");
        try {
            run(sandbox, "mixed-entropy", false);
            run(sandbox, "random", true);
        } finally {
            deleteOwned(sandbox);
            System.out.println("compression_cleaned=" + !Files.exists(sandbox));
        }
    }

    private static void run(Path sandbox, String name, boolean randomOnly) throws Exception {
        Path source = Files.createDirectory(sandbox.resolve(name));
        Path repository = Files.createDirectory(sandbox.resolve(name + "-archives"));
        byte[] data = new byte[1024 * 1024];
        Random random = new Random(10419);
        for (int file = 0; file < 64; file++) {
            random.nextBytes(data);
            if (!randomOnly && file % 3 != 0) {
                // Repeating 4 KiB blocks with some random content; not a real region file.
                for (int offset = 4096; offset < data.length; offset += 4096) {
                    System.arraycopy(data, 0, data, offset, 4096);
                }
            }
            try (OutputStream stream = Files.newOutputStream(source.resolve("data-" + file))) {
                stream.write(data);
            }
        }
        SnapshotManifest manifest = new SnapshotScanner().scan(source, null, null,
            new BackupCancellation());
        ArchiveStore store = new ArchiveStore();
        CompressionProfile[] profiles = CompressionProfile.values();
        for (int round = 0; round < 3; round++) {
            for (int offset = 0; offset < profiles.length; offset++) {
                CompressionProfile profile = profiles[(offset + round) % profiles.length];
                long started = System.nanoTime();
                Path archive = store.write(repository, "bench-" + profile + "-" + round + ".zip",
                    source, manifest, new ArrayList<>(manifest.getFiles().keySet()),
                    Collections.emptyList(), new BackupCancellation(), profile);
                long elapsed = System.nanoTime() - started;
                if (!store.readDescription(archive, new BackupCancellation()).getSnapshot()
                        .equals(manifest)) {
                    throw new AssertionError("Archive content failed validation");
                }
                System.out.printf(Locale.ROOT,
                    "compression case=%s run=%d profile=%s input_bytes=%d archive_bytes=%d write_validate_publish_ms=%.3f verified=true%n",
                    name, round + 1, profile, 64L * data.length, Files.size(archive),
                    elapsed / 1_000_000.0);
                System.out.flush();
                Files.delete(archive);
            }
        }
        deleteOwned(source);
        deleteOwned(repository);
    }

    private static void deleteOwned(Path owned) throws Exception {
        Files.walkFileTree(owned, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
                    throws java.io.IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path directory,
                    java.io.IOException failure) throws java.io.IOException {
                if (failure != null) throw failure;
                Files.delete(directory);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
