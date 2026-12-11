package com.rlcmj.worldbackup.client;

import org.junit.Test;
import com.rlcmj.worldbackup.config.BackupProgressPosition;
import com.rlcmj.worldbackup.config.BackupProgressStyle;
import com.rlcmj.worldbackup.progress.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.ToIntFunction;
import java.util.Map;
import java.util.HashMap;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import static org.junit.Assert.*;

public class BackupHudDisplayModelTest {
    @Test public void detailedTerminalStageNamesOutcomeWhenTheHeaderCannotFit() throws Exception {
        ProgressDisplayModel.ContentLayout tight = ProgressDisplayModel.contentLayout(232, 22, 9);
        assertEquals(-1, tight.getHeaderTop());
        assertTrue(tight.getStageTop() >= 0);
        ToIntFunction<String> pixels = value -> value.codePoints().map(point -> point > 127 ? 9 : 4).sum();
        for (String language : new String[] {"en_us", "zh_cn"}) {
            Map<String, String> values = language(language);
            ProgressDisplayModel.Translator translator = (key, args) -> String.format(Locale.ROOT, values.get(key), args);
            for (ProgressStatus status : new ProgressStatus[] {ProgressStatus.SUCCEEDED, ProgressStatus.FAILED, ProgressStatus.CANCELLED}) {
                AtomicLong clock = new AtomicLong(0);
                OperationProgress operation = new OperationProgress(ProgressKind.BACKUP, clock::get);
                operation.begin(ProgressStage.PUBLISH, ProgressUnit.NONE, -1);
                clock.set(8300000000L);
                if (status == ProgressStatus.SUCCEEDED) operation.succeed();
                else if (status == ProgressStatus.FAILED) operation.fail(); else operation.cancel();
                String label = values.get(ProgressDisplayModel.statusKey(status));
                for (int width : new int[] {pixels.applyAsInt(label), tight.getWidth(), 1000}) {
                    String stage = BackupHudDisplayModel.detailedStage(operation.snapshot(), clock.get(), width, pixels, translator);
                    assertTrue("Visible terminal stage must name " + label, stage.contains(label));
                    assertTrue(pixels.applyAsInt(stage) <= width);
                    if (status != ProgressStatus.SUCCEEDED) assertFalse(stage.contains("100%"));
                }
            }
        }
    }
    @Test public void detailedHudKeepsNumericFieldsAtomicWhileUsingExistingThreeRowText() throws Exception {
        AtomicLong clock = new AtomicLong(0);
        OperationProgress operation = new OperationProgress(ProgressKind.BACKUP, clock::get);
        ProgressStep step = operation.begin(ProgressStage.STAGE_FILES, ProgressUnit.FILES, 100);
        clock.set(8300000000L); step.set(42);
        Map<String, String> values = language("en_us");
        ProgressDisplayModel.Translator translator = (key, args) -> String.format(Locale.ROOT, values.get(key), args);
        ToIntFunction<String> pixels = text -> text.codePointCount(0, text.length()) * 6;
        ProgressDisplayModel.Text text = ProgressDisplayModel.text(operation.snapshot(), clock.get(), translator);
        for (int width = 0; width < 250; width++) {
            String stage = BackupHudDisplayModel.detailedStage( operation.snapshot(), clock.get(), width, pixels, translator);
            String detail = BackupHudDisplayModel.detailedDetail( operation.snapshot(), clock.get(), width, pixels, translator);
            assertTrue(pixels.applyAsInt(stage) <= width); assertTrue(pixels.applyAsInt(detail) <= width);
            if (stage.contains("4") || stage.contains("2") || stage.contains("%")) assertTrue(stage.contains("42%"));
            assertTrue(detail.isEmpty() || detail.equals(text.getDetail()) || detail.equals("Elapsed 8.3 s"));
        }
        assertEquals(text.getStage(), BackupHudDisplayModel.detailedStage( operation.snapshot(), clock.get(), 1000, pixels, translator));
        assertEquals(text.getDetail(), BackupHudDisplayModel.detailedDetail( operation.snapshot(), clock.get(), 1000, pixels, translator));
    }

    @Test public void compactAndDetailedLayoutReserveTheirActualHudDimensionsAndLightBackground() throws Exception {
        assertRect(8, 8, 180, 22, layout(640, 480, 9, BackupProgressStyle.COMPACT, null, 0, 0));
        BackupHudDisplayModel.Layout detailed = layout(640, 480, 9, BackupProgressStyle.DETAILED, null, 0, 0);
        assertRect(8, 8, 232, 50, detailed);
        assertEquals(0x60101820, detailed.getBackgroundColor());
        BackupHudDisplayModel.Layout unicode = layout(640, 480, 13, BackupProgressStyle.COMPACT, null, 0, 0);
        assertEquals(26, unicode.getHeight());
        assertEquals(2, unicode.getBarHeight());
    }

    @Test public void offsetsMoveRightAndDownFromEveryExistingCornerThenClampTheWholePanel() throws Exception {
        for (BackupProgressPosition position : BackupProgressPosition.values()) {
            BackupHudDisplayModel.Layout origin = layout(640, 480, 9, BackupProgressStyle.COMPACT, position, 0, 0);
            BackupHudDisplayModel.Layout moved = layout(640, 480, 9, BackupProgressStyle.COMPACT, position, 3, 4);
            assertEquals(origin.getLeft() + 3, moved.getLeft());
            assertEquals(origin.getTop() + 4, moved.getTop());
            moved = layout(640, 480, 9, BackupProgressStyle.COMPACT, position, -3, -4);
            assertEquals(origin.getLeft() - 3, moved.getLeft());
            assertEquals(origin.getTop() - 4, moved.getTop());
            assertRect(460, 458, 180, 22, layout(640, 480, 9, BackupProgressStyle.COMPACT, position, Integer.MAX_VALUE, Integer.MAX_VALUE));
            assertRect(0, 0, 180, 22, layout(640, 480, 9, BackupProgressStyle.COMPACT, position, Integer.MIN_VALUE, Integer.MIN_VALUE));
        }
        BackupHudDisplayModel.Layout huge = layout(Integer.MAX_VALUE, Integer.MAX_VALUE, 9, BackupProgressStyle.COMPACT, BackupProgressPosition.BOTTOM_RIGHT,
            Integer.MAX_VALUE, Integer.MAX_VALUE);
        assertEquals(Integer.MAX_VALUE - 180, huge.getLeft());
        assertEquals(Integer.MAX_VALUE - 22, huge.getTop());
        BackupHudDisplayModel.Layout limited = layout(100000, 100000, 9, BackupProgressStyle.COMPACT, null, Integer.MAX_VALUE, Integer.MIN_VALUE);
        assertEquals(10008, limited.getLeft());
        assertEquals(0, limited.getTop());
    }

    @Test public void tinyViewportsKeepCompleteTextLinesAndBarInsideReservedRectangle() throws Exception {
        for (BackupProgressStyle style : BackupProgressStyle.values()) {
            for (BackupProgressPosition position : BackupProgressPosition.values()) {
                for (int width : new int[] {-5, 0, 1, 8, 16, 50, 180, 640}) {
                    for (int height : new int[] {-1, 0, 1, 4, 9, 16, 22, 480}) {
                        BackupHudDisplayModel.Layout panel = layout(width, height, 9, style, position, -11, 17);
                        int left = panel.getLeft(), top = panel.getTop();
                        int w = panel.getWidth(), h = panel.getHeight();
                        assertTrue(left >= 0 && top >= 0 && w >= 0 && h >= 0);
                        assertTrue((long) left + w <= Math.max(0, width));
                        assertTrue((long) top + h <= Math.max(0, height));
                        if (style == BackupProgressStyle.COMPACT) {
                            assertEquals(0x60101820, panel.getBackgroundColor());
                            assertTrue(panel.getContentLeft() + panel.getContentWidth() <= w);
                            assertTrue(panel.getBarTop() + panel.getBarHeight() <= h);
                            int textTop = panel.getTextTop();
                            if (textTop >= 0) assertTrue(textTop + 9 <= h);
                        }
                    }
                }
            }
        }
        assertRect(8, 8, 180, 22, layout(640, 480, 9, null, null, 0, 0));
        assertEquals(50, ProgressDisplayModel.height(9));
        ProgressDisplayModel.Bounds old = ProgressDisplayModel.layout(100, 100, 232, 50, null);
        assertEquals(8, old.getLeft()); assertEquals(84, old.getWidth());
    }

    @Test public void compactLineShowsPhasePercentAndActualElapsedWithoutHeaderOrQuantities() throws Exception {
        AtomicLong clock = new AtomicLong(1000000000L);
        OperationProgress operation = new OperationProgress(ProgressKind.BACKUP, clock::get);
        ProgressStep step = operation.begin(ProgressStage.STAGE_FILES, ProgressUnit.FILES, 100);
        clock.addAndGet(8300000000L); step.set(42);
        String line = line(operation.snapshot(), clock.get(), 1000, "en_us", value -> value.length());
        assertEquals("Copying snapshot files · 42% · 8.3 s", line);
        assertFalse(line.contains("Backup")); assertFalse(line.contains("100 files"));
        operation.begin(ProgressStage.ARCHIVE_VERIFY, ProgressUnit.BYTES, -1);
        line = line(operation.snapshot(), clock.get(), 1000, "en_us", value -> value.length());
        assertEquals("Verifying archive · 8.3 s", line);
        assertTrue(ProgressDisplayModel.bar(operation.snapshot(), 100, clock.get()).getWidth() > 0);
    }

    @Test public void terminalLineHasExplicitLocalizedOutcomeAndFrozenElapsedWithoutFalseFailurePercent() throws Exception {
        for (String language : new String[] {"en_us", "zh_cn"}) {
            Map<String, String> values = language(language);
            for (ProgressStatus status : new ProgressStatus[] {ProgressStatus.SUCCEEDED, ProgressStatus.FAILED, ProgressStatus.CANCELLED}) {
                AtomicLong clock = new AtomicLong(0);
                OperationProgress operation = new OperationProgress(ProgressKind.BACKUP, clock::get);
                operation.begin(ProgressStage.PUBLISH, ProgressUnit.NONE, -1);
                clock.set(8300000000L);
                if (status == ProgressStatus.SUCCEEDED) operation.succeed();
                else if (status == ProgressStatus.FAILED) operation.fail(); else operation.cancel();
                String line = line(operation.snapshot(), 50000000000L, 1000, language, value -> value.length());
                assertTrue(line.contains(values.get(ProgressDisplayModel.statusKey(status))));
                assertTrue(line.contains("8.3"));
                assertEquals(status == ProgressStatus.SUCCEEDED, line.contains("100%"));
                assertEquals(status == ProgressStatus.SUCCEEDED ? 100 : 0,
                    ProgressDisplayModel.bar(operation.snapshot(), 100, clock.get()).getWidth());
            }
        }
    }

    @Test public void fittingKeepsUnicodeCodePointsAndNumericFieldsWholeOrOmitsThem() throws Exception {
        AtomicLong clock = new AtomicLong(0);
        OperationProgress operation = new OperationProgress(ProgressKind.BACKUP, clock::get);
        ProgressStep step = operation.begin(ProgressStage.STAGE_FILES, ProgressUnit.FILES, 100);
        clock.set(8300000000L); step.set(42);
        ToIntFunction<String> pixels = text -> text.codePoints().map(point -> point > 127 ? 9 : 4).sum();
        for (String language : new String[] {"en_us", "zh_cn", "supplementary"}) {
            String elapsed = language.equals("zh_cn") ? "8.3 秒" : "8.3 s";
            for (int width = 0; width <= 250; width++) {
                String fitted = line(operation.snapshot(), clock.get(), width, language, pixels);
                assertTrue(pixels.applyAsInt(fitted) <= width);
                assertFalse(!fitted.isEmpty() && Character.isHighSurrogate(fitted.charAt(fitted.length() - 1)));
                if (fitted.contains("4") || fitted.contains("2") || fitted.contains("%")) assertTrue(fitted.contains("42%"));
                if (fitted.contains("8") || fitted.contains("3") || fitted.contains(".")) assertTrue(fitted.contains(elapsed));
            }
        }
    }

    @Test public void bothLanguagesCoverStyleOffsetLabelsTooltipsAndCompactFormats() throws Exception {
        for (String name : new String[] {"en_us", "zh_cn"}) {
            Map<String, String> values = language(name);
            for (String key : new String[] {"worldbackup.config.backup_progress_style", "worldbackup.config.backup_progress_style.tooltip",
                "worldbackup.config.backup_progress_offset_x", "worldbackup.config.backup_progress_offset_x.tooltip",
                "worldbackup.config.backup_progress_offset_y", "worldbackup.config.backup_progress_offset_y.tooltip",
                "worldbackup.style.compact", "worldbackup.style.detailed", "worldbackup.progress.hud.percent", "worldbackup.progress.hud.elapsed"}) {
                assertTrue("Missing " + name + " key " + key, values.containsKey(key));
                assertFalse(values.get(key).trim().isEmpty());
            }
        }
    }

    private static BackupHudDisplayModel.Layout layout(int w, int h, int font, BackupProgressStyle style, BackupProgressPosition anchor, int x, int y) {
        return BackupHudDisplayModel.layout(w, h, font,
            style, anchor, x, y);
    }
    private static void assertRect(int x, int y, int w, int h, BackupHudDisplayModel.Layout actual) {
        assertEquals(x, actual.getLeft()); assertEquals(y, actual.getTop());
        assertEquals(w, actual.getWidth()); assertEquals(h, actual.getHeight());
    }
    private static String line(ProgressSnapshot snapshot, long now, int width, String name, ToIntFunction<String> pixels) throws Exception {
        Map<String, String> values = language(name.equals("supplementary") ? "en_us" : name);
        if (name.equals("supplementary")) values.put(ProgressDisplayModel.stageKey(snapshot.getStage()), "文件😀file");
        ProgressDisplayModel.Translator translator = (key, args) -> String.format(Locale.ROOT, values.get(key), args);
        return BackupHudDisplayModel.line(snapshot, now, width, pixels, translator);
    }
    private static Map<String, String> language(String name) throws Exception {
        Map<String, String> values = new HashMap<>();
        for (String line : Files.readAllLines(Paths.get("src/main/resources/assets/worldbackup/lang/" + name + ".lang"), StandardCharsets.UTF_8)) {
            int equals = line.indexOf('=');
            if (equals > 0) { assertNull("Duplicate key " + line, values.put(line.substring(0, equals), line.substring(equals + 1))); }
        }
        return values;
    }
    @Test public void exposesDedicatedHudDisplayModel() {
        try {
            Class.forName("com.rlcmj.worldbackup.client.BackupHudDisplayModel");
        } catch (ClassNotFoundException missingFeature) {
            fail("Dedicated compact backup HUD model is missing");
        }
    }
}
