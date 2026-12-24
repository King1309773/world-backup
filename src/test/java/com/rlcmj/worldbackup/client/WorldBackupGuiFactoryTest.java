package com.rlcmj.worldbackup.client;

import com.rlcmj.worldbackup.core.BackupMode;
import com.rlcmj.worldbackup.config.BackupProgressPosition;
import net.minecraftforge.fml.client.config.ConfigGuiType;
import net.minecraftforge.fml.client.config.GuiConfigEntries.IConfigEntry;
import net.minecraftforge.fml.client.config.GuiEditArrayEntries.IArrayEntry;
import net.minecraftforge.fml.client.config.IConfigElement;
import org.junit.Test;

import java.util.Collections;
import java.util.List;
import java.util.function.Function;
import java.util.regex.Pattern;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public class WorldBackupGuiFactoryTest {
    @Test public void decoratesHudStylesWithoutChangingRawOrUnknownValues() {
        RecordingElement raw = new RecordingElement("worldbackup.config.backup_progress_style",
            new String[] {"COMPACT", "DETAILED", "MINIMAL", "FUTURE_STYLE"});
        IConfigElement decorated = WorldBackupGuiFactory.decorate(raw, TRANSLATOR);
        assertArrayEquals(raw.validValues, decorated.getValidValues());
        assertArrayEquals(new String[] {"translated:worldbackup.style.compact",
            "translated:worldbackup.style.detailed", "translated:worldbackup.style.minimal",
            "FUTURE_STYLE"}, decorated.getValidValuesDisplay());
        decorated.set("MINIMAL");
        assertEquals("MINIMAL", raw.lastSet);
    }

    @Test public void decoratesChatNoticeModesWithoutChangingRawOrUnknownValues() {
        RecordingElement raw = new RecordingElement("worldbackup.config.chat_notice_mode",
            new String[] {"HUD_SMART", "ALL", "ERRORS_ONLY", "FUTURE_NOTICE"});
        IConfigElement decorated = WorldBackupGuiFactory.decorate(raw, TRANSLATOR);
        assertArrayEquals(raw.validValues, decorated.getValidValues());
        assertArrayEquals(new String[] {
            "translated:worldbackup.chat_notice.hud_smart",
            "translated:worldbackup.chat_notice.all",
            "translated:worldbackup.chat_notice.errors_only",
            "FUTURE_NOTICE"
        }, decorated.getValidValuesDisplay());
        decorated.set("ERRORS_ONLY");
        assertEquals("ERRORS_ONLY", raw.lastSet);
        assertEquals("FUTURE_NOTICE", WorldBackupGuiFactory.chatNoticeTranslationKey("FUTURE_NOTICE"));
    }

    @Test public void flushAndReopenLifecycleSavesPendingConfigBeforeEditorAndRebuildsConfigOnReturn() {
        java.util.List<String> order = new java.util.ArrayList<>();
        WorldBackupGuiFactory.flushAndOpenEditor(
            () -> order.add("saveElements"),
            () -> order.add("syncConfig"),
            () -> order.add("openEditor"));
        assertEquals(java.util.Arrays.asList("saveElements", "syncConfig", "openEditor"), order);

        boolean[] rebuilt = { false };
        WorldBackupGuiFactory.closeEditorToFreshConfig(
            () -> order.add("editorSync"),
            () -> { rebuilt[0] = true; order.add("rebuildConfig"); },
            true);
        assertTrue(rebuilt[0]);
        assertEquals(java.util.Arrays.asList(
            "saveElements", "syncConfig", "openEditor", "editorSync", "rebuildConfig"), order);

        java.util.List<String> cancelOrder = new java.util.ArrayList<>();
        WorldBackupGuiFactory.closeEditorToFreshConfig(
            () -> cancelOrder.add("editorSync"),
            () -> cancelOrder.add("rebuildConfig"),
            false);
        assertEquals(Collections.singletonList("rebuildConfig"), cancelOrder);
    }

    @Test public void temporaryTitleAlwaysRestoresBaseTitleEvenWhenDrawThrows() {
        String[] holder = { "World Backup Configuration" };
        WorldBackupGuiFactory.withTemporaryTitle(v -> holder[0] = v,
            "World Backup Configuration", "", () -> assertEquals("", holder[0]));
        assertEquals("World Backup Configuration", holder[0]);

        boolean threw = false;
        try {
            WorldBackupGuiFactory.withTemporaryTitle(v -> holder[0] = v,
                "World Backup Configuration", "", () -> {
                    assertEquals("", holder[0]);
                    throw new IllegalStateException("boom");
                });
        } catch (IllegalStateException expected) {
            threw = true;
        }
        assertTrue(threw);
        assertEquals("World Backup Configuration", holder[0]);
    }

    @Test public void hudEditorCachesPreviewSamplesAndFitsNarrowToolbarButtonCaptions() {
        for (int i = 0; i < 5; i++) {
            Object first = GuiHudPositionEditor.previewSample(i);
            Object second = GuiHudPositionEditor.previewSample(i);
            assertSame("Preview sample " + i + " must be cached", first, second);
        }
        assertSame(GuiHudPositionEditor.previewSample(0), GuiHudPositionEditor.previewSample(-1));
        assertSame(GuiHudPositionEditor.previewSample(0), GuiHudPositionEditor.previewSample(99));

        String fitted = GuiHudPositionEditor.fitButtonCaption("Style: Detailed Panel", 80,
            text -> text.length() * 6);
        assertTrue("Fitted button caption must respect buttonWidth - 8",
            fitted.length() * 6 <= 72);
        assertEquals("Reset", GuiHudPositionEditor.fitButtonCaption("Reset", 98,
            text -> text.length() * 6));
    }
    private static final Function<String, String> TRANSLATOR =
        key -> "translated:" + key;

    @Test
    public void decoratesAllCornerPositionsWithoutChangingRawOrUnknownValues() {
        RecordingElement raw = new RecordingElement("worldbackup.config.backup_progress_position",
            new String[] {"TOP_LEFT", "TOP_RIGHT", "BOTTOM_LEFT", "BOTTOM_RIGHT", "FUTURE_POSITION"});
        IConfigElement decorated = WorldBackupGuiFactory.decorate(raw, TRANSLATOR);
        assertArrayEquals(raw.validValues, decorated.getValidValues());
        assertArrayEquals(new String[] {"translated:worldbackup.position.top_left",
            "translated:worldbackup.position.top_right", "translated:worldbackup.position.bottom_left",
            "translated:worldbackup.position.bottom_right", "FUTURE_POSITION"},
            decorated.getValidValuesDisplay());
        decorated.set("BOTTOM_LEFT");
        assertEquals("BOTTOM_LEFT", raw.lastSet);
        decorated.set(BackupProgressPosition.TOP_RIGHT);
        assertSame(BackupProgressPosition.TOP_RIGHT, raw.lastSet);
        assertEquals("FUTURE_POSITION", WorldBackupGuiFactory.positionTranslationKey("FUTURE_POSITION"));
    }

    @Test
    public void mapsRawModesToTranslationKeysAndLeavesUnknownValuesRaw() {
        assertEquals("worldbackup.mode.full",
            WorldBackupGuiFactory.modeTranslationKey("FULL"));
        assertEquals("worldbackup.mode.incremental",
            WorldBackupGuiFactory.modeTranslationKey("INCREMENTAL"));
        assertEquals("worldbackup.mode.overwrite",
            WorldBackupGuiFactory.modeTranslationKey("OVERWRITE"));
        assertEquals("FUTURE_MODE",
            WorldBackupGuiFactory.modeTranslationKey("FUTURE_MODE"));
    }

    @Test
    public void decoratesModeDisplayWithoutChangingRawValidValues() {
        RecordingElement raw = new RecordingElement("worldbackup.config.mode",
            new String[] {"FULL", "INCREMENTAL", "OVERWRITE", "FUTURE_MODE"});

        IConfigElement decorated = WorldBackupGuiFactory.decorate(raw, TRANSLATOR);

        assertArrayEquals(raw.validValues, decorated.getValidValues());
        assertArrayEquals(new String[] {
            "translated:worldbackup.mode.full",
            "translated:worldbackup.mode.incremental",
            "translated:worldbackup.mode.overwrite",
            "FUTURE_MODE"
        }, decorated.getValidValuesDisplay());
    }

    @Test
    public void delegatesRawStringAndEnumValuesWhenSettingMode() {
        RecordingElement raw = new RecordingElement("worldbackup.config.mode",
            new String[] {"FULL", "INCREMENTAL", "OVERWRITE"});
        IConfigElement decorated = WorldBackupGuiFactory.decorate(raw, TRANSLATOR);

        decorated.set("INCREMENTAL");
        assertEquals("INCREMENTAL", raw.lastSet);
        decorated.set(BackupMode.OVERWRITE);
        assertSame(BackupMode.OVERWRITE, raw.lastSet);
    }

    @Test
    public void decoratesCompressionDisplayWithoutChangingRawValidValues() {
        RecordingElement raw = new RecordingElement("worldbackup.config.compression_profile",
            new String[] {"FAST", "BALANCED", "SMALL", "FUTURE_PROFILE"});

        IConfigElement decorated = WorldBackupGuiFactory.decorate(raw, TRANSLATOR);

        assertArrayEquals(raw.validValues, decorated.getValidValues());
        assertArrayEquals(new String[] {
            "translated:worldbackup.compression.fast",
            "translated:worldbackup.compression.balanced",
            "translated:worldbackup.compression.small",
            "FUTURE_PROFILE"
        }, decorated.getValidValuesDisplay());
        decorated.set("SMALL");
        assertEquals("SMALL", raw.lastSet);
    }

    @Test
    public void recursivelyDecoratesCompressionElementsInsideCategories() {
        RecordingElement compression = new RecordingElement(
            "worldbackup.config.compression_profile", new String[] {"BALANCED"});
        RecordingElement category = new RecordingElement("worldbackup.config.category", null);
        category.children = Collections.<IConfigElement>singletonList(compression);

        IConfigElement decorated = WorldBackupGuiFactory.decorate(category, TRANSLATOR);

        assertArrayEquals(new String[] {"translated:worldbackup.compression.balanced"},
            decorated.getChildElements().get(0).getValidValuesDisplay());
    }

    @Test
    public void leavesNonModeDisplayValuesUntouched() {
        RecordingElement raw = new RecordingElement("worldbackup.config.backup_path",
            new String[] {"raw"});
        raw.validValuesDisplay = new String[] {"delegate display"};

        IConfigElement decorated = WorldBackupGuiFactory.decorate(raw, TRANSLATOR);

        assertSame(raw.validValuesDisplay, decorated.getValidValuesDisplay());
    }

    @Test
    public void recursivelyDecoratesModeElementsInsideCategories() {
        RecordingElement mode = new RecordingElement("worldbackup.config.mode",
            new String[] {"FULL"});
        RecordingElement category = new RecordingElement("worldbackup.config.category", null);
        category.children = Collections.<IConfigElement>singletonList(mode);

        IConfigElement decorated = WorldBackupGuiFactory.decorate(category, TRANSLATOR);

        assertArrayEquals(new String[] {"translated:worldbackup.mode.full"},
            decorated.getChildElements().get(0).getValidValuesDisplay());
    }

    private static final class RecordingElement implements IConfigElement {
        private final String languageKey;
        private final String[] validValues;
        private String[] validValuesDisplay;
        private Object lastSet;
        private List<IConfigElement> children = Collections.emptyList();

        private RecordingElement(String languageKey, String[] validValues) {
            this.languageKey = languageKey;
            this.validValues = validValues;
            this.validValuesDisplay = validValues;
        }

        @Override public boolean isProperty() { return validValues != null; }
        @Override public Class<? extends IConfigEntry> getConfigEntryClass() { return null; }
        @Override public Class<? extends IArrayEntry> getArrayEntryClass() { return null; }
        @Override public String getName() { return "name"; }
        @Override public String getQualifiedName() { return "qualified"; }
        @Override public String getLanguageKey() { return languageKey; }
        @Override public String getComment() { return "comment"; }
        @Override public List<IConfigElement> getChildElements() { return children; }
        @Override public ConfigGuiType getType() { return ConfigGuiType.STRING; }
        @Override public boolean isList() { return false; }
        @Override public boolean isListLengthFixed() { return false; }
        @Override public int getMaxListLength() { return -1; }
        @Override public boolean isDefault() { return false; }
        @Override public Object getDefault() { return "FULL"; }
        @Override public Object[] getDefaults() { return new Object[] {"FULL"}; }
        @Override public void setToDefault() { }
        @Override public boolean requiresWorldRestart() { return false; }
        @Override public boolean showInGui() { return true; }
        @Override public boolean requiresMcRestart() { return false; }
        @Override public Object get() { return "FULL"; }
        @Override public Object[] getList() { return new Object[0]; }
        @Override public void set(Object value) { lastSet = value; }
        @Override public void set(Object[] values) { lastSet = values; }
        @Override public String[] getValidValues() { return validValues; }
        @Override public String[] getValidValuesDisplay() { return validValuesDisplay; }
        @Override public Object getMinValue() { return null; }
        @Override public Object getMaxValue() { return null; }
        @Override public Pattern getValidationPattern() { return null; }
    }
}
