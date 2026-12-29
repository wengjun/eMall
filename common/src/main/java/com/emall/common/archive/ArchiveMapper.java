package com.emall.common.archive;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.DeleteProvider;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.InsertProvider;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.SelectProvider;
import org.apache.ibatis.annotations.Update;

public interface ArchiveMapper {
    @Insert("""
            INSERT INTO archive_checkpoint(checkpoint_id,table_name,shard_id,cutoff_date,last_archived_at,
                                           copied_rows,deleted_rows)
            VALUES(UUID_SHORT(),#{table},#{request.shardId},#{request.cutoffDate},CURRENT_TIMESTAMP(6),0,0)
            ON DUPLICATE KEY UPDATE checkpoint_id=checkpoint_id
            """)
    void claim(@Param("table") String table, @Param("request") ArchiveRequest request);

    @Select("""
            SELECT cutoff_date FROM archive_checkpoint
            WHERE table_name=#{table} AND shard_id=#{request.shardId} FOR UPDATE
            """)
    LocalDate lockedCutoff(@Param("table") String table, @Param("request") ArchiveRequest request);

    @Select("""
            SELECT c.column_name
            FROM information_schema.columns c JOIN information_schema.tables t
              ON c.table_schema=t.table_schema AND c.table_name=t.table_name
            WHERE c.table_schema=DATABASE() AND c.table_name=#{table} AND t.engine='InnoDB'
            ORDER BY c.column_name
            """)
    List<String> columns(@Param("table") String table);

    @SelectProvider(type = ArchiveSqlProvider.class, method = "lockKeys")
    List<Map<String, Object>> lockKeys(@Param("request") ArchiveRequest request);

    @InsertProvider(type = ArchiveSqlProvider.class, method = "copyBatch")
    int copyBatch(@Param("request") ArchiveRequest request, @Param("keys") List<Map<String, Object>> keys,
            @Param("columns") List<String> columns);

    @DeleteProvider(type = ArchiveSqlProvider.class, method = "deleteBatch")
    int deleteBatch(@Param("request") ArchiveRequest request, @Param("keys") List<Map<String, Object>> keys,
            @Param("columns") List<String> columns);

    @Update("""
            UPDATE archive_checkpoint SET cutoff_date=#{request.cutoffDate},last_archived_at=CURRENT_TIMESTAMP(6),
                   copied_rows=copied_rows+#{count},deleted_rows=deleted_rows+#{count}
            WHERE table_name=#{table} AND shard_id=#{request.shardId}
            """)
    int advance(@Param("table") String table, @Param("request") ArchiveRequest request, @Param("count") int count);
}
