package com.tomato.live.support;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param llmBaseUrl        any OpenAI-compatible API, e.g. https://generativelanguage.googleapis.com/v1beta/openai
 *                          (env LLM_BASE_URL); preferred over Azure when set with a key and model
 * @param llmApiKey         sent as "Authorization: Bearer" (env LLM_API_KEY)
 * @param llmModel          model name (env LLM_MODEL)
 * @param llmRequestsPerMinute model calls allowed per minute across the app (free tiers are small)
 * @param llmRequestsPerDay    model calls allowed per day across the app
 * @param azureEndpoint     e.g. https://my-resource.openai.azure.com (env AZURE_OPENAI_ENDPOINT)
 * @param azureApiKey       env AZURE_OPENAI_API_KEY
 * @param azureDeployment   chat model deployment name (env AZURE_OPENAI_DEPLOYMENT)
 * @param azureApiVersion   env AZURE_OPENAI_API_VERSION
 * @param llmTimeout        per-call timeout; on timeout the deterministic answer is used
 * @param paymentGrace      placed-but-unpaid longer than this counts as PAYMENT_PENDING delay
 * @param acceptSla         paid order not accepted by the restaurant within this → RESTAURANT_SLOW
 * @param prepSla           accepted but not READY within this → RESTAURANT_SLOW
 * @param assignSla         READY without a rider for longer than this → NO_RIDER_AVAILABLE / HIGH_DEMAND
 * @param pickupSla         rider assigned but order not picked up within this → RIDER_DELAYED
 * @param deliverySla       picked up but not delivered within this → RIDER_DELAYED
 * @param highDemandBacklog this many READY-but-unassigned orders system-wide means HIGH_DEMAND
 */
@ConfigurationProperties(prefix = "app.support")
public record SupportProperties(String llmBaseUrl, String llmApiKey, String llmModel, int llmRequestsPerMinute,
                                int llmRequestsPerDay, String azureEndpoint, String azureApiKey, String azureDeployment, String azureApiVersion,
                                Duration llmTimeout, Duration paymentGrace, Duration acceptSla, Duration prepSla,
                                Duration assignSla, Duration pickupSla, Duration deliverySla, int highDemandBacklog) {

    public SupportProperties {
        azureApiVersion = azureApiVersion == null || azureApiVersion.isBlank() ? "2024-10-21" : azureApiVersion;
        llmTimeout = llmTimeout == null ? Duration.ofSeconds(10) : llmTimeout;
        llmRequestsPerMinute = llmRequestsPerMinute <= 0 ? 12 : llmRequestsPerMinute;
        llmRequestsPerDay = llmRequestsPerDay <= 0 ? 450 : llmRequestsPerDay;
        paymentGrace = paymentGrace == null ? Duration.ofMinutes(5) : paymentGrace;
        acceptSla = acceptSla == null ? Duration.ofMinutes(5) : acceptSla;
        prepSla = prepSla == null ? Duration.ofMinutes(20) : prepSla;
        assignSla = assignSla == null ? Duration.ofMinutes(2) : assignSla;
        pickupSla = pickupSla == null ? Duration.ofMinutes(20) : pickupSla;
        deliverySla = deliverySla == null ? Duration.ofMinutes(40) : deliverySla;
        highDemandBacklog = highDemandBacklog <= 0 ? 20 : highDemandBacklog;
    }

    public boolean llmConfigured() {
        return openAiCompatibleConfigured() || azureConfigured();
    }

    public boolean openAiCompatibleConfigured() {
        return notBlank(llmBaseUrl) && notBlank(llmApiKey) && notBlank(llmModel);
    }

    public boolean azureConfigured() {
        return notBlank(azureEndpoint) && notBlank(azureApiKey) && notBlank(azureDeployment);
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }
}
