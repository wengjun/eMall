ALTER TABLE payment_refund_order ADD COLUMN next_attempt_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6);
CREATE INDEX idx_refund_due ON payment_refund_order (status, next_attempt_at, refund_id);
CREATE INDEX idx_refund_age ON payment_refund_order (status, created_at);
