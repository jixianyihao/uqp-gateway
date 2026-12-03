-- Databases created by earlier console versions: the columns added since (each only where it is missing), and, for
-- databases from before tenants, the public tenant's allow-list covering what its resource groups already use.

ALTER TABLE uqp_usage_reset_log ADD COLUMN IF NOT EXISTS result_json TEXT NULL;
ALTER TABLE uqp_resource_group ADD COLUMN IF NOT EXISTS tenant VARCHAR(32) NOT NULL DEFAULT 'public';
ALTER TABLE uqp_service_account ADD COLUMN IF NOT EXISTS tenant VARCHAR(32) NOT NULL DEFAULT 'public';
ALTER TABLE uqp_console_audit ADD COLUMN IF NOT EXISTS tenant VARCHAR(32) NULL;
ALTER TABLE uqp_usage_reset_log ADD COLUMN IF NOT EXISTS tenant VARCHAR(32) NULL;

INSERT INTO uqp_tenant_allow (tenant, kind, target)
SELECT DISTINCT 'public', 'TRINO', trino_group FROM uqp_resource_group
WHERE tenant = 'public' AND trino_group IS NOT NULL AND trino_group <> ''
UNION
SELECT DISTINCT 'public', 'SPARK', spark_pool FROM uqp_resource_group
WHERE tenant = 'public' AND spark_pool IS NOT NULL AND spark_pool <> ''
ON CONFLICT (tenant, kind, target) DO NOTHING;
