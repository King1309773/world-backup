package com.rlcmj.worldbackup.client;

import com.rlcmj.worldbackup.core.BackupVersion;
import com.rlcmj.worldbackup.runtime.BackupCoordinator;
import com.rlcmj.worldbackup.storage.BackupRestorer;
import com.rlcmj.worldbackup.storage.NewWorldName;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.GuiTextField;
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

@SideOnly(Side.CLIENT)
public final class GuiRestoreConfirm extends GuiScreen {
    private final GuiBackupManager manager;
    private final String worldFolder;
    private final Path repository;
    private final BackupVersion version;
    private final BackupCoordinator coordinator;
    private final boolean asNewWorld;
    private GuiTextField newWorldName;
    private String conflictingName;

    GuiRestoreConfirm(GuiBackupManager manager, String worldFolder, Path repository,
                      BackupVersion version, BackupCoordinator coordinator) {
        this(manager, worldFolder, repository, version, coordinator, false);
    }

    GuiRestoreConfirm(GuiBackupManager manager, String worldFolder, Path repository,
                      BackupVersion version, BackupCoordinator coordinator, boolean asNewWorld) {
        this.manager = manager;
        this.worldFolder = worldFolder;
        this.repository = repository;
        this.version = version;
        this.coordinator = coordinator;
        this.asNewWorld = asNewWorld;
    }

    @Override public void initGui() {
        buttonList.clear();
        if (asNewWorld) {
            String previous = newWorldName == null ? "" : newWorldName.getText();
            int fieldWidth = Math.max(1, Math.min(260, width - 20));
            newWorldName = new GuiTextField(2, fontRenderer, (width - fieldWidth) / 2, 0,
                fieldWidth, 20);
            newWorldName.setMaxStringLength(NewWorldName.MAX_UTF16_LENGTH);
            newWorldName.setText(previous);
            newWorldName.setFocused(!coordinator.isRestoreActive());
            Keyboard.enableRepeatEvents(true);
        }
        int[] layout = contentLayout(height, fontRenderer.FONT_HEIGHT, textLineCount());
        int buttonWidth = Math.max(1, Math.min(100, width / 2 - 6));
        buttonList.add(new GuiButton(0, width / 2 - buttonWidth - 2, layout[3], buttonWidth, 20,
            I18n.format("gui.worldbackup.confirm")));
        buttonList.add(new GuiButton(1, width / 2 + 2, layout[3], buttonWidth, 20,
            I18n.format("gui.worldbackup.cancel")));
        updateButtons();
    }

    @Override public void updateScreen() {
        if (asNewWorld) newWorldName.updateCursorCounter();
        updateButtons();
    }

    private void updateButtons() {
        if (buttonList.isEmpty()) return;
        boolean restoring = coordinator.isRestoreActive();
        boolean fits = confirmationFits(height, fontRenderer.FONT_HEIGHT, textLineCount());
        buttonList.get(0).enabled = mc.world == null && mc.getIntegratedServer() == null
            && !coordinator.isBusy() && fits && validName();
        buttonList.get(1).enabled = !restoring;
        if (asNewWorld) {
            newWorldName.setEnabled(!restoring && fits);
            newWorldName.setVisible(fits);
        }
    }

    @Override protected void actionPerformed(GuiButton button) throws IOException {
        if (coordinator.isRestoreActive()) return;
        if (button.id == 1) {
            manager.cancelRestoreConfirmation(this);
            return;
        }
        if (button.id != 0 || !button.enabled || !validName() || mc.world != null
                || mc.getIntegratedServer() != null
                || !confirmationFits(height, fontRenderer.FONT_HEIGHT, textLineCount())) return;
        Path game = mc.gameDir.toPath();
        String submittedName = asNewWorld ? newWorldName.getText() : null;
        boolean[] completionDelivered = { false };
        boolean accepted = coordinator.requestRestore(
            progress -> {
                if (mc.world != null || mc.getIntegratedServer() != null) {
                    throw new IllegalStateException("world became active before restore");
                }
                BackupRestorer restorer = new BackupRestorer();
                return asNewWorld
                    ? restorer.restoreAsNewWorld(game, game.resolve("saves"), worldFolder,
                        repository, version.getId(), submittedName, progress)
                    : restorer.restore(game, game.resolve("saves"), worldFolder,
                        repository, version.getId(), progress);
            },
            new BackupCoordinator.RestoreCallback() {
                @Override public void succeeded(Path restored) {
                    completionDelivered[0] = true;
                    manager.restoreSucceeded();
                    mc.displayGuiScreen(manager);
                }
                @Override public void failed(Throwable failure) {
                    completionDelivered[0] = true;
                    if (asNewWorld && "worldbackup.error.new_world_exists".equals(BackupErrorFormatter.key(failure))
                            && mc.currentScreen == GuiRestoreConfirm.this) {
                        conflictingName = submittedName;
                        manager.restoreNeedsNewName();
                        newWorldName.setFocused(true);
                        updateButtons();
                        return;
                    }
                    manager.restoreFailed(failure);
                    mc.displayGuiScreen(manager);
                }
            });
        if (accepted && !completionDelivered[0]) manager.beginRestore(this);
        else if (!completionDelivered[0]) manager.setStatus("worldbackup.message.busy");
        updateButtons();
    }

    @Override protected void keyTyped(char typedChar, int keyCode) throws IOException {
        if (coordinator.isRestoreActive()) return;
        if (keyCode == Keyboard.KEY_ESCAPE) {
            manager.cancelRestoreConfirmation(this);
        } else if (asNewWorld) {
            if (keyCode == Keyboard.KEY_RETURN || keyCode == Keyboard.KEY_NUMPADENTER) {
                actionPerformed(buttonList.get(0));
            } else if (newWorldName.getVisible()) {
                newWorldName.textboxKeyTyped(typedChar, keyCode);
            }
        } else {
            super.keyTyped(typedChar, keyCode);
        }
        updateButtons();
    }

    @Override protected void mouseClicked(int mouseX, int mouseY, int mouseButton) throws IOException {
        if (coordinator.isRestoreActive()) return;
        if (asNewWorld && newWorldName.getVisible()) newWorldName.mouseClicked(mouseX, mouseY, mouseButton);
        super.mouseClicked(mouseX, mouseY, mouseButton);
    }

    @Override public void onGuiClosed() {
        if (asNewWorld) Keyboard.enableRepeatEvents(false);
        manager.abandonRestoreConfirmation(this);
        super.onGuiClosed();
    }

    @Override public void drawScreen(int mouseX, int mouseY, float partialTicks) {
        drawDefaultBackground();
        List<String> target = targetLines();
        List<String> warning = warningLines();
        List<String> error = nameErrorLines();
        int textLines = textLineCount(target, warning, error);
        int[] layout = contentLayout(height, fontRenderer.FONT_HEIGHT, textLines);
        for (GuiButton button : buttonList) button.y = layout[3];
        int line = Math.max(1, fontRenderer.FONT_HEIGHT) + 3;
        String title = asNewWorld ? "gui.worldbackup.confirm_new_world.title"
            : "gui.worldbackup.confirm_restore.title";
        drawConfirmationLine(fit(I18n.format(title)),
            layout[0], 0xFFFFFF, layout[4]);
        int textY = layout[0] + line;
        for (String text : target) {
            drawConfirmationLine(text, textY, 0xDDDDDD, layout[4]);
            textY += line;
        }
        for (String text : warning) {
            drawConfirmationLine(text, textY, 0xFFCC66, layout[4]);
            textY += line;
        }
        if (confirmationFits(height, fontRenderer.FONT_HEIGHT, textLines)) {
            if (asNewWorld) {
                drawConfirmationLine(fit(I18n.format("gui.worldbackup.confirm_new_world.name")),
                    textY, 0xDDDDDD, layout[4]);
                newWorldName.y = textY + line;
                newWorldName.drawTextBox();
                int errorY = newWorldName.y + 23;
                for (String text : error) {
                    drawConfirmationLine(text, errorY, 0xFF7777, layout[4]);
                    errorY += line;
                }
            }
        } else {
            drawConfirmationLine(fit(I18n.format("gui.worldbackup.confirm_restore.resize")),
                layout[3] - line - 1, 0xFFCC66, layout[3] - 3);
        }
        if (coordinator.isRestoreActive()) {
            int left = Math.max(8, width / 2 - 210);
            int right = Math.min(width - 8, width / 2 + 210);
            ProgressRenderer.draw(fontRenderer, coordinator.getRestoreProgress(), left,
                layout[1], Math.max(0, right - left), layout[2], System.nanoTime());
        }
        updateButtons();
        super.drawScreen(mouseX, mouseY, partialTicks);
    }

    private String fit(String text) {
        return fontRenderer.trimStringToWidth(text, Math.max(1, width - 16));
    }

    private void drawConfirmationLine(String text, int y, int color, int bottom) {
        if (textLineVisible(y, fontRenderer.FONT_HEIGHT, bottom)) {
            drawCenteredString(fontRenderer, text, width / 2, y, color);
        }
    }

    private List<String> targetLines() {
        String time = DateFormat.getDateTimeInstance().format(new Date(version.getCreatedAt()));
        RestoreConfirmationFormatter.Translation translation = (key, arguments) -> I18n.format(key, arguments);
        String message = asNewWorld
            ? RestoreConfirmationFormatter.formatNewWorld(time, worldFolder, translation)
            : RestoreConfirmationFormatter.format(time, worldFolder, translation);
        return fontRenderer.listFormattedStringToWidth(message, Math.max(1, width - 16));
    }

    private List<String> warningLines() {
        String key = asNewWorld ? "gui.worldbackup.confirm_new_world.details" : "gui.worldbackup.confirm_restore.safety";
        return fontRenderer.listFormattedStringToWidth(I18n.format(key),
            Math.max(1, width - 16));
    }

    private boolean validName() {
        if (!asNewWorld) return true;
        String name = newWorldName.getText();
        return NewWorldName.isValid(name) && !name.equalsIgnoreCase(conflictingName);
    }

    private List<String> nameErrorLines() {
        if (!asNewWorld) return Collections.emptyList();
        String name = newWorldName.getText();
        String error;
        if (name.equalsIgnoreCase(conflictingName)) {
            error = RestoreConfirmationFormatter.formatConflict(
                conflictingName, (key, arguments) -> I18n.format(key, arguments));
        } else if (!name.isEmpty() && !NewWorldName.isValid(name)) {
            error = I18n.format("worldbackup.error.new_world_name");
        } else {
            return Collections.emptyList();
        }
        return fontRenderer.listFormattedStringToWidth(error, Math.max(1, width - 16));
    }

    private int textLineCount() { return textLineCount(targetLines(), warningLines(), nameErrorLines()); }

    private int textLineCount(List<String> target, List<String> warning, List<String> error) {
        int line = Math.max(1, fontRenderer.FONT_HEIGHT) + 3;
        int base = 1 + target.size() + warning.size();
        if (!asNewWorld) return base;
        base += 1 + (23 + line - 1) / line;
        int availableLines = Math.max(0, (height - 24) / line - base);
        return base + Math.min(error.size(), availableLines);
    }

    /** Text top, panel top/height, button top and visible text bottom. */
    static int[] contentLayout(int height, int fontHeight) {
        return contentLayout(height, fontHeight, 3);
    }

    static int[] contentLayout(int height, int fontHeight, int textLines) {
        int textHeight = Math.max(1, textLines) * (Math.max(1, fontHeight) + 3);
        int panelHeight = ProgressDisplayModel.height(fontHeight);
        int preferred = textHeight + 4 + panelHeight + 6 + 20;
        int top = Math.max(0, (height - preferred) / 2);
        int panelTop = top + textHeight + 4;
        int buttons = Math.max(0, Math.min(height - 20, panelTop + panelHeight + 6));
        boolean fits = confirmationFits(height, fontHeight, textLines);
        int textBottom = fits ? top + textHeight
            : Math.max(0, buttons - (Math.max(1, fontHeight) + 3) - 5);
        panelTop = Math.min(panelTop, Math.max(0, buttons - 4));
        return new int[] { top, panelTop,
            fits ? Math.max(0, Math.min(panelHeight, buttons - 4 - panelTop)) : 0,
            buttons, textBottom };
    }

    static boolean confirmationFits(int height, int fontHeight, int textLines) {
        long textHeight = (long) Math.max(1, textLines) * (Math.max(1, fontHeight) + 3);
        return textHeight + 4 <= Math.max(0, height - 20);
    }

    static boolean textLineVisible(int y, int fontHeight, int bottom) {
        return y >= 0 && (long) y + Math.max(1, fontHeight) <= bottom;
    }
}
