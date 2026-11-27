ALTER TABLE idempotency_record ADD COLUMN attempt_id CHAR(36) NULL;
ALTER TABLE idempotency_record_archive ADD COLUMN attempt_id CHAR(36) NULL;
