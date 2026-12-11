package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.SnapshotManifest;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Collections;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/** Detached payload plus a complete inventory of the frozen source. */
public final class SnapshotInput {
    private final Path root;
    private final SnapshotManifest inherited;
    private final Set<String> observedPaths;
    private final Set<String> stagedPaths;
    private final SnapshotPlan origin;

    public SnapshotInput(Path root, SnapshotManifest inherited,
                         Collection<String> observedPaths, Collection<String> stagedPaths) {
        this(root, inherited, observedPaths, stagedPaths, null);
    }

    public SnapshotInput(Path root, SnapshotManifest inherited,
                         Collection<String> observedPaths, Collection<String> stagedPaths,
                         SnapshotPlan origin) {
        this.root = Objects.requireNonNull(root, "root").toAbsolutePath().normalize();
        this.inherited = new SnapshotManifest(inherited);
        this.observedPaths = safePaths(observedPaths);
        this.stagedPaths = safePaths(stagedPaths);
        this.origin = origin;
    }

    private static Set<String> safePaths(Collection<String> paths) {
        Set<String> result = new TreeSet<>();
        for (String path : Objects.requireNonNull(paths, "paths")) {
            if (!result.add(SnapshotManifest.normalizePath(path))) {
                throw new IllegalArgumentException("Duplicate snapshot path: " + path);
            }
        }
        return Collections.unmodifiableSet(result);
    }

    public Path getRoot() { return root; }
    public SnapshotManifest getInherited() { return new SnapshotManifest(inherited); }
    public Set<String> getObservedPaths() { return observedPaths; }
    public Set<String> getStagedPaths() { return stagedPaths; }
    SnapshotPlan getOrigin() { return origin; }
}
