package com.emall.order.job;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.emall.common.sharding.ShardRouteIndex;
import com.emall.common.task.PartitionedShardWorkCoordinator;
import com.emall.order.repository.OrderRouteEntity;
import com.emall.order.repository.OrderRouteMapper;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "emall.storage", havingValue = "jdbc", matchIfMissing = true)
public class OrderRoutePublicationJob {
    private static final Logger LOG = LoggerFactory.getLogger(OrderRoutePublicationJob.class);
    private final OrderRouteMapper mapper;
    private final ShardRouteIndex directory;
    private final PartitionedShardWorkCoordinator coordinator;

    public OrderRoutePublicationJob(OrderRouteMapper mapper, ShardRouteIndex directory,
            PartitionedShardWorkCoordinator coordinator) {
        this.mapper = mapper;
        this.directory = directory;
        this.coordinator = coordinator;
    }

    @Scheduled(fixedDelayString = "${emall.jobs.order-route.delay-ms:5000}")
    public void recover() {
        coordinator.execute("order.route.publish", "order_route_index", 8, Duration.ofSeconds(30), lease -> {
            LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC).truncatedTo(java.time.temporal.ChronoUnit.MICROS);
            var due = mapper.selectList(new QueryWrapper<OrderRouteEntity>().le("publish_due_at", now)
                    .orderByAsc("publish_due_at", "order_id").last("LIMIT 100"));
            int completed = 0;
            for (var row : due) {
                lease.requireValid();
                LocalDateTime retry = now.plusSeconds(60);
                if (mapper.update(null, new UpdateWrapper<OrderRouteEntity>().eq("order_id", row.getOrderId())
                        .eq("publish_due_at", row.getPublishDueAt()).set("publish_due_at", retry)) != 1) {
                    continue;
                }
                try {
                    var created = row.getCreatedAt().toInstant(ZoneOffset.UTC);
                    directory.publishCommittedUnique("order-id", row.getOrderId().toString(), row.getUserId(), created);
                    directory.publishCommittedUnique("order-request", row.getRequestId(), row.getUserId(), created);
                    mapper.update(null, new UpdateWrapper<OrderRouteEntity>().eq("order_id", row.getOrderId())
                            .eq("publish_due_at", retry).set("publish_due_at", null));
                    completed++;
                } catch (RuntimeException ex) {
                    LOG.warn("Route publication pending for order {}", row.getOrderId(), ex);
                }
            }
            return completed;
        });
    }
}
