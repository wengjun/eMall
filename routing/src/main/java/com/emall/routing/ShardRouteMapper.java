package com.emall.routing;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface ShardRouteMapper extends BaseMapper<ShardRouteEntity> {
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
