package com.emall.payment.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.emall.common.task.PartitionedShardWorkCoordinator;
import com.emall.common.task.PartitionedShardWorkCoordinator.PartitionLease;
import com.emall.payment.service.PaymentService;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

class PaymentCompensationJobTest {
    @Test
    void shouldRouteEveryRecoveryFlowThroughBoundedPartitionWork() {
        PaymentService paymentService = mock(PaymentService.class);
        PartitionedShardWorkCoordinator workCoordinator = mock(PartitionedShardWorkCoordinator.class);
        PartitionLease lease = mock(PartitionLease.class);
        when(workCoordinator.execute(any(), any(), anyInt(), any(Duration.class), any()))
                .thenAnswer(invocation -> invocation
                        .getArgument(4, PartitionedShardWorkCoordinator.ShardPartitionTask.class).run(lease));
        when(paymentService.findSucceededButUnconfirmed(13)).thenReturn(List.of());
        when(paymentService.dueStatements(13)).thenReturn(List.of());
        PaymentCompensationJob job =
                new PaymentCompensationJob(paymentService, workCoordinator, 8, Duration.ofSeconds(30));

        assertThat(job.retryOrderConfirmation(100)).isZero();
        assertThat(job.reconcileChannelStatements(100)).isZero();
        assertThat(job.processRefunds(100)).isZero();
        verify(workCoordinator).execute(eq("payment.compensation.retry-order-confirmation"), eq("payment_order"), eq(8),
                eq(Duration.ofSeconds(30)), any());
        verify(workCoordinator).execute(eq("payment.reconciliation.channel-statements"),
                eq("payment_channel_statement"), eq(8), eq(Duration.ofSeconds(30)), any());
        verify(workCoordinator).execute(eq("payment.compensation.refresh-processing-refunds"),
                eq("payment_refund_order"), eq(8), eq(Duration.ofSeconds(30)), any());
        verify(workCoordinator).execute(eq("payment.compensation.submit-refunds"), eq("payment_refund_order"), eq(8),
                eq(Duration.ofSeconds(30)), any());
        verify(paymentService).dueRefunds(eq(com.emall.payment.domain.PaymentRefundStatus.CREATED), any(), eq(7));
        verify(paymentService).dueRefunds(eq(com.emall.payment.domain.PaymentRefundStatus.PROCESSING), any(), eq(7));
    }

    @Test
    void failedStatementDoesNotBlockThePageOrStealACompetingClaim() {
        var payments = mock(PaymentService.class);
        var workers = mock(PartitionedShardWorkCoordinator.class);
        when(workers.execute(any(), any(), anyInt(), any(), any()))
                .thenAnswer(call -> call.getArgument(4, PartitionedShardWorkCoordinator.ShardPartitionTask.class)
                        .run(mock(PartitionLease.class)));
        var skipped = statement(91, 0);
        var failed = statement(92, 11);
        var good = statement(93, 0);
        var offline = statement(94, 99);
        when(payments.dueStatements(4)).thenReturn(List.of(skipped, failed, offline, good));
        when(payments.claimStatement(failed)).thenReturn(true);
        when(payments.claimStatement(good)).thenReturn(true);
        when(payments.claimStatement(offline)).thenReturn(true);
        when(payments.reconcilePendingStatement(offline.statement())).thenThrow(new IllegalStateException("offline"));
        when(payments.reconcilePendingStatement(failed.statement()))
                .thenThrow(new com.emall.common.exception.BusinessException(com.emall.common.api.ErrorCode.CONFLICT,
                        "statement owner mismatch"));
        when(payments.flagFailedStatementForReview(failed)).thenReturn(true);
        assertThat(
                new PaymentCompensationJob(payments, workers, 1, Duration.ofSeconds(30)).reconcileChannelStatements(4))
                .isEqualTo(3);
        verify(payments, never()).flagFailedStatementForReview(offline);
        verify(payments, never()).reconcilePendingStatement(skipped.statement());
        verify(payments).flagFailedStatementForReview(failed);
        verify(payments).reconcilePendingStatement(good.statement());
        assertThat(statement(91, 0).retryDelaySeconds()).isBetween(30, 36);
        assertThat(statement(91, 1000).retryDelaySeconds()).isBetween(1500, 1800);
        assertThat(statement(91, 10).needsReviewOnFailure()).isFalse();
    }

    private com.emall.payment.domain.StatementWork statement(long id, long attempts) {
        var now = java.time.Instant.EPOCH;
        return new com.emall.payment.domain.StatementWork(
                new com.emall.payment.domain.PaymentChannelStatement(id, "test", "trade-" + id, 11,
                        java.math.BigDecimal.ONE, com.emall.payment.domain.StatementType.PAYMENT, now, false, now),
                attempts);
    }

    @Test
    void timeoutDoesNotStarveLaterSubmissionsOrPolling() {
        var payments = mock(PaymentService.class);
        var workers = mock(PartitionedShardWorkCoordinator.class);
        when(workers.execute(any(), any(), anyInt(), any(), any()))
                .thenAnswer(call -> call.getArgument(4, PartitionedShardWorkCoordinator.ShardPartitionTask.class)
                        .run(mock(PartitionLease.class)));
        var created = com.emall.payment.domain.PaymentRefundStatus.CREATED;
        var processing = com.emall.payment.domain.PaymentRefundStatus.PROCESSING;
        var first = refund(1, created);
        var second = refund(2, created);
        var poll = refund(3, processing);
        when(payments.dueRefunds(eq(created), any(), eq(2))).thenReturn(List.of(first, second));
        when(payments.dueRefunds(eq(processing), any(), eq(2))).thenReturn(List.of(poll));
        when(payments.deferDueRefund(any(), any())).thenReturn(true);
        when(payments.resumeRefund(first)).thenThrow(new IllegalStateException("channel timeout"));
        assertThat(new PaymentCompensationJob(payments, workers, 1, Duration.ofSeconds(30)).processRefunds(4))
                .isEqualTo(3);
        verify(payments).resumeRefund(second);
        verify(payments).resumeRefund(poll);
    }

    private com.emall.payment.domain.PaymentRefundOrder refund(long id,
            com.emall.payment.domain.PaymentRefundStatus state) {
        var now = java.time.Instant.now();
        return new com.emall.payment.domain.PaymentRefundOrder(id, 10, "refund-" + id, "test", null,
                java.math.BigDecimal.ONE, state, "test", now, now);
    }
}
