-- Per-engine resource group concurrency limits (Trino, Spark, direct DB proxy) and matching per-engine quota override columns.
-- Uses standard SQL CASE expressions with scalar subqueries so the migration runs identically on PostgreSQL and H2.

ALTER TABLE uqp_resource_group ADD COLUMN IF NOT EXISTS trino_max_concurrency INT NULL;
ALTER TABLE uqp_resource_group ADD COLUMN IF NOT EXISTS trino_max_concurrency_per_account INT NULL;
ALTER TABLE uqp_resource_group ADD COLUMN IF NOT EXISTS spark_max_concurrency INT NULL;
ALTER TABLE uqp_resource_group ADD COLUMN IF NOT EXISTS spark_max_concurrency_per_account INT NULL;
ALTER TABLE uqp_resource_group ADD COLUMN IF NOT EXISTS db_max_concurrency INT NULL;
ALTER TABLE uqp_resource_group ADD COLUMN IF NOT EXISTS db_max_concurrency_per_account INT NULL;

UPDATE uqp_resource_group
SET trino_max_concurrency = CASE
    WHEN max_concurrency > 0
         AND COALESCE((SELECT t.trino_quota FROM uqp_tenant t WHERE t.id = uqp_resource_group.tenant), 0) > 0
         AND (SELECT t.trino_quota FROM uqp_tenant t WHERE t.id = uqp_resource_group.tenant) < max_concurrency
    THEN (SELECT t.trino_quota FROM uqp_tenant t WHERE t.id = uqp_resource_group.tenant)
    ELSE max_concurrency
END
WHERE trino_max_concurrency IS NULL;

UPDATE uqp_resource_group
SET trino_max_concurrency_per_account = CASE
    WHEN trino_max_concurrency > 0 AND max_concurrency_per_account > trino_max_concurrency
    THEN trino_max_concurrency
    ELSE max_concurrency_per_account
END
WHERE trino_max_concurrency_per_account IS NULL;

UPDATE uqp_resource_group
SET spark_max_concurrency = CASE
    WHEN max_concurrency > 0
         AND COALESCE((SELECT t.spark_quota FROM uqp_tenant t WHERE t.id = uqp_resource_group.tenant), 0) > 0
         AND (SELECT t.spark_quota FROM uqp_tenant t WHERE t.id = uqp_resource_group.tenant) < max_concurrency
    THEN (SELECT t.spark_quota FROM uqp_tenant t WHERE t.id = uqp_resource_group.tenant)
    ELSE max_concurrency
END
WHERE spark_max_concurrency IS NULL;

UPDATE uqp_resource_group
SET spark_max_concurrency_per_account = CASE
    WHEN spark_max_concurrency > 0 AND max_concurrency_per_account > spark_max_concurrency
    THEN spark_max_concurrency
    ELSE max_concurrency_per_account
END
WHERE spark_max_concurrency_per_account IS NULL;

UPDATE uqp_resource_group
SET db_max_concurrency = max_concurrency
WHERE db_max_concurrency IS NULL;

UPDATE uqp_resource_group
SET db_max_concurrency_per_account = max_concurrency_per_account
WHERE db_max_concurrency_per_account IS NULL;

ALTER TABLE uqp_quota_override ADD COLUMN IF NOT EXISTS trino_max_concurrency INT NULL;
ALTER TABLE uqp_quota_override ADD COLUMN IF NOT EXISTS trino_max_concurrency_per_account INT NULL;
ALTER TABLE uqp_quota_override ADD COLUMN IF NOT EXISTS spark_max_concurrency INT NULL;
ALTER TABLE uqp_quota_override ADD COLUMN IF NOT EXISTS spark_max_concurrency_per_account INT NULL;
ALTER TABLE uqp_quota_override ADD COLUMN IF NOT EXISTS db_max_concurrency INT NULL;
ALTER TABLE uqp_quota_override ADD COLUMN IF NOT EXISTS db_max_concurrency_per_account INT NULL;
