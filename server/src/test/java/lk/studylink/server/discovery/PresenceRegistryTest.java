package lk.studylink.server.discovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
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
