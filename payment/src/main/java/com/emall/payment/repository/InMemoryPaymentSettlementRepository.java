package com.emall.payment.repository;

import com.emall.payment.domain.PaymentChannelStatement;
import com.emall.payment.domain.PaymentLedgerEntry;
import com.emall.payment.domain.PaymentReconciliationRecord;
import com.emall.payment.domain.PaymentRefundOrder;
import com.emall.payment.domain.PaymentRefundStatus;
import com.emall.payment.domain.StatementWork;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Repository;

@Repository
@ConditionalOnProperty(name = "emall.storage", havingValue = "memory")
public class InMemoryPaymentSettlementRepository implements PaymentSettlementRepository {
    private final ConcurrentMap<String, PaymentRefundOrder> refundsByRequest = new ConcurrentHashMap<>();
    private final ConcurrentMap<Long, PaymentRefundOrder> refundsById = new ConcurrentHashMap<>();
    private final ConcurrentMap<Long, java.time.Instant> refundRetry = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, PaymentLedgerEntry> ledgerByReference = new ConcurrentHashMap<>();
    private final ConcurrentMap<Long, String> ledgerReferencesById = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, PaymentChannelStatement> statementsByKey = new ConcurrentHashMap<>();
    private final ConcurrentMap<Long, PaymentChannelStatement> statementsById = new ConcurrentHashMap<>();
    private record Schedule(long attempts, Instant due, boolean review) {
    }
    private final java.util.Map<Long, Schedule> statementSchedule = new java.util.HashMap<>();
    private final ConcurrentMap<Long, PaymentReconciliationRecord> reconciliationByStatement =
            new ConcurrentHashMap<>();

    @Override
    public PaymentRefundOrder saveRefundIfAbsent(PaymentRefundOrder refundOrder) {
        PaymentRefundOrder saved = refundsByRequest.putIfAbsent(refundOrder.requestId(), refundOrder);
        PaymentRefundOrder result = saved == null ? refundOrder : saved;
        refundsById.putIfAbsent(result.refundId(), result);
        return result;
    }

    @Override
    public synchronized boolean updateRefundStatus(long refundId, PaymentRefundStatus expectedStatus,
            PaymentRefundOrder refundOrder) {
        AtomicFlag updated = new AtomicFlag();
        refundsById.computeIfPresent(refundId, (id, existing) -> {
            if (existing.status() != expectedStatus) {
                return existing;
            }
            updated.mark();
            refundRetry.remove(refundId);
            refundsByRequest.put(refundOrder.requestId(), refundOrder);
            return refundOrder;
        });
        return updated.value();
    }

    @Override
    public Optional<PaymentRefundOrder> findRefundByRequestId(String requestId) {
        return Optional.ofNullable(refundsByRequest.get(requestId));
    }

    @Override
    public Optional<PaymentRefundOrder> findRefundById(long refundId) {
        return Optional.ofNullable(refundsById.get(refundId));
    }

    @Override
    public List<PaymentRefundOrder> findRefundsByStatus(PaymentRefundStatus status, int limit) {
        return refundsById.values().stream().filter(refund -> refund.status() == status)
                .sorted(Comparator.comparing(PaymentRefundOrder::updatedAt)).limit(limit).toList();
    }

    @Override
    public synchronized List<PaymentRefundOrder> dueRefunds(PaymentRefundStatus status, java.time.Instant now,
            int limit) {
        return refundsById.values().stream().filter(row -> row.status() == status && !retryAt(row).isAfter(now))
                .sorted(Comparator.comparing(this::retryAt).thenComparingLong(PaymentRefundOrder::refundId))
                .limit(limit).toList();
    }

    private java.time.Instant retryAt(PaymentRefundOrder row) {
        return refundRetry.getOrDefault(row.refundId(), row.updatedAt());
    }

    @Override
    public synchronized boolean deferDueRefund(long id, PaymentRefundStatus status, java.time.Instant now,
            java.time.Instant retry) {
        var row = refundsById.get(id);
        if (row == null || row.status() != status || retryAt(row).isAfter(now)) {
            return false;
        }
        refundRetry.put(id, retry);
        return true;
    }

    @Override
    public Optional<java.time.Instant> oldestRefund(PaymentRefundStatus status) {
        return refundsById.values().stream().filter(row -> row.status() == status).map(PaymentRefundOrder::createdAt)
                .min(Comparator.naturalOrder());
    }

    @Override
    public synchronized PaymentLedgerEntry saveLedgerIfAbsent(PaymentLedgerEntry entry) {
        String key = entry.referenceId() + "|" + entry.accountCode() + "|" + entry.direction();
        String previous = ledgerReferencesById.get(entry.ledgerId());
        if (previous != null && !previous.equals(key)) {
            throw new org.springframework.dao.DataIntegrityViolationException(
                    "unexpected ledger primary key collision");
        }
        PaymentLedgerEntry existing = ledgerByReference.putIfAbsent(key, entry);
        if (existing != null) {
            return existing.requireSamePosting(entry);
        }
        ledgerReferencesById.put(entry.ledgerId(), key);
        return entry;
    }

    @Override
    public synchronized PaymentChannelStatement saveStatementIfAbsent(PaymentChannelStatement statement) {
        String key = statement.channelTradeNo() + "|" + statement.statementType();
        PaymentChannelStatement saved = statementsByKey.putIfAbsent(key, statement);
        PaymentChannelStatement result = saved == null ? statement : saved;
        statementsById.putIfAbsent(result.statementId(), result);
        if (saved == null && !result.reconciled()) {
            statementSchedule.put(result.statementId(), new Schedule(0, Instant.now(), false));
        }
        return result;
    }

    @Override
    public List<PaymentChannelStatement> findUnreconciledStatements(int limit) {
        return statementsById.values().stream().filter(statement -> !statement.reconciled())
                .sorted(Comparator.comparing(PaymentChannelStatement::occurredAt)).limit(limit).toList();
    }

    @Override
    public synchronized List<StatementWork> dueStatements(int limit) {
        var now = Instant.now();
        return statementSchedule.entrySet().stream()
                .filter(e -> !e.getValue().review() && !e.getValue().due().isAfter(now))
                .sorted(Comparator.<java.util.Map.Entry<Long, Schedule>, Instant>comparing(e -> e.getValue().due())
                        .thenComparingLong(e -> e.getKey()))
                .limit(com.emall.common.persistence.BoundedQuery.limit(limit))
                .map(e -> new StatementWork(statementsById.get(e.getKey()), e.getValue().attempts())).toList();
    }

    @Override
    public synchronized boolean claimStatement(StatementWork work) {
        long id = work.statement().statementId();
        var slot = statementSchedule.get(id);
        var now = Instant.now();
        if (slot == null || slot.review() || slot.attempts() != work.previousAttempts() || slot.due().isAfter(now)) {
            return false;
        }
        statementSchedule.put(id,
                new Schedule(work.claimedAttempt(), now.plusSeconds(work.retryDelaySeconds()), false));
        return true;
    }

    @Override
    public synchronized boolean flagFailedStatementForReview(StatementWork work) {
        long id = work.statement().statementId();
        var slot = statementSchedule.get(id);
        if (!work.needsReviewOnFailure() || slot == null || slot.review() || slot.attempts() != work.claimedAttempt()) {
            return false;
        }
        statementSchedule.put(id, new Schedule(slot.attempts(), slot.due(), true));
        return true;
    }

    @Override
    public synchronized Optional<PaymentChannelStatement> findStatementForReview(long statementId, long paymentId) {
        var slot = statementSchedule.get(statementId);
        return slot != null && slot.review()
                ? findUnreconciledStatementById(statementId).filter(row -> row.paymentId() == paymentId)
                : Optional.empty();
    }

    @Override
    public Optional<PaymentChannelStatement> findUnreconciledStatementById(long statementId) {
        return Optional.ofNullable(statementsById.get(statementId)).filter(statement -> !statement.reconciled());
    }

    @Override
    public PaymentReconciliationRecord saveReconciliationIfAbsent(PaymentReconciliationRecord record) {
        reconciliationByStatement.putIfAbsent(record.statementId(), record);
        return reconciliationByStatement.get(record.statementId());
    }

    @Override
    public synchronized void markStatementReconciled(long statementId) {
        PaymentChannelStatement statement = statementsById.get(statementId);
        if (statement == null) {
            return;
        }
        PaymentChannelStatement reconciled = statement.markReconciled();
        statementSchedule.remove(statementId);
        statementsById.put(statementId, reconciled);
        statementsByKey.put(statement.channelTradeNo() + "|" + statement.statementType(), reconciled);
    }

    private static final class AtomicFlag {
        private boolean value;

        void mark() {
            value = true;
        }

        boolean value() {
            return value;
        }
    }
}
