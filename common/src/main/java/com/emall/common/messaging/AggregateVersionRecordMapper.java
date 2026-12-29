package com.emall.common.messaging;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface AggregateVersionRecordMapper extends BaseMapper<AggregateVersionRecord> {
    @Insert("""
            INSERT INTO consumed_aggregate_version
            (consumer_aggregate_id, consumer_name, aggregate_type, aggregate_id,
             aggregate_version, event_id, updated_at, shard_owner)
            VALUES (#{consumerAggregateId}, #{consumerName}, #{aggregateType}, #{aggregateId},
                    0, #{eventId}, #{updatedAt}, #{shardOwner})
            ON DUPLICATE KEY UPDATE consumer_aggregate_id = consumer_aggregate_id
            """)
    void lockUnsequenced(AggregateVersionRecord record);

    @Select("""
            SELECT aggregate_version AS aggregateVersion, shard_owner AS shardOwner
            FROM consumed_aggregate_version WHERE consumer_aggregate_id = #{id} FOR UPDATE
            """)
    AggregateVersionRecord lockedVersion(@Param("id") String id);
}
