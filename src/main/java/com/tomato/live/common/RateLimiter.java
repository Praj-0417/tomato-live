package com.tomato.live.common;

import java.time.Duration;
import java.util.List;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/**
 * Fixed-window rate limiter in Redis: one atomic INCR (+EXPIRE on first hit) per
 * request, shared by every app instance. Chosen over a token-bucket library because
 * it needs no extra dependency and is easy to reason about; the cost is up to 2× the
 * limit across a window boundary, which is fine for abuse protection.
 */
@Component
public class RateLimiter {

    public record Decision(boolean allowed, long remaining, long retryAfterSeconds) {
    }

    private static final DefaultRedisScript<List> SCRIPT = new DefaultRedisScript<>("""
            local n = redis.call('INCR', KEYS[1])
            if n == 1 then redis.call('PEXPIRE', KEYS[1], ARGV[1]) end
            return {n, redis.call('PTTL', KEYS[1])}""", List.class);

    private final StringRedisTemplate redis;

    public RateLimiter(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @SuppressWarnings("unchecked")
    public Decision hit(String key, int limit, Duration window) {
        List<Long> r = redis.execute(SCRIPT, List.of("rl:" + key), Long.toString(window.toMillis()));
        long count = r.get(0);
        long ttlMs = Math.max(0, r.get(1));
        return new Decision(count <= limit, Math.max(0, limit - count), Math.max(1, (ttlMs + 999) / 1000));
    }
}
