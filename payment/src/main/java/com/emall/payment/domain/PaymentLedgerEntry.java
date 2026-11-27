package com.emall.payment.domain;

import java.math.BigDecimal;
import java.time.Instant;

public record PaymentLedgerEntry(long ledgerId, long paymentId, long orderId, long userId, LedgerDirection direction,
        String accountCode, BigDecimal amount, String currency, String businessType, String referenceId,
        Instant createdAt) {
    public PaymentLedgerEntry requireSamePosting(PaymentLedgerEntry requested) {
        if (paymentId != requested.paymentId || orderId != requested.orderId || userId != requested.userId
                || direction != requested.direction || !accountCode.equals(requested.accountCode)
                || amount.compareTo(requested.amount) != 0 || !currency.equals(requested.currency)
                || !businessType.equals(requested.businessType) || !referenceId.equals(requested.referenceId)) {
            throw new org.springframework.dao.DataIntegrityViolationException(
                    "conflicting ledger posting: " + referenceId);
        }
        return this;
    }
}
