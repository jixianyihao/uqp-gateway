-- Run with psql -X after Console Flyway. See README.md for all required -v inputs.
\set ON_ERROR_STOP on
BEGIN ISOLATION LEVEL READ COMMITTED;
SET LOCAL lock_timeout = '15s';

CREATE TEMP TABLE bootstrap_settings (
    namespace text NOT NULL CHECK (namespace COLLATE "C" ~ '^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$'),
    cluster_domain text NOT NULL CHECK (cluster_domain COLLATE "C" ~
        '^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)*$'),
    pool text NOT NULL CHECK (pool COLLATE "C" ~ '^[a-z0-9][a-z0-9_-]{1,63}$'),
    initial_pool_concurrency integer NOT NULL CHECK (initial_pool_concurrency >= 0)
) ON COMMIT DROP;
INSERT INTO pg_temp.bootstrap_settings VALUES
    (:'namespace', :'cluster_domain', :'spark_pool', :'initial_pool_concurrency');

CREATE TEMP TABLE bootstrap_groups (
    name varchar(64) PRIMARY KEY CHECK (name <> '' AND name = btrim(name) AND name !~ '[[:cntrl:]]'),
    group_slug varchar(32) NOT NULL UNIQUE CHECK (group_slug COLLATE "C" ~ '^[a-z0-9]+$'),
    kind text NOT NULL,
    entry text NOT NULL,
    spark_pool text,
    stateful_set text NOT NULL,
    headless_service text NOT NULL CHECK (length(headless_service) <= 253),
    port integer NOT NULL
) ON COMMIT DROP;
INSERT INTO pg_temp.bootstrap_groups
SELECT g.name, g.slug, g.kind, g.entry, CASE WHEN g.kind = 'SPARK' THEN s.pool END, g.workload,
       g.workload || '.' || s.namespace || '.svc.' || s.cluster_domain, 8080
FROM pg_temp.bootstrap_settings s CROSS JOIN (VALUES
    (:'db_analytic_name', :'db_analytic_slug', 'DB',    'analytic', 'uqp-db-adapter-analytic'),
    (:'db_serving_name',  :'db_serving_slug',  'DB',    'serving',  'uqp-db-adapter-serving'),
    (:'spark_name',       :'spark_slug',       'SPARK', 'analytic', 'uqp-spark-adapter')
) AS g(name, slug, kind, entry, workload);

-- These small metadata tables have no foreign key between them. Serialize the check and
-- insert with ordinary writers as well as other deployments, while allowing gateway reads.
LOCK TABLE uqp_spark_pool, uqp_adapter_group IN SHARE ROW EXCLUSIVE MODE;
DO $check$
DECLARE
    conflict record;
BEGIN
    SELECT e.name AS existing, d.name AS requested INTO conflict
    FROM uqp_adapter_group e JOIN pg_temp.bootstrap_groups d
      ON e.name = d.name OR e.group_slug = d.group_slug OR e.headless_service = d.headless_service
         OR (e.spark_pool = d.spark_pool AND upper(e.kind) = 'SPARK' AND lower(e.entry) = 'analytic')
    WHERE (e.name, e.group_slug, e.kind, e.entry, e.spark_pool, e.stateful_set, e.headless_service, e.port)
          IS DISTINCT FROM
          (d.name, d.group_slug, d.kind, d.entry, d.spark_pool, d.stateful_set, d.headless_service, d.port)
       OR e.strategy NOT IN ('ROUND_ROBIN', 'RANDOM')
    LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'Conflicting Adapter group: existing %, requested %', conflict.existing, conflict.requested;
    END IF;
    IF EXISTS (SELECT FROM uqp_spark_pool e JOIN pg_temp.bootstrap_settings s ON e.name = s.pool
               WHERE e.max_concurrency < 0) THEN
        RAISE EXCEPTION 'Existing Spark pool has a negative concurrency limit';
    END IF;
END
$check$;

INSERT INTO uqp_spark_pool (name, max_concurrency)
SELECT pool, initial_pool_concurrency FROM pg_temp.bootstrap_settings
ON CONFLICT (name) DO NOTHING;
INSERT INTO uqp_adapter_group (name, group_slug, kind, entry, spark_pool, stateful_set, headless_service, port, strategy)
SELECT name, group_slug, kind, entry, spark_pool, stateful_set, headless_service, port, 'ROUND_ROBIN'
FROM pg_temp.bootstrap_groups
ON CONFLICT (name) DO NOTHING;
COMMIT;
