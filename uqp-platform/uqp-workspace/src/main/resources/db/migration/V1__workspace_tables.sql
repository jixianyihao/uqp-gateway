-- UQP Workspace persistent tables (isolated database uqp_workspace, restricted role uqp_workspace_app).
-- Every single business table carries tenant VARCHAR(32) NOT NULL to enforce strict multi-tenant isolation.

CREATE TABLE IF NOT EXISTS ws_folder (
  id VARCHAR(64) PRIMARY KEY,
  tenant VARCHAR(32) NOT NULL,
  parent_id VARCHAR(64) NULL,
  name VARCHAR(200) NOT NULL,
  owner VARCHAR(128) NOT NULL,
  created_at TIMESTAMP(3) NOT NULL DEFAULT (CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC'),
  updated_at TIMESTAMP(3) NOT NULL DEFAULT (CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC')
);
CREATE INDEX IF NOT EXISTS idx_ws_folder_tenant_parent ON ws_folder (tenant, parent_id);

CREATE TABLE IF NOT EXISTS ws_query (
  id VARCHAR(64) PRIMARY KEY,
  tenant VARCHAR(32) NOT NULL,
  folder_id VARCHAR(64) NULL,
  name VARCHAR(200) NOT NULL,
  description TEXT NOT NULL DEFAULT '',
  sql_text TEXT NOT NULL,
  cid VARCHAR(64) NULL,
  catalog_name VARCHAR(128) NOT NULL DEFAULT '',
  schema_name VARCHAR(128) NOT NULL DEFAULT '',
  engine VARCHAR(32) NOT NULL DEFAULT 'TRINO',
  owner VARCHAR(128) NOT NULL,
  tags_json TEXT NOT NULL DEFAULT '[]',
  run_count INT NOT NULL DEFAULT 0,
  last_run_at TIMESTAMP(3) NULL,
  created_at TIMESTAMP(3) NOT NULL DEFAULT (CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC'),
  updated_at TIMESTAMP(3) NOT NULL DEFAULT (CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC')
);
CREATE INDEX IF NOT EXISTS idx_ws_query_tenant_updated ON ws_query (tenant, updated_at DESC);
CREATE INDEX IF NOT EXISTS idx_ws_query_tenant_owner ON ws_query (tenant, owner);

CREATE TABLE IF NOT EXISTS ws_query_version (
  id VARCHAR(64) PRIMARY KEY,
  tenant VARCHAR(32) NOT NULL,
  query_id VARCHAR(64) NOT NULL REFERENCES ws_query(id) ON DELETE CASCADE,
  version_num INT NOT NULL,
  sql_text TEXT NOT NULL,
  author VARCHAR(128) NOT NULL,
  comment VARCHAR(500) NOT NULL DEFAULT '',
  created_at TIMESTAMP(3) NOT NULL DEFAULT (CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC'),
  CONSTRAINT uk_ws_query_version UNIQUE (query_id, version_num)
);
CREATE INDEX IF NOT EXISTS idx_ws_query_version_tenant ON ws_query_version (tenant, query_id);

CREATE TABLE IF NOT EXISTS ws_query_comment (
  id VARCHAR(64) PRIMARY KEY,
  tenant VARCHAR(32) NOT NULL,
  query_id VARCHAR(64) NOT NULL REFERENCES ws_query(id) ON DELETE CASCADE,
  author VARCHAR(128) NOT NULL,
  body TEXT NOT NULL,
  resolved BOOLEAN NOT NULL DEFAULT FALSE,
  created_at TIMESTAMP(3) NOT NULL DEFAULT (CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC')
);
CREATE INDEX IF NOT EXISTS idx_ws_query_comment_query ON ws_query_comment (tenant, query_id);

CREATE TABLE IF NOT EXISTS ws_favorite (
  tenant VARCHAR(32) NOT NULL,
  account VARCHAR(128) NOT NULL,
  target_kind VARCHAR(32) NOT NULL,
  target_id VARCHAR(255) NOT NULL,
  created_at TIMESTAMP(3) NOT NULL DEFAULT (CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC'),
  PRIMARY KEY (tenant, account, target_kind, target_id)
);

CREATE TABLE IF NOT EXISTS ws_recent (
  id VARCHAR(64) PRIMARY KEY,
  tenant VARCHAR(32) NOT NULL,
  account VARCHAR(128) NOT NULL,
  target_kind VARCHAR(32) NOT NULL,
  ref_id VARCHAR(255) NOT NULL,
  name VARCHAR(255) NOT NULL,
  path VARCHAR(512) NOT NULL DEFAULT '',
  opened_at TIMESTAMP(3) NOT NULL DEFAULT (CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC')
);
CREATE INDEX IF NOT EXISTS idx_ws_recent_user ON ws_recent (tenant, account, opened_at DESC);

CREATE TABLE IF NOT EXISTS ws_query_execution (
  id VARCHAR(64) PRIMARY KEY,
  tenant VARCHAR(32) NOT NULL,
  account VARCHAR(128) NOT NULL,
  query_id VARCHAR(64) NULL,
  query_name VARCHAR(255) NOT NULL DEFAULT '',
  cid VARCHAR(64) NULL,
  engine VARCHAR(32) NOT NULL DEFAULT 'TRINO',
  catalog_name VARCHAR(128) NOT NULL DEFAULT '',
  schema_name VARCHAR(128) NOT NULL DEFAULT '',
  sql_text TEXT NOT NULL,
  read_only BOOLEAN NOT NULL DEFAULT FALSE,
  gateway_query_id VARCHAR(128) NULL,
  status VARCHAR(32) NOT NULL,
  row_count BIGINT NOT NULL DEFAULT 0,
  truncated BOOLEAN NOT NULL DEFAULT FALSE,
  duration_ms BIGINT NOT NULL DEFAULT 0,
  error_code VARCHAR(64) NULL,
  error_message TEXT NULL,
  started_at TIMESTAMP(3) NOT NULL,
  finished_at TIMESTAMP(3) NULL
);
CREATE INDEX IF NOT EXISTS idx_ws_exec_tenant_account ON ws_query_execution (tenant, account, started_at DESC);
CREATE INDEX IF NOT EXISTS idx_ws_exec_tenant_started ON ws_query_execution (tenant, started_at DESC);

CREATE TABLE IF NOT EXISTS ws_acl (
  id VARCHAR(64) PRIMARY KEY,
  tenant VARCHAR(32) NOT NULL,
  resource_kind VARCHAR(32) NOT NULL,
  resource_id VARCHAR(64) NOT NULL,
  grantee_kind VARCHAR(16) NOT NULL,
  grantee_id VARCHAR(128) NOT NULL,
  permission VARCHAR(16) NOT NULL,
  granted_by VARCHAR(128) NOT NULL,
  created_at TIMESTAMP(3) NOT NULL DEFAULT (CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC'),
  CONSTRAINT uk_ws_acl UNIQUE (tenant, resource_kind, resource_id, grantee_kind, grantee_id)
);
CREATE INDEX IF NOT EXISTS idx_ws_acl_lookup ON ws_acl (tenant, resource_kind, resource_id);

CREATE TABLE IF NOT EXISTS ws_audit_log (
  id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
  tenant VARCHAR(32) NOT NULL,
  account VARCHAR(128) NOT NULL,
  action VARCHAR(64) NOT NULL,
  resource_kind VARCHAR(32) NOT NULL DEFAULT '',
  resource_id VARCHAR(128) NOT NULL DEFAULT '',
  client_ip VARCHAR(64) NOT NULL DEFAULT '',
  detail_json TEXT NULL,
  created_at TIMESTAMP(3) NOT NULL DEFAULT (CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC')
);
CREATE INDEX IF NOT EXISTS idx_ws_audit_tenant ON ws_audit_log (tenant, created_at DESC);
