package com.rlcmj.worldbackup.client;

import org.junit.Test;

import static org.junit.Assert.*;

public class GuiBackupDetailsTest {

    @Test
    public void computesNonOverlappingLayoutAcrossSmallDefaultAndLargeViewports() {
        int[][] sizes = new int[][] {
            { 320, 200 },
            { 427, 240 },
            { 640, 360 },
            { 960, 540 }
        };
        for (int[] size : sizes) {
            GuiBackupDetails.DetailsLayout layout =
                GuiBackupDetails.computeLayout(size[0], size[1], 9);
            assertTrue("left < right at " + size[0] + "x" + size[1], layout.left < layout.right);
            assertTrue("visibleRows >= 1 at " + size[0] + "x" + size[1], layout.visibleRows >= 1);
            assertTrue("filter below header", layout.filterTop >= layout.headerTop + 9);
            assertTrue("list below filter", layout.listTop >= layout.filterTop + 16);
            assertTrue("listBottom <= statusTop", layout.listBottom <= layout.statusTop);
            assertTrue("statusTop + fontHeight <= footerTop",
                layout.statusTop + 9 <= layout.footerTop);
        }
    }

    @Test
    public void clampsScrollOffsetAndHandlesMouseWheel() {
        assertEquals(0, GuiBackupDetails.clampScrollOffset(-5, 50, 10));
        assertEquals(40, GuiBackupDetails.clampScrollOffset(99, 50, 10));
        assertEquals(0, GuiBackupDetails.clampScrollOffset(5, 5, 10));

        assertEquals(3, GuiBackupDetails.nextScrollOffsetFromWheel(0, -120, 50, 10));
        assertEquals(0, GuiBackupDetails.nextScrollOffsetFromWheel(2, 120, 50, 10));
        assertEquals(40, GuiBackupDetails.nextScrollOffsetFromWheel(39, -120, 50, 10));
    }

    @Test
    public void formatsSignedBytesShortHashAndDoubleClickGuards() {
        assertEquals("0 B", GuiBackupDetails.formatSignedBytes(0L));
        assertEquals("+512 B", GuiBackupDetails.formatSignedBytes(512L));
        assertEquals("-2.0 KiB", GuiBackupDetails.formatSignedBytes(-2048L));
        assertEquals("abcdef012345", GuiBackupDetails.shortHash("abcdef01234567890000"));
        assertEquals("-", GuiBackupDetails.shortHash(""));
        assertEquals("-", GuiBackupDetails.shortHash(null));

        assertTrue(GuiBackupManager.isDoubleClickOnSameRow(2, 1000L, 2, 1200L));
        assertTrue(GuiBackupManager.isDoubleClickOnSameRow(2, 1000L, 2, 1350L));
        assertFalse(GuiBackupManager.isDoubleClickOnSameRow(2, 1000L, 2, 1351L));
        assertFalse(GuiBackupManager.isDoubleClickOnSameRow(1, 1000L, 2, 1100L));
        assertFalse(GuiBackupManager.isDoubleClickOnSameRow(-1, 1000L, 0, 1100L));
        assertFalse(GuiBackupManager.isDoubleClickOnSameRow(2, 1000L, 2, 900L));
    }

    @Test
    public void detectsHiddenLegacyParentsInBackupListState() {
        com.rlcmj.worldbackup.core.SnapshotManifest manifest = new com.rlcmj.worldbackup.core.SnapshotManifest();
        com.rlcmj.worldbackup.core.BackupVersion hiddenLegacy =
            com.rlcmj.worldbackup.core.BackupVersion.full("v1", 1000L,
                com.rlcmj.worldbackup.core.BackupTrigger.MANUAL, "v1-full.zip",
                100L, 80L, 10L, manifest).withVisibility(false);
        com.rlcmj.worldbackup.core.BackupVersion visibleCas =
            com.rlcmj.worldbackup.core.BackupVersion.cas("v2", 2000L,
                com.rlcmj.worldbackup.core.BackupTrigger.MANUAL, "v2.wbsnap.gz",
                100L, 50L, 10L, manifest,
                "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef", null);
        BackupListState state = BackupListState.backups(
            java.nio.file.Paths.get("repo"),
            java.util.Arrays.asList(hiddenLegacy, visibleCas));
        assertTrue(state.hasLegacyVersions());
        assertEquals(1, state.getVersions().size());
    }

    @Test
    public void buildsStrictlyOlderBaselineCandidatesAndCyclesCleanly() {
        com.rlcmj.worldbackup.core.SnapshotManifest m = new com.rlcmj.worldbackup.core.SnapshotManifest();
        com.rlcmj.worldbackup.core.BackupVersion v1 = com.rlcmj.worldbackup.core.BackupVersion.full(
            "v1", 1000L, com.rlcmj.worldbackup.core.BackupTrigger.MANUAL, "v1.zip", 10L, 10L, 1L, m);
        com.rlcmj.worldbackup.core.BackupVersion v2 = com.rlcmj.worldbackup.core.BackupVersion.full(
            "v2", 2000L, com.rlcmj.worldbackup.core.BackupTrigger.MANUAL, "v2.zip", 10L, 10L, 1L, m);
        com.rlcmj.worldbackup.core.BackupVersion v3 = com.rlcmj.worldbackup.core.BackupVersion.full(
            "v3", 3000L, com.rlcmj.worldbackup.core.BackupTrigger.MANUAL, "v3.zip", 10L, 10L, 1L, m);
        java.util.List<com.rlcmj.worldbackup.core.BackupVersion> all =
            java.util.Arrays.asList(v3, v1, v2);

        java.util.List<com.rlcmj.worldbackup.core.BackupVersion> forV3 =
            GuiBackupDetails.olderBaselineCandidates(all, v3);
        assertEquals(3, forV3.size());
        assertEquals("v2", forV3.get(0).getId()); // immediate predecessor first
        assertEquals("v1", forV3.get(1).getId());
        assertNull(forV3.get(2)); // initial baseline last

        java.util.List<com.rlcmj.worldbackup.core.BackupVersion> forV1 =
            GuiBackupDetails.olderBaselineCandidates(all, v1);
        assertEquals(1, forV1.size());
        assertNull(forV1.get(0));

        assertEquals(1, GuiBackupDetails.cycleBaselineIndex(0, 1, 3));
        assertEquals(2, GuiBackupDetails.cycleBaselineIndex(1, 1, 3));
        assertEquals(0, GuiBackupDetails.cycleBaselineIndex(2, 1, 3));
        assertEquals(2, GuiBackupDetails.cycleBaselineIndex(0, -1, 3));
        assertEquals(0, GuiBackupDetails.cycleBaselineIndex(0, 1, 1));

        // Timestamp-tie ordering MUST match BackupListState (createdAt desc, id asc -> greater id is older)
        com.rlcmj.worldbackup.core.BackupVersion tieA = com.rlcmj.worldbackup.core.BackupVersion.full(
            "a-id", 5000L, com.rlcmj.worldbackup.core.BackupTrigger.MANUAL, "a.zip", 10L, 10L, 1L, m);
        com.rlcmj.worldbackup.core.BackupVersion tieB = com.rlcmj.worldbackup.core.BackupVersion.full(
            "b-id", 5000L, com.rlcmj.worldbackup.core.BackupTrigger.MANUAL, "b.zip", 10L, 10L, 1L, m);
        com.rlcmj.worldbackup.core.BackupVersion tieC = com.rlcmj.worldbackup.core.BackupVersion.full(
            "c-id", 5000L, com.rlcmj.worldbackup.core.BackupTrigger.MANUAL, "c.zip", 10L, 10L, 1L, m);
        java.util.List<com.rlcmj.worldbackup.core.BackupVersion> forTieA =
            GuiBackupDetails.olderBaselineCandidates(java.util.Arrays.asList(tieC, tieA, tieB), tieA);
        assertEquals(3, forTieA.size());
        assertEquals("b-id", forTieA.get(0).getId());
        assertEquals("c-id", forTieA.get(1).getId());
        assertNull(forTieA.get(2));

        // Safety restore button gating mirrors strict restore preconditions
        assertTrue(GuiBackupManager.safetyRestoreEnabled(true, true, true, true, true, true, false));
        assertFalse(GuiBackupManager.safetyRestoreEnabled(true, true, true, true, true, false, false)); // world loaded
        assertFalse(GuiBackupManager.safetyRestoreEnabled(true, true, true, true, true, true, true)); // busy
        assertFalse(GuiBackupManager.safetyRestoreEnabled(true, true, false, true, true, true, false)); // not safety mode
        assertFalse(GuiBackupManager.safetyRestoreEnabled(true, true, true, true, false, true, false)); // no selection
    }
}
