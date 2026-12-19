package com.rlcmj.worldbackup.client;

import com.rlcmj.worldbackup.config.BackupProgressPosition;
import com.rlcmj.worldbackup.config.BackupProgressStyle;
import com.rlcmj.worldbackup.config.ConfigSnapshot;
import com.rlcmj.worldbackup.progress.ProgressSnapshot;
import com.rlcmj.worldbackup.progress.ProgressStatus;

import java.util.Locale;
import java.util.function.ToIntFunction;

/** HUD-specific display rules, independent of the game renderer. */
public final class BackupHudDisplayModel {
    public static final int MIN_COMPACT_WIDTH = 96;
    public static final int MAX_COMPACT_WIDTH = 196;
    public static final int MINIMAL_WIDTH = 68;
    public static final int MINIMAL_HEIGHT = 6;
    public static final int STRIPE_WIDTH = 2;
    public static final int HUD_BACKGROUND_COLOR = 0x78101820;
    public static final int HUD_BORDER_COLOR = 0x22FFFFFF;

    private static final int COMPACT_WIDTH = 180;
    private static final int PADDING = 5;
    private static final int MINIMAL_PADDING_X = 3;
    private static final int COMPACT_SLACK = 4;
    private static final int WIDTH_STEP = 8;
    private static final int BAR_HEIGHT = 2;
    private static final int MIN_RENDER_ALPHA = 8;
    private static final long FADE_IN_NANOS = 150000000L;
    private static final long FADE_OUT_NANOS = 400000000L;
    private static final float FADE_IN_START = 0.20f;
    private static final String SEPARATOR = " · ";

    private BackupHudDisplayModel() { }

    public static Layout layout(int viewportWidth, int viewportHeight, int fontHeight,
            BackupProgressStyle requestedStyle, BackupProgressPosition position, int offsetX, int offsetY) {
        BackupProgressStyle style = requestedStyle == null ? BackupProgressStyle.COMPACT : requestedStyle;
        int lineHeight = Math.max(1, fontHeight);
        if (style == BackupProgressStyle.MINIMAL) {
            return buildLayout(viewportWidth, viewportHeight, lineHeight, BackupProgressStyle.MINIMAL,
                position, offsetX, offsetY, MINIMAL_WIDTH, MINIMAL_HEIGHT);
        }
        int preferredWidth = style == BackupProgressStyle.COMPACT ? COMPACT_WIDTH : ProgressDisplayModel.DEFAULT_WIDTH;
        int preferredHeight = style == BackupProgressStyle.COMPACT ? lineHeight + 13 : ProgressDisplayModel.height(lineHeight);
        return buildLayout(viewportWidth, viewportHeight, lineHeight, style,
            position, offsetX, offsetY, preferredWidth, preferredHeight);
    }

    public static Layout adaptiveLayout(int viewportWidth, int viewportHeight, int fontHeight,
            BackupProgressStyle requestedStyle, BackupProgressPosition position, int offsetX, int offsetY,
            int compactWidth, boolean minimalExpanded) {
        BackupProgressStyle style = requestedStyle == null ? BackupProgressStyle.COMPACT : requestedStyle;
        int lineHeight = Math.max(1, fontHeight);
        if (style == BackupProgressStyle.DETAILED) {
            return buildLayout(viewportWidth, viewportHeight, lineHeight, BackupProgressStyle.DETAILED,
                position, offsetX, offsetY, ProgressDisplayModel.DEFAULT_WIDTH,
                ProgressDisplayModel.height(lineHeight));
        }
        if (style == BackupProgressStyle.MINIMAL && !minimalExpanded) {
            return buildLayout(viewportWidth, viewportHeight, lineHeight, BackupProgressStyle.MINIMAL,
                position, offsetX, offsetY, MINIMAL_WIDTH, MINIMAL_HEIGHT);
        }
        int clampedCompact = Math.max(MIN_COMPACT_WIDTH, Math.min(MAX_COMPACT_WIDTH, compactWidth));
        return buildLayout(viewportWidth, viewportHeight, lineHeight, BackupProgressStyle.COMPACT,
            position, offsetX, offsetY, clampedCompact, lineHeight + 13);
    }

    private static Layout buildLayout(int viewportWidth, int viewportHeight, int lineHeight,
            BackupProgressStyle effectiveStyle, BackupProgressPosition position,
            int offsetX, int offsetY, int preferredWidth, int preferredHeight) {
        ProgressDisplayModel.Bounds anchored = ProgressDisplayModel.layout(viewportWidth, viewportHeight,
            preferredWidth, preferredHeight, position);
        int left = shifted(anchored.getLeft(), offsetX, Math.max(0, viewportWidth) - anchored.getWidth());
        int top = shifted(anchored.getTop(), offsetY, Math.max(0, viewportHeight) - anchored.getHeight());
        int width = anchored.getWidth(), height = anchored.getHeight();
        if (effectiveStyle == BackupProgressStyle.MINIMAL) {
            int minChrome = STRIPE_WIDTH + 2 * MINIMAL_PADDING_X + 1;
            int contentLeft = width >= minChrome ? STRIPE_WIDTH + MINIMAL_PADDING_X
                : (width > STRIPE_WIDTH ? STRIPE_WIDTH : 0);
            int rightPad = width >= minChrome ? MINIMAL_PADDING_X : 0;
            int barHeight = Math.min(BAR_HEIGHT, height);
            int barTop = Math.max(0, (height - barHeight) / 2);
            return new Layout(left, top, width, height, BackupProgressStyle.MINIMAL, contentLeft,
                Math.max(0, width - contentLeft - rightPad), -1, barTop, barHeight);
        }
        int minChrome = STRIPE_WIDTH + 2 * PADDING + 1;
        int contentLeft = width >= minChrome ? STRIPE_WIDTH + PADDING
            : (width > STRIPE_WIDTH ? STRIPE_WIDTH : 0);
        int rightPad = width >= minChrome ? PADDING : 0;
        int barHeight = Math.min(BAR_HEIGHT, height);
        int paddingY = height >= preferredHeight ? PADDING : 0;
        boolean lineFits = height - paddingY - barHeight - 3 >= lineHeight;
        int textTop = lineFits ? paddingY : -1;
        int barTop = lineFits ? paddingY + lineHeight + 3 : 0;
        return new Layout(left, top, width, height, effectiveStyle, contentLeft,
            Math.max(0, width - contentLeft - rightPad), textTop, barTop, barHeight);
    }

    public static int quantizeCompactWidth(int measuredTextWidth) {
        int raw = Math.max(0, measuredTextWidth) + STRIPE_WIDTH + 2 * PADDING + COMPACT_SLACK;
        int quantized = ((raw + WIDTH_STEP - 1) / WIDTH_STEP) * WIDTH_STEP;
        return Math.max(MIN_COMPACT_WIDTH, Math.min(MAX_COMPACT_WIDTH, quantized));
    }

    public static int maxCompactContentWidth() {
        return MAX_COMPACT_WIDTH - STRIPE_WIDTH - 2 * PADDING;
    }

    public static boolean isMinimalExpanded(ProgressSnapshot snapshot) {
        if (snapshot == null) return false;
        ProgressStatus status = snapshot.getStatus();
        return (status == ProgressStatus.RUNNING && snapshot.getStage().isWorldFrozen())
            || status == ProgressStatus.FAILED
            || status == ProgressStatus.CANCELLED;
    }

    public static int accentColor(ProgressSnapshot snapshot) {
        if (snapshot == null) return 0xFF74C9ED;
        ProgressStatus status = snapshot.getStatus();
        if (status == ProgressStatus.SUCCEEDED) return 0xFF77D98B;
        if (status == ProgressStatus.SKIPPED) return 0xFF9AAEC4;
        if (status == ProgressStatus.FAILED) return 0xFFFF8585;
        if (status == ProgressStatus.CANCELLED) return 0xFFFFCF77;
        return snapshot.getStage().isWorldFrozen() ? 0xFFFFB85C : 0xFF74C9ED;
    }

    public static int barColor(ProgressSnapshot snapshot) {
        if (snapshot != null && snapshot.getStatus() == ProgressStatus.SKIPPED) {
            return 0x889AAEC4;
        }
        return accentColor(snapshot);
    }

    public static float opacity(ProgressSnapshot snapshot, long nowNanos) {
        if (snapshot == null) return 0.0f;
        long elapsed = Math.max(0L, nowNanos - snapshot.getStartedNanos());
        float fadeIn = elapsed >= FADE_IN_NANOS ? 1.0f
            : FADE_IN_START + (1.0f - FADE_IN_START) * ((float) elapsed / (float) FADE_IN_NANOS);
        if (!snapshot.isTerminal()) return fadeIn;
        long retention = ProgressDisplayModel.retentionNanos(snapshot.getStatus());
        long age = nowNanos - snapshot.getFinishedNanos();
        if (age < 0L || age >= retention) return 0.0f;
        long remaining = retention - age;
        float fadeOut = remaining >= FADE_OUT_NANOS ? 1.0f
            : (float) remaining / (float) FADE_OUT_NANOS;
        return Math.max(0.0f, Math.min(fadeIn, fadeOut));
    }

    public static boolean isRenderableOpacity(float opacity) {
        if (Float.isNaN(opacity) || opacity <= 0.0f) return false;
        float clamped = Math.max(0.0f, Math.min(1.0f, opacity));
        return Math.round(255.0f * clamped) >= MIN_RENDER_ALPHA;
    }

    public static int scaleArgb(int argb, float opacity) {
        if (!isRenderableOpacity(opacity)) return 0;
        float clamped = Math.max(0.0f, Math.min(1.0f, opacity));
        int baseAlpha = (argb >>> 24) & 0xFF;
        int scaledAlpha = Math.round(baseAlpha * clamped);
        if (scaledAlpha < MIN_RENDER_ALPHA) return 0;
        return (scaledAlpha << 24) | (argb & 0x00FFFFFF);
    }

    private static int shifted(int anchored, int offset, int maximum) {
        long shifted = (long) anchored + ConfigSnapshot.clampDisplayOffset(offset);
        return (int) Math.max(0L, Math.min((long) maximum, shifted));
    }

    private static String phaseTagKey(ProgressSnapshot snapshot) {
        return snapshot.getStage().isWorldFrozen()
            ? "worldbackup.progress.hud.tag.frozen"
            : "worldbackup.progress.hud.tag.background";
    }

    /** Only the phase caption may be shortened; each percentage and elapsed value is atomic. */
    public static String line(ProgressSnapshot snapshot, long nowNanos, int availableWidth,
            ToIntFunction<String> pixels, ProgressDisplayModel.Translator translator) {
        int width = Math.max(0, availableWidth);
        String caption = snapshot.isTerminal()
            ? translator.translate(ProgressDisplayModel.statusKey(snapshot.getStatus()))
            : translator.translate(phaseTagKey(snapshot)) + " "
                + translator.translate(ProgressDisplayModel.stageKey(snapshot.getStage()));
        String percent = snapshot.getPercent() < 0 ? "" : translator.translate(
            "worldbackup.progress.hud.percent", snapshot.getPercent());
        String elapsed = translator.translate("worldbackup.progress.hud.elapsed", String.format(Locale.ROOT,
            "%.1f", ProgressDisplayModel.elapsedNanos(snapshot, nowNanos) / 1000000000D));
        if (snapshot.isTerminal()) {
            if (pixels.applyAsInt(caption) > width) return "";
            return appendIfFits(appendIfFits(caption, percent, width, pixels), elapsed, width, pixels);
        }
        String numbers = appendIfFits("", percent, width, pixels);
        numbers = appendIfFits(numbers, elapsed, width, pixels);
        int captionWidth = width - (numbers.isEmpty() ? 0 : pixels.applyAsInt(SEPARATOR + numbers));
        String phase = ProgressDisplayModel.fitText(caption, captionWidth, pixels);
        return phase.isEmpty() ? numbers : numbers.isEmpty() ? phase : phase + SEPARATOR + numbers;
    }

    private static String appendIfFits(String current, String field, int width, ToIntFunction<String> pixels) {
        if (field.isEmpty()) return current;
        String candidate = current.isEmpty() ? field : current + SEPARATOR + field;
        return pixels.applyAsInt(candidate) <= width ? candidate : current;
    }

    public static String detailedStage(ProgressSnapshot snapshot, long nowNanos, int availableWidth,
            ToIntFunction<String> pixels, ProgressDisplayModel.Translator translator) {
        return detailedStage(snapshot, ProgressDisplayModel.text(snapshot, nowNanos, translator),
            availableWidth, pixels, translator);
    }

    static String detailedStage(ProgressSnapshot snapshot, ProgressDisplayModel.Text text,
            int availableWidth, ToIntFunction<String> pixels,
            ProgressDisplayModel.Translator translator) {
        int width = Math.max(0, availableWidth);
        String full = text.getStage();
        if (snapshot.isTerminal()) {
            String status = translator.translate(ProgressDisplayModel.statusKey(snapshot.getStatus()));
            if (pixels.applyAsInt(status) > width) return "";
            // Short panels may omit the header, so every terminal stage must name its outcome.
            String terminal = snapshot.getStatus() == ProgressStatus.SUCCEEDED ? full + SEPARATOR + status : full;
            return pixels.applyAsInt(terminal) <= width ? terminal : status;
        }
        String tag = translator.translate(phaseTagKey(snapshot));
        String taggedFull = tag + " " + full;
        if (pixels.applyAsInt(taggedFull) <= width) return taggedFull;
        String phase = tag + " " + text.getStageBody();
        String percent = snapshot.getPercent() < 0 ? "" : translator.translate("worldbackup.progress.percent", snapshot.getPercent());
        if (pixels.applyAsInt(percent) > width) percent = "";
        String fitted = ProgressDisplayModel.fitText(phase,
            width - (percent.isEmpty() ? 0 : pixels.applyAsInt(" " + percent)), pixels);
        return fitted.isEmpty() ? percent : percent.isEmpty() ? fitted : fitted + " " + percent;
    }

    public static String detailedDetail(ProgressSnapshot snapshot, long nowNanos, int availableWidth,
            ToIntFunction<String> pixels, ProgressDisplayModel.Translator translator) {
        return detailedDetail(ProgressDisplayModel.text(snapshot, nowNanos, translator),
            availableWidth, pixels);
    }

    static String detailedDetail(ProgressDisplayModel.Text text, int availableWidth,
            ToIntFunction<String> pixels) {
        int width = Math.max(0, availableWidth);
        String full = text.getDetail();
        if (pixels.applyAsInt(full) <= width) return full;
        String elapsed = text.getElapsed();
        return pixels.applyAsInt(elapsed) <= width ? elapsed : "";
    }

    public static final class Layout {
        private final int left, top, width, height, contentLeft, contentWidth, textTop, barTop, barHeight;
        private final BackupProgressStyle style;
        private Layout(int left, int top, int width, int height, BackupProgressStyle style,
                int contentLeft, int contentWidth, int textTop, int barTop, int barHeight) {
            this.left = left; this.top = top; this.width = width; this.height = height; this.style = style;
            this.contentLeft = contentLeft; this.contentWidth = contentWidth; this.textTop = textTop;
            this.barTop = barTop; this.barHeight = barHeight;
        }
        public int getLeft() { return left; }
        public int getTop() { return top; }
        public int getWidth() { return width; }
        public int getHeight() { return height; }
        public int getContentLeft() { return contentLeft; }
        public int getContentWidth() { return contentWidth; }
        public int getTextTop() { return textTop; }
        public int getBarTop() { return barTop; }
        public int getBarHeight() { return barHeight; }
        public int getBackgroundColor() { return HUD_BACKGROUND_COLOR; }
        public BackupProgressStyle getStyle() { return style; }
    }
}
