-- Flyway V10: Self-hosted Airflow 3.4.1 external DAG binding and native Backfills ledger.
-- Strictly tenant-isolated inside uqp_workspace; 100% additive and backward-compatible with V1-V9.

/* ==================== 1. External Airflow DAG Binding on ws_job ==================== */
ALTER TABLE ws_job ADD COLUMN IF NOT EXISTS job_source VARCHAR(32) NOT NULL DEFAULT 'WORKSPACE';
ALTER TABLE ws_job ADD COLUMN IF NOT EXISTS external_dag_id VARCHAR(255) NULL;
ALTER TABLE ws_job ADD COLUMN IF NOT EXISTS external_dag_meta_json TEXT NOT NULL DEFAULT '{}';

-- Enforce single-tenant ownership per external Airflow DAG to prevent cross-tenant log/run disclosure.
CREATE UNIQUE INDEX IF NOT EXISTS uq_ws_job_external_dag
    ON ws_job (external_dag_id) WHERE external_dag_id IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_ws_job_source
    ON ws_job (tenant, job_source);

/* ==================== 2. Airflow 3.4.1 Native Backfills Ledger ==================== */
CREATE TABLE IF NOT EXISTS ws_airflow_backfill (
    id                  VARCHAR(40)  PRIMARY KEY,
    tenant              VARCHAR(32)  NOT NULL,
    job_id              VARCHAR(40)  NOT NULL REFERENCES ws_job(id) ON DELETE CASCADE,
    airflow_dag_id      VARCHAR(255) NOT NULL,
    airflow_backfill_id BIGINT       NOT NULL,
    from_date           DATE         NOT NULL,
    to_date             DATE         NOT NULL,
    reprocess_behavior  VARCHAR(24)  NOT NULL DEFAULT 'none'
                        CHECK (reprocess_behavior IN ('none', 'failed', 'completed')),
    max_active_runs     INTEGER      NOT NULL DEFAULT 1 CHECK (max_active_runs BETWEEN 1 AND 5),
    run_backwards       BOOLEAN      NOT NULL DEFAULT FALSE,
    status              VARCHAR(32)  NOT NULL DEFAULT 'RUNNING',
    triggered_by        VARCHAR(128) NOT NULL,
    conf_json           TEXT         NOT NULL DEFAULT '{}',
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at          TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_ws_airflow_backfill_job
    ON ws_airflow_backfill (tenant, job_id, created_at DESC);
