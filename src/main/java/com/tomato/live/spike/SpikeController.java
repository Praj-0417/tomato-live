package com.tomato.live.spike;

import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.Metrics;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.domain.geo.GeoReference;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Deployment spike (profile "spike" only): proves Postgres, Redis GEO, SSE through
 * Caddy and a scheduled job all work on the VM before real features depend on them.
 */
@RestController
@Profile("spike")
public class SpikeController {

    private static final Logger log = LoggerFactory.getLogger(SpikeController.class);
    private final JdbcTemplate jdbc;
    private final StringRedisTemplate redis;
    private final ScheduledExecutorService ticker = Executors.newSingleThreadScheduledExecutor();

    public SpikeController(JdbcTemplate jdbc, StringRedisTemplate redis) {
        this.jdbc = jdbc;
        this.redis = redis;
    }

    @GetMapping("/spike/db")
    public Map<String, Object> db() {
        return jdbc.queryForMap("SELECT version() AS version, now() AS now");
    }

    @GetMapping("/spike/redis")
    public Map<String, Object> redis() {
        redis.opsForGeo().add("spike:geo", new Point(77.5946, 12.9716), "bengaluru");
        redis.opsForGeo().add("spike:geo", new Point(77.6033, 12.9762), "near-by");
        var hits = redis.opsForGeo().search("spike:geo", GeoReference.fromCoordinate(77.5946, 12.9716),
                new Distance(5, Metrics.KILOMETERS),
                RedisGeoCommands.GeoSearchCommandArgs.newGeoSearchArgs().includeDistance().sortAscending());
        return Map.of("geosearch", hits == null ? "none" : hits.getContent().stream()
                .map(h -> h.getContent().getName() + "@" + h.getDistance().getValue() + "km").toList());
    }

    @GetMapping(value = "/spike/sse", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter sse() {
        SseEmitter emitter = new SseEmitter(60_000L);
        var task = ticker.scheduleAtFixedRate(() -> {
            try {
                emitter.send(SseEmitter.event().name("tick").data(Map.of("ts", System.currentTimeMillis())));
            } catch (Exception e) {
                emitter.completeWithError(e);
            }
        }, 0, 5, TimeUnit.SECONDS);
        emitter.onCompletion(() -> task.cancel(true));
        emitter.onError(e -> task.cancel(true));
        emitter.onTimeout(() -> task.cancel(true));
        return emitter;
    }

    @Scheduled(fixedRate = 2000)
    public void heartbeatLog() {
        log.info("spike scheduler alive");
    }
}
