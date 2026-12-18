-- Iteration 5: bounded tenant admission, durable retry scheduling and worker governance.
ALTER TABLE agent_run
    ADD COLUMN execution_retry_count INT NOT NULL DEFAULT 0 AFTER retry_count,
    ADD COLUMN tenant_slot_acquired TINYINT(1) NOT NULL DEFAULT 0 AFTER fencing_token,
    ADD KEY idx_agent_run_retry_ready (status, retry_at, created_at);

CREATE TABLE agent_tenant_runtime_limit (
    tenant_id VARCHAR(128) NOT NULL,
    max_running INT NOT NULL DEFAULT 2,
    max_queued INT NOT NULL DEFAULT 100,
    running_count INT NOT NULL DEFAULT 0,
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
        ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (tenant_id),
    CONSTRAINT chk_agent_tenant_max_running CHECK (max_running > 0),
    CONSTRAINT chk_agent_tenant_max_queued CHECK (max_queued > 0),
    CONSTRAINT chk_agent_tenant_running_count CHECK (running_count >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE agent_outbox_dead_letter (
    dead_letter_id BIGINT NOT NULL AUTO_INCREMENT,
    outbox_id CHAR(36) NOT NULL,
    aggregate_id CHAR(36) NOT NULL,
    event_type VARCHAR(64) NOT NULL,
    payload JSON NOT NULL,
    publish_attempts INT NOT NULL,
    last_error VARCHAR(512) NULL,
    dead_lettered_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (dead_letter_id),
    UNIQUE KEY uk_agent_outbox_dead_letter_outbox (outbox_id),
    KEY idx_agent_outbox_dead_letter_aggregate (aggregate_id,dead_lettered_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE agent_global_runtime_limit (
    singleton_id TINYINT NOT NULL,
    max_queued INT NOT NULL DEFAULT 5000,
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
        ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (singleton_id),
    CONSTRAINT chk_agent_global_limit_singleton CHECK (singleton_id=1),
    CONSTRAINT chk_agent_global_max_queued CHECK (max_queued > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE agent_broker_dead_letter (
    dead_letter_id BIGINT NOT NULL AUTO_INCREMENT,
    run_id VARCHAR(128) NOT NULL,
    message_hash CHAR(64) NOT NULL,
    message_body TEXT NOT NULL,
    reason VARCHAR(128) NOT NULL,
    received_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (dead_letter_id),
    UNIQUE KEY uk_agent_broker_dead_letter_hash (message_hash),
    KEY idx_agent_broker_dead_letter_run (run_id,received_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
