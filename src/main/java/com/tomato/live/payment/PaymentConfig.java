package com.tomato.live.payment;

import java.time.Clock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class PaymentConfig {

    @Bean
    WebhookSignatureVerifier webhookSignatureVerifier(@Value("${app.payment.webhook-secret}") String secret,
                                                      @Value("${app.payment.tolerance-seconds:300}") long tolerance) {
        return new WebhookSignatureVerifier(secret, tolerance, Clock.systemUTC());
    }
}
