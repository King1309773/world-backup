package com.rlcmj.worldbackup.client;

import com.rlcmj.worldbackup.config.BackupProgressPosition;
import com.rlcmj.worldbackup.config.BackupProgressStyle;
import com.rlcmj.worldbackup.progress.ProgressSnapshot;
import com.rlcmj.worldbackup.progress.ProgressStatus;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.resources.I18n;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GLContext;

import java.nio.FloatBuffer;

/** Shared by the in-world HUD, manager loading and restore confirmation. */
@SideOnly(Side.CLIENT)
public final class ProgressRenderer {
    private static final Logger LOGGER = LogManager.getLogger("World Backup");
    private static final long DIAGNOSTIC_INTERVAL_NANOS = 30000000000L;
    // LWJGL 2 GL11.glGetFloat enforces a minimum buffer capacity of 16 elements regardless of pname.
    private static final int LWJGL_GL_GET_FLOAT_MIN_ELEMENTS = 16;
    private static final ThreadLocal<FloatBuffer> COLOR_BUFFER =
        ThreadLocal.withInitial(() -> BufferUtils.createFloatBuffer(LWJGL_GL_GET_FLOAT_MIN_ELEMENTS));
    private static boolean diagnosticWritten;
    private static long lastDiagnosticNanos;

    private ProgressRenderer() { }

    public static int getHeight(FontRenderer font) {
        return ProgressDisplayModel.height(font.FONT_HEIGHT);
    }

    /** The game overlay alone uses HUD sizing, placement and translucent backgrounds. */
    public static void drawHud(FontRenderer font, ProgressSnapshot snapshot,
            int viewportWidth, int viewportHeight, BackupProgressStyle style,
            BackupProgressPosition position, int offsetX, int offsetY, long nowNanos) {
        if (font == null || snapshot == null) return;
        try {
            BackupHudDisplayModel.Layout layout = BackupHudDisplayModel.layout(viewportWidth,
                viewportHeight, font.FONT_HEIGHT, style, position, offsetX, offsetY);
            if (layout.getWidth() <= 0 || layout.getHeight() <= 0) return;
            GlState state = new GlState();
            drawSafely(() -> paintHud(font, snapshot, layout, nowNanos), state::restore);
        } catch (RuntimeException failure) {
            diagnose(failure);
        }
    }

    public static void draw(FontRenderer font, ProgressSnapshot snapshot,
            int left, int top, int width, long nowNanos) {
        if (font == null) return;
        draw(font, snapshot, left, top, width, getHeight(font), nowNanos);
    }

    /** Callers reserve an in-bounds rectangle; complete lines are omitted when height is tight. */
    public static void draw(FontRenderer font, ProgressSnapshot snapshot,
            int left, int top, int width, int height, long nowNanos) {
        if (font == null || snapshot == null || width <= 0 || height <= 0) return;
        try {
            GlState state = new GlState();
            drawSafely(() -> paint(font, snapshot, left, top, width, height, nowNanos, 0xB0101820, false),
                state::restore);
        } catch (RuntimeException failure) {
            diagnose(failure);
        }
    }

    static void drawSafely(Runnable drawing, Runnable restore) {
        try {
            drawing.run();
        } catch (RuntimeException failure) {
            diagnose(failure);
        } finally {
            try {
                restore.run();
            } catch (RuntimeException failure) {
                diagnose(failure);
            }
        }
    }

    private static void paint(FontRenderer font, ProgressSnapshot snapshot,
            int left, int top, int width, int height, long nowNanos, int background, boolean hud) {
        ProgressDisplayModel.ContentLayout layout =
            ProgressDisplayModel.contentLayout(width, height, font.FONT_HEIGHT);
        ProgressDisplayModel.Translator translator = (key, arguments) -> I18n.format(key, arguments);
        ProgressDisplayModel.Text text = ProgressDisplayModel.text(snapshot, nowNanos, translator);
        int accent = accent(snapshot);
        Gui.drawRect(left, top, left + width, top + height, background);
        int contentLeft = left + layout.getLeft();
        drawLine(font, text.getHeader(), contentLeft, top, layout.getHeaderTop(), layout.getWidth(), 0xDDDDDD);
        drawLine(font, hud ? BackupHudDisplayModel.detailedStage(snapshot, text, layout.getWidth(),
                font::getStringWidth, translator)
                : ProgressDisplayModel.fitStage(text, layout.getWidth(), font::getStringWidth),
            contentLeft, top, layout.getStageTop(), layout.getWidth(), accent);
        drawLine(font, hud ? BackupHudDisplayModel.detailedDetail(text, layout.getWidth(),
                font::getStringWidth)
                : ProgressDisplayModel.fitDetail(text, layout.getWidth(), font::getStringWidth),
            contentLeft, top, layout.getDetailTop(), layout.getWidth(), 0xCCCCCC);
        int barTop = top + layout.getBarTop();
        paintBar(snapshot, contentLeft, barTop, layout.getWidth(), layout.getBarHeight(), nowNanos, accent);
    }

    private static void paintHud(FontRenderer font, ProgressSnapshot snapshot,
            BackupHudDisplayModel.Layout layout, long nowNanos) {
        int left = layout.getLeft(), top = layout.getTop();
        if (layout.getStyle() == BackupProgressStyle.DETAILED) {
            paint(font, snapshot, left, top, layout.getWidth(), layout.getHeight(), nowNanos,
                layout.getBackgroundColor(), true);
            return;
        }
        int accent = accent(snapshot);
        Gui.drawRect(left, top, left + layout.getWidth(), top + layout.getHeight(), layout.getBackgroundColor());
        int contentLeft = left + layout.getContentLeft();
        if (layout.getTextTop() >= 0) {
            String line = BackupHudDisplayModel.line(snapshot, nowNanos, layout.getContentWidth(),
                font::getStringWidth, (key, arguments) -> I18n.format(key, arguments));
            drawLine(font, line, contentLeft, top, layout.getTextTop(), layout.getContentWidth(), accent);
        }
        paintBar(snapshot, contentLeft, top + layout.getBarTop(), layout.getContentWidth(),
            layout.getBarHeight(), nowNanos, accent);
    }

    private static int accent(ProgressSnapshot snapshot) {
        return snapshot.getStatus() == ProgressStatus.SUCCEEDED ? 0xFF77D98B
            : snapshot.getStatus() == ProgressStatus.FAILED ? 0xFFFF8585
            : snapshot.getStatus() == ProgressStatus.CANCELLED ? 0xFFFFCF77 : 0xFF74C9ED;
    }

    private static void paintBar(ProgressSnapshot snapshot, int contentLeft, int barTop,
            int width, int height, long nowNanos, int accent) {
        Gui.drawRect(contentLeft, barTop, contentLeft + width, barTop + height, 0xAA46505C);
        ProgressDisplayModel.Bar bar = ProgressDisplayModel.bar(snapshot, width, nowNanos);
        if (bar.getWidth() > 0) {
            Gui.drawRect(contentLeft + bar.getLeft(), barTop,
                contentLeft + bar.getLeft() + bar.getWidth(), barTop + height, accent);
        }
    }

    private static void drawLine(FontRenderer font, String text, int left, int panelTop,
            int lineTop, int width, int color) {
        if (lineTop < 0 || width <= 0) return;
        String fitted = ProgressDisplayModel.fitText(text, width, font::getStringWidth);
        if (!fitted.isEmpty()) font.drawString(fitted, left, panelTop + lineTop, color);
    }

    private static synchronized void diagnose(RuntimeException failure) {
        long now = System.nanoTime();
        if (diagnosticWritten && now - lastDiagnosticNanos < DIAGNOSTIC_INTERVAL_NANOS) return;
        diagnosticWritten = true;
        lastDiagnosticNanos = now;
        try {
            LOGGER.warn("Unable to draw operation progress", failure);
        } catch (RuntimeException ignored) {
            // A diagnostic cannot make display telemetry affect the operation.
        }
    }

    /** Only the states changed by Gui.drawRect and FontRenderer, restored via the MC cache. */
    private static final class GlState {
        private final boolean alpha = GL11.glIsEnabled(GL11.GL_ALPHA_TEST);
        private final boolean blend = GL11.glIsEnabled(GL11.GL_BLEND);
        private final boolean texture = GL11.glIsEnabled(GL11.GL_TEXTURE_2D);
        private final int boundTexture = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        private final boolean separate = GLContext.getCapabilities().OpenGL14
            || GLContext.getCapabilities().GL_EXT_blend_func_separate;
        private final int sourceRgb = GL11.glGetInteger(separate ? GL14.GL_BLEND_SRC_RGB : GL11.GL_BLEND_SRC);
        private final int destRgb = GL11.glGetInteger(separate ? GL14.GL_BLEND_DST_RGB : GL11.GL_BLEND_DST);
        private final int sourceAlpha = separate ? GL11.glGetInteger(GL14.GL_BLEND_SRC_ALPHA) : sourceRgb;
        private final int destAlpha = separate ? GL11.glGetInteger(GL14.GL_BLEND_DST_ALPHA) : destRgb;
        private final float red, green, blue, opacity;

        private GlState() {
            FloatBuffer color = COLOR_BUFFER.get();
            color.clear();
            GL11.glGetFloat(GL11.GL_CURRENT_COLOR, color);
            red = color.get(0); green = color.get(1); blue = color.get(2); opacity = color.get(3);
        }

        private void restore() {
            if (alpha) GlStateManager.enableAlpha(); else GlStateManager.disableAlpha();
            if (blend) GlStateManager.enableBlend(); else GlStateManager.disableBlend();
            if (texture) GlStateManager.enableTexture2D(); else GlStateManager.disableTexture2D();
            GlStateManager.tryBlendFuncSeparate(sourceRgb, destRgb, sourceAlpha, destAlpha);
            GlStateManager.bindTexture(boundTexture);
            GlStateManager.color(red, green, blue, opacity);
        }
    }
}
