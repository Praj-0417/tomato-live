package com.tomato.live.location;

import com.tomato.live.rider.RiderPresence;
import com.tomato.live.rider.RiderRepository;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Marks riders whose last location ping is more than 60 s old offline. One Lua script
 * finds them on the last-seen ZSET and removes them from it and from the GEO set (so
 * dispatch stops seeing them), then one batched UPDATE flips their status in Postgres.
 * Only location pings count as "not silent"; polling offers does not (ADR 0007). Idempotent, so running it on every
 * instance is harmless. Dispatch also re-checks last-seen itself, so a rider is never
 * offered work in the gap between two sweeps.
 */
@Component
public class OfflineSweeper {

    private static final Logger log = LoggerFactory.getLogger(OfflineSweeper.class);

    private static final int BATCH = 500;

    private final RiderPresence presence;
    private final RiderRepository riders;
    private final long offlineAfterMillis;

    public OfflineSweeper(RiderPresence presence, RiderRepository riders,
                          @Value("${app.location.offline-after-seconds:60}") long offlineAfterSeconds) {
        this.presence = presence;
        this.riders = riders;
        this.offlineAfterMillis = offlineAfterSeconds * 1000;
    }

    @Scheduled(fixedDelayString = "${app.location.sweep-interval-ms:5000}")
    public void sweep() {
        try {
            int total = 0;
            List<String> silent;
            do {
                Instant sweptAt = Instant.now();
                silent = presence.removeSilent(sweptAt.toEpochMilli() - offlineAfterMillis, BATCH);
                if (!silent.isEmpty()) {
                    total += riders.markOffline(silent.stream().map(UUID::fromString).collect(Collectors.toSet()), sweptAt);
                }
            } while (silent.size() == BATCH);
            if (total > 0) {
                log.info("Marked {} silent riders offline", total);
            }
        } catch (RuntimeException e) {
            log.warn("Offline sweep failed", e);
        }
    }
}
