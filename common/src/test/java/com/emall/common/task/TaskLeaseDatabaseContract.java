package com.emall.common.task;

import static org.assertj.core.api.Assertions.assertThat;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

abstract class TaskLeaseDatabaseContract {
    abstract DataSource database();

    @Test
    void exactlyOneWorkerWinsAndAnExpiredHandleCannotAffectItsSuccessor() throws Exception {
        var db = database();
        new ResourceDatabasePopulator(new FileSystemResource(
                Path.of("..", "order", "src", "main", "resources", "db", "migration", "V2__scheduled_task_lock.sql")))
                .execute(db);
        // The same diagnostic owner simulates an overlapping invocation on a restarted
        // worker.
        var first = worker(db);
        var second = worker(db);
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        var ttl = Duration.ofMinutes(1);
        String name = "orders.recover.partition-1023";
        try {
            var a = pool.submit(() -> compete(first, name, ttl, ready, start));
            var b = pool.submit(() -> compete(second, name, ttl, ready, start));
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            var acquired = java.util.stream.Stream.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS))
                    .flatMap(Optional::stream).toList();
            assertThat(acquired).hasSize(1);
            var old = acquired.get(0);
            assertThat(second.tryLock(name, ttl)).isEmpty();
            var sql = new JdbcTemplate(db);
            sql.update("UPDATE scheduled_task_lock SET locked_until=CURRENT_TIMESTAMP(6) WHERE lock_name=?", name);
            assertThat(first.renew(old, ttl)).isFalse();
            var next = second.tryLock(name, ttl).orElseThrow();
            assertThat(next.ownerToken()).isNotEqualTo(old.ownerToken());
            assertThat(first.renew(old, ttl)).isFalse();
            first.unlock(old);
            assertThat(first.tryLock(name, ttl)).isEmpty();
            assertThat(second.renew(next, ttl)).isTrue();
            second.unlock(next);
            assertThat(first.tryLock(name, ttl)).isPresent();
        } finally {
            start.countDown();
            pool.shutdownNow();
        }
    }

    private Optional<DistributedTaskLock.Lease> compete(DistributedTaskLock lock, String name, Duration ttl,
            CountDownLatch ready, CountDownLatch start) throws InterruptedException {
        ready.countDown();
        if (!start.await(10, TimeUnit.SECONDS)) {
            throw new IllegalStateException("workers did not start");
        }
        return lock.tryLock(name, ttl);
    }

    private DistributedTaskLock worker(DataSource db) throws Exception {
        var config = new MybatisConfiguration();
        config.addMapper(ScheduledTaskLockMapper.class);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(db);
        factory.setConfiguration(config);
        var session = new SqlSessionTemplate(factory.getObject());
        return new MybatisPlusDistributedTaskLock(session.getMapper(ScheduledTaskLockMapper.class), "worker");
    }
}
