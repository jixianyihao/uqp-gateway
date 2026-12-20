-- Flyway V9: Catalog Explorer governance metadata (annotations, tags, certification, external lineage)
-- and Jobs & Pipelines orchestration enhancements (parameters, notifications, trigger config, concurrency).
-- Strictly tenant-isolated inside uqp_workspace; 100% additive and backward-compatible with V1-V8.

/* ==================== 1. Catalog Governance Annotations (Catalog / Schema / Table / Column) ==================== */
CREATE TABLE IF NOT EXISTS ws_catalog_annotation (
    tenant          VARCHAR(32)  NOT NULL,
    cid             VARCHAR(64)  NOT NULL DEFAULT '',
    object_kind     VARCHAR(16)  NOT NULL CHECK (object_kind IN ('CATALOG', 'SCHEMA', 'TABLE', 'COLUMN')),
    object_fqn      VARCHAR(512) NOT NULL,
    comment         TEXT         NOT NULL DEFAULT '',
    tags_json       TEXT         NOT NULL DEFAULT '{}',
    certification   VARCHAR(24)  NOT NULL DEFAULT 'NONE' CHECK (certification IN ('NONE', 'CERTIFIED', 'DEPRECATED')),
    updated_by      VARCHAR(128) NOT NULL DEFAULT '',
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant, cid, object_kind, object_fqn)
);
CREATE INDEX IF NOT EXISTS idx_ws_catalog_annotation_lookup
    ON ws_catalog_annotation (tenant, cid, object_kind);

/* ==================== 2. External Lineage (Upstream / Downstream Non-SQL Systems) ==================== */
CREATE TABLE IF NOT EXISTS ws_catalog_external_lineage (
    id              VARCHAR(40)  PRIMARY KEY,
    tenant          VARCHAR(32)  NOT NULL,
    cid             VARCHAR(64)  NOT NULL DEFAULT '',
    table_fqn       VARCHAR(512) NOT NULL,
    direction       VARCHAR(16)  NOT NULL CHECK (direction IN ('UPSTREAM', 'DOWNSTREAM')),
    name            VARCHAR(200) NOT NULL,
    system_type     VARCHAR(64)  NOT NULL DEFAULT 'EXTERNAL',
    entity_type     VARCHAR(64)  NOT NULL DEFAULT 'DATASET',
    url             TEXT         NOT NULL DEFAULT '',
    description     TEXT         NOT NULL DEFAULT '',
    created_by      VARCHAR(128) NOT NULL,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);
CREATE INDEX IF NOT EXISTS idx_ws_catalog_ext_lineage_table
    ON ws_catalog_external_lineage (tenant, cid, table_fqn);

/* ==================== 3. Jobs & Pipelines Orchestration Extensions ==================== */
ALTER TABLE ws_job ADD COLUMN IF NOT EXISTS parameters_json TEXT NOT NULL DEFAULT '{}';
ALTER TABLE ws_job ADD COLUMN IF NOT EXISTS notifications_json TEXT NOT NULL DEFAULT '{}';
ALTER TABLE ws_job ADD COLUMN IF NOT EXISTS trigger_config_json TEXT NOT NULL DEFAULT '{}';
ALTER TABLE ws_job ADD COLUMN IF NOT EXISTS max_concurrent_runs INTEGER NOT NULL DEFAULT 1;
ALTER TABLE ws_job ADD COLUMN IF NOT EXISTS queue_enabled BOOLEAN NOT NULL DEFAULT TRUE;
ALTER TABLE ws_job ADD COLUMN IF NOT EXISTS duration_threshold_sec INTEGER NULL;
ALTER TABLE ws_job_run ADD COLUMN IF NOT EXISTS duration_warning_sent BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE ws_ingestion_pipeline ADD COLUMN IF NOT EXISTS last_airflow_dag_id VARCHAR(128) NOT NULL DEFAULT '';
ALTER TABLE ws_ingestion_pipeline ADD COLUMN IF NOT EXISTS last_airflow_run_id VARCHAR(256) NOT NULL DEFAULT '';
