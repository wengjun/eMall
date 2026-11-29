package com.emall.common.task;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;

class ScheduleDelaysTest {
    @ParameterizedTest
    @CsvSource({"30s,30000", "1h,3600000", "PT1H,3600000", "1500,1500", "200ms,200"})
    void acceptsBootAndSchedulerDurations(String configured, long expected) {
        var delays = new ScheduleDelays(new MockEnvironment().withProperty("delay", configured));
        assertThat(delays.millis("delay", 1000)).isEqualTo(expected);
    }

    @Test
    void defaultsToMilliseconds() {
        assertThat(new ScheduleDelays(new MockEnvironment()).millis("delay", 1000)).isEqualTo(1000);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1s", "500us", "yesterday", "99999999999999999d"})
    void refusesAnUnusableDelay(String configured) {
        var delays = new ScheduleDelays(new MockEnvironment().withProperty("delay", configured));
        assertThatThrownBy(() -> delays.millis("delay", 1000)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("delay");
    }
}
