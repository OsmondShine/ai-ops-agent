CREATE TABLE agent_approval_request (
    approval_id CHAR(36) NOT NULL,
    run_id CHAR(36) NOT NULL,
    tenant_id VARCHAR(128) NOT NULL,
    requester_user_id VARCHAR(128) NOT NULL,
    tool_call_id VARCHAR(128) NOT NULL,
    tool_name VARCHAR(128) NOT NULL,
    risk_level VARCHAR(16) NOT NULL,
    environment VARCHAR(32) NOT NULL,
    target_resource VARCHAR(512) NOT NULL DEFAULT '',
    argument_digest CHAR(64) NOT NULL,
    sanitized_arguments JSON NOT NULL,
    policy_version VARCHAR(32) NOT NULL,
    required_approvals SMALLINT NOT NULL DEFAULT 1,
    approval_count SMALLINT NOT NULL DEFAULT 0,
    status VARCHAR(16) NOT NULL,
    requested_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    expires_at DATETIME(6) NOT NULL,
    decided_at DATETIME(6) NULL,
    consumed_at DATETIME(6) NULL,
    PRIMARY KEY (approval_id),
    UNIQUE KEY uk_agent_approval_binding (run_id, tool_call_id, tool_name, argument_digest, policy_version),
    KEY idx_agent_approval_tenant_status (tenant_id, status, requested_at),
    KEY idx_agent_approval_expiry (status, expires_at),
    KEY idx_agent_approval_run (run_id, status),
    CONSTRAINT fk_agent_approval_run FOREIGN KEY (run_id) REFERENCES agent_run(run_id),
    CONSTRAINT chk_agent_approval_risk CHECK (risk_level IN ('WRITE','DESTRUCTIVE')),
    CONSTRAINT chk_agent_approval_status CHECK (status IN ('PENDING','APPROVED','REJECTED','EXPIRED','CONSUMED','REVOKED')),
    CONSTRAINT chk_agent_approval_required CHECK (required_approvals BETWEEN 1 AND 2),
    CONSTRAINT chk_agent_approval_count CHECK (approval_count BETWEEN 0 AND 2)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE agent_approval_decision (
    decision_id BIGINT NOT NULL AUTO_INCREMENT,
    approval_id CHAR(36) NOT NULL,
    tenant_id VARCHAR(128) NOT NULL,
    approver_user_id VARCHAR(128) NOT NULL,
    decision VARCHAR(8) NOT NULL,
    reason VARCHAR(512) NOT NULL DEFAULT '',
    decided_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (decision_id),
    UNIQUE KEY uk_agent_approval_approver (approval_id, approver_user_id),
    KEY idx_agent_approval_decision_tenant (tenant_id, approver_user_id, decided_at),
    CONSTRAINT fk_agent_approval_decision_request FOREIGN KEY (approval_id)
        REFERENCES agent_approval_request(approval_id),
    CONSTRAINT chk_agent_approval_decision CHECK (decision IN ('APPROVE','REJECT'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE agent_security_audit (
    audit_id BIGINT NOT NULL AUTO_INCREMENT,
    tenant_id VARCHAR(128) NOT NULL,
    actor_user_id VARCHAR(128) NOT NULL,
    action VARCHAR(64) NOT NULL,
    resource_id VARCHAR(128) NOT NULL,
    details_json JSON NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (audit_id),
    KEY idx_agent_security_audit_tenant_created (tenant_id, created_at),
    KEY idx_agent_security_audit_resource (resource_id, created_at),
    KEY idx_agent_security_audit_actor (tenant_id, actor_user_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
