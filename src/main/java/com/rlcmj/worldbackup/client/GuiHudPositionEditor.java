package com.rlcmj.worldbackup.client;

import com.rlcmj.worldbackup.WorldBackup;
import com.rlcmj.worldbackup.config.BackupProgressPosition;
import com.rlcmj.worldbackup.config.BackupProgressStyle;
import com.rlcmj.worldbackup.config.ConfigSnapshot;
import com.rlcmj.worldbackup.config.WorldBackupConfig;
import com.rlcmj.worldbackup.progress.OperationProgress;
import com.rlcmj.worldbackup.progress.ProgressKind;
import com.rlcmj.worldbackup.progress.ProgressSnapshot;
import com.rlcmj.worldbackup.progress.ProgressStage;
import com.rlcmj.worldbackup.progress.ProgressStep;
import com.rlcmj.worldbackup.progress.ProgressUnit;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.resources.I18n;
import net.minecraftforge.common.config.Config;
import net.minecraftforge.common.config.ConfigManager;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import org.lwjgl.input.Keyboard;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Interactive visual editor for positioning and previewing the in-world backup HUD.
 */
@SideOnly(Side.CLIENT)
public final class GuiHudPositionEditor extends GuiScreen {
    private static final int BTN_STYLE = 1;
    private static final int BTN_PREVIEW = 2;
    private static final int BTN_RESET = 3;
    private static final int BTN_SAVE = 4;
    private static final int BTN_CANCEL = 5;
    private static final int TOOLBAR_HEIGHT = 44;
    private static final int GRAB_HALO = 4;
    private static final PreviewSample[] PREVIEW_SAMPLES = buildPreviewSamples();

    private final GuiScreen grandParentScreen;
    private BackupProgressStyle workingStyle;
    private BackupProgressPosition workingPosition;
    private int workingOffsetX;
    private int workingOffsetY;
    private int previewIndex;

    private GuiButton styleButton;
    private GuiButton previewButton;
    private GuiButton resetButton;
    private GuiButton saveButton;
    private GuiButton cancelButton;

    private boolean dragging;
    private int dragGrabDx;
    private int dragGrabDy;

    public GuiHudPositionEditor(GuiScreen grandParentScreen) {
        this.grandParentScreen = grandParentScreen;
        this.workingStyle = WorldBackupConfig.backupProgressStyle == null
            ? BackupProgressStyle.COMPACT : WorldBackupConfig.backupProgressStyle;
        this.workingPosition = WorldBackupConfig.backupProgressPosition == null
            ? BackupProgressPosition.TOP_LEFT : WorldBackupConfig.backupProgressPosition;
        this.workingOffsetX = ConfigSnapshot.clampDisplayOffset(WorldBackupConfig.backupProgressOffsetX);
        this.workingOffsetY = ConfigSnapshot.clampDisplayOffset(WorldBackupConfig.backupProgressOffsetY);
    }

    @Override
    public void initGui() {
        Keyboard.enableRepeatEvents(true);
        buttonList.clear();
        int centerX = width / 2;
        int topWidth = Math.min(152, Math.max(90, (width - 20) / 2));
        int bottomWidth = Math.min(98, Math.max(60, (width - 24) / 3));
        int defaultTop = defaultToolbarTop();

        styleButton = new GuiButton(BTN_STYLE, centerX - topWidth - 2, defaultTop, topWidth, 20, "");
        previewButton = new GuiButton(BTN_PREVIEW, centerX + 2, defaultTop, topWidth, 20, "");
        int row2Y = defaultTop + 24;
        int totalBottom = bottomWidth * 3 + 8;
        int row2Start = centerX - totalBottom / 2;
        resetButton = new GuiButton(BTN_RESET, row2Start, row2Y, bottomWidth, 20,
            fitButtonCaption(I18n.format("gui.worldbackup.hud_editor.reset"), bottomWidth,
                fontRenderer::getStringWidth));
        saveButton = new GuiButton(BTN_SAVE, row2Start + bottomWidth + 4, row2Y, bottomWidth, 20,
            fitButtonCaption(I18n.format("gui.worldbackup.hud_editor.save"), bottomWidth,
                fontRenderer::getStringWidth));
        cancelButton = new GuiButton(BTN_CANCEL, row2Start + (bottomWidth + 4) * 2, row2Y, bottomWidth, 20,
            fitButtonCaption(I18n.format("gui.worldbackup.cancel"), bottomWidth,
                fontRenderer::getStringWidth));

        buttonList.add(styleButton);
        buttonList.add(previewButton);
        buttonList.add(resetButton);
        buttonList.add(saveButton);
        buttonList.add(cancelButton);
        refreshButtonCaptions();
    }

    @Override
    public void onGuiClosed() {
        Keyboard.enableRepeatEvents(false);
    }

    private int defaultToolbarTop() {
        return Math.max(28, height - TOOLBAR_HEIGHT - 22);
    }

    static String fitButtonCaption(String raw, int buttonWidth,
                                   java.util.function.ToIntFunction<String> widthFn) {
        return ProgressDisplayModel.fitText(raw, Math.max(0, buttonWidth - 8), widthFn);
    }

    private void refreshButtonCaptions() {
        if (styleButton != null) {
            String styleName = I18n.format(WorldBackupGuiFactory.styleTranslationKey(workingStyle.name()));
            String raw = I18n.format("gui.worldbackup.hud_editor.style", styleName);
            styleButton.displayString = fontRenderer == null ? raw
                : fitButtonCaption(raw, styleButton.width, fontRenderer::getStringWidth);
        }
        if (previewButton != null) {
            PreviewSample sample = currentSample();
            String raw = I18n.format("gui.worldbackup.hud_editor.preview",
                I18n.format(sample.labelKey));
            previewButton.displayString = fontRenderer == null ? raw
                : fitButtonCaption(raw, previewButton.width, fontRenderer::getStringWidth);
        }
    }

    private void updateToolbarVerticalPlacement(BackupHudDisplayModel.Layout hudLayout) {
        int defaultTop = defaultToolbarTop();
        boolean flip = HudPositionMath.shouldFlipToolbarToTop(
            height, defaultTop, TOOLBAR_HEIGHT, hudLayout.getTop(), hudLayout.getHeight());
        int row1Y = flip ? 28 : defaultTop;
        int row2Y = row1Y + 24;
        if (styleButton != null) styleButton.y = row1Y;
        if (previewButton != null) previewButton.y = row1Y;
        if (resetButton != null) resetButton.y = row2Y;
        if (saveButton != null) saveButton.y = row2Y;
        if (cancelButton != null) cancelButton.y = row2Y;
    }

    @Override
    public void drawScreen(int mouseX, int mouseY, float partialTicks) {
        if (mc != null && mc.world != null) {
            Gui.drawRect(0, 0, width, height, 0x30000000);
        } else {
            drawDefaultBackground();
        }
        drawCornerGuides();

        PreviewSample sample = currentSample();
        BackupHudDisplayModel.Layout hudLayout = measureCurrentHud(sample);
        updateToolbarVerticalPlacement(hudLayout);

        int toolbarTop = styleButton != null ? styleButton.y : defaultToolbarTop();
        boolean flipped = toolbarTop < height / 2;
        int titleY = flipped ? toolbarTop + TOOLBAR_HEIGHT + 8 : Math.max(8, toolbarTop - 24);
        int hintY = titleY + fontRenderer.FONT_HEIGHT + 3;

        String title = ProgressDisplayModel.fitText(
            I18n.format("gui.worldbackup.hud_editor.title"), Math.max(0, width - 16),
            fontRenderer::getStringWidth);
        String hint = ProgressDisplayModel.fitText(
            I18n.format("gui.worldbackup.hud_editor.hint"), Math.max(0, width - 16),
            fontRenderer::getStringWidth);
        drawCenteredString(fontRenderer, title, width / 2, titleY, 0xFFFFFFFF);
        drawCenteredString(fontRenderer, hint, width / 2, hintY, 0xFFB8C2CC);

        super.drawScreen(mouseX, mouseY, partialTicks);

        ProgressRenderer.drawHud(fontRenderer, sample.snapshot, width, height,
            workingStyle, workingPosition, workingOffsetX, workingOffsetY,
            sample.nowNanos, false);

        if (dragging || isOverHud(mouseX, mouseY, hudLayout)) {
            drawSelectionOutline(hudLayout, dragging ? 0xDDFFFFFF : 0x88FFFFFF);
        }
    }

    private void drawCornerGuides() {
        int m = 8;
        int len = 7;
        int c = 0x559AAEC4;
        if (width < 32 || height < 32) return;
        // Top-left
        Gui.drawRect(m, m, m + len, m + 1, c);
        Gui.drawRect(m, m, m + 1, m + len, c);
        // Top-right
        Gui.drawRect(width - m - len, m, width - m, m + 1, c);
        Gui.drawRect(width - m - 1, m, width - m, m + len, c);
        // Bottom-left
        Gui.drawRect(m, height - m - 1, m + len, height - m, c);
        Gui.drawRect(m, height - m - len, m + 1, height - m, c);
        // Bottom-right
        Gui.drawRect(width - m - len, height - m - 1, width - m, height - m, c);
        Gui.drawRect(width - m - 1, height - m - len, width - m, height - m, c);
    }

    private static void drawSelectionOutline(BackupHudDisplayModel.Layout box, int color) {
        int l = box.getLeft() - 1;
        int t = box.getTop() - 1;
        int r = box.getLeft() + box.getWidth() + 1;
        int b = box.getTop() + box.getHeight() + 1;
        Gui.drawRect(l, t, r, t + 1, color);
        Gui.drawRect(l, b - 1, r, b, color);
        Gui.drawRect(l, t + 1, l + 1, b - 1, color);
        Gui.drawRect(r - 1, t + 1, r, b - 1, color);
    }

    private BackupHudDisplayModel.Layout measureCurrentHud(PreviewSample sample) {
        return ProgressRenderer.measureHudLayout(fontRenderer, sample.snapshot,
            width, height, workingStyle, workingPosition, workingOffsetX, workingOffsetY,
            sample.nowNanos);
    }

    private static boolean isOverHud(int mouseX, int mouseY, BackupHudDisplayModel.Layout box) {
        return mouseX >= box.getLeft() - GRAB_HALO
            && mouseX <= box.getLeft() + box.getWidth() + GRAB_HALO
            && mouseY >= box.getTop() - GRAB_HALO
            && mouseY <= box.getTop() + box.getHeight() + GRAB_HALO;
    }

    private boolean isOverAnyButton(int mouseX, int mouseY) {
        for (GuiButton button : buttonList) {
            if (button.visible && mouseX >= button.x && mouseX < button.x + button.width
                    && mouseY >= button.y && mouseY < button.y + button.height) {
                return true;
            }
        }
        return false;
    }

    @Override
    protected void mouseClicked(int mouseX, int mouseY, int mouseButton) throws IOException {
        if (isOverAnyButton(mouseX, mouseY)) {
            super.mouseClicked(mouseX, mouseY, mouseButton);
            return;
        }
        if (mouseButton == 0) {
            BackupHudDisplayModel.Layout box = measureCurrentHud(currentSample());
            dragging = true;
            if (isOverHud(mouseX, mouseY, box)) {
                dragGrabDx = mouseX - box.getLeft();
                dragGrabDy = mouseY - box.getTop();
            } else {
                dragGrabDx = box.getWidth() / 2;
                dragGrabDy = box.getHeight() / 2;
                applyDrag(mouseX, mouseY, box);
            }
            return;
        }
        super.mouseClicked(mouseX, mouseY, mouseButton);
    }

    @Override
    protected void mouseClickMove(int mouseX, int mouseY, int clickedMouseButton, long timeSinceLastClick) {
        if (dragging && clickedMouseButton == 0) {
            BackupHudDisplayModel.Layout box = measureCurrentHud(currentSample());
            applyDrag(mouseX, mouseY, box);
        }
    }

    @Override
    protected void mouseReleased(int mouseX, int mouseY, int state) {
        dragging = false;
        super.mouseReleased(mouseX, mouseY, state);
    }

    private void applyDrag(int mouseX, int mouseY, BackupHudDisplayModel.Layout box) {
        HudPositionMath.Placement placed = HudPositionMath.resolve(
            width, height, mouseX - dragGrabDx, mouseY - dragGrabDy,
            box.getWidth(), box.getHeight(), !isAltKeyDown());
        workingPosition = placed.getPosition();
        workingOffsetX = placed.getOffsetX();
        workingOffsetY = placed.getOffsetY();
    }

    @Override
    protected void keyTyped(char typedChar, int keyCode) throws IOException {
        if (keyCode == Keyboard.KEY_ESCAPE) {
            closeToConfig(false);
            return;
        }
        int step = isShiftKeyDown() ? 10 : 1;
        int dx = 0, dy = 0;
        if (keyCode == Keyboard.KEY_LEFT) dx = -step;
        else if (keyCode == Keyboard.KEY_RIGHT) dx = step;
        else if (keyCode == Keyboard.KEY_UP) dy = -step;
        else if (keyCode == Keyboard.KEY_DOWN) dy = step;
        if (dx != 0 || dy != 0) {
            BackupHudDisplayModel.Layout box = measureCurrentHud(currentSample());
            HudPositionMath.Placement nudged = HudPositionMath.nudge(
                width, height, workingPosition, workingOffsetX, workingOffsetY,
                box.getWidth(), box.getHeight(), dx, dy);
            workingPosition = nudged.getPosition();
            workingOffsetX = nudged.getOffsetX();
            workingOffsetY = nudged.getOffsetY();
            return;
        }
        super.keyTyped(typedChar, keyCode);
    }

    @Override
    protected void actionPerformed(GuiButton button) {
        if (button.id == BTN_STYLE) {
            BackupProgressStyle[] styles = BackupProgressStyle.values();
            workingStyle = styles[(workingStyle.ordinal() + 1) % styles.length];
            refreshButtonCaptions();
        } else if (button.id == BTN_PREVIEW) {
            previewIndex = (previewIndex + 1) % 5;
            refreshButtonCaptions();
        } else if (button.id == BTN_RESET) {
            workingPosition = BackupProgressPosition.TOP_LEFT;
            workingOffsetX = 0;
            workingOffsetY = 0;
        } else if (button.id == BTN_SAVE) {
            closeToConfig(true);
        } else if (button.id == BTN_CANCEL) {
            closeToConfig(false);
        }
    }

    private void closeToConfig(boolean save) {
        WorldBackupGuiFactory factory = new WorldBackupGuiFactory();
        WorldBackupGuiFactory.closeEditorToFreshConfig(
            () -> {
                WorldBackupConfig.backupProgressStyle = workingStyle;
                WorldBackupConfig.backupProgressPosition = workingPosition;
                WorldBackupConfig.backupProgressOffsetX = workingOffsetX;
                WorldBackupConfig.backupProgressOffsetY = workingOffsetY;
                ConfigManager.sync(WorldBackup.MOD_ID, Config.Type.INSTANCE);
            },
            () -> mc.displayGuiScreen(factory.createConfigGui(grandParentScreen)),
            save);
    }

    static Object previewSample(int index) {
        return sampleAt(index);
    }

    private PreviewSample currentSample() {
        return sampleAt(previewIndex);
    }

    private static PreviewSample sampleAt(int index) {
        int resolved = (index >= 0 && index < PREVIEW_SAMPLES.length) ? index : 0;
        return PREVIEW_SAMPLES[resolved];
    }

    private static PreviewSample[] buildPreviewSamples() {
        PreviewSample[] samples = new PreviewSample[5];
        for (int index = 0; index < samples.length; index++) {
            samples[index] = buildSample(index);
        }
        return samples;
    }

    private static PreviewSample buildSample(int index) {
        AtomicLong clock = new AtomicLong(1_000_000_000L);
        OperationProgress op = new OperationProgress(ProgressKind.BACKUP, clock::get);
        switch (index) {
            case 1: {
                ProgressStep step = op.begin(ProgressStage.STAGE_FILES, ProgressUnit.FILES, 100);
                clock.addAndGet(400_000_000L);
                step.set(42);
                return new PreviewSample("gui.worldbackup.hud_editor.preview.frozen",
                    op.snapshot(), clock.get());
            }
            case 2: {
                op.begin(ProgressStage.PUBLISH, ProgressUnit.NONE, -1);
                clock.addAndGet(1_800_000_000L);
                op.succeed();
                return new PreviewSample("gui.worldbackup.hud_editor.preview.succeeded",
                    op.snapshot(), clock.get() + 200_000_000L);
            }
            case 3: {
                op.begin(ProgressStage.SCAN_FILES, ProgressUnit.FILES, -1);
                clock.addAndGet(200_000_000L);
                op.skip();
                return new PreviewSample("gui.worldbackup.hud_editor.preview.skipped",
                    op.snapshot(), clock.get() + 200_000_000L);
            }
            case 4: {
                op.begin(ProgressStage.ARCHIVE_WRITE, ProgressUnit.BYTES, 10_485_760L);
                clock.addAndGet(900_000_000L);
                op.fail();
                return new PreviewSample("gui.worldbackup.hud_editor.preview.failed",
                    op.snapshot(), clock.get() + 200_000_000L);
            }
            case 0:
            default: {
                ProgressStep step = op.begin(ProgressStage.ARCHIVE_WRITE, ProgressUnit.BYTES, 10_485_760L);
                clock.addAndGet(1_200_000_000L);
                step.set(6_710_886L);
                return new PreviewSample("gui.worldbackup.hud_editor.preview.background",
                    op.snapshot(), clock.get());
            }
        }
    }

    private static final class PreviewSample {
        private final String labelKey;
        private final ProgressSnapshot snapshot;
        private final long nowNanos;

        private PreviewSample(String labelKey, ProgressSnapshot snapshot, long nowNanos) {
            this.labelKey = labelKey;
            this.snapshot = snapshot;
            this.nowNanos = nowNanos;
        }
    }
}
