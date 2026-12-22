package com.tomato.live.auth;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import java.util.Locale;

/**
 * @param jwtSecret     HS256 key, at least 32 bytes (env JWT_SECRET)
 * @param tokenTtl      lifetime of login tokens
 * @param evalTokenTtl  lifetime of tokens minted by the eval hook (long, so test runs don't expire)
 * @param adminEmail    optional bootstrap admin (env ADMIN_EMAIL)
 * @param adminPassword optional bootstrap admin password (env ADMIN_PASSWORD)
 */
@ConfigurationProperties(prefix = "app.auth")
public record AuthProperties(String jwtSecret, Duration tokenTtl, Duration evalTokenTtl, String adminEmail,
                             String adminPassword) {

    public AuthProperties {
        if (jwtSecret == null || jwtSecret.getBytes(java.nio.charset.StandardCharsets.UTF_8).length < 32) {
            throw new IllegalStateException("JWT_SECRET must be set and at least 32 bytes long");
        }
        if (jwtSecret.toLowerCase(Locale.ROOT).contains("change-me")) {
            throw new IllegalStateException("JWT_SECRET still has the .env.example placeholder; generate one with openssl rand -hex 32");
        }
        if (adminPassword != null && adminPassword.toLowerCase(Locale.ROOT).contains("change-me")) {
            throw new IllegalStateException("ADMIN_PASSWORD still has the .env.example placeholder");
        }
        tokenTtl = tokenTtl == null ? Duration.ofHours(24) : tokenTtl;
        evalTokenTtl = evalTokenTtl == null ? Duration.ofDays(7) : evalTokenTtl;
    }
}
