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
    private static final int COMPACT_WIDTH = 180;
    private static final int PADDING = 5;
    private static final int BAR_HEIGHT = 2;
    private static final String SEPARATOR = " · ";

    private BackupHudDisplayModel() { }

    public static Layout layout(int viewportWidth, int viewportHeight, int fontHeight,
            BackupProgressStyle requestedStyle, BackupProgressPosition position, int offsetX, int offsetY) {
        BackupProgressStyle style = requestedStyle == null ? BackupProgressStyle.COMPACT : requestedStyle;
        int lineHeight = Math.max(1, fontHeight);
        int preferredWidth = style == BackupProgressStyle.COMPACT ? COMPACT_WIDTH : ProgressDisplayModel.DEFAULT_WIDTH;
        int preferredHeight = style == BackupProgressStyle.COMPACT ? lineHeight + 13 : ProgressDisplayModel.height(lineHeight);
        ProgressDisplayModel.Bounds anchored = ProgressDisplayModel.layout(viewportWidth, viewportHeight,
            preferredWidth, preferredHeight, position);
        int left = shifted(anchored.getLeft(), offsetX, Math.max(0, viewportWidth) - anchored.getWidth());
        int top = shifted(anchored.getTop(), offsetY, Math.max(0, viewportHeight) - anchored.getHeight());
        int width = anchored.getWidth(), height = anchored.getHeight();
        int contentLeft = width >= 2 * PADDING + 1 ? PADDING : 0;
        int barHeight = Math.min(BAR_HEIGHT, height);
        int paddingY = height >= preferredHeight ? PADDING : 0;
        boolean lineFits = height - paddingY - barHeight - 3 >= lineHeight;
        int textTop = lineFits ? paddingY : -1;
        int barTop = lineFits ? paddingY + lineHeight + 3 : 0;
        return new Layout(left, top, width, height, style, contentLeft,
            Math.max(0, width - 2 * contentLeft), textTop, barTop, barHeight);
    }

    private static int shifted(int anchored, int offset, int maximum) {
        long shifted = (long) anchored + ConfigSnapshot.clampDisplayOffset(offset);
        return (int) Math.max(0L, Math.min((long) maximum, shifted));
    }

    /** Only the phase caption may be shortened; each percentage and elapsed value is atomic. */
    public static String line(ProgressSnapshot snapshot, long nowNanos, int availableWidth,
            ToIntFunction<String> pixels, ProgressDisplayModel.Translator translator) {
        int width = Math.max(0, availableWidth);
        String caption = translator.translate(snapshot.isTerminal()
            ? ProgressDisplayModel.statusKey(snapshot.getStatus()) : ProgressDisplayModel.stageKey(snapshot.getStage()));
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
        if (pixels.applyAsInt(full) <= width) return full;
        String phase = text.getStageBody();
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
        public int getBackgroundColor() { return 0x60101820; }
        public BackupProgressStyle getStyle() { return style; }
    }
}
