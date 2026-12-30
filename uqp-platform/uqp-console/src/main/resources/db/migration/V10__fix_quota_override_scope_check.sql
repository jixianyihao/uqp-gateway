-- Flyway V10: Keep quota_override_scope mutual-exclusion CHECK aligned with V8 per-engine concurrency columns,
-- and clamp zero-quota tenant sub-group per-engine caps left >0 by V8 backfill.
ALTER TABLE uqp_quota_override
  DROP CONSTRAINT quota_override_scope,
  ADD CONSTRAINT quota_override_scope CHECK (
    (resource_group IS NOT NULL AND grant_tenant IS NULL AND engine IS NULL AND extra_concurrency IS NULL)
    OR (resource_group IS NULL AND grant_tenant IS NOT NULL AND engine IS NOT NULL
        AND (account IS NULL OR btrim(account) <> '')
        AND extra_concurrency IS NOT NULL AND extra_concurrency > 0
        AND num_nonnulls(
            max_concurrency, max_concurrency_per_account,
            trino_max_concurrency, trino_max_concurrency_per_account,
            spark_max_concurrency, spark_max_concurrency_per_account,
            db_max_concurrency, db_max_concurrency_per_account,
            cpu_1d_sec, cpu_7d_sec, spark_1d_sec, spark_7d_sec) = 0)
  );

UPDATE uqp_resource_group
SET spark_max_concurrency = 0, spark_max_concurrency_per_account = 0
WHERE is_default = 0
  AND COALESCE(spark_max_concurrency, 0) > 0
  AND COALESCE((SELECT t.spark_quota FROM uqp_tenant t WHERE t.id = uqp_resource_group.tenant), 0) = 0;

UPDATE uqp_resource_group
SET trino_max_concurrency = 0, trino_max_concurrency_per_account = 0
WHERE is_default = 0
  AND COALESCE(trino_max_concurrency, 0) > 0
  AND COALESCE((SELECT t.trino_quota FROM uqp_tenant t WHERE t.id = uqp_resource_group.tenant), 0) = 0;
