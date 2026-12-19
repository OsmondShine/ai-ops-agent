ALTER TABLE agent_security_audit
    ADD COLUMN event_id CHAR(36) NULL,
    ADD COLUMN previous_hash CHAR(64) NULL,
    ADD COLUMN event_hash CHAR(64) NULL,
    ADD COLUMN canonical_payload LONGTEXT NULL,
    ADD UNIQUE KEY uk_agent_security_audit_event (event_id),
    ADD KEY idx_agent_security_audit_chain (tenant_id,audit_id,event_hash);

CREATE TABLE agent_security_audit_head (
    tenant_id VARCHAR(128) NOT NULL,
    last_hash CHAR(64) NOT NULL,
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (tenant_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE agent_iam_user (
    tenant_id VARCHAR(128) NOT NULL,
    user_id VARCHAR(128) NOT NULL,
    active TINYINT(1) NOT NULL DEFAULT 1,
    max_lookback_minutes INT NOT NULL DEFAULT 120,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (tenant_id,user_id),
    CONSTRAINT chk_agent_iam_lookback CHECK (max_lookback_minutes BETWEEN 1 AND 10080)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE agent_iam_role (
    role_id BIGINT NOT NULL AUTO_INCREMENT,
    tenant_id VARCHAR(128) NOT NULL,
    role_key VARCHAR(64) NOT NULL,
    display_name VARCHAR(128) NOT NULL,
    description VARCHAR(512) NOT NULL DEFAULT '',
    active TINYINT(1) NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (role_id),
    UNIQUE KEY uk_agent_iam_role_tenant_key (tenant_id,role_key),
    UNIQUE KEY uk_agent_iam_role_tenant_id (tenant_id,role_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE agent_iam_permission (
    permission_key VARCHAR(96) NOT NULL,
    description VARCHAR(256) NOT NULL,
    category VARCHAR(32) NOT NULL,
    privileged TINYINT(1) NOT NULL DEFAULT 0,
    PRIMARY KEY (permission_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE agent_iam_role_permission (
    tenant_id VARCHAR(128) NOT NULL,
    role_id BIGINT NOT NULL,
    permission_key VARCHAR(96) NOT NULL,
    granted_by VARCHAR(128) NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (tenant_id,role_id,permission_key),
    CONSTRAINT fk_agent_iam_rp_role FOREIGN KEY (tenant_id,role_id)
        REFERENCES agent_iam_role(tenant_id,role_id),
    CONSTRAINT fk_agent_iam_rp_permission FOREIGN KEY (permission_key)
        REFERENCES agent_iam_permission(permission_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE agent_iam_user_role (
    tenant_id VARCHAR(128) NOT NULL,
    user_id VARCHAR(128) NOT NULL,
    role_id BIGINT NOT NULL,
    granted_by VARCHAR(128) NOT NULL,
    expires_at DATETIME(6) NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (tenant_id,user_id,role_id),
    KEY idx_agent_iam_user_role_expiry (tenant_id,user_id,expires_at),
    CONSTRAINT fk_agent_iam_ur_user FOREIGN KEY (tenant_id,user_id)
        REFERENCES agent_iam_user(tenant_id,user_id),
    CONSTRAINT fk_agent_iam_ur_role FOREIGN KEY (tenant_id,role_id)
        REFERENCES agent_iam_role(tenant_id,role_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE agent_iam_user_scope (
    tenant_id VARCHAR(128) NOT NULL,
    user_id VARCHAR(128) NOT NULL,
    scope_type VARCHAR(16) NOT NULL,
    scope_value VARCHAR(128) NOT NULL,
    granted_by VARCHAR(128) NOT NULL,
    expires_at DATETIME(6) NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (tenant_id,user_id,scope_type,scope_value),
    KEY idx_agent_iam_scope_expiry (tenant_id,user_id,expires_at),
    CONSTRAINT fk_agent_iam_scope_user FOREIGN KEY (tenant_id,user_id)
        REFERENCES agent_iam_user(tenant_id,user_id),
    CONSTRAINT chk_agent_iam_scope_type CHECK (scope_type IN ('SERVICE','NAMESPACE','ENVIRONMENT'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

INSERT INTO agent_iam_permission(permission_key,description,category,privileged) VALUES
('OPS_AGENT_EXECUTE','Submit Agent diagnosis runs','AGENT',0),
('OPS_RUN_READ','Read own Agent runs','AGENT',0),
('OPS_RUN_CANCEL','Cancel own Agent runs','AGENT',0),
('OPS_RUN_RETRY','Retry own failed Agent runs','AGENT',0),
('OPS_TOOL_CATALOG_READ','Read tool catalog','AGENT',0),
('OPS_APPROVAL_REVIEW','Review tenant approval requests','APPROVAL',0),
('OPS_APPROVAL_APPROVE','Approve WRITE operations','APPROVAL',0),
('OPS_APPROVAL_REJECT','Reject WRITE operations','APPROVAL',0),
('OPS_APPROVAL_PROD_APPROVE','Approve production operations','APPROVAL',1),
('OPS_APPROVAL_DESTRUCTIVE_APPROVE','Approve destructive operations','APPROVAL',1),
('OPS_AUDIT_READ','Read and verify tenant security audit','AUDIT',1),
('OPS_IAM_ADMIN','Manage tenant roles and assignments','IAM',1),
('OPS_IAM_SUPER_ADMIN','Grant privileged IAM permissions and roles','IAM',1),
('OPS_METRICS_READ','Read Prometheus metrics','TOOL',0),
('OPS_LOGS_READ','Read Elasticsearch logs','TOOL',0),
('OPS_K8S_READ','Read Kubernetes resources','TOOL',0),
('OPS_DEPLOY_WRITE','Deploy or scale services','TOOL',0),
('OPS_CLUSTER_DELETE','Delete cluster resources','TOOL',1)
ON DUPLICATE KEY UPDATE description=VALUES(description),category=VALUES(category),privileged=VALUES(privileged);
