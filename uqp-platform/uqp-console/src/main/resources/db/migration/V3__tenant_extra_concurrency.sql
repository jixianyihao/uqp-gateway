CREATE TABLE uqp_tenant_quota_protection (
  tenant VARCHAR(32) NOT NULL REFERENCES uqp_tenant(id) ON DELETE CASCADE,
  engine VARCHAR(5) NOT NULL CHECK (engine IN ('trino', 'spark')),
  PRIMARY KEY (tenant, engine)
);

ALTER TABLE uqp_quota_override
  ALTER COLUMN resource_group DROP NOT NULL,
  ADD COLUMN grant_tenant VARCHAR(32),
  ADD COLUMN engine VARCHAR(5),
  ADD COLUMN extra_concurrency INTEGER,
  ADD CONSTRAINT tenant_extra_protection_fk FOREIGN KEY (grant_tenant, engine)
    REFERENCES uqp_tenant_quota_protection(tenant, engine) ON DELETE CASCADE,
  ADD CONSTRAINT quota_override_scope CHECK (
    (resource_group IS NOT NULL AND grant_tenant IS NULL AND engine IS NULL AND extra_concurrency IS NULL)
    OR (resource_group IS NULL AND grant_tenant IS NOT NULL AND engine IS NOT NULL
        AND account IS NOT NULL AND btrim(account) <> ''
        AND extra_concurrency IS NOT NULL AND extra_concurrency > 0
        AND num_nonnulls(max_concurrency, max_concurrency_per_account, cpu_1d_sec, cpu_7d_sec, spark_1d_sec, spark_7d_sec) = 0)
  );

CREATE INDEX ix_quota_override_tenant_extra ON uqp_quota_override (grant_tenant, engine, account, expires_at)
  WHERE extra_concurrency IS NOT NULL;
