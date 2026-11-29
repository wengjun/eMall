package com.emall.order.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.kafka.listener.ContainerProperties.AckMode;

class PaymentBrokerSettingsTest {
    @Test
    void readsRetainedPaymentsWhenNoOffsetExistsAndAcknowledgesOnlyAfterProcessing() throws Exception {
        var settings = PaymentBrokerListener.orderSettings();
        assertThat(settings.getConsumer().getAutoOffsetReset()).isEqualTo("earliest");
        assertThat(settings.getConsumer().getEnableAutoCommit()).isFalse();
        assertThat(settings.getListener().getAckMode()).isEqualTo(AckMode.BATCH);
    }
}
