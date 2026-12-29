ALTER TABLE processed_message ADD COLUMN shard_owner BIGINT NULL;
ALTER TABLE consumed_aggregate_version ADD COLUMN shard_owner BIGINT NULL;
