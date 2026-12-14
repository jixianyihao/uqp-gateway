-- Flyway V5: OAuth2.0 Principal Registry (Users + Service Principals) & Unified Data Approval Gate.
-- Strictly tenant-isolated inside uqp_workspace.

CREATE TABLE ws_principal (
    id                  VARCHAR(64)  PRIMARY KEY,
    tenant              VARCHAR(32)  NOT NULL,
    kind                VARCHAR(24)  NOT NULL, -- USER | SERVICE_PRINCIPAL
    oauth_issuer        VARCHAR(255) NOT NULL DEFAULT 'corp-oidc',
    oauth_sub           VARCHAR(128) NOT NULL,
    oauth_client_id     VARCHAR(128) NOT NULL DEFAULT '',
    account             VARCHAR(128) NOT NULL,
    display_name        VARCHAR(200) NOT NULL DEFAULT '',
    email               VARCHAR(255) NOT NULL DEFAULT '',
    dept_path_json      TEXT         NOT NULL DEFAULT '[]',
    owner_principal_id  VARCHAR(64)  NULL REFERENCES ws_principal (id) ON DELETE SET NULL,
    status              VARCHAR(24)  NOT NULL DEFAULT 'ACTIVE', -- ACTIVE | SUSPENDED | OFFBOARDED
    last_login_at       TIMESTAMPTZ  NULL,
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at          TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT uk_ws_principal_oauth UNIQUE (tenant, oauth_issuer, oauth_sub)
);
CREATE INDEX idx_ws_principal_tenant_kind ON ws_principal (tenant, kind, updated_at DESC);
CREATE INDEX idx_ws_principal_tenant_account ON ws_principal (tenant, account);

CREATE TABLE ws_approval (
    id                      VARCHAR(64)  PRIMARY KEY,
    tenant                  VARCHAR(32)  NOT NULL,
    kind                    VARCHAR(32)  NOT NULL, -- TABLE_DDL | DATA_INGESTION | DATA_EXPORT | ETL_RELEASE
    title                   VARCHAR(200) NOT NULL,
    reason                  TEXT         NOT NULL DEFAULT '',
    risk_level              VARCHAR(16)  NOT NULL DEFAULT 'MEDIUM', -- LOW | MEDIUM | HIGH | CRITICAL
    status                  VARCHAR(24)  NOT NULL DEFAULT 'PENDING', -- PENDING | APPROVED | REJECTED | WITHDRAWN | EXECUTING | EXECUTED | FAILED | EXPIRED
    requester_principal_id  VARCHAR(64)  NULL REFERENCES ws_principal (id) ON DELETE SET NULL,
    requester_account       VARCHAR(128) NOT NULL,
    approver_principal_id   VARCHAR(64)  NULL REFERENCES ws_principal (id) ON DELETE SET NULL,
    approver_account        VARCHAR(128) NULL,
    decision_comment        TEXT         NOT NULL DEFAULT '',
    target_summary          VARCHAR(512) NOT NULL DEFAULT '',
    payload_json            TEXT         NOT NULL DEFAULT '{}',
    payload_sha256          VARCHAR(64)  NOT NULL,
    result_json             TEXT         NULL,
    external_oa_id          VARCHAR(128) NULL,
    expires_at              TIMESTAMPTZ  NULL,
    decided_at              TIMESTAMPTZ  NULL,
    executed_at             TIMESTAMPTZ  NULL,
    created_at              TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at              TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_ws_approval_tenant_status ON ws_approval (tenant, status, created_at DESC);
CREATE INDEX idx_ws_approval_tenant_requester ON ws_approval (tenant, requester_account, created_at DESC);
CREATE INDEX idx_ws_approval_tenant_kind ON ws_approval (tenant, kind, created_at DESC);

ALTER TABLE ws_audit_log ADD COLUMN principal_id VARCHAR(64);
ALTER TABLE ws_audit_log ADD COLUMN oauth_sub VARCHAR(128);
ALTER TABLE ws_audit_log ADD COLUMN approval_id VARCHAR(64);

ALTER TABLE ws_job ADD COLUMN service_principal_id VARCHAR(64) REFERENCES ws_principal (id) ON DELETE SET NULL;
ALTER TABLE ws_job ADD COLUMN approved_approval_id VARCHAR(64);
ALTER TABLE ws_job ADD COLUMN approved_payload_sha256 VARCHAR(64);

ALTER TABLE ws_ingestion_pipeline ADD COLUMN service_principal_id VARCHAR(64) REFERENCES ws_principal (id) ON DELETE SET NULL;
ALTER TABLE ws_ingestion_pipeline ADD COLUMN approved_approval_id VARCHAR(64);
ALTER TABLE ws_ingestion_pipeline ADD COLUMN approved_payload_sha256 VARCHAR(64);
