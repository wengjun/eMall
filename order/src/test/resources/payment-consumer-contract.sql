-- H2 exercises transaction boundaries; the MySQL contract runs the production Flyway migrations.
CREATE TABLE order_record (
    order_id BIGINT PRIMARY KEY,
    request_id VARCHAR(128) NOT NULL UNIQUE,
    user_id BIGINT NOT NULL,
    sku_id BIGINT NOT NULL,
    quantity INT NOT NULL,
    client_type VARCHAR(16) NOT NULL,
    device_id VARCHAR(128) NOT NULL,
    channel VARCHAR(64) NOT NULL,
    unit_price DECIMAL(19, 2) NOT NULL,
    subtotal_amount DECIMAL(19, 2) NOT NULL,
    discount_amount DECIMAL(19, 2) NOT NULL,
    payable_amount DECIMAL(19, 2) NOT NULL,
    currency VARCHAR(8) NOT NULL,
    price_version BIGINT NOT NULL,
    coupon_id VARCHAR(128),
    inventory_reservation_id VARCHAR(128),
    status VARCHAR(32) NOT NULL,
    failure_reason VARCHAR(512),
    retry_attempts INT NOT NULL DEFAULT 0,
    next_retry_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    created_at TIMESTAMP(6) NOT NULL,
    updated_at TIMESTAMP(6) NOT NULL
);

CREATE TABLE order_payment_confirmation (
    order_id BIGINT PRIMARY KEY,
    payment_id BIGINT NOT NULL UNIQUE,
    paid_amount DECIMAL(19, 2) NOT NULL,
    currency VARCHAR(8) NOT NULL,
    channel_trade_no VARCHAR(128) NOT NULL UNIQUE,
    confirmed_at TIMESTAMP(6) NOT NULL
);

CREATE TABLE processed_message (
    shard_owner BIGINT NULL,
    message_id VARCHAR(128) PRIMARY KEY,
    status VARCHAR(32) NOT NULL,
    retry_count INT NOT NULL,
    last_error_code VARCHAR(64),
    last_error VARCHAR(1024),
    processed_at TIMESTAMP(6) NOT NULL,
    updated_at TIMESTAMP(6) NOT NULL,
    dead_at TIMESTAMP(6)
);

CREATE TABLE consumed_aggregate_version (
    shard_owner BIGINT NULL,
    consumer_aggregate_id VARCHAR(320) PRIMARY KEY,
    consumer_name VARCHAR(64) NOT NULL,
    aggregate_type VARCHAR(64) NOT NULL,
    aggregate_id VARCHAR(128) NOT NULL,
    aggregate_version BIGINT NOT NULL,
    event_id VARCHAR(128) NOT NULL,
    updated_at TIMESTAMP(6) NOT NULL
);

CREATE TABLE outbox_event (
    event_id VARCHAR(128) PRIMARY KEY,
    aggregate_type VARCHAR(64) NOT NULL,
    aggregate_id VARCHAR(128) NOT NULL,
    event_type VARCHAR(128) NOT NULL,
    payload TEXT NOT NULL,
    status VARCHAR(32) NOT NULL,
    retry_count INT NOT NULL,
    next_retry_at TIMESTAMP(6) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL,
    updated_at TIMESTAMP(6) NOT NULL,
    shard_id INT NOT NULL DEFAULT 0,
    claimed_by VARCHAR(128),
    claimed_until TIMESTAMP(6),
    published_at TIMESTAMP(6),
    error_code VARCHAR(128),
    last_error VARCHAR(1024),
    schema_version INT NOT NULL DEFAULT 1,
    aggregate_version BIGINT NOT NULL DEFAULT 0,
    producer VARCHAR(64),
    producer_version VARCHAR(64),
    occurred_at TIMESTAMP(6),
    trace_id VARCHAR(64),
    correlation_id VARCHAR(128)
);

CREATE TABLE outbox_aggregate_sequence (
    aggregate_key VARCHAR(256) PRIMARY KEY,
    aggregate_version BIGINT NOT NULL,
    updated_at TIMESTAMP(6) NOT NULL
);
