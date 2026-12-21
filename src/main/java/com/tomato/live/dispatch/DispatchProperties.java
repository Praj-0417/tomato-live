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
 * @param retryDelaySeconds  wait before searching again when nobody is available
 * @param offlineAfterSeconds rider counts as offline after this much silence
 */
@ConfigurationProperties(prefix = "app.dispatch")
public record DispatchProperties(List<Double> radiiKm, int searchLimit, int offerTtlSeconds, long pollIntervalMs,
                                 int batchSize, int leaseSeconds, double retryDelaySeconds, int offlineAfterSeconds) {

    public DispatchProperties {
        radiiKm = radiiKm == null || radiiKm.isEmpty() ? List.of(1.0, 2.0, 4.0, 8.0) : List.copyOf(radiiKm);
        searchLimit = searchLimit <= 0 ? 500 : searchLimit;
        offerTtlSeconds = offerTtlSeconds <= 0 ? 30 : offerTtlSeconds;
        pollIntervalMs = pollIntervalMs <= 0 ? 250 : pollIntervalMs;
        batchSize = batchSize <= 0 ? 20 : batchSize;
        leaseSeconds = leaseSeconds <= 0 ? 15 : leaseSeconds;
        retryDelaySeconds = retryDelaySeconds <= 0 ? 2 : retryDelaySeconds;
        offlineAfterSeconds = offlineAfterSeconds <= 0 ? 60 : offlineAfterSeconds;
    }
}
