package com.rlcmj.worldbackup.client;

import com.rlcmj.worldbackup.core.BackupVersion;
import com.rlcmj.worldbackup.progress.ProgressSnapshot;
import com.rlcmj.worldbackup.runtime.BackupCoordinator;
import com.rlcmj.worldbackup.storage.SafetyCopyStore;
import com.rlcmj.worldbackup.storage.WorldZipExporter;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.resources.I18n;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import org.lwjgl.input.Keyboard;

import java.io.IOException;
import java.nio.file.Path;
import java.text.DateFormat;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Cancellable standalone world ZIP export screen reachable from {@link GuiBackupManager}
 * or {@link GuiBackupDetails}.
 */
@SideOnly(Side.CLIENT)
public final class GuiExportZip extends GuiScreen {
    private static final int PRIMARY = 0;
    private static final int SECONDARY = 1;

    private enum State {
        READY,
        RUNNING,
        SUCCEEDED,
        CANCELLED,
        FAILED
    }

    private final GuiScreen parent;
    private final String worldFolder;
    private final Path repository;
    private final BackupVersion version;
    private final String safetyCopyName;
    private final BackupCoordinator coordinator;
    private final DateFormat entryDateFormat = DateFormat.getDateTimeInstance(
        DateFormat.MEDIUM, DateFormat.MEDIUM, Locale.getDefault());

    private State state = State.READY;
    private boolean exportAttemptStarted;
    private WorldZipExporter.ExportResult exportedResult;
    private Throwable exportFailure;
    private String statusMessageKey;
    private Object[] statusArguments = new Object[0];
    private GuiButton primaryButton;
    private GuiButton secondaryButton;
    private List<String> infoLines = Collections.emptyList();

    GuiExportZip(GuiScreen parent, String worldFolder, Path repository,
                 BackupVersion version, BackupCoordinator coordinator) {
        this.parent = Objects.requireNonNull(parent, "parent");
        this.worldFolder = Objects.requireNonNull(worldFolder, "worldFolder");
        this.repository = Objects.requireNonNull(repository, "repository");
        this.version = Objects.requireNonNull(version, "version");
        this.safetyCopyName = null;
        this.coordinator = Objects.requireNonNull(coordinator, "coordinator");
    }

    private GuiExportZip(GuiScreen parent, String worldFolder, String safetyCopyName,
                         BackupCoordinator coordinator) {
        this.parent = Objects.requireNonNull(parent, "parent");
        this.worldFolder = Objects.requireNonNull(worldFolder, "worldFolder");
        this.repository = null;
        this.version = null;
        this.safetyCopyName = Objects.requireNonNull(safetyCopyName, "safetyCopyName");
        this.coordinator = Objects.requireNonNull(coordinator, "coordinator");
    }

    static GuiExportZip forSafetyCopy(GuiScreen parent, String worldFolder,
                                      String safetyCopyName, BackupCoordinator coordinator) {
        return new GuiExportZip(parent, worldFolder, safetyCopyName, coordinator);
    }

    static boolean exportLayoutFits(int width, int height, int fontHeight) {
        return width >= 160 && height >= 120 + 2 * Math.max(1, fontHeight);
    }

    static boolean shouldShowProgress(boolean readyState, boolean startedAttempt) {
        return !readyState && startedAttempt;
    }

    static int succeededOutcomeColor(String statusKey) {
        return statusKey != null && statusKey.startsWith("worldbackup.error.")
            ? 0xFF7777 : 0x66FF66;
    }

    @Override
    public void initGui() {
        buttonList.clear();
        int buttonWidth = Math.max(1, Math.min(132, (width - 28) / 2));
        primaryButton = new GuiButton(PRIMARY, width / 2 - buttonWidth - 3, height - 28,
            buttonWidth, 20, "");
        secondaryButton = new GuiButton(SECONDARY, width / 2 + 3, height - 28,
            buttonWidth, 20, "");
        buttonList.add(primaryButton);
        buttonList.add(secondaryButton);

        String sourceLine;
        if (safetyCopyName != null) {
            long ts = SafetyCopyStore.parseTimestampMillis(worldFolder, safetyCopyName);
            String safeCopyText = BackupErrorFormatter.sanitizeDisplayText(safetyCopyName);
            String label = ts >= 0L
                ? entryDateFormat.format(new Date(ts)) + " (" + safeCopyText + ")"
                : safeCopyText;
            sourceLine = I18n.format("gui.worldbackup.export.source_safety",
                BackupErrorFormatter.sanitizeDisplayText(worldFolder), label);
        } else {
            String timeText = entryDateFormat.format(new Date(version.getCreatedAt()));
            String label = version.getLabel();
            String sourceName = label.isEmpty() ? timeText
                : BackupErrorFormatter.sanitizeDisplayText(label) + " (" + timeText + ")";
            sourceLine = I18n.format("gui.worldbackup.export.source",
                BackupErrorFormatter.sanitizeDisplayText(worldFolder), sourceName);
        }
        String rawInfo = sourceLine
            + "\n" + I18n.format("gui.worldbackup.export.destination",
                WorldZipExporter.EXPORTS_DIR_NAME + "/")
            + "\n" + I18n.format("gui.worldbackup.export.details");
        infoLines = fontRenderer.listFormattedStringToWidth(rawInfo, Math.max(32, Math.min(360, width - 24)));
        updateButtons();
    }

    @Override
    public void updateScreen() {
        updateButtons();
    }

    private void updateButtons() {
        if (primaryButton == null || secondaryButton == null) {
            return;
        }
        boolean fits = exportLayoutFits(width, height, fontRenderer.FONT_HEIGHT);
        boolean active = state == State.RUNNING || coordinator.isExportActive();
        if (state == State.SUCCEEDED) {
            primaryButton.displayString = fitButton("gui.worldbackup.export.open_folder", primaryButton.width);
            primaryButton.enabled = !active;
            secondaryButton.displayString = fitButton("gui.worldbackup.done", secondaryButton.width);
            secondaryButton.enabled = !active;
        } else if (active) {
            primaryButton.displayString = fitButton("gui.worldbackup.export.start", primaryButton.width);
            primaryButton.enabled = false;
            secondaryButton.displayString = fitButton("gui.worldbackup.cancel", secondaryButton.width);
            secondaryButton.enabled = true;
        } else {
            primaryButton.displayString = fitButton("gui.worldbackup.export.start", primaryButton.width);
            primaryButton.enabled = fits && !coordinator.isBusy();
            secondaryButton.displayString = fitButton(
                state == State.READY ? "gui.worldbackup.cancel" : "gui.worldbackup.done",
                secondaryButton.width);
            secondaryButton.enabled = true;
        }
    }

    private String fitButton(String key, int buttonWidth) {
        return ProgressDisplayModel.fitText(I18n.format(key),
            Math.max(1, buttonWidth - 6), fontRenderer::getStringWidth);
    }

    @Override
    protected void actionPerformed(GuiButton button) {
        if (!button.enabled) {
            return;
        }
        if (button.id == SECONDARY) {
            if (state == State.RUNNING || coordinator.isExportActive()) {
                coordinator.cancelExport();
            } else {
                mc.displayGuiScreen(parent);
            }
            updateButtons();
            return;
        }
        if (button.id == PRIMARY) {
            if (state == State.SUCCEEDED) {
                openExportsFolder();
            } else if (state != State.RUNNING && !coordinator.isBusy()
                    && exportLayoutFits(width, height, fontRenderer.FONT_HEIGHT)) {
                startExport();
            }
            updateButtons();
        }
    }

    private void startExport() {
        final Path gameDir = mc.gameDir.toPath();
        state = State.RUNNING;
        exportAttemptStarted = false;
        exportedResult = null;
        exportFailure = null;
        statusMessageKey = null;
        statusArguments = new Object[0];
        boolean accepted = coordinator.requestExport(
            (cancellation, progress) -> safetyCopyName != null
                ? new WorldZipExporter().exportSafetyCopyZip(
                    gameDir, worldFolder, safetyCopyName, cancellation, progress)
                : new WorldZipExporter().exportWorldZip(
                    gameDir, worldFolder, repository, version.getId(), cancellation, progress),
            new BackupCoordinator.ExportCallback() {
                @Override
                public void succeeded(WorldZipExporter.ExportResult result) {
                    state = State.SUCCEEDED;
                    exportedResult = result;
                    exportFailure = null;
                    statusMessageKey = null;
                    updateButtons();
                }

                @Override
                public void cancelled() {
                    state = State.CANCELLED;
                    exportFailure = null;
                    statusMessageKey = "worldbackup.error.cancelled";
                    statusArguments = new Object[0];
                    updateButtons();
                }

                @Override
                public void failed(Throwable failure) {
                    state = State.FAILED;
                    exportFailure = failure;
                    statusMessageKey = null;
                    updateButtons();
                }
            });
        if (accepted) {
            exportAttemptStarted = true;
        } else {
            state = State.FAILED;
            statusMessageKey = "worldbackup.message.busy";
            statusArguments = new Object[0];
        }
    }

    private void openExportsFolder() {
        try {
            Path dir = new WorldZipExporter().prepareExportsDirectoryToOpen(mc.gameDir.toPath());
            OpenGlHelper.openFile(dir.toFile());
            statusMessageKey = "gui.worldbackup.status.folder_opened";
            statusArguments = new Object[0];
        } catch (Throwable failure) {
            statusMessageKey = BackupErrorFormatter.key(failure);
            statusArguments = BackupErrorFormatter.arguments(failure);
        }
    }

    @Override
    protected void keyTyped(char typedChar, int keyCode) throws IOException {
        if (keyCode == Keyboard.KEY_ESCAPE) {
            if (state == State.RUNNING || coordinator.isExportActive()) {
                coordinator.cancelExport();
            } else {
                mc.displayGuiScreen(parent);
            }
            updateButtons();
            return;
        }
        if ((keyCode == Keyboard.KEY_RETURN || keyCode == Keyboard.KEY_NUMPADENTER)
                && state == State.READY && primaryButton != null && primaryButton.enabled) {
            actionPerformed(primaryButton);
            return;
        }
        super.keyTyped(typedChar, keyCode);
    }

    @Override
    public void drawScreen(int mouseX, int mouseY, float partialTicks) {
        drawDefaultBackground();
        drawCenteredString(fontRenderer,
            ProgressDisplayModel.fitText(I18n.format("gui.worldbackup.export.title"),
                Math.max(1, width - 16), fontRenderer::getStringWidth),
            width / 2, 14, 0xFFFFFF);

        boolean fits = exportLayoutFits(width, height, fontRenderer.FONT_HEIGHT);
        int cursorY = 34;
        int bottomLimit = height - 44;
        if (fits) {
            for (String line : infoLines) {
                if (cursorY + fontRenderer.FONT_HEIGHT > bottomLimit - 54) {
                    break;
                }
                drawCenteredString(fontRenderer, line, width / 2, cursorY, 0xCCCCCC);
                cursorY += fontRenderer.FONT_HEIGHT + 3;
            }
        }

        ProgressSnapshot snapshot = shouldShowProgress(state == State.READY, exportAttemptStarted)
            ? coordinator.getExportProgress() : null;
        if (snapshot != null) {
            int panelWidth = Math.max(80, Math.min(320, width - 24));
            int panelHeight = Math.min(ProgressRenderer.getHeight(fontRenderer),
                Math.max(0, bottomLimit - cursorY - 4));
            if (panelHeight >= 16) {
                ProgressRenderer.draw(fontRenderer, snapshot, (width - panelWidth) / 2,
                    cursorY + 4, panelWidth, panelHeight, System.nanoTime());
                cursorY += panelHeight + 8;
            }
        }

        String outcomeLine = null;
        int outcomeColor = 0xFF7777;
        if (!fits && state == State.READY) {
            outcomeLine = I18n.format("gui.worldbackup.confirm_restore.resize");
            outcomeColor = 0xFFCC66;
        } else if (state == State.SUCCEEDED && exportedResult != null) {
            outcomeLine = I18n.format("gui.worldbackup.export.succeeded",
                BackupErrorFormatter.sanitizeDisplayText(exportedResult.getFileName()),
                BackupManagerHeaderFormatter.formatBytes(exportedResult.getZipBytes()));
            outcomeColor = succeededOutcomeColor(statusMessageKey);
            if (statusMessageKey != null) {
                String sub = BackupErrorFormatter.format(statusMessageKey, statusArguments,
                    (k, v) -> I18n.format(k, v));
                outcomeLine = outcomeLine + " · " + sub;
            }
        } else if (state == State.CANCELLED) {
            outcomeLine = I18n.format("worldbackup.error.cancelled");
            outcomeColor = 0xFFCC66;
        } else if (state == State.FAILED) {
            outcomeLine = exportFailure != null
                ? BackupErrorFormatter.format(exportFailure, (k, v) -> I18n.format(k, v))
                : statusMessageKey != null
                    ? BackupErrorFormatter.format(statusMessageKey, statusArguments,
                        (k, v) -> I18n.format(k, v))
                    : I18n.format("worldbackup.error.archive_write");
            outcomeColor = 0xFF7777;
        }

        if (outcomeLine != null && height >= 72) {
            drawCenteredString(fontRenderer,
                ProgressDisplayModel.fitText(outcomeLine, Math.max(1, width - 16),
                    fontRenderer::getStringWidth),
                width / 2, height - 42, outcomeColor);
        }
        super.drawScreen(mouseX, mouseY, partialTicks);
    }
}
