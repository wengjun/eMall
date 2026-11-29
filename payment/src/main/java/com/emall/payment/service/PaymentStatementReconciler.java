package com.emall.payment.service;

import static com.emall.payment.service.PaymentTransactions.requireDetached;

import com.emall.common.api.ErrorCode;
import com.emall.common.exception.BusinessException;
import com.emall.common.id.SnowflakeIdGenerator;
import com.emall.common.metrics.BusinessMetrics;
import com.emall.common.region.OwnershipGuard;
import com.emall.common.sharding.ShardRouteIndex;
import com.emall.common.sharding.ShardRoutingOperations;
import com.emall.payment.domain.PaymentChannelStatement;
import com.emall.payment.domain.PaymentOrder;
import com.emall.payment.domain.PaymentReconciliationRecord;
import com.emall.payment.domain.PaymentStatus;
import com.emall.payment.domain.ReconciliationStatus;
import com.emall.payment.domain.StatementType;
import com.emall.payment.domain.StatementWork;
import com.emall.payment.repository.PaymentRepository;
import com.emall.payment.repository.PaymentSettlementRepository;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

final class PaymentStatementReconciler {
    private final PaymentRepository paymentRepository;
    private final PaymentSettlementRepository settlementRepository;
    private final SnowflakeIdGenerator idGenerator;
    private final ShardRoutingOperations shardRoutingOperations;
    private final ShardRouteIndex shardRouteIndex;
    private final OwnershipGuard ownershipGuard;
    private final BusinessMetrics businessMetrics;
    private final PaymentTransactions transactions;

    PaymentStatementReconciler(PaymentRepository paymentRepository, PaymentSettlementRepository settlementRepository,
            SnowflakeIdGenerator idGenerator, ShardRoutingOperations shardRoutingOperations,
            ShardRouteIndex shardRouteIndex, OwnershipGuard ownershipGuard, BusinessMetrics businessMetrics,
            PaymentTransactions transactions) {
        this.paymentRepository = paymentRepository;
        this.settlementRepository = settlementRepository;
        this.idGenerator = idGenerator;
        this.shardRoutingOperations = shardRoutingOperations;
        this.shardRouteIndex = shardRouteIndex;
        this.ownershipGuard = ownershipGuard;
        this.businessMetrics = businessMetrics;
        this.transactions = transactions;
    }

    PaymentChannelStatement ingestChannelStatement(String channel, String channelTradeNo, long paymentId,
            BigDecimal amount, StatementType statementType, Instant occurredAt) {
        requireDetached();
        long route = paymentRouteKey(paymentId);
        return shardRoutingOperations.execute("payment_order", route, () -> {
            ownershipGuard.checkWrite("payment", route);
            var statement = transactions.execute(() -> ingestChannelStatementInShard(channel, channelTradeNo, paymentId,
                    amount, statementType, occurredAt));
            publishStatement(statement, route);
            return statement;
        });
    }

    private PaymentChannelStatement ingestChannelStatementInShard(String channel, String channelTradeNo, long paymentId,
            BigDecimal amount, StatementType statementType, Instant occurredAt) {
        if (amount.signum() <= 0) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "statement amount must be positive");
        }
        Instant now = Instant.now();
        PaymentChannelStatement statement =
                settlementRepository.saveStatementIfAbsent(new PaymentChannelStatement(idGenerator.nextId(), channel,
                        channelTradeNo, paymentId, amount, statementType, occurredAt, false, now));
        if (statement.paymentId() != paymentId || !statement.channel().equals(channel)
                || statement.amount().compareTo(amount) != 0) {
            throw new BusinessException(ErrorCode.CONFLICT, "statement conflicts with the existing trade");
        }
        return statement;
    }

    List<PaymentChannelStatement> findUnreconciledStatements(int limit) {
        return settlementRepository.findUnreconciledStatements(Math.max(1, Math.min(limit, 1000)));
    }

    PaymentReconciliationRecord reconcileStatement(long statementId) {
        requireDetached();
        long routeKey = shardRouteIndex.ownerBeforeMutation("payment-statement-id", statementId);
        return reconcileAt(statementId, routeKey, false);
    }

    PaymentReconciliationRecord reconcilePendingStatement(PaymentChannelStatement statement) {
        requireDetached();
        long route = paymentRouteKey(statement.paymentId());
        return reconcileAt(statement.statementId(), route, true);
    }

    private void publishStatement(PaymentChannelStatement statement, long route) {
        shardRouteIndex.publishActiveCommittedUnique("payment-statement-id", Long.toString(statement.statementId()),
                route, statement.createdAt());
    }

    private PaymentReconciliationRecord reconcileAt(long statementId, long route, boolean republish) {
        return reconcileAt(statementId, route, republish, null);
    }

    private PaymentReconciliationRecord reconcileAt(long statementId, long route, boolean republish,
            Long reviewPaymentId) {
        return shardRoutingOperations.execute("payment_channel_statement", route, () -> {
            ownershipGuard.checkWrite("payment", route);
            var current = reviewPaymentId == null
                    ? settlementRepository.findUnreconciledStatementById(statementId)
                            .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "statement not found"))
                    : settlementRepository.findStatementForReview(statementId, reviewPaymentId).orElseThrow(
                            () -> new BusinessException(ErrorCode.NOT_FOUND, "no matching statement awaiting review"));
            if (paymentRouteKey(current.paymentId()) != route) {
                throw new BusinessException(ErrorCode.CONFLICT, "statement and payment have different owners");
            }
            if (republish) {
                publishStatement(current, route);
            }
            return transactions.execute(() -> reconcileStatementInShard(statementId));
        });
    }

    private PaymentReconciliationRecord reconcileStatementInShard(long statementId) {
        PaymentChannelStatement statement = settlementRepository.findUnreconciledStatementById(statementId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "statement not found"));
        PaymentReconciliationRecord record =
                settlementRepository.saveReconciliationIfAbsent(buildReconciliationRecord(statement));
        settlementRepository.markStatementReconciled(statement.statementId());
        return record;
    }

    List<StatementWork> dueStatements(int limit) {
        return settlementRepository.dueStatements(limit);
    }

    boolean claimStatement(StatementWork work) {
        requireDetached();
        return settlementRepository.claimStatement(work);
    }

    boolean flagFailedStatementForReview(StatementWork work) {
        requireDetached();
        boolean flagged = settlementRepository.flagFailedStatementForReview(work);
        if (flagged) {
            businessMetrics.increment("emall_payment_statement_review", "result", "queued");
        }
        return flagged;
    }

    PaymentReconciliationRecord reviewStatement(long statementId, long paymentId) {
        requireDetached();
        return reconcileAt(statementId, paymentRouteKey(paymentId), true, paymentId);
    }

    private long paymentRouteKey(long paymentId) {
        return shardRouteIndex.ownerBeforeMutation("payment-id", paymentId);
    }

    private PaymentReconciliationRecord buildReconciliationRecord(PaymentChannelStatement statement) {
        PaymentOrder payment = paymentRepository.findById(statement.paymentId()).orElse(null);
        if (payment == null) {
            return reconciliation(statement, ReconciliationStatus.PAYMENT_NOT_FOUND, "payment not found");
        }
        if (!statement.channelTradeNo().equals(payment.channelTradeNo())) {
            return reconciliation(statement, ReconciliationStatus.TRADE_NO_MISMATCH, "channel trade no mismatch");
        }
        if (statement.amount().compareTo(payment.amount()) != 0) {
            return reconciliation(statement, ReconciliationStatus.AMOUNT_MISMATCH, "amount mismatch");
        }
        if (!statusMatches(statement.statementType(), payment.status())) {
            return reconciliation(statement, ReconciliationStatus.STATUS_MISMATCH, "payment status mismatch");
        }
        return reconciliation(statement, ReconciliationStatus.MATCHED, "matched");
    }

    private boolean statusMatches(StatementType statementType, PaymentStatus paymentStatus) {
        if (statementType == StatementType.PAYMENT) {
            return paymentStatus == PaymentStatus.SUCCEEDED || paymentStatus == PaymentStatus.REFUNDED;
        }
        return paymentStatus == PaymentStatus.REFUNDED;
    }

    private PaymentReconciliationRecord reconciliation(PaymentChannelStatement statement, ReconciliationStatus status,
            String message) {
        return new PaymentReconciliationRecord(idGenerator.nextId(), statement.statementId(), statement.paymentId(),
                statement.channelTradeNo(), statement.statementType(), status, message, Instant.now());
    }
}
