-- Provision on the independent witness primary, never as part of a directory database restore.
CREATE TABLE IF NOT EXISTS shard_witness_namespace (
    namespace VARCHAR(64) PRIMARY KEY,
    virtual_shard_count INT NOT NULL
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS shard_witness_head (
    namespace VARCHAR(64) NOT NULL,
    virtual_shard INT NOT NULL,
    mapping_version BIGINT NOT NULL,
    placement_json TEXT NOT NULL,
    recovery_json TEXT NOT NULL,
    PRIMARY KEY (namespace, virtual_shard),
    FOREIGN KEY (namespace) REFERENCES shard_witness_namespace(namespace)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS shard_witness_layout (
    namespace VARCHAR(64) PRIMARY KEY,
    layout_sha256 CHAR(64) NOT NULL,
    layout_json MEDIUMTEXT NOT NULL,
    inventory_sha256 CHAR(64) NOT NULL,
    enrollment_kind VARCHAR(8) NOT NULL,
    recorded_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    FOREIGN KEY (namespace) REFERENCES shard_witness_namespace(namespace)
) ENGINE=InnoDB;
