package com.rlcmj.worldbackup.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Checks free space at the directory that will receive the operation's writes. */
public final class DiskSpaceCheck {
    @FunctionalInterface
    public interface Probe {
        long usableSpace(Path location) throws IOException;
    }

    private DiskSpaceCheck() { }

    public static void require(String area, Path location, long required) throws BackupException {
        require(area, location, required, path -> Files.getFileStore(path).getUsableSpace());
    }

    public static void require(String area, Path location, long required, Probe probe)
            throws BackupException {
        check(area, location, required, false, probe);
    }

    public static void requireMoreThan(String area, Path location, long threshold, Probe probe)
            throws BackupException {
        check(area, location, threshold, true, probe);
    }

    private static void check(String area, Path location, long threshold, boolean strict, Probe probe)
            throws BackupException {
        String checkedLocation = location.toString();
        long required = strict && threshold < Long.MAX_VALUE ? threshold + 1L : threshold;
        long usable;
        try {
            usable = probe.usableSpace(location);
            if (usable < 0L) throw new IOException("File store reported negative usable space");
        } catch (IOException | SecurityException failure) {
            throw new BackupException("worldbackup.error.disk_space_probe_" + area, failure,
                checkedLocation, required);
        }
        if (usable < threshold || strict && usable == threshold) {
            throw new BackupException("worldbackup.error.disk_space_" + area,
                checkedLocation, usable, required);
        }
    }
}
