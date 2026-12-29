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
}
