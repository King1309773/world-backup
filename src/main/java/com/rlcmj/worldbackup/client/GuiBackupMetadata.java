package com.rlcmj.worldbackup.client;

import com.rlcmj.worldbackup.core.BackupVersion;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.GuiTextField;
import net.minecraft.client.resources.I18n;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import org.lwjgl.input.Keyboard;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

@SideOnly(Side.CLIENT)
final class GuiBackupMetadata extends GuiScreen {
    private static final int SAVE = 0;
    private static final int CANCEL = 1;
    private static final int PIN = 2;
    private final GuiBackupManager manager;
    private final Path repository;
    private final BackupVersion version;
    private GuiTextField labelField;
    private GuiButton save;
    private GuiButton pin;
    private boolean pinned;
    private boolean busy;
    private boolean invalidPaste;
    private List<String> upgradeHint;
    private int pinY;

    GuiBackupMetadata(GuiBackupManager manager, Path repository, BackupVersion version) {
        this.manager = manager;
        this.repository = repository;
        this.version = version;
        this.pinned = version.isPinned();
    }

    @Override public void initGui() {
        String label = labelField == null ? version.getLabel() : labelField.getText();
        int boxWidth = Math.max(1, Math.min(320, width - 24));
        int boxLeft = (width - boxWidth) / 2;
        labelField = new GuiTextField(3, fontRenderer, boxLeft, 46, boxWidth, 20);
        labelField.setMaxStringLength(2 * BackupVersion.MAX_LABEL_CODE_POINTS);
        labelField.setText(label);
        labelField.setFocused(true);
        pinY = 72;
        pin = new GuiButton(PIN, boxLeft, pinY, boxWidth, 20, pinText());
        upgradeHint = fontRenderer.listFormattedStringToWidth(I18n.format(
            "gui.worldbackup.metadata.upgrade"), Math.max(24, width - 24));

        int buttonWidth = Math.max(1, Math.min(120, (width - 28) / 2));
        int left = width / 2 - buttonWidth - 3;
        save = new GuiButton(SAVE, left, height - 27, buttonWidth, 20,
            I18n.format("gui.worldbackup.metadata.save"));
        buttonList.clear();
        buttonList.add(pin);
        buttonList.add(save);
        buttonList.add(new GuiButton(CANCEL, width / 2 + 3, height - 27, buttonWidth, 20,
            I18n.format("gui.worldbackup.cancel")));
        Keyboard.enableRepeatEvents(true);
        updateButtons();
    }

    @Override public void onGuiClosed() {
        Keyboard.enableRepeatEvents(false);
    }

    @Override public void updateScreen() {
        labelField.updateCursorCounter();
        updateButtons();
    }

    private void updateButtons() {
        String label = labelField.getText();
        boolean changed = pinned != version.isPinned() || !label.equals(version.getLabel());
        save.enabled = changed && !invalidPaste && BackupVersion.isValidLabel(label) && hintFits();
        pin.enabled = pinY + pin.height < height - 31;
    }

    private boolean hintFits() {
        return 101 + upgradeHint.size() * (fontRenderer.FONT_HEIGHT + 2) <= height - 43;
    }

    @Override protected void actionPerformed(GuiButton button) {
        if (button.id == CANCEL) {
            mc.displayGuiScreen(manager);
        } else if (button.id == PIN) {
            pinned = !pinned;
            pin.displayString = pinText();
            busy = false;
        } else if (button.id == SAVE && save.enabled) {
            busy = !manager.saveMetadata(repository, version, labelField.getText(), pinned);
        }
        updateButtons();
    }

    @Override protected void keyTyped(char typedChar, int keyCode) throws IOException {
        if (keyCode == Keyboard.KEY_ESCAPE) {
            mc.displayGuiScreen(manager);
        } else if ((keyCode == Keyboard.KEY_RETURN || keyCode == Keyboard.KEY_NUMPADENTER) && save.enabled) {
            actionPerformed(save);
        } else if (isKeyComboCtrlV(keyCode) && labelField.isFocused()) {
            String clipboard = getClipboardString();
            String old = labelField.getText();
            int first = Math.min(labelField.getCursorPosition(), labelField.getSelectionEnd());
            int last = Math.max(labelField.getCursorPosition(), labelField.getSelectionEnd());
            String replacement = clipboard.length() <= 2 * BackupVersion.MAX_LABEL_CODE_POINTS
                ? old.substring(0, first) + clipboard + old.substring(last) : null;
            invalidPaste = !BackupVersion.isValidLabel(replacement);
            if (!invalidPaste) labelField.writeText(clipboard);
            busy = false;
            updateButtons();
        } else if (labelField.textboxKeyTyped(typedChar, keyCode)) {
            busy = false;
            invalidPaste = false;
            updateButtons();
        } else {
            super.keyTyped(typedChar, keyCode);
        }
    }

    @Override protected void mouseClicked(int mouseX, int mouseY, int mouseButton) throws IOException {
        labelField.mouseClicked(mouseX, mouseY, mouseButton);
        super.mouseClicked(mouseX, mouseY, mouseButton);
    }

    @Override public void drawScreen(int mouseX, int mouseY, float partialTicks) {
        drawDefaultBackground();
        drawCenteredString(fontRenderer, I18n.format("gui.worldbackup.metadata.title"), width / 2, 12, 0xFFFFFF);
        if (height >= 117) {
            drawString(fontRenderer, I18n.format("gui.worldbackup.metadata.label"),
                (width - labelField.width) / 2, 32, 0xDDDDDD);
            labelField.drawTextBox();
        }
        if (hintFits()) {
            int y = 101;
            for (String line : upgradeHint) {
                drawCenteredString(fontRenderer, line, width / 2, y, 0xFFCC66);
                y += fontRenderer.FONT_HEIGHT + 2;
            }
        }
        String error = busy ? "worldbackup.message.busy" : !hintFits()
            ? "gui.worldbackup.confirm_restore.resize" : !BackupVersion.isValidLabel(labelField.getText())
                || invalidPaste ? "worldbackup.error.invalid_label" : null;
        if (error != null && height >= 76) {
            drawCenteredString(fontRenderer, fontRenderer.trimStringToWidth(I18n.format(error),
                Math.max(1, width - 16)), width / 2, height - 41, 0xFF7777);
        }
        pin.visible = pin.enabled;
        super.drawScreen(mouseX, mouseY, partialTicks);
    }

    private String pinText() {
        return I18n.format(pinned ? "gui.worldbackup.metadata.pin_on" : "gui.worldbackup.metadata.pin_off");
    }
}
