package com.tomato.live.tracking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.tomato.live.support.IntegrationTest;
import com.tomato.live.support.TestApi;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

class TrackingIT extends IntegrationTest {

    @Autowired StringRedisTemplate redis;

    @Test
    void customerGetsSnapshotThenLocationWithEtaAndStatusEvents() throws Exception {
        double[] p = TestApi.randomPoint();
        var a = api.actors(1, 1, 1, 2, p);
        var rider = a.riders().get(0);
        var customer = a.customers().get(0);
        String orderId = api.readyOrder(customer, a.restaurants().get(0), 80);
        TestApi.expect(api.accept(rider, api.awaitOffer(rider, orderId)), 200);

        Stream stream = open(orderId, customer);
        List<String> lines = stream.lines();
        waitFor(lines, "event:snapshot");
        TestApi.expect(api.post("/api/riders/" + rider.id() + "/location", Map.of("lat", p[0] + 0.001, "lng", p[1]),
                rider.token()), 200);
        waitFor(lines, "event:location");
        TestApi.expect(api.status(orderId, "PICKED_UP", rider), 200);
        waitFor(lines, "event:status");

        String location = lines.stream().filter(l -> l.startsWith("data:") && l.contains("\"location\"")).findFirst().orElseThrow();
        assertThat(location).contains("eta_seconds");
        stream.reader().interrupt();
    }

    @Test
    void streamEndsOnceTheOrderIsDelivered() throws Exception {
        double[] p = TestApi.randomPoint();
        var a = api.actors(1, 1, 1, 2, p);
        var rider = a.riders().get(0);
        var customer = a.customers().get(0);
        String orderId = api.readyOrder(customer, a.restaurants().get(0), 70);
        TestApi.expect(api.accept(rider, api.awaitOffer(rider, orderId)), 200);
        Stream stream = open(orderId, customer);
        waitFor(stream.lines(), "event:snapshot");

        TestApi.expect(api.status(orderId, "PICKED_UP", rider), 200);
        TestApi.expect(api.status(orderId, "DELIVERED", rider), 200);

        // the server completes the response: the reader hits end-of-stream on its own
        await().atMost(Duration.ofSeconds(5)).until(() -> stream.ended().get());
        assertThat(String.join("\n", stream.lines())).contains("DELIVERED");
    }

    @Test
    void trackingHealsWhenTheRedisProjectionWasLost() {
        double[] p = TestApi.randomPoint();
        var a = api.actors(1, 1, 1, 2, p);
        var rider = a.riders().get(0);
        String orderId = api.readyOrder(a.customers().get(0), a.restaurants().get(0), 60);
        TestApi.expect(api.accept(rider, api.awaitOffer(rider, orderId)), 200);
        // simulate a lost after-commit write (Redis hiccup right after the accept committed)
        redis.delete(List.of("rider:" + rider.id() + ":orders", "order:" + orderId + ":track",
                "rider:" + rider.id() + ":reconciled"));

        var ping = TestApi.expect(api.ping(rider, p[0] + 0.001, p[1]), 200);

        assertThat(ping.body().get("tracked_orders").asInt()).isEqualTo(1);
        assertThat(redis.opsForSet().isMember("rider:" + rider.id() + ":orders", orderId)).isTrue();
        assertThat(redis.opsForHash().get("order:" + orderId + ":track", "status")).isEqualTo("READY");
    }

    record Stream(List<String> lines, AtomicBoolean ended, Thread reader) {
    }

    /** Opens the SSE stream with the token in the query string, as a browser EventSource would. */
    private Stream open(String orderId, TestApi.Actor customer) throws Exception {
        List<String> lines = new CopyOnWriteArrayList<>();
        AtomicBoolean ended = new AtomicBoolean();
        HttpRequest req = HttpRequest.newBuilder(URI.create(api.base() + "/api/orders/" + orderId + "/track?access_token="
                + customer.token())).header("Accept", "text/event-stream").GET().build();
        HttpResponse<java.io.InputStream> resp = HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofInputStream());
        assertThat(resp.statusCode()).isEqualTo(200);
        Thread reader = Thread.startVirtualThread(() -> {
            try (var br = new BufferedReader(new InputStreamReader(resp.body(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    lines.add(line);
                }
                ended.set(true);
            } catch (Exception ignored) {
                // interrupted at the end of a test
            }
        });
        return new Stream(lines, ended, reader);
    }

    @Test
    void strangersCannotTrack() {
        var a = api.actors(0, 1, 2, 2, TestApi.randomPoint());
        String orderId = api.createOrder(a.customers().get(0), a.restaurants().get(0), java.util.UUID.randomUUID().toString(), 10)
                .body().get("id").asString();
        assertThat(api.get("/api/orders/" + orderId + "/track", a.customers().get(1).token()).status()).isEqualTo(403);
        assertThat(api.get("/api/orders/" + orderId + "/track", null).status()).isEqualTo(401);
    }

    private static void waitFor(List<String> lines, String prefix) {
        await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(25))
                .until(() -> lines.stream().anyMatch(l -> l.replace(" ", "").startsWith(prefix)));
    }
}
