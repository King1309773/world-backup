package com.rlcmj.worldbackup.client;

import com.rlcmj.worldbackup.config.WorldBackupConfig;
import com.rlcmj.worldbackup.core.AfkActivityTracker;
import com.rlcmj.worldbackup.core.BackupTrigger;
import com.rlcmj.worldbackup.core.DimensionChangeBackupPolicy;
import com.rlcmj.worldbackup.progress.ProgressSnapshot;
import com.rlcmj.worldbackup.runtime.BackupCoordinator;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiIngameMenu;
import net.minecraft.client.gui.GuiListWorldSelectionEntry;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.GuiWorldSelection;
import net.minecraft.client.resources.I18n;
import net.minecraft.client.settings.KeyBinding;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.integrated.IntegratedServer;
import net.minecraftforge.fml.client.registry.ClientRegistry;
import net.minecraftforge.client.event.GuiScreenEvent;
import net.minecraftforge.client.event.GuiOpenEvent;
import net.minecraftforge.client.event.RenderGameOverlayEvent;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import org.lwjgl.input.Keyboard;

import java.util.concurrent.TimeUnit;
import java.util.Map;
import java.util.WeakHashMap;

public final class ClientEventHandler {
    private static final int MANAGE_BACKUPS = 0x5742;
    private static final int PAUSE_BACKUP_NOW = 0x5743;
    private static final int PAUSE_MILESTONE = 0x5744;
    private static final int PAUSE_ACTION_WIDTH = 68;
    private static final int PAUSE_ACTION_GAP = 4;
    private static final long WORLD_LOAD_DELAY_NANOS = TimeUnit.SECONDS.toNanos(10L);
    private final BackupCoordinator coordinator;
    private final KeyBinding manualBackup = new KeyBinding("key.worldbackup.manual",
        Keyboard.KEY_NONE, "key.categories.worldbackup");
    private final KeyBinding milestoneBackup = new KeyBinding("key.worldbackup.milestone",
        Keyboard.KEY_NONE, "key.categories.worldbackup");
    private final AutomaticBackupTickPolicy automaticBackupPolicy =
        new AutomaticBackupTickPolicy();
    private final AfkActivityTracker afkTracker = new AfkActivityTracker();
    private final DimensionChangeBackupPolicy dimensionChangePolicy =
        new DimensionChangeBackupPolicy();
    private final TickRequester automaticBackupRequester;
    private final Map<GuiWorldSelection, GuiButton> managerButtons = new WeakHashMap<>();
    private final Map<GuiIngameMenu, GuiButton[]> pauseActionButtons = new WeakHashMap<>();

    public ClientEventHandler(BackupCoordinator coordinator) {
        this.coordinator = coordinator;
        this.automaticBackupRequester = new TickRequester() {
            @Override public boolean isBusy() {
                return coordinator.isBusy();
            }

            @Override public boolean request(Object server, BackupTrigger trigger) {
                return coordinator.request((MinecraftServer) server, trigger);
            }

            @Override public boolean tryRequestSilently(Object server,
                                                        BackupTrigger trigger) {
                return coordinator.requestSilently((MinecraftServer) server, trigger);
            }
        };
        ClientRegistry.registerKeyBinding(manualBackup);
        ClientRegistry.registerKeyBinding(milestoneBackup);
    }

    enum MilestoneHotkeyAction {
        IGNORE,
        NOTIFY_DISABLED,
        NOTIFY_BUSY,
        OPEN_PROMPT
    }

    static MilestoneHotkeyAction decideMilestoneHotkey(boolean worldLoaded,
                                                       boolean currentScreenOpen,
                                                       boolean backupsEnabled,
                                                       boolean coordinatorBusy) {
        if (!worldLoaded || currentScreenOpen) {
            return MilestoneHotkeyAction.IGNORE;
        }
        if (!backupsEnabled) {
            return MilestoneHotkeyAction.NOTIFY_DISABLED;
        }
        if (coordinatorBusy) {
            return MilestoneHotkeyAction.NOTIFY_BUSY;
        }
        return MilestoneHotkeyAction.OPEN_PROMPT;
    }

    @SubscribeEvent
    public void onBackupProgressOverlay(RenderGameOverlayEvent.Post event) {
        if (event.getType() != RenderGameOverlayEvent.ElementType.ALL) return;
        Minecraft minecraft = Minecraft.getMinecraft();
        IntegratedServer server = minecraft.getIntegratedServer();
        long now = System.nanoTime();
        ProgressSnapshot snapshot = coordinator.getBackupProgress(server);
        if (!ProgressDisplayModel.showBackup(snapshot, WorldBackupConfig.showBackupProgress,
                minecraft.gameSettings.hideGUI, minecraft.world != null, server != null, now)) return;
        ProgressRenderer.drawHud(minecraft.fontRenderer, snapshot,
            event.getResolution().getScaledWidth(), event.getResolution().getScaledHeight(),
            WorldBackupConfig.backupProgressStyle, WorldBackupConfig.backupProgressPosition,
            WorldBackupConfig.backupProgressOffsetX, WorldBackupConfig.backupProgressOffsetY, now);
    }

    @SubscribeEvent
    public void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        coordinator.retryClientCallbacks();
        Minecraft minecraft = Minecraft.getMinecraft();
        IntegratedServer server = minecraft.getIntegratedServer();
        boolean loaded = server != null && minecraft.world != null;
        if (loaded) coordinator.retryPending(server);
        while (manualBackup.isPressed()) {
            if (loaded) coordinator.request(server, BackupTrigger.MANUAL);
        }
        while (milestoneBackup.isPressed()) {
            MilestoneHotkeyAction action = decideMilestoneHotkey(loaded,
                minecraft.currentScreen != null, WorldBackupConfig.enabled, coordinator.isBusy());
            if (action == MilestoneHotkeyAction.NOTIFY_DISABLED) {
                ClientMessages.send("worldbackup.message.disabled");
            } else if (action == MilestoneHotkeyAction.NOTIFY_BUSY) {
                ClientMessages.send("worldbackup.message.busy");
            } else if (action == MilestoneHotkeyAction.OPEN_PROMPT) {
                minecraft.displayGuiScreen(new GuiMilestonePrompt(server, coordinator));
            }
        }
        long now = System.nanoTime();
        boolean afkPaused = false;
        if (shouldResetSessionTrackers(server)) {
            afkTracker.reset();
            dimensionChangePolicy.reset();
        } else if (loaded && minecraft.player != null) {
            long afkThreshold = TimeUnit.MINUTES.toNanos(
                Math.max(0, WorldBackupConfig.pauseScheduledWhenAfkMinutes));
            boolean interacting = isPlayerActivelyInteracting(
                minecraft.player.isSwingInProgress, minecraft.player.isHandActive());
            afkPaused = afkTracker.update(server, true, minecraft.isGamePaused(),
                minecraft.player.posX, minecraft.player.posY, minecraft.player.posZ,
                minecraft.player.rotationYaw, minecraft.player.rotationPitch,
                interacting, afkThreshold, now);
            boolean dimEnabled = WorldBackupConfig.enabled
                && WorldBackupConfig.dimensionChangeBackupEnabled;
            long dimCooldown = TimeUnit.MINUTES.toNanos(
                Math.max(1, WorldBackupConfig.dimensionChangeCooldownMinutes));
            if (dimensionChangePolicy.pollShouldBackup(server, dimEnabled,
                    minecraft.player.dimension, dimCooldown, now, coordinator.isBusy())) {
                if (!coordinator.requestSilently(server, BackupTrigger.DIMENSION_CHANGE)) {
                    dimensionChangePolicy.rollbackLastTrigger();
                }
            }
        }
        boolean worldLoad = loaded && WorldBackupConfig.enabled
            && WorldBackupConfig.worldLoadEnabled;
        boolean scheduled = loaded && WorldBackupConfig.enabled
            && WorldBackupConfig.scheduledEnabled;
        long interval = TimeUnit.MINUTES.toNanos(
            Math.max(1, WorldBackupConfig.intervalMinutes));
        automaticBackupPolicy.tick(server, worldLoad, scheduled, interval,
            now, minecraft.isGamePaused() || afkPaused, automaticBackupRequester);
    }

    long remainingScheduledNanos(Object server, boolean scheduledEnabled) {
        return automaticBackupPolicy.remainingScheduledNanos(server, scheduledEnabled);
    }

    boolean isAfkPaused(Object server) {
        return afkTracker.isAfk(server);
    }

    @SubscribeEvent
    public void onWorldSelectionInit(GuiScreenEvent.InitGuiEvent.Post event) {
        if (!(event.getGui() instanceof GuiWorldSelection)) return;
        GuiButton button = new GuiButton(MANAGE_BACKUPS, event.getGui().width - 105, 8,
            100, 20, I18n.format("gui.worldbackup.manage"));
        button.enabled = selected((GuiWorldSelection) event.getGui()) != null;
        event.getButtonList().add(button);
        managerButtons.put((GuiWorldSelection) event.getGui(), button);
    }

    @SubscribeEvent
    public void onWorldSelectionDraw(GuiScreenEvent.DrawScreenEvent.Pre event) {
        if (!(event.getGui() instanceof GuiWorldSelection)) return;
        GuiWorldSelection screen = (GuiWorldSelection) event.getGui();
        if (coordinator.isBusy()) {
            GuiButton manager = managerButtons.get(screen);
            if (manager != null) manager.enabled = false;
            return;
        }
        GuiButton button = managerButtons.get(screen);
        if (button != null) button.enabled = selected(screen) != null;
    }

    @SubscribeEvent
    public void onWorldSelectionAction(GuiScreenEvent.ActionPerformedEvent.Post event) {
        if (!(event.getGui() instanceof GuiWorldSelection)
                || event.getButton().id != MANAGE_BACKUPS
                || coordinator.isBusy()) return;
        GuiListWorldSelectionEntry entry = selected((GuiWorldSelection) event.getGui());
        if (entry != null) {
            Minecraft.getMinecraft().displayGuiScreen(new GuiBackupManager(event.getGui(),
                entry.worldSummary.getFileName(), coordinator));
        }
    }

    @SubscribeEvent
    public void onWorldSelectionDrawNotice(GuiScreenEvent.DrawScreenEvent.Post event) {
        if (!(event.getGui() instanceof GuiWorldSelection)
                || !coordinator.isRestoreActive()) return;
        GuiWorldSelection screen = (GuiWorldSelection) event.getGui();
        String message = I18n.format("gui.worldbackup.status.restore_in_progress");
        Minecraft minecraft = Minecraft.getMinecraft();
        minecraft.fontRenderer.drawString(message,
            (screen.width - minecraft.fontRenderer.getStringWidth(message)) / 2,
            12, 0xFFCC66);
    }

    static boolean shouldResetSessionTrackers(Object server) {
        return server == null;
    }

    static boolean isPlayerActivelyInteracting(boolean swingInProgress, boolean handActive) {
        return swingInProgress || handActive;
    }

    static boolean pauseActionsFit(int width, int height) {
        return width >= 360 && height >= 208;
    }

    @SubscribeEvent
    public void onPauseMenuInit(GuiScreenEvent.InitGuiEvent.Post event) {
        if (!(event.getGui() instanceof GuiIngameMenu)
                || !WorldBackupConfig.enabled
                || !WorldBackupConfig.showPauseMenuActions) return;
        Minecraft minecraft = Minecraft.getMinecraft();
        if (minecraft.getIntegratedServer() == null || minecraft.world == null) return;
        GuiIngameMenu screen = (GuiIngameMenu) event.getGui();
        if (!pauseActionsFit(screen.width, screen.height)) return;
        int totalWidth = 2 * PAUSE_ACTION_WIDTH + PAUSE_ACTION_GAP;
        int leftX = screen.width - totalWidth - 8;
        int y = screen.height - 26;
        String nowText = ProgressDisplayModel.fitText(
            I18n.format("gui.worldbackup.pause_action.now"),
            PAUSE_ACTION_WIDTH - 6, minecraft.fontRenderer::getStringWidth);
        String milestoneText = ProgressDisplayModel.fitText(
            I18n.format("gui.worldbackup.pause_action.milestone"),
            PAUSE_ACTION_WIDTH - 6, minecraft.fontRenderer::getStringWidth);
        GuiButton nowBtn = new GuiButton(PAUSE_BACKUP_NOW, leftX, y,
            PAUSE_ACTION_WIDTH, 20, nowText);
        GuiButton milestoneBtn = new GuiButton(PAUSE_MILESTONE,
            leftX + PAUSE_ACTION_WIDTH + PAUSE_ACTION_GAP, y,
            PAUSE_ACTION_WIDTH, 20, milestoneText);
        boolean canTrigger = WorldBackupConfig.enabled && !coordinator.isBusy();
        nowBtn.enabled = canTrigger;
        milestoneBtn.enabled = canTrigger;
        event.getButtonList().add(nowBtn);
        event.getButtonList().add(milestoneBtn);
        pauseActionButtons.put(screen, new GuiButton[] { nowBtn, milestoneBtn });
    }

    @SubscribeEvent
    public void onPauseMenuAction(GuiScreenEvent.ActionPerformedEvent.Post event) {
        if (!(event.getGui() instanceof GuiIngameMenu)) return;
        int id = event.getButton().id;
        if (id != PAUSE_BACKUP_NOW && id != PAUSE_MILESTONE) return;
        Minecraft minecraft = Minecraft.getMinecraft();
        IntegratedServer server = minecraft.getIntegratedServer();
        if (server == null || minecraft.world == null) return;
        if (!WorldBackupConfig.enabled) {
            ClientMessages.send("worldbackup.message.disabled");
            return;
        }
        if (coordinator.isBusy()) {
            ClientMessages.send("worldbackup.message.busy");
            return;
        }
        if (id == PAUSE_BACKUP_NOW) {
            minecraft.displayGuiScreen(null);
            coordinator.request(server, BackupTrigger.MANUAL);
        } else {
            minecraft.displayGuiScreen(new GuiMilestonePrompt(server, coordinator));
        }
    }

    @SubscribeEvent
    public void onPauseMenuDraw(GuiScreenEvent.DrawScreenEvent.Post event) {
        if (!(event.getGui() instanceof GuiIngameMenu)) return;
        GuiIngameMenu menu = (GuiIngameMenu) event.getGui();
        GuiButton[] quickButtons = pauseActionButtons.get(menu);
        boolean actionsShown = false;
        if (quickButtons != null) {
            boolean show = WorldBackupConfig.enabled && WorldBackupConfig.showPauseMenuActions
                && pauseActionsFit(menu.width, menu.height);
            boolean enabled = show && !coordinator.isBusy();
            for (GuiButton btn : quickButtons) {
                btn.visible = show;
                btn.enabled = enabled;
            }
            actionsShown = show;
        }
        if (!WorldBackupConfig.enabled || !WorldBackupConfig.showPauseMenuStatus) return;
        Minecraft minecraft = Minecraft.getMinecraft();
        IntegratedServer server = minecraft.getIntegratedServer();
        if (server == null || minecraft.world == null || minecraft.fontRenderer == null) return;
        boolean scheduled = WorldBackupConfig.scheduledEnabled;
        long remaining = automaticBackupPolicy.remainingScheduledNanos(server, scheduled);
        boolean afkPaused = afkTracker.isAfk(server);
        ProgressSnapshot lastSnapshot = coordinator.getBackupProgress(server);
        String line = PauseMenuStatusFormatter.format(scheduled, remaining, afkPaused, lastSnapshot,
            System.nanoTime(), (key, arguments) -> I18n.format(key, arguments));
        int rightReserve = actionsShown ? (2 * PAUSE_ACTION_WIDTH + PAUSE_ACTION_GAP + 20) : 16;
        String fitted = ProgressDisplayModel.fitText(line, Math.max(0, menu.width - rightReserve),
            minecraft.fontRenderer::getStringWidth);
        if (!fitted.isEmpty()) {
            int y = Math.max(2, menu.height - minecraft.fontRenderer.FONT_HEIGHT - 6);
            minecraft.fontRenderer.drawStringWithShadow(fitted, 8.0f, (float) y, 0xFFB8C2CC);
        }
    }

    @SubscribeEvent
    public void onWorldSelectionActionPre(GuiScreenEvent.ActionPerformedEvent.Pre event) {
        if (RestoreUiGuard.blocks(coordinator.isRestoreActive(),
                event.getGui() instanceof GuiWorldSelection)) {
            event.setCanceled(true);
        }
    }

    @SubscribeEvent
    public void onWorldSelectionMouse(GuiScreenEvent.MouseInputEvent.Pre event) {
        if (RestoreUiGuard.blocks(coordinator.isRestoreActive(),
                event.getGui() instanceof GuiWorldSelection)) {
            event.setCanceled(true);
        }
    }

    @SubscribeEvent
    public void onWorldSelectionKeyboard(GuiScreenEvent.KeyboardInputEvent.Pre event) {
        if (RestoreUiGuard.blocks(coordinator.isRestoreActive(),
                event.getGui() instanceof GuiWorldSelection)) {
            event.setCanceled(true);
        }
    }

    @SubscribeEvent
    public void onGuiOpen(GuiOpenEvent event) {
        if (RestoreUiGuard.blocks(coordinator.isRestoreActive(),
                event.getGui() instanceof GuiWorldSelection)) {
            event.setCanceled(true);
        }
    }

    private static GuiListWorldSelectionEntry selected(GuiWorldSelection screen) {
        return screen.selectionList == null ? null : screen.selectionList.getSelectedWorld();
    }

    static final class BackupTimer {
        private Object serverIdentity;
        private long lastTickNanos;
        private long remainingNanos;
        private long armedIntervalNanos;
        private boolean armed;

        boolean due(Object server, boolean enabled, long intervalNanos, long now) {
            return due(server, enabled, intervalNanos, now, false);
        }

        boolean due(Object server, boolean enabled, long intervalNanos, long now, boolean paused) {
            if (server == null || !enabled) {
                serverIdentity = null;
                armed = false;
                return false;
            }
            if (server != serverIdentity || !armed || intervalNanos != armedIntervalNanos) {
                serverIdentity = server;
                armedIntervalNanos = intervalNanos;
                remainingNanos = intervalNanos;
                lastTickNanos = now;
                armed = true;
                return false;
            }
            long delta = now - lastTickNanos;
            lastTickNanos = now;
            if (paused) return false;
            if (delta > 0L) remainingNanos -= delta;
            if (remainingNanos > 0L) return false;
            remainingNanos = intervalNanos;
            return true;
        }

        long remainingNanos(Object server, boolean enabled) {
            if (!enabled || server == null || !armed || server != serverIdentity) {
                return -1L;
            }
            return Math.max(0L, remainingNanos);
        }
    }

    static final class WorldLoadTimer {
        private Object serverIdentity;
        private long deadlineNanos;
        private boolean armed;
        private boolean accepted;

        boolean due(Object server, boolean enabled, long now) {
            if (server == null || !enabled) {
                serverIdentity = null;
                armed = false;
                accepted = false;
                return false;
            }
            if (server != serverIdentity || !armed) {
                serverIdentity = server;
                deadlineNanos = now + WORLD_LOAD_DELAY_NANOS;
                armed = true;
                accepted = false;
                return false;
            }
            return !accepted && now - deadlineNanos >= 0L;
        }

        void accepted(Object server) {
            if (armed && server == serverIdentity) accepted = true;
        }
    }

    public interface BusyRequester {
        boolean isBusy();
        boolean tryRequestSilently(Object server, BackupTrigger trigger);
    }

    public interface TickRequester extends BusyRequester {
        boolean request(Object server, BackupTrigger trigger);
    }

    public static final class WorldLoadTickPolicy {
        private final WorldLoadTimer timer = new WorldLoadTimer();

        public boolean tick(Object server, boolean enabled, long now,
                            BusyRequester requester) {
            if (!timer.due(enabled ? server : null, enabled, now)
                    || requester.isBusy()) return false;
            if (!requester.tryRequestSilently(server, BackupTrigger.WORLD_LOAD)) {
                return false;
            }
            timer.accepted(server);
            return true;
        }
    }

    static final class AutomaticBackupTickPolicy {
        private final BackupTimer scheduledTimer = new BackupTimer();
        private final WorldLoadTickPolicy worldLoadPolicy = new WorldLoadTickPolicy();

        void tick(Object server, boolean worldLoadEnabled, boolean scheduledEnabled,
                  long intervalNanos, long now, TickRequester requester) {
            tick(server, worldLoadEnabled, scheduledEnabled, intervalNanos, now, false, requester);
        }

        void tick(Object server, boolean worldLoadEnabled, boolean scheduledEnabled,
                  long intervalNanos, long now, boolean paused, TickRequester requester) {
            if (scheduledTimer.due(scheduledEnabled ? server : null, scheduledEnabled,
                    intervalNanos, now, paused)) {
                requester.request(server, BackupTrigger.SCHEDULED);
            }
            if (!paused) {
                worldLoadPolicy.tick(server, worldLoadEnabled, now, requester);
            }
        }

        long remainingScheduledNanos(Object server, boolean scheduledEnabled) {
            return scheduledTimer.remainingNanos(server, scheduledEnabled);
        }
    }

    static final class RestoreUiGuard {
        static boolean blocks(boolean restoreActive, boolean worldSelection) {
            return restoreActive && worldSelection;
        }
    }
}
