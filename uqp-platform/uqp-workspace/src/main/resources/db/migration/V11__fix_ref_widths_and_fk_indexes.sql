-- Flyway V11: Widen VARCHAR(40) foreign ID columns to match VARCHAR(64) PKs, add missing FK indexes,
-- and enforce backfill date range ordering. Additive and backward-compatible with V1-V10.

/* ==================== 1. Align referencing ID column widths (40 -> 64) ==================== */
ALTER TABLE ws_notebook ALTER COLUMN folder_id TYPE VARCHAR(64);
ALTER TABLE ws_dashboard_widget ALTER COLUMN query_id TYPE VARCHAR(64);
ALTER TABLE ws_alert ALTER COLUMN query_id TYPE VARCHAR(64);

/* ==================== 2. Missing foreign-key indexes (prevent cascade/SET NULL full scans) ==================== */
CREATE INDEX IF NOT EXISTS idx_ws_query_comment_query_id
    ON ws_query_comment (query_id);

CREATE INDEX IF NOT EXISTS idx_ws_marketplace_install_listing
    ON ws_marketplace_install (listing_id);

CREATE INDEX IF NOT EXISTS idx_ws_principal_owner
    ON ws_principal (owner_principal_id) WHERE owner_principal_id IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_ws_approval_requester_principal
    ON ws_approval (requester_principal_id) WHERE requester_principal_id IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_ws_approval_approver_principal
    ON ws_approval (approver_principal_id) WHERE approver_principal_id IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_ws_job_service_principal
    ON ws_job (service_principal_id) WHERE service_principal_id IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_ws_ingestion_service_principal
    ON ws_ingestion_pipeline (service_principal_id) WHERE service_principal_id IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_ws_airflow_backfill_job_id
    ON ws_airflow_backfill (job_id);

/* ==================== 3. Backfill date range invariant (NOT VALID + VALIDATE) ==================== */
DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conname = 'chk_ws_airflow_backfill_date_range'
          AND conrelid = 'ws_airflow_backfill'::regclass
    ) THEN
        ALTER TABLE ws_airflow_backfill
            ADD CONSTRAINT chk_ws_airflow_backfill_date_range
            CHECK (to_date >= from_date) NOT VALID;
        ALTER TABLE ws_airflow_backfill
            VALIDATE CONSTRAINT chk_ws_airflow_backfill_date_range;
    END IF;
END $$;
