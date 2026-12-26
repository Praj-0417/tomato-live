package com.tomato.live.dispatch;

import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Consumer side of the dispatch queue. Runs on a scheduler thread, never inside an
 * HTTP request. Each poll claims a small batch (short transaction, SKIP LOCKED) and
 * then processes each job in its own transaction, so one slow or failing job never
 * blocks the others and a crash only delays jobs until their lease expires.
 */
@Component
public class DispatchWorker {

    private static final Logger log = LoggerFactory.getLogger(DispatchWorker.class);

    private final DispatchJobRepository jobs;
    private final DispatchService dispatch;
    private final OfferRepository offers;
    private final DispatchProperties props;
    private final TransactionTemplate tx;

    public DispatchWorker(DispatchJobRepository jobs, DispatchService dispatch, OfferRepository offers,
                          DispatchProperties props, TransactionTemplate tx) {
        this.jobs = jobs;
        this.dispatch = dispatch;
        this.offers = offers;
        this.props = props;
        this.tx = tx;
    }

    @Scheduled(fixedDelayString = "${app.dispatch.poll-interval-ms:250}")
    public void poll() {
        List<DispatchJobRepository.Job> claimed;
        try {
            claimed = tx.execute(s -> jobs.claimDue(props.batchSize(), props.leaseSeconds()));
        } catch (RuntimeException e) {
            log.warn("Could not claim dispatch jobs", e);
            return;
        }
        if (claimed == null) {
            return;
        }
        for (DispatchJobRepository.Job job : claimed) {
            try {
                dispatch.process(job);
            } catch (RuntimeException e) {
                log.warn("Dispatch job {} for order {} failed", job.id(), job.orderId(), e);
                try {
                    double delay = props.backoffSeconds(job.attempts(), ThreadLocalRandom.current().nextDouble());
                    jobs.rescheduleInSeconds(job.id(), delay, truncate(DispatchJobRepository.ERROR_PREFIX + e));
                } catch (RuntimeException ignored) {
                    // lease expiry will hand it to another poll
                }
            }
        }
    }

    /**
     * Cleanup only: flips lapsed PENDING offers to EXPIRED so rider offer lists and
     * metrics are accurate. The real guard is "expires_at > now()" inside accept.
     */
    @Scheduled(fixedDelayString = "${app.dispatch.expiry-sweep-ms:1000}")
    public void expireOffers() {
        try {
            List<UUID> orderIds = tx.execute(s -> offers.expireDue(500));
            if (orderIds != null) {
                orderIds.forEach(jobs::wakeNow);
            }
        } catch (RuntimeException e) {
            log.warn("Offer expiry sweep failed", e);
        }
    }

    private static String truncate(String s) {
        return s.length() > 500 ? s.substring(0, 500) : s;
    }
}
