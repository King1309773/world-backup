package com.rlcmj.worldbackup.core;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.*;

public class VersionDiffSummaryTest {

    @Test
    public void computesAddedModifiedDeletedAndAffectedDimensionsIgnoringSessionLock() {
        SnapshotManifest prev = new SnapshotManifest();
        prev.put("level.dat", fp(100, "a1"));
        prev.put("region/r.0.0.mca", fp(4096, "r1"));
        prev.put("DIM-1/region/r.0.0.mca", fp(4096, "n1"));
        prev.put("old-mod.dat", fp(50, "old1"));
        prev.put("session.lock", fp(8, "lock1"));

        SnapshotManifest curr = new SnapshotManifest();
        curr.put("level.dat", fp(100, "a1")); // unchanged
        curr.put("region/r.0.0.mca", fp(4096, "r2")); // modified (overworld)
        curr.put("DIM-1/region/r.0.0.mca", fp(4096, "n1")); // unchanged
        curr.put("DIM1/region/r.0.0.mca", fp(4096, "e1")); // added (end)
        curr.put("DIM7/region/r.1.0.mca", fp(4096, "t1")); // added (DIM7)
        curr.put("DIM_cache/temp.bin", fp(128, "c1")); // NOT a valid DIM<num> dimension
        curr.put("session.lock", fp(8, "lock2")); // ignored

        VersionDiffSummary summary = VersionDiffSummary.between(prev, curr);
        assertFalse(summary.isInitialBaseline());
        assertEquals(3, summary.getAddedCount());
        assertEquals(1, summary.getModifiedCount());
        assertEquals(1, summary.getDeletedCount());
        assertEquals(Arrays.asList("overworld", "end", "DIM7"), summary.getAffectedDimensions());
    }

    @Test
    public void treatsNullPreviousAsInitialBaselineAndHandlesUnchangedManifests() {
        SnapshotManifest curr = new SnapshotManifest();
        curr.put("level.dat", fp(100, "a1"));
        curr.put("region/r.0.0.mca", fp(4096, "r1"));
        curr.put("session.lock", fp(8, "lock"));

        VersionDiffSummary initial = VersionDiffSummary.between(null, curr);
        assertTrue(initial.isInitialBaseline());
        assertEquals(2, initial.getAddedCount());
        assertEquals(0, initial.getModifiedCount());
        assertEquals(0, initial.getDeletedCount());
        assertEquals(Collections.singletonList("overworld"), initial.getAffectedDimensions());

        VersionDiffSummary identical = VersionDiffSummary.between(curr, curr);
        assertFalse(identical.isInitialBaseline());
        assertEquals(0, identical.getAddedCount());
        assertEquals(0, identical.getModifiedCount());
        assertEquals(0, identical.getDeletedCount());
        assertTrue(identical.getAffectedDimensions().isEmpty());
    }

    private static FileFingerprint fp(long size, String shaPrefix) {
        StringBuilder sha = new StringBuilder(shaPrefix);
        while (sha.length() < 64) sha.append('0');
        return new FileFingerprint(size, 1000L, sha.toString());
    }
}
