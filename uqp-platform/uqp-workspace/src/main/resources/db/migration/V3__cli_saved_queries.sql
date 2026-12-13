-- NULL for ordinary browser saves. The unique key covers retries across Workspace replicas.
ALTER TABLE ws_query ADD COLUMN cli_request_key VARCHAR(128);
ALTER TABLE ws_query ADD COLUMN cli_request_hash VARCHAR(64);
CREATE UNIQUE INDEX uk_ws_query_cli_request ON ws_query (tenant, owner, cli_request_key);
-- Listing starts with the caller's grants, not a permissions probe against every query in the tenant.
CREATE INDEX idx_ws_acl_grantee ON ws_acl (tenant, resource_kind, grantee_kind, grantee_id, resource_id);
