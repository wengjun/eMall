ALTER TABLE order_record ADD COLUMN retry_attempts INT NOT NULL DEFAULT 0,
    ADD COLUMN next_retry_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    ADD INDEX idx_order_due (status, next_retry_at, order_id);
ALTER TABLE order_record_archive ADD COLUMN retry_attempts INT NOT NULL DEFAULT 0,
    ADD COLUMN next_retry_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6);
