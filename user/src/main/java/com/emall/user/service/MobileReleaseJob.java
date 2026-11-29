package com.emall.user.service;

import com.emall.common.metrics.BusinessMetrics;
import com.emall.common.sharding.ShardRouteIndex;
import com.emall.common.task.PartitionedShardWorkCoordinator;
import com.emall.user.repository.UserRepository;
import java.time.Duration;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class MobileReleaseJob {
    private final UserRepository users;
    private final ShardRouteIndex routes;
    private final PartitionedShardWorkCoordinator coordinator;
    private final BusinessMetrics metrics;

    public MobileReleaseJob(UserRepository users, ShardRouteIndex routes, PartitionedShardWorkCoordinator coordinator,
            BusinessMetrics metrics) {
        this.users = users;
        this.routes = routes;
        this.coordinator = coordinator;
        this.metrics = metrics;
    }

    @Scheduled(fixedDelayString = "#{@emallScheduleDelays.millis('emall.user.release-delay', 2000)}",
            initialDelayString = "#{@emallScheduleDelays.millis('emall.user.release-delay', 2000)}")
    public void recover() {
        coordinator.execute("user.mobile-release", "user_account", 4, Duration.ofSeconds(30), lease -> {
            int completed = 0;
            for (var release : users.dueReleases(20)) {
                lease.requireValid();
                var claim = users.claimRelease(release);
                if (claim.isEmpty()) {
                    continue;
                }
                try {
                    routes.releaseErasedMobile(release.lookupHash(), release.userId());
                } catch (RuntimeException ex) {
                    metrics.increment("emall.user.mobile.release", "result", "retry");
                    continue;
                }
                lease.requireValid();
                if (!users.completeRelease(claim.get())) {
                    metrics.increment("emall.user.mobile.release", "result", "lost-claim");
                    continue;
                }
                metrics.increment("emall.user.mobile.release", "result", "completed");
                completed++;
            }
            return completed;
        });
    }
}
