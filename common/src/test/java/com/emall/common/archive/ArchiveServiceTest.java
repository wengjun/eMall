package com.emall.common.archive;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.emall.common.sharding.ShardContext;
import com.emall.common.sharding.ShardRoutingDecision;
import java.time.LocalDate;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class ArchiveServiceTest {
    private static final LocalDate CUTOFF = LocalDate.parse("2026-01-01");

    @Test
    void autoConfigurationRequiresARepositoryAndHonorsOverrides() {
        var runner =
                new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(ArchiveAutoConfiguration.class));
        runner.run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(ArchiveService.class));
        runner.withBean(ArchiveRepository.class, () -> request -> 1).run(context -> {
            assertThat(context).hasSingleBean(ArchiveService.class).hasSingleBean(ArchiveRepository.class);
            var request = new ArchiveRequest("order_record", "order_record_archive", 3, CUTOFF, 500);
            assertThat(context.getBean(ArchiveService.class).archiveBatch(request).deletedRows()).isOne();
        });
    }

    @Test
    void reportsCommittedRowsAndStopsOnlyOnAnEmptyBatch() {
        var request = new ArchiveRequest("order_record", "order_record_archive", 3, CUTOFF, 500);
        var moved = new ArchiveService(batch -> 100).archiveBatch(request);
        assertThat(moved).isEqualTo(new ArchiveResult(request, 100, 100));
        assertThat(moved.completedBatch()).isFalse();
        assertThat(new ArchiveService(batch -> 0).archiveBatch(request).completedBatch()).isTrue();
    }

    @ParameterizedTest
    @CsvSource({"order_record,order_record", "order_record,payment_order_archive", "unknown,unknown_archive",
            "idempotency_record,idempotency_record_archive"})
    void rejectsUnrelatedTablesAndTablesWithoutShardColumns(String source, String target) {
        assertThatThrownBy(() -> new ArchiveRequest(source, target, 3, CUTOFF, 10))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsUnsafeOrChainedPhysicalNamesBeforePreparingSql() {
        var decision = new ShardRoutingDecision("order_record", 11, 3, "cell-a", "orders", 0,
                Map.of("order_record", "orders_01", "orders_01", "orders_02", "order_record_archive", "other.table"));
        try (var ignored = ShardContext.use(decision)) {
            assertThatThrownBy(() -> ArchiveSqlProvider.physical("order_record"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> ArchiveSqlProvider.physical("order_record_archive"))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void shouldRejectUnboundedBatchSize() {
        assertThatThrownBy(() -> new ArchiveRequest("payment_order", "payment_order_archive", 0, CUTOFF, 20000))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
