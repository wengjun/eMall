package com.emall.inventory.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.emall.inventory.domain.InventoryItem;
import com.emall.inventory.domain.InventoryMode;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface InventoryItemMapper extends BaseMapper<InventoryItemEntity> {
    @Insert("""
            INSERT INTO inventory_item (sku_id, total, reserved, sold, inventory_mode, version, updated_at)
            VALUES (#{skuId}, 0, 0, 0, 'SINGLE_ROW', 0, CURRENT_TIMESTAMP(6))
            ON DUPLICATE KEY UPDATE sku_id = sku_id
            """)
    void createEmptyIfMissing(@Param("skuId") long skuId);

    @Select("""
            SELECT i.sku_id, i.total + COALESCE(SUM(b.total), 0) AS total,
                   i.reserved + COALESCE(SUM(b.reserved), 0) AS reserved,
                   i.sold + COALESCE(SUM(b.sold), 0) AS sold, i.inventory_mode AS mode, i.version,
                   GREATEST(i.updated_at, COALESCE(MAX(b.updated_at), i.updated_at)) AS updated_at,
                   COUNT(b.bucket_no) AS bucket_count
              FROM inventory_item i
              LEFT JOIN inventory_bucket b ON b.sku_id = i.sku_id AND i.inventory_mode = 'BUCKETED'
             WHERE i.sku_id = #{skuId}
             GROUP BY i.sku_id, i.total, i.reserved, i.sold, i.inventory_mode, i.version, i.updated_at
            """)
    StockView stockView(@Param("skuId") long skuId);

    record StockView(long skuId, long total, long reserved, long sold, InventoryMode mode, long version,
            LocalDateTime updatedAt, long bucketCount) {
        InventoryItem item() {
            if (mode == InventoryMode.BUCKETED && bucketCount == 0) {
                throw new IllegalStateException("bucketed inventory has no buckets for skuId=" + skuId);
            }
            return new InventoryItem(skuId, total, reserved, sold, mode, version, updatedAt.toInstant(ZoneOffset.UTC));
        }
    }
}
