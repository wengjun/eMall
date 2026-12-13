package com.emall.inventory.messaging;

import com.emall.testsupport.PackagedTradeService;
import java.io.IOException;
import java.nio.file.Path;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

final class PackagedInventoryNode extends PackagedTradeService {
    PackagedInventoryNode(Path jar, String id, Path work, DriverManagerDataSource db, String broker)
            throws IOException {
        super(jar, id, work, db, broker, "--spring.kafka.consumer.group-id=" + InventoryRollingUpgradeIT.GROUP,
                "--spring.kafka.consumer.client-id=" + id, "--spring.kafka.consumer.auto-offset-reset=earliest",
                "--spring.kafka.consumer.properties.session.timeout.ms=10000",
                "--spring.kafka.consumer.properties.heartbeat.interval.ms=2000",
                "--spring.kafka.listener.ack-mode=record",
                "--emall.events.order-topic=" + InventoryRollingUpgradeIT.TOPIC,
                "--emall.id.worker-id=" + (id.equals("roll-old") ? 51 : 52));
    }

    static byte[] guardBytecode(Path jar) throws IOException {
        return commonBytecode(jar, "com.emall.common.messaging.MybatisPlusAggregateVersionGuard");
    }
}
