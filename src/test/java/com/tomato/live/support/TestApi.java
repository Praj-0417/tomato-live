package com.tomato.live.support;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Tiny HTTP client for tests: real requests against the running app. */
public class TestApi {

    public static final String WEBHOOK_SECRET = "whsec_aiopen_r2_test";
    public static final JsonMapper JSON = JsonMapper.builder().build();

    public record Res(int status, JsonNode body) {
        public String code() {
            return body.path("error").path("code").asString(null);
        }
    }

    public record Actors(List<Actor> riders, List<Actor> restaurants, List<Actor> customers) {
    }

    public record Actor(String id, String token) {
    }

    private final String base;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    public TestApi(String base) {
        this.base = base;
    }

    public String base() {
        return base;
    }

    public Res call(String method, String path, Object body, String token, Map<String, String> headers) {
        String raw = body == null ? null : body instanceof String s ? s : JSON.writeValueAsString(body);
        return raw(method, path, raw, token, headers);
    }

    public Res raw(String method, String path, String raw, String token, Map<String, String> headers) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .method(method, raw == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(raw));
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        if (headers != null) {
            headers.forEach(b::header);
        }
        try {
            HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            JsonNode node = r.body() == null || r.body().isBlank() ? JSON.createObjectNode() : JSON.readTree(r.body());
            return new Res(r.statusCode(), node);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    public Res get(String path, String token) {
        return call("GET", path, null, token, null);
    }

    public Res post(String path, Object body, String token) {
        return call("POST", path, body, token, null);
    }

    /** Eval hook actors around a random point so tests don't see each other's riders. */
    public Actors actors(int riders, int restaurants, int customers, int capacity, double[] near) {
        Res r = post("/api/eval/actors", Map.of("riders", riders, "restaurants", restaurants, "customers", customers,
                "near", Map.of("lat", near[0], "lng", near[1]), "rider_capacity", capacity), null);
        if (r.status() != 200) {
            throw new IllegalStateException("eval failed: " + r);
        }
        return new Actors(list(r.body().get("riders")), list(r.body().get("restaurants")), list(r.body().get("customers")));
    }

    public static double[] randomPoint() {
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        return new double[]{-40 + rnd.nextDouble() * 80, -170 + rnd.nextDouble() * 340};
    }

    private static List<Actor> list(JsonNode arr) {
        return arr.valueStream().map(n -> new Actor(n.get("id").asString(), n.get("token").asString())).toList();
    }

    public Res createOrder(Actor customer, Actor restaurant, String key, double total) {
        return call("POST", "/api/orders", Map.of("restaurant_id", restaurant.id(), "total", total,
                "items", List.of(Map.of("name", "Thali", "price", total, "quantity", 1))), customer.token(),
                key == null ? null : Map.of("Idempotency-Key", key));
    }

    public Res pay(String orderId, Object amount, String eventId) {
        String body = JSON.writeValueAsString(Map.of("id", eventId, "type", "payment.succeeded",
                "data", Map.of("order_id", orderId, "amount", amount)));
        return raw("POST", "/api/payments/webhook", body, null, Map.of("X-Signature", sign(body, now())));
    }

    public Res status(String orderId, String status, Actor actor) {
        return post("/api/orders/" + orderId + "/status", Map.of("status", status), actor.token());
    }

    /** Creates a paid, ACCEPTED order and moves it to READY (which enqueues dispatch). */
    public String readyOrder(Actor customer, Actor restaurant, double total) {
        Res o = createOrder(customer, restaurant, UUID.randomUUID().toString(), total);
        String id = o.body().get("id").asString();
        expect(pay(id, total, "evt_" + UUID.randomUUID()), 200);
        expect(status(id, "ACCEPTED", restaurant), 200);
        expect(status(id, "READY", restaurant), 200);
        return id;
    }

    public Res ping(Actor rider, double lat, double lng) {
        return post("/api/riders/" + rider.id() + "/location", Map.of("lat", lat, "lng", lng), rider.token());
    }

    /** Waits (Awaitility, up to 10 s) for a live offer for this order and returns its id. */
    public String awaitOffer(Actor rider, String orderId) {
        return org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(10))
                .pollInterval(java.time.Duration.ofMillis(50))
                .until(() -> {
                    for (JsonNode o : get("/api/riders/" + rider.id() + "/offers", rider.token()).body().get("offers")) {
                        if (orderId.equals(o.get("order_id").asString())) {
                            return o.get("offer_id").asString();
                        }
                    }
                    return null;
                }, java.util.Objects::nonNull);
    }

    public Res accept(Actor rider, String offerId) {
        return post("/api/riders/" + rider.id() + "/offers/" + offerId + "/accept", null, rider.token());
    }

    public Res reject(Actor rider, String offerId) {
        return post("/api/riders/" + rider.id() + "/offers/" + offerId + "/reject", null, rider.token());
    }

    public static Res expect(Res r, int status) {
        if (r.status() != status) {
            throw new AssertionError("expected " + status + " got " + r);
        }
        return r;
    }

    public static long now() {
        return System.currentTimeMillis() / 1000;
    }

    public static String sign(String body, long t) {
        return sign(body, t, WEBHOOK_SECRET);
    }

    public static String sign(String body, long t, String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return "t=" + t + ",v1=" + HexFormat.of().formatHex(mac.doFinal((t + "." + body).getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
