ALTER TABLE identity_lifecycle ADD COLUMN last_transition_version BIGINT NOT NULL DEFAULT 0;
