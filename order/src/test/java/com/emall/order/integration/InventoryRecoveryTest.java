package com.emall.order.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.emall.common.exception.BusinessException;
import com.emall.common.rpc.InventoryReservationView;
import com.emall.common.rpc.InventoryRpcService;
import com.emall.common.rpc.ReserveInventoryCommand;
import com.emall.common.web.OutboundDeadline;
import com.emall.governance.recovery.AdaptiveRecoveryController;
import com.emall.governance.recovery.AdaptiveRecoveryPolicy;
import java.time.Duration;
import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.rpc.RpcContext;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class InventoryRecoveryTest {
    @Test
    void failedHttpEnvelopesCannotAuthorizeTheAttachedInventoryState() {
        String url = "http://inventory/api/inventory/reservations";
        var builder = RestClient.builder().baseUrl("http://inventory");
        var server = MockRestServiceServer.bindTo(builder).build();
        var client =
                new InventoryClient(builder.build(), new AdaptiveRecoveryController(AdaptiveRecoveryPolicy.standard()));
        String error = """
                {"success":false,"data":{"requestId":"r","skuId":7,"quantity":2,"status":"%s"}}
                """;
        server.expect(requestTo(url)).andRespond(withSuccess(error.formatted("RESERVED"), MediaType.APPLICATION_JSON));
        server.expect(requestTo(url + "/r/confirm"))
                .andRespond(withSuccess(error.formatted("CONFIRMED"), MediaType.APPLICATION_JSON));
        server.expect(requestTo(url + "/r/cancel/7"))
                .andRespond(withSuccess(error.formatted("RELEASED"), MediaType.APPLICATION_JSON));
        assertThat(client.reserve(new InventoryClient.ReserveInventoryRequest("r", 7, 2)).status())
                .isEqualTo("UNAVAILABLE");
        assertThat(client.confirm("r").status()).isEqualTo("UNAVAILABLE");
        assertThat(client.cancelReservation("r", 7)).isNull();
        server.verify();
    }

    @Test
    void dubboRejectsResponsesForAnotherReservationOrSku() {
        var rpc = mock(InventoryRpcService.class);
        var client =
                new InventoryClient(null, new AdaptiveRecoveryController(AdaptiveRecoveryPolicy.standard()), "dubbo");
        ReflectionTestUtils.setField(client, "inventoryRpcService", rpc);
        when(rpc.reserve(new ReserveInventoryCommand("r", 7, 2)))
                .thenReturn(new InventoryReservationView("r", 7, 3, "RESERVED", null, null, null, null));
        when(rpc.confirm("r"))
                .thenReturn(new InventoryReservationView("other", 7, 2, "CONFIRMED", null, null, null, null));
        when(rpc.cancelReservation("r", 7))
                .thenReturn(new InventoryReservationView("r", 8, 2, "RELEASED", null, null, null, null));
        assertThat(client.reserve(new InventoryClient.ReserveInventoryRequest("r", 7, 2)).status())
                .isEqualTo("UNAVAILABLE");
        assertThat(client.confirm("r").status()).isEqualTo("UNAVAILABLE");
        assertThat(client.cancelReservation("r", 7)).isNull();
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
