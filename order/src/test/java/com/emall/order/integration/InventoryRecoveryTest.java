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
import java.time.Duration;
import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.rpc.RpcContext;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class InventoryRecoveryTest {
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
