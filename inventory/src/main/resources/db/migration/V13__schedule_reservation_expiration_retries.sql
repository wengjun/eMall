ALTER TABLE inventory_reservation
    ADD COLUMN expiration_retry_at DATETIME(6) NULL,
    ADD INDEX idx_reservation_due (status, expiration_retry_at, expires_at, request_id),
    ALGORITHM=INPLACE, LOCK=NONE;

ALTER TABLE inventory_reservation_archive
    ADD COLUMN expiration_retry_at DATETIME(6) NULL,
    ALGORITHM=INPLACE, LOCK=NONE;
