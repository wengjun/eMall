package com.emall.order.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.emall.common.exception.BusinessException;
import com.emall.common.rpc.InventoryReservationView;
import com.emall.common.rpc.InventoryRpcService;
import com.emall.common.web.OutboundDeadline;
import com.emall.governance.recovery.AdaptiveRecoveryController;
import com.emall.governance.recovery.AdaptiveRecoveryPolicy;
import com.emall.governance.recovery.DownstreamState;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.rpc.RpcContext;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class InventoryRecoveryTest {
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

    @Test
    void dubboUsesRemainingCheckoutTimeAndDoesNotLeakTheAttachment() {
        var rpc = mock(InventoryRpcService.class);
        var client =
                new InventoryClient(null, new AdaptiveRecoveryController(AdaptiveRecoveryPolicy.standard()), "dubbo");
        ReflectionTestUtils.setField(client, "inventoryRpcService", rpc);
        when(rpc.confirm("test")).thenAnswer(invocation -> {
            var timeout = RpcContext.getClientAttachment().getObjectAttachment(CommonConstants.TIMEOUT_KEY);
            assertThat((Integer) timeout).isBetween(1, 250);
            return new InventoryReservationView("test", 1, 1, "CONFIRMED", null, null, null, null);
        });
        try (var deadline = OutboundDeadline.start(Duration.ofMillis(250))) {
            assertThat(client.confirm("test").confirmed()).isTrue();
        }
        assertThat(RpcContext.getClientAttachment().getObjectAttachment(CommonConstants.TIME_COUNTDOWN_KEY)).isNull();
        assertThat(RpcContext.getClientAttachment().getObjectAttachment(CommonConstants.TIMEOUT_KEY)).isNull();
        try (var deadline = OutboundDeadline.start(Duration.ofNanos(1))) {
            assertThatThrownBy(() -> client.confirm("expired")).isInstanceOf(BusinessException.class);
        }
        org.mockito.Mockito.verify(rpc).confirm("test");
        verifyNoMoreInteractions(rpc);
    }
}
