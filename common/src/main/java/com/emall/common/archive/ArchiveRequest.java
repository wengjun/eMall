package com.emall.common.archive;

import java.time.LocalDate;

public record ArchiveRequest(String sourceTable, String archiveTable, int shardId, LocalDate cutoffDate,
        int batchSize) {
    public ArchiveRequest {
        if (sourceTable == null || !ArchiveSqlProvider.supports(sourceTable)
                || !(sourceTable + "_archive").equals(archiveTable)) {
            throw new IllegalArgumentException("unsupported archive table pair");
        }
        if (shardId < 0) {
            throw new IllegalArgumentException("shardId must not be negative");
        }
        if (cutoffDate == null) {
            throw new IllegalArgumentException("cutoffDate must not be null");
        }
        if (batchSize <= 0 || batchSize > 10000) {
            throw new IllegalArgumentException("batchSize must be between 1 and 10000");
        }
    }
}
