package com.rlcmj.worldbackup.runtime;

import com.rlcmj.worldbackup.config.ConfigSnapshot;
import com.rlcmj.worldbackup.config.WorldBackupConfig;
import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.BackupMetadataRequest;
import com.rlcmj.worldbackup.core.BackupResult;
import com.rlcmj.worldbackup.core.BackupTrigger;
import com.rlcmj.worldbackup.core.PathRelations;
import com.rlcmj.worldbackup.progress.ProgressSink;
import com.rlcmj.worldbackup.storage.BackupRepository;
import com.rlcmj.worldbackup.storage.SnapshotPlan;
import net.minecraft.server.MinecraftServer;

import java.nio.file.Path;
import java.util.Collections;
import java.util.Objects;

/** Production {@link BackupCoordinator.Runtime} bridging Minecraft server, snapshots, and repository. */
final class MinecraftBackupRuntime implements BackupCoordinator.Runtime {
    private final BackupCoordinator.ClientBridge clientBridge;
    private final WorldSnapshotController snapshots;
    private final BackupRepository repository = new BackupRepository();

    MinecraftBackupRuntime(BackupCoordinator.ClientBridge clientBridge) {
        this.clientBridge = Objects.requireNonNull(clientBridge, "clientBridge");
        this.snapshots = new WorldSnapshotController(clientBridge.gameDir());
    }

    @Override public boolean normalBackupsEnabled(Object server) {
        return WorldBackupConfig.enabled;
    }

    @Override public boolean exitBackupEnabled(Object server) {
        return WorldBackupConfig.enabled && WorldBackupConfig.exitEnabled;
    }

    @Override public Object freeze(Object server) throws Exception {
        return snapshots.freeze((MinecraftServer) server);
    }

    @Override public Object captureBackupContext(Object server, BackupTrigger trigger)
            throws Exception {
        return captureBackupContext(server, trigger, BackupMetadataRequest.none(),
            ProgressSink.NONE);
    }

    @Override public Object captureBackupContext(Object server, BackupTrigger trigger,
            BackupMetadataRequest metadata, ProgressSink progress) throws Exception {
        MinecraftServer minecraftServer = (MinecraftServer) server;
        if (!minecraftServer.isCallingFromMinecraftThread()) {
            throw new IllegalStateException("Backup context requires the server thread");
        }
        Path sourceWorld = minecraftServer.worlds[0].getSaveHandler()
            .getWorldDirectory().toPath().toAbsolutePath().normalize();
        Path game = clientBridge.gameDir();
        ConfigSnapshot config = ConfigSnapshot.capture(game, sourceWorld);
        String worldId = sourceWorld.getFileName().toString();
        Path repositoryPath = config.getBackupRoot().resolve(worldId);
        if (PathRelations.overlaps(repositoryPath, game.resolve(".worldbackup-staging"))) {
            throw new BackupException("worldbackup.error.backup_path_reserved",
                repositoryPath.toString());
        }
        return new BackupCoordinator.BackupContext(sourceWorld, repositoryPath, worldId,
            minecraftServer.getWorldName(), config, System.currentTimeMillis(), trigger,
            metadata == null ? BackupMetadataRequest.none() : metadata);
    }

    @Override public Object preflight(Object captured, BackupCancellation cancellation)
            throws Exception {
        return preflight(captured, cancellation, ProgressSink.NONE);
    }

    @Override public Object preflight(Object captured, BackupCancellation cancellation,
                                      ProgressSink progress) throws Exception {
        BackupCoordinator.BackupContext context = (BackupCoordinator.BackupContext) captured;
        long started = System.nanoTime();
        try {
            return context.preflight(repository, cancellation, progress);
        } finally {
            SnapshotTimings.phase("preflight", started);
        }
    }

    @Override public Object freeze(Object server, Object captured) throws Exception {
        return freeze(server, captured, ProgressSink.NONE);
    }

    @Override public Object freeze(Object server, Object captured, ProgressSink progress)
            throws Exception {
        BackupCoordinator.BackupContext context = (BackupCoordinator.BackupContext) captured;
        BackupCancellation cancellation = new BackupCancellation();
        WorldSnapshotController.Prepared prepared =
            snapshots.prepare((MinecraftServer) server, cancellation);
        try {
            return stagePrepared(prepared, cancellation, context, null, progress);
        } catch (Exception | Error failure) {
            try {
                snapshots.releaseWorlds(prepared);
            } catch (Exception | Error releaseFailure) {
                failure.addSuppressed(releaseFailure);
            }
            throw failure;
        }
    }

    @Override public Object prepareSnapshot(Object server, BackupCancellation cancellation)
            throws Exception {
        return snapshots.prepare((MinecraftServer) server, cancellation);
    }

    @Override public Object stageSnapshot(Object prepared, BackupCancellation cancellation,
                                          Object captured, Object plan) throws Exception {
        return stageSnapshot(prepared, cancellation, captured, plan, ProgressSink.NONE);
    }

    @Override public Object stageSnapshot(Object prepared, BackupCancellation cancellation,
            Object captured, Object plan, ProgressSink progress) throws Exception {
        return stagePrepared((WorldSnapshotController.Prepared) prepared, cancellation,
            (BackupCoordinator.BackupContext) captured, (SnapshotPlan) plan, progress);
    }

    private Object stagePrepared(WorldSnapshotController.Prepared prepared,
                                 BackupCancellation cancellation,
                                 BackupCoordinator.BackupContext context,
                                 SnapshotPlan plan, ProgressSink progress) throws Exception {
        if (!prepared.getSourceWorldDirectory().equals(context.sourceWorld)) {
            throw new IllegalStateException("Prepared world differs from captured world");
        }
        if (plan == null) {
            return snapshots.stage(prepared, cancellation,
                Collections.singleton(context.repository), null, progress,
                context.config.getPathExclusion());
        }
        if (plan.getConfig() != context.config
                || !plan.getRepository().equals(context.repository)) {
            throw new IllegalStateException("Snapshot plan differs from captured context");
        }
        return snapshots.stage(prepared, cancellation,
            Collections.singleton(context.repository), plan, progress,
            context.config.getPathExclusion());
    }

    @Override public void releasePrepared(Object prepared) throws Exception {
        snapshots.releaseWorlds((WorldSnapshotController.Prepared) prepared);
    }

    @Override public void unfreeze(Object snapshot) throws Exception {
        snapshots.unfreeze((WorldSnapshotController.Handle) snapshot);
    }

    @Override public void releaseWorlds(Object snapshot) throws Exception {
        snapshots.releaseWorlds((WorldSnapshotController.Handle) snapshot);
    }

    @Override public void cleanupSnapshot(Object snapshot) throws Exception {
        snapshots.cleanup((WorldSnapshotController.Handle) snapshot);
    }

    @Override public BackupCoordinator.BackupJob createJob(Object server, Object snapshot,
                                                           BackupTrigger trigger) throws Exception {
        return createJob(server, snapshot, trigger, captureBackupContext(server, trigger), null);
    }

    @Override public BackupCoordinator.BackupJob createJob(Object server, Object snapshot,
            BackupTrigger trigger, Object captured, Object preflightPlan) throws Exception {
        BackupCoordinator.BackupContext context = (BackupCoordinator.BackupContext) captured;
        WorldSnapshotController.Handle handle = (WorldSnapshotController.Handle) snapshot;
        if (!handle.getSourceWorldDirectory().equals(context.sourceWorld)) {
            throw new IllegalStateException("Staged world differs from captured world");
        }
        SnapshotPlan plan = (SnapshotPlan) preflightPlan;
        return context.createJob(handle.getWorldDirectory(),
            plan == null ? null : handle.getSnapshotInput(), plan, trigger);
    }

    @Override public BackupResult run(BackupCoordinator.BackupJob job,
                                      BackupCancellation cancellation) throws Exception {
        return run(job, cancellation, ProgressSink.NONE);
    }

    @Override public BackupResult run(BackupCoordinator.BackupJob job,
                                      BackupCancellation cancellation,
                                      ProgressSink progress) throws Exception {
        long started = System.nanoTime();
        try {
            return job.run(repository, cancellation, progress);
        } finally {
            SnapshotTimings.phase("archive-transaction", started);
        }
    }

    @Override public void schedule(Object server, Runnable command) {
        ((MinecraftServer) server).addScheduledTask(command);
    }

    @Override public void scheduleClient(Runnable command) {
        clientBridge.scheduleClient(command);
    }

    @Override public void message(String key, Object... arguments) {
        clientBridge.sendMessage(key, arguments);
    }

    @Override public void backupMessage(BackupTrigger trigger, String key, Object... arguments) {
        clientBridge.sendBackupMessage(trigger, key, arguments);
    }
}
