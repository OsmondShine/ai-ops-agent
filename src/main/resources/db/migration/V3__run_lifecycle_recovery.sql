-- Iteration 3: durable lifecycle metadata and recovery indexes.
ALTER TABLE agent_run
    ADD COLUMN retry_of_run_id CHAR(36) NULL AFTER run_id,
    ADD COLUMN attempt_no INT NOT NULL DEFAULT 1 AFTER retry_of_run_id,
    ADD COLUMN deadline_at DATETIME(6) NULL AFTER started_at,
    ADD COLUMN recovery_count INT NOT NULL DEFAULT 0 AFTER attempt_no,
    ADD COLUMN retry_count INT NOT NULL DEFAULT 0 AFTER recovery_count,
    ADD COLUMN retry_root_run_id CHAR(36) NULL AFTER retry_of_run_id,
    ADD KEY idx_agent_run_recovery (status, updated_at),
    ADD KEY idx_agent_run_retry_of (retry_of_run_id);
