package com.rlcmj.worldbackup.client;

import com.rlcmj.worldbackup.WorldBackup;
import com.rlcmj.worldbackup.config.WorldBackupConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.resources.I18n;
import net.minecraftforge.common.config.Config;
import net.minecraftforge.common.config.ConfigElement;
import net.minecraftforge.common.config.ConfigManager;
import net.minecraftforge.fml.client.IModGuiFactory;
import net.minecraftforge.fml.client.config.ConfigGuiType;
import net.minecraftforge.fml.client.config.GuiButtonExt;
import net.minecraftforge.fml.client.config.GuiConfig;
import net.minecraftforge.fml.client.config.GuiConfigEntries.IConfigEntry;
import net.minecraftforge.fml.client.config.GuiEditArrayEntries.IArrayEntry;
import net.minecraftforge.fml.client.config.IConfigElement;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

public final class WorldBackupGuiFactory implements IModGuiFactory {
    static final int OPEN_HUD_EDITOR_ID = 0x5743;

    @Override
    public void initialize(Minecraft minecraftInstance) { }

    @Override
    public boolean hasConfigGui() {
        return true;
    }

    @Override
    public GuiScreen createConfigGui(GuiScreen parentScreen) {
        String title = I18n.format("worldbackup.config.title");
        List<IConfigElement> elements = ConfigElement.from(WorldBackupConfig.class)
            .getChildElements();
        elements.sort(Comparator.comparing(
            element -> I18n.format(element.getLanguageKey())));
        return new WorldBackupGuiConfig(parentScreen,
            decorate(elements, key -> I18n.format(key)), title);
    }

    @Override
    public Set<RuntimeOptionCategoryElement> runtimeGuiCategories() {
        return Collections.emptySet();
    }

    static void flushAndOpenEditor(Runnable saveElements, Runnable syncConfig, Runnable openEditor) {
        saveElements.run();
        syncConfig.run();
        openEditor.run();
    }

    static void closeEditorToFreshConfig(Runnable syncEditorChanges, Runnable openFreshConfig, boolean save) {
        if (save) {
            syncEditorChanges.run();
        }
        openFreshConfig.run();
    }

    static void withTemporaryTitle(java.util.function.Consumer<String> titleSetter,
                                   String baseTitle,
                                   String temporaryTitle,
                                   Runnable drawAction) {
        titleSetter.accept(temporaryTitle);
        try {
            drawAction.run();
        } finally {
            titleSetter.accept(baseTitle);
        }
    }

    static List<IConfigElement> decorate(List<IConfigElement> elements,
            Function<String, String> translator) {
        List<IConfigElement> decorated = new ArrayList<IConfigElement>(elements.size());
        for (IConfigElement element : elements) {
            decorated.add(decorate(element, translator));
        }
        return decorated;
    }

    static IConfigElement decorate(IConfigElement element,
            Function<String, String> translator) {
        return new LocalizedConfigElement(element, translator);
    }

    static String modeTranslationKey(String rawValue) {
        if ("FULL".equals(rawValue)) {
            return "worldbackup.mode.full";
        }
        if ("INCREMENTAL".equals(rawValue)) {
            return "worldbackup.mode.incremental";
        }
        if ("OVERWRITE".equals(rawValue)) {
            return "worldbackup.mode.overwrite";
        }
        return rawValue;
    }

    static String compressionTranslationKey(String rawValue) {
        if ("FAST".equals(rawValue)) {
            return "worldbackup.compression.fast";
        }
        if ("BALANCED".equals(rawValue)) {
            return "worldbackup.compression.balanced";
        }
        if ("SMALL".equals(rawValue)) {
            return "worldbackup.compression.small";
        }
        return rawValue;
    }

    static String positionTranslationKey(String rawValue) {
        if ("TOP_LEFT".equals(rawValue)) return "worldbackup.position.top_left";
        if ("TOP_RIGHT".equals(rawValue)) return "worldbackup.position.top_right";
        if ("BOTTOM_LEFT".equals(rawValue)) return "worldbackup.position.bottom_left";
        if ("BOTTOM_RIGHT".equals(rawValue)) return "worldbackup.position.bottom_right";
        return rawValue;
    }

    static String styleTranslationKey(String rawValue) {
        if ("COMPACT".equals(rawValue)) return "worldbackup.style.compact";
        if ("DETAILED".equals(rawValue)) return "worldbackup.style.detailed";
        if ("MINIMAL".equals(rawValue)) return "worldbackup.style.minimal";
        return rawValue;
    }

    static String chatNoticeTranslationKey(String rawValue) {
        if ("HUD_SMART".equals(rawValue)) return "worldbackup.chat_notice.hud_smart";
        if ("ALL".equals(rawValue)) return "worldbackup.chat_notice.all";
        if ("ERRORS_ONLY".equals(rawValue)) return "worldbackup.chat_notice.errors_only";
        return rawValue;
    }

    static final class WorldBackupGuiConfig extends GuiConfig {
        private final String baseTitle;
        private GuiButton hudEditorButton;

        WorldBackupGuiConfig(GuiScreen parentScreen, List<IConfigElement> configElements, String title) {
            super(parentScreen, configElements, WorldBackup.MOD_ID, false, false, title);
            this.baseTitle = title;
        }

        @Override
        public void initGui() {
            super.initGui();
            String label = I18n.format("gui.worldbackup.hud_editor.open");
            int desiredWidth = fontRenderer.getStringWidth(label) + 14;
            int btnWidth = Math.min(Math.max(96, desiredWidth), Math.max(72, width / 3));
            String fittedLabel = ProgressDisplayModel.fitText(label, Math.max(0, btnWidth - 8),
                fontRenderer::getStringWidth);
            hudEditorButton = new GuiButtonExt(OPEN_HUD_EDITOR_ID,
                Math.max(4, width - btnWidth - 8), 6, btnWidth, 20, fittedLabel);
            buttonList.add(hudEditorButton);
        }

        @Override
        public void drawScreen(int mouseX, int mouseY, float partialTicks) {
            int titleWidth = fontRenderer.getStringWidth(baseTitle);
            int rightLimit = hudEditorButton != null ? hudEditorButton.x - 8 : width - 8;
            boolean collides = (width / 2 + titleWidth / 2) > rightLimit;
            withTemporaryTitle(value -> this.title = value, baseTitle, collides ? "" : baseTitle, () -> {
                super.drawScreen(mouseX, mouseY, partialTicks);
                if (collides && rightLimit > 16) {
                    String fitted = ProgressDisplayModel.fitText(baseTitle, rightLimit - 8,
                        fontRenderer::getStringWidth);
                    fontRenderer.drawStringWithShadow(fitted, 8.0f, 12.0f, 0xFFFFFFFF);
                }
            });
        }

        @Override
        protected void actionPerformed(GuiButton button) {
            if (button.id == OPEN_HUD_EDITOR_ID) {
                flushAndOpenEditor(
                    () -> {
                        if (this.entryList != null) {
                            this.entryList.saveConfigElements();
                        }
                    },
                    () -> ConfigManager.sync(WorldBackup.MOD_ID, Config.Type.INSTANCE),
                    () -> this.mc.displayGuiScreen(new GuiHudPositionEditor(this.parentScreen)));
                return;
            }
            super.actionPerformed(button);
        }
    }

    private static final class LocalizedConfigElement implements IConfigElement {
        private final IConfigElement delegate;
        private final Function<String, String> translator;

        private LocalizedConfigElement(IConfigElement delegate,
                Function<String, String> translator) {
            this.delegate = delegate;
            this.translator = translator;
        }

        @Override public boolean isProperty() { return delegate.isProperty(); }
        @Override public Class<? extends IConfigEntry> getConfigEntryClass() {
            return delegate.getConfigEntryClass();
        }
        @Override public Class<? extends IArrayEntry> getArrayEntryClass() {
            return delegate.getArrayEntryClass();
        }
        @Override public String getName() { return delegate.getName(); }
        @Override public String getQualifiedName() { return delegate.getQualifiedName(); }
        @Override public String getLanguageKey() { return delegate.getLanguageKey(); }
        @Override public String getComment() { return delegate.getComment(); }
        @Override public List<IConfigElement> getChildElements() {
            List<IConfigElement> children = delegate.getChildElements();
            return children == null ? null : decorate(children, translator);
        }
        @Override public ConfigGuiType getType() { return delegate.getType(); }
        @Override public boolean isList() { return delegate.isList(); }
        @Override public boolean isListLengthFixed() { return delegate.isListLengthFixed(); }
        @Override public int getMaxListLength() { return delegate.getMaxListLength(); }
        @Override public boolean isDefault() { return delegate.isDefault(); }
        @Override public Object getDefault() { return delegate.getDefault(); }
        @Override public Object[] getDefaults() { return delegate.getDefaults(); }
        @Override public void setToDefault() { delegate.setToDefault(); }
        @Override public boolean requiresWorldRestart() {
            return delegate.requiresWorldRestart();
        }
        @Override public boolean showInGui() { return delegate.showInGui(); }
        @Override public boolean requiresMcRestart() { return delegate.requiresMcRestart(); }
        @Override public Object get() { return delegate.get(); }
        @Override public Object[] getList() { return delegate.getList(); }
        @Override public void set(Object value) { delegate.set(value); }
        @Override public void set(Object[] values) { delegate.set(values); }
        @Override public String[] getValidValues() { return delegate.getValidValues(); }
        @Override public String[] getValidValuesDisplay() {
            String langKey = delegate.getLanguageKey();
            boolean mode = "worldbackup.config.mode".equals(langKey);
            boolean compression = "worldbackup.config.compression_profile".equals(langKey);
            boolean position = "worldbackup.config.backup_progress_position".equals(langKey);
            boolean style = "worldbackup.config.backup_progress_style".equals(langKey);
            boolean chatNotice = "worldbackup.config.chat_notice_mode".equals(langKey);
            if (!mode && !compression && !position && !style && !chatNotice) {
                return delegate.getValidValuesDisplay();
            }
            String[] values = delegate.getValidValues();
            if (values == null) {
                return delegate.getValidValuesDisplay();
            }
            String[] display = new String[values.length];
            for (int index = 0; index < values.length; index++) {
                String key = mode ? modeTranslationKey(values[index])
                    : compression ? compressionTranslationKey(values[index])
                    : position ? positionTranslationKey(values[index])
                    : style ? styleTranslationKey(values[index])
                    : chatNoticeTranslationKey(values[index]);
                display[index] = key.equals(values[index])
                    ? values[index] : translator.apply(key);
            }
            return display;
        }
        @Override public Object getMinValue() { return delegate.getMinValue(); }
        @Override public Object getMaxValue() { return delegate.getMaxValue(); }
        @Override public Pattern getValidationPattern() {
            return delegate.getValidationPattern();
        }
        @Override public boolean hasSlidingControl() { return delegate.hasSlidingControl(); }
    }
}
