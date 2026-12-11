package com.rlcmj.worldbackup.storage;

import org.junit.Test;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.Assert.*;

public class RestoreMetricsTest {
    @Test public void monotonicDurationsRepeatedAttemptsAndUnknownCountersAreImmutable() {
        AtomicLong nanos = new AtomicLong(100);
        List<RestoreMetrics.Report> reports = new ArrayList<>();
        RestoreMetrics metrics = new RestoreMetrics(nanos::get, reports::add);
        RestoreMetrics.Attempt prepare = metrics.begin(RestoreMetrics.Phase.PREPARE);
        nanos.set(120); prepare.succeed(); prepare.close();
        RestoreMetrics.Attempt first = metrics.begin(RestoreMetrics.Phase.VERIFY_TEMP);
        first.treeObserver().bytesRead(7); first.treeObserver().fileRead();
        nanos.set(150); first.close();
        RestoreMetrics.Attempt second = metrics.begin(RestoreMetrics.Phase.VERIFY_TEMP);
        second.treeObserver().bytesRead(11); second.treeObserver().fileRead();
        nanos.set(190); second.succeed(); second.close();
        nanos.set(200); metrics.finish(false); metrics.finish(true);
        assertEquals(1, reports.size());
        RestoreMetrics.Report report = reports.get(0);
        assertFalse(report.succeeded);
        assertEquals(100, report.elapsedNanos);
        assertEquals(RestoreMetrics.Status.NOT_RUN, report.phase(RestoreMetrics.Phase.ROLLBACK).status);
        assertEquals(-1, report.phase(RestoreMetrics.Phase.ROLLBACK).counters.readBytes);
        assertEquals(-1, report.phase(RestoreMetrics.Phase.ROLLBACK).counters.archivesValidated);
        RestoreMetrics.PhaseReport verification = report.phase(RestoreMetrics.Phase.VERIFY_TEMP);
        assertEquals(RestoreMetrics.Status.FAILED, verification.status);
        assertEquals(70, verification.elapsedNanos);
        assertEquals(2, verification.attempts.size());
        assertEquals(RestoreMetrics.Status.FAILED, verification.attempts.get(0).status);
        assertEquals(RestoreMetrics.Status.SUCCEEDED, verification.attempts.get(1).status);
        assertEquals(18, verification.counters.readBytes);
        assertEquals(2, verification.counters.filesRead);
        assertEquals(-1, verification.counters.writtenBytes);
        assertEquals(-1, report.phase(RestoreMetrics.Phase.PREPARE).counters.readBytes);
        assertThrows(UnsupportedOperationException.class, () -> verification.attempts.clear());
        assertThrows(UnsupportedOperationException.class, () -> report.phases.clear());
        second.treeObserver().bytesRead(999);
        assertEquals(18, verification.counters.readBytes);
    }

    @Test public void observerAndClockFailuresCannotEscapeOrRepublish() {
        AtomicLong ticks = new AtomicLong();
        int[] publications = { 0 };
        List<RestoreMetrics.Report> reports = new ArrayList<>();
        RestoreMetrics.Observer broken = new RestoreMetrics.Observer() {
            @Override public void phaseFinished(RestoreMetrics.Phase phase,
                    RestoreMetrics.AttemptReport attempt) { throw new AssertionError("phase logger"); }
            @Override public void finished(RestoreMetrics.Report report) {
                publications[0]++; reports.add(report); throw new AssertionError("summary logger");
            }
        };
        RestoreMetrics metrics = new RestoreMetrics(() -> {
            if (ticks.getAndIncrement() % 2 == 0) throw new IllegalStateException("clock");
            return 5L;
        }, broken);
        try (RestoreMetrics.Attempt phase = metrics.begin(RestoreMetrics.Phase.PREPARE)) {
            phase.succeed();
        }
        metrics.finish(true); metrics.finish(false);
        assertEquals(1, publications[0]);
        assertEquals(-1, reports.get(0).elapsedNanos);
        assertEquals(-1, reports.get(0).phase(RestoreMetrics.Phase.PREPARE).elapsedNanos);
    }

    @Test public void unfinishedPhaseIsFailedAndPartialStreamCountersRemainObserved() {
        AtomicLong nanos = new AtomicLong();
        List<RestoreMetrics.Report> reports = new ArrayList<>();
        RestoreMetrics metrics = new RestoreMetrics(nanos::get, reports::add);
        RestoreMetrics.Attempt phase = metrics.begin(RestoreMetrics.Phase.REBUILD);
        ArchiveStore.PayloadObserver io = phase.archiveObserver();
        io.archiveOpened(); io.bytesRead(8192); io.bytesWritten(123);
        nanos.set(40); metrics.finish(false);
        RestoreMetrics.PhaseReport result = reports.get(0).phase(RestoreMetrics.Phase.REBUILD);
        assertEquals(RestoreMetrics.Status.FAILED, result.status);
        assertEquals(8192, result.counters.readBytes);
        assertEquals(123, result.counters.writtenBytes);
        assertEquals(0, result.counters.filesWritten);
        assertEquals(1, result.counters.archiveOpens);
        assertEquals(0, result.counters.archivesValidated);
    }
}
