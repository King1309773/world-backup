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
    private static final ThreadLocal<HudAnimationState> HUD_ANIMATION =
        ThreadLocal.withInitial(HudAnimationState::new);
    private static boolean diagnosticWritten;
    private static long lastDiagnosticNanos;

    private ProgressRenderer() { }

    public static int getHeight(FontRenderer font) {
        return ProgressDisplayModel.height(font.FONT_HEIGHT);
    }

    /** Measures the exact adaptive HUD bounds used by {@link #drawHud} without mutating animation state. */
    public static BackupHudDisplayModel.Layout measureHudLayout(FontRenderer font,
            ProgressSnapshot snapshot, int viewportWidth, int viewportHeight,
            BackupProgressStyle style, BackupProgressPosition position,
            int offsetX, int offsetY, long nowNanos) {
        ProgressDisplayModel.Translator translator = (key, arguments) -> I18n.format(key, arguments);
        String candidateLine = BackupHudDisplayModel.line(snapshot, nowNanos,
            BackupHudDisplayModel.maxCompactContentWidth(), font::getStringWidth, translator);
        int compactWidth = BackupHudDisplayModel.quantizeCompactWidth(
            font.getStringWidth(candidateLine));
        return BackupHudDisplayModel.adaptiveLayout(viewportWidth, viewportHeight, font.FONT_HEIGHT,
            style, position, offsetX, offsetY, compactWidth,
            BackupHudDisplayModel.isMinimalExpanded(snapshot));
    }

    /** The game overlay alone uses HUD sizing, placement and translucent backgrounds. */
    public static void drawHud(FontRenderer font, ProgressSnapshot snapshot,
            int viewportWidth, int viewportHeight, BackupProgressStyle style,
            BackupProgressPosition position, int offsetX, int offsetY, long nowNanos) {
        drawHud(font, snapshot, viewportWidth, viewportHeight, style, position, offsetX, offsetY,
            nowNanos, true);
    }

    public static void drawHud(FontRenderer font, ProgressSnapshot snapshot,
            int viewportWidth, int viewportHeight, BackupProgressStyle style,
            BackupProgressPosition position, int offsetX, int offsetY, long nowNanos,
            boolean smoothAnimation) {
        if (font == null || snapshot == null) return;
        try {
            float opacity = BackupHudDisplayModel.opacity(snapshot, nowNanos);
            if (!BackupHudDisplayModel.isRenderableOpacity(opacity)) return;
            ProgressDisplayModel.Translator translator = (key, arguments) -> I18n.format(key, arguments);
            String candidateLine = BackupHudDisplayModel.line(snapshot, nowNanos,
                BackupHudDisplayModel.maxCompactContentWidth(), font::getStringWidth, translator);
            int targetCompactWidth = BackupHudDisplayModel.quantizeCompactWidth(
                font.getStringWidth(candidateLine));
            HudAnimationState.Frame frame = smoothAnimation
                ? HUD_ANIMATION.get().step(snapshot, targetCompactWidth, nowNanos)
                : new HudAnimationState().step(snapshot, targetCompactWidth, nowNanos);
            BackupHudDisplayModel.Layout layout = BackupHudDisplayModel.adaptiveLayout(
                viewportWidth, viewportHeight, font.FONT_HEIGHT, style, position,
                offsetX, offsetY, frame.getCompactWidth(),
                BackupHudDisplayModel.isMinimalExpanded(snapshot));
            if (layout.getWidth() <= 0 || layout.getHeight() <= 0) return;
            GlState state = new GlState();
            drawSafely(() -> paintHud(font, snapshot, layout, nowNanos, opacity,
                frame.getSmoothedRatio(), translator), state::restore);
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
            drawSafely(() -> paintModal(font, snapshot, left, top, width, height, nowNanos, 0xB0101820),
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

    private static void paintModal(FontRenderer font, ProgressSnapshot snapshot,
            int left, int top, int width, int height, long nowNanos, int background) {
        ProgressDisplayModel.ContentLayout layout =
            ProgressDisplayModel.contentLayout(width, height, font.FONT_HEIGHT);
        ProgressDisplayModel.Translator translator = (key, arguments) -> I18n.format(key, arguments);
        ProgressDisplayModel.Text text = ProgressDisplayModel.text(snapshot, nowNanos, translator);
        int accent = modalAccent(snapshot);
        Gui.drawRect(left, top, left + width, top + height, background);
        int contentLeft = left + layout.getLeft();
        drawLine(font, text.getHeader(), contentLeft, top, layout.getHeaderTop(), layout.getWidth(), 0xDDDDDD);
        drawLine(font, ProgressDisplayModel.fitStage(text, layout.getWidth(), font::getStringWidth),
            contentLeft, top, layout.getStageTop(), layout.getWidth(), accent);
        drawLine(font, ProgressDisplayModel.fitDetail(text, layout.getWidth(), font::getStringWidth),
            contentLeft, top, layout.getDetailTop(), layout.getWidth(), 0xCCCCCC);
        int barTop = top + layout.getBarTop();
        paintModalBar(snapshot, contentLeft, barTop, layout.getWidth(), layout.getBarHeight(), nowNanos, accent);
    }

    private static void paintHud(FontRenderer font, ProgressSnapshot snapshot,
            BackupHudDisplayModel.Layout layout, long nowNanos, float opacity,
            float smoothedRatio, ProgressDisplayModel.Translator translator) {
        int left = layout.getLeft(), top = layout.getTop();
        int width = layout.getWidth(), height = layout.getHeight();
        int bgColor = BackupHudDisplayModel.scaleArgb(layout.getBackgroundColor(), opacity);
        if (bgColor != 0) {
            Gui.drawRect(left, top, left + width, top + height, bgColor);
        }
        int borderColor = BackupHudDisplayModel.scaleArgb(BackupHudDisplayModel.HUD_BORDER_COLOR, opacity);
        if (borderColor != 0 && width >= 4 && height >= 4) {
            Gui.drawRect(left, top, left + width, top + 1, borderColor);
            Gui.drawRect(left, top + height - 1, left + width, top + height, borderColor);
            Gui.drawRect(left + width - 1, top + 1, left + width, top + height - 1, borderColor);
        }
        int rawAccent = BackupHudDisplayModel.accentColor(snapshot);
        int stripeColor = BackupHudDisplayModel.scaleArgb(rawAccent, opacity);
        int stripeWidth = Math.min(BackupHudDisplayModel.STRIPE_WIDTH, width);
        if (stripeColor != 0 && stripeWidth > 0) {
            Gui.drawRect(left, top, left + stripeWidth, top + height, stripeColor);
        }

        if (layout.getStyle() == BackupProgressStyle.DETAILED) {
            int inset = width > BackupHudDisplayModel.STRIPE_WIDTH ? BackupHudDisplayModel.STRIPE_WIDTH : 0;
            ProgressDisplayModel.ContentLayout content =
                ProgressDisplayModel.contentLayout(width - inset, height, font.FONT_HEIGHT);
            ProgressDisplayModel.Text text = ProgressDisplayModel.text(snapshot, nowNanos, translator);
            int contentLeft = left + inset + content.getLeft();
            drawHudLine(font, text.getHeader(), contentLeft, top, content.getHeaderTop(),
                content.getWidth(), BackupHudDisplayModel.scaleArgb(0xFFDDDDDD, opacity));
            drawHudLine(font, BackupHudDisplayModel.detailedStage(snapshot, text, content.getWidth(),
                    font::getStringWidth, translator),
                contentLeft, top, content.getStageTop(), content.getWidth(), stripeColor);
            drawHudLine(font, BackupHudDisplayModel.detailedDetail(text, content.getWidth(),
                    font::getStringWidth),
                contentLeft, top, content.getDetailTop(), content.getWidth(),
                BackupHudDisplayModel.scaleArgb(0xFFCCCCCC, opacity));
            paintHudBar(snapshot, contentLeft, top + content.getBarTop(), content.getWidth(),
                content.getBarHeight(), nowNanos, opacity, smoothedRatio);
            return;
        }

        int contentLeft = left + layout.getContentLeft();
        if (layout.getTextTop() >= 0) {
            String line = BackupHudDisplayModel.line(snapshot, nowNanos, layout.getContentWidth(),
                font::getStringWidth, translator);
            drawHudLine(font, line, contentLeft, top, layout.getTextTop(), layout.getContentWidth(), stripeColor);
        }
        paintHudBar(snapshot, contentLeft, top + layout.getBarTop(), layout.getContentWidth(),
            layout.getBarHeight(), nowNanos, opacity, smoothedRatio);
    }

    private static int modalAccent(ProgressSnapshot snapshot) {
        return snapshot.getStatus() == ProgressStatus.SUCCEEDED ? 0xFF77D98B
            : snapshot.getStatus() == ProgressStatus.SKIPPED ? 0xFF9AAEC4
            : snapshot.getStatus() == ProgressStatus.FAILED ? 0xFFFF8585
            : snapshot.getStatus() == ProgressStatus.CANCELLED ? 0xFFFFCF77 : 0xFF74C9ED;
    }

    private static void paintModalBar(ProgressSnapshot snapshot, int contentLeft, int barTop,
            int width, int height, long nowNanos, int accent) {
        Gui.drawRect(contentLeft, barTop, contentLeft + width, barTop + height, 0xAA46505C);
        ProgressDisplayModel.Bar bar = ProgressDisplayModel.bar(snapshot, width, nowNanos);
        if (bar.getWidth() > 0) {
            Gui.drawRect(contentLeft + bar.getLeft(), barTop,
                contentLeft + bar.getLeft() + bar.getWidth(), barTop + height, accent);
        }
    }

    private static void paintHudBar(ProgressSnapshot snapshot, int contentLeft, int barTop,
            int width, int height, long nowNanos, float opacity, float smoothedRatio) {
        if (width <= 0 || height <= 0) return;
        int trackColor = BackupHudDisplayModel.scaleArgb(0xAA46505C, opacity);
        if (trackColor != 0) {
            Gui.drawRect(contentLeft, barTop, contentLeft + width, barTop + height, trackColor);
        }
        int fillColor = BackupHudDisplayModel.scaleArgb(BackupHudDisplayModel.barColor(snapshot), opacity);
        if (fillColor == 0) return;
        if (smoothedRatio >= 0.0f) {
            int fillWidth = Math.max(0, Math.min(width, Math.round(width * smoothedRatio)));
            if (fillWidth > 0) {
                Gui.drawRect(contentLeft, barTop, contentLeft + fillWidth, barTop + height, fillColor);
            }
            return;
        }
        ProgressDisplayModel.Bar bar = ProgressDisplayModel.bar(snapshot, width, nowNanos);
        if (bar.getWidth() > 0) {
            Gui.drawRect(contentLeft + bar.getLeft(), barTop,
                contentLeft + bar.getLeft() + bar.getWidth(), barTop + height, fillColor);
        }
    }

    private static void drawLine(FontRenderer font, String text, int left, int panelTop,
            int lineTop, int width, int color) {
        if (lineTop < 0 || width <= 0) return;
        String fitted = ProgressDisplayModel.fitText(text, width, font::getStringWidth);
        if (!fitted.isEmpty()) font.drawString(fitted, left, panelTop + lineTop, color);
    }

    private static void drawHudLine(FontRenderer font, String text, int left, int panelTop,
            int lineTop, int width, int argbColor) {
        if (lineTop < 0 || width <= 0 || (argbColor >>> 24) < 8) return;
        String fitted = ProgressDisplayModel.fitText(text, width, font::getStringWidth);
        if (!fitted.isEmpty()) {
            // Gui.drawRect disables GL_BLEND on exit, and FontRenderer never enables it.
            GlStateManager.enableBlend();
            GlStateManager.tryBlendFuncSeparate(
                GlStateManager.SourceFactor.SRC_ALPHA,
                GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA,
                GlStateManager.SourceFactor.ONE,
                GlStateManager.DestFactor.ZERO);
            font.drawStringWithShadow(fitted, (float) left, (float) (panelTop + lineTop), argbColor);
        }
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
