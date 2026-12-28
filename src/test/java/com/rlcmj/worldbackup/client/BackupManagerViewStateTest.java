package com.rlcmj.worldbackup.client;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class BackupManagerViewStateTest {
    @Test public void zeroVisibleRowsClearsSelectionAndClampsPageWithoutDivision() {
        BackupManagerViewState state = new BackupManagerViewState();
        state.select(0);
        state.setPage(9);
        state.reconcile(10, 0);
        assertEquals(0, state.getPage());
        assertEquals(-1, state.getSelection());
        assertEquals(1, state.pageCount(10, 0));
    }

    @Test public void cumulativeMetadataPreservesSelectedIdAndPageAndReloadRestoresOnlyAfterAcceptance() {
        BackupManagerViewState state = new BackupManagerViewState();
        java.util.List<String> ids = java.util.Arrays.asList("a", "b", "c", "d");
        state.acceptItems(ids, 2);
        state.setPage(1);
        state.select(3);
        state.acceptItems(ids, 2);
        assertEquals(1, state.getPage());
        assertEquals(3, state.getSelection());
        state.beginLoad(true);
        state.reconcile(0, 2);
        assertEquals(-1, state.getSelection());
        state.acceptItems(ids, 2);
        assertEquals(1, state.getPage());
        assertEquals(3, state.getSelection());
        state.acceptItems(java.util.Arrays.asList("a", "b", "c"), 2);
        assertEquals(-1, state.getSelection());
    }

    @Test public void resizeDoesNotReactivateSessionButClosingForConfirmationRequiresFreshActivation() {
        BackupManagerViewState state = new BackupManagerViewState();
        assertTrue(state.activate());
        assertFalse(state.activate());
        assertFalse(state.activate());
        state.deactivate();
        assertTrue(state.activate());
        assertFalse(state.activate());
    }

    @Test public void repeatedPreservingReloadWhileAwaitingMetadataKeepsDesiredSelection() {
        BackupManagerViewState state = new BackupManagerViewState();
        java.util.List<String> ids = java.util.Arrays.asList("a", "b", "c", "d");
        state.acceptItems(ids, 2);
        state.setPage(1);
        state.select(3);
        state.beginLoad(true);
        state.beginLoad(true);
        state.acceptItems(ids, 2);
        assertEquals(1, state.getPage());
        assertEquals(3, state.getSelection());
    }

    @Test public void progressiveHeaderAndFullyVisibleRowsFitAllViewportAndFontCombinations() {
        for (int width : new int[] {200, 320, 432, 854}) {
            for (int height : new int[] {100, 180, 240, 480}) {
                for (int font : new int[] {9, 12, 18}) {
                    for (boolean banner : new boolean[] {false, true}) {
                        BackupManagerViewState.Layout layout = new BackupManagerViewState.Layout(width, height, font, banner, true);
                        assertTrue(layout.rows >= 0);
                        assertTrue("status line must fit before the pager even with a large font",
                            layout.statusTop + font <= height - (width < 432 ? 76 : 52) - 3);
                        assertTrue(layout.rowsTop >= layout.headerTop + font + 4);
                        assertTrue(layout.cardHeight >= 4 + 2 * (font + 3) + font);
                        for (int row = 0; row < layout.rows; row++) {
                            int y = layout.rowsTop + row * layout.rowHeight;
                            assertTrue(y + layout.cardHeight <= layout.rowsBottom);
                            assertEquals(row, layout.rowAt(layout.left, y));
                            assertEquals(-1, layout.rowAt(layout.right, y));
                            assertEquals(-1, layout.rowAt(layout.left, y + layout.cardHeight));
                        }
                        assertEquals(-1, layout.rowAt(layout.left, layout.headerTop));
                        assertEquals(-1, layout.rowAt(layout.left, layout.rowsBottom));
                        if (layout.rows == 0) assertEquals(-1, layout.rowAt(layout.left, layout.rowsTop));
                        if (layout.textVisible(layout.headerTop)) {
                            assertTrue(layout.headerTop + font <= layout.statusTop - 3);
                        }
                    }
                }
            }
        }
    }

    @Test public void safetyListHasNoBackupHeaderButStillRejectsClippedRows() {
        BackupManagerViewState.Layout tiny = new BackupManagerViewState.Layout(200, 100, 18, true, false);
        assertEquals(0, tiny.rows);
        assertEquals(-1, tiny.rowAt(tiny.left, tiny.rowsTop));
        BackupManagerViewState.Layout backups = new BackupManagerViewState.Layout(854, 480, 9, false, true);
        BackupManagerViewState.Layout safety = new BackupManagerViewState.Layout(854, 480, 9, false, false);
        assertTrue(backups.rowsTop > safety.rowsTop);
    }
    @Test
    public void resizeClampsPageAndDropsSelectionOutsideVisiblePage() {
        BackupManagerViewState state = new BackupManagerViewState();
        state.select(9);
        state.setPage(3);

        state.reconcile(10, 4);

        assertEquals(2, state.getPage());
        assertEquals(9, state.getSelection());
        state.reconcile(10, 3);
        assertEquals(2, state.getPage());
        assertEquals(-1, state.getSelection());
    }

    @Test
    public void rowHitTestingRejectsClicksOutsideHorizontalBounds() {
        assertFalse(BackupManagerViewState.isRowHit(3, 40, 34, 43, 20, 300));
        assertFalse(BackupManagerViewState.isRowHit(317, 40, 34, 43, 20, 300));
        assertTrue(BackupManagerViewState.isRowHit(20, 40, 34, 43, 20, 300));
    }

    @Test
    public void managerLayoutRowCountIsStableAcrossSelectionChangesIncluding256And300Heights() {
        for (int height : new int[] { 220, 240, 256, 257, 295, 300, 340, 480 }) {
            BackupManagerViewState.Layout unselected = GuiBackupManager.buildLayout(
                427, height, 9, false, true, false);
            BackupManagerViewState.Layout selected = GuiBackupManager.buildLayout(
                427, height, 9, false, true, true);
            assertEquals("Row count must not shrink when selecting a row at height=" + height,
                unselected.rows, selected.rows);
            assertEquals("rowsBottom must stay invariant across selection at height=" + height,
                unselected.rowsBottom, selected.rowsBottom);
        }
        // Default 854x480 window (scaled 427x240) must fit at least 2 complete backup cards alongside filter & diff bars
        BackupManagerViewState.Layout defaultWindow = GuiBackupManager.buildLayout(
            427, 240, 9, false, true, true);
        assertTrue("Default 427x240 scaled window should fit >= 2 backup cards, got " + defaultWindow.rows,
            defaultWindow.rows >= 2);
    }
}
