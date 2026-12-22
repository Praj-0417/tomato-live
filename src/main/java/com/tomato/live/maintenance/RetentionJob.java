package com.tomato.live.maintenance;

import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Nightly cleanup so the live link can run for weeks on a small disk. Deletes only rows
 * nothing reads any more: old idempotency keys, closed dispatch jobs, and offers that were
 * never accepted. Orders, their timelines, accepted offers and payment events (the audit
 * trail) are kept. Each statement is idempotent, so every instance may run it.
 */
@Component
public class RetentionJob {

    private static final Logger log = LoggerFactory.getLogger(RetentionJob.class);

    private final JdbcTemplate jdbc;
    private final Duration idempotencyKeys;
    private final Duration closedJobs;
    private final Duration deadOffers;

    public RetentionJob(JdbcTemplate jdbc,
                        @Value("${app.retention.idempotency-keys:7d}") Duration idempotencyKeys,
                        @Value("${app.retention.closed-jobs:1d}") Duration closedJobs,
                        @Value("${app.retention.dead-offers:7d}") Duration deadOffers) {
        this.jdbc = jdbc;
        this.idempotencyKeys = idempotencyKeys;
        this.closedJobs = closedJobs;
        this.deadOffers = deadOffers;
    }

    /** 03:30 IST, the quietest hour for food delivery. */
    @Scheduled(cron = "${app.retention.cron:0 30 3 * * *}", zone = "Asia/Kolkata")
    public void run() {
        try {
            int keys = jdbc.update("DELETE FROM idempotency_keys WHERE created_at < now() - make_interval(secs => ?)",
                    idempotencyKeys.toSeconds());
            int jobs = jdbc.update("""
                    DELETE FROM dispatch_jobs WHERE status IN ('DONE', 'CANCELLED')
                    AND updated_at < now() - make_interval(secs => ?)""", closedJobs.toSeconds());
            int offers = jdbc.update("""
                    DELETE FROM offers WHERE status IN ('EXPIRED', 'REJECTED', 'CANCELLED')
                    AND created_at < now() - make_interval(secs => ?)""", deadOffers.toSeconds());
            log.info("Retention: deleted {} idempotency keys, {} closed dispatch jobs, {} dead offers", keys, jobs, offers);
        } catch (RuntimeException e) {
            log.warn("Retention job failed", e);
        }
    }
}
