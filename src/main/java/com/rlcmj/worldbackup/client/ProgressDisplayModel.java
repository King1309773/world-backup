package com.rlcmj.worldbackup.client;

import com.rlcmj.worldbackup.config.BackupProgressPosition;
import com.rlcmj.worldbackup.progress.ProgressKind;
import com.rlcmj.worldbackup.progress.ProgressSnapshot;
import com.rlcmj.worldbackup.progress.ProgressStage;
import com.rlcmj.worldbackup.progress.ProgressStatus;
import com.rlcmj.worldbackup.progress.ProgressUnit;

import java.util.Locale;
import java.util.function.ToIntFunction;

/** Display rules only: no Minecraft, rendering or filesystem dependencies. */
public final class ProgressDisplayModel {
    public static final int DEFAULT_WIDTH = 232;
    private static final int MARGIN = 8;
    private static final int PADDING = 5;
    private static final int GAP = 3;
    private static final int BAR_HEIGHT = 4;
    private static final long DEFAULT_RETENTION_NANOS = 3000000000L;
    private static final long SKIPPED_RETENTION_NANOS = 1500000000L;
    private static final long FAILED_RETENTION_NANOS = 4000000000L;
    private static final long ROLL_NANOS = 1600000000L;
    private static final String[] BYTE_UNITS = {"B", "KiB", "MiB", "GiB", "TiB", "PiB", "EiB"};

    private ProgressDisplayModel() { }

    public static int height(int fontHeight) {
        return 2 * PADDING + 3 * Math.max(1, fontHeight) + 3 * GAP + BAR_HEIGHT;
    }

    public static Bounds layout(int viewportWidth, int viewportHeight,
            int preferredWidth, int preferredHeight, BackupProgressPosition position) {
        int screenWidth = Math.max(0, viewportWidth);
        int screenHeight = Math.max(0, viewportHeight);
        int marginX = Math.min(MARGIN, Math.max(0, (screenWidth - 1) / 2));
        int marginY = Math.min(MARGIN, Math.max(0, (screenHeight - 1) / 2));
        int width = Math.min(Math.max(0, preferredWidth), screenWidth - 2 * marginX);
        int height = Math.min(Math.max(0, preferredHeight), screenHeight - 2 * marginY);
        BackupProgressPosition anchor = position == null ? BackupProgressPosition.TOP_LEFT : position;
        boolean right = anchor == BackupProgressPosition.TOP_RIGHT
            || anchor == BackupProgressPosition.BOTTOM_RIGHT;
        boolean bottom = anchor == BackupProgressPosition.BOTTOM_LEFT
            || anchor == BackupProgressPosition.BOTTOM_RIGHT;
        return new Bounds(width == 0 ? 0 : right ? screenWidth - marginX - width : marginX,
            height == 0 ? 0 : bottom ? screenHeight - marginY - height : marginY, width, height);
    }

    /** A fitted panel reserves its bar first, then only complete text lines. */
    public static ContentLayout contentLayout(int panelWidth, int panelHeight, int fontHeight) {
        int width = Math.max(0, panelWidth);
        int height = Math.max(0, panelHeight);
        int lineHeight = Math.max(1, fontHeight);
        int left = width >= 2 * PADDING + 1 ? PADDING : 0;
        int paddingY = height >= height(lineHeight) ? PADDING : 0;
        int barHeight = Math.min(BAR_HEIGHT, height);
        int lines = Math.min(3, Math.max(0,
            (height - 2 * paddingY - barHeight) / (lineHeight + GAP)));
        int header = -1;
        int stage = -1;
        int detail = -1;
        int cursor = paddingY;
        if (lines == 3) {
            header = cursor;
            cursor += lineHeight + GAP;
        }
        if (lines >= 1) {
            stage = cursor;
            cursor += lineHeight + GAP;
        }
        int barTop = cursor;
        if (lines >= 2) detail = barTop + barHeight + GAP;
        return new ContentLayout(left, Math.max(0, width - 2 * left),
            header, stage, detail, barTop, barHeight);
    }

    public static long retentionNanos(ProgressStatus status) {
        if (status == ProgressStatus.SKIPPED) return SKIPPED_RETENTION_NANOS;
        if (status == ProgressStatus.FAILED) return FAILED_RETENTION_NANOS;
        return DEFAULT_RETENTION_NANOS;
    }

    public static boolean showBackup(ProgressSnapshot snapshot, boolean enabled,
            boolean hudHidden, boolean worldLoaded, boolean serverPresent, long nowNanos) {
        if (!enabled || hudHidden || !worldLoaded || !serverPresent || snapshot == null
                || snapshot.getKind() != ProgressKind.BACKUP) return false;
        if (!snapshot.isTerminal()) return true;
        long age = nowNanos - snapshot.getFinishedNanos();
        return age >= 0 && age < retentionNanos(snapshot.getStatus());
    }

    public static long elapsedNanos(ProgressSnapshot snapshot, long nowNanos) {
        long end = snapshot.isTerminal() ? snapshot.getFinishedNanos() : nowNanos;
        return Math.max(0, end - snapshot.getStartedNanos());
    }

    public static Text text(ProgressSnapshot snapshot, long nowNanos, Translator translator) {
        String status = translator.translate(statusKey(snapshot.getStatus()));
        String header = translator.translate(kindKey(snapshot.getKind())) + " · " + status;
        int percent = snapshot.getPercent();
        String stageName = translator.translate(stageKey(snapshot.getStage()));
        String stageBody = translator.translate("worldbackup.progress.current_stage", stageName);
        String stageSuffix = percent >= 0
            ? translator.translate("worldbackup.progress.percent", percent)
            : snapshot.isTerminal() ? status : "";
        String stage = percent >= 0
            ? translator.translate("worldbackup.progress.current_stage_percent", stageName, percent)
            : translator.translate("worldbackup.progress.current_stage", stageName);
        if (snapshot.isTerminal() && snapshot.getStatus() != ProgressStatus.SUCCEEDED) {
            stage += " · " + status;
        }
        String elapsed = translator.translate("worldbackup.progress.elapsed",
            String.format(Locale.ROOT, "%.1f", elapsedNanos(snapshot, nowNanos) / 1000000000D));
        String quantity = "";
        if (snapshot.getUnit() != ProgressUnit.NONE) {
            String unit = snapshot.getUnit() == ProgressUnit.BYTES ? ""
                : translator.translate(unitKey(snapshot.getUnit()));
            quantity = snapshot.getTotal() >= 0
                ? translator.translate("worldbackup.progress.quantity.known",
                    count(snapshot.getProcessed(), snapshot.getUnit()),
                    count(snapshot.getTotal(), snapshot.getUnit()), unit).trim()
                : translator.translate("worldbackup.progress.quantity.unknown",
                    count(snapshot.getProcessed(), snapshot.getUnit()), unit).trim();
        }
        return new Text(header, stage, quantity.isEmpty() ? elapsed : quantity + " · " + elapsed,
            percent, !snapshot.isTerminal() && percent < 0, stageBody, stageSuffix, elapsed);
    }

    private static String count(long value, ProgressUnit unit) {
        if (unit != ProgressUnit.BYTES) return Long.toString(value);
        double amount = value;
        int index = 0;
        while (amount >= 1024D && index + 1 < BYTE_UNITS.length) { amount /= 1024D; index++; }
        return (index == 0 ? Long.toString(value)
            : String.format(Locale.ROOT, "%.1f", amount)) + " " + BYTE_UNITS[index];
    }

    public static Bar bar(ProgressSnapshot snapshot, int trackWidth, long nowNanos) {
        int width = Math.max(0, trackWidth);
        if (snapshot.getStatus() == ProgressStatus.SKIPPED) return new Bar(0, width);
        int percent = snapshot.getPercent();
        if (percent >= 0) return new Bar(0, (int) ((long) width * Math.min(100, percent) / 100));
        if (snapshot.isTerminal() || width == 0) return new Bar(0, 0);
        int segment = Math.max(1, width / 4);
        int left = (int) ((elapsedNanos(snapshot, nowNanos) % ROLL_NANOS)
            * (width - segment) / ROLL_NANOS);
        return new Bar(left, segment);
    }

    /** Width is supplied by the actual font, including its CJK and Unicode glyph widths. */
    public static String fitText(String text, int availableWidth, ToIntFunction<String> pixels) {
        if (availableWidth <= 0 || text.isEmpty()) return "";
        if (pixels.applyAsInt(text) <= availableWidth) return text;
        int low = 0;
        int high = text.length();
        while (low < high) {
            int mid = (low + high + 1) >>> 1;
            if (mid < text.length() && Character.isLowSurrogate(text.charAt(mid))
                    && Character.isHighSurrogate(text.charAt(mid - 1))) {
                mid--;
            }
            if (mid == low) {
                int next = low + Character.charCount(text.codePointAt(low));
                if (next <= high && pixels.applyAsInt(text.substring(0, next)) <= availableWidth) {
                    low = next;
                }
                break;
            }
            if (pixels.applyAsInt(text.substring(0, mid)) <= availableWidth) {
                low = mid;
            } else {
                high = mid - 1;
                if (high > low && Character.isLowSurrogate(text.charAt(high))
                        && Character.isHighSurrogate(text.charAt(high - 1))) {
                    high--;
                }
            }
        }
        return text.substring(0, low);
    }

    /** Keep phase percentage or failure status visible while shortening only the stage caption. */
    public static String fitStage(Text text, int availableWidth, ToIntFunction<String> pixels) {
        if (pixels.applyAsInt(text.stage) <= Math.max(0, availableWidth)) return text.stage;
        if (text.stageSuffix.isEmpty()) return fitText(text.stage, availableWidth, pixels);
        String suffix = fitText(text.stageSuffix, availableWidth, pixels);
        String body = fitText(text.stageBody,
            availableWidth - pixels.applyAsInt(suffix + " "), pixels);
        return body.isEmpty() ? suffix : body + " " + suffix;
    }

    /** A partial number is misleading; show a whole quantity or retain elapsed time alone. */
    public static String fitDetail(Text text, int availableWidth, ToIntFunction<String> pixels) {
        return pixels.applyAsInt(text.detail) <= Math.max(0, availableWidth)
            ? text.detail : fitText(text.elapsed, availableWidth, pixels);
    }

    public static String stageKey(ProgressStage stage) { return key("stage", stage.name()); }
    public static String kindKey(ProgressKind kind) { return key("kind", kind.name()); }
    public static String statusKey(ProgressStatus status) { return key("status", status.name()); }
    public static String unitKey(ProgressUnit unit) { return key("unit", unit.name()); }
    private static String key(String category, String value) {
        return "worldbackup.progress." + category + "." + value.toLowerCase(Locale.ROOT);
    }

    @FunctionalInterface
    public interface Translator { String translate(String key, Object... arguments); }

    public static final class Bounds {
        private final int left, top, width, height;
        private Bounds(int left, int top, int width, int height) {
            this.left = left; this.top = top; this.width = width; this.height = height;
        }
        public int getLeft() { return left; }
        public int getTop() { return top; }
        public int getWidth() { return width; }
        public int getHeight() { return height; }
    }

    public static final class ContentLayout {
        private final int left, width, headerTop, stageTop, detailTop, barTop, barHeight;
        private ContentLayout(int left, int width, int headerTop, int stageTop,
                int detailTop, int barTop, int barHeight) {
            this.left = left; this.width = width; this.headerTop = headerTop;
            this.stageTop = stageTop; this.detailTop = detailTop;
            this.barTop = barTop; this.barHeight = barHeight;
        }
        public int getLeft() { return left; }
        public int getWidth() { return width; }
        public int getHeaderTop() { return headerTop; }
        public int getStageTop() { return stageTop; }
        public int getDetailTop() { return detailTop; }
        public int getBarTop() { return barTop; }
        public int getBarHeight() { return barHeight; }
    }

    public static final class Text {
        private final String header, stage, detail;
        private final String stageBody, stageSuffix, elapsed;
        private final int percent;
        private final boolean rolling;
        private Text(String header, String stage, String detail, int percent, boolean rolling,
                String stageBody, String stageSuffix, String elapsed) {
            this.header = header; this.stage = stage; this.detail = detail;
            this.percent = percent; this.rolling = rolling;
            this.stageBody = stageBody; this.stageSuffix = stageSuffix;
            this.elapsed = elapsed;
        }
        public String getHeader() { return header; }
        public String getStage() { return stage; }
        public String getDetail() { return detail; }
        String getStageBody() { return stageBody; }
        String getElapsed() { return elapsed; }
        public int getPercent() { return percent; }
        public boolean isRolling() { return rolling; }
    }

    public static final class Bar {
        private final int left, width;
        private Bar(int left, int width) { this.left = left; this.width = width; }
        public int getLeft() { return left; }
        public int getWidth() { return width; }
    }
}
