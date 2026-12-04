-- A NULL account on a tenant grant adds to the tenant's shared concurrency for that engine.
ALTER TABLE uqp_quota_override
  DROP CONSTRAINT quota_override_scope,
  ADD CONSTRAINT quota_override_scope CHECK (
    (resource_group IS NOT NULL AND grant_tenant IS NULL AND engine IS NULL AND extra_concurrency IS NULL)
    OR (resource_group IS NULL AND grant_tenant IS NOT NULL AND engine IS NOT NULL
        AND (account IS NULL OR btrim(account) <> '')
        AND extra_concurrency IS NOT NULL AND extra_concurrency > 0
        AND num_nonnulls(max_concurrency, max_concurrency_per_account, cpu_1d_sec, cpu_7d_sec, spark_1d_sec, spark_7d_sec) = 0)
  );
