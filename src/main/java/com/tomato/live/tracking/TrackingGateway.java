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
import java.util.concurrent.atomic.AtomicBoolean;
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
 * <p>Threads and ordering: Redis delivers messages on one subscription thread, which only
 * parses each message and puts it on the outbox of every client watching that order. It
 * never writes to a socket, so it never blocks. Each client has its own outbox (at most
 * {@value #CLIENT_QUEUE} events) drained by its own virtual thread, so events reach a client
 * in publish order and a slow phone only ever delays itself.
 *
 * <p>What is dropped under pressure: only {@code location} updates and heartbeats, which the
 * next update replaces anyway. The snapshot, status changes and the end of the stream are
 * never dropped; if one doesn't fit even after the client's pending locations are discarded,
 * the client is too far behind and its stream is closed. A browser's EventSource then
 * reconnects and gets a fresh snapshot, which is more useful than a stale backlog.
 *
 * <p>Lifecycle: a stream ends when the order reaches DELIVERED or CANCELLED (after that
 * event is sent), after a finite timeout, or when the application shuts down, so graceful
 * shutdown never waits on an open stream.
 */
@Component
public class TrackingGateway implements MessageListener {

    private static final Logger log = LoggerFactory.getLogger(TrackingGateway.class);
    static final int CLIENT_QUEUE = 256;

    /** One event waiting for a client. {@code event == null} is an SSE comment (heartbeat). */
    record Out(String event, String data, boolean droppable, boolean endsStream) {
        static final Out STOP = new Out(null, null, false, true);
    }

    /** One open stream: its emitter, its outbox and the virtual thread that writes it. */
    private final class Client {
        final UUID orderId;
        final SseEmitter emitter;
        final ArrayBlockingQueue<Out> outbox = new ArrayBlockingQueue<>(CLIENT_QUEUE);
        final AtomicBoolean closed = new AtomicBoolean();

        Client(UUID orderId, SseEmitter emitter) {
            this.orderId = orderId;
            this.emitter = emitter;
        }

        void push(Out out) {
            if (!closed.get() && !enqueue(outbox, out, dropped)) {
                log.info("Tracking client for order {} is too far behind; closing its stream", orderId);
                close();
            }
        }

        void drain() {
            try {
                while (!closed.get()) {
                    Out out = outbox.take();
                    if (out == Out.STOP) {
                        break;
                    }
                    if (out.event() == null) {
                        emitter.send(SseEmitter.event().comment(out.data()));
                    } else {
                        emitter.send(SseEmitter.event().name(out.event()).data(out.data(), MediaType.APPLICATION_JSON));
                    }
                    if (out.endsStream()) {
                        break;
                    }
                }
                close();
            } catch (IOException | IllegalStateException e) {
                close(); // client gone
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                close();
            }
        }

        void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            remove(this);
            outbox.clear();
            outbox.offer(Out.STOP); // wakes the writer if it is waiting
            try {
                emitter.complete();
            } catch (RuntimeException ignored) {
                // already completed, or the client is gone
            }
        }
    }

    /**
     * Queues {@code out}, making room by dropping pending location updates if needed.
     * Returns false only when an event that must not be lost still doesn't fit.
     */
    static boolean enqueue(ArrayBlockingQueue<Out> outbox, Out out, AtomicLong dropped) {
        if (outbox.offer(out)) {
            return true;
        }
        dropped.incrementAndGet();
        if (out.droppable()) {
            return true; // a newer location will follow
        }
        outbox.removeIf(Out::droppable);
        return outbox.offer(out);
    }

    private final Map<UUID, Set<Client>> subscribers = new ConcurrentHashMap<>();
    private final AtomicInteger connections = new AtomicInteger();
    private final AtomicLong dropped = new AtomicLong();
    private final Json json;
    private final long streamTimeoutMillis;
    private volatile boolean closing;

    public TrackingGateway(Json json, @Value("${app.tracking.stream-timeout:30m}") Duration streamTimeout) {
        this.json = json;
        this.streamTimeoutMillis = streamTimeout.toMillis();
    }

    /**
     * Registers the stream first and only then builds the snapshot, so no event can fall
     * between the two. An event that arrives meanwhile is queued ahead of the snapshot; it is
     * no newer than the snapshot, which then corrects the client's view.
     */
    public SseEmitter open(UUID orderId, Supplier<Map<String, Object>> snapshot) {
        SseEmitter emitter = new SseEmitter(streamTimeoutMillis);
        if (closing) {
            emitter.complete();
            return emitter;
        }
        Client client = new Client(orderId, emitter);
        subscribers.computeIfAbsent(orderId, k -> ConcurrentHashMap.newKeySet()).add(client);
        connections.incrementAndGet();
        emitter.onCompletion(client::close);
        emitter.onTimeout(client::close);
        emitter.onError(e -> client.close());
        Map<String, Object> snap = snapshot.get();
        client.push(new Out("snapshot", json.write(snap), false, isTerminal(String.valueOf(snap.get("status")))));
        Thread.ofVirtual().name("sse-" + orderId).start(client::drain);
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
        Set<Client> set = subscribers.get(orderId);
        if (set == null || set.isEmpty()) {
            return; // nobody on this instance watches this order
        }
        String body = new String(message.getBody(), StandardCharsets.UTF_8);
        var node = json.read(body);
        String type = node.path("type").asString("update");
        boolean terminal = "status".equals(type) && isTerminal(node.path("status").asString(""));
        Out out = new Out(type, body, "location".equals(type), terminal);
        for (Client c : set) {
            c.push(out);
        }
    }

    /** Comment line every 15 s: keeps Caddy/NAT/browser from closing an idle stream. */
    @Scheduled(fixedRate = 15_000)
    public void heartbeat() {
        Out beat = new Out(null, "heartbeat", true, false);
        subscribers.values().forEach(set -> set.forEach(c -> c.push(beat)));
    }

    /**
     * Runs before the web server's graceful shutdown starts waiting for active requests:
     * completing every stream lets those requests end instead of hanging the shutdown.
     */
    @EventListener(ContextClosedEvent.class)
    public void closeAll() {
        closing = true;
        int open = connections.get();
        subscribers.values().forEach(set -> set.forEach(Client::close));
        if (open > 0) {
            log.info("Closed {} tracking streams for shutdown", open);
        }
    }

    public int connectionCount() {
        return connections.get();
    }

    /** Events not delivered because a client's outbox was full (for tests and diagnostics). */
    long droppedCount() {
        return dropped.get();
    }

    private static boolean isTerminal(String status) {
        return "DELIVERED".equals(status) || "CANCELLED".equals(status);
    }

    private void remove(Client c) {
        Set<Client> set = subscribers.get(c.orderId);
        if (set != null && set.remove(c)) {
            connections.decrementAndGet();
            if (set.isEmpty()) {
                subscribers.remove(c.orderId, set);
            }
        }
    }

    @Configuration
    static class RedisListenerConfig {
        @Bean
        RedisMessageListenerContainer trackingListenerContainer(RedisConnectionFactory cf, TrackingGateway gateway) {
            RedisMessageListenerContainer c = new RedisMessageListenerContainer();
            c.setConnectionFactory(cf);
            // onMessage only parses and queues (never writes a socket), so it runs on the
            // subscription thread: one thread, publish order kept, no thread per message.
            c.setTaskExecutor(Runnable::run);
            c.addMessageListener(gateway, new PatternTopic(TrackingState.CHANNEL_PREFIX + "*"));
            return c;
        }
    }
}
