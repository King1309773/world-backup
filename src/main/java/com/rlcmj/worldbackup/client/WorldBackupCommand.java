package com.rlcmj.worldbackup.client;

import com.rlcmj.worldbackup.config.WorldBackupConfig;
import com.rlcmj.worldbackup.core.BackupTrigger;
import com.rlcmj.worldbackup.core.BackupVersion;
import com.rlcmj.worldbackup.progress.ProgressSnapshot;
import com.rlcmj.worldbackup.runtime.BackupCoordinator;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.I18n;
import net.minecraft.command.CommandBase;
import net.minecraft.command.ICommandSender;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.integrated.IntegratedServer;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.text.TextComponentString;
import net.minecraft.util.text.TextComponentTranslation;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Zero-keybind client-side command: {@code /worldbackup now | milestone [label...] | status}
 * (alias {@code /wb}).
 */
@SideOnly(Side.CLIENT)
public final class WorldBackupCommand extends CommandBase {
    private static final List<String> SUBCOMMANDS = Collections.unmodifiableList(
        Arrays.asList("now", "milestone", "status"));

    interface CommandActions {
        boolean isSingleplayerLoaded();
        void triggerManualBackup();
        void triggerMilestoneBackup(String label);
        void showStatus();
        void sendMessage(String translationKey, Object... args);
        String defaultMilestoneLabel();
    }

    private final BackupCoordinator coordinator;
    private final ClientEventHandler eventHandler;

    public WorldBackupCommand(BackupCoordinator coordinator, ClientEventHandler eventHandler) {
        this.coordinator = Objects.requireNonNull(coordinator, "coordinator");
        this.eventHandler = Objects.requireNonNull(eventHandler, "eventHandler");
    }

    @Override
    public String getName() {
        return "worldbackup";
    }

    @Override
    public List<String> getAliases() {
        return Collections.singletonList("wb");
    }

    @Override
    public String getUsage(ICommandSender sender) {
        return "worldbackup.command.usage";
    }

    @Override
    public int getRequiredPermissionLevel() {
        return 0;
    }

    @Override
    public boolean checkPermission(MinecraftServer server, ICommandSender sender) {
        return true;
    }

    @Override
    public void execute(MinecraftServer server, ICommandSender sender, String[] args) {
        executeArgs(args, new LiveCommandActions(sender));
    }

    @Override
    public List<String> getTabCompletions(MinecraftServer server, ICommandSender sender,
                                          String[] args, BlockPos targetPos) {
        return tabCompleteArgs(args);
    }

    static List<String> tabCompleteArgs(String[] args) {
        if (args == null || args.length == 0) {
            return new ArrayList<>(SUBCOMMANDS);
        }
        if (args.length == 1) {
            String prefix = args[0] == null ? "" : args[0].toLowerCase(Locale.ROOT);
            List<String> matches = new ArrayList<>();
            for (String candidate : SUBCOMMANDS) {
                if (candidate.startsWith(prefix)) {
                    matches.add(candidate);
                }
            }
            return matches;
        }
        return Collections.emptyList();
    }

    static void executeArgs(String[] args, CommandActions actions) {
        if (args == null || args.length == 0 || args[0] == null || args[0].trim().isEmpty()) {
            actions.sendMessage("worldbackup.command.usage");
            return;
        }
        String sub = args[0].trim().toLowerCase(Locale.ROOT);
        if (!"now".equals(sub) && !"milestone".equals(sub) && !"status".equals(sub)) {
            actions.sendMessage("worldbackup.command.usage");
            return;
        }
        if (!actions.isSingleplayerLoaded()) {
            actions.sendMessage("worldbackup.command.singleplayer_only");
            return;
        }
        if ("now".equals(sub)) {
            actions.triggerManualBackup();
        } else if ("milestone".equals(sub)) {
            String label;
            if (args.length == 1) {
                label = actions.defaultMilestoneLabel();
            } else {
                StringBuilder joined = new StringBuilder();
                for (int i = 1; i < args.length; i++) {
                    if (i > 1) joined.append(' ');
                    joined.append(args[i] == null ? "" : args[i]);
                }
                label = joined.toString().trim();
            }
            if (!BackupVersion.isValidLabel(label)) {
                actions.sendMessage("worldbackup.error.invalid_label");
                return;
            }
            actions.triggerMilestoneBackup(label);
        } else {
            actions.showStatus();
        }
    }

    private final class LiveCommandActions implements CommandActions {
        private final ICommandSender sender;

        private LiveCommandActions(ICommandSender sender) {
            this.sender = sender;
        }

        private IntegratedServer loadedServer() {
            Minecraft mc = Minecraft.getMinecraft();
            if (mc == null || mc.world == null) return null;
            return mc.getIntegratedServer();
        }

        @Override
        public boolean isSingleplayerLoaded() {
            return loadedServer() != null;
        }

        @Override
        public void triggerManualBackup() {
            IntegratedServer server = loadedServer();
            if (server == null) {
                sendMessage("worldbackup.command.singleplayer_only");
                return;
            }
            coordinator.request(server, BackupTrigger.MANUAL);
        }

        @Override
        public void triggerMilestoneBackup(String label) {
            IntegratedServer server = loadedServer();
            if (server == null) {
                sendMessage("worldbackup.command.singleplayer_only");
                return;
            }
            coordinator.requestMilestone(server, label);
        }

        @Override
        public void showStatus() {
            IntegratedServer server = loadedServer();
            if (server == null) {
                sendMessage("worldbackup.command.singleplayer_only");
                return;
            }
            if (!WorldBackupConfig.enabled) {
                sendMessage("worldbackup.message.disabled");
                return;
            }
            boolean scheduled = WorldBackupConfig.scheduledEnabled;
            long remaining = eventHandler.remainingScheduledNanos(server, scheduled);
            boolean afkPaused = eventHandler.isAfkPaused(server);
            ProgressSnapshot last = coordinator.getBackupProgress(server);
            String summary = PauseMenuStatusFormatter.format(scheduled, remaining, afkPaused,
                last, System.nanoTime(), (key, args) -> I18n.format(key, args));
            sender.sendMessage(new TextComponentString(summary));
        }

        @Override
        public void sendMessage(String translationKey, Object... args) {
            sender.sendMessage(new TextComponentTranslation(translationKey, args));
        }

        @Override
        public String defaultMilestoneLabel() {
            return GuiMilestonePrompt.defaultMilestoneLabel(System.currentTimeMillis(),
                ZoneId.systemDefault(), I18n.format("gui.worldbackup.milestone.default_label", "%s"));
        }
    }
}
