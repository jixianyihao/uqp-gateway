-- Local demo records, only with UQP_SEED_DEMO=true; their test credentials are the "demo secrets" migration in
-- SchemaMigration. Flyway applies this once, and again only after the file changes: ON CONFLICT DO NOTHING leaves
-- records that already exist as they are.

INSERT INTO uqp_adapter_group (name, group_slug, kind, entry, spark_pool, stateful_set, headless_service, port, strategy) VALUES
('db-serving-g1',  'dbsg1', 'DB',    'serving',  NULL,     'uqp-db-adapter-serving',  'uqp-db-adapter-serving.uqp.svc.cluster.local',  8080, 'ROUND_ROBIN'),
('db-analytic-g1', 'dbag1', 'DB',    'analytic', NULL,     'uqp-db-adapter-analytic', 'uqp-db-adapter-analytic.uqp.svc.cluster.local', 8080, 'ROUND_ROBIN'),
('spark-pool-a',   'spka',  'SPARK', 'analytic', 'pool-a', 'uqp-spark-adapter',       'uqp-spark-adapter.uqp.svc.cluster.local',       8080, 'ROUND_ROBIN')
ON CONFLICT DO NOTHING;

-- cid 48 is the dedicated business MySQL uqp-biz-mysql.
INSERT INTO uqp_datasource (cid, name, engine, catalogs_json, adapter_group_analytic, adapter_group_serving, trino_cluster_serving, status) VALUES
('10', 'trino_lakehouse', 'TRINO', '[{"name":"tpch","permissionName":"tpch"},{"name":"memory","permissionName":"memory"}]', NULL, NULL, 'trino-local-1', 'ACTIVE'),
('48', 'mysql_biz_sales', 'MYSQL', '[]', 'db-analytic-g1', 'db-serving-g1', NULL, 'ACTIVE'),
('30', 'spark_analytics', 'SPARK', '[{"name":"spark_default","permissionName":"spark_default"}]', 'spark-pool-a', NULL, NULL, 'ACTIVE')
ON CONFLICT DO NOTHING;

INSERT INTO uqp_service_account (account, owner_type, owner_id, dept_id, dept_path, workload, status) VALUES
('svc_web_portal', 'APP',      'portal', 'D_WEB',  '["D0","D_WEB"]',  'SERVING', 'ACTIVE'),
('svc_etl_orders', 'PIPELINE', 'orders', 'D_DATA', '["D0","D_DATA"]', 'ETL',     'ACTIVE'),
('svc_agent_demo', 'AGENT',    'ai-bi',  'D_DATA', '["D0","D_DATA"]', 'AGENT',   'ACTIVE')
ON CONFLICT DO NOTHING;

-- Website serving grants.
INSERT INTO uqp_serving_grant (account, cid) VALUES
('svc_web_portal', '48'),
('svc_web_portal', '10')
ON CONFLICT DO NOTHING;

-- The public tenant's resource groups, and its allow-list covering the forwarding group and pool they use.
INSERT INTO uqp_resource_group
(name, is_default, max_concurrency, max_concurrency_per_account,
 cpu_1d_sec, cpu_7d_sec, account_cpu_1d_sec, account_cpu_7d_sec,
 spark_1d_sec, spark_7d_sec, account_spark_1d_sec, account_spark_7d_sec,
 trino_max_run_time_sec, trino_max_cpu_time_sec, trino_max_scan_bytes, trino_max_memory_bytes,
 spark_max_run_time_sec, trino_group, spark_pool) VALUES
('rg_default', 1, 10, 3, 3600, 14400, 1200, 4800, 3600, 14400, 1200, 4800, 120, 60, 1073741824, 536870912, 180, 'adhoc', 'pool-a'),
('rg_vip',     0, 20, 8, 14400, 72000, 7200, 28800, 14400, 72000, 7200, 28800, 300, 180, 5368709120, 1073741824, 300, 'adhoc', 'pool-a')
ON CONFLICT DO NOTHING;

INSERT INTO uqp_tenant_allow (tenant, kind, target) VALUES
('public', 'TRINO', 'adhoc'),
('public', 'SPARK', 'pool-a')
ON CONFLICT DO NOTHING;

-- Only while there is no rule at all.
INSERT INTO uqp_rg_rule (priority, resource_group, accounts)
SELECT 10, 'rg_vip', '["vip_admin"]' WHERE NOT EXISTS (SELECT 1 FROM uqp_rg_rule);

INSERT INTO uqp_spark_pool (name, max_concurrency) VALUES ('pool-a', 8)
ON CONFLICT DO NOTHING;

INSERT INTO uqp_guard_rule (data_source, workload, max_run_time_sec, max_rows, max_bytes, max_concurrency_per_instance) VALUES
('48', 'SERVING', 15, 10000, 20971520, 16),
('48', 'ADHOC',   60, 50000, 52428800, 8),
('48', 'AGENT',   30, 10000, 10485760, 8)
ON CONFLICT DO NOTHING;

INSERT INTO uqp_allowed_network (entry, cidr) VALUES
('analytic', '0.0.0.0/0'),
('serving',  '0.0.0.0/0')
ON CONFLICT DO NOTHING;
