package com.tomato.live.tracking;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.PatternTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import com.tomato.live.common.Json;

/**
 * Realtime gateway (Observer / pub-sub). Each app instance keeps the SSE connections
 * of its own clients and subscribes once to {@code track:order:*} in Redis. Whatever
 * instance receives a rider ping publishes to Redis; every instance forwards the event
 * to the customers connected to it. So tracking works with N instances behind a load
 * balancer without sticky sessions.
 */
@Component
public class TrackingGateway implements MessageListener {

    private final Map<UUID, Set<SseEmitter>> subscribers = new ConcurrentHashMap<>();
    private final AtomicInteger connections = new AtomicInteger();
    private final Json json;

    public TrackingGateway(Json json) {
        this.json = json;
    }

    public SseEmitter open(UUID orderId, Map<String, Object> snapshot) {
        SseEmitter emitter = new SseEmitter(0L); // no server-side timeout; heartbeats keep proxies happy
        subscribers.computeIfAbsent(orderId, k -> ConcurrentHashMap.newKeySet()).add(emitter);
        connections.incrementAndGet();
        Runnable remove = () -> remove(orderId, emitter);
        emitter.onCompletion(remove);
        emitter.onTimeout(remove);
        emitter.onError(e -> remove.run());
        send(orderId, emitter, "snapshot", json.write(snapshot));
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
        Set<SseEmitter> set = subscribers.get(orderId);
        if (set == null || set.isEmpty()) {
            return;
        }
        String body = new String(message.getBody(), StandardCharsets.UTF_8);
        String type = json.read(body).path("type").asString("update");
        for (SseEmitter e : set) {
            send(orderId, e, type, body);
        }
    }

    /** Comment line every 15 s: keeps Caddy/NAT/browser from closing an idle stream. */
    @Scheduled(fixedRate = 15_000)
    public void heartbeat() {
        subscribers.forEach((orderId, set) -> set.forEach(e -> {
            try {
                e.send(SseEmitter.event().comment("heartbeat"));
            } catch (IOException | IllegalStateException ex) {
                remove(orderId, e);
            }
        }));
    }

    public int connectionCount() {
        return connections.get();
    }

    private void send(UUID orderId, SseEmitter emitter, String event, String data) {
        try {
            emitter.send(SseEmitter.event().name(event).data(data, MediaType.APPLICATION_JSON));
        } catch (IOException | IllegalStateException ex) {
            remove(orderId, emitter);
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
            c.addMessageListener(gateway, new PatternTopic(TrackingState.CHANNEL_PREFIX + "*"));
            return c;
        }
    }
}
