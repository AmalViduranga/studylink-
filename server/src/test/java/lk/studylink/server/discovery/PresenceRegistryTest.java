package lk.studylink.server.discovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import lk.studylink.server.rooms.RoomSessionRegistry;
import lk.studylink.shared.config.StudyLinkConfig;
import lk.studylink.shared.model.BindingInvalidationListener;
import lk.studylink.shared.model.MembershipView;
import lk.studylink.shared.model.PresenceEntry;
import lk.studylink.shared.model.RoomBinding;
import lk.studylink.shared.model.SessionInfo;
import org.junit.jupiter.api.Test;

class PresenceRegistryTest {

    @Test
    void t03FakeClockLeaseExpiryAndRecovery() {
        AtomicLong fakeClockNanos = new AtomicLong(1_000_000_000L);
        StubMembership membership = new StubMembership();
        RoomBinding amalBinding = membership.put("s-1", "Amal", "netprog", 1L);
        RoomBinding kasunBinding = membership.put("s-2", "Kasun", "netprog", 1L);
        RoomBinding priyaBinding = membership.put("s-3", "Priya", "revision", 1L);

        PresenceRegistry registry = new PresenceRegistry(
                membership,
                membership::findSession,
                10_000L,
                fakeClockNanos::get
        );

        assertTrue(registry.recordHeartbeat(amalBinding, 1L).isPresent());
        assertTrue(registry.recordHeartbeat(kasunBinding, 1L).isPresent());
        assertTrue(registry.recordHeartbeat(priyaBinding, 1L).isPresent());

        assertEquals(
                List.of(new PresenceEntry("Amal"), new PresenceEntry("Kasun")),
                registry.listRoomPresence("netprog")
        );

        // Advance 9,000 ms: Amal renews, Kasun stays silent
        fakeClockNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(9_000L));
        assertTrue(registry.recordHeartbeat(amalBinding, 2L).isPresent());

        // Advance another 1,500 ms (total 10,500 ms since Kasun's last heartbeat > 10,000 ms lease)
        fakeClockNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(1_500L));
        assertEquals(
                List.of(new PresenceEntry("Amal")),
                registry.listRoomPresence("netprog")
        );

        // Kasun resumes heartbeats -> returns to roster
        assertTrue(registry.recordHeartbeat(kasunBinding, 2L).isPresent());
        assertEquals(
                List.of(new PresenceEntry("Amal"), new PresenceEntry("Kasun")),
                registry.listRoomPresence("netprog")
        );
    }

    @Test
    void rejectsStaleBindingAndOutOfOrderSequence() {
        AtomicLong fakeClockNanos = new AtomicLong(1_000_000_000L);
        StubMembership membership = new StubMembership();
        RoomBinding rev1 = membership.put("s-1", "Amal", "netprog", 1L);

        PresenceRegistry registry = new PresenceRegistry(
                membership,
                membership::findSession,
                10_000L,
                fakeClockNanos::get
        );

        assertTrue(registry.recordHeartbeat(rev1, 5L).isPresent());
        // Lower or equal sequence must be ignored
        assertTrue(registry.recordHeartbeat(rev1, 4L).isEmpty());
        assertTrue(registry.recordHeartbeat(rev1, 5L).isEmpty());

        // Switch Amal to revision 2 -> rev1 is now stale and must be rejected
        RoomBinding rev2 = membership.put("s-1", "Amal", "revision", 2L);
        assertTrue(registry.recordHeartbeat(rev1, 6L).isEmpty());
        assertTrue(registry.listRoomPresence("netprog").isEmpty());

        assertTrue(registry.recordHeartbeat(rev2, 1L).isPresent());
        assertEquals(List.of(new PresenceEntry("Amal")), registry.listRoomPresence("revision"));
    }

    @Test
    void delayedStaleHeartbeatAfterRoomSwitchDoesNotEvictCurrentRoomPresence() throws Exception {
        AtomicLong fakeClockNanos = new AtomicLong(1_000_000_000L);
        RoomSessionRegistry roomRegistry = new RoomSessionRegistry(StudyLinkConfig.srsDefaults());
        PresenceRegistry presence = new PresenceRegistry(
                roomRegistry,
                roomRegistry::findSession,
                10_000L,
                fakeClockNanos::get
        );
        roomRegistry.addInvalidationListener(presence::evictBinding);

        SessionInfo amal = roomRegistry.registerSession("Amal");
        SessionInfo priya = roomRegistry.registerSession("Priya");

        // 1. Amal joins netprog and establishes presence; Priya is in revision
        RoomBinding amalNetprog = roomRegistry.joinRoom(amal.sessionId(), "netprog");
        RoomBinding priyaRevision = roomRegistry.joinRoom(priya.sessionId(), "revision");
        assertTrue(presence.recordHeartbeat(amalNetprog, 1L).isPresent());
        assertTrue(presence.recordHeartbeat(priyaRevision, 1L).isPresent());

        // 2. Amal switches to revision and establishes presence in revision
        RoomBinding amalRevision = roomRegistry.joinRoom(amal.sessionId(), "revision");
        Optional<List<PresenceEntry>> amalRevRoster = presence.recordHeartbeat(amalRevision, 2L);
        assertTrue(amalRevRoster.isPresent());
        assertEquals(
                List.of(new PresenceEntry("Amal"), new PresenceEntry("Priya")),
                amalRevRoster.get()
        );

        // Observer Priya in revision sees Amal
        Optional<List<PresenceEntry>> priyaRosterBefore = presence.recordHeartbeat(priyaRevision, 2L);
        assertTrue(priyaRosterBefore.isPresent());
        assertEquals(
                List.of(new PresenceEntry("Amal"), new PresenceEntry("Priya")),
                priyaRosterBefore.get()
        );

        // 3. Delayed UDP heartbeat from Amal's old netprog binding arrives -> must be ignored
        assertTrue(presence.recordHeartbeat(amalNetprog, 3L).isEmpty());

        // 4. Immediately, before any further valid heartbeat from Amal, observer still sees Amal in revision
        //    and Amal is absent from netprog
        Optional<List<PresenceEntry>> priyaRosterAfter = presence.recordHeartbeat(priyaRevision, 3L);
        assertTrue(priyaRosterAfter.isPresent());
        assertEquals(
                List.of(new PresenceEntry("Amal"), new PresenceEntry("Priya")),
                priyaRosterAfter.get()
        );
        assertEquals(
                List.of(new PresenceEntry("Amal"), new PresenceEntry("Priya")),
                presence.listRoomPresence("revision")
        );
        assertTrue(presence.listRoomPresence("netprog").isEmpty());

        // 5. A late invalidation callback for the old binding also cannot remove the newer lease
        presence.evictBinding(amalNetprog);
        assertEquals(
                List.of(new PresenceEntry("Amal"), new PresenceEntry("Priya")),
                presence.listRoomPresence("revision")
        );

        // 6. Leaving or closing the session still cleans up the active revision lease immediately
        roomRegistry.leaveRoom(amal.sessionId());
        assertEquals(List.of(new PresenceEntry("Priya")), presence.listRoomPresence("revision"));
        roomRegistry.closeSession(priya.sessionId());
        assertTrue(presence.listRoomPresence("revision").isEmpty());
    }

    /**
     * Stub MembershipView for isolated unit testing of PresenceRegistry without RoomControlServer.
     */
    private static final class StubMembership implements MembershipView {
        private final Map<String, RoomBinding> currentBindings = new HashMap<>();
        private final Map<String, SessionInfo> sessions = new HashMap<>();

        RoomBinding put(String sessionId, String name, String roomId, long rev) {
            RoomBinding binding = new RoomBinding(sessionId, roomId, rev);
            currentBindings.put(sessionId, binding);
            sessions.put(sessionId, new SessionInfo(sessionId, name));
            return binding;
        }

        Optional<SessionInfo> findSession(String sessionId) {
            return Optional.ofNullable(sessions.get(sessionId));
        }

        @Override
        public boolean isCurrent(RoomBinding binding) {
            return binding != null && binding.equals(currentBindings.get(binding.sessionId()));
        }

        @Override
        public <T, E extends Exception> Optional<T> executeIfCurrent(
                RoomBinding binding,
                GuardedAction<T, E> action
        ) throws E {
            return isCurrent(binding) ? Optional.of(action.execute()) : Optional.empty();
        }

        @Override
        public void addInvalidationListener(BindingInvalidationListener listener) {
        }

        @Override
        public void removeInvalidationListener(BindingInvalidationListener listener) {
        }
    }
}
