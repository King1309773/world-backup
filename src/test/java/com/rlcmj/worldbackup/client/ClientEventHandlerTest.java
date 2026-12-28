package com.rlcmj.worldbackup.client;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

import com.rlcmj.worldbackup.core.BackupTrigger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ClientEventHandlerTest {
    @Test public void overlayRoutesOnlyToHudEntryWithoutCapturingFilesystemConfiguration() throws Exception {
        List<String> calls = new ArrayList<>();
        org.objectweb.asm.ClassReader reader = new org.objectweb.asm.ClassReader(ClientEventHandler.class.getName());
        reader.accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM5) {
            @Override public org.objectweb.asm.MethodVisitor visitMethod(int access, String name, String descriptor,
                    String signature, String[] exceptions) {
                if (!"onBackupProgressOverlay".equals(name)) return null;
                return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM5) {
                    @Override public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean isInterface) {
                        calls.add(owner + "." + name);
                    }
                };
            }
        }, org.objectweb.asm.ClassReader.SKIP_DEBUG | org.objectweb.asm.ClassReader.SKIP_FRAMES);
        assertTrue("Game overlay must call the dedicated HUD renderer", calls.contains("com/rlcmj/worldbackup/client/ProgressRenderer.drawHud"));
        assertFalse(calls.contains("com/rlcmj/worldbackup/client/ProgressRenderer.draw"));
        assertFalse(calls.contains("com/rlcmj/worldbackup/config/ConfigSnapshot.capture"));
    }
    private static final long WORLD_LOAD_DELAY_NANOS = TimeUnit.SECONDS.toNanos(10L);

    @Test
    public void worldLoadTickPolicyWaitsThroughBusyThenRequestsWorldLoadOnce() {
        ClientEventHandler.WorldLoadTickPolicy policy =
            new ClientEventHandler.WorldLoadTickPolicy();
        RecordingRequester requester = new RecordingRequester();
        Object server = new Object();

        policy.tick(server, true, 0L, requester);
        policy.tick(server, true, WORLD_LOAD_DELAY_NANOS - 1L, requester);
        assertEquals(0, requester.requests);

        requester.busy = true;
        policy.tick(server, true, WORLD_LOAD_DELAY_NANOS, requester);
        assertEquals(0, requester.requests);

        requester.busy = false;
        assertTrue(policy.tick(server, true, WORLD_LOAD_DELAY_NANOS + 1L, requester));
        assertEquals(1, requester.requests);
        assertEquals(BackupTrigger.WORLD_LOAD, requester.trigger);
        assertEquals(server, requester.server);

        policy.tick(server, true, WORLD_LOAD_DELAY_NANOS + 2L, requester);
        assertEquals(1, requester.requests);
    }

    @Test
    public void worldLoadTickPolicyRetriesRejectedRequestUntilAccepted() {
        ClientEventHandler.WorldLoadTickPolicy policy =
            new ClientEventHandler.WorldLoadTickPolicy();
        RecordingRequester requester = new RecordingRequester();
        Object server = new Object();

        policy.tick(server, true, 0L, requester);
        requester.accept = false;
        assertFalse(policy.tick(server, true, WORLD_LOAD_DELAY_NANOS, requester));
        assertEquals(1, requester.requests);

        requester.accept = true;
        assertTrue(policy.tick(server, true, WORLD_LOAD_DELAY_NANOS + 1L, requester));
        assertEquals(2, requester.requests);
        policy.tick(server, true, WORLD_LOAD_DELAY_NANOS + 2L, requester);
        assertEquals(2, requester.requests);
    }

    @Test
    public void scheduledWinsWhenBothTimersAreDueAndWorldLoadRetriesNextTick() {
        ClientEventHandler.AutomaticBackupTickPolicy policy =
            new ClientEventHandler.AutomaticBackupTickPolicy();
        RecordingRequester requester = new RecordingRequester();
        requester.becomeBusyAfterRequest = true;
        Object server = new Object();

        policy.tick(server, true, true, WORLD_LOAD_DELAY_NANOS, 0L, requester);
        policy.tick(server, true, true, WORLD_LOAD_DELAY_NANOS,
            WORLD_LOAD_DELAY_NANOS, requester);

        assertEquals(Arrays.asList(BackupTrigger.SCHEDULED), requester.triggers);
        assertEquals(0, requester.silentRequests);

        requester.busy = false;
        policy.tick(server, true, true, WORLD_LOAD_DELAY_NANOS,
            WORLD_LOAD_DELAY_NANOS + 1L, requester);

        assertEquals(Arrays.asList(BackupTrigger.SCHEDULED, BackupTrigger.WORLD_LOAD),
            requester.triggers);
        assertEquals(1, requester.silentRequests);
        policy.tick(server, true, true, WORLD_LOAD_DELAY_NANOS,
            WORLD_LOAD_DELAY_NANOS + 2L, requester);
        assertEquals(2, requester.requests);
    }

    @Test
    public void worldLoadTickPolicyRearmsAfterServerSwitchAndDisable() {
        ClientEventHandler.WorldLoadTickPolicy policy =
            new ClientEventHandler.WorldLoadTickPolicy();
        RecordingRequester requester = new RecordingRequester();
        Object first = new Object();
        Object second = new Object();

        policy.tick(first, true, 0L, requester);
        policy.tick(second, true, WORLD_LOAD_DELAY_NANOS, requester);
        assertEquals(0, requester.requests);
        assertTrue(policy.tick(second, true, WORLD_LOAD_DELAY_NANOS * 2L, requester));
        assertEquals(1, requester.requests);

        policy.tick(second, false, WORLD_LOAD_DELAY_NANOS * 2L + 1L, requester);
        policy.tick(second, true, WORLD_LOAD_DELAY_NANOS * 2L + 2L, requester);
        policy.tick(second, true, WORLD_LOAD_DELAY_NANOS * 3L + 1L, requester);
        assertEquals(1, requester.requests);
        assertTrue(policy.tick(second, true, WORLD_LOAD_DELAY_NANOS * 3L + 2L,
            requester));
        assertEquals(2, requester.requests);
    }

    @Test
    public void worldLoadWaitsTenSecondsAndFiresOnceAfterAcceptance() {
        ClientEventHandler.WorldLoadTimer timer = new ClientEventHandler.WorldLoadTimer();
        Object server = new Object();

        assertFalse(timer.due(server, true, 0L));
        assertFalse(timer.due(server, true, WORLD_LOAD_DELAY_NANOS - 1L));
        assertTrue(timer.due(server, true, WORLD_LOAD_DELAY_NANOS));
        timer.accepted(server);
        assertFalse(timer.due(server, true, WORLD_LOAD_DELAY_NANOS + 1L));
    }

    @Test
    public void pendingWorldLoadRemainsDueUntilAccepted() {
        ClientEventHandler.WorldLoadTimer timer = new ClientEventHandler.WorldLoadTimer();
        Object server = new Object();

        assertFalse(timer.due(server, true, 0L));
        assertTrue(timer.due(server, true, WORLD_LOAD_DELAY_NANOS));
        assertTrue(timer.due(server, true, WORLD_LOAD_DELAY_NANOS + 1L));
        timer.accepted(server);
        assertFalse(timer.due(server, true, WORLD_LOAD_DELAY_NANOS + 2L));
    }

    @Test
    public void worldLoadSwitchingServerIdentityStartsANewDelay() {
        ClientEventHandler.WorldLoadTimer timer = new ClientEventHandler.WorldLoadTimer();
        Object first = new Object();
        Object second = new Object();

        assertFalse(timer.due(first, true, 0L));
        assertTrue(timer.due(first, true, WORLD_LOAD_DELAY_NANOS));
        assertFalse(timer.due(second, true, WORLD_LOAD_DELAY_NANOS));
        assertFalse(timer.due(second, true, WORLD_LOAD_DELAY_NANOS * 2L - 1L));
        assertTrue(timer.due(second, true, WORLD_LOAD_DELAY_NANOS * 2L));
    }

    @Test
    public void leavingAndReenteringSameServerStartsANewDelay() {
        ClientEventHandler.WorldLoadTimer timer = new ClientEventHandler.WorldLoadTimer();
        Object server = new Object();

        assertFalse(timer.due(server, true, 0L));
        assertTrue(timer.due(server, true, WORLD_LOAD_DELAY_NANOS));
        assertFalse(timer.due(null, false, WORLD_LOAD_DELAY_NANOS));
        assertFalse(timer.due(server, true, WORLD_LOAD_DELAY_NANOS + 1L));
        assertFalse(timer.due(server, true, WORLD_LOAD_DELAY_NANOS * 2L));
        assertTrue(timer.due(server, true, WORLD_LOAD_DELAY_NANOS * 2L + 1L));
    }

    @Test
    public void disablingAndReenablingWorldLoadStartsANewDelay() {
        ClientEventHandler.WorldLoadTimer timer = new ClientEventHandler.WorldLoadTimer();
        Object server = new Object();

        assertFalse(timer.due(server, true, 0L));
        assertFalse(timer.due(server, false, WORLD_LOAD_DELAY_NANOS));
        assertFalse(timer.due(server, true, WORLD_LOAD_DELAY_NANOS + 1L));
        assertFalse(timer.due(server, true, WORLD_LOAD_DELAY_NANOS * 2L));
        assertTrue(timer.due(server, true, WORLD_LOAD_DELAY_NANOS * 2L + 1L));
    }

    @Test
    public void worldLoadDeadlineUsesNanoTimeWraparound() {
        ClientEventHandler.WorldLoadTimer timer = new ClientEventHandler.WorldLoadTimer();
        Object server = new Object();
        long start = Long.MAX_VALUE - 1L;
        long beforeDeadline = start + WORLD_LOAD_DELAY_NANOS - 1L;
        long deadline = start + WORLD_LOAD_DELAY_NANOS;

        assertFalse(timer.due(server, true, start));
        assertFalse(timer.due(server, true, beforeDeadline));
        assertTrue(timer.due(server, true, deadline));
    }

    @Test
    public void acceptingWorldLoadDoesNotMoveScheduledDeadline() {
        ClientEventHandler.AutomaticBackupTickPolicy policy =
            new ClientEventHandler.AutomaticBackupTickPolicy();
        RecordingRequester requester = new RecordingRequester();
        Object server = new Object();
        long scheduledInterval = TimeUnit.SECONDS.toNanos(30L);

        policy.tick(server, true, true, scheduledInterval, 0L, requester);
        policy.tick(server, true, true, scheduledInterval,
            WORLD_LOAD_DELAY_NANOS, requester);
        assertEquals(Arrays.asList(BackupTrigger.WORLD_LOAD), requester.triggers);

        policy.tick(server, true, true, scheduledInterval,
            scheduledInterval - 1L, requester);
        assertEquals(Arrays.asList(BackupTrigger.WORLD_LOAD), requester.triggers);
        policy.tick(server, true, true, scheduledInterval,
            scheduledInterval, requester);
        assertEquals(Arrays.asList(BackupTrigger.WORLD_LOAD, BackupTrigger.SCHEDULED),
            requester.triggers);
    }

    private static final class RecordingRequester
            implements ClientEventHandler.TickRequester {
        private boolean busy;
        private boolean accept = true;
        private boolean becomeBusyAfterRequest;
        private int requests;
        private int silentRequests;
        private Object server;
        private BackupTrigger trigger;
        private final List<BackupTrigger> triggers = new ArrayList<>();

        @Override public boolean isBusy() { return busy; }

        @Override public boolean request(Object server, BackupTrigger trigger) {
            requests++;
            this.server = server;
            this.trigger = trigger;
            triggers.add(trigger);
            if (becomeBusyAfterRequest) busy = true;
            return accept;
        }

        @Override public boolean tryRequestSilently(Object server,
                                                    BackupTrigger trigger) {
            silentRequests++;
            return request(server, trigger);
        }
    }

    @Test
    public void timerResetsForWorldIdentityAndOnlyFiresWhenDue() {
        ClientEventHandler.BackupTimer timer = new ClientEventHandler.BackupTimer();
        Object first = new Object();
        long interval = TimeUnit.MINUTES.toNanos(20);

        assertFalse(timer.due(first, true, interval, 10L));
        assertFalse(timer.due(first, true, interval, 10L + interval - 1L));
        assertTrue(timer.due(first, true, interval, 10L + interval));
        assertFalse(timer.due(first, true, interval, 10L + interval));

        Object second = new Object();
        assertFalse(timer.due(second, true, interval, 10L + interval));
        assertFalse(timer.due(second, true, interval, 10L + interval * 2L - 1L));
        assertTrue(timer.due(second, true, interval, 10L + interval * 2L));
    }

    @Test
    public void timerDoesNotExistOutsideEnabledLoadedWorld() {
        ClientEventHandler.BackupTimer timer = new ClientEventHandler.BackupTimer();
        Object server = new Object();

        assertFalse(timer.due(server, true, 100L, 0L));
        assertFalse(timer.due(null, true, 100L, 200L));
        assertFalse(timer.due(server, true, 100L, 250L));
        assertFalse(timer.due(server, false, 100L, 500L));
        assertFalse(timer.due(server, true, 100L, 550L));
        assertTrue(timer.due(server, true, 100L, 650L));
    }

    @Test
    public void changingIntervalRearmsFromChangeTime() {
        ClientEventHandler.BackupTimer timer = new ClientEventHandler.BackupTimer();
        Object server = new Object();

        assertFalse(timer.due(server, true, 100L, 0L));
        assertFalse(timer.due(server, true, 500L, 90L));
        assertFalse(timer.due(server, true, 500L, 100L));
        assertFalse(timer.due(server, true, 500L, 589L));
        assertTrue(timer.due(server, true, 500L, 590L));
    }

    @Test
    public void scheduledDeadlineUsesNanoTimeWraparound() {
        ClientEventHandler.BackupTimer timer = new ClientEventHandler.BackupTimer();
        Object server = new Object();
        long interval = TimeUnit.SECONDS.toNanos(10L);
        long start = Long.MAX_VALUE - 1L;

        assertFalse(timer.due(server, true, interval, start));
        assertFalse(timer.due(server, true, interval, start + interval - 1L));
        assertTrue(timer.due(server, true, interval, start + interval));
    }

    @Test
    public void restoreGuardBlocksWorldListInputAndOpeningOnlyWhileRestoreIsActive() {
        assertTrue(ClientEventHandler.RestoreUiGuard.blocks(true, true));
        assertFalse(ClientEventHandler.RestoreUiGuard.blocks(false, true));
        assertFalse(ClientEventHandler.RestoreUiGuard.blocks(true, false));
    }

    @Test
    public void backupTimerFreezesCountdownWhileGameIsPausedAndResumesWithRemainingTime() {
        ClientEventHandler.BackupTimer timer = new ClientEventHandler.BackupTimer();
        Object server = new Object();
        long interval = TimeUnit.SECONDS.toNanos(20L);
        long second = TimeUnit.SECONDS.toNanos(1L);

        assertFalse(timer.due(server, true, interval, 0L, false));
        assertFalse(timer.due(server, true, interval, 8L * second, false));
        // Game paused for 10 hours: countdown must not advance or fire.
        long pauseEnd = 8L * second + TimeUnit.HOURS.toNanos(10L);
        assertFalse(timer.due(server, true, interval, 8L * second + 1L, true));
        assertFalse(timer.due(server, true, interval, pauseEnd, true));
        // Unpaused: 12 seconds still remain.
        assertFalse(timer.due(server, true, interval, pauseEnd + 11L * second, false));
        assertFalse(timer.due(server, true, interval, pauseEnd + 12L * second - 1L, false));
        assertTrue(timer.due(server, true, interval, pauseEnd + 12L * second, false));
        assertFalse(timer.due(server, true, interval, pauseEnd + 12L * second, false));
    }

    @Test
    public void automaticPolicyDoesNotFireScheduledOrWorldLoadWhilePaused() {
        ClientEventHandler.AutomaticBackupTickPolicy policy =
            new ClientEventHandler.AutomaticBackupTickPolicy();
        RecordingRequester requester = new RecordingRequester();
        Object server = new Object();
        long interval = TimeUnit.SECONDS.toNanos(15L);

        policy.tick(server, true, true, interval, 0L, false, requester);
        policy.tick(server, true, true, interval, TimeUnit.HOURS.toNanos(5L), true, requester);
        assertEquals(0, requester.requests);

        policy.tick(server, true, true, interval,
            TimeUnit.HOURS.toNanos(5L) + interval - 1L, false, requester);
        assertEquals(Arrays.asList(BackupTrigger.WORLD_LOAD), requester.triggers);

        policy.tick(server, true, true, interval,
            TimeUnit.HOURS.toNanos(5L) + interval, false, requester);
        assertEquals(Arrays.asList(BackupTrigger.WORLD_LOAD, BackupTrigger.SCHEDULED),
            requester.triggers);
    }

    @Test
    public void backupTimerExposesReadOnlyRemainingNanosWhilePausedWithoutMutatingState() {
        ClientEventHandler.AutomaticBackupTickPolicy policy =
            new ClientEventHandler.AutomaticBackupTickPolicy();
        RecordingRequester requester = new RecordingRequester();
        Object server = new Object();
        long interval = TimeUnit.SECONDS.toNanos(20L);
        long second = TimeUnit.SECONDS.toNanos(1L);

        assertEquals(-1L, policy.remainingScheduledNanos(server, true));
        policy.tick(server, false, true, interval, 0L, false, requester);
        assertEquals(20L * second, policy.remainingScheduledNanos(server, true));

        policy.tick(server, false, true, interval, 8L * second, false, requester);
        assertEquals(12L * second, policy.remainingScheduledNanos(server, true));

        // Paused ticks and repeated read-only queries must not advance or reset remainingNanos.
        policy.tick(server, false, true, interval, 100L * second, true, requester);
        assertEquals(12L * second, policy.remainingScheduledNanos(server, true));
        assertEquals(12L * second, policy.remainingScheduledNanos(server, true));
        assertEquals(-1L, policy.remainingScheduledNanos(server, false));
        assertEquals(-1L, policy.remainingScheduledNanos(new Object(), true));
        assertEquals(-1L, policy.remainingScheduledNanos(null, true));

        // Resuming after read-only queries fires at exact 12s remaining mark.
        policy.tick(server, false, true, interval, 112L * second - 1L, false, requester);
        assertEquals(0, requester.requests);
        policy.tick(server, false, true, interval, 112L * second, false, requester);
        assertEquals(1, requester.requests);
    }

    @Test
    public void transientNullPlayerOnSameServerPreservesDimensionTrackerAndIdleScreenDoesNotBlockAfk() {
        assertFalse("Same server with transient null world/player during portal load must NOT reset trackers",
            ClientEventHandler.shouldResetSessionTrackers(new Object()));
        assertTrue("Disconnect (server == null) must reset trackers",
            ClientEventHandler.shouldResetSessionTrackers(null));

        assertFalse("Idle player with chat/inventory open must not be treated as actively interacting",
            ClientEventHandler.isPlayerActivelyInteracting(false, false));
        assertTrue(ClientEventHandler.isPlayerActivelyInteracting(true, false));
        assertTrue(ClientEventHandler.isPlayerActivelyInteracting(false, true));
    }
}
