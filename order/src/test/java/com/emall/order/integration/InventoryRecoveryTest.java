package com.emall.order.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.emall.common.api.ErrorCode;
import com.emall.common.exception.BusinessException;
import com.emall.common.rpc.InventoryMutationResult;
import com.emall.common.rpc.InventoryReservationView;
import com.emall.common.rpc.InventoryRpcService;
import com.emall.common.rpc.ReserveInventoryCommand;
import com.emall.common.web.OutboundDeadline;
import com.emall.governance.recovery.AdaptiveRecoveryController;
import com.emall.governance.recovery.AdaptiveRecoveryPolicy;
import com.emall.governance.recovery.DownstreamState;
import java.time.Duration;
import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.common.utils.JsonUtils;
import org.apache.dubbo.rpc.RpcContext;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class InventoryRecoveryTest {
    @Test
    void onlyDubboClientsInitializeTheHeaderCodecBeforeReceivingTraffic() {
        try (var codec = mockStatic(JsonUtils.class)) {
            new InventoryClient(null, null);
            codec.verifyNoInteractions();
            new InventoryClient(null, null, "dubbo");
            codec.verify(JsonUtils::getJson);
        }
    }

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
        server.expect(requestTo(url + "/r/confirm/7/2"))
                .andRespond(withSuccess(error.formatted("CONFIRMED"), MediaType.APPLICATION_JSON));
        server.expect(requestTo(url + "/r/cancel/7/2"))
                .andRespond(withSuccess(error.formatted("RELEASED"), MediaType.APPLICATION_JSON));
        assertThat(client.reserve(new InventoryClient.ReserveInventoryRequest("r", 7, 2)).status())
                .isEqualTo("UNAVAILABLE");
        assertThat(client.confirm("r", 7, 2).status()).isEqualTo("UNAVAILABLE");
        assertThat(client.cancelReservation("r", 7, 2)).isNull();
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
        when(rpc.confirmMatching("r", 7, 2)).thenReturn(new InventoryMutationResult(
                new InventoryReservationView("other", 7, 2, "CONFIRMED", null, null, null, null), null));
        when(rpc.cancelMatching("r", 7, 2)).thenReturn(new InventoryMutationResult(
                new InventoryReservationView("r", 8, 2, "RELEASED", null, null, null, null), null));
        assertThat(client.reserve(new InventoryClient.ReserveInventoryRequest("r", 7, 2)).status())
                .isEqualTo("UNAVAILABLE");
        assertThat(client.confirm("r", 7, 2).status()).isEqualTo("UNAVAILABLE");
        assertThat(client.cancelReservation("r", 7, 2)).isNull();
    }

    @Test
    void onlyOperationalFailuresTripTheRecoveryController() {
        var rpc = mock(InventoryRpcService.class);
        var policy = AdaptiveRecoveryPolicy.standard();
        var recovery = new AdaptiveRecoveryController(policy);
        var client = new InventoryClient(null, recovery, "dubbo");
        ReflectionTestUtils.setField(client, "inventoryRpcService", rpc);
        var accepted = new InventoryReservationView("r", 7, 2, "CONFIRMED", null, null, null, null);
        assertThatThrownBy(() -> new InventoryMutationResult(accepted, ErrorCode.CONFLICT))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new InventoryMutationResult(null, null)).isInstanceOf(IllegalArgumentException.class);
        when(rpc.confirmMatching("r", 7, 1)).thenReturn(new InventoryMutationResult(null, ErrorCode.CONFLICT));
        when(rpc.confirmMatching("r", 7, 2)).thenReturn(new InventoryMutationResult(accepted, null));
        when(rpc.cancelMatching("busy", 7, 2)).thenReturn(new InventoryMutationResult(null, ErrorCode.SYSTEM_BUSY));
        for (int i = 0; i <= policy.failureThreshold(); i++) {
            assertThat(client.confirm("r", 7, 1).reason()).isEqualTo("CONFLICT");
        }
        assertThat(recovery.state()).isEqualTo(DownstreamState.CLOSED);
        assertThat(client.confirm("r", 7, 2).confirmed()).isTrue();
        for (int i = 0; i < policy.failureThreshold(); i++) {
            assertThat(client.cancelReservation("busy", 7, 2)).isNull();
        }
        assertThat(recovery.state()).isEqualTo(DownstreamState.OPEN);
        assertThat(client.confirm("r", 7, 2).reason()).isEqualTo("DOWNSTREAM_RECOVERING");
        org.mockito.Mockito.verify(rpc).confirmMatching("r", 7, 2);
    }

    @Test
    void dubboUsesRemainingCheckoutTimeAndDoesNotLeakTheAttachment() {
        var rpc = mock(InventoryRpcService.class);
        var client =
                new InventoryClient(null, new AdaptiveRecoveryController(AdaptiveRecoveryPolicy.standard()), "dubbo");
        ReflectionTestUtils.setField(client, "inventoryRpcService", rpc);
        when(rpc.confirmMatching("test", 1, 1)).thenAnswer(invocation -> {
            var timeout = RpcContext.getClientAttachment().getObjectAttachment(CommonConstants.TIMEOUT_KEY);
            assertThat((Integer) timeout).isBetween(1, 250);
            return new InventoryMutationResult(
                    new InventoryReservationView("test", 1, 1, "CONFIRMED", null, null, null, null), null);
        });
        try (var deadline = OutboundDeadline.start(Duration.ofMillis(250))) {
            assertThat(client.confirm("test", 1, 1).confirmed()).isTrue();
        }
        assertThat(RpcContext.getClientAttachment().getObjectAttachment(CommonConstants.TIME_COUNTDOWN_KEY)).isNull();
        assertThat(RpcContext.getClientAttachment().getObjectAttachment(CommonConstants.TIMEOUT_KEY)).isNull();
        try (var deadline = OutboundDeadline.start(Duration.ofNanos(1))) {
            assertThatThrownBy(() -> client.confirm("expired", 1, 1)).isInstanceOf(BusinessException.class);
        }
        org.mockito.Mockito.verify(rpc).confirmMatching("test", 1, 1);
        verifyNoMoreInteractions(rpc);
    }
}
