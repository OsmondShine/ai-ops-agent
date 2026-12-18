-- Iteration 3 completion: idempotent submissions and retry scheduling metadata.
ALTER TABLE agent_run
    ADD COLUMN retry_at DATETIME(6) NULL AFTER deadline_at,
    ADD KEY idx_agent_run_retry_due (status, retry_at);

CREATE TABLE agent_request_idempotency (
    tenant_id       VARCHAR(128) NOT NULL,
    user_id         VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    request_hash    CHAR(64) NOT NULL,
    run_id          CHAR(36) NOT NULL,
    created_at      DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (tenant_id, user_id, idempotency_key),
    UNIQUE KEY uk_agent_idempotency_run (run_id),
    KEY idx_agent_idempotency_created (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
