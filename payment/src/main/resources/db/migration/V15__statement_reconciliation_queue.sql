ALTER TABLE payment_channel_statement ADD COLUMN reconcile_attempt BIGINT NOT NULL DEFAULT 0;
ALTER TABLE payment_channel_statement ADD COLUMN review_required BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE payment_channel_statement ADD COLUMN next_attempt_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6);
CREATE INDEX idx_statement_due ON payment_channel_statement (reconciled, review_required, next_attempt_at, statement_id);

ALTER TABLE payment_channel_statement_archive ADD COLUMN reconcile_attempt BIGINT NOT NULL DEFAULT 0;
ALTER TABLE payment_channel_statement_archive ADD COLUMN review_required BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE payment_channel_statement_archive ADD COLUMN next_attempt_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6);
