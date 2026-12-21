package com.tomato.live.tracking;

import com.tomato.live.common.Json;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.PatternTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Realtime gateway (Observer / pub-sub). This instance keeps the SSE connections of its
 * own clients and subscribes once to {@code track:order:*} in Redis; whoever handles a
 * rider ping publishes to Redis, and the gateway forwards it to the customers watching
 * that order.
 *
 * <p>Ordering and threads: Redis messages are handed to a fixed set of single-thread
 * "stripes", chosen by order id. All events for one order go through the same stripe, so
 * a customer never sees location N+1 before location N, and the number of threads stays
 * fixed however many pings arrive. Each stripe has a bounded queue; if a stripe falls
 * {@value #STRIPE_QUEUE} events behind, the oldest are dropped (counted and logged)
 * rather than letting memory grow without limit.
 *
 * <p>Lifecycle: a stream ends when the order reaches DELIVERED or CANCELLED, after a
 * finite timeout (a browser's EventSource reconnects by itself), or when the application
 * shuts down, so graceful shutdown never waits on an open stream.
 */
@Component
public class TrackingGateway implements MessageListener {

    private static final Logger log = LoggerFactory.getLogger(TrackingGateway.class);
    static final int STRIPE_QUEUE = 10_000;

    private final Map<UUID, Set<SseEmitter>> subscribers = new ConcurrentHashMap<>();
    private final AtomicInteger connections = new AtomicInteger();
    private final AtomicLong dropped = new AtomicLong();
    private final Json json;
    private final long streamTimeoutMillis;
    private final ThreadPoolExecutor[] stripes;
    private volatile boolean closing;

    public TrackingGateway(Json json,
                           @Value("${app.tracking.stream-timeout:30m}") Duration streamTimeout,
                           @Value("${app.tracking.fanout-threads:4}") int fanoutThreads) {
        this.json = json;
        this.streamTimeoutMillis = streamTimeout.toMillis();
        this.stripes = new ThreadPoolExecutor[Math.max(1, fanoutThreads)];
        for (int i = 0; i < stripes.length; i++) {
            int n = i;
            stripes[i] = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(STRIPE_QUEUE),
                    r -> Thread.ofPlatform().name("sse-fanout-" + n).daemon(true).unstarted(r),
                    (task, pool) -> {
                        // full: drop the oldest queued event; the newest location matters most
                        if (!pool.isShutdown()) {
                            pool.getQueue().poll();
                            pool.execute(task);
                            if (dropped.incrementAndGet() % 1000 == 1) {
                                log.warn("SSE fan-out stripe {} is behind; {} events dropped so far", n, dropped.get());
                            }
                        }
                    });
        }
    }

    /**
     * Registers the stream first and only then builds the snapshot, so no event can fall
     * between the two. The snapshot is sent on the order's stripe: any event already queued
     * there is older than the snapshot and reaches the client before it.
     */
    public SseEmitter open(UUID orderId, Supplier<Map<String, Object>> snapshot) {
        SseEmitter emitter = new SseEmitter(streamTimeoutMillis);
        if (closing) {
            emitter.complete();
            return emitter;
        }
        subscribers.computeIfAbsent(orderId, k -> ConcurrentHashMap.newKeySet()).add(emitter);
        connections.incrementAndGet();
        emitter.onCompletion(() -> remove(orderId, emitter));
        emitter.onTimeout(() -> finish(orderId, emitter));
        emitter.onError(e -> remove(orderId, emitter));
        Map<String, Object> snap = snapshot.get();
        String body = json.write(snap);
        boolean terminal = isTerminal(String.valueOf(snap.get("status")));
        stripe(orderId).execute(() -> {
            send(orderId, emitter, "snapshot", body);
            if (terminal) {
                finish(orderId, emitter);
            }
        });
        return emitter;
    }

    @Override
    public void onMessage(Message message, byte[] pattern) {
        String channel = new String(message.getChannel(), StandardCharsets.UTF_8);
        UUID orderId;
        try {
            orderId = UUID.fromString(channel.substring(TrackingState.CHANNEL_PREFIX.length()));
        } catch (RuntimeException e) {
            return;
        }
        if (!subscribers.containsKey(orderId)) {
            return; // nobody on this instance watches this order
        }
        byte[] raw = message.getBody();
        stripe(orderId).execute(() -> deliver(orderId, new String(raw, StandardCharsets.UTF_8)));
    }

    private void deliver(UUID orderId, String body) {
        Set<SseEmitter> set = subscribers.get(orderId);
        if (set == null || set.isEmpty()) {
            return;
        }
        var node = json.read(body);
        String type = node.path("type").asString("update");
        boolean terminal = "status".equals(type) && isTerminal(node.path("status").asString(""));
        for (SseEmitter e : set) {
            send(orderId, e, type, body);
            if (terminal) {
                finish(orderId, e);
            }
        }
    }

    /** Comment line every 15 s: keeps Caddy/NAT/browser from closing an idle stream. */
    @Scheduled(fixedRate = 15_000)
    public void heartbeat() {
        subscribers.forEach((orderId, set) -> set.forEach(e -> stripe(orderId).execute(() -> {
            try {
                e.send(SseEmitter.event().comment("heartbeat"));
            } catch (IOException | IllegalStateException ex) {
                remove(orderId, e);
            }
        })));
    }

    /**
     * Runs before the web server's graceful shutdown starts waiting for active requests:
     * completing every stream lets those requests end instead of hanging the shutdown.
     */
    @EventListener(ContextClosedEvent.class)
    public void closeAll() {
        closing = true;
        int open = connections.get();
        subscribers.forEach((orderId, set) -> set.forEach(e -> finish(orderId, e)));
        for (ThreadPoolExecutor s : stripes) {
            s.shutdown();
        }
        if (open > 0) {
            log.info("Closed {} tracking streams for shutdown", open);
        }
    }

    public int connectionCount() {
        return connections.get();
    }

    private ThreadPoolExecutor stripe(UUID orderId) {
        return stripes[Math.floorMod(orderId.hashCode(), stripes.length)];
    }

    private static boolean isTerminal(String status) {
        return "DELIVERED".equals(status) || "CANCELLED".equals(status);
    }

    private void send(UUID orderId, SseEmitter emitter, String event, String data) {
        try {
            emitter.send(SseEmitter.event().name(event).data(data, MediaType.APPLICATION_JSON));
        } catch (IOException | IllegalStateException ex) {
            remove(orderId, emitter);
        }
    }

    private void finish(UUID orderId, SseEmitter emitter) {
        remove(orderId, emitter);
        try {
            emitter.complete();
        } catch (RuntimeException ignored) {
            // already completed, or the client is gone
        }
    }

    private void remove(UUID orderId, SseEmitter emitter) {
        Set<SseEmitter> set = subscribers.get(orderId);
        if (set != null && set.remove(emitter)) {
            connections.decrementAndGet();
            if (set.isEmpty()) {
                subscribers.remove(orderId, set);
            }
        }
    }

    @Configuration
    static class RedisListenerConfig {
        @Bean
        RedisMessageListenerContainer trackingListenerContainer(RedisConnectionFactory cf, TrackingGateway gateway) {
            RedisMessageListenerContainer c = new RedisMessageListenerContainer();
            c.setConnectionFactory(cf);
            // onMessage only hands the message to a stripe, so it runs on the subscription
            // thread instead of the default of one new thread per message.
            c.setTaskExecutor(Runnable::run);
            c.addMessageListener(gateway, new PatternTopic(TrackingState.CHANNEL_PREFIX + "*"));
            return c;
        }
    }
}
