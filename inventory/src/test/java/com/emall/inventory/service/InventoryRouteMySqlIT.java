package com.emall.inventory.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.emall.common.event.EventTypes;
import com.emall.common.event.OutboxEvent;
import com.emall.common.messaging.AggregateVersionRecordMapper;
import com.emall.common.messaging.MybatisPlusAggregateVersionGuard;
import com.emall.testsupport.MySqlContractDatabase;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Map;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

class InventoryRouteMySqlIT extends InventoryRouteTransactionContract {
    @TempDir
    static Path work;

    @RegisterExtension
    static final MySqlContractDatabase MYSQL = new MySqlContractDatabase(() -> work, true);

    @Override
    DataSource database() {
        return MYSQL.dataSource();
    }

    @Test
    void firstVersionedClaimWaitsForTheUnsequencedBusinessTransaction() throws Exception {
        var db = database();
        var guard = new MybatisPlusAggregateVersionGuard(session(db).getMapper(AggregateVersionRecordMapper.class));
        var tx = new TransactionTemplate(new DataSourceTransactionManager(db));
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        var sql = new JdbcTemplate(db);
        var legacy = OutboxEvent.create("legacy-held", "Order", "9821", EventTypes.ORDER_CANCELLED, Map.of());
        var modern = OutboxEvent.create("versioned", "Order", "9821", EventTypes.ORDER_CANCELLED, Map.of())
                .withAggregateVersion(8);
        tx.executeWithoutResult(s -> guard.withClaim("race", legacy, claim -> {
            assertThat(claim.accepted()).isTrue();
            assertThatThrownBy(() -> tx.executeWithoutResult(other -> {
                sql.execute("SET SESSION innodb_lock_wait_timeout=1");
                guard.withClaim("race", modern, unexpected -> {
                    throw new AssertionError("versioned handler ran before the legacy transaction committed");
                });
            })).rootCause().isInstanceOfSatisfying(SQLException.class,
                    cause -> assertThat(cause.getErrorCode()).as("InnoDB lock wait timeout").isEqualTo(1205));
            return null;
        }));
        tx.executeWithoutResult(s -> guard.withClaim("race", modern, claim -> {
            assertThat(claim.accepted()).isTrue();
            return null;
        }));
        String version = "SELECT aggregate_version FROM consumed_aggregate_version WHERE aggregate_id='9821'";
        assertThat(sql.queryForObject(version, Long.class)).isEqualTo(8);
    }
}
