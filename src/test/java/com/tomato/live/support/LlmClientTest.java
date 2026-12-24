package com.tomato.live.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sun.net.httpserver.HttpServer;
import com.tomato.live.common.RateLimiter;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.HttpClientErrorException;

/** Wire format of both providers against a local HTTP server (JDK built-in, no extra dependency). */
class LlmClientTest {

    private HttpServer server;
    private final AtomicReference<String> path = new AtomicReference<>();
    private final AtomicReference<String> auth = new AtomicReference<>();
    private final AtomicReference<String> apiKey = new AtomicReference<>();
    private final AtomicReference<String> body = new AtomicReference<>();
    private volatile int status = 200;
    private RateLimiter limiter;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            path.set(ex.getRequestURI().toString());
            auth.set(ex.getRequestHeaders().getFirst("Authorization"));
            apiKey.set(ex.getRequestHeaders().getFirst("api-key"));
            body.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] out = (status == 200
                    ? "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"hi\"}}]}"
                    : "{\"error\":{\"message\":\"quota\"}}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            if (status == 429) {
                ex.getResponseHeaders().add("Retry-After", "30");
            }
            ex.sendResponseHeaders(status, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
        limiter = mock(RateLimiter.class);
        when(limiter.hit(anyString(), anyInt(), any(Duration.class)))
                .thenReturn(new RateLimiter.Decision(true, 1, 0));
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private String base() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private SupportProperties props(String llmBase, String azureBase) {
        return new SupportProperties(llmBase, llmBase == null ? null : "g-key", llmBase == null ? null : "gemini-test",
                0, 0, azureBase, azureBase == null ? null : "az-key", azureBase == null ? null : "dep", null,
                Duration.ofSeconds(5), null, null, null, null, null, null, 0);
    }

    private static final List<Map<String, Object>> MSGS = List.of(Map.of("role", "user", "content", "where?"));

    @Test
    void openAiCompatibleUsesBearerTokenModelAndChatCompletionsPath() {
        LlmClient c = new LlmClient(props(base() + "/v1beta/openai/", base()), limiter);

        assertThat(c.provider()).isEqualTo("openai-compatible");
        assertThat(c.chat(MSGS, List.of()).path("content").asString()).isEqualTo("hi");
        assertThat(path.get()).isEqualTo("/v1beta/openai/chat/completions");
        assertThat(auth.get()).isEqualTo("Bearer g-key");
        assertThat(apiKey.get()).isNull();
        assertThat(body.get()).contains("\"model\":\"gemini-test\"");
    }

    @Test
    void azureStillWorksWhenNoGenericProviderIsSet() {
        LlmClient c = new LlmClient(props(null, base()), limiter);

        assertThat(c.provider()).isEqualTo("azure");
        c.chat(MSGS, List.of());
        assertThat(path.get()).isEqualTo("/openai/deployments/dep/chat/completions?api-version=2024-10-21");
        assertThat(apiKey.get()).isEqualTo("az-key");
        assertThat(auth.get()).isNull();
        assertThat(body.get()).doesNotContain("\"model\"");
    }

    @Test
    void rateLimitedResponsePausesTheModel() {
        LlmClient c = new LlmClient(props(base(), null), limiter);
        assertThat(c.tryAcquire()).isTrue();

        status = 429;
        assertThatThrownBy(() -> c.chat(MSGS, List.of())).isInstanceOf(HttpClientErrorException.TooManyRequests.class);
        assertThat(c.tryAcquire()).isFalse();
    }

    @Test
    void budgetExhaustionDeniesCalls() {
        when(limiter.hit(anyString(), anyInt(), any(Duration.class)))
                .thenReturn(new RateLimiter.Decision(false, 0, 60));
        assertThat(new LlmClient(props(base(), null), limiter).tryAcquire()).isFalse();
    }

    @Test
    void notConfiguredMeansDisabled() {
        assertThat(new LlmClient(props(null, null), limiter).enabled()).isFalse();
    }
}
