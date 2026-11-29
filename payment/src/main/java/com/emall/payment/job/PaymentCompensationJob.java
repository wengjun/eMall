package com.emall.payment.job;

import com.emall.common.exception.BusinessException;
import com.emall.common.task.PartitionedShardWorkCoordinator;
import com.emall.common.task.PartitionedShardWorkCoordinator.PartitionLease;
import com.emall.payment.service.PaymentService;
import com.emall.payment.domain.PaymentRefundStatus;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class PaymentCompensationJob {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(PaymentCompensationJob.class);
    private final PaymentService paymentService;
    private final PartitionedShardWorkCoordinator workCoordinator;
    private final int maxPartitionsPerRun;
    private final Duration leaseTtl;
    private final AtomicInteger refundRound = new AtomicInteger();
    @Value("${emall.jobs.payment-compensation.callback-grace:2m}")
    private Duration callbackGrace = Duration.ofMinutes(2);

    public PaymentCompensationJob(PaymentService paymentService, PartitionedShardWorkCoordinator workCoordinator,
            @Value("${emall.jobs.payment-compensation.max-partitions-per-run:8}") int maxPartitionsPerRun,
            @Value("${emall.jobs.payment-compensation.lease-ttl:30s}") Duration leaseTtl) {
        this.paymentService = paymentService;
        this.workCoordinator = workCoordinator;
        this.maxPartitionsPerRun = maxPartitionsPerRun;
        this.leaseTtl = leaseTtl;
    }

    @Scheduled(fixedDelay = 5000)
    public void recoverIntents() {
        executePartitioned("payment.compensation.recover-intents", "payment_order", 100, (limit, lease) -> {
            int attempted = 0;
            for (var intent : paymentService.findInitiating(limit)) {
                lease.requireValid();
                try {
                    paymentService.recoverIntent(intent);
                } catch (RuntimeException ex) {
                    LOG.warn("Payment intent {} is awaiting channel recovery", intent.paymentId(), ex);
                }
                attempted++;
            }
            return attempted;
        });
    }

    @Scheduled(fixedDelay = 5000)
    public void retryOrderConfirmation() {
        retryOrderConfirmation(100);
    }

    @Scheduled(fixedDelayString = "${emall.jobs.payment-compensation.query-delay-ms:10000}")
    public void queryMissingCallbacks() {
        Instant cutoff = Instant.now().minus(callbackGrace);
        executePartitioned("payment.compensation.query-created", "payment_order", 100, (limit, lease) -> {
            int attempted = 0;
            for (var payment : paymentService.findAwaitingChannel(cutoff, limit)) {
                lease.requireValid();
                try {
                    paymentService.queryAwaitingChannel(payment, cutoff);
                } catch (RuntimeException ex) {
                    LOG.warn("Channel query pending for payment {}", payment.paymentId(), ex);
                }
                attempted++;
            }
            return attempted;
        });
    }

    public int retryOrderConfirmation(int limit) {
        return executePartitioned("payment.compensation.retry-order-confirmation", "payment_order", limit,
                this::retryOrderConfirmationInPartition);
    }

    private int retryOrderConfirmationInPartition(int limit, PartitionLease lease) {
        int processed = 0;
        for (var payment : paymentService.findSucceededButUnconfirmed(limit)) {
            lease.requireValid();
            try {
                paymentService.retryOrderConfirmation(payment.paymentId());
            } catch (RuntimeException ex) {
                LOG.warn("Payment {} is awaiting order confirmation", payment.paymentId(), ex);
            }
            processed++;
        }
        return processed;
    }

    @Scheduled(fixedDelay = 30000)
    public void reconcileChannelStatements() {
        reconcileChannelStatements(100);
    }

    public int reconcileChannelStatements(int limit) {
        return executePartitioned("payment.reconciliation.channel-statements", "payment_channel_statement", limit,
                this::reconcileChannelStatementsInPartition);
    }

    private int reconcileChannelStatementsInPartition(int limit, PartitionLease lease) {
        int processed = 0;
        for (var work : paymentService.dueStatements(limit)) {
            lease.requireValid();
            if (!paymentService.claimStatement(work)) {
                continue;
            }
            try {
                paymentService.reconcilePendingStatement(work.statement());
            } catch (RuntimeException ex) {
                lease.requireValid();
                if (work.needsReviewOnFailure() && requiresItemReview(ex)
                        && paymentService.flagFailedStatementForReview(work)) {
                    LOG.error("Statement {} requires operator review after {} claims", work.statement().statementId(),
                            work.claimedAttempt(), ex);
                } else {
                    LOG.warn("Statement {} awaiting reconciliation after claim {}", work.statement().statementId(),
                            work.claimedAttempt(), ex);
                }
            }
            processed++;
        }
        return processed;
    }

    private boolean requiresItemReview(RuntimeException failure) {
        return failure instanceof BusinessException problem && switch (problem.errorCode()) {
            case BAD_REQUEST, CONFLICT, NOT_FOUND -> true;
            default -> false;
        };
    }

    @Scheduled(fixedDelay = 10000)
    public void refreshProcessingRefunds() {
        processRefunds(100);
    }

    public int processRefunds(int limit) {
        int budget = Math.max(1, Math.min(1000, limit));
        int polling = budget / 2 + (budget % 2 == 1 && (refundRound.getAndIncrement() & 1) == 0 ? 1 : 0);
        int processed = polling == 0
                ? 0
                : executePartitioned("payment.compensation.refresh-processing-refunds", "payment_refund_order", polling,
                        (size, lease) -> processRefundsInPartition(PaymentRefundStatus.PROCESSING, size, lease));
        return budget == polling
                ? processed
                : processed + executePartitioned("payment.compensation.submit-refunds", "payment_refund_order",
                        budget - polling,
                        (size, lease) -> processRefundsInPartition(PaymentRefundStatus.CREATED, size, lease));
    }

    private int processRefundsInPartition(PaymentRefundStatus state, int limit, PartitionLease lease) {
        int attempted = 0;
        for (var refund : paymentService.dueRefunds(state, Instant.now(), limit)) {
            lease.requireValid();
            if (!paymentService.deferDueRefund(refund, Instant.now())) {
                continue;
            }
            attempted++;
            try {
                paymentService.resumeRefund(refund);
            } catch (RuntimeException ex) {
                LOG.warn("Refund {} awaiting {} recovery", refund.refundId(), state, ex);
            }
        }
        return attempted;
    }

    private int executePartitioned(String taskName, String logicalTable, int limit, PartitionWork work) {
        int boundedLimit = Math.max(1, Math.min(limit, 1000));
        int perPartitionLimit = Math.max(1, (boundedLimit + maxPartitionsPerRun - 1) / maxPartitionsPerRun);
        AtomicInteger remaining = new AtomicInteger(boundedLimit);
        return workCoordinator.execute(taskName, logicalTable, maxPartitionsPerRun, leaseTtl, lease -> {
            int requested = Math.min(perPartitionLimit, remaining.get());
            if (requested <= 0) {
                return 0;
            }
            int processed = work.run(requested, lease);
            remaining.addAndGet(-processed);
            return processed;
        });
    }

    @FunctionalInterface
    private interface PartitionWork {
        int run(int limit, PartitionLease lease);
    }
}
