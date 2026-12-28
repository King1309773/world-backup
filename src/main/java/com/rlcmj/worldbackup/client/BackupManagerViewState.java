package com.rlcmj.worldbackup.client;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

final class BackupManagerViewState {
    private int page;
    private int selection = -1;
    private boolean active;
    private List<String> itemKeys = Collections.emptyList();
    private boolean awaitingMetadata;
    private String desiredSelection;
    private int desiredPage;

    int getPage() { return page; }
    int getSelection() { return selection; }
    void setPage(int page) { this.page = page; }
    void select(int selection) { this.selection = selection; }

    boolean activate() {
        if (active) return false;
        active = true;
        return true;
    }
    void deactivate() { active = false; }

    void beginLoad(boolean preserve) {
        if (!preserve || !awaitingMetadata) {
            desiredSelection = preserve && selection >= 0 && selection < itemKeys.size()
                ? itemKeys.get(selection) : null;
            desiredPage = preserve ? page : 0;
        }
        awaitingMetadata = true;
        itemKeys = Collections.emptyList();
        selection = -1;
        page = 0;
    }

    void acceptItems(List<String> keys, int visibleRows) {
        String selected = awaitingMetadata ? desiredSelection
            : selection >= 0 && selection < itemKeys.size() ? itemKeys.get(selection) : null;
        if (awaitingMetadata) page = desiredPage;
        itemKeys = new ArrayList<>(keys);
        selection = selected == null ? -1 : itemKeys.indexOf(selected);
        awaitingMetadata = false;
        desiredSelection = null;
        reconcile(itemKeys.size(), visibleRows);
    }

    int pageCount(int itemCount, int visibleRows) {
        return visibleRows <= 0 ? 1 : Math.max(1,
            (int) ((Math.max(0, (long) itemCount) + visibleRows - 1) / visibleRows));
    }

    void reconcile(int itemCount, int visibleRows) {
        if (visibleRows <= 0) {
            page = 0;
            selection = -1;
            return;
        }
        int rows = visibleRows;
        int pages = pageCount(itemCount, rows);
        page = Math.max(0, Math.min(page, pages - 1));
        int first = page * rows;
        int last = Math.min(itemCount, first + rows);
        if (selection < first || selection >= last) selection = -1;
    }

    static boolean isRowHit(int mouseX, int mouseY, int firstY, int rowHeight,
                            int left, int right) {
        return mouseX >= left && mouseX < right && mouseY >= firstY
            && rowHeight > 0;
    }

    /** The same complete-card geometry is used for rendering, paging and clicks. */
    static final class Layout {
        final int left, right, headerTop, filterTop, rowsTop, rowsBottom, diffTop, rowHeight, cardHeight;
        final int rows, statusTop, fontHeight, panelHeight;

        Layout(int width, int height, int fontHeight, boolean banner, boolean backupMetadata) {
            this(width, height, fontHeight, banner, backupMetadata, false, false);
        }

        Layout(int width, int height, int fontHeight, boolean banner, boolean backupMetadata,
               boolean filterBar, boolean diffSummary) {
            this.fontHeight = Math.max(1, fontHeight);
            left = Math.max(8, width / 2 - 210);
            right = Math.min(width - 8, width / 2 + 210);
            statusTop = height - 76 - Math.max(12, this.fontHeight + 3);
            if (filterBar) {
                headerTop = banner ? 34 + this.fontHeight + 4 : 24;
                filterTop = headerTop + (backupMetadata ? this.fontHeight + 3 : 0);
                rowsTop = filterTop + 19;
            } else {
                headerTop = 34 + (banner ? this.fontHeight + 4 : 0);
                filterTop = -1;
                rowsTop = headerTop + (backupMetadata ? this.fontHeight + 8 : 0);
            }
            if (diffSummary) {
                diffTop = statusTop - this.fontHeight - 3;
                rowsBottom = diffTop - 2;
            } else {
                diffTop = -1;
                rowsBottom = statusTop - 7;
            }
            cardHeight = 3 * (this.fontHeight + 3) + 3;
            rowHeight = cardHeight + 4;
            rows = Math.max(0, (rowsBottom - rowsTop + 4) / rowHeight);
            panelHeight = Math.max(0, Math.min(ProgressDisplayModel.height(this.fontHeight),
                statusTop - 3 - headerTop));
        }

        boolean textVisible(int y) {
            return y >= 0 && y + fontHeight <= statusTop - 3;
        }

        int rowAt(int x, int y) {
            if (rows == 0 || x < left || x >= right || y < rowsTop || y >= rowsBottom) return -1;
            int row = (y - rowsTop) / rowHeight;
            return row < rows && (y - rowsTop) % rowHeight < cardHeight ? row : -1;
        }
    }
}
