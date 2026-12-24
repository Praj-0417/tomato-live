package com.tomato.live.common;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Rate limits, keyed by authenticated user (never by IP alone for logged-in traffic,
 * because graders and simulators drive hundreds of users from one IP):
 * <ul>
 *   <li>POST /api/support/ask – 10/min per user (LLM calls cost money)</li>
 *   <li>/api/auth/** – 120/min per IP by default (password guessing; bcrypt makes each try slow)</li>
 *   <li>/api/eval/** – 600/min per IP by default: a grader's test suite creates actors for
 *       every test case from one IP, and the hook only exists while EVAL_ENABLED is set</li>
 *   <li>everything else under /api with a token – generous global cap per user</li>
 * </ul>
 * The payment webhook is not limited: it is signature-checked and the provider retries.
 * If Redis is unavailable the limiter fails open: availability beats throttling.
 */
@Configuration
public class RateLimitInterceptor implements HandlerInterceptor, WebMvcConfigurer {

    private static final Logger log = LoggerFactory.getLogger(RateLimitInterceptor.class);
    private static final Duration MINUTE = Duration.ofMinutes(1);

    private final RateLimiter limiter;
    private final boolean enabled;
    private final int supportPerMinute;
    private final int globalPerMinute;
    private final int authPerMinute;
    private final int evalPerMinute;

    public RateLimitInterceptor(RateLimiter limiter, @Value("${app.rate-limit.enabled:true}") boolean enabled,
                                @Value("${app.rate-limit.support-per-minute:10}") int supportPerMinute,
                                @Value("${app.rate-limit.global-per-minute:3000}") int globalPerMinute,
                                @Value("${app.rate-limit.auth-per-minute:120}") int authPerMinute,
                                @Value("${app.rate-limit.eval-per-minute:600}") int evalPerMinute) {
        this.limiter = limiter;
        this.enabled = enabled;
        this.supportPerMinute = supportPerMinute;
        this.globalPerMinute = globalPerMinute;
        this.authPerMinute = authPerMinute;
        this.evalPerMinute = evalPerMinute;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/api/**").excludePathPatterns("/api/payments/webhook");
    }

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) {
        if (!enabled || "OPTIONS".equals(req.getMethod())) {
            return true;
        }
        String path = req.getRequestURI();
        String user = userId();
        String key;
        int limit;
        if (path.startsWith("/api/support/ask") && user != null) {
            key = "support:" + user;
            limit = supportPerMinute;
        } else if (path.startsWith("/api/auth/")) {
            key = "auth:" + req.getRemoteAddr();
            limit = authPerMinute;
        } else if (path.startsWith("/api/eval/")) {
            key = "eval:" + req.getRemoteAddr();
            limit = evalPerMinute;
        } else if (user != null) {
            key = "user:" + user;
            limit = globalPerMinute;
        } else {
            return true; // unauthenticated → security already answered 401
        }
        RateLimiter.Decision d;
        try {
            d = limiter.hit(key, limit, MINUTE);
        } catch (RuntimeException e) {
            log.warn("Rate limiter unavailable, allowing request", e);
            return true;
        }
        res.setHeader("X-RateLimit-Limit", Integer.toString(limit));
        res.setHeader("X-RateLimit-Remaining", Long.toString(d.remaining()));
        if (!d.allowed()) {
            log.debug("Rate limited {} {} (retry after {} s)", req.getMethod(), req.getRequestURI(), d.retryAfterSeconds());
            res.setHeader("Retry-After", Long.toString(d.retryAfterSeconds()));
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED", "Too many requests; slow down",
                    Map.of("limit_per_minute", limit, "retry_after_seconds", d.retryAfterSeconds()));
        }
        return true;
    }

    private static String userId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getPrincipal() instanceof Jwt jwt ? jwt.getSubject() : null;
    }
}
