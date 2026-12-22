package com.tomato.live.support;

import com.tomato.live.common.RateLimiter;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;

/**
 * One POST to a chat-completions endpoint with tool calling, no SDK. Two providers:
 * <ul>
 *   <li><b>Any OpenAI-compatible API</b> ({@code LLM_BASE_URL}, {@code LLM_API_KEY} sent as a
 *       Bearer token, {@code LLM_MODEL}), for example Google Gemini at
 *       {@code https://generativelanguage.googleapis.com/v1beta/openai}. Preferred when set.</li>
 *   <li><b>Azure OpenAI</b> ({@code AZURE_OPENAI_*}, {@code api-key} header, deployment in the URL).</li>
 * </ul>
 * Free tiers have small quotas, so calls are budgeted per minute and per day (shared through
 * Redis), and a 429 pauses the model for its Retry-After. Over budget, paused, timed out or any
 * other failure: the caller uses the deterministic answer. The assistant message is returned
 * as-is so the caller can send it back unmodified (Gemini 3 needs its thought signature back).
 */
@Component
public class LlmClient {

    private static final Logger log = LoggerFactory.getLogger(LlmClient.class);

    private final SupportProperties props;
    private final RateLimiter budget;
    private final RestClient http;
    private volatile long pausedUntil;

    public LlmClient(SupportProperties props, RateLimiter budget) {
        this.props = props;
        this.budget = budget;
        JdkClientHttpRequestFactory rf = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(props.llmTimeout()).build());
        rf.setReadTimeout(props.llmTimeout());
        this.http = RestClient.builder().requestFactory(rf).build();
    }

    public boolean enabled() {
        return props.llmConfigured();
    }

    /** Which provider answers: "openai-compatible", "azure" or "none". */
    public String provider() {
        return props.openAiCompatibleConfigured() ? "openai-compatible" : props.azureConfigured() ? "azure" : "none";
    }

    /** True if a call may be made now (not paused by a 429, within the minute and day budgets). */
    public boolean tryAcquire() {
        if (System.currentTimeMillis() < pausedUntil) {
            return false;
        }
        try {
            return budget.hit("llm:minute", props.llmRequestsPerMinute(), Duration.ofMinutes(1)).allowed()
                    && budget.hit("llm:day", props.llmRequestsPerDay(), Duration.ofDays(1)).allowed();
        } catch (RuntimeException e) {
            return true; // Redis down: the provider's own limit and the timeout still protect us
        }
    }

    /** Returns the first choice's message node: either content or tool_calls. */
    public JsonNode chat(List<Map<String, Object>> messages, List<Map<String, Object>> tools) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (props.openAiCompatibleConfigured()) {
            body.put("model", props.llmModel());
        }
        body.put("messages", messages);
        body.put("tools", tools);
        body.put("tool_choice", "auto");
        body.put("temperature", 0);
        try {
            JsonNode resp = request().body(body).retrieve().body(JsonNode.class);
            if (resp == null || !resp.path("choices").isArray() || resp.path("choices").isEmpty()) {
                throw new IllegalStateException("empty completion");
            }
            return resp.path("choices").get(0).path("message");
        } catch (HttpClientErrorException.TooManyRequests e) {
            long seconds = retryAfterSeconds(e);
            pausedUntil = System.currentTimeMillis() + seconds * 1000;
            log.warn("LLM provider returned 429; using deterministic answers for {} s", seconds);
            throw e;
        }
    }

    private RestClient.RequestBodySpec request() {
        if (props.openAiCompatibleConfigured()) {
            return http.post().uri(props.llmBaseUrl().replaceAll("/+$", "") + "/chat/completions")
                    .header("Authorization", "Bearer " + props.llmApiKey());
        }
        String base = props.azureEndpoint().replaceAll("/+$", "");
        return http.post().uri(base + "/openai/deployments/" + props.azureDeployment() + "/chat/completions?api-version="
                        + props.azureApiVersion())
                .header("api-key", props.azureApiKey());
    }

    private static long retryAfterSeconds(HttpClientErrorException e) {
        try {
            String h = e.getResponseHeaders() == null ? null : e.getResponseHeaders().getFirst("Retry-After");
            if (h != null) {
                return Math.min(3600, Math.max(1, Long.parseLong(h.trim())));
            }
        } catch (NumberFormatException ignored) {
            // HTTP-date form: fall through to the default
        }
        return 60;
    }
}
