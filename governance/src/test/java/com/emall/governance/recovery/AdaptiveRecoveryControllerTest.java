package com.emall.governance.recovery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class AdaptiveRecoveryControllerTest {
    @Test
    void lateProbesCannotPromoteOrConsumeSlotsInANewRecoveryGeneration() {
        var clock = mock(Clock.class);
        when(clock.instant()).thenReturn(Instant.EPOCH);
        var policy = new AdaptiveRecoveryPolicy(1, 1, Duration.ofSeconds(1), 0.5, 0.5, 4, 8, Duration.ofSeconds(1),
                Duration.ofSeconds(5));
        var gate = new AdaptiveRecoveryController(policy, clock);
        gate.tryAcquire(false).complete(false);
        assertThat(gate.tryAcquire(false)).isNull();
        when(clock.instant()).thenReturn(Instant.EPOCH.plusSeconds(1));
        var stale = gate.tryAcquire(true);
        gate.tryAcquire(true).complete(false);
        when(clock.instant()).thenReturn(Instant.EPOCH.plusSeconds(2));
        var next = gate.tryAcquire(false);
        assertThat(next).isNotNull();
        stale.complete(true);
        stale.close();
        assertThat(gate.tryAcquire(false)).isNull();
        next.close();
        next.complete(true);
        when(clock.instant()).thenReturn(Instant.EPOCH.plusSeconds(3));
        assertThat(admitted(gate, false)).isTrue();
        assertThat(gate.allowedTrafficRatio()).isEqualTo(0.5);
    }

    @Test
    void probesHaveConcurrencyAndRateLimitsAndLeaveRoomForConfirmation() {
        var clock = mock(Clock.class);
        when(clock.instant()).thenReturn(Instant.EPOCH);
        var policy = new AdaptiveRecoveryPolicy(1, 2, Duration.ofSeconds(1), 0.5, 0.5, 4, 8, Duration.ofSeconds(1),
                Duration.ofSeconds(5));
        var gate = new AdaptiveRecoveryController(policy, clock);
        gate.execute(false, () -> false, Boolean.TRUE::equals, () -> false);
        assertThat(gate.state()).isEqualTo(DownstreamState.OPEN);
        when(clock.instant()).thenReturn(Instant.EPOCH.plusSeconds(2));
        gate.execute(false, () -> {
            assertThat(admitted(gate, false)).isFalse();
            assertThat(admitted(gate, true)).isTrue();
            return true;
        }, Boolean.TRUE::equals, () -> false);
        assertThat(admitted(gate, false)).isTrue();
        assertThat(admitted(gate, false)).isFalse();
        assertThat(admitted(gate, true)).isTrue();
        assertThat(admitted(gate, true)).isFalse();
        assertThat(gate.allowedTrafficRatio()).isEqualTo(0.5);
        when(clock.instant()).thenReturn(Instant.EPOCH.plusSeconds(3));
        assertThat(admitted(gate, true)).isTrue();
        assertThat(gate.allowedTrafficRatio()).isEqualTo(1);
        assertThat(gate.state()).isEqualTo(DownstreamState.HALF_OPEN);
        when(clock.instant()).thenReturn(Instant.EPOCH.plusSeconds(4));
        assertThat(admitted(gate, true)).isTrue();
        assertThat(gate.state()).isEqualTo(DownstreamState.CLOSED);
    }

    private boolean admitted(AdaptiveRecoveryController gate, boolean priority) {
        return gate.execute(priority, () -> true, Boolean.TRUE::equals, () -> false);
    }
}
