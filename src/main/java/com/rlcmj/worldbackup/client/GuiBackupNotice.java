package com.rlcmj.worldbackup.client;

import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.resources.I18n;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import org.lwjgl.input.Keyboard;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

@SideOnly(Side.CLIENT)
final class GuiBackupNotice extends GuiScreen {
    private final GuiScreen parent;
    private final String message;
    private final List<String> lines = new ArrayList<>();
    private int page;

    GuiBackupNotice(GuiScreen parent, String message) {
        this.parent = parent;
        this.message = message;
    }

    @Override public void initGui() {
        lines.clear();
        for (String paragraph : message.split("\\n", -1)) {
            if (paragraph.isEmpty()) lines.add("");
            else lines.addAll(fontRenderer.listFormattedStringToWidth(paragraph, Math.max(24, width - 32)));
        }
        page = Math.min(page, pageCount() - 1);
        buttonList.clear();
        buttonList.add(new GuiButton(0, width / 2 - 43, height - 27, 86, 20,
            I18n.format("gui.worldbackup.done")));
        GuiButton previous = new GuiButton(1, width / 2 - 78, height - 27, 30, 20, "<");
        GuiButton next = new GuiButton(2, width / 2 + 48, height - 27, 30, 20, ">");
        previous.visible = next.visible = pageCount() > 1;
        buttonList.add(previous);
        buttonList.add(next);
        updateButtons();
    }

    private int linesPerPage() {
        return Math.max(1, (height - 66) / (fontRenderer.FONT_HEIGHT + 3));
    }

    private int pageCount() {
        return Math.max(1, (lines.size() + linesPerPage() - 1) / linesPerPage());
    }

    private void updateButtons() {
        buttonList.get(1).enabled = page > 0;
        buttonList.get(2).enabled = page + 1 < pageCount();
    }

    @Override protected void actionPerformed(GuiButton button) {
        if (button.id == 0) mc.displayGuiScreen(parent);
        if (button.id == 1 && page > 0) page--;
        if (button.id == 2 && page + 1 < pageCount()) page++;
        updateButtons();
    }

    @Override protected void keyTyped(char typedChar, int keyCode) throws IOException {
        if (keyCode == Keyboard.KEY_ESCAPE) mc.displayGuiScreen(parent);
        else super.keyTyped(typedChar, keyCode);
    }

    @Override public void drawScreen(int mouseX, int mouseY, float partialTicks) {
        drawDefaultBackground();
        drawCenteredString(fontRenderer, I18n.format("gui.worldbackup.error_details"), width / 2, 12, 0xFFFFFF);
        int count = linesPerPage();
        int first = page * count;
        for (int index = first; index < Math.min(first + count, lines.size()); index++) {
            int y = 34 + (index - first) * (fontRenderer.FONT_HEIGHT + 3);
            if (y + fontRenderer.FONT_HEIGHT <= height - 32) drawString(fontRenderer, lines.get(index), 16, y, 0xDDDDDD);
        }
        super.drawScreen(mouseX, mouseY, partialTicks);
    }
}
