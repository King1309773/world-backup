package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.config.ConfigSnapshot;
import com.rlcmj.worldbackup.core.*;
import java.nio.file.Path;
import java.util.*;

/** Immutable decision made before saving is paused. Never exposes mutable catalog state. */
public final class SnapshotPlan {
    final Path sourceWorld;
    final Path repository;
    final String worldId;
    final String displayName;
    final BackupMode mode;
    final int maxVersions;
    final int incrementsPerBase;
    final CompressionProfile compressionProfile;
    final ConfigSnapshot config;
    final BackupCatalog catalog;
    final BackupVersion parent;
    final List<BackupVersion> chain;
    final Map<String, SnapshotDependency> dependencies;
    final SnapshotDependency catalogIdentity;
    final Object repositoryKey;
    final Object worldKey;
    final boolean sparse;
    final boolean useCas;
    final boolean skipUnchanged;
    final CasRecipeStore.CasRecipe parentCasRecipe;
    final PackStore.PackIndex healthyPackIndex;
    final RetentionPolicy retentionPolicy;
    final BackupMetadataRequest metadataRequest;
    final PathExclusionMatcher pathExclusion;

    SnapshotPlan(Path sourceWorld, Path repository, String worldId, String displayName,
                 BackupMode mode, int maxVersions, int incrementsPerBase,
                 CompressionProfile compressionProfile, ConfigSnapshot config,
                 BackupCatalog catalog, BackupVersion parent, List<BackupVersion> chain,
                 Map<String, SnapshotDependency> dependencies,
                 SnapshotDependency catalogIdentity, Object repositoryKey, Object worldKey,
                 boolean sparse) {
        this(sourceWorld, repository, worldId, displayName, mode, maxVersions, incrementsPerBase,
            compressionProfile, config, catalog, parent, chain, dependencies, catalogIdentity,
            repositoryKey, worldKey, sparse, false, false, null, null,
            config != null ? config.getRetentionPolicy() : RetentionPolicy.recentOnly(maxVersions),
            BackupMetadataRequest.none());
    }

    SnapshotPlan(Path sourceWorld, Path repository, String worldId, String displayName,
                 BackupMode mode, int maxVersions, int incrementsPerBase,
                 CompressionProfile compressionProfile, ConfigSnapshot config,
                 BackupCatalog catalog, BackupVersion parent, List<BackupVersion> chain,
                 Map<String, SnapshotDependency> dependencies,
                 SnapshotDependency catalogIdentity, Object repositoryKey, Object worldKey,
                 boolean sparse, boolean useCas, boolean skipUnchanged,
                 CasRecipeStore.CasRecipe parentCasRecipe, PackStore.PackIndex healthyPackIndex) {
        this(sourceWorld, repository, worldId, displayName, mode, maxVersions, incrementsPerBase,
            compressionProfile, config, catalog, parent, chain, dependencies, catalogIdentity,
            repositoryKey, worldKey, sparse, useCas, skipUnchanged, parentCasRecipe, healthyPackIndex,
            config != null ? config.getRetentionPolicy() : RetentionPolicy.recentOnly(maxVersions),
            BackupMetadataRequest.none());
    }

    SnapshotPlan(Path sourceWorld, Path repository, String worldId, String displayName,
                 BackupMode mode, int maxVersions, int incrementsPerBase,
                 CompressionProfile compressionProfile, ConfigSnapshot config,
                 BackupCatalog catalog, BackupVersion parent, List<BackupVersion> chain,
                 Map<String, SnapshotDependency> dependencies,
                 SnapshotDependency catalogIdentity, Object repositoryKey, Object worldKey,
                 boolean sparse, boolean useCas, boolean skipUnchanged,
                 CasRecipeStore.CasRecipe parentCasRecipe, PackStore.PackIndex healthyPackIndex,
                 RetentionPolicy retentionPolicy, BackupMetadataRequest metadataRequest) {
        this.sourceWorld = sourceWorld;
        this.repository = repository;
        this.worldId = worldId;
        this.displayName = displayName;
        this.mode = mode;
        this.maxVersions = maxVersions;
        this.incrementsPerBase = incrementsPerBase;
        this.compressionProfile = compressionProfile;
        this.config = config;
        this.catalog = BackupCatalog.empty(catalog.getWorldId(), catalog.getDisplayName(),
            catalog.getFormatVersion());
        for (BackupVersion version : catalog.getVersions()) this.catalog.add(version);
        this.parent = parent;
        this.chain = Collections.unmodifiableList(new ArrayList<>(chain));
        this.dependencies = Collections.unmodifiableMap(new LinkedHashMap<>(dependencies));
        this.catalogIdentity = catalogIdentity;
        this.repositoryKey = repositoryKey;
        this.worldKey = worldKey;
        this.sparse = sparse;
        this.useCas = useCas;
        this.skipUnchanged = skipUnchanged;
        this.parentCasRecipe = parentCasRecipe;
        this.healthyPackIndex = healthyPackIndex;
        this.retentionPolicy = retentionPolicy != null
            ? retentionPolicy : RetentionPolicy.recentOnly(maxVersions);
        this.metadataRequest = metadataRequest != null
            ? metadataRequest : BackupMetadataRequest.none();
        this.pathExclusion = config != null ? config.getPathExclusion() : PathExclusionMatcher.NONE;
    }

    public boolean isSparse() { return sparse; }
    public Path getSourceWorld() { return sourceWorld; }
    public Path getRepository() { return repository; }
    public ConfigSnapshot getConfig() { return config; }
    public SnapshotManifest getParentManifest() {
        return parent == null ? new SnapshotManifest() : parent.getManifest();
    }
    public String getParentId() { return parent == null ? null : parent.getId(); }
    public Object getWorldIdentity() { return worldKey; }
    public PathExclusionMatcher getPathExclusion() { return pathExclusion; }
}
