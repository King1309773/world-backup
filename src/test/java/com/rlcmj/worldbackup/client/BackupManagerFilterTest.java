package com.rlcmj.worldbackup.client;

import com.rlcmj.worldbackup.core.BackupMode;
import com.rlcmj.worldbackup.core.BackupTrigger;
import com.rlcmj.worldbackup.core.BackupVersion;
import com.rlcmj.worldbackup.core.SnapshotManifest;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

public class BackupManagerFilterTest {

    @Test
    public void filtersByQueryAndPinnedOnlyAndFindsTruePredecessorInFullList() {
        // Ordered newest-first just like BackupListState.getVersions()
        BackupVersion v3 = version("v3", 3000L, BackupTrigger.DIMENSION_CHANGE, "Nether Raid", true);
        BackupVersion v2 = version("v2", 2000L, BackupTrigger.SCHEDULED, "", false);
        BackupVersion v1 = version("v1", 1000L, BackupTrigger.MANUAL, "Base Start", true);
        List<BackupVersion> all = Arrays.asList(v3, v2, v1);

        // Pinned-only filter returns v3, v1
        List<BackupVersion> pinnedOnly = BackupManagerFilter.filter(all, "", true, v -> "");
        assertEquals(Arrays.asList(v3, v1), pinnedOnly);

        // Predecessor of v3 in full list is v2 (NOT v1!)
        assertSame(v2, BackupManagerFilter.predecessorOf(all, v3));
        assertSame(v1, BackupManagerFilter.predecessorOf(all, v2));
        assertNull(BackupManagerFilter.predecessorOf(all, v1));

        // Case-insensitive query matches label, ID, or extra localized text
        assertEquals(Collections.singletonList(v3),
            BackupManagerFilter.filter(all, "raid", false, v -> ""));
        assertEquals(Collections.singletonList(v2),
            BackupManagerFilter.filter(all, "定时", false,
                v -> v.getTrigger() == BackupTrigger.SCHEDULED ? "定时" : "手动"));
        assertTrue(BackupManagerFilter.filter(all, "nonexistent", false, v -> "").isEmpty());
    }

    @Test
    public void stepSelectionAndWheelPageNavigationHandleBoundariesAndEmptyLists() {
        // Empty list stays -1
        assertEquals(-1, BackupManagerFilter.stepSelection(-1, 1, 0));
        assertEquals(-1, BackupManagerFilter.stepSelection(0, -1, 0));

        // Initial selection with Down selects 0; with Up selects last
        assertEquals(0, BackupManagerFilter.stepSelection(-1, 1, 5));
        assertEquals(4, BackupManagerFilter.stepSelection(-1, -1, 5));

        // Clamps within [0, itemCount - 1]
        assertEquals(0, BackupManagerFilter.stepSelection(0, -1, 5));
        assertEquals(4, BackupManagerFilter.stepSelection(4, 1, 5));
        assertEquals(2, BackupManagerFilter.stepSelection(1, 1, 5));

        // Wheel delta > 0 scrolls up (previous page), delta < 0 scrolls down (next page)
        assertEquals(0, BackupManagerFilter.nextPageFromWheel(0, 120, 3));
        assertEquals(1, BackupManagerFilter.nextPageFromWheel(0, -120, 3));
        assertEquals(2, BackupManagerFilter.nextPageFromWheel(2, -120, 3));
        assertEquals(1, BackupManagerFilter.nextPageFromWheel(2, 120, 3));
    }

    private static BackupVersion version(String id, long createdAt, BackupTrigger trigger,
                                         String label, boolean pinned) {
        BackupVersion v = new BackupVersion(id, createdAt, trigger, BackupMode.FULL,
            id + "-full.zip", null, null, true, 100L, 50L, 10L,
            new SnapshotManifest(), Collections.emptyList(), Collections.emptyList());
        return label.isEmpty() && !pinned ? v : v.withMetadata(label, pinned);
    }
}
