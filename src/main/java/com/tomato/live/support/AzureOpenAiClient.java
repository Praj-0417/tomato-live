package com.tomato.live.support;

import java.net.http.HttpClient;
import java.util.List;
import java.util.Map;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;

/**
 * Adapter over Azure OpenAI chat completions with tool calling. Kept tiny on
 * purpose: one POST, no SDK. Any failure (missing config, timeout, 4xx/5xx) is thrown
 * and the caller falls back to the deterministic answer.
 */
@Component
public class AzureOpenAiClient {

    private final SupportProperties props;
    private final RestClient http;

    public AzureOpenAiClient(SupportProperties props) {
        this.props = props;
        JdkClientHttpRequestFactory rf = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(props.llmTimeout()).build());
        rf.setReadTimeout(props.llmTimeout());
        this.http = RestClient.builder().requestFactory(rf).build();
    }

    public boolean enabled() {
        return props.llmConfigured();
    }

    /** Returns the first choice's message node: either content or tool_calls. */
    public JsonNode chat(List<Map<String, Object>> messages, List<Map<String, Object>> tools) {
        String base = props.azureEndpoint().replaceAll("/+$", "");
        String url = base + "/openai/deployments/" + props.azureDeployment() + "/chat/completions?api-version="
                + props.azureApiVersion();
        JsonNode resp = http.post().uri(url)
                .header("api-key", props.azureApiKey())
                .body(Map.of("messages", messages, "tools", tools, "tool_choice", "auto", "temperature", 0))
                .retrieve()
                .body(JsonNode.class);
        if (resp == null || !resp.path("choices").isArray() || resp.path("choices").isEmpty()) {
            throw new IllegalStateException("empty completion");
        }
        return resp.path("choices").get(0).path("message");
    }
}
