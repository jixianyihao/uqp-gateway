-- Job projects are tenant-local collaboration scopes. Never infer membership from department.
CREATE TABLE ws_job_project (
    tenant VARCHAR(32) NOT NULL,
    project_id VARCHAR(64) NOT NULL,
    revision BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (tenant, project_id)
);

CREATE TABLE ws_job_project_member (
    tenant VARCHAR(32) NOT NULL,
    project_id VARCHAR(64) NOT NULL,
    account VARCHAR(128) NOT NULL,
    PRIMARY KEY (tenant, project_id, account),
    FOREIGN KEY (tenant, project_id) REFERENCES ws_job_project (tenant, project_id)
);

ALTER TABLE ws_job ADD COLUMN project_id VARCHAR(64);
ALTER TABLE ws_job ADD COLUMN acl_revision BIGINT NOT NULL DEFAULT 0;
ALTER TABLE ws_job ADD CONSTRAINT fk_job_project
    FOREIGN KEY (tenant, project_id) REFERENCES ws_job_project (tenant, project_id);
CREATE INDEX idx_ws_job_project ON ws_job (tenant, project_id);
CREATE INDEX idx_ws_run_visible_recent ON ws_job_run (tenant, started_at DESC, id DESC);

-- Preserve explicit legacy editors' ability to start jobs. New grants opt in per action.
-- Existing VIEWERs and editors receive no implicit access to raw logs.
ALTER TABLE ws_acl ADD COLUMN job_run BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE ws_acl ADD COLUMN job_log BOOLEAN NOT NULL DEFAULT FALSE;
UPDATE ws_acl SET job_run = TRUE
WHERE resource_kind = 'job' AND UPPER(TRIM(permission)) IN ('EDIT', 'EDITOR', 'WRITE');
