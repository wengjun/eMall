package com.emall.inventory.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface InventoryItemMapper extends BaseMapper<InventoryItemEntity> {
    @Insert("""
            INSERT INTO inventory_item (sku_id, total, reserved, sold, inventory_mode, version, updated_at)
            VALUES (#{skuId}, 0, 0, 0, 'SINGLE_ROW', 0, CURRENT_TIMESTAMP(6))
            ON DUPLICATE KEY UPDATE sku_id = sku_id
            """)
    void createEmptyIfMissing(@Param("skuId") long skuId);

}
