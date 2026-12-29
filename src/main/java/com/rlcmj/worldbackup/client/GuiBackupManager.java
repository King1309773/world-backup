package com.rlcmj.worldbackup.client;

import com.rlcmj.worldbackup.config.ConfigSnapshot;
import com.rlcmj.worldbackup.config.WorldBackupConfig;
import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupCatalog;
import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.BackupVersion;
import com.rlcmj.worldbackup.core.PortablePaths;
import com.rlcmj.worldbackup.core.VersionDiffSummary;
import com.rlcmj.worldbackup.progress.ProgressSink;
import com.rlcmj.worldbackup.runtime.BackupCoordinator;
import com.rlcmj.worldbackup.storage.BackupManagerService;
import com.rlcmj.worldbackup.storage.RestoreStagingStore;
import com.rlcmj.worldbackup.storage.SafetyCopyStore;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.GuiTextField;
import net.minecraft.client.gui.GuiYesNo;
import net.minecraft.client.gui.GuiYesNoCallback;
import net.minecraft.client.resources.I18n;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.lwjgl.input.Keyboard;
import org.lwjgl.input.Mouse;

import java.io.IOException;
import java.nio.file.Path;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@SideOnly(Side.CLIENT)
public final class GuiBackupManager extends GuiScreen implements GuiYesNoCallback {
    private static final Logger LOGGER = LogManager.getLogger("World Backup");
    private static final int RESTORE = 1;
    private static final int DELETE = 2;
    private static final int SAFETY = 3;
    private static final int DONE = 4;
    private static final int PREVIOUS = 5;
    private static final int NEXT = 6;
    private static final int RESTORE_COPY = 7;
    private static final int EDIT = 8;
    private static final int ERROR_DETAILS = 9;
    private static final int CLEAN_STAGING = 10;
    private static final int OPEN_FOLDER = 11;
    private static final int COMPACT_SPACE = 12;
    private static final int EXPORT_ZIP = 13;
    private static final int FILTER_PINNED = 14;
    private static final int MIGRATE_CAS = 15;
    private static final int DETAILS = 16;
    private static final int RESTORE_SAFETY = 17;
    private static final int CONFIRM_BACKUP_DELETE = 20;
    private static final long DOUBLE_CLICK_MILLIS = 350L;
    private static final int CONFIRM_SAFETY_DELETE = 21;
    private static final int CONFIRM_STAGING_CLEANUP = 22;
    private static final int CONFIRM_MIGRATE_CAS = 23;
    private static final int CONFIRM_SAFETY_RESTORE = 24;
    // One serialized daemon for the client process. Screens cancel their Future on
    // close/reload; resizing the active screen only lays it out again.
    private static final ExecutorService VALIDATION_EXECUTOR =
        Executors.newSingleThreadExecutor(command -> {
            Thread thread = new Thread(command, "World Backup UI Validation");
            thread.setDaemon(true);
            return thread;
        });

    private final GuiScreen parent;
    private final String worldFolder;
    private final BackupCoordinator coordinator;
    private final BackupManagerService manager = new BackupManagerService();
    private final BackupManagerListLoader listLoader = new BackupManagerListLoader();
    private final SafetyCopyStore safetyStore = new SafetyCopyStore();
    private final RestoreStagingStore stagingStore = new RestoreStagingStore();
    private final DateFormat entryDateFormat = DateFormat.getDateTimeInstance(
        DateFormat.MEDIUM, DateFormat.MEDIUM, Locale.getDefault());
    private final BackupManagerLoadController<BackupListState> loadController =
        new BackupManagerLoadController<>(VALIDATION_EXECUTOR,
            command -> { mc.addScheduledTask(command); });
    private BackupListState listState;
    private Path repository;
    private final BackupManagerViewState viewState = new BackupManagerViewState();
    private boolean safetyMode;
    private boolean catalogIdentityValidated;
    private final StatusState status = new StatusState();
    private boolean screenActive;
    private boolean loadSessionActive;
    private boolean sessionFailed;
    private BackupManagerListLoader.Session backupSession;
    private GuiRestoreConfirm pendingConfirmation;
    private boolean keepSessionOnClose;
    private boolean resumeOnReturn;
    private boolean returningToSaveMetadata;
    private String restoreAdvice;
    private GuiTextField searchField;
    private String searchQuery = "";
    private boolean pinnedOnly;
    private List<BackupVersion> filteredVersions = Collections.emptyList();
    private boolean hasLegacyVersions;
    private boolean compactButtonCancels;
    private boolean migrateButtonCancels;
    private int lastClickedIndex = -1;
    private long lastClickedMillis;

    public GuiBackupManager(GuiScreen parent, String worldFolder,
                            BackupCoordinator coordinator) {
        this.parent = parent;
        this.worldFolder = worldFolder;
        this.coordinator = coordinator;
    }

    @Override public void initGui() {
        boolean newlyActive = viewState.activate();
        screenActive = true;
        buttonList.clear();
        int gap = 4;
        int buttonWidth = Math.max(1, Math.min(132, (width - 16 - 2 * gap) / 3));
        int left = (width - 3 * buttonWidth - 2 * gap) / 2;
        int second = left + buttonWidth + gap;
        int third = second + buttonWidth + gap;
        int firstY = height - 52;
        buttonList.add(new GuiButton(RESTORE, left, firstY, buttonWidth, 20,
            I18n.format("gui.worldbackup.restore")));
        buttonList.add(new GuiButton(RESTORE_COPY, second, firstY, buttonWidth, 20,
            I18n.format("gui.worldbackup.restore_copy")));
        buttonList.add(new GuiButton(EDIT, third, firstY, buttonWidth, 20,
            I18n.format("gui.worldbackup.edit_backup")));
        int safetyRowWidth = 3 * buttonWidth + 2 * gap;
        int safetyHalf = Math.max(1, (safetyRowWidth - gap) / 2);
        buttonList.add(new GuiButton(RESTORE_SAFETY, left, firstY, safetyHalf, 20,
            ProgressDisplayModel.fitText(I18n.format("gui.worldbackup.restore_safety"),
                Math.max(1, safetyHalf - 6), fontRenderer::getStringWidth)));
        int cleanW = Math.max(1, safetyRowWidth - safetyHalf - gap);
        buttonList.add(new GuiButton(CLEAN_STAGING, left + safetyHalf + gap, firstY, cleanW, 20,
            I18n.format("gui.worldbackup.clean_staging", 0)));
        int secondY = height - 28;
        buttonList.add(new GuiButton(DELETE, left, secondY, buttonWidth, 20,
            I18n.format(safetyMode ? "gui.worldbackup.delete_safety" : "gui.worldbackup.delete")));
        buttonList.add(new GuiButton(SAFETY, second, secondY, buttonWidth, 20,
            safetyMode ? I18n.format("gui.worldbackup.backups")
                : I18n.format("gui.worldbackup.safety_copies")));
        buttonList.add(new GuiButton(DONE, third, secondY, buttonWidth, 20,
            I18n.format("gui.worldbackup.done")));
        int pagerY = firstFooterTop();
        buttonList.add(new GuiButton(PREVIOUS, width / 2 - 45, pagerY, 40, 20, "<"));
        buttonList.add(new GuiButton(NEXT, width / 2 + 5, pagerY, 40, 20, ">"));
        int detailsX = width / 2 + 49;
        int detailsWidth = Math.max(1, Math.min(buttonWidth, width - detailsX - 8));
        buttonList.add(new GuiButton(ERROR_DETAILS, detailsX, pagerY, detailsWidth, 20,
            ProgressDisplayModel.fitText(I18n.format("gui.worldbackup.error_details"),
                Math.max(1, detailsWidth - 6), fontRenderer::getStringWidth)));
        buttonList.add(new GuiButton(EXPORT_ZIP, detailsX, pagerY, detailsWidth, 20,
            ProgressDisplayModel.fitText(I18n.format("gui.worldbackup.export_zip"),
                Math.max(1, detailsWidth - 6), fontRenderer::getStringWidth)));
        int compactLeft = contentLeft();
        int compactAvail = (width / 2 - 49) - compactLeft;
        int compactWidth = Math.max(1, Math.min(buttonWidth, compactAvail));
        buttonList.add(new GuiButton(COMPACT_SPACE, compactLeft, pagerY, compactWidth, 20,
            ProgressDisplayModel.fitText(I18n.format("gui.worldbackup.compact_space"),
                Math.max(1, compactWidth - 6), fontRenderer::getStringWidth)));
        buttonList.add(new GuiButton(MIGRATE_CAS, compactLeft, pagerY, compactWidth, 20,
            ProgressDisplayModel.fitText(I18n.format("gui.worldbackup.migrate_cas"),
                Math.max(1, compactWidth - 6), fontRenderer::getStringWidth)));
        int openDesired = fontRenderer.getStringWidth(I18n.format("gui.worldbackup.open_folder")) + 12;
        int openWidth = Math.max(1, Math.min(Math.max(56, openDesired), Math.max(44, width / 4)));
        buttonList.add(new GuiButton(OPEN_FOLDER, Math.max(4, width - openWidth - 8), 4, openWidth, 18,
            ProgressDisplayModel.fitText(I18n.format("gui.worldbackup.open_folder"),
                Math.max(1, openWidth - 6), fontRenderer::getStringWidth)));
        int detailsTopDesired = fontRenderer.getStringWidth(I18n.format("gui.worldbackup.details_button")) + 12;
        int detailsTopWidth = Math.max(1, Math.min(Math.max(48, detailsTopDesired), Math.max(44, width / 5)));
        buttonList.add(new GuiButton(DETAILS, 8, 4, detailsTopWidth, 18,
            ProgressDisplayModel.fitText(I18n.format("gui.worldbackup.details_button"),
                Math.max(1, detailsTopWidth - 6), fontRenderer::getStringWidth)));
        int filterLeft = contentLeft();
        int filterRight = contentRight();
        int filterPinWidth = Math.max(56, Math.min(92, (filterRight - filterLeft) / 3));
        int searchWidth = Math.max(1, (filterRight - filterLeft) - filterPinWidth - 4);
        int filterY = Math.max(24, layout().filterTop);
        searchField = new GuiTextField(100, fontRenderer, filterLeft, filterY, searchWidth, 16);
        searchField.setMaxStringLength(80);
        searchField.setText(searchQuery);
        buttonList.add(new GuiButton(FILTER_PINNED, filterLeft + searchWidth + 4, filterY,
            filterPinWidth, 16, ""));
        Keyboard.enableRepeatEvents(true);
        if (newlyActive) {
            if (returningToSaveMetadata) {
                returningToSaveMetadata = false;
                beginMaintenance("gui.worldbackup.status.saving_metadata");
            } else {
                BackupManagerListLoader.Session resume = resumeOnReturn ? backupSession : null;
                resumeOnReturn = false;
                pendingConfirmation = null;
                startLoad(repository != null, null, new Object[0], resume);
            }
        }
        updateButtons();
    }

    public void reload() {
        startLoad(false, null, new Object[0]);
    }

    private void startLoad(boolean preserveView, String completedStatus,
                           Object[] completedArguments) {
        startLoad(preserveView, completedStatus, completedArguments, null);
    }

    private void startLoad(boolean preserveView, String completedStatus,
                           Object[] completedArguments, BackupManagerListLoader.Session resume) {
        stopValidation();
        viewState.beginLoad(preserveView);
        listState = null;
        status.status("gui.worldbackup.status.loading", new Object[0]);
        catalogIdentityValidated = false;
        sessionFailed = false;
        loadSessionActive = true;
        final boolean requestedSafetyMode = safetyMode;
        final BackupManagerListLoader.Session requestedSession = requestedSafetyMode ? null
            : resume != null ? resume : new BackupManagerListLoader.Session();
        backupSession = requestedSession;
        final Path game = mc.gameDir.toPath();
        loadController.startStreaming((cancellation, progress, updated) -> {
                Path loadedRepository = ConfigSnapshot.resolveBackupRoot(game)
                    .resolve(worldFolder);
                if (requestedSafetyMode) {
                    List<Path> copies = safetyStore.list(game, worldFolder, cancellation, progress);
                    int stagingEntries = stagingStore.list(game, cancellation).size();
                    updated.accept(BackupListState.safety(loadedRepository, copies, stagingEntries));
                    java.util.Map<String, Long> copySizes = safetyStore.measureSizes(
                        game, worldFolder, copies, cancellation,
                        partialSizes -> updated.accept(BackupListState.safety(
                            loadedRepository, copies, stagingEntries, partialSizes)));
                    return BackupListState.safety(loadedRepository, copies, stagingEntries, copySizes);
                }
                return listLoader.loadBackups(loadedRepository, worldFolder,
                    cancellation, progress, updated, requestedSession);
            }, result -> {
                if (!screenActive || !loadSessionActive || requestedSafetyMode != safetyMode) return;
                acceptState(result);
                status.status(null, new Object[0]);
                updateButtons();
            }, new BackupManagerLoadController.Completion<BackupListState>() {
                @Override public void succeeded(BackupListState result) {
                    if (!screenActive || requestedSafetyMode != safetyMode) return;
                    acceptState(result);
                    status.status(completedStatus, completedArguments);
                    updateButtons();
                }

                @Override public void failed(Throwable failure) {
                    if (!screenActive || requestedSafetyMode != safetyMode) return;
                    sessionFailed = true;
                    backupSession = null;
                    status.status(BackupErrorFormatter.key(failure), BackupErrorFormatter.arguments(failure));
                    updateButtons();
                }
            });
        updateButtons();
    }

    private void stopValidation() {
        loadSessionActive = false;
        loadController.cancel();
    }

    private void acceptState(BackupListState result) {
        listState = result;
        repository = result.getRepository();
        catalogIdentityValidated = !result.isSafetyMode();
        hasLegacyVersions = result.hasLegacyVersions();
        if (result.isSafetyMode()) {
            filteredVersions = Collections.emptyList();
            List<String> ids = new ArrayList<>();
            for (Path copy : result.getSafetyCopies()) ids.add(copy.toString());
            viewState.acceptItems(ids, visibleRows());
        } else {
            refreshFilteredVersions();
        }
    }

    private void refreshFilteredVersions() {
        if (listState == null || listState.isSafetyMode()) {
            filteredVersions = Collections.emptyList();
            return;
        }
        filteredVersions = BackupManagerFilter.filter(listState.getVersions(), searchQuery,
            pinnedOnly, this::extraSearchText);
        List<String> ids = new ArrayList<>(filteredVersions.size());
        for (BackupVersion version : filteredVersions) {
            ids.add(version.getId());
        }
        viewState.acceptItems(ids, visibleRows());
    }

    private String extraSearchText(BackupVersion version) {
        return entryDateFormat.format(new Date(version.getCreatedAt())) + " "
            + I18n.format("worldbackup.trigger." + version.getTrigger().name().toLowerCase(Locale.ROOT)) + " "
            + I18n.format("worldbackup.mode." + version.getMode().name().toLowerCase(Locale.ROOT));
    }

    @Override public void onGuiClosed() {
        Keyboard.enableRepeatEvents(false);
        screenActive = false;
        lastClickedIndex = -1;
        viewState.deactivate();
        stopValidation();
        if (pendingConfirmation == null && !keepSessionOnClose) backupSession = null;
        keepSessionOnClose = false;
        super.onGuiClosed();
    }

    void invalidateValidationSession() {
        backupSession = null;
        resumeOnReturn = false;
    }

    @Override public void updateScreen() {
        if (searchField != null) searchField.updateCursorCounter();
        if (screenActive) loadController.retryPendingPublication();
        updateButtons();
    }

    private void updateButtons() {
        viewState.reconcile(itemCount(), visibleRows());
        BackupVersion entry = selectedVersion();
        if (backupSession != null) {
            backupSession.prefer(entry == null || listState.isChecked(entry.getId())
                ? null : entry.getId());
        }
        boolean worldClosed = mc != null && mc.world == null
            && mc.getIntegratedServer() == null;
        find(RESTORE).visible = !safetyMode;
        find(RESTORE).enabled = screenActive && loadSessionActive && !safetyMode && entry != null
            && backupRestoreEnabled(listState.isRecoverable(entry.getId()), catalogIdentityValidated,
                sessionFailed, worldClosed, coordinator.isBusy());
        find(RESTORE_COPY).visible = !safetyMode;
        find(RESTORE_COPY).enabled = find(RESTORE).enabled;
        find(EDIT).visible = !safetyMode;
        GuiButton restoreSafety = find(RESTORE_SAFETY);
        restoreSafety.visible = safetyMode;
        String selectedSafetyName = safetyMode && viewState.getSelection() >= 0
            && listState != null && viewState.getSelection() < listState.getSafetyCopies().size()
                ? listState.getSafetyCopies().get(viewState.getSelection()).getFileName().toString()
                : null;
        boolean safetyUnreadable = selectedSafetyName != null
            && listState.isSafetyCopyUnreadable(selectedSafetyName);
        restoreSafety.enabled = safetyRestoreEnabled(screenActive, loadSessionActive, safetyMode,
            loadController.isLoaded(),
            selectedSafetyName != null && !safetyUnreadable,
            worldClosed, coordinator.isBusy());
        restoreSafety.displayString = ProgressDisplayModel.fitText(
            I18n.format("gui.worldbackup.restore_safety"),
            Math.max(1, restoreSafety.width - 6), fontRenderer::getStringWidth);
        GuiButton cleanStaging = find(CLEAN_STAGING);
        int stagingCount = listState != null ? listState.getStagingCount() : 0;
        cleanStaging.visible = safetyMode;
        cleanStaging.enabled = screenActive && loadSessionActive && safetyMode
            && loadController.isLoaded() && stagingCount > 0 && !coordinator.isBusy();
        cleanStaging.displayString = fontRenderer.trimStringToWidth(
            I18n.format("gui.worldbackup.clean_staging", stagingCount),
            Math.max(1, cleanStaging.width - 6));
        boolean canManage = screenActive && loadSessionActive && !safetyMode && !sessionFailed
            && backupDestructiveEnabled(entry != null, catalogIdentityValidated,
                coordinator.isBusy(), loadController.isLoaded());
        find(EDIT).enabled = canManage && entry.canEditMetadata();
        GuiButton errorDetails = find(ERROR_DETAILS);
        errorDetails.visible = hasDiagnostic(entry);
        errorDetails.enabled = errorDetails.visible && !coordinator.isBusy();
        GuiButton exportZip = find(EXPORT_ZIP);
        boolean hasSafetySelection = selectedSafetyName != null && !safetyUnreadable;
        exportZip.visible = exportZipVisible(safetyMode, errorDetails.visible, width)
            || safetyExportZipVisible(safetyMode, errorDetails.visible, width);
        exportZip.enabled = exportZip.visible && (safetyMode
            ? safetyExportZipEnabled(screenActive, loadSessionActive, safetyMode,
                loadController.isLoaded(), hasSafetySelection, sessionFailed, coordinator.isBusy())
            : exportZipEnabled(
                screenActive, loadSessionActive, safetyMode, entry != null,
                entry != null && listState != null && listState.isRecoverable(entry.getId()),
                catalogIdentityValidated, sessionFailed, coordinator.isBusy()));
        find(DELETE).enabled = safetyMode
            ? screenActive && loadSessionActive && loadController.isLoaded() && viewState.getSelection() >= 0
                && !coordinator.isBusy()
            : canManage && !entry.isPinned();
        GuiButton delete = find(DELETE);
        String deleteKey = safetyMode ? "gui.worldbackup.delete_safety"
            : entry != null && entry.isPinned() ? "gui.worldbackup.delete_locked" : "gui.worldbackup.delete";
        delete.displayString = fontRenderer.trimStringToWidth(I18n.format(deleteKey),
            Math.max(1, delete.width - 6));
        boolean navigationEnabled = managerNavigationEnabled(coordinator.isBusy());
        find(SAFETY).enabled = navigationEnabled;
        find(DONE).enabled = navigationEnabled;
        GuiButton openFolder = find(OPEN_FOLDER);
        openFolder.visible = openFolderVisible(width, height);
        openFolder.enabled = openFolder.visible && navigationEnabled;
        GuiButton detailsBtn = find(DETAILS);
        detailsBtn.visible = !safetyMode && width >= 260 && height >= 160;
        detailsBtn.enabled = detailsBtn.visible && screenActive && entry != null && navigationEnabled;
        GuiButton compactBtn = find(COMPACT_SPACE);
        GuiButton migrateBtn = find(MIGRATE_CAS);
        int compactLeft = contentLeft();
        int compactAvail = (width / 2 - 49) - compactLeft;
        BackupCoordinator.MaintenanceKind activeMaint = coordinator.getActiveMaintenanceKind();
        boolean cancelCompact = !safetyMode && isActiveMaintenanceCancelable(
            activeMaint, BackupCoordinator.MaintenanceKind.COMPACT);
        boolean cancelMigrate = !safetyMode && isActiveMaintenanceCancelable(
            activeMaint, BackupCoordinator.MaintenanceKind.MIGRATE);
        compactButtonCancels = cancelCompact;
        migrateButtonCancels = cancelMigrate;
        boolean showMigrate = migrateCasVisible(safetyMode, hasLegacyVersions,
            WorldBackupConfig.chunkDeduplicationEnabled, width);
        boolean canMaintenance = compactEnabled(
            screenActive, loadSessionActive, safetyMode, sessionFailed,
            catalogIdentityValidated, loadController.isLoaded(), coordinator.isBusy());
        if (showMigrate && compactAvail >= 116) {
            int half = (compactAvail - 4) / 2;
            compactBtn.x = compactLeft;
            compactBtn.width = half;
            compactBtn.displayString = ProgressDisplayModel.fitText(
                I18n.format(cancelCompact ? "gui.worldbackup.cancel_maintenance"
                    : "gui.worldbackup.compact_space"),
                Math.max(1, half - 6), fontRenderer::getStringWidth);
            compactBtn.visible = true;
            compactBtn.enabled = cancelCompact ? screenActive : canMaintenance;

            migrateBtn.x = compactLeft + half + 4;
            migrateBtn.width = half;
            migrateBtn.displayString = ProgressDisplayModel.fitText(
                I18n.format(cancelMigrate ? "gui.worldbackup.cancel_maintenance"
                    : "gui.worldbackup.migrate_cas"),
                Math.max(1, half - 6), fontRenderer::getStringWidth);
            migrateBtn.visible = true;
            migrateBtn.enabled = cancelMigrate ? screenActive : canMaintenance;
        } else if (cancelCompact) {
            migrateBtn.visible = false;
            migrateBtn.enabled = false;
            int cw = Math.max(1, Math.min(132, compactAvail));
            compactBtn.x = compactLeft;
            compactBtn.width = cw;
            compactBtn.displayString = ProgressDisplayModel.fitText(
                I18n.format("gui.worldbackup.cancel_maintenance"), Math.max(1, cw - 6),
                fontRenderer::getStringWidth);
            compactBtn.visible = compactAvail >= 44;
            compactBtn.enabled = compactBtn.visible && screenActive;
        } else if (showMigrate || cancelMigrate) {
            compactBtn.visible = false;
            compactBtn.enabled = false;
            int mw = Math.max(1, Math.min(132, compactAvail));
            migrateBtn.x = compactLeft;
            migrateBtn.width = mw;
            migrateBtn.displayString = ProgressDisplayModel.fitText(
                I18n.format(cancelMigrate ? "gui.worldbackup.cancel_maintenance"
                    : "gui.worldbackup.migrate_cas"),
                Math.max(1, mw - 6), fontRenderer::getStringWidth);
            migrateBtn.visible = compactAvail >= 44;
            migrateBtn.enabled = migrateBtn.visible && (cancelMigrate ? screenActive : canMaintenance);
        } else {
            migrateBtn.visible = false;
            migrateBtn.enabled = false;
            int cw = Math.max(1, Math.min(132, compactAvail));
            compactBtn.x = compactLeft;
            compactBtn.width = cw;
            compactBtn.displayString = ProgressDisplayModel.fitText(
                I18n.format("gui.worldbackup.compact_space"), Math.max(1, cw - 6),
                fontRenderer::getStringWidth);
            compactBtn.visible = !safetyMode && compactAvail >= 44;
            compactBtn.enabled = compactBtn.visible && canMaintenance;
        }
        boolean showFilter = showFilterBar();
        if (searchField != null) {
            BackupManagerViewState.Layout currentLayout = layout();
            searchField.y = Math.max(24, currentLayout.filterTop);
            searchField.setVisible(showFilter);
            searchField.setEnabled(showFilter && navigationEnabled);
        }
        GuiButton filterPinnedBtn = find(FILTER_PINNED);
        filterPinnedBtn.visible = showFilter;
        filterPinnedBtn.enabled = showFilter && navigationEnabled;
        if (showFilter) {
            filterPinnedBtn.y = Math.max(24, layout().filterTop);
            filterPinnedBtn.displayString = ProgressDisplayModel.fitText(
                I18n.format(pinnedOnly ? "gui.worldbackup.filter_pinned_on"
                    : "gui.worldbackup.filter_pinned_off"),
                Math.max(1, filterPinnedBtn.width - 6), fontRenderer::getStringWidth);
        }
        int pages = pageCount();
        find(PREVIOUS).enabled = visibleRows() > 0 && viewState.getPage() > 0;
        find(NEXT).enabled = visibleRows() > 0 && viewState.getPage() + 1 < pages;
    }

    private GuiButton find(int id) {
        for (GuiButton button : buttonList) if (button.id == id) return button;
        throw new IllegalStateException("missing button " + id);
    }

    @Override protected void actionPerformed(GuiButton button) throws IOException {
        if (!button.enabled) return;
        if (button.id == DONE) mc.displayGuiScreen(parent);
        else if (button.id == SAFETY) {
            safetyMode = !safetyMode;
            lastClickedIndex = -1;
            startLoad(false, null, new Object[0]);
            initGui();
        } else if (button.id == PREVIOUS) {
            lastClickedIndex = -1;
            viewState.setPage(viewState.getPage() - 1);
            viewState.select(-1);
        } else if (button.id == NEXT) {
            lastClickedIndex = -1;
            viewState.setPage(viewState.getPage() + 1);
            viewState.select(-1);
        } else if ((button.id == RESTORE || button.id == RESTORE_COPY) && selectedVersion() != null) {
            BackupVersion confirmedVersion = selectedVersion();
            Path confirmedRepository = repository;
            pendingConfirmation = new GuiRestoreConfirm(this, worldFolder, confirmedRepository,
                confirmedVersion, coordinator, button.id == RESTORE_COPY);
            mc.displayGuiScreen(pendingConfirmation);
        } else if (button.id == EDIT && selectedVersion() != null) {
            keepSessionOnClose = true;
            resumeOnReturn = true;
            mc.displayGuiScreen(new GuiBackupMetadata(this, repository, selectedVersion()));
        } else if (button.id == ERROR_DETAILS) {
            keepSessionOnClose = true;
            resumeOnReturn = true;
            mc.displayGuiScreen(new GuiBackupNotice(this, diagnostic()));
        } else if (button.id == EXPORT_ZIP) {
            if (safetyMode && listState != null && viewState.getSelection() >= 0
                    && viewState.getSelection() < listState.getSafetyCopies().size()) {
                String copyName = listState.getSafetyCopies().get(viewState.getSelection())
                    .getFileName().toString();
                mc.displayGuiScreen(GuiExportZip.forSafetyCopy(this, worldFolder, copyName, coordinator));
            } else if (!safetyMode && selectedVersion() != null && repository != null) {
                keepSessionOnClose = true;
                resumeOnReturn = true;
                mc.displayGuiScreen(new GuiExportZip(this, worldFolder, repository,
                    selectedVersion(), coordinator));
            }
        } else if (button.id == OPEN_FOLDER) {
            openCurrentFolder();
        } else if (button.id == DETAILS && selectedVersion() != null) {
            openBackupDetails(selectedVersion());
        } else if (button.id == COMPACT_SPACE && !safetyMode) {
            if (compactButtonCancels) {
                if (coordinator.cancelMaintenance(BackupCoordinator.MaintenanceKind.COMPACT)) {
                    setStatus("gui.worldbackup.status.cancelling_maintenance");
                }
            } else {
                triggerManualCompaction();
            }
        } else if (button.id == MIGRATE_CAS && !safetyMode) {
            if (migrateButtonCancels) {
                if (coordinator.cancelMaintenance(BackupCoordinator.MaintenanceKind.MIGRATE)) {
                    setStatus("gui.worldbackup.status.cancelling_maintenance");
                }
            } else if (hasLegacyVersions) {
                keepSessionOnClose = true;
                resumeOnReturn = true;
                String title = I18n.format("gui.worldbackup.confirm_migrate_cas.title");
                String message = I18n.format("gui.worldbackup.confirm_migrate_cas.message",
                    BackupErrorFormatter.sanitizeDisplayText(worldFolder));
                mc.displayGuiScreen(new GuiYesNo(this, title, message, CONFIRM_MIGRATE_CAS));
            }
        } else if (button.id == FILTER_PINNED && !safetyMode) {
            lastClickedIndex = -1;
            pinnedOnly = !pinnedOnly;
            viewState.setPage(0);
            refreshFilteredVersions();
        } else if (button.id == RESTORE_SAFETY && safetyMode && listState != null
                && viewState.getSelection() >= 0
                && viewState.getSelection() < listState.getSafetyCopies().size()) {
            String copyName = BackupErrorFormatter.sanitizeDisplayText(
                listState.getSafetyCopies().get(viewState.getSelection()).getFileName().toString());
            String title = I18n.format("gui.worldbackup.confirm_safety_restore.title");
            String message = I18n.format("gui.worldbackup.confirm_safety_restore.message", copyName);
            mc.displayGuiScreen(new GuiYesNo(this, title, message, CONFIRM_SAFETY_RESTORE));
        } else if (button.id == CLEAN_STAGING && safetyMode && listState != null
                && listState.getStagingCount() > 0) {
            String title = I18n.format("gui.worldbackup.confirm_staging_cleanup.title");
            String message = I18n.format("gui.worldbackup.confirm_staging_cleanup.message",
                listState.getStagingCount());
            mc.displayGuiScreen(new GuiYesNo(this, title, message, CONFIRM_STAGING_CLEANUP));
        } else if (button.id == DELETE && viewState.getSelection() >= 0) {
            keepSessionOnClose = !safetyMode;
            resumeOnReturn = !safetyMode;
            String name = safetyMode
                ? BackupErrorFormatter.sanitizeDisplayText(
                    listState.getSafetyCopies().get(viewState.getSelection()).getFileName().toString())
                : BackupErrorFormatter.sanitizeDisplayText(selectedVersion().getId());
            String title = I18n.format(safetyMode
                ? "gui.worldbackup.confirm_safety_delete.title"
                : "gui.worldbackup.confirm_delete.title");
            String message = I18n.format(safetyMode
                ? "gui.worldbackup.confirm_safety_delete.message"
                : "gui.worldbackup.confirm_delete.message", name);
            mc.displayGuiScreen(new GuiYesNo(this, title, message,
                safetyMode ? CONFIRM_SAFETY_DELETE : CONFIRM_BACKUP_DELETE));
        }
        updateButtons();
    }

    @Override public void confirmClicked(boolean result, int id) {
        BackupVersion confirmedEntry = selectedVersion();
        Path confirmedRepository = repository;
        String confirmedSafetyCopy = (id == CONFIRM_SAFETY_DELETE || id == CONFIRM_SAFETY_RESTORE)
            && viewState.getSelection() >= 0
            && listState != null && viewState.getSelection() < listState.getSafetyCopies().size()
                ? listState.getSafetyCopies().get(viewState.getSelection()).getFileName().toString()
                : null;
        mc.displayGuiScreen(this);
        if (!result || coordinator.isBusy()) return;
        if (id == CONFIRM_BACKUP_DELETE && confirmedEntry != null) {
            final String versionId = confirmedEntry.getId();
            final Path deleteRepository = confirmedRepository;
            beginMaintenance();
            if (!coordinator.requestMaintenance(() -> manager.delete(deleteRepository,
                    worldFolder, versionId), deleteCallback())) {
                startLoad(false, "worldbackup.message.busy", new Object[0]);
            }
        } else if (id == CONFIRM_SAFETY_DELETE && confirmedSafetyCopy != null) {
            final Path game = mc.gameDir.toPath();
            final String copyName = confirmedSafetyCopy;
            beginMaintenance();
            if (!coordinator.requestMaintenance(() -> {
                safetyStore.delete(game, worldFolder, copyName);
                return new Object();
            }, deleteCallback())) {
                startLoad(false, "worldbackup.message.busy", new Object[0]);
            }
        } else if (id == CONFIRM_SAFETY_RESTORE && confirmedSafetyCopy != null) {
            if (mc.world != null || mc.getIntegratedServer() != null) {
                startLoad(false, "worldbackup.message.busy", new Object[0]);
                return;
            }
            final Path game = mc.gameDir.toPath();
            final Path lockRepo = confirmedRepository;
            final String copyName = confirmedSafetyCopy;
            restoreAdvice = null;
            status.completed(null, new Object[0]);
            beginMaintenance("gui.worldbackup.status.restoring");
            boolean accepted = coordinator.requestRestore(
                progress -> {
                    if (mc.world != null || mc.getIntegratedServer() != null) {
                        throw new IllegalStateException("world became active before safety restore");
                    }
                    return safetyStore.restore(game, game.resolve("saves"), worldFolder,
                        lockRepo, copyName, progress);
                },
                new BackupCoordinator.RestoreCallback() {
                    @Override public void succeeded(Path restored) {
                        mc.getSaveLoader().flushCache();
                        if (!screenActive) return;
                        startLoad(false, "gui.worldbackup.status.safety_restored", new Object[0]);
                    }
                    @Override public void failed(Throwable failure) {
                        restoreFailed(failure);
                        if (!screenActive) return;
                        startLoad(false, null, new Object[0]);
                    }
                });
            if (!accepted) {
                startLoad(false, "worldbackup.message.busy", new Object[0]);
            }
        } else if (id == CONFIRM_MIGRATE_CAS) {
            triggerLegacyMigration();
        } else if (id == CONFIRM_STAGING_CLEANUP) {
            final Path game = mc.gameDir.toPath();
            beginMaintenance();
            if (!coordinator.requestMaintenance(() -> stagingStore.deleteAll(game),
                    new BackupCoordinator.MaintenanceCallback<Integer>() {
                        @Override public void succeeded(Integer cleaned) {
                            if (!screenActive) return;
                            startLoad(false, "gui.worldbackup.status.staging_cleaned",
                                new Object[] { cleaned == null ? 0 : cleaned.intValue() });
                        }
                        @Override public void failed(Throwable failure) {
                            if (!screenActive) return;
                            startLoad(false, BackupErrorFormatter.key(failure),
                                BackupErrorFormatter.arguments(failure));
                        }
                    })) {
                startLoad(false, "worldbackup.message.busy", new Object[0]);
            }
        }
    }

    private void beginMaintenance() {
        beginMaintenance("gui.worldbackup.status.deleting");
    }

    private void beginMaintenance(String key) {
        stopValidation();
        backupSession = null;
        setStatus(key);
        updateButtons();
    }

    private void openCurrentFolder() {
        try {
            Path game = mc.gameDir.toPath();
            Path targetDir;
            if (safetyMode) {
                targetDir = safetyStore.prepareDirectoryToOpen(game);
            } else {
                Path targetRepo = repository != null
                    ? repository
                    : resolveSafeWorldRepository(ConfigSnapshot.resolveBackupRoot(game), worldFolder);
                targetDir = manager.prepareDirectoryToOpen(targetRepo);
            }
            OpenGlHelper.openFile(targetDir.toFile());
            setStatus("gui.worldbackup.status.folder_opened");
        } catch (Throwable failure) {
            setStatus(BackupErrorFormatter.key(failure), BackupErrorFormatter.arguments(failure));
        }
    }

    private void triggerManualCompaction() {
        final Path knownRepo = repository;
        final Path gameDir = mc.gameDir.toPath();
        beginMaintenance("gui.worldbackup.status.compacting");
        boolean accepted = coordinator.requestCancellableMaintenance(
            BackupCoordinator.MaintenanceKind.COMPACT,
            cancellation -> {
                Path targetRepo = knownRepo != null
                    ? knownRepo
                    : resolveSafeWorldRepository(ConfigSnapshot.resolveBackupRoot(gameDir), worldFolder);
                return manager.compact(targetRepo, worldFolder, cancellation);
            },
            new BackupCoordinator.MaintenanceCallback<BackupManagerService.CompactResult>() {
                @Override public void succeeded(BackupManagerService.CompactResult result) {
                    if (!screenActive) return;
                    if (result == null) {
                        startLoad(true, "gui.worldbackup.status.compact_clean", new Object[0]);
                    } else if (result.isAbortedForSafety()) {
                        String blocking = result.getBlockingArchiveName();
                        if (blocking != null && !blocking.isEmpty()) {
                            startLoad(true, "gui.worldbackup.status.compact_blocked",
                                new Object[] { BackupErrorFormatter.sanitizeDisplayText(blocking) });
                        } else {
                            startLoad(true, "gui.worldbackup.status.compact_blocked_generic", new Object[0]);
                        }
                    } else if (result.getReclaimedBytes() > 0L) {
                        startLoad(true, "gui.worldbackup.status.compact_reclaimed",
                            new Object[] { bytes(result.getReclaimedBytes()) });
                    } else {
                        startLoad(true, "gui.worldbackup.status.compact_clean", new Object[0]);
                    }
                }

                @Override public void failed(Throwable failure) {
                    if (!screenActive) return;
                    if ("worldbackup.error.cancelled".equals(BackupErrorFormatter.key(failure))) {
                        startLoad(true, "gui.worldbackup.status.compact_cancelled", new Object[0]);
                    } else {
                        startLoad(true, BackupErrorFormatter.key(failure),
                            BackupErrorFormatter.arguments(failure));
                    }
                }
            });
        if (!accepted) {
            startLoad(true, "worldbackup.message.busy", new Object[0]);
        }
    }

    private void triggerLegacyMigration() {
        final Path knownRepo = repository;
        final Path gameDir = mc.gameDir.toPath();
        beginMaintenance("gui.worldbackup.status.migrating");
        boolean accepted = coordinator.requestCancellableMaintenance(
            BackupCoordinator.MaintenanceKind.MIGRATE,
            cancellation -> {
                Path targetRepo = knownRepo != null
                    ? knownRepo
                    : resolveSafeWorldRepository(ConfigSnapshot.resolveBackupRoot(gameDir), worldFolder);
                return manager.migrateLegacyToCas(targetRepo, worldFolder,
                    cancellation, ProgressSink.NONE);
            },
            new BackupCoordinator.MaintenanceCallback<BackupManagerService.MigrationResult>() {
                @Override public void succeeded(BackupManagerService.MigrationResult result) {
                    if (!screenActive) return;
                    if (result == null || result.getMigratedVersions() == 0) {
                        startLoad(false, "gui.worldbackup.status.migrate_noop", new Object[0]);
                    } else if (result.getReclaimedBytes() > 0L) {
                        startLoad(false, "gui.worldbackup.status.migrate_success",
                            new Object[] { result.getMigratedVersions(), bytes(result.getReclaimedBytes()) });
                    } else {
                        startLoad(false, "gui.worldbackup.status.migrate_success_none_freed",
                            new Object[] { result.getMigratedVersions() });
                    }
                }

                @Override public void failed(Throwable failure) {
                    if (!screenActive) return;
                    if ("worldbackup.error.cancelled".equals(BackupErrorFormatter.key(failure))) {
                        startLoad(true, "gui.worldbackup.status.migrate_cancelled", new Object[0]);
                    } else {
                        startLoad(true, BackupErrorFormatter.key(failure),
                            BackupErrorFormatter.arguments(failure));
                    }
                }
            });
        if (!accepted) {
            startLoad(true, "worldbackup.message.busy", new Object[0]);
        }
    }

    boolean saveMetadata(Path selectedRepository, BackupVersion version, String label, boolean pinned) {
        boolean accepted = coordinator.requestMaintenance(
            () -> manager.updateMetadata(selectedRepository, worldFolder, version.getId(), label, pinned),
            new BackupCoordinator.MaintenanceCallback<BackupCatalog>() {
                @Override public void succeeded(BackupCatalog updated) {
                    if (screenActive) startLoad(true, "gui.worldbackup.status.metadata_saved", new Object[0]);
                }

                @Override public void failed(Throwable failure) {
                    if (!screenActive) return;
                    sessionFailed = true;
                    setStatus(errorKey(failure), errorArguments(failure));
                    updateButtons();
                }
            });
        if (!accepted) return false;
        returningToSaveMetadata = true;
        mc.displayGuiScreen(this);
        return true;
    }

    private BackupCoordinator.MaintenanceCallback<Object> deleteCallback() {
        return new BackupCoordinator.MaintenanceCallback<Object>() {
            @Override public void succeeded(Object value) {
                if (!screenActive) return;
                if (value instanceof BackupManagerService.DeleteResult
                        && !((BackupManagerService.DeleteResult) value).getWarnings().isEmpty()) {
                    startLoad(false, "gui.worldbackup.status.delete_warning",
                        new Object[] { ((BackupManagerService.DeleteResult) value)
                            .getWarnings().size() });
                } else {
                    startLoad(false, "gui.worldbackup.status.delete_success", new Object[0]);
                }
            }
            @Override public void failed(Throwable failure) {
                if (!screenActive) return;
                startLoad(false, BackupErrorFormatter.key(failure),
                    BackupErrorFormatter.arguments(failure));
            }
        };
    }

    void cancelRestoreConfirmation(GuiRestoreConfirm confirmation) {
        if (pendingConfirmation == confirmation) {
            pendingConfirmation = null;
            resumeOnReturn = true;
        }
        mc.displayGuiScreen(this);
    }

    void abandonRestoreConfirmation(GuiRestoreConfirm confirmation) {
        if (pendingConfirmation != confirmation) return;
        pendingConfirmation = null;
        backupSession = null;
    }

    void beginRestore(GuiRestoreConfirm confirmation) {
        abandonRestoreConfirmation(confirmation);
        restoreAdvice = null;
        status.completed(null, new Object[0]);
        setStatus("gui.worldbackup.status.restoring");
        updateButtons();
    }

    void restoreNeedsNewName() {
        status.completed(null, new Object[0]);
        setStatus(null);
        updateButtons();
    }

    void restoreSucceeded() {
        mc.getSaveLoader().flushCache();
        status.completed("worldbackup.message.restore_success", new Object[0]);
        restoreAdvice = null;
        viewState.select(-1);
        viewState.setPage(0);
    }

    void restoreFailed(Throwable failure) {
        Object[] arguments = errorArguments(failure);
        restoreAdvice = BackupErrorFormatter.adviceKey(errorKey(failure));
        Object recoveryPath = "worldbackup.error.restore_rollback".equals(errorKey(failure))
            && arguments.length > 0 ? arguments[0] : "<not confirmed>";
        LOGGER.error("World restore failed; verified recovery path: {}",
            recoveryPath, failure);
        status.completed("worldbackup.message.restore_failure",
            new Object[] { BackupErrorFormatter.format(failure,
                (key, values) -> I18n.format(key, values)) });
    }

    void setStatus(String key, Object... arguments) {
        status.status(key, arguments);
    }

    @Override public void handleMouseInput() throws IOException {
        super.handleMouseInput();
        int wheel = Mouse.getEventDWheel();
        if (wheel != 0 && visibleRows() > 0 && pageCount() > 1) {
            int nextPage = BackupManagerFilter.nextPageFromWheel(
                viewState.getPage(), wheel, pageCount());
            if (nextPage != viewState.getPage()) {
                lastClickedIndex = -1;
                viewState.setPage(nextPage);
                viewState.select(-1);
                updateButtons();
            }
        }
    }

    @Override protected void keyTyped(char typedChar, int keyCode) throws IOException {
        if (searchField != null && searchField.getVisible() && searchField.isFocused()) {
            if (keyCode == Keyboard.KEY_ESCAPE
                    || keyCode == Keyboard.KEY_RETURN || keyCode == Keyboard.KEY_NUMPADENTER) {
                searchField.setFocused(false);
                return;
            }
            if (keyCode == Keyboard.KEY_UP || keyCode == Keyboard.KEY_DOWN) {
                searchField.setFocused(false);
                stepSelectionBy(keyCode == Keyboard.KEY_DOWN ? 1 : -1);
                return;
            }
            if (searchField.textboxKeyTyped(typedChar, keyCode)) {
                lastClickedIndex = -1;
                searchQuery = searchField.getText();
                viewState.setPage(0);
                refreshFilteredVersions();
                updateButtons();
                return;
            }
        }
        if (keyCode == Keyboard.KEY_UP) {
            stepSelectionBy(-1);
            return;
        }
        if (keyCode == Keyboard.KEY_DOWN) {
            stepSelectionBy(1);
            return;
        }
        if (keyCode == Keyboard.KEY_PRIOR && visibleRows() > 0 && viewState.getPage() > 0) {
            lastClickedIndex = -1;
            viewState.setPage(viewState.getPage() - 1);
            viewState.select(-1);
            updateButtons();
            return;
        }
        if (keyCode == Keyboard.KEY_NEXT && visibleRows() > 0 && viewState.getPage() + 1 < pageCount()) {
            lastClickedIndex = -1;
            viewState.setPage(viewState.getPage() + 1);
            viewState.select(-1);
            updateButtons();
            return;
        }
        if ((keyCode == Keyboard.KEY_RETURN || keyCode == Keyboard.KEY_NUMPADENTER)
                && (searchField == null || !searchField.isFocused())
                && !safetyMode && selectedVersion() != null
                && managerNavigationEnabled(coordinator.isBusy())) {
            openBackupDetails(selectedVersion());
            return;
        }
        if (managerNavigationEnabled(coordinator.isBusy())) {
            super.keyTyped(typedChar, keyCode);
        }
    }

    private void stepSelectionBy(int delta) {
        int count = itemCount();
        int rows = visibleRows();
        if (count <= 0 || rows <= 0) return;
        int next = BackupManagerFilter.stepSelection(viewState.getSelection(), delta, count);
        if (next >= 0) {
            viewState.setPage(next / rows);
            viewState.select(next);
            updateButtons();
        }
    }

    @Override protected void mouseClicked(int mouseX, int mouseY, int mouseButton)
            throws IOException {
        if (searchField != null && searchField.getVisible()) {
            searchField.mouseClicked(mouseX, mouseY, mouseButton);
        }
        super.mouseClicked(mouseX, mouseY, mouseButton);
        if (mouseButton != 0) return;
        BackupManagerViewState.Layout layout = layout();
        int row = layout.rowAt(mouseX, mouseY);
        if (listState != null && row >= 0) {
            int index = viewState.getPage() * layout.rows + row;
            if (index < itemCount()) {
                long now = System.currentTimeMillis();
                boolean doubleClick = !safetyMode
                    && isDoubleClickOnSameRow(lastClickedIndex, lastClickedMillis, index, now);
                viewState.select(index);
                lastClickedIndex = index;
                lastClickedMillis = now;
                if (doubleClick && managerNavigationEnabled(coordinator.isBusy())) {
                    BackupVersion selected = selectedVersion();
                    if (selected != null) {
                        lastClickedIndex = -1;
                        openBackupDetails(selected);
                        return;
                    }
                }
            } else {
                lastClickedIndex = -1;
            }
        } else {
            lastClickedIndex = -1;
        }
        updateButtons();
    }

    private void openBackupDetails(BackupVersion selected) {
        if (selected == null || listState == null) return;
        keepSessionOnClose = true;
        resumeOnReturn = true;
        mc.displayGuiScreen(new GuiBackupDetails(this, worldFolder, repository, selected,
            listState.getVersions(),
            listState.isChecked(selected.getId()),
            listState.getErrorKey(selected.getId()),
            listState.getErrorArguments(selected.getId()),
            coordinator));
    }

    static boolean isDoubleClickOnSameRow(int previousIndex, long previousClickMillis,
                                          int currentIndex, long currentClickMillis) {
        if (previousIndex < 0 || previousIndex != currentIndex) return false;
        long elapsed = currentClickMillis - previousClickMillis;
        return elapsed >= 0L && elapsed <= DOUBLE_CLICK_MILLIS;
    }

    @Override public void drawScreen(int mouseX, int mouseY, float partialTicks) {
        drawDefaultBackground();
        BackupManagerViewState.Layout layout = layout();
        if (layout.textVisible(9)) {
            drawTitleAvoidingTopRightButton(I18n.format(safetyMode
                ? "gui.worldbackup.safety_title" : "gui.worldbackup.title",
                BackupErrorFormatter.sanitizeDisplayText(worldFolder)));
        }
        int rows = layout.rows;
        int start = viewState.getPage() * rows;
        if (status.completedKey != null && layout.textVisible(34)) {
            drawCenteredString(fontRenderer, fit(I18n.format(status.completedKey, status.completedArguments)),
                width / 2, 34, "worldbackup.message.restore_success".equals(status.completedKey) ? 0x66FF66 : 0xFF7777);
        }
        if (coordinator.isRestoreActive() && coordinator.getRestoreProgress() != null) {
            ProgressRenderer.draw(fontRenderer, coordinator.getRestoreProgress(), contentLeft(),
                layout.headerTop, Math.max(0, contentRight() - contentLeft()),
                layout.panelHeight, System.nanoTime());
        } else if (listState == null && loadController.isLoading()) {
            ProgressRenderer.draw(fontRenderer, loadController.getProgress(), contentLeft(), layout.headerTop,
                Math.max(0, contentRight() - contentLeft()),
                layout.panelHeight, System.nanoTime());
        }
        if (listState != null && !safetyMode && layout.textVisible(layout.headerTop)) {
            drawCheckCount(layout);
        }
        if (searchField != null && searchField.getVisible()) {
            searchField.drawTextBox();
            if (searchField.getText().isEmpty() && !searchField.isFocused()) {
                String placeholder = ProgressDisplayModel.fitText(
                    I18n.format("gui.worldbackup.search_placeholder"),
                    Math.max(1, searchField.width - 8), fontRenderer::getStringWidth);
                fontRenderer.drawString(placeholder, searchField.x + 4,
                    searchField.y + (searchField.height - fontRenderer.FONT_HEIGHT) / 2, 0x808080);
            }
        }
        for (int row = 0; row < rows && start + row < itemCount(); row++) {
            int index = start + row;
            int top = layout.rowsTop + row * layout.rowHeight;
            drawRect(contentLeft(), top, contentRight(), top + layout.cardHeight,
                index == viewState.getSelection() ? 0xAA506080 : 0x88404040);
            if (safetyMode) drawSafety(listState.getSafetyCopies().get(index), top);
            else drawEntry(filteredVersions.get(index), top);
        }
        if (listState != null && itemCount() == 0 && status.key == null
                && layout.textVisible(layout.rowsTop + 21)) {
            String emptyKey = (!safetyMode && !listState.getVersions().isEmpty())
                ? "gui.worldbackup.status.filter_empty" : "gui.worldbackup.status.empty";
            drawCenteredString(fontRenderer, I18n.format(emptyKey),
                width / 2, layout.rowsTop + 21, 0xAAAAAA);
        }
        BackupVersion selectedForDiff = selectedVersion();
        if (selectedForDiff != null && layout.diffTop >= 0 && layout.textVisible(layout.diffTop)) {
            String diffLine = formatDiffSummary(selectedForDiff);
            if (diffLine != null) {
                drawCenteredString(fontRenderer, fit(diffLine), width / 2, layout.diffTop, 0xA8D4FF);
            }
        }
        if (status.key != null && layout.statusTop >= 0
                && layout.statusTop + fontRenderer.FONT_HEIGHT <= firstFooterTop() - 3) {
            drawCenteredString(fontRenderer, fit(localizeError(status.key, status.arguments)),
                width / 2, layout.statusTop, statusColor(status.key));
        }
        updateButtons();
        super.drawScreen(mouseX, mouseY, partialTicks);
        GuiButton edit = find(EDIT);
        BackupVersion selected = selectedVersion();
        if (edit.visible && !edit.enabled && selected != null && !selected.canEditMetadata()
                && mouseX >= edit.x && mouseX < edit.x + edit.width
                && mouseY >= edit.y && mouseY < edit.y + edit.height) {
            drawHoveringText(I18n.format("gui.worldbackup.edit_overwrite_hint"), mouseX, mouseY);
        }
    }

    private void drawTitleAvoidingTopRightButton(String rawTitle) {
        GuiButton detailsBtn = find(DETAILS);
        GuiButton openBtn = find(OPEN_FOLDER);
        int leftLimit = (detailsBtn != null && detailsBtn.visible)
            ? detailsBtn.x + detailsBtn.width + 6 : 8;
        int rightLimit = (openBtn != null && openBtn.visible) ? openBtn.x - 6 : width - 8;
        int available = rightLimit - leftLimit;
        if (available <= 8) return;
        int titleWidth = fontRenderer.getStringWidth(rawTitle);
        int centeredLeft = (width - titleWidth) / 2;
        int centeredRight = centeredLeft + titleWidth;
        if (centeredLeft >= leftLimit && centeredRight <= rightLimit) {
            drawCenteredString(fontRenderer, rawTitle, width / 2, 9, 0xFFFFFF);
        } else {
            String fitted = ProgressDisplayModel.fitText(rawTitle, available,
                fontRenderer::getStringWidth);
            int fittedWidth = fontRenderer.getStringWidth(fitted);
            int drawX = leftLimit + Math.max(0, (available - fittedWidth) / 2);
            fontRenderer.drawStringWithShadow(fitted, drawX, 9.0f, 0xFFFFFF);
        }
    }

    private void drawCheckCount(BackupManagerViewState.Layout layout) {
        String text = BackupManagerHeaderFormatter.format(listState,
            (key, arguments) -> I18n.format(key, arguments));
        // Keep exact counts and storage metrics even when the translated sentence is wider than the window.
        float scale = Math.min(1F, Math.max(1, layout.right - layout.left)
            / (float) Math.max(1, fontRenderer.getStringWidth(text)));
        GlStateManager.pushMatrix();
        try {
            GlStateManager.translate(width / 2F, layout.headerTop, 0F);
            GlStateManager.scale(scale, scale, 1F);
            drawCenteredString(fontRenderer, text, 0, 0, 0xFFCC66);
        } finally {
            GlStateManager.popMatrix();
        }
    }

    private void drawSafety(Path copy, int top) {
        String name = copy.getFileName().toString();
        String primary = formatSafetyPrimaryLine(worldFolder, name, entryDateFormat);
        long size = listState == null ? -1L : listState.getSafetyCopySize(name);
        boolean unreadable = listState != null && listState.isSafetyCopyUnreadable(name);
        String secondary = formatSafetyHintLine(size, unreadable, (key, args) -> I18n.format(key, args));
        fontRenderer.drawString(fitRow(primary), contentLeft() + 8, top + 8, 0xFFFFFF);
        fontRenderer.drawString(fitRow(secondary),
            contentLeft() + 8, top + 8 + fontRenderer.FONT_HEIGHT + 3,
            unreadable ? 0xFF7777 : 0xAAAAAA);
    }

    static String formatSafetyPrimaryLine(String worldFolder, String copyName,
                                          java.text.DateFormat dateFormat) {
        long timestamp = SafetyCopyStore.parseTimestampMillis(worldFolder, copyName);
        String safeName = BackupErrorFormatter.sanitizeDisplayText(copyName);
        if (timestamp >= 0L && dateFormat != null) {
            return dateFormat.format(new Date(timestamp)) + "  " + safeName;
        }
        return safeName;
    }

    static String formatSafetyHintLine(long sizeBytes, ProgressDisplayModel.Translator translator) {
        return formatSafetyHintLine(sizeBytes, false, translator);
    }

    static String formatSafetyHintLine(long sizeBytes, boolean unreadable,
                                       ProgressDisplayModel.Translator translator) {
        if (unreadable) {
            return translator.translate("gui.worldbackup.safety_hint_unreadable");
        }
        if (sizeBytes >= 0L) {
            return translator.translate("gui.worldbackup.safety_hint_size", bytes(sizeBytes));
        }
        return translator.translate("gui.worldbackup.safety_hint");
    }

    private void drawEntry(BackupVersion version, int top) {
        boolean checked = listState.isChecked(version.getId());
        String errorKey = listState.getErrorKey(version.getId());
        int line = fontRenderer.FONT_HEIGHT + 3;
        String time = entryDateFormat.format(new Date(version.getCreatedAt()));
        String label = version.getLabel();
        String prefix = version.isPinned() ? I18n.format("gui.worldbackup.pinned_marker") + " " : "";
        if (!label.isEmpty()) {
            prefix += fontRenderer.trimStringToWidth(label,
                Math.max(1, (contentRight() - contentLeft()) / 4)) + "  ";
        }
        fontRenderer.drawString(fitRow(prefix + time + "  "
                + I18n.format("worldbackup.trigger." + version.getTrigger().name().toLowerCase(Locale.ROOT))
                + " / " + I18n.format("worldbackup.mode." + version.getMode().name().toLowerCase(Locale.ROOT))),
            contentLeft() + 8, top + 4, 0xFFFFFF);
        fontRenderer.drawString(fitRow(I18n.format("gui.worldbackup.details", bytes(version.getOriginalBytes()),
                bytes(version.getArchiveBytes()), String.format(Locale.ROOT, "%.1f",
                    version.getDurationMillis() / 1000.0D))),
            contentLeft() + 8, top + 4 + line, 0xBBBBBB);
        String state = !checked ? I18n.format(sessionFailed
                ? "gui.worldbackup.status.interrupted" : "gui.worldbackup.status.validating")
            : errorKey == null ? I18n.format("gui.worldbackup.status.recoverable")
            : I18n.format("gui.worldbackup.status.unrecoverable",
                localizeError(errorKey, listState.getErrorArguments(version.getId())));
        fontRenderer.drawString(fitRow(state), contentLeft() + 8, top + 4 + 2 * line,
            !checked ? 0xFFCC66 : errorKey == null ? 0x66FF66 : 0xFF6666);
    }

    private boolean showFilterBar() {
        return !safetyMode && listState != null && height >= 220;
    }

    private String formatDiffSummary(BackupVersion selected) {
        if (listState == null || selected == null) return null;
        BackupVersion prev = BackupManagerFilter.predecessorOf(listState.getVersions(), selected);
        VersionDiffSummary diff = VersionDiffSummary.between(
            prev == null ? null : prev.getManifest(), selected.getManifest());
        if (diff.isInitialBaseline()) {
            return I18n.format("gui.worldbackup.diff.baseline", diff.getAddedCount());
        }
        if (diff.getAddedCount() == 0 && diff.getModifiedCount() == 0 && diff.getDeletedCount() == 0) {
            return I18n.format("gui.worldbackup.diff.unchanged");
        }
        List<String> dims = diff.getAffectedDimensions();
        if (dims.isEmpty()) {
            return I18n.format("gui.worldbackup.diff.summary",
                diff.getAddedCount(), diff.getModifiedCount(), diff.getDeletedCount());
        }
        StringBuilder dimText = new StringBuilder();
        for (int i = 0; i < dims.size(); i++) {
            if (i > 0) dimText.append(", ");
            String d = dims.get(i);
            if ("overworld".equals(d)) dimText.append(I18n.format("gui.worldbackup.dim.overworld"));
            else if ("nether".equals(d)) dimText.append(I18n.format("gui.worldbackup.dim.nether"));
            else if ("end".equals(d)) dimText.append(I18n.format("gui.worldbackup.dim.end"));
            else dimText.append(d);
        }
        return I18n.format("gui.worldbackup.diff.summary_dims",
            diff.getAddedCount(), diff.getModifiedCount(), diff.getDeletedCount(), dimText.toString());
    }

    static BackupManagerViewState.Layout buildLayout(int width, int height, int fontHeight,
            boolean completedBanner, boolean backupMetadata, boolean hasSelection) {
        // Reserve filter and diff summary bars stably at height >= 220 so selecting a bottom
        // row never shrinks layout.rows and causes reconcile() to drop the selection.
        boolean filterBar = backupMetadata && height >= 220;
        boolean showDiff = backupMetadata && height >= 220;
        return new BackupManagerViewState.Layout(width, height, fontHeight,
            completedBanner, backupMetadata, filterBar, showDiff);
    }

    private BackupManagerViewState.Layout layout() {
        boolean backupMetadata = listState != null && !safetyMode;
        return buildLayout(width, height, fontRenderer.FONT_HEIGHT,
            status.completedKey != null, backupMetadata, selectedVersion() != null);
    }
    private int visibleRows() { return layout().rows; }
    private int firstFooterTop() { return height - 76; }
    static int statusTop(int width, int height) { return height - 88; }
    static int loadingPanelTop(int fontHeight, boolean completedResult) {
        return 34 + (completedResult ? Math.max(1, fontHeight) + 4 : 0);
    }
    static int loadingPanelHeight(int width, int height, int fontHeight, boolean completedResult) {
        return new BackupManagerViewState.Layout(width, height, fontHeight, completedResult, false).panelHeight;
    }
    private int contentLeft() { return layout().left; }
    private int contentRight() { return layout().right; }
    private String fit(String text) {
        return fontRenderer.trimStringToWidth(text, Math.max(1, width - 16));
    }
    private String fitRow(String text) {
        return fontRenderer.trimStringToWidth(text,
            Math.max(1, contentRight() - contentLeft() - 16));
    }
    private int itemCount() { return listState == null ? 0
        : safetyMode ? listState.getSafetyCopies().size() : filteredVersions.size(); }
    private int pageCount() { return viewState.pageCount(itemCount(), visibleRows()); }
    private BackupVersion selectedVersion() {
        int selected = viewState.getSelection();
        return listState != null && !safetyMode && selected >= 0 && selected < filteredVersions.size()
            ? filteredVersions.get(selected) : null;
    }
    private boolean hasDiagnostic(BackupVersion entry) {
        return "worldbackup.message.restore_failure".equals(status.completedKey)
            || status.key != null && status.key.startsWith("worldbackup.error.")
            || entry != null && listState.getErrorKey(entry.getId()) != null;
    }

    private String diagnostic() {
        if ("worldbackup.message.restore_failure".equals(status.completedKey)) {
            return withAdvice(I18n.format(status.completedKey, status.completedArguments), restoreAdvice);
        }
        String key = status.key;
        Object[] arguments = status.arguments;
        if (key == null || !key.startsWith("worldbackup.error.")) {
            BackupVersion entry = selectedVersion();
            if (entry == null) return "";
            key = listState.getErrorKey(entry.getId());
            arguments = listState.getErrorArguments(entry.getId());
        }
        if (key == null) return "";
        return withAdvice(localizeError(key, arguments), BackupErrorFormatter.adviceKey(key));
    }

    private static String withAdvice(String message, String advice) {
        return message + (advice == null ? "" : "\n\n" + I18n.format(advice));
    }

    private static String localizeError(String key, Object[] arguments) {
        return BackupErrorFormatter.format(key, arguments, (resource, values) -> I18n.format(resource, values));
    }
    private static String bytes(long value) {
        return BackupManagerHeaderFormatter.formatBytes(value);
    }
    static boolean openFolderVisible(int width, int height) {
        return width >= 180 && (height - 76) >= 28;
    }
    static Path resolveSafeWorldRepository(Path backupRoot, String worldId) throws BackupException {
        try {
            if (backupRoot == null) throw new IllegalArgumentException("backupRoot is null");
            String safeWorld = PortablePaths.requireSafeBasename(worldId);
            Path normalizedRoot = backupRoot.toAbsolutePath().normalize();
            Path resolved = normalizedRoot.resolve(safeWorld).normalize();
            if (! normalizedRoot.equals(resolved.getParent())) {
                throw new IllegalArgumentException("world repository escaped backup root");
            }
            return resolved;
        } catch (RuntimeException failure) {
            throw new BackupException("worldbackup.error.path_escape", failure);
        }
    }
    static boolean compactEnabled(boolean screenActive, boolean loadSessionActive,
                                  boolean safetyMode, boolean sessionFailed,
                                  boolean identityValidated, boolean loaded, boolean busy) {
        return screenActive && loadSessionActive && !safetyMode && !sessionFailed
            && identityValidated && loaded && !busy;
    }
    static boolean isActiveMaintenanceCancelable(BackupCoordinator.MaintenanceKind activeKind,
                                                 BackupCoordinator.MaintenanceKind expectedKind) {
        return activeKind != null && activeKind == expectedKind;
    }
    static boolean migrateCasVisible(boolean safetyMode, boolean hasLegacyVersions,
                                     boolean chunkDedupEnabled, int width) {
        int compactLeft = Math.max(8, width / 2 - 210);
        int compactAvail = (width / 2 - 49) - compactLeft;
        return !safetyMode && hasLegacyVersions && chunkDedupEnabled && compactAvail >= 44;
    }
    static boolean exportZipVisible(boolean safetyMode, boolean hasDiagnostic, int width) {
        int detailsX = width / 2 + 49;
        return !safetyMode && !hasDiagnostic && (width - detailsX - 8) >= 44;
    }
    static boolean safetyExportZipVisible(boolean safetyMode, boolean hasDiagnostic, int width) {
        int detailsX = width / 2 + 49;
        return safetyMode && !hasDiagnostic && (width - detailsX - 8) >= 44;
    }
    static boolean safetyExportZipEnabled(boolean screenActive, boolean loadSessionActive,
                                          boolean safetyMode, boolean loaded,
                                          boolean hasSelection, boolean sessionFailed,
                                          boolean busy) {
        return screenActive && loadSessionActive && safetyMode && loaded
            && hasSelection && !sessionFailed && !busy;
    }
    static boolean exportZipEnabled(boolean screenActive, boolean loadSessionActive,
                                    boolean safetyMode, boolean hasSelection,
                                    boolean checkedAndRecoverable, boolean identityValidated,
                                    boolean sessionFailed, boolean busy) {
        return screenActive && loadSessionActive && !safetyMode && hasSelection
            && checkedAndRecoverable && identityValidated && !sessionFailed && !busy;
    }
    static int statusColor(String key) {
        if (key == null) return 0xFF7777;
        if ("gui.worldbackup.status.delete_success".equals(key)
                || "gui.worldbackup.status.metadata_saved".equals(key)
                || "gui.worldbackup.status.staging_cleaned".equals(key)
                || "gui.worldbackup.status.compact_reclaimed".equals(key)
                || "gui.worldbackup.status.migrate_success".equals(key)
                || "gui.worldbackup.status.migrate_success_none_freed".equals(key)
                || "gui.worldbackup.status.safety_restored".equals(key)
                || "gui.worldbackup.status.folder_opened".equals(key)) {
            return 0x66FF66;
        }
        if ("gui.worldbackup.status.loading".equals(key)
                || "gui.worldbackup.status.deleting".equals(key)
                || "gui.worldbackup.status.restoring".equals(key)
                || "gui.worldbackup.status.saving_metadata".equals(key)
                || "gui.worldbackup.status.compacting".equals(key)
                || "gui.worldbackup.status.migrating".equals(key)
                || "gui.worldbackup.status.migrate_noop".equals(key)
                || "gui.worldbackup.status.compact_clean".equals(key)
                || "gui.worldbackup.status.compact_blocked".equals(key)
                || "gui.worldbackup.status.compact_blocked_generic".equals(key)
                || "gui.worldbackup.status.compact_cancelled".equals(key)
                || "gui.worldbackup.status.migrate_cancelled".equals(key)
                || "gui.worldbackup.status.cancelling_maintenance".equals(key)
                || "gui.worldbackup.status.delete_warning".equals(key)
                || "worldbackup.message.busy".equals(key)) {
            return 0xFFCC66;
        }
        return 0xFF7777;
    }
    static boolean backupDestructiveEnabled(boolean hasSelection,
                                            boolean identityValidated,
                                            boolean busy, boolean loaded) {
        return loaded && hasSelection && identityValidated && !busy;
    }
    static boolean backupRestoreEnabled(boolean checkedAndValid, boolean identityValidated,
                                        boolean sessionFailed, boolean worldClosed, boolean busy) {
        return checkedAndValid && identityValidated && !sessionFailed && worldClosed && !busy;
    }
    static boolean safetyRestoreEnabled(boolean screenActive, boolean loadSessionActive,
                                        boolean safetyMode, boolean loaded, boolean hasSelection,
                                        boolean worldClosed, boolean busy) {
        return screenActive && loadSessionActive && safetyMode && loaded
            && hasSelection && worldClosed && !busy;
    }
    static int[] safetyFirstRowButtonBounds(int width) {
        int gap = 4;
        int buttonWidth = Math.max(1, Math.min(132, (width - 16 - 2 * gap) / 3));
        int left = (width - 3 * buttonWidth - 2 * gap) / 2;
        int safetyRowWidth = 3 * buttonWidth + 2 * gap;
        int safetyHalf = Math.max(1, (safetyRowWidth - gap) / 2);
        int cleanX = left + safetyHalf + gap;
        int cleanW = Math.max(1, safetyRowWidth - safetyHalf - gap);
        return new int[] { left, safetyHalf, cleanX, cleanW };
    }
    static boolean managerNavigationEnabled(boolean busy) { return !busy; }
    static String errorKey(Throwable failure) {
        return BackupErrorFormatter.key(failure);
    }
    static Object[] errorArguments(Throwable failure) {
        return BackupErrorFormatter.arguments(failure);
    }
    static final class StatusState {
        String key;
        Object[] arguments = new Object[0];
        String completedKey;
        Object[] completedArguments = new Object[0];
        void status(String key, Object[] arguments) {
            this.key = key;
            this.arguments = arguments.clone();
        }
        void completed(String key, Object[] arguments) {
            completedKey = key;
            completedArguments = arguments.clone();
        }
    }
}
