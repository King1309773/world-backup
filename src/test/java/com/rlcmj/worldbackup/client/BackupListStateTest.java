package com.rlcmj.worldbackup.client;

import com.rlcmj.worldbackup.core.*;
import com.rlcmj.worldbackup.storage.BackupRestorer.AvailabilityResult;
import org.junit.Test;
import java.nio.file.*;
import java.util.*;
import static org.junit.Assert.*;

public class BackupListStateTest {
    @Test public void metadataIsVisibleOnlySortedStableAndInitiallyUnchecked() {
        BackupVersion z = version("z", 10, true);
        BackupVersion a = version("a", 10, true);
        BackupVersion old = version("old", 1, true);
        List<BackupVersion> input = new ArrayList<>(Arrays.asList(old, z,
            version("hidden", 99, false), a));
        BackupListState state = BackupListState.backups(Paths.get("repo"), input);
        input.clear();
        assertEquals(Arrays.asList(a, z, old), state.getVersions());
        assertSame("metadata references need no repeated manifest copying", a, state.getVersions().get(0));
        assertEquals(3, state.getTotalCount());
        assertEquals(0, state.getCheckedCount());
        assertFalse(state.isChecked("a"));
        assertFalse(state.isRecoverable("a"));
        assertFalse(state.isRecoverable("unknown"));
        assertNull(state.getErrorKey("a"));
        assertThrows(UnsupportedOperationException.class, () -> state.getVersions().clear());
    }

    @Test public void resultsCreateIndependentCumulativeStatesAndRejectUnknownOrDuplicateOutcomes() {
        BackupListState initial = BackupListState.backups(Paths.get("repo"),
            Arrays.asList(version("a", 2, true), version("b", 1, true)));
        BackupListState first = initial.withResult(AvailabilityResult.success("a"));
        Object[] failureArguments = {"hidden-base.zip"};
        BackupListState last = first.withResult(AvailabilityResult.failure("b",
            "worldbackup.error.archive_corrupt", failureArguments));
        failureArguments[0] = "changed.zip";
        assertEquals(0, initial.getCheckedCount());
        assertFalse(initial.isRecoverable("a"));
        assertEquals(1, first.getCheckedCount());
        assertTrue(first.isChecked("a"));
        assertTrue(first.isRecoverable("a"));
        assertFalse(first.isChecked("b"));
        assertEquals(2, last.getCheckedCount());
        assertTrue(last.isChecked("b"));
        assertFalse(last.isRecoverable("b"));
        assertEquals("worldbackup.error.archive_corrupt", last.getErrorKey("b"));
        assertArrayEquals(new Object[] {"hidden-base.zip"}, last.getErrorArguments("b"));
        last.getErrorArguments("b")[0] = "mutated.zip";
        assertEquals("worldbackup.error.archive_corrupt_named hidden-base.zip",
            BackupErrorFormatter.format(last.getErrorKey("b"), last.getErrorArguments("b"),
                (key, args) -> key + " " + args[0]));
        assertTrue(last.isRecoverable("a"));
        assertSame(initial.getVersions(), last.getVersions());
        assertThrows(IllegalArgumentException.class, () -> initial.withResult(AvailabilityResult.success("missing")));
        assertThrows(IllegalArgumentException.class, () -> first.withResult(AvailabilityResult.success("a")));
        assertThrows(IllegalArgumentException.class, () -> first.withResult(AvailabilityResult.failure("a", "broken")));
    }

    @Test public void emptyAndSafetyListsAreCopiedImmutableAndNeverRecoverable() {
        Path repo = Paths.get("repo");
        BackupListState empty = BackupListState.backups(repo, Collections.emptyList());
        assertEquals(repo, empty.getRepository());
        assertFalse(empty.isSafetyMode());
        assertEquals(0, empty.getTotalCount());
        List<Path> paths = new ArrayList<>(Arrays.asList(Paths.get("copy")));
        BackupListState safety = BackupListState.safety(repo, paths);
        paths.clear();
        assertTrue(safety.isSafetyMode());
        assertEquals(1, safety.getSafetyCopies().size());
        assertTrue(safety.getVersions().isEmpty());
        assertThrows(UnsupportedOperationException.class, () -> safety.getSafetyCopies().clear());
        assertThrows(IllegalArgumentException.class, () -> safety.withResult(AvailabilityResult.success("copy")));
    }

    static BackupVersion version(String id, long time, boolean visible) {
        return new BackupVersion(id, time, BackupTrigger.MANUAL, BackupMode.FULL,
            id + ".zip", null, null, visible, 0, 0, 0, new SnapshotManifest(),
            Collections.emptyList(), Collections.emptyList());
    }

    @Test public void lockedSpaceCountsSharedParentsAndArchivesOnlyOnce() {
        BackupVersion base = sized("base", null, false, 40);
        BackupVersion parent = sized("parent", "base", true, 15).withMetadata("before upgrade", true);
        BackupVersion child = sized("child", "parent", true, 10).withMetadata("snapshot", true);
        BackupVersion normal = sized("normal", "base", true, 20);
        BackupListState state = BackupListState.backups(Paths.get("repo"),
            Arrays.asList(base, parent, child, normal));
        assertEquals(2, state.getPinnedCount());
        assertEquals(25L, state.getPinnedExtraBytes());
        assertEquals(25L, state.withResult(AvailabilityResult.success("child")).getPinnedExtraBytes());
        assertFalse(state.getStorageStats().isMeasured());
        com.rlcmj.worldbackup.storage.RepositoryStorageStats stats =
            com.rlcmj.worldbackup.storage.RepositoryStorageStats.initial(1024L, 4096L, true, 128L);
        BackupListState withStats = state.withStorageStats(stats);
        assertSame(stats, withStats.getStorageStats());
        assertSame(stats, withStats.withResult(AvailabilityResult.success("child")).getStorageStats());
    }

    private static BackupVersion sized(String id, String parent, boolean visible, long bytes) {
        return new BackupVersion(id, 1, BackupTrigger.MANUAL,
            parent == null ? BackupMode.FULL : BackupMode.INCREMENTAL, id + ".zip", parent,
            parent == null ? null : "base", visible, 0, bytes, 0, new SnapshotManifest(),
            Collections.emptyList(), Collections.emptyList());
    }
}
