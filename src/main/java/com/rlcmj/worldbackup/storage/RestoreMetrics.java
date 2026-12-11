package com.rlcmj.worldbackup.storage;

import org.apache.logging.log4j.LogManager;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/** Operation-local diagnostics. No measurement is an input to restore or recovery decisions. */
final class RestoreMetrics {
    enum Phase {
        PREPARE, SOURCE_VALIDATE, REBUILD, VERIFY_TEMP, PROTECT_ORIGINAL,
        PROMOTE, VERIFY_FINAL, ROLLBACK, CLEANUP, RECOVERY_DISCOVERY
    }
    enum Status { NOT_RUN, SUCCEEDED, FAILED }

    interface NanoClock { long nanoTime(); }
    interface Factory { RestoreMetrics create(); }
    @FunctionalInterface
    interface Observer {
        void finished(Report report);
        default void phaseFinished(Phase phase, AttemptReport attempt) { }
    }

    static final Factory DEFAULT = () -> new RestoreMetrics(System::nanoTime, new Observer() {
        @Override public void phaseFinished(Phase phase, AttemptReport attempt) {
            LogManager.getLogger("World Backup").info(
                "Restore phase={} status={} elapsed_ns={} archive_opens={} archives_validated={} payload_hash_read_bytes={} payload_written_bytes={} files_read={} files_written={}",
                phase, attempt.status, attempt.elapsedNanos, attempt.counters.archiveOpens,
                attempt.counters.archivesValidated,
                attempt.counters.readBytes, attempt.counters.writtenBytes,
                attempt.counters.filesRead, attempt.counters.filesWritten);
        }
        @Override public void finished(Report report) {
            LogManager.getLogger("World Backup").info(
                "Restore summary succeeded={} elapsed_ns={} counters_unknown=-1 unexecuted=NOT_RUN",
                report.succeeded, report.elapsedNanos);
        }
    });

    /** A broken diagnostic factory cannot prevent an operation from starting. */
    static RestoreMetrics start(Factory factory) {
        try {
            RestoreMetrics metrics = factory.create();
            if (metrics != null) return metrics;
        } catch (Throwable ignored) {
            // Diagnostic failures must never change the restore result.
        }
        return new RestoreMetrics(System::nanoTime, report -> { });
    }

    private final NanoClock clock;
    private final Observer observer;
    private final Long started;
    private final Map<Phase, List<Attempt>> attempts = new EnumMap<>(Phase.class);
    private boolean finished;

    RestoreMetrics(NanoClock clock, Observer observer) {
        this.clock = clock;
        this.observer = observer;
        started = time();
        for (Phase phase : Phase.values()) attempts.put(phase, new ArrayList<>());
    }

    Attempt begin(Phase phase) {
        Attempt attempt = new Attempt(phase);
        attempts.get(phase).add(attempt);
        return attempt;
    }

    void finish(boolean succeeded) {
        if (finished) return;
        finished = true;
        for (List<Attempt> entries : attempts.values()) {
            for (Attempt attempt : entries) attempt.close();
        }
        Map<Phase, PhaseReport> phases = new EnumMap<>(Phase.class);
        for (Phase phase : Phase.values()) {
            List<AttemptReport> entries = new ArrayList<>();
            for (Attempt attempt : attempts.get(phase)) entries.add(attempt.report);
            phases.put(phase, new PhaseReport(entries));
        }
        Report report = new Report(succeeded, elapsed(started, time()), phases);
        try {
            observer.finished(report);
        } catch (Throwable ignored) {
            // Logging/publication must not suppress an original exception or rerun work.
        }
    }

    private Long time() {
        try { return clock.nanoTime(); }
        catch (Throwable ignored) { return null; }
    }

    private static long elapsed(Long start, Long end) {
        if (start == null || end == null) return -1;
        long elapsed = end - start;
        return elapsed < 0 ? -1 : elapsed;
    }

    final class Attempt implements AutoCloseable {
        private final Phase phase;
        private final Long started = time();
        private final MutableCounters counters = new MutableCounters();
        private boolean succeeded;
        private boolean closed;
        private AttemptReport report;

        private Attempt(Phase phase) { this.phase = phase; }
        void succeed() { if (!closed) succeeded = true; }

        ArchiveStore.PayloadObserver archiveObserver() {
            if (!closed) counters.observeArchive();
            return io;
        }
        ArchiveStore.PayloadObserver treeObserver() {
            if (!closed) counters.observeReads();
            return ArchiveStore.PayloadObserver.safe(io);
        }
        private final ArchiveStore.PayloadObserver io = new ArchiveStore.PayloadObserver() {
            @Override public void archiveOpened() {
                if (!closed) counters.archiveOpens = add(counters.archiveOpens, 1);
            }
            @Override public void archiveValidated() {
                if (!closed) counters.archivesValidated = add(counters.archivesValidated, 1);
            }
            @Override public void bytesRead(long bytes) {
                if (!closed) counters.readBytes = add(counters.readBytes, bytes);
            }
            @Override public void bytesWritten(long bytes) {
                if (!closed) counters.writtenBytes = add(counters.writtenBytes, bytes);
            }
            @Override public void fileRead() {
                if (!closed) counters.filesRead = add(counters.filesRead, 1);
            }
            @Override public void fileWritten() {
                if (!closed) counters.filesWritten = add(counters.filesWritten, 1);
            }
        };

        @Override public void close() {
            if (closed) return;
            closed = true;
            report = new AttemptReport(succeeded ? Status.SUCCEEDED : Status.FAILED,
                elapsed(started, time()), counters.snapshot());
            try { observer.phaseFinished(phase, report); }
            catch (Throwable ignored) { /* Diagnostic observers cannot affect recovery. */ }
        }
    }

    /**
     * -1 means unobserved/unknown, including every counter of a NOT_RUN phase.
     * Bytes are actual uncompressed archive payload or file-hash stream bytes, not
     * manifest lengths, metadata reads, physical disk IO, or rename traffic.
     * Completed file reads count each pass; completed writes count extracted files.
     * archivesValidated counts completed internal CRC/SHA/manifest validation, not
     * authorization of an archive's position in the restore chain. Nested phases
     * report inclusive reads: discovery includes its candidate verification, so
     * counters from different phases must not be added together as an operation total.
     * Known zero means that dimension was observed but no work completed (e.g. a
     * partially written file has bytesWritten > 0 and filesWritten == 0).
     */
    static final class Counters {
        final long archiveOpens, archivesValidated, readBytes, writtenBytes, filesRead, filesWritten;
        private Counters(long archives, long validated, long reads, long writes,
                         long readFiles, long writtenFiles) {
            archiveOpens = archives; archivesValidated = validated;
            readBytes = reads; writtenBytes = writes;
            filesRead = readFiles; filesWritten = writtenFiles;
        }
    }
    private static final class MutableCounters {
        long archiveOpens = -1, archivesValidated = -1, readBytes = -1, writtenBytes = -1,
            filesRead = -1, filesWritten = -1;
        void observeReads() {
            if (readBytes == -1) readBytes = 0;
            if (filesRead == -1) filesRead = 0;
        }
        void observeArchive() {
            observeReads();
            if (archiveOpens == -1) archiveOpens = 0;
            if (archivesValidated == -1) archivesValidated = 0;
            if (writtenBytes == -1) writtenBytes = 0;
            if (filesWritten == -1) filesWritten = 0;
        }
        Counters snapshot() {
            return new Counters(archiveOpens, archivesValidated, readBytes, writtenBytes,
                filesRead, filesWritten);
        }
    }
    static final class AttemptReport {
        final Status status;
        final long elapsedNanos;
        final Counters counters;
        private AttemptReport(Status status, long elapsedNanos, Counters counters) {
            this.status = status; this.elapsedNanos = elapsedNanos; this.counters = counters;
        }
    }
    static final class PhaseReport {
        final Status status;
        final long elapsedNanos;
        final Counters counters;
        final List<AttemptReport> attempts;
        private PhaseReport(List<AttemptReport> entries) {
            attempts = Collections.unmodifiableList(new ArrayList<>(entries));
            Status result = entries.isEmpty() ? Status.NOT_RUN : Status.SUCCEEDED;
            long duration = 0;
            long archives = 0, validated = 0, reads = 0, writes = 0, readFiles = 0, writtenFiles = 0;
            for (AttemptReport entry : entries) {
                if (entry.status == Status.FAILED) result = Status.FAILED;
                duration = add(duration, entry.elapsedNanos);
                archives = add(archives, entry.counters.archiveOpens);
                validated = add(validated, entry.counters.archivesValidated);
                reads = add(reads, entry.counters.readBytes);
                writes = add(writes, entry.counters.writtenBytes);
                readFiles = add(readFiles, entry.counters.filesRead);
                writtenFiles = add(writtenFiles, entry.counters.filesWritten);
            }
            status = result; elapsedNanos = duration;
            counters = entries.isEmpty() ? new MutableCounters().snapshot()
                : new Counters(archives, validated, reads, writes, readFiles, writtenFiles);
        }
    }
    /** Nested phase durations and counters are non-additive; total elapsed uses the monotonic clock. */
    static final class Report {
        final boolean succeeded;
        final long elapsedNanos;
        final Map<Phase, PhaseReport> phases;
        private Report(boolean succeeded, long elapsedNanos, Map<Phase, PhaseReport> phases) {
            this.succeeded = succeeded; this.elapsedNanos = elapsedNanos;
            this.phases = Collections.unmodifiableMap(new EnumMap<>(phases));
        }
        PhaseReport phase(Phase phase) { return phases.get(phase); }
    }
    private static long add(long first, long second) {
        if (first < 0 || second < 0 || first > Long.MAX_VALUE - second) return -1;
        return first + second;
    }
}
