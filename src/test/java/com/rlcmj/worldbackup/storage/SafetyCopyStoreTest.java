package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackupException;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertThrows;

public class SafetyCopyStoreTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Test public void listingReportsOnlyExistingEnumerationAndHonorsCancellation() throws Exception {
        Path game = temp.newFolder().toPath();
        Path root = Files.createDirectory(game.resolve("restore-safety"));
        Files.createDirectory(root.resolve("World1-20261009-010203-004"));
        Files.createDirectory(root.resolve("Other-20261009-010203-004"));
        java.util.concurrent.atomic.AtomicLong work = new java.util.concurrent.atomic.AtomicLong();
        java.util.concurrent.atomic.AtomicBoolean completed = new java.util.concurrent.atomic.AtomicBoolean();
        com.rlcmj.worldbackup.progress.ProgressSink sink = (stage, unit, total) -> {
            assertEquals(com.rlcmj.worldbackup.progress.ProgressStage.READ_SAFETY_COPIES, stage);
            assertEquals(com.rlcmj.worldbackup.progress.ProgressUnit.BACKUPS, unit);
            assertEquals(-1, total);
            return new com.rlcmj.worldbackup.progress.ProgressStep() {
                public void advance(long amount) { work.addAndGet(amount); }
                public void set(long amount) { work.set(amount); }
                public void complete() { completed.set(true); }
            };
        };
        com.rlcmj.worldbackup.core.BackupCancellation cancel = new com.rlcmj.worldbackup.core.BackupCancellation();
        assertEquals(1, new SafetyCopyStore().list(game, "World1", cancel, sink).size());
        assertEquals(1, work.get());
        assertTrue(completed.get());
        cancel.cancel();
        BackupException error = assertThrows(BackupException.class,
            () -> new SafetyCopyStore().list(game, "World1", cancel, sink));
        assertEquals("worldbackup.error.cancelled", error.getTranslationKey());
    }

    @Test
    public void listsAndDeletesOnlyDirectCopiesForSelectedWorld() throws Exception {
        Path game = temp.newFolder("game").toPath();
        Path root = Files.createDirectories(game.resolve("restore-safety"));
        Path first = Files.createDirectory(root.resolve("World1-20261009-010203-004"));
        Files.write(first.resolve("level.dat"), new byte[] { 1 });
        Files.createDirectory(root.resolve("Other-20261009-010203-004"));

        SafetyCopyStore store = new SafetyCopyStore();
        List<Path> copies = store.list(game, "World1");
        assertEquals(1, copies.size());
        assertEquals(first, copies.get(0));

        store.delete(game, "World1", first.getFileName().toString());
        assertFalse(Files.exists(first));
    }

    @Test
    public void rejectsTraversalAndSymbolicLinkCopies() throws Exception {
        Path game = temp.newFolder("game-links").toPath();
        Path root = Files.createDirectories(game.resolve("restore-safety"));
        SafetyCopyStore store = new SafetyCopyStore();

        assertThrows(BackupException.class,
            () -> store.delete(game, "World1", "../outside"));

        Path outside = Files.createDirectory(game.resolve("outside"));
        Path link = root.resolve("World1-link");
        try {
            Files.createSymbolicLink(link, outside);
        } catch (UnsupportedOperationException | java.io.IOException failure) {
            org.junit.Assume.assumeNoException(failure);
        }
        assertThrows(BackupException.class,
            () -> store.delete(game, "World1", link.getFileName().toString()));
    }

    @Test
    public void rejectsPrefixLookalikesButDeletesExactRestorerNames() throws Exception {
        Path game = temp.newFolder("game-names").toPath();
        Path root = Files.createDirectories(game.resolve("restore-safety"));
        Path fake = Files.createDirectory(root.resolve("World1-arbitrary"));
        Files.write(fake.resolve("keep.dat"), new byte[] { 1 });
        Path impossibleDate = Files.createDirectory(
            root.resolve("World1-20261340-256161-999"));
        Files.write(impossibleDate.resolve("keep.dat"), new byte[] { 3 });
        Path exact = Files.createDirectory(root.resolve("World1-20261009-010203-004-999"));
        Files.write(exact.resolve("level.dat"), new byte[] { 2 });
        SafetyCopyStore store = new SafetyCopyStore();

        assertThrows(BackupException.class,
            () -> store.delete(game, "World1", fake.getFileName().toString()));
        assertTrue(Files.exists(fake.resolve("keep.dat")));
        assertThrows(BackupException.class, () -> store.delete(game, "World1",
            impossibleDate.getFileName().toString()));
        assertTrue(Files.exists(impossibleDate.resolve("keep.dat")));

        store.delete(game, "World1", exact.getFileName().toString());
        assertFalse(Files.exists(exact));
    }

    @Test
    public void quotesRegexCharactersInWorldId() throws Exception {
        Path game = temp.newFolder("game-regex-name").toPath();
        Path root = Files.createDirectories(game.resolve("restore-safety"));
        Path exact = Files.createDirectory(root.resolve("World[1]-20261009-010203-004"));
        Files.write(exact.resolve("level.dat"), new byte[] { 1 });

        new SafetyCopyStore().delete(game, "World[1]",
            exact.getFileName().toString());

        assertFalse(Files.exists(exact));
    }

    @Test
    public void validationFailureLateInTreeDeletesNothingAndLeavesExternalCanary()
            throws Exception {
        Path game = temp.newFolder("game-atomic-validation").toPath();
        Path root = Files.createDirectories(game.resolve("restore-safety"));
        Path copy = Files.createDirectory(root.resolve("World1-20261009-010203-004"));
        Path ordinary = Files.write(copy.resolve("a-ordinary.dat"), new byte[] { 1 });
        Path nested = Files.createDirectory(copy.resolve("z-nested"));
        Path outside = temp.newFolder("outside-canary").toPath();
        Path canary = Files.write(outside.resolve("canary.dat"), new byte[] { 7 });
        Path link = nested.resolve("z-link");
        try {
            Files.createSymbolicLink(link, outside);
        } catch (UnsupportedOperationException | java.io.IOException failure) {
            org.junit.Assume.assumeNoException(failure);
        }

        assertThrows(BackupException.class, () -> new SafetyCopyStore().delete(
            game, "World1", copy.getFileName().toString()));

        assertTrue(Files.exists(ordinary));
        assertTrue(Files.exists(link, java.nio.file.LinkOption.NOFOLLOW_LINKS));
        assertTrue(Files.exists(canary));
        assertTrue(Files.exists(copy));
    }

    @Test
    public void rejectsWindowsJunctionBeforeDeletingAnything() throws Exception {
        org.junit.Assume.assumeTrue(System.getProperty("os.name", "")
            .toLowerCase(Locale.ROOT).contains("win"));
        Path game = temp.newFolder("game-junction").toPath();
        Path root = Files.createDirectories(game.resolve("restore-safety"));
        Path copy = Files.createDirectory(root.resolve("World1-20261009-010203-004"));
        Path ordinary = Files.write(copy.resolve("a-ordinary.dat"), new byte[] { 1 });
        Path internalTarget = Files.createDirectory(copy.resolve("junction-target"));
        Path canary = Files.write(internalTarget.resolve("canary.dat"), new byte[] { 7 });
        Path junction = copy.resolve("z-junction");
        Process process = new ProcessBuilder("cmd.exe", "/c", "mklink", "/J",
            junction.toString(), internalTarget.toString()).redirectErrorStream(true).start();
        int exit = process.waitFor();
        org.junit.Assume.assumeTrue("mklink /J unavailable", exit == 0
            && Files.exists(junction, LinkOption.NOFOLLOW_LINKS));

        assertThrows(BackupException.class, () -> new SafetyCopyStore().delete(
            game, "World1", copy.getFileName().toString()));

        assertTrue(Files.exists(ordinary));
        assertTrue(Files.exists(junction, LinkOption.NOFOLLOW_LINKS));
        assertTrue(Files.exists(canary));
        assertTrue(Files.exists(copy));
    }

    @Test
    public void injectedWindowsReparseFlagRejectsTreeBeforeDeletingAnything()
            throws Exception {
        Path game = temp.newFolder("game-injected-reparse").toPath();
        Path root = Files.createDirectories(game.resolve("restore-safety"));
        Path copy = Files.createDirectory(root.resolve("World1-20261009-010203-004"));
        Path ordinary = Files.write(copy.resolve("a-ordinary.dat"), new byte[] { 1 });
        Path reparse = Files.write(copy.resolve("z-reparse.dat"), new byte[] { 2 });

        SafetyCopyStore store = new SafetyCopyStore(
            path -> path.equals(reparse) ? 0x400 : 0);

        assertThrows(BackupException.class, () -> store.delete(
            game, "World1", copy.getFileName().toString()));
        assertTrue(Files.exists(ordinary));
        assertTrue(Files.exists(reparse));
        assertTrue(Files.exists(copy));
    }

    @Test
    public void unsupportedDosAttributesDoNotRejectOrdinaryTree() throws Exception {
        Path game = temp.newFolder("game-no-dos-view").toPath();
        Path root = Files.createDirectories(game.resolve("restore-safety"));
        Path copy = Files.createDirectory(root.resolve("World1-20261009-010203-004"));
        Files.write(copy.resolve("level.dat"), new byte[] { 1 });
        SafetyCopyStore store = new SafetyCopyStore(path -> {
            throw new UnsupportedOperationException("no DOS view");
        });

        store.delete(game, "World1", copy.getFileName().toString());

        assertFalse(Files.exists(copy));
    }

    @Test
    public void targetSwappedToLinkAfterValidationNeverDeletesExternalTree()
            throws Exception {
        Path game = temp.newFolder("game-target-swap").toPath();
        Path root = Files.createDirectories(game.resolve("restore-safety"));
        Path copy = Files.createDirectory(root.resolve("World1-20261009-010203-004"));
        Files.write(copy.resolve("original.dat"), new byte[] { 1 });
        Path parked = root.resolve("parked-original");
        Path outside = temp.newFolder("outside-target-swap").toPath();
        Path canary = Files.write(outside.resolve("canary.dat"), new byte[] { 7 });
        try {
            Path probe = root.resolve("probe-link");
            Files.createSymbolicLink(probe, outside);
            Files.delete(probe);
        } catch (UnsupportedOperationException | java.io.IOException failure) {
            org.junit.Assume.assumeNoException(failure);
        }
        SafetyCopyStore store = new SafetyCopyStore(
            path -> 0,
            target -> {
                Files.move(target, parked);
                Files.createSymbolicLink(target, outside);
            },
            () -> "fixed");

        assertThrows(BackupException.class, () -> store.delete(
            game, "World1", copy.getFileName().toString()));

        assertTrue(Files.exists(canary));
        assertTrue(Files.exists(copy, LinkOption.NOFOLLOW_LINKS));
        assertTrue(Files.exists(parked.resolve("original.dat")));
    }

    @Test
    public void unsafeNestedSwapAfterCommitIsRevalidatedAndRolledBack() throws Exception {
        Path game = temp.newFolder("game-nested-swap").toPath();
        Path root = Files.createDirectories(game.resolve("restore-safety"));
        Path copy = Files.createDirectory(root.resolve("World1-20261009-010203-004"));
        Files.write(copy.resolve("original.dat"), new byte[] { 1 });
        Path outside = temp.newFolder("outside-nested-swap").toPath();
        Path canary = Files.write(outside.resolve("canary.dat"), new byte[] { 7 });
        try {
            Path probe = root.resolve("probe-link");
            Files.createSymbolicLink(probe, outside);
            Files.delete(probe);
        } catch (UnsupportedOperationException | java.io.IOException failure) {
            org.junit.Assume.assumeNoException(failure);
        }
        SafetyCopyStore store = new SafetyCopyStore(path -> 0,
            target -> Files.createSymbolicLink(target.resolve("late-link"), outside),
            () -> "fixed");

        assertThrows(BackupException.class, () -> store.delete(
            game, "World1", copy.getFileName().toString()));

        assertTrue(Files.exists(copy, LinkOption.NOFOLLOW_LINKS));
        assertTrue(Files.exists(copy.resolve("original.dat")));
        assertTrue(Files.exists(copy.resolve("late-link"), LinkOption.NOFOLLOW_LINKS));
        assertTrue(Files.exists(canary));
        assertFalse(Files.exists(root.resolve(".deleting-World1-fixed"),
            LinkOption.NOFOLLOW_LINKS));
    }

    @Test
    public void safetyRootReplacementAfterValidationNeverDeletesExternalTree()
            throws Exception {
        Path game = temp.newFolder("game-root-swap").toPath();
        Path root = Files.createDirectories(game.resolve("restore-safety"));
        String copyName = "World1-20261009-010203-004";
        Path copy = Files.createDirectory(root.resolve(copyName));
        Files.write(copy.resolve("original.dat"), new byte[] { 1 });
        Path parkedRoot = game.resolve("parked-root");
        final Path[] canary = new Path[1];
        SafetyCopyStore store = new SafetyCopyStore(path -> 0, target -> {
            Files.move(root, parkedRoot);
            Path replacement = Files.createDirectories(root.resolve(copyName));
            canary[0] = Files.write(replacement.resolve("canary.dat"), new byte[] { 7 });
        }, () -> "fixed");

        assertThrows(BackupException.class,
            () -> store.delete(game, "World1", copyName));

        assertTrue(Files.exists(canary[0]));
        assertTrue(Files.exists(parkedRoot.resolve(copyName).resolve("original.dat")));
    }

    @Test
    public void parsesUtcSafetyTimestampsAndMeasuresCopySizesSafely() throws Exception {
        long parsed = SafetyCopyStore.parseTimestampMillis("World1", "World1-20261009-010203-004");
        assertEquals(java.time.Instant.parse("2026-10-09T01:02:03.004Z").toEpochMilli(), parsed);
        assertEquals(parsed,
            SafetyCopyStore.parseTimestampMillis("World1", "World1-20261009-010203-004-2"));
        assertEquals(-1L, SafetyCopyStore.parseTimestampMillis("World1", "Other-20261009-010203-004"));
        assertEquals(-1L, SafetyCopyStore.parseTimestampMillis("World1", "World1-20260230-010203-004"));
        assertEquals(-1L, SafetyCopyStore.parseTimestampMillis("World1", "World1-arbitrary"));

        Path game = temp.newFolder("game-sizes").toPath().toRealPath();
        Path root = Files.createDirectories(game.resolve("restore-safety"));
        Path healthy = Files.createDirectory(root.resolve("World1-20261009-010203-004"));
        Files.write(healthy.resolve("level.dat"), new byte[120]);
        Files.createDirectory(healthy.resolve("region"));
        Files.write(healthy.resolve("region/r.0.0.mca"), new byte[4096]);

        Path tainted = Files.createDirectory(root.resolve("World1-20261009-010204-000"));
        Path taintedFile = Files.write(tainted.resolve("bad.dat"), new byte[50]);

        SafetyCopyStore store = new SafetyCopyStore(
            p -> p.toAbsolutePath().normalize().equals(taintedFile) ? 0x400 : 0);
        java.util.List<Path> copies = java.util.Arrays.asList(tainted, healthy);
        java.util.List<Integer> streamedCounts = new java.util.ArrayList<>();
        java.util.Map<String, Long> sizes = store.measureSizes(
            game, "World1", copies, new com.rlcmj.worldbackup.core.BackupCancellation(),
            partial -> streamedCounts.add(partial.size()));
        assertEquals(java.util.Arrays.asList(1, 2), streamedCounts);
        assertEquals(Long.valueOf(4216L), sizes.get(healthy.getFileName().toString()));
        assertEquals(Long.valueOf(-1L), sizes.get(tainted.getFileName().toString()));

        com.rlcmj.worldbackup.core.BackupCancellation cancelled =
            new com.rlcmj.worldbackup.core.BackupCancellation();
        cancelled.cancel();
        BackupException error = assertThrows(BackupException.class,
            () -> store.measureSizes(game, "World1", copies, cancelled));
        assertEquals("worldbackup.error.cancelled", error.getTranslationKey());
    }

    @Test
    public void nonNumberDosAttributesFailsClosedWithoutDeleting() throws Exception {
        Path game = temp.newFolder("game-null-dos").toPath();
        Path root = Files.createDirectories(game.resolve("restore-safety"));
        Path copy = Files.createDirectory(root.resolve("World1-20261009-010203-004"));
        Path file = Files.write(copy.resolve("level.dat"), new byte[] { 1 });

        SafetyCopyStore nullStore = new SafetyCopyStore(path -> null);
        BackupException error = assertThrows(BackupException.class,
            () -> nullStore.delete(game, "World1", copy.getFileName().toString()));
        assertEquals("worldbackup.error.path_escape", error.getTranslationKey());
        assertTrue(Files.exists(file));

        SafetyCopyStore strStore = new SafetyCopyStore(path -> "unexpected");
        BackupException strErr = assertThrows(BackupException.class,
            () -> strStore.delete(game, "World1", copy.getFileName().toString()));
        assertEquals("worldbackup.error.path_escape", strErr.getTranslationKey());
        assertTrue(Files.exists(file));
    }

    @Test
    public void ensureSafeStagingParentRejectsReparseIntermediateWithoutCreatingChild() throws Exception {
        Path temporary = temp.newFolder("staging-parent-reparse").toPath().toRealPath();
        Path intermediate = Files.createDirectory(temporary.resolve("DIM-1"));
        Path nested = intermediate.resolve("region");

        SafetyCopyStore store = new SafetyCopyStore(
            p -> p.toAbsolutePath().normalize().equals(intermediate) ? 0x400 : 0);

        BackupException error = assertThrows(BackupException.class,
            () -> store.ensureSafeStagingParent(temporary, nested));
        assertEquals("worldbackup.error.path_escape", error.getTranslationKey());
        assertFalse("Must never create nested child under a reparse intermediate directory",
            Files.exists(nested, LinkOption.NOFOLLOW_LINKS));
    }
}
