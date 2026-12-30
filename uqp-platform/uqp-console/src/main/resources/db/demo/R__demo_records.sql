-- Local demo records, only with UQP_SEED_DEMO=true.
-- Pure Trino Analytic Gateway: external MySQL (uqp-biz-mysql) is mounted as a native Trino Catalog ("mysql").

INSERT INTO uqp_datasource (cid, name, engine, catalogs_json, adapter_group_analytic, adapter_group_serving, trino_cluster_serving, status) VALUES
('10', 'trino_lakehouse', 'TRINO', '[{"name":"tpch","permissionName":"tpch"},{"name":"memory","permissionName":"memory"},{"name":"mysql","permissionName":"mysql"}]', NULL, NULL, 'trino-local-1', 'ACTIVE')
ON CONFLICT (cid) DO UPDATE
SET catalogs_json = EXCLUDED.catalogs_json,
    status = 'ACTIVE'
WHERE uqp_datasource.cid = '10' AND uqp_datasource.catalogs_json NOT LIKE '%"mysql"%';

-- Disable retired legacy DB/Spark proxy datasources if upgraded from an older demo database.
UPDATE uqp_datasource SET status = 'INACTIVE' WHERE cid IN ('48', '30') AND engine <> 'TRINO';

INSERT INTO uqp_service_account (account, owner_type, owner_id, dept_id, dept_path, workload, status) VALUES
('svc_etl_orders', 'PIPELINE', 'orders', 'D_DATA', '["D0","D_DATA"]', 'ETL',   'ACTIVE'),
('svc_agent_demo', 'AGENT',    'ai-bi',  'D_DATA', '["D0","D_DATA"]', 'AGENT', 'ACTIVE')
ON CONFLICT DO NOTHING;

INSERT INTO uqp_resource_group
(name, is_default, max_concurrency, max_concurrency_per_account,
 trino_max_concurrency, trino_max_concurrency_per_account,
 spark_max_concurrency, spark_max_concurrency_per_account,
 db_max_concurrency, db_max_concurrency_per_account,
 cpu_1d_sec, cpu_7d_sec, account_cpu_1d_sec, account_cpu_7d_sec,
 spark_1d_sec, spark_7d_sec, account_spark_1d_sec, account_spark_7d_sec,
 trino_max_run_time_sec, trino_max_cpu_time_sec, trino_max_scan_bytes, trino_max_memory_bytes,
 spark_max_run_time_sec, trino_group, spark_pool) VALUES
('rg_default', 1, 10, 3, 10, 3, 8, 3, 10, 3, 3600, 14400, 1200, 4800, 3600, 14400, 1200, 4800, 120, 60, 1073741824, 536870912, 180, 'adhoc', 'pool-a'),
('rg_vip',     0, 20, 8, 20, 8, 8, 4, 20, 8, 14400, 72000, 7200, 28800, 14400, 72000, 7200, 28800, 300, 180, 5368709120, 1073741824, 300, 'adhoc', 'pool-a')
ON CONFLICT DO NOTHING;

INSERT INTO uqp_tenant_allow (tenant, kind, target) VALUES
('public', 'TRINO', 'adhoc'),
('public', 'SPARK', 'pool-a')
ON CONFLICT DO NOTHING;

INSERT INTO uqp_rg_rule (priority, resource_group, accounts)
SELECT 10, 'rg_vip', '["vip_admin"]' WHERE NOT EXISTS (SELECT 1 FROM uqp_rg_rule);

INSERT INTO uqp_spark_pool (name, max_concurrency) VALUES ('pool-a', 8)
ON CONFLICT DO NOTHING;

INSERT INTO uqp_allowed_network (entry, cidr) VALUES
('analytic', '0.0.0.0/0')
ON CONFLICT DO NOTHING;
