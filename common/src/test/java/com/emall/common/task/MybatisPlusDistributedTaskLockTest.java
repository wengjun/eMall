package com.emall.common.task;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import java.time.Duration;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.dao.DuplicateKeyException;

class MybatisPlusDistributedTaskLockTest {
    private final ScheduledTaskLockMapper taskLockMapper = mock(ScheduledTaskLockMapper.class);
    private final MybatisPlusDistributedTaskLock taskLock =
            new MybatisPlusDistributedTaskLock(taskLockMapper, "node-a");

    @Test
    void acquiresNewLeaseWithASeparateTokenForEachAcquisition() {
        when(taskLockMapper.insertLease(anyString(), anyString(), anyLong())).thenReturn(1);
        var ttl = Duration.ofSeconds(30);
        var first = taskLock.tryLock("publish", ttl).orElseThrow();
        verify(taskLockMapper).insertLease("publish", first.ownerToken(), 30_000_000L);
        when(taskLockMapper.update(isNull(), anyWrapper())).thenReturn(1);
        var second = taskLock.tryLock("publish", ttl).orElseThrow();
        assertThat(second.ownerToken()).isNotEqualTo(first.ownerToken());
    }

    @Test
    void returnsNoLeaseWhenAnotherHolderWins() {
        when(taskLockMapper.insertLease(anyString(), anyString(), anyLong()))
                .thenThrow(new DuplicateKeyException("busy"));
        assertThat(taskLock.tryLock("publish", Duration.ofSeconds(30))).isEmpty();
    }

    @Test
    void shouldPreferMybatisPlusTaskLockWhenSqlSessionTemplateExists() {
        Configuration configuration = mock(Configuration.class);
        SqlSessionFactory sqlSessionFactory = mock(SqlSessionFactory.class);
        SqlSessionTemplate sqlSessionTemplate = mock(SqlSessionTemplate.class);
        when(sqlSessionTemplate.getSqlSessionFactory()).thenReturn(sqlSessionFactory);
        when(sqlSessionFactory.getConfiguration()).thenReturn(configuration);
        when(configuration.hasMapper(ScheduledTaskLockMapper.class)).thenReturn(false);
        when(sqlSessionTemplate.getMapper(ScheduledTaskLockMapper.class)).thenReturn(taskLockMapper);

        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(MybatisPlusTaskLockAutoConfiguration.class,
                        TaskLockAutoConfiguration.class))
                .withBean(SqlSessionTemplate.class, () -> sqlSessionTemplate).run(context -> {
                    assertThat(context).hasSingleBean(DistributedTaskLock.class);
                    assertThat(context.getBean(DistributedTaskLock.class))
                            .isInstanceOf(MybatisPlusDistributedTaskLock.class);
                });

        verify(configuration).addMapper(ScheduledTaskLockMapper.class);
    }

    @SuppressWarnings("unchecked")
    private Wrapper<ScheduledTaskLockRecord> anyWrapper() {
        return any(Wrapper.class);
    }
}
