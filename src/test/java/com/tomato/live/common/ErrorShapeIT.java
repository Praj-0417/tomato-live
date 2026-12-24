package com.tomato.live.common;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.support.IntegrationTest;
import com.tomato.live.support.TestApi;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;

/** QA BUG-02 and BUG-11: every error, however it arises, uses the one JSON shape. */
class ErrorShapeIT extends IntegrationTest {

    @Value("${local.server.port}")
    int port;

    private HttpResponse<String> get(String path, String accept, String token) throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).header("Accept", accept);
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        return HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void assertShape(String body) {
        var n = TestApi.JSON.readTree(body);
        assertThat(n.path("error").has("code")).as(body).isTrue();
        assertThat(n.path("error").has("message")).as(body).isTrue();
        assertThat(n.path("error").has("details")).as(body).isTrue();
    }

    @Test
    void trackingSomeoneElsesOrderAsAnSseClientIs403Json() throws Exception {
        var a = api.actors(0, 1, 2, 2, TestApi.randomPoint());
        String id = api.createOrder(a.customers().get(0), a.restaurants().get(0), UUID.randomUUID().toString(), 50)
                .body().get("id").asString();

        var r = get("/api/orders/" + id + "/track", "text/event-stream", a.customers().get(1).token());
        assertThat(r.statusCode()).isEqualTo(403);
        assertShape(r.body());

        var unknown = get("/api/orders/" + UUID.randomUUID() + "/track", "text/event-stream",
                a.customers().get(1).token());
        assertThat(unknown.statusCode()).isEqualTo(404);
        assertShape(unknown.body());
    }

    @Test
    void unsupportedAcceptIs406Json() throws Exception {
        var a = api.actors(0, 1, 1, 2, TestApi.randomPoint());
        var r = get("/api/orders", "application/xml", a.customers().get(0).token());
        assertThat(r.statusCode()).isEqualTo(406);
        assertShape(r.body());
    }

    @Test
    void firewallRejectionUsesTheShape() throws Exception {
        String r = raw("GET //api/orders HTTP/1.1");
        assertThat(r).startsWith("HTTP/1.1 4");
        assertShape(body(r));
    }

    @Test
    void malformedUrlUsesTheShape() throws Exception {
        String r = raw("GET /api/orders/%zz HTTP/1.1");
        assertThat(r).startsWith("HTTP/1.1 400");
        assertThat(r).doesNotContain("<html");
        assertShape(body(r));
    }

    /** java.net clients refuse such URLs, so send them by hand. */
    private String raw(String requestLine) throws Exception {
        try (Socket s = new Socket("localhost", port)) {
            OutputStream out = s.getOutputStream();
            out.write((requestLine + "\r\nHost: localhost\r\nAccept: application/json\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            out.flush();
            return new String(s.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** The JSON object in the body (skips chunked-encoding size lines). */
    private static String body(String response) {
        String b = response.substring(response.indexOf("\r\n\r\n") + 4);
        int start = b.indexOf('{');
        int end = b.lastIndexOf('}');
        return start >= 0 && end > start ? b.substring(start, end + 1) : b;
    }
}
