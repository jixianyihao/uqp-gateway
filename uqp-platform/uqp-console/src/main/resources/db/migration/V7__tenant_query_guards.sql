-- Global + tenant-level query safety lines (direct-DB guard rules & per-query runtime ceilings).
ALTER TABLE uqp_guard_rule ADD COLUMN IF NOT EXISTS tenant VARCHAR(32) NOT NULL DEFAULT '*';
ALTER TABLE uqp_guard_rule DROP CONSTRAINT IF EXISTS uqp_guard_rule_pkey;
ALTER TABLE uqp_guard_rule ADD PRIMARY KEY (tenant, data_source, workload);

CREATE TABLE IF NOT EXISTS uqp_tenant_query_ceiling (
  tenant VARCHAR(32) PRIMARY KEY REFERENCES uqp_tenant(id) ON DELETE CASCADE,
  trino_max_run_time_sec INT NULL,
  spark_max_run_time_sec INT NULL,
  updated_by VARCHAR(128) NOT NULL DEFAULT 'uqp-console',
  updated_at TIMESTAMP(3) NOT NULL DEFAULT (CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC')
);
