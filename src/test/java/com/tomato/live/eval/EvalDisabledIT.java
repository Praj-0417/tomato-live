package com.tomato.live.eval;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.support.IntegrationTest;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

/** With EVAL_ENABLED=false the eval hook does not exist at all. */
@TestPropertySource(properties = "app.eval.enabled=false")
class EvalDisabledIT extends IntegrationTest {

    @Test
    void evalActorsIs404WhenDisabled() {
        var r = api.post("/api/eval/actors", Map.of("riders", 1), null);
        assertThat(r.status()).isEqualTo(404);
        assertThat(r.body().get("error").get("code").asString()).isNotBlank();
    }
}
