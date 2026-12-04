#!/usr/bin/env bash
# Uses psql and a new schema in the caller's dedicated PostgreSQL test database.
set -euo pipefail
export PGDATABASE="${UQP_TEST_PG_DATABASE:?set UQP_TEST_PG_DATABASE to a dedicated test database}"
here=$(cd "$(dirname "$0")" && pwd)
schema="uqp_topology_test_${BASHPID}_${RANDOM}"
sql() { psql -X -qAtw -v ON_ERROR_STOP=1 "$@"; }
sql -c "CREATE SCHEMA $schema"
trap 'sql -c "DROP SCHEMA $schema CASCADE" >/dev/null' EXIT
export PGOPTIONS="-c search_path=$schema"
migrations="$here/../../uqp-console/src/main/resources/db/migration"
sql -f "$migrations/V1__console_tables.sql" -f "$migrations/V2__older_databases.sql" \
    -f "$migrations/V3__tenant_extra_concurrency.sql" -f "$migrations/V4__tenant_shared_extra_concurrency.sql"

bootstrap() {
    sql -v namespace=test-namespace -v cluster_domain=kube.test -v spark_pool=team_pool -v initial_pool_concurrency=9 \
        -v "db_analytic_name=Analyst's group" -v db_analytic_slug=da1 \
        -v db_serving_name=web -v db_serving_slug=ds1 -v spark_name=spark -v spark_slug=sp1 \
        "$@" -f "$here/bootstrap-topology.sql"
}
assert_result() {
    local actual
    actual=$(sql -c "$1")
    if [[ "$actual" != "$2" ]]; then
        echo "Expected [$2], got [$actual] for $1" >&2
        exit 1
    fi
}
must_fail() {
    if bootstrap "$@"; then
        echo 'Unexpected bootstrap success' >&2
        exit 1
    fi
}
snapshot() {
    sql -c "SELECT to_jsonb(g) FROM uqp_adapter_group g ORDER BY name;
            SELECT to_jsonb(p) FROM uqp_spark_pool p ORDER BY name"
}

# A site may enforce this relationship itself. The pool must exist before its group.
sql -c 'ALTER TABLE uqp_adapter_group ADD FOREIGN KEY (spark_pool) REFERENCES uqp_spark_pool(name)'
bootstrap & first=$!
bootstrap & second=$!
wait "$first"
wait "$second"
assert_result "SELECT string_agg(group_slug || ':' || kind || ':' || entry || ':' || coalesce(spark_pool, '-'),
                                ',' ORDER BY group_slug) FROM uqp_adapter_group" \
    'da1:DB:analytic:-,ds1:DB:serving:-,sp1:SPARK:analytic:team_pool'
assert_result "SELECT count(*) FROM uqp_adapter_group WHERE headless_service = stateful_set || '.test-namespace.svc.kube.test'
               AND port = 8080 AND strategy = 'ROUND_ROBIN'" 3
assert_result "SELECT string_agg(stateful_set, ',' ORDER BY group_slug) FROM uqp_adapter_group" \
    'uqp-db-adapter-analytic,uqp-db-adapter-serving,uqp-spark-adapter'
assert_result 'SELECT max_concurrency FROM uqp_spark_pool' 9
assert_result 'SELECT count(*) FROM uqp_datasource' 0

sql -c "UPDATE uqp_adapter_group SET strategy = 'RANDOM' WHERE group_slug = 'da1';
        UPDATE uqp_spark_pool SET max_concurrency = 0"
before=$(snapshot)
bootstrap -v initial_pool_concurrency=42
[[ $(snapshot) == "$before" ]]
sql -c "DELETE FROM uqp_adapter_group WHERE group_slug IN ('ds1', 'sp1')"
bootstrap
[[ $(snapshot) == "$before" ]]

# A name, slug, headless service or pool that already belongs to a different identity is a conflict.
must_fail -v db_analytic_slug=newslug
must_fail -v db_serving_slug=da1
must_fail -v cluster_domain=another.test
must_fail -v spark_name=renamed -v spark_slug=sp2
must_fail -v spark_pool="team_pool'; SELECT 1; --"
must_fail -v namespace='bad.namespace'
must_fail -v initial_pool_concurrency=-1
[[ $(snapshot) == "$before" ]]
sql -c "UPDATE uqp_adapter_group SET stateful_set='other', headless_service='other.test-namespace.svc.kube.test'
        WHERE group_slug='sp1'"
before=$(snapshot)
must_fail -v spark_name=other-spark -v spark_slug=sp2
[[ $(snapshot) == "$before" ]]

# Fail after the new pool is inserted, and check that PostgreSQL rolls the entire run back.
sql -c "DELETE FROM uqp_adapter_group; DELETE FROM uqp_spark_pool;
        ALTER TABLE uqp_adapter_group ADD CHECK (kind <> 'SPARK')"
must_fail
assert_result 'SELECT count(*) FROM uqp_adapter_group' 0
assert_result 'SELECT count(*) FROM uqp_spark_pool' 0
echo 'Production topology bootstrap checks passed'
