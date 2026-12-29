package com.rlcmj.worldbackup.client;

import com.rlcmj.worldbackup.config.ConfigSnapshot;
import com.rlcmj.worldbackup.config.WorldBackupConfig;
import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupCatalog;
import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.BackupTrigger;
import com.rlcmj.worldbackup.core.BackupVersion;
import com.rlcmj.worldbackup.core.PortablePaths;
import com.rlcmj.worldbackup.progress.ProgressSink;
import com.rlcmj.worldbackup.progress.ProgressSnapshot;
import com.rlcmj.worldbackup.runtime.BackupCoordinator;
import com.rlcmj.worldbackup.storage.BackupManagerService;
import com.rlcmj.worldbackup.storage.CatalogStore;
import com.rlcmj.worldbackup.storage.RepositoryIntegrityAuditor;
import com.rlcmj.worldbackup.storage.RepositoryLocks;
import com.rlcmj.worldbackup.storage.WorldZipExporter;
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
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.locks.Lock;

/**
 * Zero-keybind client-side command:
 * {@code /worldbackup now | milestone [label...] | status | list [1-20] | compact [cancel] | export [cancel|#N|<id>] | verify [cancel]}
 * (alias {@code /wb}).
 */
@SideOnly(Side.CLIENT)
public final class WorldBackupCommand extends CommandBase {
    private static final Logger LOGGER = LogManager.getLogger("World Backup");
    static final int DEFAULT_LIST_LIMIT = 5;
    static final int MAX_LIST_LIMIT = 20;
    private static final DateTimeFormatter LIST_TIME_FORMAT =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT);
    private static final List<String> SUBCOMMANDS = Collections.unmodifiableList(
        Arrays.asList("now", "milestone", "status", "list", "compact", "export", "verify"));
    private static final List<String> LIST_LIMIT_SUGGESTIONS = Collections.unmodifiableList(
        Arrays.asList("5", "10", "20"));
    private static final List<String> EXPORT_ARG_SUGGESTIONS = Collections.unmodifiableList(
        Arrays.asList("cancel", "#1", "#2", "#3"));

    interface CommandActions {
        boolean isSingleplayerLoaded();
        void triggerManualBackup();
        void triggerMilestoneBackup(String label);
        void showStatus();
        void showList(int limit);
        void triggerCompact();
        void cancelCompact();
        void triggerExport(String selectorOrNull);
        void cancelExport();
        void triggerVerifyIntegrity();
        void cancelVerifyIntegrity();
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
        if (args.length == 2 && args[0] != null) {
            String first = args[0].trim().toLowerCase(Locale.ROOT);
            String prefix = args[1] == null ? "" : args[1].toLowerCase(Locale.ROOT);
            if ("verify".equals(first) || "compact".equals(first)) {
                return "cancel".startsWith(prefix)
                    ? Collections.singletonList("cancel") : Collections.emptyList();
            }
            if ("export".equals(first)) {
                List<String> matches = new ArrayList<>();
                for (String candidate : EXPORT_ARG_SUGGESTIONS) {
                    if (candidate.startsWith(prefix)) {
                        matches.add(candidate);
                    }
                }
                return matches;
            }
            if ("list".equals(first)) {
                List<String> matches = new ArrayList<>();
                for (String candidate : LIST_LIMIT_SUGGESTIONS) {
                    if (candidate.startsWith(prefix)) {
                        matches.add(candidate);
                    }
                }
                return matches;
            }
        }
        return Collections.emptyList();
    }

    static void executeArgs(String[] args, CommandActions actions) {
        if (args == null || args.length == 0 || args[0] == null || args[0].trim().isEmpty()) {
            actions.sendMessage("worldbackup.command.usage");
            return;
        }
        String sub = args[0].trim().toLowerCase(Locale.ROOT);
        if (!"now".equals(sub) && !"milestone".equals(sub)
                && !"status".equals(sub) && !"list".equals(sub)
                && !"compact".equals(sub) && !"export".equals(sub)
                && !"verify".equals(sub)) {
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
        } else if ("list".equals(sub)) {
            if (args.length > 2) {
                actions.sendMessage("worldbackup.command.usage");
                return;
            }
            int limit = DEFAULT_LIST_LIMIT;
            if (args.length == 2 && args[1] != null && !args[1].trim().isEmpty()) {
                int parsed = parseStrictPositiveAsciiInt(args[1].trim());
                if (parsed < 1 || parsed > MAX_LIST_LIMIT) {
                    actions.sendMessage("worldbackup.command.usage");
                    return;
                }
                limit = parsed;
            }
            actions.showList(limit);
        } else if ("compact".equals(sub)) {
            if (args.length >= 2 && args[1] != null
                    && "cancel".equalsIgnoreCase(args[1].trim())) {
                actions.cancelCompact();
            } else {
                actions.triggerCompact();
            }
        } else if ("export".equals(sub)) {
            if (args.length > 2) {
                actions.sendMessage("worldbackup.command.usage");
                return;
            }
            if (args.length == 2 && args[1] != null
                    && "cancel".equalsIgnoreCase(args[1].trim())) {
                actions.cancelExport();
            } else {
                String requestedId = (args.length == 2 && args[1] != null && !args[1].trim().isEmpty())
                    ? args[1].trim() : null;
                actions.triggerExport(requestedId);
            }
        } else if ("verify".equals(sub)) {
            if (args.length >= 2 && args[1] != null
                    && "cancel".equalsIgnoreCase(args[1].trim())) {
                actions.cancelVerifyIntegrity();
            } else {
                actions.triggerVerifyIntegrity();
            }
        } else {
            actions.showStatus();
        }
    }

    static final class VersionResolution {
        enum Status { FOUND, EMPTY, NOT_FOUND, AMBIGUOUS }

        final Status status;
        final String versionId;

        private VersionResolution(Status status, String versionId) {
            this.status = status;
            this.versionId = versionId;
        }
    }

    static String shortVersionId(String versionId) {
        if (versionId == null || versionId.isEmpty()) return "";
        int dash = versionId.lastIndexOf('-');
        String tail = dash >= 0 && dash + 1 < versionId.length()
            ? versionId.substring(dash + 1) : versionId;
        return tail.length() > 8 ? tail.substring(0, 8) : tail;
    }

    static VersionResolution resolveExportTarget(List<BackupVersion> allVersions, String selector) {
        List<BackupVersion> visible = new ArrayList<>();
        if (allVersions != null) {
            for (BackupVersion v : allVersions) {
                if (v != null && v.isVisible()) {
                    visible.add(v);
                }
            }
        }
        if (visible.isEmpty()) {
            return new VersionResolution(VersionResolution.Status.EMPTY, null);
        }
        visible.sort(Comparator.comparingLong(BackupVersion::getCreatedAt).reversed()
            .thenComparing(BackupVersion::getId));
        if (selector == null || selector.trim().isEmpty()) {
            return new VersionResolution(VersionResolution.Status.FOUND, visible.get(0).getId());
        }
        String trimmed = selector.trim();
        if (trimmed.startsWith("#")) {
            int idx = parseStrictPositiveAsciiInt(trimmed.substring(1));
            if (idx >= 1 && idx <= visible.size()) {
                return new VersionResolution(VersionResolution.Status.FOUND,
                    visible.get(idx - 1).getId());
            }
            return new VersionResolution(VersionResolution.Status.NOT_FOUND, null);
        }
        // 1) Exact version ID match
        for (BackupVersion v : visible) {
            if (trimmed.equals(v.getId())) {
                return new VersionResolution(VersionResolution.Status.FOUND, v.getId());
            }
        }
        // 2) Unique prefix or short-ID suffix match (case-insensitive)
        String lower = trimmed.toLowerCase(Locale.ROOT);
        BackupVersion matched = null;
        for (BackupVersion v : visible) {
            String idLower = v.getId().toLowerCase(Locale.ROOT);
            String shortLower = shortVersionId(v.getId()).toLowerCase(Locale.ROOT);
            if (idLower.startsWith(lower) || (!shortLower.isEmpty() && shortLower.equals(lower))) {
                if (matched != null) {
                    return new VersionResolution(VersionResolution.Status.AMBIGUOUS, null);
                }
                matched = v;
            }
        }
        return matched != null
            ? new VersionResolution(VersionResolution.Status.FOUND, matched.getId())
            : new VersionResolution(VersionResolution.Status.NOT_FOUND, null);
    }

    static int parseStrictPositiveAsciiInt(String text) {
        if (text == null || text.isEmpty() || text.length() > 9) {
            return -1;
        }
        char first = text.charAt(0);
        if (first < '1' || first > '9') {
            return -1;
        }
        int value = first - '0';
        for (int i = 1; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < '0' || c > '9') {
                return -1;
            }
            value = value * 10 + (c - '0');
        }
        return value;
    }

    static String selectLatestVisibleVersionId(List<BackupVersion> allVersions) {
        VersionResolution res = resolveExportTarget(allVersions, null);
        return res.status == VersionResolution.Status.FOUND ? res.versionId : null;
    }

    static List<String> formatListLines(List<BackupVersion> allVersions, int maxItems,
                                        ZoneId zone, ProgressDisplayModel.Translator translator) {
        List<BackupVersion> visible = new ArrayList<>();
        if (allVersions != null) {
            for (BackupVersion v : allVersions) {
                if (v != null && v.isVisible()) {
                    visible.add(v);
                }
            }
        }
        if (visible.isEmpty()) {
            return Collections.singletonList(translator.translate("worldbackup.command.list.empty"));
        }
        visible.sort(Comparator.comparingLong(BackupVersion::getCreatedAt).reversed()
            .thenComparing(BackupVersion::getId));
        int count = Math.min(Math.max(1, maxItems), visible.size());
        List<String> lines = new ArrayList<>(count + 1);
        lines.add(translator.translate("worldbackup.command.list.header", count, visible.size()));
        DateTimeFormatter fmt = LIST_TIME_FORMAT.withZone(zone == null ? ZoneId.systemDefault() : zone);
        for (int i = 0; i < count; i++) {
            BackupVersion v = visible.get(i);
            String time = fmt.format(Instant.ofEpochMilli(v.getCreatedAt()));
            String shortId = BackupErrorFormatter.sanitizeDisplayText(shortVersionId(v.getId()));
            String pin = v.isPinned() ? translator.translate("gui.worldbackup.pinned_marker") + " " : "";
            String mode = translator.translate("worldbackup.mode." + v.getMode().name().toLowerCase(Locale.ROOT));
            String trigger = translator.translate("worldbackup.trigger." + v.getTrigger().name().toLowerCase(Locale.ROOT));
            String size = BackupManagerHeaderFormatter.formatBytes(v.getArchiveBytes());
            String label = BackupErrorFormatter.sanitizeDisplayText(v.getLabel());
            if (!label.isEmpty()) {
                lines.add(translator.translate("worldbackup.command.list.entry_labeled",
                    i + 1, pin, time, shortId, label, trigger, mode, size));
            } else {
                lines.add(translator.translate("worldbackup.command.list.entry",
                    i + 1, pin, time, shortId, trigger, mode, size));
            }
        }
        return lines;
    }

    static String formatCompactResult(BackupManagerService.CompactResult result,
                                      ProgressDisplayModel.Translator translator) {
        if (result == null) {
            return formatCompactOutcome(false, null, 0L, translator);
        }
        return formatCompactOutcome(result.isAbortedForSafety(), result.getBlockingArchiveName(),
            result.getReclaimedBytes(), translator);
    }

    static String formatCompactOutcome(boolean abortedForSafety, String blockingArchiveName,
                                       long reclaimedBytes,
                                       ProgressDisplayModel.Translator translator) {
        if (abortedForSafety) {
            if (blockingArchiveName != null && !blockingArchiveName.isEmpty()) {
                return translator.translate("gui.worldbackup.status.compact_blocked",
                    BackupErrorFormatter.sanitizeDisplayText(blockingArchiveName));
            }
            return translator.translate("gui.worldbackup.status.compact_blocked_generic");
        }
        if (reclaimedBytes > 0L) {
            return translator.translate("gui.worldbackup.status.compact_reclaimed",
                BackupManagerHeaderFormatter.formatBytes(reclaimedBytes));
        }
        return translator.translate("gui.worldbackup.status.compact_clean");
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
        public void showList(int limit) {
            Minecraft mc = Minecraft.getMinecraft();
            IntegratedServer server = loadedServer();
            if (mc == null || server == null) {
                sendMessage("worldbackup.command.singleplayer_only");
                return;
            }
            final Path repository;
            final String worldId;
            try {
                worldId = PortablePaths.requireSafeBasename(server.getFolderName());
                Path backupRoot = ConfigSnapshot.resolveBackupRoot(mc.gameDir.toPath());
                repository = backupRoot.resolve(worldId);
            } catch (Throwable failure) {
                sender.sendMessage(new TextComponentString(
                    BackupErrorFormatter.format(failure, (k, args) -> I18n.format(k, args))));
                return;
            }
            final IntegratedServer originServer = server;
            final int effectiveLimit = Math.max(1, Math.min(MAX_LIST_LIMIT, limit));
            coordinator.requestMaintenance(
                () -> {
                    Lock readLock = RepositoryLocks.readLock(repository);
                    readLock.lock();
                    try {
                        if (!BackupManagerListLoader.hasCatalog(repository)) {
                            return Collections.<BackupVersion>emptyList();
                        }
                        CatalogStore.StampedCatalog stamped = new BackupManagerService()
                            .loadStamped(repository, worldId, new BackupCancellation());
                        BackupCatalog catalog = stamped.getCatalog();
                        return catalog == null ? Collections.<BackupVersion>emptyList()
                            : catalog.getVersions();
                    } finally {
                        readLock.unlock();
                    }
                },
                new BackupCoordinator.MaintenanceCallback<List<BackupVersion>>() {
                    private void sendRawIfSameWorld(String text) {
                        Minecraft cur = Minecraft.getMinecraft();
                        if (cur == null || cur.world == null || cur.player == null
                                || cur.getIntegratedServer() != originServer) {
                            return;
                        }
                        cur.player.sendMessage(new TextComponentString(text));
                    }

                    @Override
                    public void succeeded(List<BackupVersion> versions) {
                        List<String> lines = formatListLines(versions, effectiveLimit,
                            ZoneId.systemDefault(), (k, args) -> I18n.format(k, args));
                        for (String line : lines) {
                            sendRawIfSameWorld(line);
                        }
                    }

                    @Override
                    public void failed(Throwable failure) {
                        sendRawIfSameWorld(I18n.format("worldbackup.command.list.failed",
                            BackupErrorFormatter.format(failure, (k, args) -> I18n.format(k, args))));
                    }
                });
        }

        @Override
        public void triggerCompact() {
            Minecraft mc = Minecraft.getMinecraft();
            IntegratedServer server = loadedServer();
            if (mc == null || server == null) {
                sendMessage("worldbackup.command.singleplayer_only");
                return;
            }
            final Path repository;
            final String worldId;
            try {
                worldId = PortablePaths.requireSafeBasename(server.getFolderName());
                Path backupRoot = ConfigSnapshot.resolveBackupRoot(mc.gameDir.toPath());
                repository = backupRoot.resolve(worldId);
            } catch (Throwable failure) {
                sender.sendMessage(new TextComponentString(
                    BackupErrorFormatter.format(failure, (k, args) -> I18n.format(k, args))));
                return;
            }
            final IntegratedServer originServer = server;
            boolean accepted = coordinator.requestCancellableMaintenance(
                BackupCoordinator.MaintenanceKind.COMPACT,
                cancellation -> new BackupManagerService().compact(repository, worldId, cancellation),
                new BackupCoordinator.MaintenanceCallback<BackupManagerService.CompactResult>() {
                    private void sendIfSameWorld(String key, Object... args) {
                        Minecraft cur = Minecraft.getMinecraft();
                        if (cur == null || cur.world == null || cur.player == null
                                || cur.getIntegratedServer() != originServer) {
                            return;
                        }
                        cur.player.sendMessage(new TextComponentTranslation(key, args));
                    }

                    private void sendRawIfSameWorld(String text) {
                        Minecraft cur = Minecraft.getMinecraft();
                        if (cur == null || cur.world == null || cur.player == null
                                || cur.getIntegratedServer() != originServer) {
                            return;
                        }
                        cur.player.sendMessage(new TextComponentString(text));
                    }

                    @Override
                    public void succeeded(BackupManagerService.CompactResult result) {
                        sendRawIfSameWorld(formatCompactResult(result,
                            (k, args) -> I18n.format(k, args)));
                    }

                    @Override
                    public void failed(Throwable failure) {
                        if ("worldbackup.error.cancelled".equals(BackupErrorFormatter.key(failure))) {
                            sendIfSameWorld("worldbackup.command.compact.cancelled");
                        } else {
                            sendRawIfSameWorld(I18n.format("worldbackup.command.compact.failed",
                                BackupErrorFormatter.format(failure, (k, args) -> I18n.format(k, args))));
                        }
                    }
                });
            if (accepted) {
                sendMessage("worldbackup.command.compact.started");
            }
        }

        @Override
        public void cancelCompact() {
            if (coordinator.cancelMaintenance(BackupCoordinator.MaintenanceKind.COMPACT)) {
                sendMessage("worldbackup.command.compact.cancelling");
            } else {
                sendMessage("worldbackup.command.compact.not_running");
            }
        }

        @Override
        public void triggerExport(String versionIdOrNull) {
            Minecraft mc = Minecraft.getMinecraft();
            IntegratedServer server = loadedServer();
            if (mc == null || server == null) {
                sendMessage("worldbackup.command.singleplayer_only");
                return;
            }
            final Path gameDir = mc.gameDir.toPath();
            final Path repository;
            final String worldId;
            try {
                worldId = PortablePaths.requireSafeBasename(server.getFolderName());
                Path backupRoot = ConfigSnapshot.resolveBackupRoot(gameDir);
                repository = backupRoot.resolve(worldId);
            } catch (Throwable failure) {
                sender.sendMessage(new TextComponentString(
                    BackupErrorFormatter.format(failure, (k, args) -> I18n.format(k, args))));
                return;
            }
            final IntegratedServer originServer = server;
            final String requestedId = versionIdOrNull;
            boolean accepted = coordinator.requestExport(
                (cancellation, progress) -> {
                    if (!Files.exists(repository, LinkOption.NOFOLLOW_LINKS)
                            || !BackupManagerListLoader.hasCatalog(repository)) {
                        throw new BackupException("worldbackup.command.list.empty");
                    }
                    return new WorldZipExporter().exportWorldZip(
                        gameDir, worldId, repository,
                        catalog -> {
                            VersionResolution resolution = resolveExportTarget(
                                catalog == null ? Collections.<BackupVersion>emptyList()
                                    : catalog.getVersions(),
                                requestedId);
                            if (resolution.status == VersionResolution.Status.EMPTY) {
                                throw new BackupException("worldbackup.command.list.empty");
                            }
                            if (resolution.status == VersionResolution.Status.NOT_FOUND) {
                                throw new BackupException("worldbackup.command.export.unknown_version",
                                    BackupErrorFormatter.sanitizeDisplayText(requestedId));
                            }
                            if (resolution.status == VersionResolution.Status.AMBIGUOUS) {
                                throw new BackupException("worldbackup.command.export.ambiguous_version",
                                    BackupErrorFormatter.sanitizeDisplayText(requestedId));
                            }
                            return resolution.versionId;
                        },
                        cancellation, progress);
                },
                new BackupCoordinator.ExportCallback() {
                    private void sendIfSameWorld(String key, Object... args) {
                        Minecraft cur = Minecraft.getMinecraft();
                        if (cur == null || cur.world == null || cur.player == null
                                || cur.getIntegratedServer() != originServer) {
                            return;
                        }
                        cur.player.sendMessage(new TextComponentTranslation(key, args));
                    }

                    private void sendRawIfSameWorld(String text) {
                        Minecraft cur = Minecraft.getMinecraft();
                        if (cur == null || cur.world == null || cur.player == null
                                || cur.getIntegratedServer() != originServer) {
                            return;
                        }
                        cur.player.sendMessage(new TextComponentString(text));
                    }

                    @Override
                    public void succeeded(WorldZipExporter.ExportResult result) {
                        sendIfSameWorld("gui.worldbackup.export.succeeded",
                            BackupErrorFormatter.sanitizeDisplayText(result.getFileName()),
                            BackupManagerHeaderFormatter.formatBytes(result.getZipBytes()));
                    }

                    @Override
                    public void cancelled() {
                        sendIfSameWorld("worldbackup.command.export.cancelled");
                    }

                    @Override
                    public void failed(Throwable failure) {
                        String key = BackupErrorFormatter.key(failure);
                        if ("worldbackup.command.list.empty".equals(key)) {
                            sendIfSameWorld("worldbackup.command.list.empty");
                        } else if ("worldbackup.command.export.unknown_version".equals(key)
                                || "worldbackup.command.export.ambiguous_version".equals(key)) {
                            sendIfSameWorld(key, BackupErrorFormatter.arguments(failure));
                        } else {
                            sendRawIfSameWorld(I18n.format("worldbackup.command.export.failed",
                                BackupErrorFormatter.format(failure, (k, args) -> I18n.format(k, args))));
                        }
                    }
                });
            if (accepted) {
                sendMessage("worldbackup.command.export.started");
            }
        }

        @Override
        public void cancelExport() {
            if (coordinator.cancelExport()) {
                sendMessage("worldbackup.command.export.cancelling");
            } else {
                sendMessage("worldbackup.command.export.not_running");
            }
        }

        @Override
        public void triggerVerifyIntegrity() {
            Minecraft mc = Minecraft.getMinecraft();
            IntegratedServer server = loadedServer();
            if (mc == null || server == null) {
                sendMessage("worldbackup.command.singleplayer_only");
                return;
            }
            final Path repository;
            final String worldId;
            try {
                worldId = PortablePaths.requireSafeBasename(server.getFolderName());
                Path backupRoot = ConfigSnapshot.resolveBackupRoot(mc.gameDir.toPath());
                repository = backupRoot.resolve(worldId);
            } catch (Throwable failure) {
                sender.sendMessage(new TextComponentString(
                    BackupErrorFormatter.format(failure, (k, args) -> I18n.format(k, args))));
                return;
            }
            final IntegratedServer originServer = server;
            boolean accepted = coordinator.requestCancellableMaintenance(
                BackupCoordinator.MaintenanceKind.VERIFY,
                cancellation -> new BackupManagerService().auditIntegrity(
                    repository, worldId, cancellation, ProgressSink.NONE),
                new BackupCoordinator.MaintenanceCallback<RepositoryIntegrityAuditor.AuditReport>() {
                    private void sendIfSameWorld(String key, Object... args) {
                        Minecraft cur = Minecraft.getMinecraft();
                        if (cur == null || cur.world == null || cur.player == null
                                || cur.getIntegratedServer() != originServer) {
                            return;
                        }
                        cur.player.sendMessage(new TextComponentTranslation(key, args));
                    }

                    private void sendRawIfSameWorld(String text) {
                        Minecraft cur = Minecraft.getMinecraft();
                        if (cur == null || cur.world == null || cur.player == null
                                || cur.getIntegratedServer() != originServer) {
                            return;
                        }
                        cur.player.sendMessage(new TextComponentString(text));
                    }

                    @Override
                    public void succeeded(RepositoryIntegrityAuditor.AuditReport report) {
                        if (report.getTotalVisibleVersions() == 0 && report.getTotalPacksScanned() == 0
                                && report.isHealthy()) {
                            sendIfSameWorld("worldbackup.command.verify.empty");
                        } else if (report.isHealthy()) {
                            sendIfSameWorld("worldbackup.command.verify.healthy",
                                report.getHealthyVersions(),
                                report.getVerifiedBlobs(),
                                report.getVerifiedArchives(),
                                BackupManagerHeaderFormatter.formatBytes(report.getTotalBytesHashed()));
                        } else {
                            LOGGER.warn("Deep integrity audit detected damage for world {}: corruptVersions={}, corruptPacks={}",
                                BackupErrorFormatter.sanitizeDisplayText(worldId),
                                report.getCorruptVersionIds(), report.getCorruptPacks());
                            if (!report.getCorruptPacks().isEmpty()) {
                                sendIfSameWorld("worldbackup.command.verify.corrupt_pack",
                                    report.getCorruptVersions(),
                                    report.getTotalVisibleVersions(),
                                    report.getCorruptPacks().size(),
                                    BackupErrorFormatter.sanitizeDisplayText(report.getCorruptPacks().get(0)));
                            } else {
                                sendIfSameWorld("worldbackup.command.verify.corrupt",
                                    report.getCorruptVersions(),
                                    report.getTotalVisibleVersions(),
                                    report.getCorruptPacks().size());
                            }
                        }
                    }

                    @Override
                    public void failed(Throwable failure) {
                        if ("worldbackup.error.cancelled".equals(BackupErrorFormatter.key(failure))) {
                            sendIfSameWorld("worldbackup.command.verify.cancelled");
                        } else {
                            sendRawIfSameWorld(I18n.format("worldbackup.command.verify.failed",
                                BackupErrorFormatter.format(failure, (k, args) -> I18n.format(k, args))));
                        }
                    }
                });
            if (accepted) {
                sendMessage("worldbackup.command.verify.started");
            }
        }

        @Override
        public void cancelVerifyIntegrity() {
            if (coordinator.cancelMaintenance(BackupCoordinator.MaintenanceKind.VERIFY)) {
                sendMessage("worldbackup.command.verify.cancelling");
            } else {
                sendMessage("worldbackup.command.verify.not_running");
            }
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
