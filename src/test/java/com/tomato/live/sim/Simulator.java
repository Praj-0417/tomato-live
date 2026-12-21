package com.tomato.live.sim;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Load simulator (G2) and stress check. Drives the public API only, like the graders:
 * eval actors, idempotent order creation, signed payment webhooks, restaurant status
 * changes, moving riders that ping every 5 s, poll offers and accept them in parallel.
 *
 * <p>Asserts, from the API's own answers, that no order was accepted by two riders and
 * no rider ever carried more than its capacity. Exit code 1 on any violation.
 *
 * <pre>
 * ./mvnw -q test-compile exec:java -Dexec.classpathScope=test \
 *   -Dexec.mainClass=com.tomato.live.sim.Simulator \
 *   -Dexec.args="--base http://localhost:8080 --riders 100 --orders 200 --minutes 2"
 * stress: --riders 100 --orders 300 --minutes 2 --ignore 0.1
 * </pre>
 */
public final class Simulator {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final String base;
    private final String secret;
    private final int nRiders;
    private final int nOrders;
    private final Duration window;
    private final double ignoreRate;
    private final int capacity;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    // results, from API responses only
    private final Map<String, Set<String>> acceptedBy = new ConcurrentHashMap<>();
    private final Map<String, Long> readyAt = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<Long> assignLatencies = new ConcurrentLinkedQueue<>();
    private final Map<String, AtomicInteger> acceptErrors = new ConcurrentHashMap<>();
    private final AtomicInteger capacityBreaches = new AtomicInteger();
    private final AtomicInteger created = new AtomicInteger();
    private final AtomicInteger delivered = new AtomicInteger();
    private final AtomicInteger timeoutsInjected = new AtomicInteger();
    private final AtomicInteger httpErrors = new AtomicInteger();
    private final AtomicLong requests = new AtomicLong();
    private volatile boolean running = true;

    record Actor(String id, String token) {
    }

    Simulator(Map<String, String> a) {
        base = a.getOrDefault("base", "http://localhost:8080").replaceAll("/+$", "");
        secret = a.getOrDefault("secret", "whsec_aiopen_r2_test");
        nRiders = Integer.parseInt(a.getOrDefault("riders", "100"));
        nOrders = Integer.parseInt(a.getOrDefault("orders", "200"));
        window = Duration.ofSeconds((long) (Double.parseDouble(a.getOrDefault("minutes", "2")) * 60));
        ignoreRate = Double.parseDouble(a.getOrDefault("ignore", "0.05"));
        capacity = Integer.parseInt(a.getOrDefault("capacity", "2"));
    }

    public static void main(String[] args) throws Exception {
        Map<String, String> a = new java.util.HashMap<>();
        for (int i = 0; i + 1 < args.length; i += 2) {
            a.put(args[i].replaceFirst("^--", ""), args[i + 1]);
        }
        System.exit(new Simulator(a).run() ? 0 : 1);
    }

    boolean run() throws Exception {
        double lat = 12.90 + ThreadLocalRandom.current().nextDouble() * 0.1;
        double lng = 77.55 + ThreadLocalRandom.current().nextDouble() * 0.1;
        log("Creating %d riders, 10 restaurants, 50 customers near %.4f,%.4f on %s", nRiders, lat, lng, base);
        JsonNode actors = post("/api/eval/actors", Map.of("riders", nRiders, "restaurants", 10, "customers", 50,
                "near", Map.of("lat", lat, "lng", lng), "rider_capacity", capacity), null).body;
        List<Actor> riders = actors(actors.get("riders"));
        List<Actor> restaurants = actors(actors.get("restaurants"));
        List<Actor> customers = actors(actors.get("customers"));

        List<Thread> threads = new ArrayList<>();
        for (Actor r : riders) {
            threads.add(Thread.startVirtualThread(() -> riderLoop(r, lat, lng)));
        }
        long start = System.currentTimeMillis();
        long gapMs = Math.max(1, window.toMillis() / Math.max(1, nOrders));
        List<Thread> orderThreads = new ArrayList<>();
        for (int i = 0; i < nOrders; i++) {
            Actor c = customers.get(i % customers.size());
            Actor rest = restaurants.get(i % restaurants.size());
            orderThreads.add(Thread.startVirtualThread(() -> orderLifecycle(c, rest)));
            Thread.sleep(gapMs);
        }
        for (Thread t : orderThreads) {
            t.join();
        }
        log("All %d orders placed and READY after %ds; waiting for deliveries", created.get(),
                (System.currentTimeMillis() - start) / 1000);
        long drainDeadline = System.currentTimeMillis() + 150_000;
        while (delivered.get() < created.get() && System.currentTimeMillis() < drainDeadline) {
            Thread.sleep(1000);
        }
        running = false;
        for (Thread t : threads) {
            t.join(10_000);
        }
        return report(System.currentTimeMillis() - start);
    }

    // ------------------------------------------------------------------ actors

    private void orderLifecycle(Actor customer, Actor restaurant) {
        try {
            double total = 100 + ThreadLocalRandom.current().nextInt(400);
            Res o = post("/api/orders", Map.of("restaurant_id", restaurant.id(), "total", total,
                    "items", List.of(Map.of("name", "Biryani", "price", total, "quantity", 1))), customer.token(),
                    Map.of("Idempotency-Key", UUID.randomUUID().toString()));
            if (o.status != 201) {
                return;
            }
            String id = o.body.get("id").asString();
            created.incrementAndGet();
            String event = JSON.writeValueAsString(Map.of("id", "evt_" + UUID.randomUUID(), "type", "payment.succeeded",
                    "data", Map.of("order_id", id, "amount", o.body.get("total").decimalValue())));
            long t = System.currentTimeMillis() / 1000;
            send("POST", "/api/payments/webhook", event, null, Map.of("X-Signature", sign(t, event)));
            post("/api/orders/" + id + "/status", Map.of("status", "ACCEPTED"), restaurant.token());
            Thread.sleep(ThreadLocalRandom.current().nextInt(200, 1500)); // cooking
            Res ready = post("/api/orders/" + id + "/status", Map.of("status", "READY"), restaurant.token());
            if (ready.status == 200) {
                readyAt.put(id, System.currentTimeMillis());
            }
        } catch (Exception e) {
            httpErrors.incrementAndGet();
        }
    }

    private void riderLoop(Actor rider, double cLat, double cLng) {
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        double lat = cLat + (rnd.nextDouble() - 0.5) * 0.02;
        double lng = cLng + (rnd.nextDouble() - 0.5) * 0.02;
        double heading = rnd.nextDouble() * 2 * Math.PI;
        List<String> carrying = new ArrayList<>(); // only this thread touches it: exact capacity accounting
        Map<String, Long> pickupAt = new java.util.HashMap<>();
        Set<String> ignored = new java.util.HashSet<>();
        long nextPing = 0;
        while (running) {
            try {
                long now = System.currentTimeMillis();
                if (now >= nextPing) {
                    heading += (rnd.nextDouble() - 0.5) * 0.6;
                    lat += Math.cos(heading) * 0.00025; // ~28 m per tick, ~5.5 m/s over 5 s
                    lng += Math.sin(heading) * 0.00025;
                    post("/api/riders/" + rider.id() + "/location", Map.of("lat", lat, "lng", lng), rider.token());
                    nextPing = now + 5000;
                }
                JsonNode offers = get("/api/riders/" + rider.id() + "/offers", rider.token()).body.path("offers");
                for (JsonNode offer : offers) {
                    String offerId = offer.get("offer_id").asString();
                    if (ignored.contains(offerId)) {
                        continue;
                    }
                    if (rnd.nextDouble() < ignoreRate) {
                        ignored.add(offerId); // never answer it: exercises the 30 s move-to-next-rider path
                        timeoutsInjected.incrementAndGet();
                        continue;
                    }
                    String orderId = offer.get("order_id").asString();
                    Res r = post("/api/riders/" + rider.id() + "/offers/" + offer.get("offer_id").asString() + "/accept",
                            null, rider.token());
                    if (r.status == 200) {
                        acceptedBy.computeIfAbsent(orderId, k -> ConcurrentHashMap.newKeySet()).add(rider.id());
                        Long ready = readyAt.get(orderId);
                        if (ready != null) {
                            assignLatencies.add(System.currentTimeMillis() - ready);
                        }
                        carrying.add(orderId);
                        pickupAt.put(orderId, System.currentTimeMillis() + rnd.nextInt(1000, 4000));
                        if (carrying.size() > capacity) {
                            capacityBreaches.incrementAndGet();
                        }
                    } else {
                        String code = r.body.path("error").path("code").asString("HTTP_" + r.status);
                        acceptErrors.computeIfAbsent(code, k -> new AtomicInteger()).incrementAndGet();
                    }
                }
                for (String orderId : List.copyOf(carrying)) {
                    Long due = pickupAt.get(orderId);
                    if (due != null && System.currentTimeMillis() >= due) {
                        Res p = post("/api/orders/" + orderId + "/status", Map.of("status", "PICKED_UP"), rider.token());
                        Res d = post("/api/orders/" + orderId + "/status", Map.of("status", "DELIVERED"), rider.token());
                        if (p.status == 200 && d.status == 200) {
                            delivered.incrementAndGet();
                        }
                        carrying.remove(orderId);
                        pickupAt.remove(orderId);
                    }
                }
                Thread.sleep(500 + rnd.nextInt(500));
            } catch (Exception e) {
                httpErrors.incrementAndGet();
            }
        }
    }

    // ------------------------------------------------------------------ report

    private boolean report(long elapsedMs) {
        long doubles = acceptedBy.values().stream().filter(s -> s.size() > 1).count();
        List<Long> lat = new ArrayList<>(assignLatencies);
        lat.sort(Long::compare);
        log("=================== SIMULATION REPORT ===================");
        log("elapsed                 %ds, %d HTTP requests", elapsedMs / 1000, requests.get());
        log("orders created          %d", created.get());
        log("orders assigned         %d", acceptedBy.size());
        log("orders delivered        %d", delivered.get());
        if (!lat.isEmpty()) {
            log("READY -> assigned       p50 %d ms, p95 %d ms, max %d ms", lat.get(lat.size() / 2),
                    lat.get((int) (lat.size() * 0.95)), lat.get(lat.size() - 1));
        }
        log("offers left to time out %d", timeoutsInjected.get());
        log("accept refusals         %s", acceptErrors);
        log("transport errors        %d", httpErrors.get());
        log("DOUBLE ASSIGNMENTS      %d", doubles);
        log("CAPACITY BREACHES       %d", capacityBreaches.get());
        boolean ok = doubles == 0 && capacityBreaches.get() == 0;
        log(ok ? "RESULT: PASS" : "RESULT: FAIL");
        return ok;
    }

    // ------------------------------------------------------------------ http

    record Res(int status, JsonNode body) {
    }

    private Res get(String path, String token) {
        return send("GET", path, null, token, null);
    }

    private Res post(String path, Object body, String token) {
        return post(path, body, token, null);
    }

    private Res post(String path, Object body, String token, Map<String, String> headers) {
        return send("POST", path, body == null ? null : JSON.writeValueAsString(body), token, headers);
    }

    private Res send(String method, String path, String body, String token, Map<String, String> headers) {
        requests.incrementAndGet();
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        if (headers != null) {
            headers.forEach(b::header);
        }
        try {
            HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            JsonNode n = r.body() == null || r.body().isBlank() ? JSON.createObjectNode() : JSON.readTree(r.body());
            return new Res(r.statusCode(), n);
        } catch (Exception e) {
            httpErrors.incrementAndGet();
            return new Res(0, JSON.createObjectNode());
        }
    }

    private String sign(long t, String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return "t=" + t + ",v1=" + HexFormat.of().formatHex(mac.doFinal((t + "." + body).getBytes(StandardCharsets.UTF_8)));
    }

    private static List<Actor> actors(JsonNode arr) {
        return arr.valueStream().map(n -> new Actor(n.get("id").asString(), n.get("token").asString())).toList();
    }

    private static void log(String fmt, Object... args) {
        System.out.printf("[sim] " + fmt + "%n", args);
    }
}
