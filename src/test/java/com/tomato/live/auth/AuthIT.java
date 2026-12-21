package com.tomato.live.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.support.IntegrationTest;
import com.tomato.live.support.TestApi;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;

/** Brief M1: sign-up, login, JWT checks and role-based access. */
class AuthIT extends IntegrationTest {

    @Autowired TokenService tokens;
    @Autowired JwtEncoder encoder;

    @Test
    void registerThenLoginReturnsAWorkingToken() {
        String email = "c-" + UUID.randomUUID() + "@test.local";
        var reg = TestApi.expect(api.post("/api/auth/register",
                Map.of("name", "Asha", "email", email, "password", "correct-horse", "role", "customer"), null), 201);
        assertThat(reg.body().get("role").asString()).isEqualTo("CUSTOMER");

        var login = TestApi.expect(api.post("/api/auth/login", Map.of("email", email, "password", "correct-horse"), null), 200);
        String token = login.body().get("token").asString();
        TestApi.expect(api.get("/api/orders", token), 200);

        var dup = api.post("/api/auth/register",
                Map.of("name", "Asha", "email", email, "password", "correct-horse", "role", "customer"), null);
        assertThat(dup.status()).isEqualTo(409);
        assertThat(dup.code()).isEqualTo("EMAIL_TAKEN");
    }

    @Test
    void wrongPasswordAndUnknownEmailGiveTheSame401() {
        String email = "c-" + UUID.randomUUID() + "@test.local";
        TestApi.expect(api.post("/api/auth/register",
                Map.of("name", "Ravi", "email", email, "password", "correct-horse", "role", "rider"), null), 201);
        var wrong = api.post("/api/auth/login", Map.of("email", email, "password", "nope-nope"), null);
        var unknown = api.post("/api/auth/login", Map.of("email", "x" + email, "password", "nope-nope"), null);
        assertThat(wrong.status()).isEqualTo(401);
        assertThat(unknown.status()).isEqualTo(401);
        assertThat(wrong.code()).isEqualTo(unknown.code()).isEqualTo("INVALID_CREDENTIALS");
    }

    @Test
    void badTokensAreRejectedWith401InTheErrorShape() {
        String good = tokens.issue(UUID.randomUUID(), Role.CUSTOMER);
        String[] p = good.split("\\.");

        Instant past = Instant.now().minus(Duration.ofMinutes(10)); // well beyond the 60 s clock skew
        String expired = encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(),
                JwtClaimsSet.builder().issuer(TokenService.ISSUER).subject(UUID.randomUUID().toString())
                        .issuedAt(past).expiresAt(past.plus(Duration.ofMinutes(5)))
                        .claim(TokenService.ROLE_CLAIM, "CUSTOMER").build())).getTokenValue();
        String tampered = p[0] + "." + b64("{\"sub\":\"" + UUID.randomUUID() + "\",\"role\":\"ADMIN\",\"iss\":\"tomato-live\","
                + "\"exp\":" + (TestApi.now() + 3600) + "}") + "." + p[2];
        String algNone = b64("{\"alg\":\"none\"}") + "." + p[1] + ".";

        for (String bad : new String[] {expired, tampered, algNone, "not-a-jwt"}) {
            var r = api.get("/api/orders", bad);
            assertThat(r.status()).as(bad).isEqualTo(401);
            assertThat(r.body().get("error").get("code").asString()).isEqualTo("UNAUTHORIZED");
        }
        assertThat(api.get("/api/orders", null).status()).isEqualTo(401);
    }

    @Test
    void rolesAreEnforced() {
        var a = api.actors(1, 1, 1, 2, TestApi.randomPoint());
        var rider = a.riders().get(0);
        var customer = a.customers().get(0);
        // riders cannot place orders, customers cannot see the ops delay view
        var asRider = api.call("POST", "/api/orders", Map.of("restaurant_id", a.restaurants().get(0).id(), "total", 50),
                rider.token(), Map.of("Idempotency-Key", UUID.randomUUID().toString()));
        assertThat(asRider.status()).isEqualTo(403);
        assertThat(api.get("/api/support/delays", customer.token()).status()).isEqualTo(403);
        // a rider cannot report someone else's location
        var other = api.actors(1, 0, 0, 2, TestApi.randomPoint()).riders().get(0);
        assertThat(api.post("/api/riders/" + other.id() + "/location", Map.of("lat", 12.9, "lng", 77.6), rider.token())
                .status()).isEqualTo(403);
    }

    private static String b64(String s) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }
}
