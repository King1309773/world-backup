package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackupCatalog;
import com.rlcmj.worldbackup.core.BackupMode;
import com.rlcmj.worldbackup.core.BackupVersion;
import com.rlcmj.worldbackup.core.RetentionPolicy;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.WeekFields;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public final class RetentionPlanner {
    public Plan plan(BackupCatalog source, int maxVisibleVersions) {
        if (maxVisibleVersions < 1) {
            throw new IllegalArgumentException("maxVisibleVersions must be at least 1");
        }
        return plan(source, RetentionPolicy.recentOnly(maxVisibleVersions));
    }

    public Plan plan(BackupCatalog source, RetentionPolicy policy) {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(policy, "policy");
        int maxRecent = policy.getMaxRecent();
        int dailyLimit = policy.getDailyCount();
        int weeklyLimit = policy.getWeeklyCount();
        ZoneId zone = policy.getZoneId();

        List<IndexedVersion> newestFirst = indexed(source.getVersions());
        Collections.sort(newestFirst, Comparator
            .comparingLong((IndexedVersion value) -> value.version.getCreatedAt()).reversed()
            .thenComparing(Comparator.comparingInt(
                (IndexedVersion value) -> value.index).reversed()));

        Set<String> visibleIds = new LinkedHashSet<>();
        Set<LocalDate> seenDays = dailyLimit > 0 ? new HashSet<>() : Collections.emptySet();
        Set<Long> seenIsoWeeks = weeklyLimit > 0 ? new HashSet<>() : Collections.emptySet();
        boolean overwriteSelected = false;
        int ordinaryRecent = 0;
        for (IndexedVersion value : newestFirst) {
            BackupVersion version = value.version;
            if (!version.isVisible()) {
                continue;
            }
            if (version.isPinned()) {
                visibleIds.add(version.getId());
                continue;
            }
            if (version.getMode() == BackupMode.OVERWRITE) {
                if (overwriteSelected) {
                    continue;
                }
                overwriteSelected = true;
            }
            boolean keepRecent = false;
            if (ordinaryRecent < maxRecent) {
                ordinaryRecent++;
                keepRecent = true;
            }
            boolean keepDaily = false;
            boolean keepWeekly = false;
            if (dailyLimit > 0 || weeklyLimit > 0) {
                LocalDate date = Instant.ofEpochMilli(version.getCreatedAt())
                    .atZone(zone).toLocalDate();
                if (dailyLimit > 0 && seenDays.size() < dailyLimit && seenDays.add(date)) {
                    keepDaily = true;
                }
                if (weeklyLimit > 0 && seenIsoWeeks.size() < weeklyLimit) {
                    long isoWeekYear = date.get(WeekFields.ISO.weekBasedYear());
                    int isoWeek = date.get(WeekFields.ISO.weekOfWeekBasedYear());
                    long weekKey = (isoWeekYear << 8) | (isoWeek & 0xFFL);
                    if (seenIsoWeeks.add(weekKey)) {
                        keepWeekly = true;
                    }
                }
            }
            if (keepRecent || keepDaily || keepWeekly) {
                visibleIds.add(version.getId());
            }
        }

        return planKeepingVisibleIds(source, visibleIds);
    }

    public Plan planKeepingVisibleIds(BackupCatalog source, Set<String> visibleIds) {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(visibleIds, "visibleIds");
        Set<String> selected = new LinkedHashSet<>(visibleIds);
        Map<String, BackupVersion> byId = new HashMap<>();
        for (BackupVersion version : source.getVersions()) {
            byId.put(version.getId(), version);
            if (version.isPinned()) selected.add(version.getId());
        }
        for (String id : selected) {
            BackupVersion version = byId.get(id);
            if (version == null || !version.isVisible()) {
                throw new IllegalArgumentException("unknown visible version: " + id);
            }
        }
        Set<String> reachable = new HashSet<>(selected);
        for (String visibleId : selected) {
            markParents(visibleId, byId, reachable);
        }

        BackupCatalog retained = BackupCatalog.empty(source.getWorldId(), source.getDisplayName(),
            source.getFormatVersion());
        Set<String> retainedArchives = new HashSet<>();
        for (BackupVersion version : source.getVersions()) {
            if (reachable.contains(version.getId())) {
                retained.add(version.withVisibility(selected.contains(version.getId())));
                retainedArchives.add(version.getArchiveName());
            }
        }
        List<String> archivesToDelete = new ArrayList<>();
        for (BackupVersion version : source.getVersions()) {
            if (!reachable.contains(version.getId())
                    && !retainedArchives.contains(version.getArchiveName())) {
                archivesToDelete.add(version.getArchiveName());
            }
        }
        return new Plan(retained, archivesToDelete);
    }

    private static List<IndexedVersion> indexed(List<BackupVersion> versions) {
        List<IndexedVersion> indexed = new ArrayList<>(versions.size());
        for (int index = 0; index < versions.size(); index++) {
            indexed.add(new IndexedVersion(index, versions.get(index)));
        }
        return indexed;
    }

    private static void markParents(String id, Map<String, BackupVersion> byId,
                                    Set<String> reachable) {
        Set<String> visited = new HashSet<>();
        String currentId = id;
        while (currentId != null && visited.add(currentId)) {
            BackupVersion current = byId.get(currentId);
            if (current == null) {
                return;
            }
            reachable.add(currentId);
            if (current.isCas() || current.getMode() != BackupMode.INCREMENTAL) {
                return;
            }
            currentId = current.getParentId();
        }
    }

    public static final class Plan {
        private final BackupCatalog catalog;
        private final List<String> archiveNamesToDelete;

        private Plan(BackupCatalog catalog, List<String> archiveNamesToDelete) {
            this.catalog = catalog;
            this.archiveNamesToDelete = Collections.unmodifiableList(
                new ArrayList<>(archiveNamesToDelete));
        }

        public BackupCatalog getCatalog() {
            return catalog;
        }

        public List<String> getArchiveNamesToDelete() {
            return archiveNamesToDelete;
        }
    }

    private static final class IndexedVersion {
        private final int index;
        private final BackupVersion version;

        private IndexedVersion(int index, BackupVersion version) {
            this.index = index;
            this.version = version;
        }
    }
}
