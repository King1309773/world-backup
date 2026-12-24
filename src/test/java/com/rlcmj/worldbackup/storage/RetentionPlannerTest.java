package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackupCatalog;
import com.rlcmj.worldbackup.core.BackupMode;
import com.rlcmj.worldbackup.core.BackupTrigger;
import com.rlcmj.worldbackup.core.BackupVersion;
import com.rlcmj.worldbackup.core.SnapshotManifest;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class RetentionPlannerTest {
    @Test
    public void pinnedVersionKeepsTransitiveDependenciesOutsideOrdinaryQuota() {
        BackupCatalog catalog = BackupCatalog.empty("World1", "My World", 2);
        catalog.add(full("base", 1L, BackupMode.FULL));
        catalog.add(delta("d1", 2L, "base", "base", true));
        catalog.add(delta("pinned", 3L, "d1", "base", true).withMetadata("Checkpoint", true));
        catalog.add(full("old", 4L, BackupMode.FULL));
        catalog.add(full("new", 5L, BackupMode.FULL));

        RetentionPlanner.Plan plan = new RetentionPlanner().plan(catalog, 1);

        assertEquals(new HashSet<>(Arrays.asList("base", "d1", "pinned", "new")), ids(plan));
        assertFalse(find(plan, "base").isVisible());
        assertFalse(find(plan, "d1").isVisible());
        assertTrue(find(plan, "pinned").isPinned());
        assertEquals("Checkpoint", find(plan, "pinned").getLabel());
        assertEquals(Collections.singletonList("old-full.zip"), plan.getArchiveNamesToDelete());
        assertEquals(2, plan.getCatalog().getFormatVersion());
    }

    @Test
    public void keepsExactlyNewestTenVisibleAndDeletesUnreachableVersions() {
        BackupCatalog catalog = BackupCatalog.empty("World1", "My World");
        for (int index = 0; index < 12; index++) {
            catalog.add(full("v" + index, index, BackupMode.FULL));
        }

        RetentionPlanner.Plan plan = new RetentionPlanner().plan(catalog, 10);

        assertEquals(10, plan.getCatalog().getVersions().size());
        assertEquals(10, plan.getCatalog().getVersions().stream()
            .filter(BackupVersion::isVisible).count());
        assertEquals(new HashSet<>(Arrays.asList("v0-full.zip", "v1-full.zip")),
            new HashSet<>(plan.getArchiveNamesToDelete()));
        assertFalse(ids(plan).contains("v0"));
        assertFalse(ids(plan).contains("v1"));
    }

    @Test
    public void keepsOlderBaseAndIntermediateAsHiddenDependencies() {
        BackupCatalog catalog = BackupCatalog.empty("World1", "My World");
        catalog.add(full("base", 1L, BackupMode.FULL));
        catalog.add(delta("d1", 2L, "base", "base", true));
        catalog.add(delta("d2", 3L, "d1", "base", true));
        catalog.add(full("orphan", 0L, BackupMode.FULL));

        RetentionPlanner.Plan plan = new RetentionPlanner().plan(catalog, 1);

        assertEquals(new HashSet<>(Arrays.asList("base", "d1", "d2")), ids(plan));
        assertFalse(find(plan, "base").isVisible());
        assertFalse(find(plan, "d1").isVisible());
        assertTrue(find(plan, "d2").isVisible());
        assertEquals(Collections.singletonList("orphan-full.zip"),
            plan.getArchiveNamesToDelete());
    }

    @Test
    public void keepsOnlyNewestOverwriteAndStillAppliesGlobalVisibleLimit() {
        BackupCatalog catalog = BackupCatalog.empty("World1", "My World");
        catalog.add(full("ordinary-old", 1L, BackupMode.FULL));
        catalog.add(full("overwrite-old", 2L, BackupMode.OVERWRITE));
        catalog.add(full("ordinary-new", 3L, BackupMode.FULL));
        catalog.add(full("overwrite-new", 4L, BackupMode.OVERWRITE));

        RetentionPlanner.Plan plan = new RetentionPlanner().plan(catalog, 2);

        assertEquals(new HashSet<>(Arrays.asList("ordinary-new", "overwrite-new")), ids(plan));
        assertEquals(2, plan.getCatalog().getVersions().stream()
            .filter(BackupVersion::isVisible).count());
        assertEquals(new HashSet<>(Arrays.asList(
            "ordinary-old-full.zip", "overwrite-old-latest.zip")),
            new HashSet<>(plan.getArchiveNamesToDelete()));
    }

    @Test
    public void malformedFullDoesNotRetainItsUnrelatedParent() {
        BackupCatalog catalog = BackupCatalog.empty("World1", "My World");
        catalog.add(full("unrelated", 1L, BackupMode.FULL));
        catalog.add(independentWithParent("malformed-full", 2L, BackupMode.FULL,
            "unrelated"));

        RetentionPlanner.Plan plan = new RetentionPlanner().plan(catalog, 1);

        assertEquals(Collections.singleton("malformed-full"), ids(plan));
        assertEquals(Collections.singletonList("unrelated-full.zip"),
            plan.getArchiveNamesToDelete());
    }

    @Test
    public void malformedOverwriteDoesNotRetainItsUnrelatedParent() {
        BackupCatalog catalog = BackupCatalog.empty("World1", "My World");
        catalog.add(full("unrelated", 1L, BackupMode.FULL));
        catalog.add(independentWithParent("malformed-overwrite", 2L,
            BackupMode.OVERWRITE, "unrelated"));

        RetentionPlanner.Plan plan = new RetentionPlanner().plan(catalog, 1);

        assertEquals(Collections.singleton("malformed-overwrite"), ids(plan));
        assertEquals(Collections.singletonList("unrelated-full.zip"),
            plan.getArchiveNamesToDelete());
    }

    @Test(expected = IllegalArgumentException.class)
    public void rejectsNonPositiveVisibleLimit() {
        new RetentionPlanner().plan(BackupCatalog.empty("World1", "My World"), 0);
    }

    @Test
    public void removingOneVisibleVersionKeepsEveryOtherVisibleDependencyChain() {
        BackupCatalog catalog = BackupCatalog.empty("World1", "My World");
        catalog.add(full("base", 1L, BackupMode.FULL));
        catalog.add(delta("d1", 2L, "base", "base", false));
        catalog.add(delta("remove", 3L, "d1", "base", true));
        catalog.add(delta("keep", 4L, "d1", "base", true));
        catalog.add(full("other", 5L, BackupMode.FULL));

        RetentionPlanner.Plan plan = new RetentionPlanner().planKeepingVisibleIds(
            catalog, new HashSet<>(Arrays.asList("keep", "other")));

        assertEquals(new HashSet<>(Arrays.asList("base", "d1", "keep", "other")),
            ids(plan));
        assertEquals(Collections.singletonList("remove-delta.zip"),
            plan.getArchiveNamesToDelete());
        assertTrue(find(plan, "keep").isVisible());
        assertFalse(find(plan, "d1").isVisible());
    }

    @Test
    public void gfsRetainsDistinctDailyAndIsoWeeklyBucketsAlongsideRecentAndPinned() {
        java.time.ZoneId utc = java.time.ZoneOffset.UTC;
        BackupCatalog catalog = BackupCatalog.empty("World1", "My World", 2);
        // Week 1 (2026-12-07 Mon): two backups, older & newer -> weekly #3 should pick w1-late
        catalog.add(full("w1-early", epoch(2026, 12, 7, 10, 0), BackupMode.FULL));
        catalog.add(full("w1-late", epoch(2026, 12, 9, 18, 0), BackupMode.FULL));
        // Week 2 (2026-12-15 Tue): one backup -> weekly #2 should pick w2-only
        catalog.add(full("w2-only", epoch(2026, 12, 15, 12, 0), BackupMode.FULL));
        // Week 3 earlier days:
        // 2026-12-21 Mon (too old for daily=3 covering Dec 24, 23, 22, and same week as Dec 24!) -> evicted!
        catalog.add(full("dec21-evict", epoch(2026, 12, 21, 20, 0), BackupMode.FULL));
        // 2026-12-22 Tue: two backups -> daily #3 picks dec22-late
        catalog.add(full("dec22-early", epoch(2026, 12, 22, 9, 0), BackupMode.FULL));
        catalog.add(full("dec22-late", epoch(2026, 12, 22, 21, 0), BackupMode.FULL));
        // 2026-12-23 Wed: one backup + one pinned backup -> pinned must not consume daily #2!
        catalog.add(full("dec23-ordinary", epoch(2026, 12, 23, 14, 0), BackupMode.FULL));
        catalog.add(full("dec23-pinned", epoch(2026, 12, 23, 23, 0), BackupMode.FULL)
            .withMetadata("Boss", true));
        // 2026-12-24 Thu (today): 3 high-frequency backups; maxRecent = 2 keeps today-3 and today-2
        catalog.add(full("today-1-evict", epoch(2026, 12, 24, 10, 0), BackupMode.FULL));
        catalog.add(full("today-2", epoch(2026, 12, 24, 11, 0), BackupMode.FULL));
        catalog.add(full("today-3", epoch(2026, 12, 24, 12, 0), BackupMode.FULL));

        com.rlcmj.worldbackup.core.RetentionPolicy policy =
            com.rlcmj.worldbackup.core.RetentionPolicy.of(2, 3, 3, 0L, utc);
        RetentionPlanner.Plan plan = new RetentionPlanner().plan(catalog, policy);

        Set<String> expectedVisible = new HashSet<>(Arrays.asList(
            "today-3", "today-2",         // maxRecent = 2 (also covers day Dec 24 and week 52)
            "dec23-pinned",               // pinned never consumes daily/weekly/recent
            "dec23-ordinary",             // daily #2 (Dec 23)
            "dec22-late",                 // daily #3 (Dec 22)
            "w2-only",                    // weekly #2 (ISO week 51)
            "w1-late"                     // weekly #3 (ISO week 50)
        ));
        assertEquals(expectedVisible, ids(plan));
    }

    private static long epoch(int y, int m, int d, int h, int min) {
        return java.time.ZonedDateTime.of(y, m, d, h, min, 0, 0, java.time.ZoneOffset.UTC)
            .toInstant().toEpochMilli();
    }

    private static BackupVersion full(String id, long time, BackupMode mode) {
        String suffix = mode == BackupMode.OVERWRITE ? "-latest.zip" : "-full.zip";
        return new BackupVersion(id, time, BackupTrigger.MANUAL, mode, id + suffix,
            null, null, true, 1L, 1L, 1L, new SnapshotManifest(),
            Collections.emptyList(), Collections.emptyList());
    }

    private static BackupVersion delta(String id, long time, String parent, String base,
                                       boolean visible) {
        return new BackupVersion(id, time, BackupTrigger.MANUAL, BackupMode.INCREMENTAL,
            id + "-delta.zip", parent, base, visible, 1L, 1L, 1L,
            new SnapshotManifest(), Collections.emptyList(), Collections.emptyList());
    }

    private static BackupVersion independentWithParent(String id, long time,
                                                       BackupMode mode, String parent) {
        String suffix = mode == BackupMode.OVERWRITE ? "-latest.zip" : "-full.zip";
        return new BackupVersion(id, time, BackupTrigger.MANUAL, mode, id + suffix,
            parent, null, true, 1L, 1L, 1L, new SnapshotManifest(),
            Collections.emptyList(), Collections.emptyList());
    }

    private static Set<String> ids(RetentionPlanner.Plan plan) {
        return plan.getCatalog().getVersions().stream().map(BackupVersion::getId)
            .collect(Collectors.toSet());
    }

    private static BackupVersion find(RetentionPlanner.Plan plan, String id) {
        return plan.getCatalog().getVersions().stream()
            .filter(version -> id.equals(version.getId())).findFirst().get();
    }
}
