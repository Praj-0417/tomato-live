package com.tomato.live.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.support.SupportDtos.ToolUse;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class EtaGuardTest {

    static final ToolUse UNKNOWN = new ToolUse("get_eta", Map.of(), Map.of("eta_available", false));
    static final ToolUse TEN_MIN = new ToolUse("get_eta", Map.of(), Map.of("eta_available", true, "eta_seconds", 600));

    @Test
    void noDurationIsAlwaysFine() {
        assertThat(SupportService.consistentWithEta("Your rider is on the way.", List.of(UNKNOWN))).isTrue();
    }

    @Test
    void inventedDurationWhenEtaUnknownIsRejected() {
        assertThat(SupportService.consistentWithEta("It will arrive in 5 minutes.", List.of(UNKNOWN))).isFalse();
        assertThat(SupportService.consistentWithEta("About 5 mins away.", List.of())).isFalse();
    }

    @Test
    void durationCloseToTheToolEtaIsAccepted() {
        assertThat(SupportService.consistentWithEta("About 10 minutes away.", List.of(TEN_MIN))).isTrue();
        assertThat(SupportService.consistentWithEta("Around 8-12 min.", List.of(TEN_MIN))).isTrue();
    }

    @Test
    void durationFarFromTheToolEtaIsRejected() {
        assertThat(SupportService.consistentWithEta("Arriving in 2 hours.", List.of(TEN_MIN))).isFalse();
        assertThat(SupportService.consistentWithEta("Arriving in 1 minute.", List.of(TEN_MIN))).isFalse();
    }
}
