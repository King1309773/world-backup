package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.progress.ProgressSink;
import com.rlcmj.worldbackup.progress.OperationProgress;
import com.rlcmj.worldbackup.progress.ProgressKind;
import com.rlcmj.worldbackup.progress.ProgressStage;
import com.rlcmj.worldbackup.progress.ProgressStatus;
import com.rlcmj.worldbackup.progress.ProgressStep;
import com.rlcmj.worldbackup.progress.ProgressUnit;
import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.BackupMode;
import com.rlcmj.worldbackup.core.BackupResult;
import com.rlcmj.worldbackup.core.BackupTrigger;
import com.rlcmj.worldbackup.core.CompressionProfile;
import com.rlcmj.worldbackup.core.FileFingerprint;
import com.rlcmj.worldbackup.core.SnapshotManifest;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static org.junit.Assert.*;

public class ArchiveProgressTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    @Test public void archiveAcceptsAnOptionalProgressSink() {
        boolean present = java.util.Arrays.stream(ArchiveStore.class.getDeclaredMethods())
            .filter(method -> method.getName().equals("write"))
            .anyMatch(method -> method.getParameterTypes()[method.getParameterCount() - 1]
                == ProgressSink.class);
        assertTrue("archive progress overload is missing", present);
    }

    @Test public void sourceByteChunksCompleteBeforeVerificationWithoutFinishingOperation() throws Exception {
        Path world = temp.newFolder("world").toPath();
        Path repo = temp.newFolder("repo").toPath();
        byte[] payload = new byte[32791];
        Files.write(world.resolve("data"), payload);
        Files.write(world.resolve("empty"), new byte[0]);
        SnapshotManifest manifest = new SnapshotScanner().scan(world, null, null,
            new BackupCancellation());
        Recording sink = new Recording();
        Path archive = new ArchiveStore().write(repo, "one.zip", world, manifest,
            new ArrayList<>(manifest.getFiles().keySet()), Collections.emptyList(),
            new BackupCancellation(), CompressionProfile.BALANCED, sink);
        assertTrue(Files.exists(archive));
        assertEquals(Arrays.asList(ProgressStage.ARCHIVE_WRITE, ProgressStage.ARCHIVE_VERIFY,
            ProgressStage.PUBLISH), sink.stages);
        assertEquals(payload.length, sink.totals.get(ProgressStage.ARCHIVE_WRITE).longValue());
        assertEquals(payload.length, sink.work.get(ProgressStage.ARCHIVE_WRITE).longValue());
        assertTrue(sink.writeAdvances >= 5);
        assertTrue(sink.completed.contains(ProgressStage.ARCHIVE_WRITE));
        assertTrue(sink.sawRunningCompleteWrite);
        assertEquals(ProgressStatus.RUNNING, sink.operation.snapshot().getStatus());
        assertEquals(-1L, sink.totals.get(ProgressStage.ARCHIVE_VERIFY).longValue());
    }

    @Test public void scannerPublishesOnlyActuallyReadHashBytesInOneVisibleStage() throws Exception {
        Path world = temp.newFolder("scan").toPath();
        Files.write(world.resolve("payload"), new byte[20001]);
        Files.write(world.resolve("empty"), new byte[0]);
        Files.write(world.resolve("session.lock"), new byte[9]);
        Recording sink = new Recording();
        SnapshotManifest manifest = new SnapshotScanner().scan(world, null, null,
            new BackupCancellation(), sink);
        assertEquals(2, manifest.size());
        assertEquals(-1L, sink.totals.get(ProgressStage.HASH_FILES).longValue());
        assertEquals(20001L, sink.work.get(ProgressStage.HASH_FILES).longValue());
        assertEquals(Collections.singletonList(ProgressStage.HASH_FILES), sink.stages);
        assertEquals(ProgressStage.HASH_FILES, sink.operation.snapshot().getStage());
        assertEquals(20001L, sink.operation.snapshot().getProcessed());
    }

    @Test public void repositoryAndArchiveRemainCorrectWhenObserverThrows() throws Exception {
        Path world = temp.newFolder("failing-observer-world").toPath();
        Path repo = temp.newFolder("failing-observer-repo").toPath();
        Files.write(world.resolve("payload"), new byte[123]);
        ProgressSink broken = (stage, unit, total) -> { throw new IllegalStateException("observer"); };
        BackupResult result = new BackupRepository().createBackup(world, repo, "world", "World",
            BackupMode.FULL, BackupTrigger.MANUAL, 10, 5, System.currentTimeMillis(),
            new BackupCancellation(), CompressionProfile.BALANCED, broken);
        assertTrue(result.isSuccess());
        assertEquals(result.getVersionId(), new CatalogStore().load(repo).getVersions().get(0).getId());
        ProgressSink brokenSteps = (stage, unit, total) -> new ProgressStep() {
            @Override public void advance(long amount) { throw new IllegalStateException("step"); }
            @Override public void set(long value) { throw new IllegalStateException("step"); }
            @Override public void complete() { throw new IllegalStateException("step"); }
        };
        BackupResult second = new BackupRepository().createBackup(world, repo, "world", "World",
            BackupMode.INCREMENTAL, BackupTrigger.MANUAL, 10, 5, System.currentTimeMillis(),
            new BackupCancellation(), CompressionProfile.BALANCED, brokenSteps);
        assertTrue(second.isSuccess());
        assertEquals(2, new CatalogStore().load(repo).getVersions().size());
    }

    @Test public void repositoryPublishesCatalogAfterArchiveStages() throws Exception {
        Path world = temp.newFolder("publish-world").toPath();
        Path repo = temp.newFolder("publish-repo").toPath();
        Files.write(world.resolve("data"), new byte[19]);
        Recording sink = new Recording();
        new BackupRepository().createBackup(world, repo, "world", "World", BackupMode.FULL,
            BackupTrigger.MANUAL, 10, 5, System.currentTimeMillis(), new BackupCancellation(),
            CompressionProfile.BALANCED, sink);
        assertTrue(sink.stages.indexOf(ProgressStage.ARCHIVE_WRITE)
            < sink.stages.indexOf(ProgressStage.ARCHIVE_VERIFY));
        assertEquals(ProgressStage.PUBLISH, sink.operation.snapshot().getStage());
        assertEquals(ProgressStatus.RUNNING, sink.operation.snapshot().getStatus());
    }

    @Test public void overflowingIncludedSizeHasUnknownTotalAndKeepsNormalPayloadValidation() throws Exception {
        Path world = temp.newFolder("overflow-world").toPath();
        Path repo = temp.newFolder("overflow-repo").toPath();
        Files.write(world.resolve("a"), new byte[0]);
        Files.write(world.resolve("b"), new byte[0]);
        String hash = String.join("", Collections.nCopies(64, "0"));
        SnapshotManifest forged = new SnapshotManifest();
        forged.put("a", new FileFingerprint(Long.MAX_VALUE, 0, hash));
        forged.put("b", new FileFingerprint(1, 0, hash));
        Recording sink = new Recording();
        BackupException failure = assertThrows(BackupException.class, () -> new ArchiveStore().write(
            repo, "overflow.zip", world, forged, Arrays.asList("a", "b"), Collections.emptyList(),
            new BackupCancellation(), CompressionProfile.BALANCED, sink));
        assertEquals("worldbackup.error.archive_write", failure.getTranslationKey());
        assertEquals(-1L, sink.totals.get(ProgressStage.ARCHIVE_WRITE).longValue());
        assertFalse(Files.exists(repo.resolve("overflow.zip")));
    }

    static final class Recording implements ProgressSink {
        final OperationProgress operation = new OperationProgress(ProgressKind.BACKUP);
        final List<ProgressStage> stages = new ArrayList<>();
        final Map<ProgressStage, Long> totals = new EnumMap<>(ProgressStage.class);
        final Map<ProgressStage, Long> work = new EnumMap<>(ProgressStage.class);
        final Set<ProgressStage> completed = EnumSet.noneOf(ProgressStage.class);
        int writeAdvances;
        boolean sawRunningCompleteWrite;
        @Override public ProgressStep begin(ProgressStage stage, ProgressUnit unit, long total) {
            if (stage == ProgressStage.ARCHIVE_VERIFY) {
                sawRunningCompleteWrite = operation.snapshot().getPercent() == 100
                    && !operation.snapshot().isTerminal();
            }
            stages.add(stage); totals.put(stage, total); work.put(stage, 0L);
            ProgressStep actual = operation.begin(stage, unit, total);
            return new ProgressStep() {
                @Override public void advance(long amount) {
                    work.put(stage, work.get(stage) + amount);
                    if (stage == ProgressStage.ARCHIVE_WRITE) writeAdvances++;
                    actual.advance(amount);
                }
                @Override public void set(long value) { work.put(stage, value); actual.set(value); }
                @Override public void complete() { completed.add(stage); actual.complete(); }
            };
        }
    }
}
