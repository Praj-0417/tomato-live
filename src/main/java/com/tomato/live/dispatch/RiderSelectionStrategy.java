package com.tomato.live.dispatch;

import com.tomato.live.order.OrderRow;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Strategy for choosing which rider gets the next offer. The live one is
 * {@link SurgeAwareStrategy} (nearest riders, plus batching, tuned by local surge);
 * {@link NearestRiderStrategy} supplies its candidates. Safety does not depend on the
 * strategy: the worker locks each candidate and the SQL guards decide.
 */
public interface RiderSelectionStrategy {

    enum Kind { SOLO, BATCH }

    /**
     * @param distanceMeters rider → restaurant
     * @param kind           SOLO, or BATCH when the rider would carry this order with another
     * @param batchedWith    the order it would be batched with (BATCH only)
     * @param costMeters     extra metres driven to serve this order; lower is better
     */
    record Candidate(UUID riderId, double distanceMeters, Kind kind, UUID batchedWith, double costMeters) {
        public Candidate(UUID riderId, double distanceMeters) {
            this(riderId, distanceMeters, Kind.SOLO, null, distanceMeters);
        }
    }

    /** The ranked candidates and the surge level they were chosen under. */
    record Ranking(List<Candidate> candidates, SurgeMonitor.Snapshot surge) {
    }

    /** Candidates in preference order. The worker tries them in order under a row lock. */
    Ranking rank(OrderRow order, Set<UUID> alreadyTried);
}
