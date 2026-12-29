package com.emall.common.id;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.emall.common.id.WorkerWindowAuthority.Window;
import com.emall.common.sharding.ShardRoutingAutoConfiguration;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

class WorkerWindowTest {
    @Test
    void chartEnvironmentEnablesLeasingAndNeverFallsBackToAPermanentWorker() {
        new ApplicationContextRunner()
                .withConfiguration(
                        AutoConfigurations.of(ShardRoutingAutoConfiguration.class, SnowflakeIdAutoConfiguration.class))
                .withInitializer(context -> context.getEnvironment().getPropertySources()
                        .addFirst(new SystemEnvironmentPropertySource("systemEnvironment",
                                Map.of("EMALL_ID_LEASE_ENABLED", "true"))))
                .withBean(StringRedisTemplate.class, this::redis).run(context -> {
                    assertThat(context.getBean(SnowflakeIdProperties.class).isLeaseEnabled()).isTrue();
                    assertThatThrownBy(() -> context.getBean(SnowflakeIdGenerator.class))
                            .hasRootCauseMessage("Snowflake worker leasing requires a shared route directory");
                });
    }

    @Test
    void checkingTheEncodedTimestampDoesNotRequireAnotherNetworkCall() {
        var checks = new AtomicInteger();
        var receipt = new AtomicReference<Window>();
        try (var lease = new RedisWorkerIdLease(redis(), window -> {
            checks.incrementAndGet();
            receipt.set(window);
            return true;
        }, properties())) {
            var grant = receipt.get();
            assertThat(grant.workerId()).isEqualTo(77);
            var generator = new SnowflakeIdGenerator(77, lease, grant::startMillis, 0);
            long first = generator.nextId();
            for (int i = 1; i < 4096; i++) {
                assertThat(generator.nextId()).isEqualTo(first + i);
            }
            assertThat(checks).hasValue(1);
            assertThatThrownBy(() -> lease.assertValidAt(grant.startMillis() - 1))
                    .isInstanceOf(IllegalStateException.class);
            lease.assertValidAt(grant.endMillis() - 1);
            assertThatThrownBy(() -> lease.assertValidAt(grant.endMillis())).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void boundsDirectoryTrafficWhenThePromotedRedisIsEmpty() {
        var attempts = new AtomicInteger();
        assertThatThrownBy(() -> new RedisWorkerIdLease(redis(), window -> {
            attempts.incrementAndGet();
            return false;
        }, new SnowflakeIdProperties())).hasMessageContaining("allocation budget");
        assertThat(attempts).hasValue(8);
    }

    @Test
    void doesNotStartIssuingAfterTheAcquisitionBudgetIsSpent() {
        var ticker = new AtomicLong();
        assertThatThrownBy(() -> new RedisWorkerIdLease(redis(), window -> {
            ticker.set(Duration.ofSeconds(45).toNanos());
            return true;
        }, properties(), ticker::get)).hasMessageContaining("expired during allocation");
    }

    @Test
    void timedOutRenewalKeepsOnlyTheOldWindowAndExplicitDenialRevokesIt() {
        var granted = new AtomicReference<Window>();
        var attempts = new AtomicInteger();
        try (var lease = new RedisWorkerIdLease(redis(), request -> {
            if (attempts.incrementAndGet() == 1) {
                granted.set(request);
                return true;
            }
            assertThat(request.holder()).isEqualTo(granted.get().holder());
            if (attempts.get() == 2) {
                throw new IllegalStateException("response lost");
            }
            return false;
        }, properties())) {
            lease.renewSafely();
            lease.assertValidAt(granted.get().startMillis());
            assertThatThrownBy(() -> lease.assertValidAt(granted.get().endMillis()))
                    .isInstanceOf(IllegalStateException.class);
            lease.renewSafely();
            assertThat(attempts).hasValue(3);
            assertThatThrownBy(lease::assertValid).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void rejectsInvalidSlotsEmptyWindowsAndUnboundedGrants() {
        UUID token = UUID.randomUUID();
        assertThatThrownBy(() -> new Window(1024, token, 10, 20)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Window(0, token, 20, 20)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Window(0, token, 10, 400_000)).isInstanceOf(IllegalArgumentException.class);
    }

    private SnowflakeIdProperties properties() {
        var properties = new SnowflakeIdProperties();
        properties.setWorkerId(77L);
        return properties;
    }

    @SuppressWarnings("unchecked")
    private StringRedisTemplate redis() {
        var redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);
        when(redis.execute(any(RedisScript.class), anyList(), anyString(), anyString())).thenReturn(1L);
        return redis;
    }
}
