package com.rlcmj.worldbackup.client;

import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.BackupVersion;
import com.rlcmj.worldbackup.core.VersionDiffSummary;
import com.rlcmj.worldbackup.progress.ProgressSink;
import com.rlcmj.worldbackup.runtime.BackupCoordinator;
import com.rlcmj.worldbackup.storage.BackupManagerService;
import com.rlcmj.worldbackup.storage.RepositoryIntegrityAuditor;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.resources.I18n;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.lwjgl.input.Keyboard;
import org.lwjgl.input.Mouse;

import java.io.IOException;
import java.nio.file.Path;
import java.text.DateFormat;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Detailed restore point inspector showing full metadata, file-level diff against the
 * immediate predecessor or any older restore point / initial baseline (cycled via the
 * top-right button or Left/Right keys) with kind filters and scrolling, plus an on-demand
 * cancellable deep SHA-256 repository integrity audit button.
 */
@SideOnly(Side.CLIENT)
public final class GuiBackupDetails extends GuiScreen {
    private static final Logger LOGGER = LogManager.getLogger("World Backup");
    private static final int FILTER_ALL = 1;
    private static final int FILTER_ADDED = 2;
    private static final int FILTER_MODIFIED = 3;
    private static final int FILTER_DELETED = 4;
    private static final int DEEP_VERIFY = 5;
    private static final int BACK = 6;
    private static final int COMPARE_BASELINE = 7;
    private static final int EXPORT_ZIP = 8;

    private static final DateTimeFormatter COMPARE_TIMESTAMP =
        DateTimeFormatter.ofPattern("MM-dd HH:mm:ss", Locale.ROOT);

    private final GuiScreen parent;
    private final String worldFolder;
    private final Path repository;
    private final BackupVersion version;
    private boolean checked;
    private String errorKey;
    private Object[] errorArguments;
    private final BackupCoordinator coordinator;
    private final BackupManagerService manager = new BackupManagerService();
    private final DateFormat dateFormat = DateFormat.getDateTimeInstance(
        DateFormat.MEDIUM, DateFormat.MEDIUM, Locale.getDefault());

    private final List<BackupVersion> baselineCandidates;
    private int baselineIndex;
    private List<VersionDiffSummary.FileChange> allChanges = Collections.emptyList();
    private int addedCount;
    private int modifiedCount;
    private int deletedCount;

    private VersionDiffSummary.ChangeKind activeFilter;
    private List<VersionDiffSummary.FileChange> visibleChanges = Collections.emptyList();
    private int scrollOffset;
    private boolean screenActive;
    private boolean verifyRunning;
    private boolean verifyButtonCancels;
    private boolean externalVerifyCancelRequested;
    private String auditBannerText;
    private int auditBannerColor = 0xFFCC66;

    public GuiBackupDetails(GuiScreen parent, String worldFolder, Path repository,
                            BackupVersion version, BackupVersion previousVersion,
                            boolean checked, String errorKey, Object[] errorArguments,
                            BackupCoordinator coordinator) {
        this(parent, worldFolder, repository, version,
            previousVersion == null ? Collections.emptyList()
                : Collections.singletonList(previousVersion),
            checked, errorKey, errorArguments, coordinator);
    }

    public GuiBackupDetails(GuiScreen parent, String worldFolder, Path repository,
                            BackupVersion version, List<BackupVersion> allVersions,
                            boolean checked, String errorKey, Object[] errorArguments,
                            BackupCoordinator coordinator) {
        this.parent = Objects.requireNonNull(parent, "parent");
        this.worldFolder = Objects.requireNonNull(worldFolder, "worldFolder");
        this.repository = repository;
        this.version = Objects.requireNonNull(version, "version");
        this.checked = checked;
        this.errorKey = errorKey;
        this.errorArguments = errorArguments == null ? new Object[0] : errorArguments.clone();
        this.coordinator = Objects.requireNonNull(coordinator, "coordinator");
        this.baselineCandidates = olderBaselineCandidates(allVersions, version);
        this.baselineIndex = 0;
        recomputeDiff();
    }

    private void recomputeDiff() {
        BackupVersion baseline = baselineCandidates.isEmpty()
            ? null : baselineCandidates.get(baselineIndex);
        this.allChanges = VersionDiffSummary.detailedBetween(
            baseline == null ? null : baseline.getManifest(),
            version.getManifest());
        int added = 0;
        int modified = 0;
        int deleted = 0;
        for (VersionDiffSummary.FileChange change : allChanges) {
            if (change.getKind() == VersionDiffSummary.ChangeKind.ADDED) added++;
            else if (change.getKind() == VersionDiffSummary.ChangeKind.MODIFIED) modified++;
            else deleted++;
        }
        this.addedCount = added;
        this.modifiedCount = modified;
        this.deletedCount = deleted;
        this.visibleChanges = VersionDiffSummary.filterChanges(allChanges, activeFilter);
        this.scrollOffset = 0;
    }

    @Override
    public void initGui() {
        screenActive = true;
        buttonList.clear();
        DetailsLayout layout = currentLayout();
        int panelWidth = Math.max(1, layout.right - layout.left);
        int gap = 4;
        int filterBtnWidth = Math.max(1, (panelWidth - 3 * gap) / 4);
        buttonList.add(new GuiButton(FILTER_ALL, layout.left, layout.filterTop,
            filterBtnWidth, 16, ""));
        buttonList.add(new GuiButton(FILTER_ADDED, layout.left + (filterBtnWidth + gap),
            layout.filterTop, filterBtnWidth, 16, ""));
        buttonList.add(new GuiButton(FILTER_MODIFIED, layout.left + 2 * (filterBtnWidth + gap),
            layout.filterTop, filterBtnWidth, 16, ""));
        int fourthX = layout.left + 3 * (filterBtnWidth + gap);
        int fourthW = Math.max(1, layout.right - fourthX);
        buttonList.add(new GuiButton(FILTER_DELETED, fourthX, layout.filterTop,
            fourthW, 16, ""));

        int[] footer = footerButtonBounds(width, layout.left, layout.right);
        buttonList.add(new GuiButton(DEEP_VERIFY, footer[0], layout.footerTop,
            footer[1], 20, I18n.format("gui.worldbackup.details_screen.deep_verify")));
        buttonList.add(new GuiButton(EXPORT_ZIP, footer[2], layout.footerTop,
            footer[3], 20, ProgressDisplayModel.fitText(I18n.format("gui.worldbackup.export_zip"),
                Math.max(1, footer[3] - 6), fontRenderer::getStringWidth)));
        buttonList.add(new GuiButton(BACK, footer[4], layout.footerTop,
            footer[5], 20, I18n.format("gui.worldbackup.details_screen.back")));

        int compareWidth = Math.max(76, Math.min(168, panelWidth / 2 - 12));
        buttonList.add(new GuiButton(COMPARE_BASELINE,
            Math.max(layout.left, layout.right - compareWidth), 4, compareWidth, 18, ""));

        Keyboard.enableRepeatEvents(true);
        refreshFilterLabelsAndButtons();
    }

    @Override
    public void onGuiClosed() {
        Keyboard.enableRepeatEvents(false);
        screenActive = false;
        if (verifyRunning) {
            coordinator.cancelMaintenance(BackupCoordinator.MaintenanceKind.VERIFY);
        }
        super.onGuiClosed();
    }

    @Override
    public void updateScreen() {
        super.updateScreen();
        refreshFilterLabelsAndButtons();
    }

    @Override
    protected void actionPerformed(GuiButton button) throws IOException {
        if (!button.enabled) return;
        if (button.id == BACK) {
            mc.displayGuiScreen(parent);
        } else if (button.id == FILTER_ALL) {
            selectFilter(null);
        } else if (button.id == FILTER_ADDED) {
            selectFilter(VersionDiffSummary.ChangeKind.ADDED);
        } else if (button.id == FILTER_MODIFIED) {
            selectFilter(VersionDiffSummary.ChangeKind.MODIFIED);
        } else if (button.id == FILTER_DELETED) {
            selectFilter(VersionDiffSummary.ChangeKind.DELETED);
        } else if (button.id == COMPARE_BASELINE) {
            stepBaseline(1);
        } else if (button.id == EXPORT_ZIP) {
            if (exportZipEnabled(checked, errorKey, repository,
                    shouldShowVerifyCancel(verifyRunning, coordinator.getActiveMaintenanceKind()),
                    coordinator.isBusy())) {
                mc.displayGuiScreen(new GuiExportZip(this, worldFolder, repository, version, coordinator));
            }
        } else if (button.id == DEEP_VERIFY) {
            if (verifyButtonCancels) {
                if (coordinator.cancelMaintenance(BackupCoordinator.MaintenanceKind.VERIFY)) {
                    externalVerifyCancelRequested = !verifyRunning;
                    auditBannerText = I18n.format("gui.worldbackup.details_screen.verify_cancelling");
                    auditBannerColor = 0xFFCC66;
                }
            } else {
                triggerDeepVerify();
            }
            refreshFilterLabelsAndButtons();
        }
    }

    private void stepBaseline(int delta) {
        if (baselineCandidates.size() <= 1) return;
        baselineIndex = cycleBaselineIndex(baselineIndex, delta, baselineCandidates.size());
        recomputeDiff();
        refreshFilterLabelsAndButtons();
    }

    private void selectFilter(VersionDiffSummary.ChangeKind kind) {
        activeFilter = kind;
        visibleChanges = VersionDiffSummary.filterChanges(allChanges, activeFilter);
        scrollOffset = 0;
        refreshFilterLabelsAndButtons();
    }

    private void triggerDeepVerify() {
        if (repository == null || verifyRunning || coordinator.isBusy()) {
            return;
        }
        verifyRunning = true;
        externalVerifyCancelRequested = false;
        auditBannerText = I18n.format("gui.worldbackup.details_screen.verify_running");
        auditBannerColor = 0xFFCC66;
        boolean accepted = coordinator.requestCancellableMaintenance(
            BackupCoordinator.MaintenanceKind.VERIFY,
            cancellation -> manager.auditIntegrity(repository, worldFolder,
                cancellation, ProgressSink.NONE),
            new BackupCoordinator.MaintenanceCallback<RepositoryIntegrityAuditor.AuditReport>() {
                @Override
                public void succeeded(RepositoryIntegrityAuditor.AuditReport report) {
                    verifyRunning = false;
                    if (!report.isHealthy()) {
                        LOGGER.warn("Deep integrity audit detected damage for world {}: corruptVersions={}, corruptPacks={}",
                            BackupErrorFormatter.sanitizeDisplayText(worldFolder),
                            report.getCorruptVersionIds(), report.getCorruptPacks());
                        if (parent instanceof GuiBackupManager) {
                            ((GuiBackupManager) parent).invalidateValidationSession();
                        }
                        if (report.getCorruptVersionIds().contains(version.getId())) {
                            checked = true;
                            errorKey = "worldbackup.error.archive_corrupt";
                            errorArguments = new Object[0];
                        }
                    }
                    if (!screenActive) return;
                    if (report.isHealthy()) {
                        auditBannerText = I18n.format("gui.worldbackup.details_screen.verify_healthy",
                            report.getHealthyVersions(),
                            report.getVerifiedBlobs(),
                            report.getVerifiedArchives(),
                            BackupManagerHeaderFormatter.formatBytes(report.getTotalBytesHashed()));
                        auditBannerColor = 0x66FF66;
                    } else if (!report.getCorruptPacks().isEmpty()) {
                        auditBannerText = I18n.format("gui.worldbackup.details_screen.verify_corrupt_pack",
                            report.getCorruptVersions(),
                            report.getTotalVisibleVersions(),
                            report.getCorruptPacks().size(),
                            BackupErrorFormatter.sanitizeDisplayText(report.getCorruptPacks().get(0)));
                        auditBannerColor = 0xFF6666;
                    } else {
                        auditBannerText = I18n.format("gui.worldbackup.details_screen.verify_corrupt",
                            report.getCorruptVersions(),
                            report.getTotalVisibleVersions(),
                            report.getCorruptPacks().size());
                        auditBannerColor = 0xFF6666;
                    }
                    refreshFilterLabelsAndButtons();
                }

                @Override
                public void failed(Throwable failure) {
                    verifyRunning = false;
                    if (!screenActive) return;
                    if ("worldbackup.error.cancelled".equals(BackupErrorFormatter.key(failure))) {
                        auditBannerText = I18n.format("gui.worldbackup.details_screen.verify_cancelled");
                        auditBannerColor = 0xFFCC66;
                    } else {
                        auditBannerText = BackupErrorFormatter.format(failure,
                            (k, args) -> I18n.format(k, args));
                        auditBannerColor = 0xFF6666;
                    }
                    refreshFilterLabelsAndButtons();
                }
            });
        if (!accepted) {
            verifyRunning = false;
            auditBannerText = I18n.format("worldbackup.message.busy");
            auditBannerColor = 0xFFCC66;
        }
        refreshFilterLabelsAndButtons();
    }

    @Override
    public void handleMouseInput() throws IOException {
        super.handleMouseInput();
        int wheel = Mouse.getEventDWheel();
        if (wheel != 0) {
            DetailsLayout layout = currentLayout();
            scrollOffset = nextScrollOffsetFromWheel(
                scrollOffset, wheel, visibleChanges.size(), layout.visibleRows);
        }
    }

    @Override
    protected void keyTyped(char typedChar, int keyCode) throws IOException {
        DetailsLayout layout = currentLayout();
        if (keyCode == Keyboard.KEY_ESCAPE) {
            mc.displayGuiScreen(parent);
            return;
        }
        if (keyCode == Keyboard.KEY_UP) {
            scrollOffset = clampScrollOffset(scrollOffset - 1, visibleChanges.size(), layout.visibleRows);
            return;
        }
        if (keyCode == Keyboard.KEY_DOWN) {
            scrollOffset = clampScrollOffset(scrollOffset + 1, visibleChanges.size(), layout.visibleRows);
            return;
        }
        if (keyCode == Keyboard.KEY_PRIOR) {
            scrollOffset = clampScrollOffset(scrollOffset - layout.visibleRows,
                visibleChanges.size(), layout.visibleRows);
            return;
        }
        if (keyCode == Keyboard.KEY_NEXT) {
            scrollOffset = clampScrollOffset(scrollOffset + layout.visibleRows,
                visibleChanges.size(), layout.visibleRows);
            return;
        }
        if (keyCode == Keyboard.KEY_HOME) {
            scrollOffset = 0;
            return;
        }
        if (keyCode == Keyboard.KEY_END) {
            scrollOffset = clampScrollOffset(Integer.MAX_VALUE,
                visibleChanges.size(), layout.visibleRows);
            return;
        }
        if (keyCode == Keyboard.KEY_LEFT) {
            stepBaseline(-1);
            return;
        }
        if (keyCode == Keyboard.KEY_RIGHT) {
            stepBaseline(1);
            return;
        }
        super.keyTyped(typedChar, keyCode);
    }

    @Override
    public void drawScreen(int mouseX, int mouseY, float partialTicks) {
        drawDefaultBackground();
        DetailsLayout layout = currentLayout();
        scrollOffset = clampScrollOffset(scrollOffset, visibleChanges.size(), layout.visibleRows);
        int maxTextWidth = Math.max(1, layout.right - layout.left);

        String rawTitle = I18n.format("gui.worldbackup.details_screen.title");
        GuiButton compareBtn = find(COMPARE_BASELINE);
        int titleRightLimit = compareBtn.visible ? compareBtn.x - 6 : width - 8;
        int titleWidth = fontRenderer.getStringWidth(rawTitle);
        if ((width + titleWidth) / 2 <= titleRightLimit) {
            drawCenteredString(fontRenderer, rawTitle, width / 2, 9, 0xFFFFFF);
        } else if (titleRightLimit > layout.left + 8) {
            fontRenderer.drawStringWithShadow(
                ProgressDisplayModel.fitText(rawTitle, titleRightLimit - layout.left,
                    fontRenderer::getStringWidth),
                layout.left, 9, 0xFFFFFF);
        }

        // Metadata header lines (compactly fitted)
        int lineStep = fontRenderer.FONT_HEIGHT + 2;
        String safeLabel = sanitizeDisplay(version.getLabel());
        String labelSegment = safeLabel.isEmpty() ? "" : " · " + safeLabel;
        String pinnedSegment = version.isPinned()
            ? " " + I18n.format("gui.worldbackup.pinned_marker") : "";
        String line1 = dateFormat.format(new Date(version.getCreatedAt()))
            + labelSegment + pinnedSegment + " · "
            + I18n.format("worldbackup.trigger." + version.getTrigger().name().toLowerCase(Locale.ROOT))
            + " / " + I18n.format("worldbackup.mode." + version.getMode().name().toLowerCase(Locale.ROOT));
        fontRenderer.drawStringWithShadow(
            ProgressDisplayModel.fitText(line1, maxTextWidth, fontRenderer::getStringWidth),
            layout.left, layout.headerTop, 0xFFFFFF);

        String formatLabel = I18n.format(version.isCas()
            ? "gui.worldbackup.details_screen.format_cas"
            : "gui.worldbackup.details_screen.format_legacy");
        String chainPart = (!version.isCas() && version.getParentId() != null)
            ? " · " + I18n.format("gui.worldbackup.details_screen.meta_chain",
                BackupErrorFormatter.sanitizeDisplayText(version.getParentId()),
                version.getBaseId() == null ? "-"
                    : BackupErrorFormatter.sanitizeDisplayText(version.getBaseId()))
            : "";
        String line2 = I18n.format("gui.worldbackup.details_screen.meta_storage",
            formatLabel,
            BackupManagerHeaderFormatter.formatBytes(version.getOriginalBytes()),
            BackupManagerHeaderFormatter.formatBytes(version.getArchiveBytes()),
            String.format(Locale.ROOT, "%.1f", version.getDurationMillis() / 1000.0D)) + chainPart;
        fontRenderer.drawStringWithShadow(
            ProgressDisplayModel.fitText(line2, maxTextWidth, fontRenderer::getStringWidth),
            layout.left, layout.headerTop + lineStep, 0xBBBBBB);

        String semHash = version.getSemanticHash();
        String idHashSegment = " · ID " + sanitizeDisplay(version.getId())
            + ((semHash == null || semHash.isEmpty())
                ? ""
                : " · " + I18n.format("gui.worldbackup.details_screen.meta_hash",
                    shortHash(semHash)));
        String stateText = !checked
            ? I18n.format("gui.worldbackup.status.validating")
            : errorKey == null
                ? I18n.format("gui.worldbackup.status.recoverable")
                : I18n.format("gui.worldbackup.status.unrecoverable",
                    BackupErrorFormatter.format(errorKey, errorArguments,
                        (k, args) -> I18n.format(k, args)));
        int stateColor = !checked ? 0xFFCC66 : errorKey == null ? 0x66FF66 : 0xFF6666;
        if (layout.headerTop + 2 * lineStep + fontRenderer.FONT_HEIGHT <= layout.filterTop - 2) {
            fontRenderer.drawStringWithShadow(
                ProgressDisplayModel.fitText(stateText + idHashSegment, maxTextWidth, fontRenderer::getStringWidth),
                layout.left, layout.headerTop + 2 * lineStep, stateColor);
        }

        // File change list panel
        drawRect(layout.left, layout.listTop, layout.right, layout.listBottom, 0x88202020);
        if (visibleChanges.isEmpty()) {
            String emptyKey = allChanges.isEmpty()
                ? "gui.worldbackup.details_screen.no_changes"
                : "gui.worldbackup.details_screen.no_filter_matches";
            int midY = layout.listTop + Math.max(2,
                (layout.listBottom - layout.listTop - fontRenderer.FONT_HEIGHT) / 2);
            drawCenteredString(fontRenderer, I18n.format(emptyKey), width / 2, midY, 0xAAAAAA);
        } else {
            boolean hasScrollbar = visibleChanges.size() > layout.visibleRows;
            int contentRight = hasScrollbar ? layout.right - 8 : layout.right - 4;
            int end = Math.min(visibleChanges.size(), scrollOffset + layout.visibleRows);
            for (int i = scrollOffset; i < end; i++) {
                VersionDiffSummary.FileChange change = visibleChanges.get(i);
                int rowIndex = i - scrollOffset;
                int rowTop = layout.listTop + rowIndex * layout.rowHeight;
                if ((rowIndex & 1) == 1) {
                    drawRect(layout.left + 1, rowTop, contentRight + 2,
                        rowTop + layout.rowHeight, 0x22FFFFFF);
                }
                String tag;
                int tagColor;
                if (change.getKind() == VersionDiffSummary.ChangeKind.ADDED) {
                    tag = "+";
                    tagColor = 0x66FF66;
                } else if (change.getKind() == VersionDiffSummary.ChangeKind.MODIFIED) {
                    tag = "~";
                    tagColor = 0xFFCC66;
                } else {
                    tag = "-";
                    tagColor = 0xFF6666;
                }
                int textY = rowTop + Math.max(1, (layout.rowHeight - fontRenderer.FONT_HEIGHT) / 2);
                fontRenderer.drawString(tag, layout.left + 4, textY, tagColor);

                String sizeText = change.getKind() == VersionDiffSummary.ChangeKind.MODIFIED
                    ? formatSignedBytes(change.getSizeDelta())
                    : (change.getKind() == VersionDiffSummary.ChangeKind.ADDED ? "+" : "-")
                        + BackupManagerHeaderFormatter.formatBytes(
                            change.getKind() == VersionDiffSummary.ChangeKind.ADDED
                                ? change.getCurrentBytes() : change.getPreviousBytes());
                int sizeWidth = fontRenderer.getStringWidth(sizeText);
                int pathLeft = layout.left + 14;
                int pathMaxWidth = Math.max(1, contentRight - sizeWidth - pathLeft - 6);
                String fittedPath = ProgressDisplayModel.fitText(
                    BackupErrorFormatter.sanitizePathText(change.getPath()),
                    pathMaxWidth, fontRenderer::getStringWidth);
                fontRenderer.drawString(fittedPath, pathLeft, textY, 0xEEEEEE);
                fontRenderer.drawString(sizeText, contentRight - sizeWidth, textY, tagColor);
            }
            if (hasScrollbar) {
                int trackTop = layout.listTop + 2;
                int trackHeight = Math.max(1, (layout.listBottom - layout.listTop) - 4);
                int thumbHeight = Math.max(10,
                    (int) ((long) trackHeight * layout.visibleRows / visibleChanges.size()));
                int maxScroll = Math.max(1, visibleChanges.size() - layout.visibleRows);
                int thumbTop = trackTop
                    + (int) ((long) (trackHeight - thumbHeight) * scrollOffset / maxScroll);
                drawRect(layout.right - 5, trackTop, layout.right - 2,
                    trackTop + trackHeight, 0x44FFFFFF);
                drawRect(layout.right - 5, thumbTop, layout.right - 2,
                    thumbTop + thumbHeight, 0xCCFFFFFF);
            }
        }

        if (auditBannerText != null && layout.statusTop + fontRenderer.FONT_HEIGHT <= layout.footerTop - 2) {
            drawCenteredString(fontRenderer,
                ProgressDisplayModel.fitText(auditBannerText, maxTextWidth, fontRenderer::getStringWidth),
                width / 2, layout.statusTop, auditBannerColor);
        }

        refreshFilterLabelsAndButtons();
        super.drawScreen(mouseX, mouseY, partialTicks);
    }

    private void refreshFilterLabelsAndButtons() {
        setFilterButton(FILTER_ALL, activeFilter == null,
            I18n.format("gui.worldbackup.details_screen.filter_all", allChanges.size()));
        setFilterButton(FILTER_ADDED, activeFilter == VersionDiffSummary.ChangeKind.ADDED,
            I18n.format("gui.worldbackup.details_screen.filter_added", addedCount));
        setFilterButton(FILTER_MODIFIED, activeFilter == VersionDiffSummary.ChangeKind.MODIFIED,
            I18n.format("gui.worldbackup.details_screen.filter_modified", modifiedCount));
        setFilterButton(FILTER_DELETED, activeFilter == VersionDiffSummary.ChangeKind.DELETED,
            I18n.format("gui.worldbackup.details_screen.filter_deleted", deletedCount));
        GuiButton verifyBtn = find(DEEP_VERIFY);
        boolean cancelVerify = shouldShowVerifyCancel(verifyRunning,
            coordinator.getActiveMaintenanceKind());
        verifyButtonCancels = cancelVerify;
        if (!cancelVerify && externalVerifyCancelRequested) {
            externalVerifyCancelRequested = false;
            auditBannerText = null;
        }
        verifyBtn.enabled = cancelVerify || (repository != null && !coordinator.isBusy());
        verifyBtn.displayString = ProgressDisplayModel.fitText(
            I18n.format(cancelVerify
                ? "gui.worldbackup.details_screen.cancel_verify"
                : "gui.worldbackup.details_screen.deep_verify"),
            Math.max(1, verifyBtn.width - 6), fontRenderer::getStringWidth);

        GuiButton exportBtn = find(EXPORT_ZIP);
        exportBtn.enabled = exportZipEnabled(checked, errorKey, repository, cancelVerify,
            coordinator.isBusy());
        exportBtn.displayString = ProgressDisplayModel.fitText(
            I18n.format("gui.worldbackup.export_zip"),
            Math.max(1, exportBtn.width - 6), fontRenderer::getStringWidth);

        GuiButton compareBtn = find(COMPARE_BASELINE);
        compareBtn.visible = baselineCandidates.size() > 1;
        compareBtn.enabled = compareBtn.visible;
        if (compareBtn.visible) {
            BackupVersion baseline = baselineCandidates.get(baselineIndex);
            String label;
            if (baseline == null) {
                label = I18n.format("gui.worldbackup.details_screen.compare_initial");
            } else if (baselineIndex == 0) {
                label = I18n.format("gui.worldbackup.details_screen.compare_prev");
            } else {
                String safeBaseLabel = sanitizeDisplay(baseline.getLabel());
                String tag = !safeBaseLabel.isEmpty()
                    ? safeBaseLabel
                    : formatCompareTimestamp(baseline.getCreatedAt(), ZoneId.systemDefault());
                label = I18n.format("gui.worldbackup.details_screen.compare_version", tag);
            }
            compareBtn.displayString = ProgressDisplayModel.fitText(
                label, Math.max(1, compareBtn.width - 6), fontRenderer::getStringWidth);
        }
    }

    private void setFilterButton(int id, boolean active, String rawLabel) {
        GuiButton btn = find(id);
        String text = active ? "[" + rawLabel + "]" : rawLabel;
        btn.displayString = ProgressDisplayModel.fitText(
            text, Math.max(1, btn.width - 6), fontRenderer::getStringWidth);
    }

    private GuiButton find(int id) {
        for (GuiButton button : buttonList) {
            if (button.id == id) return button;
        }
        throw new IllegalStateException("missing button " + id);
    }

    private DetailsLayout currentLayout() {
        return computeLayout(width, height, fontRenderer == null ? 9 : fontRenderer.FONT_HEIGHT);
    }

    static boolean exportZipEnabled(boolean checked, String errorKey, Path repository,
                                    boolean verifyRunning, boolean busy) {
        return checked && errorKey == null && repository != null && !verifyRunning && !busy;
    }

    static boolean shouldShowVerifyCancel(boolean localVerifyRunning,
                                          BackupCoordinator.MaintenanceKind activeKind) {
        return localVerifyRunning || activeKind == BackupCoordinator.MaintenanceKind.VERIFY;
    }

    static String sanitizeDisplay(String raw) {
        return BackupErrorFormatter.sanitizeDisplayText(raw);
    }

    static int[] footerButtonBounds(int width, int left, int right) {
        int gap = 4;
        int panelWidth = Math.max(1, right - left);
        int btnWidth = Math.max(1, Math.min(132, (panelWidth - 2 * gap) / 3));
        int totalWidth = 3 * btnWidth + 2 * gap;
        int startX = Math.max(left, (width - totalWidth) / 2);
        int thirdX = startX + 2 * (btnWidth + gap);
        int thirdW = Math.max(1, Math.min(btnWidth, right - thirdX));
        return new int[] { startX, btnWidth, startX + btnWidth + gap, btnWidth, thirdX, thirdW };
    }

    static DetailsLayout computeLayout(int width, int height, int fontHeight) {
        int fh = Math.max(1, fontHeight);
        int margin = Math.max(8, (width - Math.min(460, Math.max(120, width - 16))) / 2);
        int left = margin;
        int right = Math.max(left + 1, width - margin);
        int headerTop = 24;
        int lineStep = fh + 2;
        int headerLines = height >= 220 ? 3 : 2;
        int filterTop = headerTop + headerLines * lineStep + 2;
        int listTop = filterTop + 18;
        int footerTop = Math.max(listTop + fh + 16, height - 26);
        int statusTop = footerTop - fh - 4;
        int listBottom = Math.max(listTop + fh + 4, statusTop - 3);
        int rowHeight = fh + 4;
        int visibleRows = Math.max(1, (listBottom - listTop) / rowHeight);
        return new DetailsLayout(left, right, headerTop, filterTop, listTop, listBottom,
            rowHeight, visibleRows, statusTop, footerTop);
    }

    static int clampScrollOffset(int offset, int totalItems, int visibleRows) {
        int max = Math.max(0, totalItems - Math.max(1, visibleRows));
        if (offset < 0) return 0;
        return Math.min(offset, max);
    }

    static int nextScrollOffsetFromWheel(int currentOffset, int wheelDelta,
                                         int totalItems, int visibleRows) {
        if (wheelDelta == 0) {
            return clampScrollOffset(currentOffset, totalItems, visibleRows);
        }
        int step = wheelDelta > 0 ? -3 : 3;
        return clampScrollOffset(currentOffset + step, totalItems, visibleRows);
    }

    static String formatSignedBytes(long delta) {
        if (delta == 0L) return "0 B";
        long abs = delta == Long.MIN_VALUE ? Long.MAX_VALUE : Math.abs(delta);
        return (delta > 0L ? "+" : "-") + BackupManagerHeaderFormatter.formatBytes(abs);
    }

    static List<BackupVersion> olderBaselineCandidates(List<BackupVersion> allVersions,
                                                       BackupVersion target) {
        List<BackupVersion> older = new ArrayList<>();
        if (allVersions != null && target != null) {
            for (BackupVersion candidate : allVersions) {
                if (candidate == null || candidate.getId().equals(target.getId())) {
                    continue;
                }
                // Match BackupListState ordering (createdAt desc, then id asc):
                // candidates after target in that order are strictly older.
                boolean strictlyOlder = candidate.getCreatedAt() < target.getCreatedAt()
                    || (candidate.getCreatedAt() == target.getCreatedAt()
                        && candidate.getId().compareTo(target.getId()) > 0);
                if (strictlyOlder) {
                    older.add(candidate);
                }
            }
            older.sort((a, b) -> {
                int byTime = Long.compare(b.getCreatedAt(), a.getCreatedAt());
                return byTime != 0 ? byTime : a.getId().compareTo(b.getId());
            });
        }
        older.add(null); // Initial baseline (all files) always available as final choice
        return Collections.unmodifiableList(older);
    }

    static int cycleBaselineIndex(int currentIndex, int delta, int candidateCount) {
        if (candidateCount <= 1) return 0;
        int next = (currentIndex + delta) % candidateCount;
        return next < 0 ? next + candidateCount : next;
    }

    static String formatCompareTimestamp(long createdAtMillis, ZoneId zone) {
        return COMPARE_TIMESTAMP.format(Instant.ofEpochMilli(createdAtMillis).atZone(
            zone == null ? ZoneId.systemDefault() : zone));
    }

    static String shortHash(String sha256) {
        if (sha256 == null || sha256.trim().isEmpty()) return "-";
        String trimmed = sha256.trim();
        return trimmed.length() <= 12 ? trimmed : trimmed.substring(0, 12);
    }

    static final class DetailsLayout {
        final int left;
        final int right;
        final int headerTop;
        final int filterTop;
        final int listTop;
        final int listBottom;
        final int rowHeight;
        final int visibleRows;
        final int statusTop;
        final int footerTop;

        DetailsLayout(int left, int right, int headerTop, int filterTop,
                      int listTop, int listBottom, int rowHeight, int visibleRows,
                      int statusTop, int footerTop) {
            this.left = left;
            this.right = right;
            this.headerTop = headerTop;
            this.filterTop = filterTop;
            this.listTop = listTop;
            this.listBottom = listBottom;
            this.rowHeight = rowHeight;
            this.visibleRows = visibleRows;
            this.statusTop = statusTop;
            this.footerTop = footerTop;
        }
    }
}
