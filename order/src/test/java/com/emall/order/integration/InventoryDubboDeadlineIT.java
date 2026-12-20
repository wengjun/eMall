package com.emall.order.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.emall.common.rpc.InventoryRpcService;
import com.emall.common.web.OutboundDeadline;
import com.emall.governance.recovery.AdaptiveRecoveryController;
import com.emall.governance.recovery.AdaptiveRecoveryPolicy;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.TimeoutCountDown;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.ProtocolConfig;
import org.apache.dubbo.config.ReferenceConfig;
import org.apache.dubbo.config.RegistryConfig;
import org.apache.dubbo.config.ServiceConfig;
import org.apache.dubbo.config.bootstrap.DubboBootstrap;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class InventoryDubboDeadlineIT {
    @Test
    void slowTripleProviderCannotConsumeASecondFullRpcTimeout() throws Exception {
        int port;
        try (var socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var transmittedTimeout = new AtomicLong(-1);
        var providerFinished = new AtomicBoolean();
        var provider = mock(InventoryRpcService.class);
        when(provider.confirmMatching("slow", 7, 2)).thenAnswer(invocation -> {
            var countdown = (TimeoutCountDown) RpcContext.getServerAttachment()
                    .getObjectAttachment(CommonConstants.TIME_COUNTDOWN_KEY);
            transmittedTimeout.set(countdown.getTimeoutInMilli());
            entered.countDown();
            release.await(10, TimeUnit.SECONDS);
            providerFinished.set(true);
            return null;
        });
        var service = new ServiceConfig<InventoryRpcService>();
        service.setInterface(InventoryRpcService.class);
        service.setRef(provider);
        var ref = new ReferenceConfig<InventoryRpcService>();
        ref.setInterface(InventoryRpcService.class);
        ref.setUrl("tri://127.0.0.1:" + port);
        ref.setScope("remote");
        ref.setRetries(0);
        // Allow transport startup during the fixture call; InventoryClient sets its own
        // per-call deadline.
        ref.setTimeout(10000);
        var app = new ApplicationConfig("inventory-deadline-it");
        app.setQosEnable(false);
        var protocol = new ProtocolConfig("tri", port);
        protocol.setHost("127.0.0.1");
        var bootstrap = DubboBootstrap.newInstance();
        try {
            bootstrap.application(app).registry(new RegistryConfig("N/A")).protocol(protocol).service(service)
                    .reference(ref).start();
            var remote = ref.get();
            remote.confirmMatching("warmup", 7, 2);
            var client = new InventoryClient(null, new AdaptiveRecoveryController(AdaptiveRecoveryPolicy.standard()),
                    "dubbo");
            ReflectionTestUtils.setField(client, "inventoryRpcService", remote);
            try (var deadline = OutboundDeadline.start(Duration.ofMillis(1000))) {
                assertThatThrownBy(() -> client.confirm("slow", 7, 2)).isInstanceOf(RuntimeException.class);
            }
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(transmittedTimeout.get()).isBetween(1L, 1000L);
            assertThat(providerFinished).isFalse();
        } finally {
            release.countDown();
            bootstrap.destroy();
        }
    }
}
