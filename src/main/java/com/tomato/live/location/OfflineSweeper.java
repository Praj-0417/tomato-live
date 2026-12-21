package com.tomato.live.location;

import com.tomato.live.dispatch.RiderRepository;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Marks riders silent for more than 60 s offline: one ZRANGEBYSCORE on the last-seen
 * ZSET finds them, they leave the GEO set (so dispatch stops seeing them) and one
 * batched UPDATE flips their status in Postgres. Idempotent, so running it on every
 * instance is harmless. Dispatch also re-checks last-seen itself, so a rider is never
 * offered work in the gap between two sweeps.
 */
@Component
public class OfflineSweeper {

    private static final Logger log = LoggerFactory.getLogger(OfflineSweeper.class);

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
            Set<String> silent;
            do {
                silent = presence.silentSince(System.currentTimeMillis() - offlineAfterMillis, 500);
                if (silent == null || silent.isEmpty()) {
                    break;
                }
                presence.removeOnline(silent);
                total += riders.markOffline(silent.stream().map(UUID::fromString).collect(Collectors.toSet()));
            } while (silent.size() == 500);
            if (total > 0) {
                log.info("Marked {} silent riders offline", total);
            }
        } catch (RuntimeException e) {
            log.warn("Offline sweep failed: {}", e.toString());
        }
    }
}
