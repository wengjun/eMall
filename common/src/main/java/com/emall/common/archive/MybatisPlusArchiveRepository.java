package com.emall.common.archive;

import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

public class MybatisPlusArchiveRepository implements ArchiveRepository {
    private final ArchiveMapper mapper;
    private final TransactionTemplate transaction;

    public MybatisPlusArchiveRepository(ArchiveMapper mapper, PlatformTransactionManager manager) {
        this.mapper = mapper;
        this.transaction = new TransactionTemplate(manager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setTimeout(30);
    }

    @Override
    public int moveBatch(ArchiveRequest request) {
        return transaction.execute(status -> {
            // This row serializes workers on this physical database, not on the virtual
            // shard.
            String table = ArchiveSqlProvider.physical(request.sourceTable());
            String archive = ArchiveSqlProvider.physical(request.archiveTable());
            if (table.equalsIgnoreCase(archive)) {
                throw new IllegalStateException("archive cannot overwrite its source");
            }
            mapper.claim(table, request);
            var cutoff = mapper.lockedCutoff(table, request);
            if (cutoff == null || cutoff.isAfter(request.cutoffDate())) {
                throw new IllegalStateException("missing or newer archive checkpoint");
            }
            var keys = mapper.lockKeys(request);
            if (keys.isEmpty()) {
                return 0;
            }
            var columns = mapper.columns(table);
            if (columns.isEmpty() || !columns.equals(mapper.columns(archive))) {
                throw new IllegalStateException("archive schemas do not match");
            }
            if (mapper.copyBatch(request, keys, columns) != keys.size()) {
                throw new IllegalStateException("archive copy does not match locked rows");
            }
            if (mapper.deleteBatch(request, keys, columns) != keys.size()) {
                throw new IllegalStateException("verified archive data does not match locked rows");
            }
            if (mapper.advance(table, request, keys.size()) != 1) {
                throw new IllegalStateException("archive checkpoint was not advanced");
            }
            return keys.size();
        });
    }
}
