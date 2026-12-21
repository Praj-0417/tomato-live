package com.tomato.live.dispatch;

import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Strategy for choosing which rider gets the next offer. The default is
 * {@link NearestRiderStrategy}; surge- or batching-aware strategies plug in here
 * without touching the worker or the safety guarantees (those live in SQL).
 */
public interface RiderSelectionStrategy {

    record Candidate(UUID riderId, double distanceMeters) {
    }

    /** Candidates in preference order. The worker tries them in order under a row lock. */
    List<Candidate> rank(double pickupLat, double pickupLng, Set<UUID> alreadyTried);
}
