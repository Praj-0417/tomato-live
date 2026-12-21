package com.tomato.live.tracking;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.support.IntegrationTest;
import com.tomato.live.support.TestApi;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

class TrackingIT extends IntegrationTest {

    @Test
    void customerGetsSnapshotThenLocationWithEtaAndStatusEvents() throws Exception {
        double[] p = TestApi.randomPoint();
        var a = api.actors(1, 1, 1, 2, p);
        var rider = a.riders().get(0);
        var customer = a.customers().get(0);
        String orderId = api.readyOrder(customer, a.restaurants().get(0), 80);
        String offerId = null;
        for (int i = 0; i < 50 && offerId == null; i++) {
            var offers = api.get("/api/riders/" + rider.id() + "/offers", rider.token()).body().get("offers");
            offerId = offers.isEmpty() ? null : offers.get(0).get("offer_id").asString();
            Thread.sleep(100);
        }
        TestApi.expect(api.post("/api/riders/" + rider.id() + "/offers/" + offerId + "/accept", null, rider.token()), 200);

        List<String> lines = new CopyOnWriteArrayList<>();
        HttpClient client = HttpClient.newHttpClient();
        // token in the query string, as a browser EventSource would send it
        HttpRequest req = HttpRequest.newBuilder(URI.create(api.base() + "/api/orders/" + orderId + "/track?access_token="
                + customer.token())).header("Accept", "text/event-stream").GET().build();
        HttpResponse<java.io.InputStream> resp = client.send(req, HttpResponse.BodyHandlers.ofInputStream());
        assertThat(resp.statusCode()).isEqualTo(200);
        Thread reader = Thread.startVirtualThread(() -> {
            try (var br = new BufferedReader(new InputStreamReader(resp.body(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    lines.add(line);
                }
            } catch (Exception ignored) {
                // stream closed at end of test
            }
        });

        waitFor(lines, "event:snapshot");
        TestApi.expect(api.post("/api/riders/" + rider.id() + "/location", Map.of("lat", p[0] + 0.001, "lng", p[1]),
                rider.token()), 200);
        waitFor(lines, "event:location");
        TestApi.expect(api.status(orderId, "PICKED_UP", rider), 200);
        waitFor(lines, "event:status");

        String location = lines.stream().filter(l -> l.startsWith("data:") && l.contains("\"location\"")).findFirst().orElseThrow();
        assertThat(location).contains("eta_seconds");
        reader.interrupt();
    }

    @Test
    void strangersCannotTrack() {
        var a = api.actors(0, 1, 2, 2, TestApi.randomPoint());
        String orderId = api.createOrder(a.customers().get(0), a.restaurants().get(0), java.util.UUID.randomUUID().toString(), 10)
                .body().get("id").asString();
        assertThat(api.get("/api/orders/" + orderId + "/track", a.customers().get(1).token()).status()).isEqualTo(403);
        assertThat(api.get("/api/orders/" + orderId + "/track", null).status()).isEqualTo(401);
    }

    private static void waitFor(List<String> lines, String prefix) throws InterruptedException {
        for (int i = 0; i < 100; i++) {
            if (lines.stream().anyMatch(l -> l.replace(" ", "").startsWith(prefix))) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("never saw " + prefix + " in " + lines);
    }
}
