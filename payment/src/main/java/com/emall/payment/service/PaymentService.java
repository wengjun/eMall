package com.emall.payment.service;

import com.emall.common.api.ErrorCode;
import com.emall.common.event.EventTypes;
import com.emall.common.event.OutboxEvent;
import com.emall.common.event.PaymentEventPayload;
import com.emall.common.exception.BusinessException;
import com.emall.common.id.SnowflakeIdGenerator;
import com.emall.common.idempotency.IdempotencyExecutor;
import com.emall.common.idempotency.IdempotencyKey;
import com.emall.common.idempotency.IdempotencyService;
import com.emall.common.idempotency.InMemoryIdempotencyRepository;
import com.emall.common.metrics.BusinessMetricNames;
import com.emall.common.metrics.BusinessMetrics;
import com.emall.common.outbox.OutboxRepository;
import com.emall.common.persistence.LocalWriteTransaction;
import com.emall.common.region.OwnershipGuard;
import com.emall.common.rpc.OrderPaymentSnapshot;
import com.emall.common.sharding.ShardRoutingOperations;
import com.emall.common.sharding.ShardRouteIndex;
import com.emall.common.trust.ClientTrustContext;
import com.emall.common.trust.IdentityAccessGuard;
import com.emall.common.trust.RiskEvaluationRequest;
import com.emall.common.trust.RiskGuard;
import com.emall.common.trust.RiskScene;
import com.emall.payment.domain.LedgerDirection;
import com.emall.payment.domain.PaymentChannelStatement;
import com.emall.payment.domain.PaymentLedgerEntry;
import com.emall.payment.domain.PaymentOrder;
import com.emall.payment.domain.PaymentReconciliationRecord;
import com.emall.payment.domain.PaymentRefundOrder;
import com.emall.payment.domain.PaymentRefundStatus;
import com.emall.payment.domain.PaymentStatus;
import com.emall.payment.domain.ReconciliationStatus;
import com.emall.payment.domain.StatementType;
import com.emall.payment.domain.StatementWork;
import com.emall.payment.channel.ChannelOperationStatus;
import com.emall.payment.channel.ChannelPaymentResult;
import com.emall.payment.channel.ChannelRefundResult;
import com.emall.payment.channel.InMemoryPaymentChannelClient;
import com.emall.payment.channel.PaymentChannelClient;
import com.emall.payment.integration.OrderClient;
import com.emall.payment.repository.PaymentRepository;
import com.emall.payment.repository.PaymentSettlementRepository;
import com.emall.payment.security.PaymentCallbackVerifier;
import com.emall.payment.security.PaymentCallbackReplayGuard;
import com.emall.payment.security.PaymentSecurityProperties;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.Nullable;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
public class PaymentService {
    private final PaymentRepository paymentRepository;
    private final PaymentSettlementRepository settlementRepository;
    private final OutboxRepository outboxRepository;
    private final SnowflakeIdGenerator idGenerator;
    private final OrderClient orderClient;
    private final PaymentCallbackVerifier callbackVerifier;
    private final PaymentCallbackReplayGuard callbackReplayGuard;
    private final PaymentChannelClient paymentChannelClient;
    private final ShardRoutingOperations shardRoutingOperations;
    private final ShardRouteIndex shardRouteIndex;
    private final OwnershipGuard ownershipGuard;
    private final BusinessMetrics businessMetrics;
    private final IdentityAccessGuard identityAccessGuard;
    private final RiskGuard riskGuard;
    private final IdempotencyService idempotencyService;
    private LocalWriteTransaction localTransaction;

    @Autowired
    void configureLocalTransaction(@Nullable PlatformTransactionManager manager, @Nullable MeterRegistry metrics,
            @Value("${emall.payment.local-transaction-timeout-seconds:5}") int seconds,
            @Value("${emall.storage:jdbc}") String storage) {
        localTransaction = LocalWriteTransaction.forStorage(storage, manager, metrics, "payment", seconds);
    }

    private <T> T locally(Supplier<T> action) {
        return localTransaction == null ? action.get() : localTransaction.execute(action);
    }

    private void requireDetached() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("payment orchestration must run outside a database transaction");
        }
    }

    public PaymentService(PaymentRepository paymentRepository, PaymentSettlementRepository settlementRepository,
            OutboxRepository outboxRepository, SnowflakeIdGenerator idGenerator, OrderClient orderClient) {
        this(paymentRepository, settlementRepository, outboxRepository, idGenerator, orderClient,
                localCallbackVerifier(), new PaymentCallbackReplayGuard(localPaymentSecurityProperties()),
                new InMemoryPaymentChannelClient(), ShardRoutingOperations.noop(), OwnershipGuard.noop(),
                BusinessMetrics.noop(), IdentityAccessGuard.noop(), RiskGuard.noop(), localIdempotencyService(),
                ShardRouteIndex.local());
    }

    public PaymentService(PaymentRepository paymentRepository, PaymentSettlementRepository settlementRepository,
            OutboxRepository outboxRepository, SnowflakeIdGenerator idGenerator, OrderClient orderClient,
            PaymentCallbackVerifier callbackVerifier) {
        this(paymentRepository, settlementRepository, outboxRepository, idGenerator, orderClient, callbackVerifier,
                new PaymentCallbackReplayGuard(localPaymentSecurityProperties()), new InMemoryPaymentChannelClient(),
                ShardRoutingOperations.noop(), OwnershipGuard.noop(), BusinessMetrics.noop(),
                IdentityAccessGuard.noop(), RiskGuard.noop(), localIdempotencyService(), ShardRouteIndex.local());
    }

    PaymentService(PaymentRepository paymentRepository, PaymentSettlementRepository settlementRepository,
            OutboxRepository outboxRepository, SnowflakeIdGenerator idGenerator, OrderClient orderClient,
            PaymentCallbackVerifier callbackVerifier, PaymentCallbackReplayGuard callbackReplayGuard,
            PaymentChannelClient paymentChannelClient) {
        this(paymentRepository, settlementRepository, outboxRepository, idGenerator, orderClient, callbackVerifier,
                callbackReplayGuard, paymentChannelClient, ShardRoutingOperations.noop(), OwnershipGuard.noop(),
                BusinessMetrics.noop(), IdentityAccessGuard.noop(), RiskGuard.noop(), localIdempotencyService(),
                ShardRouteIndex.local());
    }

    @Autowired
    public PaymentService(PaymentRepository paymentRepository, PaymentSettlementRepository settlementRepository,
            OutboxRepository outboxRepository, SnowflakeIdGenerator idGenerator, OrderClient orderClient,
            PaymentCallbackVerifier callbackVerifier, PaymentCallbackReplayGuard callbackReplayGuard,
            PaymentChannelClient paymentChannelClient, ShardRoutingOperations shardRoutingOperations,
            OwnershipGuard ownershipGuard, BusinessMetrics businessMetrics, IdentityAccessGuard identityAccessGuard,
            RiskGuard riskGuard, IdempotencyService idempotencyService, ShardRouteIndex shardRouteIndex) {
        this.paymentRepository = paymentRepository;
        this.settlementRepository = settlementRepository;
        this.outboxRepository = outboxRepository;
        this.idGenerator = idGenerator;
        this.orderClient = orderClient;
        this.callbackVerifier = callbackVerifier;
        this.callbackReplayGuard = callbackReplayGuard;
        this.paymentChannelClient = paymentChannelClient;
        this.shardRoutingOperations = shardRoutingOperations;
        this.shardRouteIndex = shardRouteIndex;
        this.ownershipGuard = ownershipGuard;
        this.businessMetrics = businessMetrics;
        this.identityAccessGuard = identityAccessGuard;
        this.riskGuard = riskGuard;
        this.idempotencyService = idempotencyService;
    }

    public PaymentOrder create(String requestId, long orderId, long userId, BigDecimal amount, String channel) {
        return create(requestId, orderId, userId, amount, channel, null);
    }

    public PaymentOrder create(String requestId, long orderId, long userId, BigDecimal amount, String channel,
            ClientTrustContext trustContext) {
        requireDetached();
        if (requestId == null || requestId.isBlank() || requestId.length() > 128) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "invalid payment request ID");
        }
        OrderPaymentSnapshot snapshot = requireMatchingOrder(orderId, userId, amount);
        ClientTrustContext safeTrustContext = normalizeTrustContext(trustContext, userId, channel);
        identityAccessGuard.requireAccess(safeTrustContext, userId, "payment:create", "user:" + userId);
        riskGuard.check(new RiskEvaluationRequest(RiskScene.PAYMENT, safeTrustContext.subjectId(userId),
                safeTrustContext.deviceId(), safeTrustContext.sourceIp(), amount, 1));
        IdempotencyKey key = IdempotencyKey.of("payment", String.valueOf(userId), requestId, "create");
        String requestDigest = idempotencyService
                .digest("orderId=" + orderId + ",userId=" + userId + ",amount=" + amount + ",channel=" + channel);
        return shardRoutingOperations.execute("payment_order", orderId, () -> {
            ownershipGuard.checkWrite("payment", orderId);
            shardRouteIndex.claimRetainedOwner("payment-request", requestId, orderId);
            IntentSelection intent = locally(() -> IdempotencyExecutor.execute(idempotencyService, key, "Payment",
                    String.valueOf(orderId), requestDigest, () -> selectIntent(requestId, snapshot, channel),
                    ignored -> new IntentSelection(findByRequestId(requestId), false),
                    selected -> idempotencyService.digest("paymentId=" + selected.payment().paymentId())));
            return submitIntent(intent.payment(), snapshot.currency(), !intent.fresh());
        });
    }

    private record IntentSelection(PaymentOrder payment, boolean fresh) {
    }

    private IntentSelection selectIntent(String requestId, OrderPaymentSnapshot snapshot, String channel) {
        long orderId = snapshot.orderId();
        return paymentRepository.findByRequestId(requestId).map(existing -> new IntentSelection(
                validateIdempotentCreate(existing, orderId, snapshot.userId(), snapshot.payableAmount(), channel),
                false)).orElseGet(() -> {
                    if (!"CREATED".equals(snapshot.status())) {
                        throw new BusinessException(ErrorCode.CONFLICT,
                                "order is not payable from " + snapshot.status());
                    }
                    return new IntentSelection(
                            persistIntent(requestId, orderId, snapshot.userId(), snapshot.payableAmount(), channel),
                            true);
                });
    }

    private PaymentOrder findByRequestId(String requestId) {
        return paymentRepository.findByRequestId(requestId).orElseThrow(
                () -> new BusinessException(ErrorCode.CONFLICT, "idempotent payment result is unavailable"));
    }

    public PaymentOrder get(long paymentId) {
        requireDetached();
        long hint = shardRouteIndex.resolveRequired("payment-id", Long.toString(paymentId), paymentId);
        return shardRoutingOperations.executeRead("payment_order", hint, () -> paymentRepository.findById(paymentId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "payment not found")));
    }

    public PaymentOrder callback(String channelTradeNo, long paymentId, BigDecimal paidAmount) {
        return callback(null, channelTradeNo, paymentId, paidAmount);
    }

    public PaymentOrder callback(PaymentCallbackCommand command) {
        requireDetached();
        callbackVerifier.verify(command);
        callbackReplayGuard.claim(command);
        verifyChannelPayment(command.channel(), command.channelTradeNo(), command.paidAmount(), "CNY");
        shardRoutingOperations.execute("payment_order", paymentRouteKey(command.paymentId()), () -> {
            PaymentOrder intent = currentPayment(command.paymentId());
            if (intent.status() == PaymentStatus.INITIATING && intent.channel().equals(command.channel())) {
                ChannelPaymentResult result =
                        paymentChannelClient.findByMerchantPaymentId(intent.channel(), intent.paymentId())
                                .filter(found -> command.channelTradeNo().equals(found.channelTradeNo()))
                                .orElseThrow(() -> new BusinessException(ErrorCode.DOWNSTREAM_UNAVAILABLE,
                                        "channel has not linked the trade to the payment intent"));
                ownershipGuard.checkWrite("payment", intent.orderId());
                applyChannelResult(intent, "CNY", result);
            }
            return null;
        });
        return callback(command.channel(), command.channelTradeNo(), command.paymentId(), command.paidAmount());
    }

    private PaymentOrder callback(String channel, String channelTradeNo, long paymentId, BigDecimal paidAmount) {
        requireDetached();
        String ownerId = channel == null ? "legacy" : channel;
        IdempotencyKey key = IdempotencyKey.of("payment-callback", ownerId, channelTradeNo, "callback");
        String requestDigest = idempotencyService.digest("channel=" + channel + ",tradeNo=" + channelTradeNo
                + ",paymentId=" + paymentId + ",paidAmount=" + paidAmount);
        return shardRoutingOperations.execute("payment_order", paymentRouteKey(paymentId), () -> {
            ownershipGuard.checkWrite("payment", currentPayment(paymentId).orderId());
            PaymentOrder recorded = locally(() -> IdempotencyExecutor.execute(idempotencyService, key,
                    "PaymentCallback", String.valueOf(paymentId), requestDigest,
                    () -> callbackInShard(channel, channelTradeNo, paymentId, paidAmount),
                    ignored -> currentPayment(paymentId), payment -> idempotencyService
                            .digest("paymentId=" + payment.paymentId() + ",status=" + payment.status())));
            return recorded.status() == PaymentStatus.SUCCEEDED && !recorded.orderConfirmed()
                    ? retryOrderConfirmationInShard(paymentId)
                    : recorded;
        });
    }

    private PaymentOrder callbackInShard(String channel, String channelTradeNo, long paymentId, BigDecimal paidAmount) {
        PaymentOrder payment = currentPayment(paymentId);
        paymentRepository.findByChannelAndTradeNo(channel, channelTradeNo).ifPresent(existing -> {
            if (existing.paymentId() != paymentId) {
                throw new BusinessException(ErrorCode.CONFLICT, "channel trade no already used");
            }
        });
        if (channel != null && !payment.channel().equals(channel)) {
            throw new BusinessException(ErrorCode.CONFLICT, "payment channel mismatch");
        }
        if (payment.amount().compareTo(paidAmount) != 0) {
            throw new BusinessException(ErrorCode.CONFLICT, "paid amount mismatch");
        }
        if (!channelTradeNo.equals(payment.channelTradeNo())) {
            throw new BusinessException(ErrorCode.CONFLICT, "payment channel trade no mismatch");
        }
        if (payment.status() == PaymentStatus.SUCCEEDED || payment.status() == PaymentStatus.REFUNDING
                || payment.status() == PaymentStatus.REFUNDED) {
            return payment;
        }
        PaymentOrder succeeded = payment.succeed(channelTradeNo);
        if (!paymentRepository.updateStatus(payment.paymentId(), PaymentStatus.CREATED, succeeded)) {
            return currentPayment(payment.paymentId());
        }
        appendDoubleEntry(succeeded, "PAYMENT", "payment:" + succeeded.paymentId(), "CHANNEL_CASH", "USER_PAYABLE");
        appendEvent(succeeded, EventTypes.PAYMENT_SUCCEEDED);
        businessMetrics.increment(BusinessMetricNames.PAYMENT_SUCCEEDED, "channel", succeeded.channel());
        return succeeded;
    }

    public PaymentOrder refund(long paymentId) {
        return refund(paymentId, null);
    }

    public PaymentOrder refund(long paymentId, ClientTrustContext trustContext) {
        requireDetached();
        IdempotencyKey key = IdempotencyKey.of("payment", String.valueOf(paymentId), "refund-" + paymentId, "refund");
        String requestDigest = idempotencyService.digest("paymentId=" + paymentId);
        return shardRoutingOperations.execute("payment_order", paymentRouteKey(paymentId), () -> {
            authorizeRefund(currentPayment(paymentId), trustContext);
            PaymentOrder result = locally(() -> IdempotencyExecutor.execute(idempotencyService, key, "PaymentRefund",
                    String.valueOf(paymentId), requestDigest, () -> enqueueRefund(currentPayment(paymentId)),
                    ignored -> currentPayment(paymentId),
                    payment -> idempotencyService.digest("paymentId=" + paymentId + ",status=" + payment.status())));
            publishRefundFor(result);
            return result;
        });
    }

    private void authorizeRefund(PaymentOrder payment, ClientTrustContext trustContext) {
        ownershipGuard.checkWrite("payment", payment.orderId());
        ClientTrustContext safeTrustContext = normalizeTrustContext(trustContext, payment.userId(), payment.channel());
        identityAccessGuard.requireAccess(safeTrustContext, payment.userId(), "payment:refund",
                "user:" + payment.userId());
        riskGuard.check(new RiskEvaluationRequest(RiskScene.REFUND, safeTrustContext.subjectId(payment.userId()),
                safeTrustContext.deviceId(), safeTrustContext.sourceIp(), payment.amount(), 1));
    }

    private PaymentOrder enqueueRefund(PaymentOrder payment) {
        if (payment.status() == PaymentStatus.REFUNDED) {
            return payment;
        }
        if (payment.status() != PaymentStatus.SUCCEEDED && payment.status() != PaymentStatus.REFUNDING) {
            throw new BusinessException(ErrorCode.CONFLICT, "payment cannot be refunded from " + payment.status());
        }
        PaymentRefundOrder refundOrder =
                settlementRepository.saveRefundIfAbsent(new PaymentRefundOrder(idGenerator.nextId(),
                        payment.paymentId(), "refund-" + payment.paymentId(), payment.channel(), null, payment.amount(),
                        PaymentRefundStatus.CREATED, "full refund", Instant.now(), Instant.now()));
        PaymentOrder refunding = payment.status() == PaymentStatus.SUCCEEDED ? payment.refunding() : payment;
        if (payment.status() == PaymentStatus.SUCCEEDED
                && !paymentRepository.updateStatus(payment.paymentId(), PaymentStatus.SUCCEEDED, refunding)) {
            refunding = currentPayment(payment.paymentId());
        }
        if (refundOrder.status() == PaymentRefundStatus.SUCCEEDED) {
            return completeRefund(refunding, refundOrder);
        }
        if (refundOrder.status() == PaymentRefundStatus.FAILED) {
            return restorePaymentAfterRefundFailure(refunding);
        }
        return refunding;
    }

    private void publishRefundFor(PaymentOrder payment) {
        var refund = settlementRepository.findRefundByRequestId("refund-" + payment.paymentId())
                .orElseThrow(() -> new BusinessException(ErrorCode.CONFLICT, "committed refund record is missing"));
        publishRefund(refund, payment);
    }

    private void publishRefund(PaymentRefundOrder refund, PaymentOrder payment) {
        if (refund.paymentId() != payment.paymentId()) {
            throw new BusinessException(ErrorCode.CONFLICT, "refund does not belong to the payment");
        }
        shardRouteIndex.publishActiveCommittedUnique("payment-refund-id", Long.toString(refund.refundId()),
                payment.orderId(), refund.createdAt());
    }

    public PaymentOrder resumeRefund(PaymentRefundOrder refund) {
        requireDetached();
        long owner = shardRouteIndex.ownerBeforeMutation("payment-id", Long.toString(refund.paymentId()),
                () -> currentPayment(refund.paymentId()).orderId());
        return shardRoutingOperations.execute("payment_order", owner, () -> {
            PaymentOrder payment = refundPaymentInShard(refund.paymentId(), owner);
            publishRefund(refund, payment);
            return refund.status() == PaymentRefundStatus.PROCESSING
                    ? refreshRefundInShard(refund.refundId(), payment.orderId())
                    : submitRefundInShard(refund.refundId(), payment.orderId());
        });
    }

    public PaymentOrder submitRefund(long refundId) {
        requireDetached();
        long owner = refundRouteKey(refundId);
        return shardRoutingOperations.execute("payment_order", owner, () -> submitRefundInShard(refundId, owner));
    }

    private PaymentOrder submitRefundInShard(long refundId, long owner) {
        PaymentRefundOrder refundOrder = settlementRepository.findRefundById(refundId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "refund order not found"));
        PaymentOrder payment = refundPaymentInShard(refundOrder.paymentId(), owner);
        if (refundOrder.status() != PaymentRefundStatus.CREATED) {
            return refundOrder.status() == PaymentRefundStatus.PROCESSING
                    ? refreshRefundInShard(refundId, owner)
                    : payment;
        }
        ChannelRefundResult channelResult = paymentChannelClient.requestRefund(refundOrder.requestId(),
                refundOrder.refundId(), payment.channel(), payment.channelTradeNo(), payment.amount(), "CNY");
        if (channelResult == null || channelResult.status() == null
                || channelResult.status() != ChannelOperationStatus.FAILED
                        && (channelResult.channelRefundNo() == null || channelResult.channelRefundNo().isBlank())) {
            throw new BusinessException(ErrorCode.DOWNSTREAM_UNAVAILABLE,
                    "payment channel returned an invalid refund response");
        }
        return applyRefundResult(refundOrder, channelResult);
    }

    public PaymentChannelStatement ingestChannelStatement(String channel, String channelTradeNo, long paymentId,
            BigDecimal amount, StatementType statementType, Instant occurredAt) {
        requireDetached();
        long route = paymentRouteKey(paymentId);
        return shardRoutingOperations.execute("payment_order", route, () -> {
            ownershipGuard.checkWrite("payment", route);
            var statement = locally(() -> ingestChannelStatementInShard(channel, channelTradeNo, paymentId, amount,
                    statementType, occurredAt));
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

    public List<PaymentChannelStatement> findUnreconciledStatements(int limit) {
        return settlementRepository.findUnreconciledStatements(Math.max(1, Math.min(limit, 1000)));
    }

    public PaymentReconciliationRecord reconcileStatement(long statementId) {
        requireDetached();
        long routeKey = shardRouteIndex.ownerBeforeMutation("payment-statement-id", statementId);
        return reconcileAt(statementId, routeKey, false);
    }

    public PaymentReconciliationRecord reconcilePendingStatement(PaymentChannelStatement statement) {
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
            return locally(() -> reconcileStatementInShard(statementId));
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

    public List<StatementWork> dueStatements(int limit) {
        return settlementRepository.dueStatements(limit);
    }

    public boolean claimStatement(StatementWork work) {
        requireDetached();
        return settlementRepository.claimStatement(work);
    }

    public boolean flagFailedStatementForReview(StatementWork work) {
        requireDetached();
        boolean flagged = settlementRepository.flagFailedStatementForReview(work);
        if (flagged) {
            businessMetrics.increment("emall_payment_statement_review", "result", "queued");
        }
        return flagged;
    }

    public PaymentReconciliationRecord reviewStatement(long statementId, long paymentId) {
        requireDetached();
        return reconcileAt(statementId, paymentRouteKey(paymentId), true, paymentId);
    }

    public List<PaymentOrder> findSucceededButUnconfirmed(int limit) {
        return paymentRepository.findUnconfirmedByStatus(PaymentStatus.SUCCEEDED, Math.max(1, Math.min(limit, 1000)));
    }

    public List<PaymentRefundOrder> findProcessingRefunds(int limit) {
        return settlementRepository.findRefundsByStatus(PaymentRefundStatus.PROCESSING,
                Math.max(1, Math.min(limit, 1000)));
    }

    public List<PaymentRefundOrder> dueRefunds(PaymentRefundStatus state, Instant now, int limit) {
        String partition = com.emall.common.sharding.ShardContext.current()
                .map(shard -> shard.databaseName() + ":" + shard.resolveTableName("payment_refund_order"))
                .orElse("local");
        long age = settlementRepository.oldestRefund(state)
                .map(created -> Math.max(0L, java.time.Duration.between(created, now).getSeconds())).orElse(0L);
        businessMetrics.recordGauge("emall_payment_refund_oldest_seconds", age, "status", state.name(), "partition",
                partition);
        return settlementRepository.dueRefunds(state, now, limit);
    }

    public boolean deferDueRefund(PaymentRefundOrder refund, Instant now) {
        return settlementRepository.deferDueRefund(refund.refundId(), refund.status(), now,
                now.plusSeconds(30 + Math.floorMod(refund.refundId(), 15)));
    }

    public List<PaymentRefundOrder> findCreatedRefunds(int limit) {
        return settlementRepository.findRefundsByStatus(PaymentRefundStatus.CREATED,
                Math.max(1, Math.min(limit, 1000)));
    }

    public PaymentOrder refreshRefund(long refundId) {
        requireDetached();
        long owner = refundRouteKey(refundId);
        return shardRoutingOperations.execute("payment_order", owner, () -> refreshRefundInShard(refundId, owner));
    }

    private PaymentOrder refundPaymentInShard(long paymentId, long owner) {
        var payment = currentPayment(paymentId);
        if (payment.orderId() != owner) {
            throw new BusinessException(ErrorCode.CONFLICT, "refund and payment have different owners");
        }
        ownershipGuard.checkWrite("payment", owner);
        return payment;
    }

    private PaymentOrder refreshRefundInShard(long refundId, long owner) {
        PaymentRefundOrder refund = settlementRepository.findRefundById(refundId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "refund order not found"));
        PaymentOrder payment = refundPaymentInShard(refund.paymentId(), owner);
        if (refund.status() == PaymentRefundStatus.SUCCEEDED) {
            return locally(() -> completeRefund(currentPayment(payment.paymentId()), refund));
        }
        if (refund.status() != PaymentRefundStatus.PROCESSING || refund.channelRefundNo() == null) {
            return payment;
        }
        ChannelRefundResult channelResult =
                paymentChannelClient.queryRefund(refund.channel(), refund.channelRefundNo());
        if (channelResult == null || channelResult.status() == null
                || !refund.channelRefundNo().equals(channelResult.channelRefundNo())) {
            throw new BusinessException(ErrorCode.DOWNSTREAM_UNAVAILABLE, "unverified channel refund result");
        }
        return channelResult.status() == ChannelOperationStatus.PROCESSING
                ? payment
                : applyRefundResult(refund, channelResult);
    }

    private PaymentOrder applyRefundResult(PaymentRefundOrder refund, ChannelRefundResult result) {
        PaymentRefundOrder next = switch (result.status()) {
            case SUCCEEDED -> refund.succeeded(result.channelRefundNo());
            case PROCESSING -> refund.processing(result.channelRefundNo());
            case FAILED -> refund.processing(result.channelRefundNo()).failed(result.message());
        };
        return locally(() -> {
            boolean won = settlementRepository.updateRefundStatus(refund.refundId(), refund.status(), next);
            PaymentOrder payment = currentPayment(refund.paymentId());
            if (!won) {
                return payment;
            }
            return switch (next.status()) {
                case SUCCEEDED -> completeRefund(payment, next);
                case FAILED -> restorePaymentAfterRefundFailure(payment);
                default -> payment;
            };
        });
    }

    public List<PaymentOrder> findAwaitingChannel(Instant cutoff, int limit) {
        return paymentRepository.findUnconfirmedByStatus(PaymentStatus.CREATED, Math.max(1, Math.min(limit, 1000)))
                .stream().filter(payment -> !payment.updatedAt().isAfter(cutoff)).toList();
    }

    public void queryAwaitingChannel(PaymentOrder candidate, Instant cutoff) {
        requireDetached();
        shardRoutingOperations.execute("payment_order", candidate.orderId(), () -> {
            ownershipGuard.checkWrite("payment", candidate.orderId());
            PaymentOrder payment = currentPayment(candidate.paymentId());
            if (payment.status() != PaymentStatus.CREATED || payment.updatedAt().isAfter(cutoff)) {
                return null;
            }
            paymentRepository.recordRecoveryAttempt(payment.paymentId(), PaymentStatus.CREATED);
            ChannelPaymentResult result =
                    paymentChannelClient.queryPayment(payment.channel(), payment.channelTradeNo());
            if (result == null || result.status() == null || !payment.channelTradeNo().equals(result.channelTradeNo())
                    || result.amount() == null || payment.amount().compareTo(result.amount()) != 0
                    || !"CNY".equals(result.currency())) {
                throw new BusinessException(ErrorCode.DOWNSTREAM_UNAVAILABLE, "unverified channel payment result");
            }
            if (result.status() == ChannelOperationStatus.SUCCEEDED) {
                locally(() -> callbackInShard(payment.channel(), payment.channelTradeNo(), payment.paymentId(),
                        payment.amount()));
            } else if (result.status() == ChannelOperationStatus.FAILED) {
                PaymentOrder closed = new PaymentOrder(payment.paymentId(), payment.requestId(), payment.orderId(),
                        payment.userId(), payment.amount(), payment.channel(), payment.channelTradeNo(),
                        PaymentStatus.CLOSED, false, payment.createdAt(), Instant.now());
                paymentRepository.updateStatus(payment.paymentId(), PaymentStatus.CREATED, closed);
            }
            return null;
        });
    }

    public PaymentOrder retryOrderConfirmation(long paymentId) {
        requireDetached();
        long routeKey = paymentRouteKey(paymentId);
        return shardRoutingOperations.execute("payment_order", routeKey, () -> {
            ownershipGuard.checkWrite("payment", routeKey);
            paymentRepository.recordRecoveryAttempt(paymentId, PaymentStatus.SUCCEEDED);
            return retryOrderConfirmationInShard(paymentId);
        });
    }

    private PaymentOrder retryOrderConfirmationInShard(long paymentId) {
        PaymentOrder payment = currentPayment(paymentId);
        ownershipGuard.checkWrite("payment", payment.orderId());
        if (payment.status() != PaymentStatus.SUCCEEDED || payment.orderConfirmed()) {
            return payment;
        }
        if (orderClient.confirmPayment(payment.orderId(), payment.paymentId(), payment.amount(), "CNY",
                payment.channelTradeNo())) {
            PaymentOrder confirmed = payment.confirmOrder();
            return paymentRepository.markOrderConfirmed(payment.paymentId(), PaymentStatus.SUCCEEDED, confirmed)
                    ? confirmed
                    : currentPayment(payment.paymentId());
        }
        businessMetrics.increment(BusinessMetricNames.PAYMENT_ORDER_CONFIRM_FAILED, "channel", payment.channel());
        OrderPaymentSnapshot snapshot = orderClient.paymentSnapshot(payment.orderId());
        if (snapshot != null && "CANCELLED".equals(snapshot.status()) && snapshot.orderId() == payment.orderId()
                && snapshot.userId() == payment.userId() && "CNY".equals(snapshot.currency())
                && payment.amount().compareTo(snapshot.payableAmount()) == 0) {
            PaymentOrder refund = locally(() -> enqueueRefund(payment));
            publishRefundFor(refund);
            return refund;
        }
        return payment;
    }

    private PaymentOrder persistIntent(String requestId, long orderId, long userId, BigDecimal amount, String channel) {
        if (amount.signum() <= 0) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "amount must be positive");
        }
        Instant now = Instant.now();
        long paymentId = idGenerator.nextId();
        PaymentOrder payment;
        try {
            payment = paymentRepository.save(new PaymentOrder(paymentId, requestId, orderId, userId, amount, channel,
                    null, PaymentStatus.INITIATING, false, now, now));
        } catch (DuplicateKeyException ex) {
            throw new BusinessException(ErrorCode.CONFLICT, "order or request already has a payment intent");
        }
        paymentRepository.saveRoute(payment.paymentId(), payment.requestId(), payment.orderId(), payment.userId());
        return payment;
    }

    public List<PaymentOrder> findInitiating(int limit) {
        return paymentRepository.findUnconfirmedByStatus(PaymentStatus.INITIATING, Math.max(1, Math.min(limit, 1000)));
    }

    public PaymentOrder recoverIntent(PaymentOrder candidate) {
        requireDetached();
        return shardRoutingOperations.execute("payment_order", candidate.orderId(), () -> {
            ownershipGuard.checkWrite("payment", candidate.orderId());
            paymentRepository.recordRecoveryAttempt(candidate.paymentId(), PaymentStatus.INITIATING);
            return submitIntent(paymentRepository.findById(candidate.paymentId()).orElseThrow(), "CNY", true);
        });
    }

    private PaymentOrder submitIntent(PaymentOrder intent, String currency, boolean recover) {
        if (intent.status() != PaymentStatus.INITIATING) {
            return intent;
        }
        // INITIATING remains recoverable until its committed ID is routable and the
        // channel accepts it.
        shardRouteIndex.publishActiveCommittedUnique("payment-id", Long.toString(intent.paymentId()), intent.orderId(),
                intent.createdAt());
        ChannelPaymentResult result = recover
                ? paymentChannelClient.findByMerchantPaymentId(intent.channel(), intent.paymentId()).orElse(null)
                : null;
        if (result == null) {
            if (recover && !"CREATED"
                    .equals(requireMatchingOrder(intent.orderId(), intent.userId(), intent.amount()).status())) {
                // An earlier request may still be in flight. Reconcile it, but never start a
                // new charge here.
                return intent;
            }
            result = paymentChannelClient.createPayment(intent.requestId(), intent.paymentId(), intent.orderId(),
                    intent.amount(), currency, intent.channel());
        }
        return applyChannelResult(intent, currency, result);
    }

    private PaymentOrder currentPayment(long paymentId) {
        return paymentRepository.findById(paymentId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "payment not found"));
    }

    private PaymentOrder applyChannelResult(PaymentOrder intent, String currency, ChannelPaymentResult result) {
        if (result == null || result.channelTradeNo() == null || result.channelTradeNo().isBlank()
                || result.status() == null || result.amount() == null || result.amount().compareTo(intent.amount()) != 0
                || !currency.equals(result.currency())) {
            throw new BusinessException(ErrorCode.DOWNSTREAM_UNAVAILABLE, "payment channel result is unknown");
        }
        PaymentOrder accepted = new PaymentOrder(intent.paymentId(), intent.requestId(), intent.orderId(),
                intent.userId(), intent.amount(), intent.channel(), result.channelTradeNo(),
                result.status() == ChannelOperationStatus.FAILED ? PaymentStatus.CLOSED : PaymentStatus.CREATED, false,
                intent.createdAt(), Instant.now());
        boolean settled = result.status() == ChannelOperationStatus.SUCCEEDED;
        return locally(() -> {
            paymentRepository.updateStatus(intent.paymentId(), PaymentStatus.INITIATING, accepted);
            PaymentOrder current = paymentRepository.findById(intent.paymentId()).orElseThrow();
            return settled && current.status() == PaymentStatus.CREATED
                    ? callbackInShard(intent.channel(), accepted.channelTradeNo(), intent.paymentId(), intent.amount())
                    : current;
        });
    }

    private PaymentOrder validateIdempotentCreate(PaymentOrder existing, long orderId, long userId, BigDecimal amount,
            String channel) {
        if (existing.orderId() != orderId || existing.userId() != userId || existing.amount().compareTo(amount) != 0
                || !existing.channel().equals(channel)) {
            throw new BusinessException(ErrorCode.CONFLICT, "requestId already used by different payment request");
        }
        return existing;
    }

    private OrderPaymentSnapshot requireMatchingOrder(long orderId, long userId, BigDecimal amount) {
        OrderPaymentSnapshot snapshot = orderClient.paymentSnapshot(orderId);
        if (snapshot == null || snapshot.orderId() != orderId) {
            throw new BusinessException(ErrorCode.DOWNSTREAM_UNAVAILABLE, "order payment snapshot is unavailable");
        }
        if (snapshot.userId() != userId) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "order does not belong to payment account");
        }
        if (snapshot.payableAmount().compareTo(amount) != 0) {
            throw new BusinessException(ErrorCode.CONFLICT, "payment amount does not match order payable amount");
        }
        if (!"CNY".equals(snapshot.currency())) {
            throw new BusinessException(ErrorCode.CONFLICT, "payment currency is not supported");
        }
        return snapshot;
    }

    private void verifyChannelPayment(String channel, String channelTradeNo, BigDecimal amount, String currency) {
        ChannelPaymentResult result = paymentChannelClient.queryPayment(channel, channelTradeNo);
        if (result == null || result.status() != ChannelOperationStatus.SUCCEEDED
                || !channelTradeNo.equals(result.channelTradeNo()) || result.amount().compareTo(amount) != 0
                || !currency.equals(result.currency())) {
            throw new BusinessException(ErrorCode.CONFLICT, "payment channel confirmation does not match callback");
        }
    }

    private PaymentOrder completeRefund(PaymentOrder payment, PaymentRefundOrder succeededRefund) {
        if (payment.status() == PaymentStatus.REFUNDED) {
            return payment;
        }
        PaymentOrder refunding = payment;
        if (payment.status() == PaymentStatus.SUCCEEDED) {
            refunding = payment.refunding();
            if (!paymentRepository.updateStatus(payment.paymentId(), PaymentStatus.SUCCEEDED, refunding)) {
                refunding = currentPayment(payment.paymentId());
            }
        }
        if (refunding.status() != PaymentStatus.REFUNDING) {
            throw new BusinessException(ErrorCode.CONFLICT, "payment is not in refunding state");
        }
        PaymentOrder refunded = refunding.refunded();
        if (!paymentRepository.updateStatus(payment.paymentId(), refunding.status(), refunded)) {
            return currentPayment(payment.paymentId());
        }
        appendDoubleEntry(refunded, "REFUND", "refund:" + succeededRefund.refundId(), "USER_PAYABLE", "CHANNEL_CASH");
        appendEvent(refunded, EventTypes.PAYMENT_REFUNDED);
        businessMetrics.increment(BusinessMetricNames.PAYMENT_REFUNDED, "channel", refunded.channel());
        return refunded;
    }

    private PaymentOrder restorePaymentAfterRefundFailure(PaymentOrder payment) {
        if (payment.status() != PaymentStatus.REFUNDING) {
            return payment;
        }
        PaymentOrder restored = payment.refundFailed();
        return paymentRepository.updateStatus(payment.paymentId(), PaymentStatus.REFUNDING, restored)
                ? restored
                : currentPayment(payment.paymentId());
    }

    private ClientTrustContext normalizeTrustContext(ClientTrustContext trustContext, long userId, String channel) {
        ClientTrustContext base = trustContext == null ? ClientTrustContext.anonymous() : trustContext;
        return base.withDefaults(userId, null, channel);
    }

    private void appendDoubleEntry(PaymentOrder payment, String businessType, String referenceId, String debitAccount,
            String creditAccount) {
        appendLedger(payment, LedgerDirection.DEBIT, debitAccount, businessType, referenceId);
        appendLedger(payment, LedgerDirection.CREDIT, creditAccount, businessType, referenceId);
    }

    private void appendLedger(PaymentOrder payment, LedgerDirection direction, String accountCode, String businessType,
            String referenceId) {
        try {
            settlementRepository.saveLedgerIfAbsent(new PaymentLedgerEntry(idGenerator.nextId(), payment.paymentId(),
                    payment.orderId(), payment.userId(), direction, accountCode, payment.amount(), "CNY", businessType,
                    referenceId, Instant.now()));
        } catch (org.springframework.dao.DataIntegrityViolationException ex) {
            businessMetrics.increment("emall_payment_ledger_conflict", "direction", direction.name());
            throw ex;
        }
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

    private void appendEvent(PaymentOrder payment, String eventType) {
        outboxRepository.save(OutboxEvent.create("payment-event-" + idGenerator.nextId(), "Payment",
                String.valueOf(payment.paymentId()), eventType, "payment", "0.1.0",
                new PaymentEventPayload(payment.paymentId(), payment.orderId(), payment.userId(), payment.amount(),
                        payment.status().name(), "CNY", payment.channelTradeNo())));
    }

    private long paymentRouteKey(long paymentId) {
        return shardRouteIndex.ownerBeforeMutation("payment-id", paymentId);
    }

    private long refundRouteKey(long refundId) {
        return shardRouteIndex.ownerBeforeMutation("payment-refund-id", refundId);
    }

    private static IdempotencyService localIdempotencyService() {
        return new IdempotencyService(new InMemoryIdempotencyRepository(), Clock.systemUTC(), Duration.ofSeconds(30),
                Duration.ofDays(1));
    }

    private static PaymentSecurityProperties localPaymentSecurityProperties() {
        PaymentSecurityProperties properties = new PaymentSecurityProperties();
        properties.setCallbackSecrets(Map.of("default", "local-test-payment-callback-secret-32-bytes"));
        return properties;
    }

    private static PaymentCallbackVerifier localCallbackVerifier() {
        return new PaymentCallbackVerifier(localPaymentSecurityProperties(), Clock.systemUTC());
    }
}
