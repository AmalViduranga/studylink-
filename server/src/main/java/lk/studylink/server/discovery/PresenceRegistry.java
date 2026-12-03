package lk.studylink.server.discovery;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.LongSupplier;
import lk.studylink.shared.model.MembershipView;
import lk.studylink.shared.model.PresenceEntry;
import lk.studylink.shared.model.RoomBinding;
import lk.studylink.shared.model.SessionInfo;

/**
 * In-memory unicast presence lease registry for Member 2 (SRS Sections 5.2, 6.4, F05, Q07, T03).
 *
 * <p>Tracks the most recent monotonic heartbeat timestamp ({@code System.nanoTime()}) and sequence
 * number per active {@code sessionId}. Authoritative membership and display names are always
 * consulted from Member 1's {@link MembershipView} and session lookup; UDP presence never grants
 * room access or maintains a duplicate membership authority.
 */
public final class PresenceRegistry {

    private final ReentrantLock lock = new ReentrantLock();
    private final MembershipView membershipView;
    private final Function<String, Optional<SessionInfo>> sessionLookup;
    private final LongSupplier nanoClock;
    private final long leaseDurationNanos;
    private final Map<String, Lease> leasesBySessionId = new HashMap<>();

    public PresenceRegistry(
            MembershipView membershipView,
            Function<String, Optional<SessionInfo>> sessionLookup,
            long leaseDurationMs
    ) {
        this(membershipView, sessionLookup, leaseDurationMs, System::nanoTime);
    }

    public PresenceRegistry(
            MembershipView membershipView,
            Function<String, Optional<SessionInfo>> sessionLookup,
            long leaseDurationMs,
            LongSupplier nanoClock
    ) {
        this.membershipView = Objects.requireNonNull(membershipView, "membershipView must not be null");
        this.sessionLookup = Objects.requireNonNull(sessionLookup, "sessionLookup must not be null");
        this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock must not be null");
        if (leaseDurationMs < 1L) {
            throw new IllegalArgumentException("leaseDurationMs must be >= 1, found " + leaseDurationMs);
        }
        this.leaseDurationNanos = TimeUnit.MILLISECONDS.toNanos(leaseDurationMs);
    }

    /**
     * Validates {@code binding} against M1's {@link MembershipView}, renews the session's presence
     * lease if {@code seq} is strictly newer (or the binding changed), sweeps expired leases, and
     * returns the current room roster.
     *
     * @return current room roster if {@code binding} is valid and {@code seq} was accepted;
     *         {@link Optional#empty()} if {@code binding} is stale/unknown or {@code seq} is out-of-order
     */
    public Optional<List<PresenceEntry>> recordHeartbeat(RoomBinding binding, long seq) {
        if (binding == null || seq < 1L) {
            return Optional.empty();
        }
        if (!membershipView.isCurrent(binding)) {
            evictBinding(binding);
            return Optional.empty();
        }
        Optional<SessionInfo> sessionInfo = sessionLookup.apply(binding.sessionId());
        if (sessionInfo.isEmpty()) {
            evictBinding(binding);
            return Optional.empty();
        }

        long now = nanoClock.getAsLong();
        lock.lock();
        try {
            sweepExpiredLocked(now);
            if (!membershipView.isCurrent(binding)) {
                evictBindingLocked(binding);
                return Optional.empty();
            }

            Lease existing = leasesBySessionId.get(binding.sessionId());
            if (existing != null) {
                if (existing.binding.equals(binding) && seq <= existing.lastSeq) {
                    return Optional.empty();
                }
                if (existing.binding.revision() > binding.revision()) {
                    return Optional.empty();
                }
            }

            leasesBySessionId.put(
                    binding.sessionId(),
                    new Lease(binding, sessionInfo.get().displayName(), now, seq)
            );
            return Optional.of(rosterForRoomLocked(binding.roomId(), now));
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns the current non-expired online members for {@code roomId} whose M1 binding is still active.
     */
    public List<PresenceEntry> listRoomPresence(String roomId) {
        if (roomId == null || roomId.isBlank()) {
            return List.of();
        }
        String normalizedRoom = roomId.trim();
        long now = nanoClock.getAsLong();
        lock.lock();
        try {
            sweepExpiredLocked(now);
            return rosterForRoomLocked(normalizedRoom, now);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Removes any lease matching an invalidated {@link RoomBinding} when M1 signals a room switch,
     * leave, or session close.
     */
    public void evictBinding(RoomBinding invalidatedBinding) {
        if (invalidatedBinding == null) {
            return;
        }
        lock.lock();
        try {
            evictBindingLocked(invalidatedBinding);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Removes all expired leases based on {@code nanoClock}.
     */
    public int sweepExpired() {
        long now = nanoClock.getAsLong();
        lock.lock();
        try {
            return sweepExpiredLocked(now);
        } finally {
            lock.unlock();
        }
    }

    private void evictBindingLocked(RoomBinding invalidatedBinding) {
        Lease existing = leasesBySessionId.get(invalidatedBinding.sessionId());
        if (existing != null && existing.binding.equals(invalidatedBinding)) {
            leasesBySessionId.remove(invalidatedBinding.sessionId());
        }
    }

    private int sweepExpiredLocked(long nowNanos) {
        int removed = 0;
        Iterator<Map.Entry<String, Lease>> it = leasesBySessionId.entrySet().iterator();
        while (it.hasNext()) {
            Lease lease = it.next().getValue();
            if (isExpired(lease, nowNanos) || !membershipView.isCurrent(lease.binding)) {
                it.remove();
                removed++;
            }
        }
        return removed;
    }

    private List<PresenceEntry> rosterForRoomLocked(String roomId, long nowNanos) {
        List<PresenceEntry> members = new ArrayList<>();
        for (Lease lease : leasesBySessionId.values()) {
            if (!isExpired(lease, nowNanos)
                    && lease.binding.roomId().equals(roomId)
                    && membershipView.isCurrent(lease.binding)) {
                members.add(new PresenceEntry(lease.displayName));
            }
        }
        members.sort(Comparator.comparing(PresenceEntry::displayName, String.CASE_INSENSITIVE_ORDER));
        return List.copyOf(members);
    }

    private boolean isExpired(Lease lease, long nowNanos) {
        return (nowNanos - lease.lastSeenNanos) > leaseDurationNanos;
    }

    private record Lease(RoomBinding binding, String displayName, long lastSeenNanos, long lastSeq) {
    }
}
