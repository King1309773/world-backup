package com.rlcmj.worldbackup.client;

import com.rlcmj.worldbackup.config.WorldBackupConfig;
import com.rlcmj.worldbackup.config.BackupProgressPosition;
import com.rlcmj.worldbackup.progress.OperationProgress;
import com.rlcmj.worldbackup.progress.ProgressKind;
import com.rlcmj.worldbackup.progress.ProgressSnapshot;
import com.rlcmj.worldbackup.progress.ProgressStage;
import com.rlcmj.worldbackup.progress.ProgressStatus;
import com.rlcmj.worldbackup.progress.ProgressUnit;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Arrays;
import java.util.Map;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.ToIntFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assert.assertThrows;

public class ProgressDisplayModelTest {
    @Test
    public void exposesCornerProgressDisplayFeature() throws Exception {
        try {
            assertEquals(true, WorldBackupConfig.class.getField("showBackupProgress").get(null));
            assertEquals("TOP_LEFT", WorldBackupConfig.class
                .getField("backupProgressPosition").get(null).toString());
            Class.forName("com.rlcmj.worldbackup.client.ProgressDisplayModel");
            Class.forName("com.rlcmj.worldbackup.client.ProgressRenderer");
        } catch (ReflectiveOperationException missingFeature) {
            fail("Configurable corner progress display is missing: " + missingFeature);
        }
    }

    @Test public void anchorsEveryCornerWithEightPixelMargins() {
        assertBounds(8, 8, 232, 50, bounds(640, 480, BackupProgressPosition.TOP_LEFT));
        assertBounds(400, 8, 232, 50, bounds(640, 480, BackupProgressPosition.TOP_RIGHT));
        assertBounds(8, 422, 232, 50, bounds(640, 480, BackupProgressPosition.BOTTOM_LEFT));
        assertBounds(400, 422, 232, 50, bounds(640, 480, BackupProgressPosition.BOTTOM_RIGHT));
    }

    @Test public void clampsAllCornersInsideNarrowTinyAndEmptyViewports() {
        for (BackupProgressPosition position : BackupProgressPosition.values()) {
            for (int width : new int[] {-5, 0, 1, 3, 8, 16, 50, 200}) {
                for (int height : new int[] {-1, 0, 1, 4, 15, 30, 100}) {
                    ProgressDisplayModel.Bounds layout = bounds(width, height, position);
                    assertTrue(layout.getLeft() >= 0);
                    assertTrue(layout.getTop() >= 0);
                    assertTrue(layout.getWidth() >= 0);
                    assertTrue(layout.getHeight() >= 0);
                    assertTrue((long) layout.getLeft() + layout.getWidth() <= Math.max(0, width));
                    assertTrue((long) layout.getTop() + layout.getHeight() <= Math.max(0, height));
                }
            }
        }
        assertBounds(8, 8, 84, 50, bounds(100, 100, null));
        assertBounds(0, 0, 0, 0,
            ProgressDisplayModel.layout(100, 100, -1, -1, null));
    }

    @Test public void fittedContentOmitsLinesThatCannotFitAndKeepsBarInside() {
        for (int width : new int[] {0, 1, 5, 16, 232}) {
            for (int height = 0; height <= 65; height++) {
                ProgressDisplayModel.ContentLayout layout =
                    ProgressDisplayModel.contentLayout(width, height, 9);
                assertTrue(layout.getLeft() >= 0);
                assertTrue(layout.getWidth() >= 0);
                assertTrue(layout.getLeft() + layout.getWidth() <= width);
                assertTrue(layout.getBarTop() >= 0);
                assertTrue(layout.getBarTop() + layout.getBarHeight() <= height);
                for (int top : new int[] {layout.getHeaderTop(), layout.getStageTop(),
                        layout.getDetailTop()}) {
                    if (top >= 0) assertTrue(top + 9 <= height);
                }
            }
        }
        assertEquals(-1, ProgressDisplayModel.contentLayout(1, 1, 9).getStageTop());
        assertEquals(1, ProgressDisplayModel.contentLayout(1, 1, 9).getBarHeight());
        assertTrue(ProgressDisplayModel.contentLayout(232, 50, 9).getHeaderTop() >= 0);
        assertTrue(ProgressDisplayModel.contentLayout(232, 50, 9).getDetailTop() >= 0);
    }

    @Test public void trimsLongEnglishAndCjkByMeasuredPixelsAndKeepsCodePointsWhole() {
        ToIntFunction<String> pixels = value -> value.codePoints()
            .map(point -> point > 127 ? 9 : 4).sum();
        for (String text : new String[] {"A very long archive verification stage",
                "正在校验备份归档与原始存档文件", "文件😀file"}) {
            for (int width = -1; width < 100; width++) {
                String fitted = ProgressDisplayModel.fitText(text, width, pixels);
                assertTrue(pixels.applyAsInt(fitted) <= Math.max(0, width));
                assertTrue(text.startsWith(fitted));
                assertFalse(!fitted.isEmpty()
                    && Character.isHighSurrogate(fitted.charAt(fitted.length() - 1)));
            }
        }
    }

    @Test public void hudRequiresEnabledVisibleLoadedWorldAndCurrentServer() {
        ProgressSnapshot snapshot = new OperationProgress(ProgressKind.BACKUP).snapshot();
        assertTrue(visible(snapshot, true, false, true, true, System.nanoTime()));
        assertFalse(visible(snapshot, false, false, true, true, System.nanoTime()));
        assertFalse(visible(snapshot, true, true, true, true, System.nanoTime()));
        assertFalse(visible(snapshot, true, false, false, true, System.nanoTime()));
        assertFalse(visible(snapshot, true, false, true, false, System.nanoTime()));
        assertFalse(visible(null, true, false, true, true, System.nanoTime()));
        for (ProgressKind kind : new ProgressKind[] {ProgressKind.LOAD, ProgressKind.RESTORE}) {
            assertFalse(visible(new OperationProgress(kind).snapshot(),
                true, false, true, true, System.nanoTime()));
        }
    }

    @Test public void terminalHudExpiresAtStatusSpecificRetentionAndHandlesWraparound() {
        for (ProgressStatus status : new ProgressStatus[] {ProgressStatus.SUCCEEDED,
                ProgressStatus.SKIPPED, ProgressStatus.FAILED, ProgressStatus.CANCELLED}) {
            long expectedRetention = status == ProgressStatus.SKIPPED ? 1500000000L
                : status == ProgressStatus.FAILED ? 4000000000L : 3000000000L;
            assertEquals(expectedRetention, ProgressDisplayModel.retentionNanos(status));
            for (long base : new long[] {-5000000000L, Long.MAX_VALUE - 1000000000L}) {
                AtomicLong clock = new AtomicLong(base);
                OperationProgress operation = new OperationProgress(ProgressKind.BACKUP, clock::get);
                clock.addAndGet(500000000L);
                finish(operation, status);
                ProgressSnapshot snapshot = operation.snapshot();
                assertTrue(visible(snapshot, true, false, true, true, clock.get()));
                assertTrue(visible(snapshot, true, false, true, true, clock.get() + expectedRetention - 1L));
                assertFalse(visible(snapshot, true, false, true, true, clock.get() + expectedRetention));
            }
        }
    }

    @Test public void skippedSnapshotExposesFullMutedBarWithoutOneHundredPercentText() throws Exception {
        AtomicLong clock = new AtomicLong(0L);
        OperationProgress operation = new OperationProgress(ProgressKind.BACKUP, clock::get);
        operation.begin(ProgressStage.SCAN_FILES, ProgressUnit.FILES, 10);
        clock.set(300000000L);
        operation.skip();
        ProgressSnapshot skipped = operation.snapshot();
        assertEquals(-1, skipped.getPercent());
        ProgressDisplayModel.Text text = text(skipped, clock.get());
        assertFalse(text.getStage().contains("100%"));
        assertTrue(text.getHeader().contains("Skipped"));
        ProgressDisplayModel.Bar bar = ProgressDisplayModel.bar(skipped, 100, clock.get());
        assertEquals(0, bar.getLeft());
        assertEquals(100, bar.getWidth());
    }

    @Test public void elapsedAndRetentionUseSignedNanoTimeDifferencesAcrossWrap() {
        AtomicLong clock = new AtomicLong(Long.MAX_VALUE - 1000000000L);
        OperationProgress operation = new OperationProgress(ProgressKind.BACKUP, clock::get);
        clock.addAndGet(2000000000L);
        assertEquals(2000000000L,
            ProgressDisplayModel.elapsedNanos(operation.snapshot(), clock.get()));
        operation.succeed();
        assertEquals(2000000000L,
            ProgressDisplayModel.elapsedNanos(operation.snapshot(), clock.get() + 5000000000L));
        assertTrue(visible(operation.snapshot(), true, false, true, true,
            clock.get() + 2999999999L));
        assertFalse(visible(operation.snapshot(), true, false, true, true,
            clock.get() + 3000000000L));
    }

    @Test public void knownProgressLabelsCurrentStagePercentAndQuantity() throws Exception {
        AtomicLong clock = new AtomicLong(0);
        OperationProgress operation = new OperationProgress(ProgressKind.BACKUP, clock::get);
        com.rlcmj.worldbackup.progress.ProgressStep step = operation.begin(
            ProgressStage.STAGE_FILES, ProgressUnit.FILES, 10);
        clock.set(1500000000L);
        step.set(4);
        ProgressDisplayModel.Text text = text(operation.snapshot(), clock.get());
        assertEquals("Backup · Running", text.getHeader());
        assertEquals("Current stage: Copying snapshot files (40%)", text.getStage());
        assertEquals("4 / 10 files · Elapsed 1.5 s", text.getDetail());
        assertFalse(text.isRolling());
        assertEquals(40, text.getPercent());
        assertEquals(40, ProgressDisplayModel.bar(operation.snapshot(), 100, clock.get()).getWidth());
    }

    @Test public void unknownProgressShowsActualCountAndMovesOnlyWhileRunning() throws Exception {
        AtomicLong clock = new AtomicLong(-1000000000L);
        OperationProgress operation = new OperationProgress(ProgressKind.BACKUP, clock::get);
        com.rlcmj.worldbackup.progress.ProgressStep step = operation.begin(
            ProgressStage.SCAN_FILES, ProgressUnit.FILES, -1);
        clock.addAndGet(250000000L);
        step.set(12);
        ProgressDisplayModel.Text text = text(operation.snapshot(), clock.get());
        assertEquals(-1, text.getPercent());
        assertTrue(text.isRolling());
        assertTrue(text.getDetail().startsWith("12 files"));
        assertFalse(text.getStage().contains("%"));
        ProgressDisplayModel.Bar first = ProgressDisplayModel.bar(operation.snapshot(), 100, clock.get());
        ProgressDisplayModel.Bar later = ProgressDisplayModel.bar(operation.snapshot(), 100, clock.get() + 400000000L);
        assertTrue(first.getLeft() != later.getLeft());
        assertTrue(first.getWidth() > 0);
        assertTrue(later.getLeft() + later.getWidth() <= 100);
        operation.fail();
        assertFalse(text(operation.snapshot(), clock.get()).isRolling());
        assertEquals(0, ProgressDisplayModel.bar(operation.snapshot(), 100, clock.get()).getWidth());
    }

    @Test public void zeroAndMaxTotalsStayBoundedWithoutInventingOverallCompletion() throws Exception {
        AtomicLong clock = new AtomicLong(0);
        OperationProgress operation = new OperationProgress(ProgressKind.LOAD, clock::get);
        com.rlcmj.worldbackup.progress.ProgressStep zero = operation.begin(
            ProgressStage.CHECK_BACKUPS, ProgressUnit.BACKUPS, 0);
        assertEquals(0, text(operation.snapshot(), 0).getPercent());
        zero.complete();
        assertEquals(100, text(operation.snapshot(), 0).getPercent());
        assertTrue(text(operation.snapshot(), 0).getHeader().contains("Running"));
        com.rlcmj.worldbackup.progress.ProgressStep huge = operation.begin(
            ProgressStage.ARCHIVE_WRITE, ProgressUnit.BYTES, Long.MAX_VALUE);
        clock.set(300000000L);
        huge.set(Long.MAX_VALUE - 1);
        assertEquals(99, text(operation.snapshot(), clock.get()).getPercent());
        assertEquals(2126008810, ProgressDisplayModel.bar(operation.snapshot(),
            Integer.MAX_VALUE, clock.get()).getWidth());
        operation.succeed();
        assertEquals(100, text(operation.snapshot(), clock.get()).getPercent());
    }

    @Test public void failuresAndCancellationKeepExplicitLabelsWithoutSuccessfulPercent() throws Exception {
        for (ProgressStatus status : new ProgressStatus[] {ProgressStatus.FAILED,
                ProgressStatus.CANCELLED}) {
            AtomicLong clock = new AtomicLong(0);
            OperationProgress operation = new OperationProgress(ProgressKind.BACKUP, clock::get);
            operation.begin(ProgressStage.PUBLISH, ProgressUnit.NONE, -1);
            clock.set(2000000000L);
            finish(operation, status);
            ProgressDisplayModel.Text text = text(operation.snapshot(), 9000000000L);
            String label = status == ProgressStatus.FAILED ? "Failed" : "Cancelled";
            assertTrue(text.getHeader().contains(label));
            assertTrue(text.getStage().contains(label));
            assertFalse(text.getStage().contains("100%"));
            assertEquals("Elapsed 2.0 s", text.getDetail());
            assertFalse(text.isRolling());
        }
    }

    @Test public void bothLanguagesCoverEveryProgressEnumAndPosition() throws Exception {
        Map<String, String> english = language("en_us");
        Map<String, String> chinese = language("zh_cn");
        for (Map<String, String> values : Arrays.asList(english, chinese)) {
            for (ProgressStage stage : ProgressStage.values()) resolved(values, ProgressDisplayModel.stageKey(stage));
            for (ProgressKind kind : ProgressKind.values()) resolved(values, ProgressDisplayModel.kindKey(kind));
            for (ProgressStatus status : ProgressStatus.values()) resolved(values, ProgressDisplayModel.statusKey(status));
            for (ProgressUnit unit : ProgressUnit.values()) resolved(values, ProgressDisplayModel.unitKey(unit));
            for (BackupProgressPosition position : BackupProgressPosition.values()) {
                resolved(values, WorldBackupGuiFactory.positionTranslationKey(position.name()));
            }
            for (String key : new String[] {"worldbackup.progress.current_stage",
                    "worldbackup.progress.current_stage_percent", "worldbackup.progress.quantity.known",
                    "worldbackup.progress.quantity.unknown", "worldbackup.progress.elapsed", "worldbackup.progress.percent",
                    "worldbackup.config.show_backup_progress", "worldbackup.config.show_backup_progress.tooltip",
                    "worldbackup.config.backup_progress_position", "worldbackup.config.backup_progress_position.tooltip"}) {
                resolved(values, key);
            }
        }
        for (String key : english.keySet()) {
            if (key.startsWith("worldbackup.progress.") || key.startsWith("worldbackup.position.")) {
                assertEquals("Placeholder count for " + key,
                    placeholders(english.get(key)), placeholders(chinese.get(key)));
            }
        }
    }

    @Test public void sharedDrawingGuardRestoresAfterOrdinaryFailureAndDoesNotMaskVmErrors() {
        AtomicBoolean restored = new AtomicBoolean();
        ProgressRenderer.drawSafely(() -> { throw new IllegalStateException("ordinary drawing failure"); },
            () -> restored.set(true));
        assertTrue(restored.get());
        restored.set(false);
        assertThrows(OutOfMemoryError.class,
            () -> ProgressRenderer.drawSafely(() -> { throw new OutOfMemoryError("test only"); },
                () -> restored.set(true)));
        assertTrue(restored.get());
    }

    @Test public void fittedStageKeepsPercentageAndFailureLabelWhileDetailKeepsElapsed() throws Exception {
        AtomicLong clock = new AtomicLong(0);
        OperationProgress operation = new OperationProgress(ProgressKind.BACKUP, clock::get);
        operation.begin(ProgressStage.RESTORE_PROTECT_CURRENT, ProgressUnit.BYTES, Long.MAX_VALUE);
        ProgressDisplayModel.Text running = text(operation.snapshot(), 1500000000L);
        ToIntFunction<String> pixels = value -> value.length() * 6;
        String stage = ProgressDisplayModel.fitStage(running, 100, pixels);
        assertTrue(stage.endsWith("(0%)"));
        assertTrue(pixels.applyAsInt(stage) <= 100);
        String detail = ProgressDisplayModel.fitDetail(running, 100, pixels);
        assertTrue(detail.endsWith("Elapsed 1.5 s"));
        assertEquals("Elapsed 1.5 s", detail);
        assertTrue(pixels.applyAsInt(detail) <= 100);
        operation.fail();
        String failed = ProgressDisplayModel.fitStage(text(operation.snapshot(), 0), 80, pixels);
        assertTrue(failed.endsWith("Failed"));
        for (int width = 0; width < 80; width++) {
            assertTrue(pixels.applyAsInt(ProgressDisplayModel.fitStage(running, width, pixels)) <= width);
            assertTrue(pixels.applyAsInt(ProgressDisplayModel.fitDetail(running, width, pixels)) <= width);
        }
    }

    @Test public void byteQuantitiesUseExplicitBinaryUnitsAndKeepElapsedAtNormalWidth() throws Exception {
        AtomicLong clock = new AtomicLong(0);
        OperationProgress operation = new OperationProgress(ProgressKind.BACKUP, clock::get);
        com.rlcmj.worldbackup.progress.ProgressStep step = operation.begin(
            ProgressStage.ARCHIVE_WRITE, ProgressUnit.BYTES, 10485760L);
        clock.set(1500000000L);
        step.set(4194304L);
        ProgressDisplayModel.Text text = text(operation.snapshot(), clock.get());
        assertEquals("4.0 MiB / 10.0 MiB · Elapsed 1.5 s", text.getDetail());
        assertEquals(text.getDetail(), ProgressDisplayModel.fitDetail(text, 222,
            value -> value.length() * 6));
        operation.begin(ProgressStage.ARCHIVE_WRITE, ProgressUnit.BYTES, Long.MAX_VALUE);
        assertTrue(text(operation.snapshot(), clock.get()).getDetail().contains("8.0 EiB"));
    }

    @Test public void fitTextHandlesSurrogatePairsAndUsesLogarithmicWidthLookups() {
        String emoji = "\uD83D\uDE00";
        String sample = "a" + emoji + "b" + emoji + "c";
        ToIntFunction<String> codePointWidth = value -> value.codePointCount(0, value.length()) * 10;
        assertEquals("", ProgressDisplayModel.fitText(sample, 0, codePointWidth));
        assertEquals("", ProgressDisplayModel.fitText(sample, 9, codePointWidth));
        assertEquals("a", ProgressDisplayModel.fitText(sample, 10, codePointWidth));
        assertEquals("a", ProgressDisplayModel.fitText(sample, 19, codePointWidth));
        assertEquals("a" + emoji, ProgressDisplayModel.fitText(sample, 20, codePointWidth));
        assertEquals("a" + emoji + "b", ProgressDisplayModel.fitText(sample, 30, codePointWidth));
        assertEquals("a" + emoji + "b" + emoji, ProgressDisplayModel.fitText(sample, 40, codePointWidth));
        assertEquals(sample, ProgressDisplayModel.fitText(sample, 50, codePointWidth));

        StringBuilder longText = new StringBuilder();
        for (int i = 0; i < 512; i++) longText.append('x');
        int[] calls = { 0 };
        String fitted = ProgressDisplayModel.fitText(longText.toString(), 200, s -> {
            calls[0]++;
            return s.length() * 6;
        });
        assertEquals(33, fitted.length());
        assertTrue("Expected binary search (<= 16 calls), got " + calls[0], calls[0] <= 16);
    }

    @Test
    public void drawHudLineEnablesAlphaBlendingBeforeRenderingShadowedText() throws Exception {
        java.util.List<String> calls = new java.util.ArrayList<>();
        org.objectweb.asm.ClassReader reader =
            new org.objectweb.asm.ClassReader(ProgressRenderer.class.getName());
        reader.accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM5) {
            @Override
            public org.objectweb.asm.MethodVisitor visitMethod(int access, String name,
                    String descriptor, String signature, String[] exceptions) {
                if (!"drawHudLine".equals(name)) return null;
                return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM5) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String methodName,
                            String methodDesc, boolean isInterface) {
                        calls.add(owner + "." + methodName);
                    }
                };
            }
        }, org.objectweb.asm.ClassReader.SKIP_DEBUG | org.objectweb.asm.ClassReader.SKIP_FRAMES);

        int enableBlendIdx = calls.indexOf("net/minecraft/client/renderer/GlStateManager.enableBlend");
        int blendFuncIdx = calls.indexOf("net/minecraft/client/renderer/GlStateManager.tryBlendFuncSeparate");
        int drawIdx = calls.indexOf("net/minecraft/client/gui/FontRenderer.drawStringWithShadow");
        assertTrue("drawHudLine must call GlStateManager.enableBlend (Gui.drawRect disables it), calls=" + calls,
            enableBlendIdx >= 0);
        assertTrue("drawHudLine must configure alpha blend factors, calls=" + calls,
            blendFuncIdx >= 0);
        assertTrue("drawHudLine must enable blend before FontRenderer.drawStringWithShadow, calls=" + calls,
            enableBlendIdx < drawIdx && blendFuncIdx < drawIdx);
    }

    @Test
    public void progressRendererColorBufferSatisfiesLwjgl2GlGetFloatMinimumCapacity() throws Exception {
        java.lang.reflect.Field field = ProgressRenderer.class.getDeclaredField("COLOR_BUFFER");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        ThreadLocal<java.nio.FloatBuffer> threadLocal =
            (ThreadLocal<java.nio.FloatBuffer>) field.get(null);
        java.nio.FloatBuffer buffer = threadLocal.get();
        buffer.clear();
        assertTrue("LWJGL 2 GL11.glGetFloat requires >= 16 remaining elements, got " + buffer.remaining(),
            buffer.remaining() >= 16);
    }

    private static ProgressDisplayModel.Bounds bounds(int width, int height, BackupProgressPosition position) {
        return ProgressDisplayModel.layout(width, height, 232, 50, position);
    }
    private static void assertBounds(int left, int top, int width, int height, ProgressDisplayModel.Bounds actual) {
        assertEquals(left, actual.getLeft()); assertEquals(top, actual.getTop());
        assertEquals(width, actual.getWidth()); assertEquals(height, actual.getHeight());
    }
    private static boolean visible(ProgressSnapshot snapshot, boolean enabled, boolean hidden,
            boolean world, boolean server, long now) {
        return ProgressDisplayModel.showBackup(snapshot, enabled, hidden, world, server, now);
    }
    private static void finish(OperationProgress operation, ProgressStatus status) {
        if (status == ProgressStatus.SUCCEEDED) operation.succeed();
        else if (status == ProgressStatus.SKIPPED) operation.skip();
        else if (status == ProgressStatus.FAILED) operation.fail();
        else operation.cancel();
    }
    private static ProgressDisplayModel.Text text(ProgressSnapshot snapshot, long now) throws Exception {
        Map<String, String> values = language("en_us");
        return ProgressDisplayModel.text(snapshot, now,
            (key, arguments) -> String.format(Locale.ROOT, values.get(key), arguments));
    }
    private static Map<String, String> language(String name) throws Exception {
        Map<String, String> values = new HashMap<>();
        for (String line : Files.readAllLines(Paths.get("src/main/resources/assets/worldbackup/lang/" + name + ".lang"),
                StandardCharsets.UTF_8)) {
            int equals = line.indexOf('=');
            if (equals > 0) {
                String key = line.substring(0, equals);
                assertFalse("Duplicate key: " + key, values.containsKey(key));
                values.put(key, line.substring(equals + 1));
            }
        }
        return values;
    }
    private static void resolved(Map<String, String> values, String key) {
        assertTrue("Missing key: " + key, values.containsKey(key));
        assertFalse(values.get(key).trim().isEmpty());
        assertFalse(values.get(key).equals(key));
    }
    private static int placeholders(String value) {
        assertTrue("Missing counterpart language value", value != null);
        Matcher matcher = Pattern.compile("%(?:\\d+\\$)?[sd]").matcher(value);
        int count = 0;
        while (matcher.find()) count++;
        return count;
    }
}
