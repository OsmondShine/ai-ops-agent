-- Iteration 4: durable dispatch, worker leases and monotonic fencing.
ALTER TABLE agent_run
    ADD COLUMN execution_context_json JSON NULL AFTER request_json,
    ADD COLUMN lease_owner VARCHAR(128) NULL AFTER retry_at,
    ADD COLUMN lease_until DATETIME(6) NULL AFTER lease_owner,
    ADD COLUMN heartbeat_at DATETIME(6) NULL AFTER lease_until,
    ADD COLUMN fencing_token BIGINT NOT NULL DEFAULT 0 AFTER heartbeat_at,
    ADD KEY idx_agent_run_lease_recovery (status, lease_until),
    ADD KEY idx_agent_run_queued (status, created_at);

CREATE TABLE agent_outbox (
    outbox_id CHAR(36) NOT NULL,
    aggregate_id CHAR(36) NOT NULL,
    event_type VARCHAR(64) NOT NULL,
    payload JSON NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    publish_attempts INT NOT NULL DEFAULT 0,
    available_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    published_at DATETIME(6) NULL,
    last_error VARCHAR(512) NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (outbox_id),
    UNIQUE KEY uk_agent_outbox_aggregate_event (aggregate_id, event_type),
    KEY idx_agent_outbox_pending (status, available_at, created_at),
    CONSTRAINT fk_agent_outbox_run FOREIGN KEY (aggregate_id) REFERENCES agent_run(run_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
