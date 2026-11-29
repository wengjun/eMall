package com.emall.payment.repository;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.emall.common.persistence.BoundedQuery;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.emall.payment.domain.PaymentChannelStatement;
import com.emall.payment.domain.PaymentLedgerEntry;
import com.emall.payment.domain.PaymentReconciliationRecord;
import com.emall.payment.domain.ReconciliationStatus;
import com.emall.payment.domain.PaymentRefundOrder;
import com.emall.payment.domain.PaymentRefundStatus;
import com.emall.payment.domain.StatementType;
import com.emall.payment.domain.StatementWork;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Repository;

@Repository
@ConditionalOnProperty(name = "emall.storage", havingValue = "jdbc", matchIfMissing = true)
public class MybatisPlusPaymentSettlementRepository implements PaymentSettlementRepository {
    private final PaymentRefundOrderMapper refundOrderMapper;
    private final PaymentLedgerEntryMapper ledgerEntryMapper;
    private final PaymentChannelStatementMapper statementMapper;
    private final PaymentReconciliationRecordMapper reconciliationRecordMapper;

    public MybatisPlusPaymentSettlementRepository(PaymentRefundOrderMapper refundOrderMapper,
            PaymentLedgerEntryMapper ledgerEntryMapper, PaymentChannelStatementMapper statementMapper,
            PaymentReconciliationRecordMapper reconciliationRecordMapper) {
        this.refundOrderMapper = refundOrderMapper;
        this.ledgerEntryMapper = ledgerEntryMapper;
        this.statementMapper = statementMapper;
        this.reconciliationRecordMapper = reconciliationRecordMapper;
    }

    @Override
    public PaymentRefundOrder saveRefundIfAbsent(PaymentRefundOrder refundOrder) {
        try {
            refundOrderMapper.insert(toEntity(refundOrder));
            return refundOrder;
        } catch (DuplicateKeyException ignored) {
            return toRefundDomain(refundOrderMapper
                    .selectOne(new QueryWrapper<PaymentRefundOrderEntity>().eq("request_id", refundOrder.requestId())));
        }
    }

    @Override
    public boolean updateRefundStatus(long refundId, PaymentRefundStatus expectedStatus,
            PaymentRefundOrder refundOrder) {
        PaymentRefundOrderEntity entity = toEntity(refundOrder);
        return refundOrderMapper.update(null,
                new UpdateWrapper<PaymentRefundOrderEntity>().set("channel_refund_no", entity.getChannelRefundNo())
                        .set("status", entity.getStatus()).set("reason", entity.getReason())
                        .set("next_attempt_at", entity.getUpdatedAt()).set("updated_at", entity.getUpdatedAt())
                        .eq("refund_id", refundId).eq("status", expectedStatus.name())) == 1;
    }

    @Override
    public Optional<PaymentRefundOrder> findRefundByRequestId(String requestId) {
        return Optional
                .ofNullable(refundOrderMapper
                        .selectOne(new QueryWrapper<PaymentRefundOrderEntity>().eq("request_id", requestId)))
                .map(this::toRefundDomain);
    }

    @Override
    public Optional<PaymentRefundOrder> findRefundById(long refundId) {
        return Optional.ofNullable(refundOrderMapper.selectById(refundId)).map(this::toRefundDomain);
    }

    @Override
    public List<PaymentRefundOrder> findRefundsByStatus(PaymentRefundStatus status, int limit) {
        int boundedLimit = Math.max(1, Math.min(limit, 1000));
        return refundOrderMapper
                .selectList(new QueryWrapper<PaymentRefundOrderEntity>().eq("status", status.name())
                        .orderByAsc("updated_at").last("LIMIT " + boundedLimit))
                .stream().map(this::toRefundDomain).toList();
    }

    @Override
    public List<PaymentRefundOrder> dueRefunds(PaymentRefundStatus status, Instant now, int limit) {
        return refundOrderMapper.selectList(new QueryWrapper<PaymentRefundOrderEntity>().eq("status", status.name())
                .le("next_attempt_at", databaseTime(now)).orderByAsc("next_attempt_at", "refund_id")
                .last("LIMIT " + BoundedQuery.limit(limit))).stream().map(this::toRefundDomain).toList();
    }

    @Override
    public boolean deferDueRefund(long refundId, PaymentRefundStatus status, Instant now, Instant retry) {
        return refundOrderMapper.update(null,
                new UpdateWrapper<PaymentRefundOrderEntity>().eq("refund_id", refundId).eq("status", status.name())
                        .le("next_attempt_at", databaseTime(now)).set("next_attempt_at", databaseTime(retry))) == 1;
    }

    @Override
    public Optional<Instant> oldestRefund(PaymentRefundStatus status) {
        return Optional
                .ofNullable(refundOrderMapper.selectOne(new QueryWrapper<PaymentRefundOrderEntity>()
                        .select("created_at").eq("status", status.name()).orderByAsc("created_at").last("LIMIT 1")))
                .map(row -> domainTime(row.getCreatedAt()));
    }

    @Override
    public PaymentLedgerEntry saveLedgerIfAbsent(PaymentLedgerEntry entry) {
        try {
            ledgerEntryMapper.insert(toEntity(entry));
        } catch (DuplicateKeyException conflict) {
            var existing = ledgerEntryMapper.selectOne(new QueryWrapper<PaymentLedgerEntryEntity>()
                    .eq("reference_id", entry.referenceId()).eq("account_code", entry.accountCode())
                    .eq("direction", entry.direction().name()).last("FOR UPDATE"));
            if (existing == null || existing.getLedgerId() != entry.ledgerId()
                    && ledgerEntryMapper.selectOne(new QueryWrapper<PaymentLedgerEntryEntity>()
                            .eq("ledger_id", entry.ledgerId()).last("FOR UPDATE")) != null) {
                throw new org.springframework.dao.DataIntegrityViolationException(
                        "unexpected ledger primary key collision", conflict);
            }
            return new PaymentLedgerEntry(existing.getLedgerId(), existing.getPaymentId(), existing.getOrderId(),
                    existing.getUserId(), com.emall.payment.domain.LedgerDirection.valueOf(existing.getDirection()),
                    existing.getAccountCode(), existing.getAmount(), existing.getCurrency(), existing.getBusinessType(),
                    existing.getReferenceId(), domainTime(existing.getCreatedAt())).requireSamePosting(entry);
        }
        return entry;
    }

    @Override
    public PaymentChannelStatement saveStatementIfAbsent(PaymentChannelStatement statement) {
        try {
            statementMapper.insert(toEntity(statement));
            return statement;
        } catch (DuplicateKeyException conflict) {
            var saved = statementMapper.selectOne(
                    new QueryWrapper<PaymentChannelStatementEntity>().eq("channel_trade_no", statement.channelTradeNo())
                            .eq("statement_type", statement.statementType().name()).last("FOR UPDATE"));
            if (saved == null) {
                throw conflict;
            }
            return toDomain(saved);
        }
    }

    @Override
    public List<PaymentChannelStatement> findUnreconciledStatements(int limit) {
        return statementMapper
                .selectList(new QueryWrapper<PaymentChannelStatementEntity>().eq("reconciled", false)
                        .orderByAsc("occurred_at").last("LIMIT " + BoundedQuery.limit(limit)))
                .stream().map(this::toDomain).toList();
    }

    @Override
    public List<StatementWork> dueStatements(int limit) {
        return statementMapper
                .selectList(new QueryWrapper<PaymentChannelStatementEntity>().eq("reconciled", false)
                        .eq("review_required", false).apply("next_attempt_at <= CURRENT_TIMESTAMP(6)")
                        .orderByAsc("next_attempt_at", "statement_id").last("LIMIT " + BoundedQuery.limit(limit)))
                .stream().map(row -> new StatementWork(toDomain(row), row.getReconcileAttempt())).toList();
    }

    @Override
    public boolean claimStatement(StatementWork work) {
        return statementMapper.update(null,
                new UpdateWrapper<PaymentChannelStatementEntity>().eq("statement_id", work.statement().statementId())
                        .eq("reconcile_attempt", work.previousAttempts()).eq("reconciled", false)
                        .eq("review_required", false).apply("next_attempt_at <= CURRENT_TIMESTAMP(6)")
                        .set("reconcile_attempt", work.claimedAttempt())
                        .setSql("next_attempt_at = TIMESTAMPADD(SECOND, {0}, CURRENT_TIMESTAMP(6))",
                                work.retryDelaySeconds())) == 1;
    }

    @Override
    public boolean flagFailedStatementForReview(StatementWork work) {
        return work.needsReviewOnFailure() && statementMapper.update(null,
                new UpdateWrapper<PaymentChannelStatementEntity>().eq("statement_id", work.statement().statementId())
                        .eq("reconcile_attempt", work.claimedAttempt()).eq("reconciled", false)
                        .eq("review_required", false).set("review_required", true)) == 1;
    }

    @Override
    public Optional<PaymentChannelStatement> findStatementForReview(long statementId, long paymentId) {
        return Optional
                .ofNullable(statementMapper
                        .selectOne(new QueryWrapper<PaymentChannelStatementEntity>().eq("statement_id", statementId)
                                .eq("payment_id", paymentId).eq("reconciled", false).eq("review_required", true)))
                .map(this::toDomain);
    }

    @Override
    public Optional<PaymentChannelStatement> findUnreconciledStatementById(long statementId) {
        return Optional.ofNullable(statementMapper.selectOne(new QueryWrapper<PaymentChannelStatementEntity>()
                .eq("statement_id", statementId).eq("reconciled", false))).map(this::toDomain);
    }

    @Override
    public PaymentReconciliationRecord saveReconciliationIfAbsent(PaymentReconciliationRecord record) {
        try {
            reconciliationRecordMapper.insert(toEntity(record));
            return record;
        } catch (DuplicateKeyException conflict) {
            var existing = reconciliationRecordMapper.selectOne(new QueryWrapper<PaymentReconciliationRecordEntity>()
                    .eq("statement_id", record.statementId()).last("FOR UPDATE"));
            if (existing == null) {
                throw conflict;
            }
            return new PaymentReconciliationRecord(existing.getRecordId(), existing.getStatementId(),
                    existing.getPaymentId(), existing.getChannelTradeNo(),
                    StatementType.valueOf(existing.getStatementType()),
                    ReconciliationStatus.valueOf(existing.getStatus()), existing.getMessage(),
                    domainTime(existing.getCreatedAt()));
        }
    }

    @Override
    public void markStatementReconciled(long statementId) {
        statementMapper.update(null, new UpdateWrapper<PaymentChannelStatementEntity>().set("reconciled", true)
                .set("review_required", false).eq("statement_id", statementId));
    }

    private PaymentLedgerEntryEntity toEntity(PaymentLedgerEntry entry) {
        PaymentLedgerEntryEntity entity = new PaymentLedgerEntryEntity();
        entity.setLedgerId(entry.ledgerId());
        entity.setPaymentId(entry.paymentId());
        entity.setOrderId(entry.orderId());
        entity.setUserId(entry.userId());
        entity.setDirection(entry.direction().name());
        entity.setAccountCode(entry.accountCode());
        entity.setAmount(entry.amount());
        entity.setCurrency(entry.currency());
        entity.setBusinessType(entry.businessType());
        entity.setReferenceId(entry.referenceId());
        entity.setCreatedAt(databaseTime(entry.createdAt()));
        return entity;
    }

    private PaymentRefundOrderEntity toEntity(PaymentRefundOrder refundOrder) {
        PaymentRefundOrderEntity entity = new PaymentRefundOrderEntity();
        entity.setRefundId(refundOrder.refundId());
        entity.setPaymentId(refundOrder.paymentId());
        entity.setRequestId(refundOrder.requestId());
        entity.setChannel(refundOrder.channel());
        entity.setChannelRefundNo(refundOrder.channelRefundNo());
        entity.setAmount(refundOrder.amount());
        entity.setStatus(refundOrder.status().name());
        entity.setReason(refundOrder.reason());
        entity.setNextAttemptAt(databaseTime(refundOrder.updatedAt()));
        entity.setCreatedAt(databaseTime(refundOrder.createdAt()));
        entity.setUpdatedAt(databaseTime(refundOrder.updatedAt()));
        return entity;
    }

    private PaymentRefundOrder toRefundDomain(PaymentRefundOrderEntity entity) {
        return new PaymentRefundOrder(entity.getRefundId(), entity.getPaymentId(), entity.getRequestId(),
                entity.getChannel(), entity.getChannelRefundNo(), entity.getAmount(),
                PaymentRefundStatus.valueOf(entity.getStatus()), entity.getReason(), domainTime(entity.getCreatedAt()),
                domainTime(entity.getUpdatedAt()));
    }

    private PaymentChannelStatementEntity toEntity(PaymentChannelStatement statement) {
        PaymentChannelStatementEntity entity = new PaymentChannelStatementEntity();
        entity.setStatementId(statement.statementId());
        entity.setChannel(statement.channel());
        entity.setChannelTradeNo(statement.channelTradeNo());
        entity.setPaymentId(statement.paymentId());
        entity.setAmount(statement.amount());
        entity.setStatementType(statement.statementType().name());
        entity.setOccurredAt(databaseTime(statement.occurredAt()));
        entity.setReconciled(statement.reconciled());
        entity.setCreatedAt(databaseTime(statement.createdAt()));
        return entity;
    }

    private PaymentChannelStatement toDomain(PaymentChannelStatementEntity entity) {
        return new PaymentChannelStatement(entity.getStatementId(), entity.getChannel(), entity.getChannelTradeNo(),
                entity.getPaymentId(), entity.getAmount(), StatementType.valueOf(entity.getStatementType()),
                domainTime(entity.getOccurredAt()), entity.getReconciled(), domainTime(entity.getCreatedAt()));
    }

    private PaymentReconciliationRecordEntity toEntity(PaymentReconciliationRecord record) {
        PaymentReconciliationRecordEntity entity = new PaymentReconciliationRecordEntity();
        entity.setRecordId(record.recordId());
        entity.setStatementId(record.statementId());
        entity.setPaymentId(record.paymentId());
        entity.setChannelTradeNo(record.channelTradeNo());
        entity.setStatementType(record.statementType().name());
        entity.setStatus(record.status().name());
        entity.setMessage(record.message());
        entity.setCreatedAt(databaseTime(record.createdAt()));
        return entity;
    }

    private LocalDateTime databaseTime(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private Instant domainTime(LocalDateTime time) {
        return time.toInstant(ZoneOffset.UTC);
    }
}
