package com.rlcmj.worldbackup.core;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.*;

public class PathExclusionMatcherTest {

    @Test
    public void matchesGlobsDirectoryPrefixesAndSingleCharWildcards() throws Exception {
        PathExclusionMatcher matcher = PathExclusionMatcher.compile(Arrays.asList(
            "dynmap/",
            "DIM-1/**",
            "data/*.tmp",
            "logs/run-?.log",
            "  ",
            "cache\\sub\\dump.bin"
        ));

        assertFalse(matcher.isEmpty());
        assertTrue(matcher.isExcluded("dynmap/tiles/a.png"));
        assertTrue(matcher.isExcluded("dynmap/config.txt"));
        assertTrue(matcher.isDirectoryExcluded("dynmap"));
        assertTrue(matcher.isDirectoryExcluded("dynmap/tiles"));
        assertFalse(matcher.isDirectoryExcluded(""));
        assertFalse(matcher.isDirectoryExcluded("region"));

        assertTrue(matcher.isExcluded("DIM-1/region/r.0.0.mca"));
        assertTrue(matcher.isDirectoryExcluded("DIM-1"));

        assertTrue(matcher.isExcluded("data/foo.tmp"));
        assertFalse(matcher.isExcluded("data/nested/foo.tmp"));
        assertFalse(matcher.isDirectoryExcluded("data"));

        assertTrue(matcher.isExcluded("logs/run-1.log"));
        assertFalse(matcher.isExcluded("logs/run-12.log"));

        assertTrue(matcher.isExcluded("cache/sub/dump.bin"));
        assertFalse(matcher.isExcluded("region/r.0.0.mca"));
    }

    @Test
    public void neverExcludesLevelDatEvenUnderBroadWildcards() throws Exception {
        PathExclusionMatcher allStars = PathExclusionMatcher.compile(Arrays.asList(
            "*", "**", "*.dat", "level.*", "level.dat"
        ));

        assertFalse("level.dat must be hard-protected against all exclusions",
            allStars.isExcluded("level.dat"));
        assertFalse("Case-variant Level.dat must also stay protected on case-insensitive filesystems",
            allStars.isExcluded("Level.dat"));
        assertTrue("Other files matching broad globs are still excluded",
            allStars.isExcluded("level.dat_old"));
        assertTrue(allStars.isExcluded("region/r.0.0.mca"));
        assertFalse("Root directory must never be excluded",
            allStars.isDirectoryExcluded(""));
    }

    @Test
    public void singleSegmentStarDoesNotExcludeSubdirectorySubtrees() throws Exception {
        PathExclusionMatcher topLevelOnly = PathExclusionMatcher.compile(Collections.singletonList("*"));
        assertTrue(topLevelOnly.isExcluded("junk.txt"));
        assertFalse(topLevelOnly.isExcluded("region/r.0.0.mca"));
        assertFalse(topLevelOnly.isDirectoryExcluded("region"));
    }

    @Test
    public void rejectsUnsafeAndInvalidPatternsWithClearTranslationKey() {
        String[] badPatterns = {
            "../outside",
            "a/../b",
            "/etc/passwd",
            "\\windows\\system32",
            "C:/saves/world",
            "bad\u0000name",
            "bad\nline",
            "foo/./bar",
            "***"
        };
        for (String bad : badPatterns) {
            try {
                PathExclusionMatcher.compile(Collections.singletonList(bad));
                fail("Expected invalid pattern to fail: " + bad);
            } catch (BackupException expected) {
                assertEquals("worldbackup.error.invalid_exclusion_pattern",
                    expected.getTranslationKey());
            }
        }
    }
}
