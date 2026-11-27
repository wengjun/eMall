package com.emall.order.job;

import com.emall.common.task.PartitionedShardWorkCoordinator;
import com.emall.order.repository.CompensationCandidate;
import com.emall.order.service.OrderService;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class OrderCompensationJob {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(OrderCompensationJob.class);
    private static final String TASK_NAME = "order.compensation.retry-pending";

    private final OrderService orderService;
    private final PartitionedShardWorkCoordinator workCoordinator;
    private final int maxPartitionsPerRun;
    private final Duration leaseTtl;
    private final java.time.Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public OrderCompensationJob(OrderService orderService, PartitionedShardWorkCoordinator workCoordinator,
            @Value("${emall.jobs.order-compensation.max-partitions-per-run:8}") int maxPartitionsPerRun,
            @Value("${emall.jobs.order-compensation.lease-ttl:30s}") Duration leaseTtl) {
        this(orderService, workCoordinator, maxPartitionsPerRun, leaseTtl, java.time.Clock.systemUTC());
    }

    public OrderCompensationJob(OrderService orderService, PartitionedShardWorkCoordinator workCoordinator,
            int maxPartitionsPerRun, Duration leaseTtl, java.time.Clock clock) {
        this.clock = clock;
        this.orderService = orderService;
        this.workCoordinator = workCoordinator;
        this.maxPartitionsPerRun = maxPartitionsPerRun;
        this.leaseTtl = leaseTtl;
    }

    @Scheduled(fixedDelay = 5000)
    public void retryPendingOrders() {
        retryPendingOrders(100);
    }

    public int retryPendingOrders(int limit) {
        int boundedLimit = Math.max(1, Math.min(limit, 1000));
        int perPartitionLimit = Math.max(1, (boundedLimit + maxPartitionsPerRun - 1) / maxPartitionsPerRun);
        AtomicInteger remaining = new AtomicInteger(boundedLimit);
        return workCoordinator.execute(TASK_NAME, "order_record", maxPartitionsPerRun, leaseTtl, lease -> {
            int requested = Math.min(perPartitionLimit, remaining.get());
            if (requested <= 0) {
                return 0;
            }
            int processed = 0;
            for (CompensationCandidate order : orderService.dueCompensations(requested, clock.instant())) {
                lease.requireValid();
                if (remaining.get() <= 0) {
                    break;
                }
                if (!orderService.claimCompensation(order, clock.instant())) {
                    continue;
                }
                remaining.decrementAndGet();
                try {
                    orderService.retryPending(order.orderId());
                } catch (RuntimeException ex) {
                    LOG.warn("Order {} compensation attempt {} failed", order.orderId(), order.attempts() + 1, ex);
                }
                processed++;
            }
            return processed;
        });
    }
}
