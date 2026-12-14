-- Git notifications and Airflow visibility are independent of a local approval decision.
ALTER TABLE ws_approval ADD COLUMN git_job_id VARCHAR(64);
ALTER TABLE ws_approval ADD COLUMN sync_lease VARCHAR(64);
ALTER TABLE ws_approval ADD COLUMN sync_until TIMESTAMPTZ;
CREATE UNIQUE INDEX uk_ws_pending_git_job ON ws_approval (tenant, git_job_id)
    WHERE git_job_id IS NOT NULL AND status = 'GIT_PENDING';
CREATE INDEX idx_ws_git_pending ON ws_approval (updated_at)
    WHERE git_job_id IS NOT NULL AND status = 'GIT_PENDING';
CREATE INDEX idx_ws_git_releases ON ws_approval (tenant, git_job_id, created_at DESC)
    WHERE git_job_id IS NOT NULL;

ALTER TABLE ws_job_run ADD COLUMN git_release_id VARCHAR(64);
CREATE INDEX idx_ws_git_active_runs ON ws_job_run (started_at)
    WHERE git_release_id IS NOT NULL AND status = 'RUNNING';
