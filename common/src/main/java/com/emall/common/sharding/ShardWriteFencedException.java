package com.emall.common.sharding;

import com.emall.common.api.ErrorCode;
import com.emall.common.exception.BusinessException;

public final class ShardWriteFencedException extends BusinessException {
    public static final int MYSQL_ERROR = 30007;

    public static boolean isDatabaseFence(Throwable failure) {
        Throwable cause = failure;
        for (int depth = 0; depth < 16 && cause != null; depth++, cause = cause.getCause()) {
            if (cause instanceof java.sql.SQLException sql) {
                return sql.getErrorCode() == MYSQL_ERROR && "45000".equals(sql.getSQLState());
            }
        }
        return false;
    }

    public ShardWriteFencedException(String namespace, int virtualShard, long mappingVersion, long epoch,
            ShardMigrationState state) {
        super(ErrorCode.CONFLICT, "virtual shard write is fenced, namespace=%s shard=%d version=%d epoch=%d state=%s"
                .formatted(namespace, virtualShard, mappingVersion, epoch, state));
    }
}
