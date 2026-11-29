package com.emall.common.task;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;

public interface ScheduledTaskLockMapper extends BaseMapper<ScheduledTaskLockRecord> {
    @Insert("""
            INSERT INTO scheduled_task_lock (lock_name, owner_id, locked_until, updated_at)
            VALUES (#{name}, #{owner}, TIMESTAMPADD(MICROSECOND, #{micros}, CURRENT_TIMESTAMP(6)), CURRENT_TIMESTAMP(6))
            """)
    int insertLease(@Param("name") String name, @Param("owner") String owner, @Param("micros") long micros);
}
