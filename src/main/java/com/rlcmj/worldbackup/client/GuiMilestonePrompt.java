package com.rlcmj.worldbackup.client;

import com.rlcmj.worldbackup.config.WorldBackupConfig;
import com.rlcmj.worldbackup.core.BackupVersion;
import com.rlcmj.worldbackup.runtime.BackupCoordinator;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.GuiTextField;
import net.minecraft.client.resources.I18n;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import org.lwjgl.input.Keyboard;

import java.io.IOException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Lightweight pause-capable in-game prompt for creating a named, locked (pinned) milestone backup.
 */
@SideOnly(Side.CLIENT)
public final class GuiMilestonePrompt extends GuiScreen {
    private static final int CONFIRM = 0;
    private static final int CANCEL = 1;
    private static final DateTimeFormatter LABEL_TIMESTAMP =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT);

    private final MinecraftServer server;
    private final BackupCoordinator coordinator;
    private GuiTextField labelField;
    private GuiButton confirmButton;
    private List<String> hintLines = Collections.emptyList();
    private boolean busy;
    private boolean invalidPaste;

    public GuiMilestonePrompt(MinecraftServer server, BackupCoordinator coordinator) {
        this.server = Objects.requireNonNull(server, "server");
        this.coordinator = Objects.requireNonNull(coordinator, "coordinator");
    }

    @Override
    public boolean doesGuiPauseGame() {
        return true;
    }

    static String defaultMilestoneLabel(long epochMillis, ZoneId zoneId, String prefixFormat) {
        ZoneId effectiveZone = zoneId == null ? ZoneId.systemDefault() : zoneId;
        String timestamp = LABEL_TIMESTAMP.format(
            Instant.ofEpochMilli(Math.max(0L, epochMillis)).atZone(effectiveZone));
        String formatted;
        try {
            formatted = String.format(Locale.ROOT,
                prefixFormat == null || prefixFormat.trim().isEmpty() ? "Milestone %s" : prefixFormat,
                timestamp);
        } catch (RuntimeException badFormat) {
            formatted = "Milestone " + timestamp;
        }
        String sanitized = BackupErrorFormatter.sanitizeDisplayText(formatted);
        if (BackupVersion.isValidLabel(sanitized)) {
            return sanitized;
        }
        return "Milestone " + timestamp;
    }

    static String evaluatePasteReplacement(String existing, int selectionStart,
                                           int selectionEnd, String clipboard) {
        if (existing == null || clipboard == null) {
            return null;
        }
        if (clipboard.length() > 2 * BackupVersion.MAX_LABEL_CODE_POINTS) {
            return null;
        }
        int first = Math.max(0, Math.min(existing.length(), Math.min(selectionStart, selectionEnd)));
        int last = Math.max(0, Math.min(existing.length(), Math.max(selectionStart, selectionEnd)));
        String candidate = existing.substring(0, first) + clipboard + existing.substring(last);
        return BackupVersion.isValidLabel(candidate) ? candidate : null;
    }

    static boolean promptLayoutFits(int width, int height, int fontHeight) {
        return width >= 140 && height >= 110 + Math.max(1, fontHeight);
    }

    static boolean canHandlePaste(boolean visible, boolean focused) {
        return visible && focused;
    }

    @Override
    public void initGui() {
        boolean firstOpen = labelField == null;
        String text = firstOpen
            ? defaultMilestoneLabel(System.currentTimeMillis(), ZoneId.systemDefault(),
                I18n.format("gui.worldbackup.milestone.default_label", "%s"))
            : labelField.getText();
        int boxWidth = Math.max(1, Math.min(300, width - 24));
        int boxLeft = (width - boxWidth) / 2;
        labelField = new GuiTextField(3, fontRenderer, boxLeft, 48, boxWidth, 20);
        labelField.setMaxStringLength(2 * BackupVersion.MAX_LABEL_CODE_POINTS);
        labelField.setText(text);
        labelField.setFocused(true);
        if (firstOpen) {
            labelField.setCursorPositionEnd();
            labelField.setSelectionPos(0);
        }

        hintLines = fontRenderer.listFormattedStringToWidth(
            I18n.format("gui.worldbackup.milestone.hint"), Math.max(24, width - 24));

        int buttonWidth = Math.max(1, Math.min(130, (width - 28) / 2));
        int left = width / 2 - buttonWidth - 3;
        confirmButton = new GuiButton(CONFIRM, left, height - 28, buttonWidth, 20,
            ProgressDisplayModel.fitText(I18n.format("gui.worldbackup.milestone.confirm"),
                Math.max(1, buttonWidth - 6), fontRenderer::getStringWidth));
        GuiButton cancelButton = new GuiButton(CANCEL, width / 2 + 3, height - 28, buttonWidth, 20,
            ProgressDisplayModel.fitText(I18n.format("gui.worldbackup.cancel"),
                Math.max(1, buttonWidth - 6), fontRenderer::getStringWidth));

        buttonList.clear();
        buttonList.add(confirmButton);
        buttonList.add(cancelButton);
        Keyboard.enableRepeatEvents(true);
        updateButtons();
    }

    @Override
    public void onGuiClosed() {
        Keyboard.enableRepeatEvents(false);
    }

    @Override
    public void updateScreen() {
        if (labelField != null) {
            labelField.updateCursorCounter();
        }
        updateButtons();
    }

    private void updateButtons() {
        if (confirmButton == null || labelField == null) {
            return;
        }
        boolean fits = promptLayoutFits(width, height, fontRenderer.FONT_HEIGHT) && hintFits();
        boolean worldReady = mc != null && mc.world != null
            && mc.getIntegratedServer() == server && WorldBackupConfig.enabled;
        String label = labelField.getText();
        confirmButton.enabled = worldReady && fits && !invalidPaste
            && BackupVersion.isValidLabel(label) && !coordinator.isBusy();
        labelField.setVisible(promptLayoutFits(width, height, fontRenderer.FONT_HEIGHT));
    }

    private boolean hintFits() {
        return 76 + hintLines.size() * (fontRenderer.FONT_HEIGHT + 2) <= height - 44;
    }

    @Override
    protected void actionPerformed(GuiButton button) {
        if (button.id == CANCEL) {
            mc.displayGuiScreen(null);
            return;
        }
        if (button.id == CONFIRM && confirmButton != null && confirmButton.enabled) {
            if (!WorldBackupConfig.enabled) {
                mc.displayGuiScreen(null);
                ClientMessages.send("worldbackup.message.disabled");
                return;
            }
            boolean accepted = coordinator.requestMilestone(server, labelField.getText());
            if (accepted) {
                mc.displayGuiScreen(null);
            } else {
                busy = true;
                updateButtons();
            }
        }
    }

    @Override
    protected void keyTyped(char typedChar, int keyCode) throws IOException {
        if (keyCode == Keyboard.KEY_ESCAPE) {
            mc.displayGuiScreen(null);
        } else if ((keyCode == Keyboard.KEY_RETURN || keyCode == Keyboard.KEY_NUMPADENTER)
                && confirmButton != null && confirmButton.enabled) {
            actionPerformed(confirmButton);
        } else if (labelField != null && isKeyComboCtrlV(keyCode)
                && canHandlePaste(labelField.getVisible(), labelField.isFocused())) {
            String clipboard = getClipboardString();
            String merged = evaluatePasteReplacement(labelField.getText(),
                labelField.getCursorPosition(), labelField.getSelectionEnd(), clipboard);
            invalidPaste = merged == null;
            if (!invalidPaste) {
                labelField.writeText(clipboard);
            }
            busy = false;
            updateButtons();
        } else if (labelField != null && labelField.getVisible()
                && labelField.textboxKeyTyped(typedChar, keyCode)) {
            busy = false;
            invalidPaste = false;
            updateButtons();
        } else {
            super.keyTyped(typedChar, keyCode);
        }
    }

    @Override
    protected void mouseClicked(int mouseX, int mouseY, int mouseButton) throws IOException {
        if (labelField != null && labelField.getVisible()) {
            labelField.mouseClicked(mouseX, mouseY, mouseButton);
        }
        super.mouseClicked(mouseX, mouseY, mouseButton);
    }

    @Override
    public void drawScreen(int mouseX, int mouseY, float partialTicks) {
        drawDefaultBackground();
        drawCenteredString(fontRenderer,
            ProgressDisplayModel.fitText(I18n.format("gui.worldbackup.milestone.title"),
                Math.max(1, width - 16), fontRenderer::getStringWidth),
            width / 2, 14, 0xFFFFFF);

        boolean fits = promptLayoutFits(width, height, fontRenderer.FONT_HEIGHT);
        if (fits && labelField != null) {
            drawString(fontRenderer,
                ProgressDisplayModel.fitText(I18n.format("gui.worldbackup.milestone.label"),
                    Math.max(1, labelField.width), fontRenderer::getStringWidth),
                (width - labelField.width) / 2, 34, 0xDDDDDD);
            labelField.drawTextBox();
        }
        if (fits && hintFits()) {
            int y = 76;
            for (String line : hintLines) {
                drawCenteredString(fontRenderer, line, width / 2, y, 0xBBBBBB);
                y += fontRenderer.FONT_HEIGHT + 2;
            }
        }

        String error = !WorldBackupConfig.enabled ? "worldbackup.message.disabled"
            : (busy || coordinator.isBusy()) ? "worldbackup.message.busy"
            : (!fits || !hintFits()) ? "gui.worldbackup.confirm_restore.resize"
            : (labelField != null && (!BackupVersion.isValidLabel(labelField.getText()) || invalidPaste))
                ? "worldbackup.error.invalid_label"
                : null;
        if (error != null && height >= 72) {
            drawCenteredString(fontRenderer,
                ProgressDisplayModel.fitText(I18n.format(error),
                    Math.max(1, width - 16), fontRenderer::getStringWidth),
                width / 2, height - 42, 0xFF7777);
        }
        super.drawScreen(mouseX, mouseY, partialTicks);
    }
}
