INSERT INTO agent_iam_permission(permission_key,description,category,privileged) VALUES
('OPS_KNOWLEDGE_READ','Search tenant-authorized operational knowledge','KNOWLEDGE',0),
('OPS_KNOWLEDGE_ADMIN','Ingest, version and delete tenant knowledge documents','KNOWLEDGE',0)
ON DUPLICATE KEY UPDATE description=VALUES(description),category=VALUES(category),privileged=VALUES(privileged);

CREATE TABLE agent_knowledge_source (
    tenant_id VARCHAR(128) NOT NULL,
    external_key VARCHAR(128) NOT NULL,
    document_id CHAR(36) NOT NULL,
    current_version INT NOT NULL DEFAULT 0,
    deleted_at DATETIME(6) NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (tenant_id,external_key),
    UNIQUE KEY uk_agent_knowledge_source_document (tenant_id,document_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE agent_knowledge_document_version (
    tenant_id VARCHAR(128) NOT NULL,
    document_id CHAR(36) NOT NULL,
    version INT NOT NULL,
    title VARCHAR(256) NOT NULL,
    source_uri VARCHAR(1024) NOT NULL,
    service_name VARCHAR(128) NULL,
    environment VARCHAR(128) NOT NULL,
    knowledge_type VARCHAR(64) NOT NULL,
    status VARCHAR(16) NOT NULL,
    content_hash CHAR(64) NOT NULL,
    required_permissions_json JSON NOT NULL,
    allowed_user_ids_json JSON NOT NULL,
    chunk_count INT NOT NULL DEFAULT 0,
    created_by VARCHAR(128) NOT NULL,
    updated_by VARCHAR(128) NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (tenant_id,document_id,version),
    KEY idx_agent_knowledge_active (tenant_id,environment,status,updated_at),
    KEY idx_agent_knowledge_service (tenant_id,service_name,status),
    CONSTRAINT chk_agent_knowledge_version CHECK (version > 0),
    CONSTRAINT chk_agent_knowledge_status CHECK (status IN ('PROCESSING','ACTIVE','SUPERSEDED','FAILED','DELETED')),
    CONSTRAINT fk_agent_knowledge_version_source
        FOREIGN KEY (tenant_id,document_id)
        REFERENCES agent_knowledge_source(tenant_id,document_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
