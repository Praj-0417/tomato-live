package com.tomato.live.dispatch;

import com.tomato.live.rider.RiderRepository;
import com.tomato.live.common.Json;
import com.tomato.live.order.OrderRepository;
import com.tomato.live.order.OrderRow;
import com.tomato.live.order.OrderStatus;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Processes one claimed dispatch job: offer the order to the next rider, or wait.
 *
 * <p>Lock order is offers → order → rider, the same as the accept transaction, so
 * the worker and an accepting rider can never deadlock each other. Correctness does
 * not depend on this code being single-instance: the order row lock serialises
 * workers per order, the rider row lock serialises capacity checks per rider, and the
 * partial unique index {@code offers_one_pending_per_order} rejects a second live
 * offer even if all of that were bypassed.
 */
@Service
public class DispatchService {

    private static final Logger log = LoggerFactory.getLogger(DispatchService.class);

    public enum Outcome { OFFERED, WAITING_ON_OFFER, NO_RIDER, CLOSED }

    private final DispatchJobRepository jobs;
    private final OfferRepository offers;
    private final OrderRepository orders;
    private final RiderRepository riders;
    private final RiderSelectionStrategy strategy;
    private final DispatchProperties props;
    private final TransactionTemplate tx;
    private final Json json;

    public DispatchService(DispatchJobRepository jobs, OfferRepository offers, OrderRepository orders,
                           RiderRepository riders, RiderSelectionStrategy strategy, DispatchProperties props,
                           TransactionTemplate tx, Json json) {
        this.jobs = jobs;
        this.offers = offers;
        this.orders = orders;
        this.riders = riders;
        this.strategy = strategy;
        this.props = props;
        this.tx = tx;
        this.json = json;
    }

    public Outcome process(DispatchJobRepository.Job job) {
        MDC.put("order_id", job.orderId().toString());
        try {
            return tx.execute(s -> processInTx(job));
        } finally {
            MDC.remove("order_id");
            MDC.remove("rider_id");
            MDC.remove("offer_id");
        }
    }

    private Outcome processInTx(DispatchJobRepository.Job job) {
        UUID orderId = job.orderId();
        offers.expireDueForOrder(orderId);                                   // 1. offers
        Optional<OrderRow> maybe = orders.findForUpdate(orderId);            // 2. order (locked)
        // re-check the job under the order lock: it may have been closed after we claimed it
        if (maybe.isEmpty() || maybe.get().status() != OrderStatus.READY || maybe.get().riderId() != null
                || !jobs.isOpen(job.id())) {
            jobs.complete(job.id());
            return Outcome.CLOSED;
        }
        OrderRow order = maybe.get();

        Optional<OffsetDateTime> live = offers.livePendingExpiry(orderId);
        if (live.isPresent()) {
            jobs.reschedule(job.id(), live.get(), "waiting for rider response");
            return Outcome.WAITING_ON_OFFER;
        }

        var ranking = strategy.rank(order, offers.ridersTried(orderId));
        String surgeLevel = ranking.surge().level().name();
        for (RiderSelectionStrategy.Candidate c : ranking.candidates()) {
            RiderRepository.Load load = riders.tryLockAndLoad(c.riderId()).orElse(null); // 3. rider (locked)
            if (load == null || !load.hasFreeSlot()) {
                continue;
            }
            UUID offerId = UUID.randomUUID();
            try {
                offers.insert(offerId, orderId, c.riderId(), c.distanceMeters(), props.offerTtlSeconds(),
                        c.kind().name(), c.batchedWith(), surgeLevel);
            } catch (DuplicateKeyException e) {
                // another worker already has a live offer out; just wait for it
                jobs.rescheduleInSeconds(job.id(), 1, "concurrent offer");
                return Outcome.WAITING_ON_OFFER;
            }
            OffsetDateTime expiry = offers.livePendingExpiry(orderId).orElse(OffsetDateTime.now().plusSeconds(props.offerTtlSeconds()));
            jobs.reschedule(job.id(), expiry, null);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("offer_id", offerId);
            data.put("rider_id", c.riderId());
            data.put("distance_m", Math.round(c.distanceMeters()));
            data.put("expires_in_s", props.offerTtlSeconds());
            data.put("kind", c.kind().name());
            if (c.batchedWith() != null) {
                data.put("batched_with", c.batchedWith());
            }
            data.put("surge", surgeLevel);
            data.put("surge_ratio", ranking.surge().ratio());
            orders.addEvent(orderId, "OFFER_CREATED", null, null, null, "SYSTEM", json.write(data));
            MDC.put("rider_id", c.riderId().toString());
            MDC.put("offer_id", offerId.toString());
            log.info("Offered order {} to rider {} at {} m ({}, surge {})", orderId, c.riderId(),
                    Math.round(c.distanceMeters()), c.kind(), surgeLevel);
            return Outcome.OFFERED;
        }

        // Nobody free. Record it on the timeline (first time, then every ~10 tries) for ops and AI support.
        if (job.attempts() == 1 || job.attempts() % 10 == 0) {
            orders.addEvent(orderId, "NO_RIDER_AVAILABLE", null, null, null, "SYSTEM",
                    json.write(Map.of("attempt", job.attempts(), "max_radius_km",
                            props.radiiKm().get(props.radiiKm().size() - 1))));
        }
        jobs.rescheduleInSeconds(job.id(),
                props.backoffSeconds(job.attempts(), java.util.concurrent.ThreadLocalRandom.current().nextDouble()),
                "no rider available");
        return Outcome.NO_RIDER;
    }
}
