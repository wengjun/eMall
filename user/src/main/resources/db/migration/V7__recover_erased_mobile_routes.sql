ALTER TABLE user_account ADD COLUMN release_lookup_hash CHAR(64) NULL;
ALTER TABLE user_account ADD COLUMN release_due_at TIMESTAMP(6) NULL;
ALTER TABLE user_account ADD COLUMN release_completed BOOLEAN NOT NULL DEFAULT FALSE;
CREATE INDEX idx_user_release_due ON user_account (release_due_at, user_id);
