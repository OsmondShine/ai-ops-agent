CREATE TABLE agent_run (
    run_id              CHAR(36)      NOT NULL,
    tenant_id           VARCHAR(128)  NOT NULL,
    user_id             VARCHAR(128)  NOT NULL,
    agent_code          VARCHAR(64)   NOT NULL,
    task_description    TEXT          NOT NULL,
    request_json        JSON          NULL,
    status              VARCHAR(32)   NOT NULL,
    current_step        INT           NOT NULL DEFAULT 0,
    next_step_no        INT           NOT NULL DEFAULT 1,
    next_message_no     INT           NOT NULL DEFAULT 1,
    max_steps           INT           NOT NULL DEFAULT 20,
    total_tokens        BIGINT        NOT NULL DEFAULT 0,
    total_tool_calls    INT           NOT NULL DEFAULT 0,
    cancel_requested    TINYINT(1)    NOT NULL DEFAULT 0,
    final_answer        MEDIUMTEXT    NULL,
    error_code          VARCHAR(128)  NULL,
    error_message       TEXT          NULL,
    version             BIGINT        NOT NULL DEFAULT 0,
    created_at          DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    started_at          DATETIME(6)   NULL,
    completed_at        DATETIME(6)   NULL,
    updated_at          DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (run_id),
    KEY idx_agent_run_tenant_created (tenant_id, created_at),
    KEY idx_agent_run_status_created (status, created_at),
    KEY idx_agent_run_user_created (tenant_id, user_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE agent_step (
    step_id             CHAR(36)      NOT NULL,
    run_id              CHAR(36)      NOT NULL,
    step_no             INT           NOT NULL,
    step_type           VARCHAR(32)   NOT NULL,
    name                VARCHAR(128)  NOT NULL,
    status              VARCHAR(32)   NOT NULL,
    input_json          JSON          NULL,
    output_json         JSON          NULL,
    error_code          VARCHAR(128)  NULL,
    error_message       TEXT          NULL,
    started_at          DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    completed_at        DATETIME(6)   NULL,
    duration_ms         BIGINT        NULL,
    PRIMARY KEY (step_id),
    UNIQUE KEY uk_agent_step_run_no (run_id, step_no),
    KEY idx_agent_step_run_started (run_id, started_at),
    CONSTRAINT fk_agent_step_run FOREIGN KEY (run_id) REFERENCES agent_run (run_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE agent_message (
    message_id          CHAR(36)      NOT NULL,
    run_id              CHAR(36)      NOT NULL,
    message_no          INT           NOT NULL,
    step_id             CHAR(36)      NULL,
    role                VARCHAR(32)   NOT NULL,
    content             MEDIUMTEXT    NOT NULL,
    token_count         INT           NULL,
    created_at          DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (message_id),
    UNIQUE KEY uk_agent_message_run_no (run_id, message_no),
    KEY idx_agent_message_run_created (run_id, created_at),
    CONSTRAINT fk_agent_message_run FOREIGN KEY (run_id) REFERENCES agent_run (run_id),
    CONSTRAINT fk_agent_message_step FOREIGN KEY (step_id) REFERENCES agent_step (step_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE agent_event (
    event_id             BIGINT        NOT NULL AUTO_INCREMENT,
    run_id               CHAR(36)      NOT NULL,
    event_type           VARCHAR(64)   NOT NULL,
    event_payload        JSON          NULL,
    created_at           DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (event_id),
    KEY idx_agent_event_run_id (run_id, event_id),
    CONSTRAINT fk_agent_event_run FOREIGN KEY (run_id) REFERENCES agent_run (run_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
