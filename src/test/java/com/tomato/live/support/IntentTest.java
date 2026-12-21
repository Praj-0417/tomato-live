package com.tomato.live.support;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class IntentTest {

    @Test
    void detectsTheTwoQuestionsFromTheBrief() {
        assertThat(SupportService.intent("where is my order?")).isEqualTo("WHERE_IS_MY_ORDER");
        assertThat(SupportService.intent("Why is it late?")).isEqualTo("WHY_LATE");
        assertThat(SupportService.intent("it's taking so long")).isEqualTo("WHY_LATE");
        assertThat(SupportService.intent("hello")).isEqualTo("GENERAL");
    }
}
