package com.tomato.live.dispatch;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param radiiKm            search radii tried in order (stepwise expansion)
 * @param searchLimit        max riders returned per GEOSEARCH (large enough that busy riders near the
 *                           restaurant cannot hide free riders a little further out)
 * @param offerTtlSeconds    how long a rider has to accept (brief: 30 s)
 * @param pollIntervalMs     worker poll interval
 * @param batchSize          jobs claimed per poll
 * @param leaseSeconds       how long a claimed job is owned before another worker may take it
 * @param retryDelaySeconds  first wait before searching again when nobody is available or the search
 *                           failed; doubles per attempt up to {@code maxRetryDelaySeconds}, with jitter. A rider coming online wakes
 *                           waiting jobs at once, so the backoff never delays a real match
 * @param maxRetryDelaySeconds cap of that backoff
 * @param offlineAfterSeconds rider counts as offline after this much silence
 */
@ConfigurationProperties(prefix = "app.dispatch")
public record DispatchProperties(List<Double> radiiKm, int searchLimit, int offerTtlSeconds, long pollIntervalMs,
                                 int batchSize, int leaseSeconds, double retryDelaySeconds, double maxRetryDelaySeconds,
                                 int offlineAfterSeconds) {

    public DispatchProperties {
        radiiKm = radiiKm == null || radiiKm.isEmpty() ? List.of(1.0, 2.0, 4.0, 8.0) : List.copyOf(radiiKm);
        searchLimit = searchLimit <= 0 ? 500 : searchLimit;
        offerTtlSeconds = offerTtlSeconds <= 0 ? 30 : offerTtlSeconds;
        pollIntervalMs = pollIntervalMs <= 0 ? 250 : pollIntervalMs;
        batchSize = batchSize <= 0 ? 20 : batchSize;
        leaseSeconds = leaseSeconds <= 0 ? 15 : leaseSeconds;
        retryDelaySeconds = retryDelaySeconds <= 0 ? 2 : retryDelaySeconds;
        maxRetryDelaySeconds = maxRetryDelaySeconds <= 0 ? 15 : Math.max(maxRetryDelaySeconds, retryDelaySeconds);
        offlineAfterSeconds = offlineAfterSeconds <= 0 ? 60 : offlineAfterSeconds;
    }

    /**
     * Wait before a job searches again, after "no rider available" or an error (Redis
     * unreachable, a database blip): the exponential curve below with "equal jitter", a random
     * point between half and all of it. Many orders that wait together then spread their retries
     * out instead of all hitting a recovering store in the same instant, and the cap keeps them
     * moving within {@code maxRetryDelaySeconds}. A rider coming online wakes both kinds at once.
     *
     * @param random a number in [0, 1), from the caller so tests can pin it
     */
    public double backoffSeconds(int attempts, double random) {
        double full = backoffCeilingSeconds(attempts);
        return full / 2 + random * full / 2;
    }

    /** The exponential curve before jitter: retry, 2×, 4×, 8×, 16×, capped. */
    public double backoffCeilingSeconds(int attempts) {
        int doublings = Math.max(0, Math.min(attempts - 1, 4));
        return Math.min(retryDelaySeconds * (1 << doublings), maxRetryDelaySeconds);
    }
}
