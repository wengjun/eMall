package com.emall.routing;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface ShardRouteMapper extends BaseMapper<ShardRouteEntity> {
    // A single conditional write serializes grants even across multiple routing
    // instances.
    @Update("""
            UPDATE snowflake_worker_window
               SET holder = #{holder}, start_ms = #{start}, end_ms = #{end}, revision = revision + 1
             WHERE worker_id = #{worker}
               AND (end_ms <= #{start}
                    OR (holder = #{holder} AND start_ms <= #{start} AND end_ms <= #{end}))
            """)
    int reserveWorkerWindow(@Param("worker") long worker, @Param("holder") String holder, @Param("start") long start,
            @Param("end") long end);

    // A left join retains the server role even for absent keys and empty pages.
    String ROLE = """
            (SELECT <choose><when test="_databaseId == 'H2'">TRUE</when>
            <otherwise>NOT (@@GLOBAL.read_only OR @@GLOBAL.super_read_only)</otherwise></choose> AS writable) role_state
            """;

    String OBSERVATION = "<script>SELECT role_state.writable, r.route_id, r.namespace, r.lookup_hash, r.shard_key, "
            + "r.route_version, r.expires_at, r.created_at, r.updated_at FROM " + ROLE;

    @Select(OBSERVATION + """
            LEFT JOIN global_shard_route r ON role_state.writable = TRUE AND r.route_id = #{id}
            </script>
            """)
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    RouteObservation observe(@Param("id") String id);

    @Select(OBSERVATION + """
            LEFT JOIN (SELECT route_id, namespace, lookup_hash, shard_key, route_version, expires_at, created_at,
            updated_at FROM global_shard_route WHERE (expires_at IS NULL OR expires_at &gt; #{now})
            <if test="cursor != null and cursor != ''"> AND route_id &gt; #{cursor}</if>
            ORDER BY route_id LIMIT #{limit}) r ON role_state.writable = TRUE ORDER BY r.route_id
            </script>
            """)
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    List<RouteObservation> observePage(@Param("cursor") String cursor, @Param("now") LocalDateTime now,
            @Param("limit") int limit);

    @lombok.Getter
    @lombok.Setter
    class RouteObservation extends ShardRouteEntity {
        private Boolean writable;
    }

    @Insert("""
            INSERT INTO user_mobile_owner_fence (user_id, erased) VALUES (#{owner}, FALSE)
            ON DUPLICATE KEY UPDATE user_id = #{owner}
            """)
    void lockMobileOwner(@Param("owner") long owner);

    @Select("SELECT erased FROM user_mobile_owner_fence WHERE user_id = #{owner} FOR UPDATE")
    boolean mobileOwnerErased(@Param("owner") long owner);

    @Insert("""
            INSERT INTO user_mobile_owner_fence (user_id, erased) VALUES (#{owner}, TRUE)
            ON DUPLICATE KEY UPDATE erased = TRUE
            """)
    void revokeMobileOwner(@Param("owner") long owner);
}
