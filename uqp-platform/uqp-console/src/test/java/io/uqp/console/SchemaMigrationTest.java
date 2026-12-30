package io.uqp.console;

import io.uqp.console.tenant.QueryCeiling;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.postgresql.ds.PGSimpleDataSource;

import javax.sql.DataSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The console's Flyway migrations against a real PostgreSQL 15 (only with UQP_TEST_PG_URL, see {@link TestPostgres}):
 * an empty database from zero, a database an earlier console created (taken over unchanged), an older one (the columns
 * and the public allow-list added since), replicas starting together, and the demo records.
 */
@EnabledIfEnvironmentVariable(named = "UQP_TEST_PG_URL", matches = ".+")
class SchemaMigrationTest
{
    private static final Set<String> CONSOLE_TABLES = Set.of(
            "uqp_datasource", "uqp_datasource_secret", "uqp_datasource_tenant_grant", "uqp_serving_grant", "uqp_adapter_group", "uqp_token_map", "uqp_service_account",
            "uqp_sa_token", "uqp_person_revocation", "uqp_resource_group", "uqp_rg_rule", "uqp_quota_override", "uqp_tenant_quota_protection", "uqp_spark_pool",
            "uqp_adapter_cap", "uqp_guard_rule", "uqp_allowed_network", "uqp_usage_reset_log", "uqp_console_audit",
            "uqp_tenant", "uqp_tenant_admin", "uqp_tenant_member", "uqp_tenant_allow", "uqp_tenant_gateway", "uqp_query_ceiling", "uqp_tenant_query_ceiling", "uqp_trino_backstop",
            "uqp_trino_routing_policy", "uqp_approval_request");

    private static TestPostgres pg;
    private static SecretCrypto crypto;

    @BeforeAll
    static void setUp()
            throws Exception
    {
        pg = new TestPostgres();
        crypto = TestPostgres.newCrypto();
    }

    @AfterAll
    static void tearDown()
    {
        if (pg != null) {
            pg.close();
        }
    }

    @Test
    void anEmptyDatabaseIsMigratedFromZero()
    {
        PGSimpleDataSource db = pg.newDatabase();
        assertEquals(10, SchemaMigration.migrate(db, crypto, false).migrationsExecuted);
        Jdbi jdbi = Jdbi.create(db);

        Set<String> tables = new TreeSet<>(CONSOLE_TABLES);
        tables.add("uqp_schema_history");
        assertEquals(tables, tables(jdbi), "the console's tables and its own history, nothing of trino-gateway's");
        assertEquals(List.of("1 console tables", "2 older databases", "3 tenant extra concurrency", "4 tenant shared extra concurrency", "5 governance routing and approvals", "6 approval delivery tracking", "7 tenant query guards", "8 per engine rg concurrency", "9 tenant dedicated gateways", "10 fix quota override scope check"), history(jdbi));

        assertEquals(1, count(jdbi, "SELECT COUNT(*) FROM uqp_service_account WHERE account = 'svc_uqp_console' AND tenant = 'public' AND workload = 'CONSOLE'"));
        assertEquals(1, count(jdbi, "SELECT COUNT(*) FROM uqp_tenant WHERE id = 'public' AND name = '公共租户' AND trino_quota = 1000 AND spark_quota = 1000 AND vip_tier = 'NONE'"));
        assertEquals(1, count(jdbi, "SELECT COUNT(*) FROM uqp_trino_routing_policy WHERE id = 1 AND mode = 'OFF' AND canary_percent = 0 AND timeout_ms = 150"));
        assertEquals(Optional.of(QueryCeiling.DEFAULTS), jdbi.withHandle(QueryCeiling::load));
        assertEquals(0, count(jdbi, "SELECT (SELECT COUNT(*) FROM uqp_datasource) + (SELECT COUNT(*) FROM uqp_resource_group) + (SELECT COUNT(*) FROM uqp_allowed_network)"),
                "no demo records without UQP_SEED_DEMO");

        assertEquals(0, SchemaMigration.migrate(db, crypto, false).migrationsExecuted, "a second start changes nothing");
    }

    @Test
    void aV3DatabaseKeepsItsGrantsWhenSharedTenantGrantsBecomeAvailable()
    {
        PGSimpleDataSource db = pg.newDatabase();
        Flyway.configure().dataSource(db).table(SchemaMigration.HISTORY_TABLE).locations("classpath:db/migration")
                .target("3").load().migrate();
        Jdbi jdbi = Jdbi.create(db);
        jdbi.useHandle(h -> {
            h.execute("INSERT INTO uqp_tenant_quota_protection (tenant,engine) VALUES ('public','trino')");
            h.execute("""
                    INSERT INTO uqp_quota_override (resource_group, max_concurrency, expires_at)
                    VALUES ('rg_default', 9, CURRENT_TIMESTAMP + INTERVAL '1 day')
                    """);
            h.execute("""
                    INSERT INTO uqp_quota_override (grant_tenant, engine, account, extra_concurrency, expires_at)
                    VALUES ('public','trino','alice',3,CURRENT_TIMESTAMP + INTERVAL '1 day')
                    """);
        });
        assertEquals(7, SchemaMigration.migrate(db, crypto, false).migrationsExecuted);
        jdbi.useHandle(h -> h.execute("""
                INSERT INTO uqp_quota_override (grant_tenant, engine, extra_concurrency, expires_at)
                VALUES ('public','trino',4,CURRENT_TIMESTAMP + INTERVAL '1 day')
                """));
        assertEquals(1, count(jdbi, "SELECT count(*) FROM uqp_quota_override WHERE resource_group='rg_default' AND max_concurrency=9"));
        assertEquals(1, count(jdbi, "SELECT count(*) FROM uqp_quota_override WHERE grant_tenant='public' AND account='alice' AND extra_concurrency=3"));
        assertEquals(1, count(jdbi, "SELECT count(*) FROM uqp_quota_override WHERE grant_tenant='public' AND account IS NULL AND extra_concurrency=4"));
    }

    @Test
    void aDatabaseAnEarlierConsoleCreatedIsTakenOverUnchanged()
    {
        PGSimpleDataSource db = pg.newDatabase();
        createdByAnEarlierConsole(db);
        Jdbi jdbi = Jdbi.create(db);
        jdbi.useHandle(h -> {
            gatewayTables(h);
            h.execute("UPDATE uqp_tenant SET trino_quota = 7 WHERE id = 'public'");
            h.execute("INSERT INTO uqp_resource_group (name, is_default, trino_group, spark_pool) VALUES ('rg_default', 1, 'adhoc', 'pool-a')");
            h.execute("INSERT INTO uqp_tenant_allow (tenant, kind, target) VALUES ('public', 'TRINO', 'adhoc'), ('public', 'SPARK', 'pool-a')");
            h.execute("INSERT INTO uqp_console_audit (operator, action, target_type, target_id, tenant) VALUES ('root', 'UPDATE', 'tenant', 'public', 'public')");
        });
        Snapshot before = snapshot(jdbi);

        assertEquals(10, SchemaMigration.migrate(db, crypto, false).migrationsExecuted);
        Snapshot after = snapshot(jdbi);
        Map<String, String> beforeStable = new TreeMap<>(before.checksums());
        beforeStable.remove("uqp_tenant");
        beforeStable.remove("uqp_resource_group");
        assertTrue(after.checksums().entrySet().containsAll(beforeStable.entrySet()), "existing rows, including gateway history");
        assertEquals(1, count(jdbi, "SELECT COUNT(*) FROM uqp_tenant WHERE id = 'public' AND trino_quota = 7 AND vip_tier = 'NONE' AND isolation_json = '{}'"));
        assertEquals(1, count(jdbi, "SELECT COUNT(*) FROM uqp_resource_group WHERE name = 'rg_default' AND max_concurrency = 20 AND max_concurrency_per_account = 5"
                + " AND trino_max_concurrency = 7 AND trino_max_concurrency_per_account = 5"
                + " AND spark_max_concurrency = 20 AND spark_max_concurrency_per_account = 5"
                + " AND db_max_concurrency = 20 AND db_max_concurrency_per_account = 5"));
        assertTrue(after.indexes().containsAll(before.indexes().stream()
                .filter(idx -> !idx.startsWith("uqp_guard_rule uqp_guard_rule_pkey "))
                .toList()), "only uqp_guard_rule_pkey is widened in V7");
        assertTrue(after.columns().containsAll(before.columns().stream()
                .filter(column -> !column.startsWith("uqp_quota_override 2 resource_group ")).toList()),
                "only the resource_group column becomes nullable");
        assertEquals(List.of("0 << Flyway Baseline >>", "1 console tables", "2 older databases", "3 tenant extra concurrency", "4 tenant shared extra concurrency", "5 governance routing and approvals", "6 approval delivery tracking", "7 tenant query guards", "8 per engine rg concurrency", "9 tenant dedicated gateways", "10 fix quota override scope check"), history(jdbi));
    }

    @Test
    void v8BackfillsPerEngineConcurrencyCappedByTenantQuotas()
    {
        PGSimpleDataSource db = pg.newDatabase();
        Flyway.configure().dataSource(db).table(SchemaMigration.HISTORY_TABLE).locations("classpath:db/migration")
                .target("7").load().migrate();
        Jdbi jdbi = Jdbi.create(db);
        jdbi.useHandle(h -> {
            h.execute("INSERT INTO uqp_tenant (id, name, trino_quota, spark_quota, updated_by, updated_at) VALUES ('bi', 'BI', 3, 4, 'root', CURRENT_TIMESTAMP)");
            h.execute("INSERT INTO uqp_resource_group (name, tenant, is_default, max_concurrency, max_concurrency_per_account, trino_group, spark_pool) VALUES ('rg_bi', 'bi', 1, 20, 5, 'adhoc', 'pool-a')");
        });
        assertEquals(3, SchemaMigration.migrate(db, crypto, false).migrationsExecuted);
        assertEquals(1, count(jdbi, "SELECT COUNT(*) FROM uqp_resource_group WHERE name = 'rg_bi'"
                + " AND trino_max_concurrency = 3 AND trino_max_concurrency_per_account = 3"
                + " AND spark_max_concurrency = 4 AND spark_max_concurrency_per_account = 4"
                + " AND db_max_concurrency = 20 AND db_max_concurrency_per_account = 5"));
    }

    @Test
    void anOlderDatabaseGetsTheColumnsAndAllowListAddedSince()
    {
        PGSimpleDataSource db = pg.newDatabase();
        createdByAnEarlierConsole(db);
        Jdbi jdbi = Jdbi.create(db);
        jdbi.useHandle(h -> {
            // as the first versions left it: no result_json, no tenants
            h.execute("ALTER TABLE uqp_usage_reset_log DROP COLUMN result_json, DROP COLUMN tenant");
            h.execute("ALTER TABLE uqp_resource_group DROP COLUMN tenant");
            h.execute("ALTER TABLE uqp_service_account DROP COLUMN tenant");
            h.execute("ALTER TABLE uqp_console_audit DROP COLUMN tenant");
            h.execute("DROP TABLE uqp_tenant, uqp_tenant_admin, uqp_tenant_member, uqp_tenant_allow, uqp_query_ceiling, uqp_trino_backstop");
            h.execute("INSERT INTO uqp_resource_group (name, is_default, trino_group, spark_pool) VALUES ('rg_default', 1, 'adhoc', 'pool-a'), ('rg_bi', 0, 'bi', '')");
            h.execute("INSERT INTO uqp_service_account (account) VALUES ('svc_etl_orders')");
        });

        SchemaMigration.migrate(db, crypto, false);
        assertEquals("public", text(jdbi, "SELECT tenant FROM uqp_resource_group WHERE name = 'rg_bi'"), "existing groups land in the public tenant");
        assertEquals("public", text(jdbi, "SELECT tenant FROM uqp_service_account WHERE account = 'svc_etl_orders'"));
        List<String> allowed = jdbi.withHandle(h -> h.createQuery("SELECT CONCAT(kind, ' ', target) FROM uqp_tenant_allow WHERE tenant = 'public'")
                .mapTo(String.class)
                .list());
        assertEquals(Set.of("TRINO adhoc", "TRINO bi", "SPARK pool-a"), Set.copyOf(allowed));
        assertEquals(1, count(jdbi, "SELECT COUNT(*) FROM uqp_tenant WHERE id = 'public'"));

        PGSimpleDataSource fresh = pg.newDatabase();
        SchemaMigration.migrate(fresh, crypto, false);
        assertEquals(structure(Jdbi.create(fresh)), structure(jdbi), "the same columns and indexes as a new database (added columns come last)");
    }

    @Test
    void replicasStartingTogetherMigrateOnce()
            throws Exception
    {
        PGSimpleDataSource db = pg.newDatabase();
        Jdbi jdbi = Jdbi.create(db);
        jdbi.useHandle(SchemaMigrationTest::gatewayTables);  // trino-gateway started first

        int replicas = 3;
        ExecutorService pool = Executors.newFixedThreadPool(replicas);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<MigrateResult>> starts = new ArrayList<>();
        for (int i = 0; i < replicas; i++) {
            starts.add(pool.submit(() -> {
                go.await();
                return SchemaMigration.migrate(db, crypto, true);
            }));
        }
        go.countDown();
        int executed = 0;
        for (Future<MigrateResult> start : starts) {
            executed += start.get().migrationsExecuted;
        }
        pool.shutdown();

        assertEquals(12, executed, "V1..V10, the demo records and their secrets, each by one replica");
        assertEquals(List.of("0 << Flyway Baseline >>", "1 console tables", "2 older databases", "3 tenant extra concurrency", "4 tenant shared extra concurrency", "5 governance routing and approvals", "6 approval delivery tracking", "7 tenant query guards", "8 per engine rg concurrency", "9 tenant dedicated gateways", "10 fix quota override scope check", "R demo records", "R demo secrets"), history(jdbi));
        assertEquals(1, count(jdbi, "SELECT COUNT(*) FROM uqp_rg_rule"));
        assertEquals(3, count(jdbi, "SELECT COUNT(*) FROM uqp_datasource_secret"));
        assertEquals(List.of("trino-local-1"), backends(jdbi), "the local Trino cluster registered once");
    }

    @Test
    void demoRecordsComeOnlyWithSeedDemoAndOnlyOnce()
    {
        PGSimpleDataSource db = pg.newDatabase();
        Jdbi jdbi = Jdbi.create(db);
        assertEquals(12, SchemaMigration.migrate(db, crypto, true).migrationsExecuted);

        Map<String, Integer> expected = new TreeMap<>(Map.of("uqp_adapter_group", 0, "uqp_datasource", 1, "uqp_datasource_secret", 3, "uqp_service_account", 3,
                "uqp_serving_grant", 0, "uqp_resource_group", 2, "uqp_rg_rule", 1, "uqp_spark_pool", 1, "uqp_guard_rule", 0, "uqp_allowed_network", 1));
        Map<String, Integer> actual = new TreeMap<>();
        expected.keySet().forEach(t -> actual.put(t, count(jdbi, "SELECT COUNT(*) FROM " + t)));
        assertEquals(expected, actual);
        assertEquals(2, count(jdbi, "SELECT COUNT(*) FROM uqp_tenant_allow WHERE tenant = 'public' AND ((kind = 'TRINO' AND target = 'adhoc') OR (kind = 'SPARK' AND target = 'pool-a'))"),
                "the public allow-list covers what the demo groups use");
        byte[] secret = jdbi.withHandle(h -> h.createQuery("SELECT ciphertext FROM uqp_datasource_secret WHERE cid = '48' AND usage_type = 'serving'").mapTo(byte[].class).one());
        assertTrue(crypto.decrypt(secret, 1).contains("\"username\":\"biz_ro\""), "encrypted with the master key");

        // Deleted and changed demo records stay as the console left them.
        jdbi.useHandle(h -> {
            h.execute("DELETE FROM uqp_service_account WHERE account = 'svc_agent_demo'");
            h.execute("DELETE FROM uqp_datasource_secret WHERE cid = '30'");
            h.execute("UPDATE uqp_spark_pool SET max_concurrency = 3 WHERE name = 'pool-a'");
        });
        assertEquals(0, SchemaMigration.migrate(db, crypto, true).migrationsExecuted);
        assertEquals(0, count(jdbi, "SELECT (SELECT COUNT(*) FROM uqp_service_account WHERE account = 'svc_agent_demo') + (SELECT COUNT(*) FROM uqp_datasource_secret WHERE cid = '30')"));
        assertEquals(3, count(jdbi, "SELECT max_concurrency FROM uqp_spark_pool WHERE name = 'pool-a'"));

        // The same database still starts without UQP_SEED_DEMO, and again with it.
        assertEquals(0, SchemaMigration.migrate(db, crypto, false).migrationsExecuted);
        assertEquals(0, SchemaMigration.migrate(db, crypto, true).migrationsExecuted);
    }

    @Test
    void theDemoRegistersTheLocalTrinoOnlyInAnEmptyBackendTable()
    {
        PGSimpleDataSource db = pg.newDatabase();
        Jdbi jdbi = Jdbi.create(db);
        SchemaMigration.migrate(db, crypto, true);  // trino-gateway has not created its table yet
        jdbi.useHandle(SchemaMigrationTest::gatewayTables);
        SchemaMigration.registerDemoTrino(jdbi);
        SchemaMigration.registerDemoTrino(jdbi);
        assertEquals(List.of("trino-local-1"), backends(jdbi));

        jdbi.useHandle(h -> {
            h.execute("DELETE FROM gateway_backend");
            h.execute("INSERT INTO gateway_backend (name, routing_group, backend_url, external_url, active) VALUES ('trino-prod-1', 'adhoc', 'http://x', 'http://x', TRUE)");
        });
        SchemaMigration.registerDemoTrino(jdbi);
        assertEquals(List.of("trino-prod-1"), backends(jdbi));
    }

    // ------------------------------------------------------------------ helpers

    /** The console's tables as an earlier console left them: created at every start, without a migration history. */
    private static void createdByAnEarlierConsole(DataSource db)
    {
        Flyway.configure().dataSource(db).table("earlier_console").locations("classpath:db/migration").target("1").load().migrate();
        Jdbi.create(db).useHandle(h -> h.execute("DROP TABLE earlier_console"));
    }

    /** What trino-gateway's own Flyway leaves in the shared database: its tables and its history in the default table. */
    private static void gatewayTables(Handle h)
    {
        h.execute("CREATE TABLE gateway_backend (name VARCHAR(256) PRIMARY KEY, routing_group VARCHAR(256), backend_url VARCHAR(256), external_url VARCHAR(256), active BOOLEAN)");
        h.execute("CREATE TABLE query_history (query_id VARCHAR(256) PRIMARY KEY, query_text VARCHAR(256), created BIGINT, backend_url VARCHAR(256), user_name VARCHAR(256), source VARCHAR(256))");
        h.execute("""
                CREATE TABLE flyway_schema_history (installed_rank INT NOT NULL PRIMARY KEY, version VARCHAR(50), description VARCHAR(200) NOT NULL,
                  type VARCHAR(20) NOT NULL, script VARCHAR(1000) NOT NULL, checksum INT, installed_by VARCHAR(100) NOT NULL,
                  installed_on TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP, execution_time INT NOT NULL, success BOOL NOT NULL)
                """);
        h.execute("""
                INSERT INTO flyway_schema_history (installed_rank, version, description, type, script, checksum, installed_by, execution_time, success) VALUES
                (1, '0', '<< Flyway Baseline >>', 'BASELINE', '<< Flyway Baseline >>', NULL, 'uqp_admin', 0, TRUE),
                (2, '1', 'create schema', 'SQL', 'V1__create_schema.sql', 1234, 'uqp_admin', 12, TRUE)
                """);
    }

    private record Snapshot(List<String> columns, List<String> indexes, Map<String, String> checksums) {}

    /** Every table's columns in order, its indexes and a checksum of its rows, except the console's history. */
    private static Snapshot snapshot(Jdbi jdbi)
    {
        return jdbi.withHandle(h -> {
            List<String> columns = h.createQuery("""
                            SELECT CONCAT_WS(' ', table_name, ordinal_position, column_name, data_type,
                                COALESCE(character_maximum_length::text, '-'), COALESCE(datetime_precision::text, '-'),
                                is_nullable, COALESCE(column_default, '-'), is_identity, COALESCE(identity_generation, '-'))
                            FROM information_schema.columns WHERE table_schema = current_schema() AND table_name <> 'uqp_schema_history'
                            ORDER BY table_name, ordinal_position
                            """)
                    .mapTo(String.class)
                    .list();
            Map<String, String> checksums = new TreeMap<>();
            for (String table : tables(h)) {
                if (!table.equals(SchemaMigration.HISTORY_TABLE)) {
                    checksums.put(table, h.createQuery(
                                    "SELECT md5(COALESCE(string_agg(row_to_json(t)::text, E'\\n' ORDER BY row_to_json(t)::text), '')) FROM \"" + table + "\" t")
                            .mapTo(String.class)
                            .one());
                }
            }
            return new Snapshot(columns, indexes(h), checksums);
        });
    }

    /** The console's columns (in any order) and indexes. */
    private static Snapshot structure(Jdbi jdbi)
    {
        return jdbi.withHandle(h -> new Snapshot(h.createQuery("""
                        SELECT CONCAT_WS(' ', table_name, column_name, data_type,
                            COALESCE(character_maximum_length::text, '-'), COALESCE(datetime_precision::text, '-'),
                            is_nullable, COALESCE(column_default, '-'), is_identity, COALESCE(identity_generation, '-'))
                        FROM information_schema.columns WHERE table_schema = current_schema() AND table_name <> 'uqp_schema_history'
                        ORDER BY table_name, column_name
                        """)
                .mapTo(String.class)
                .list(), indexes(h), Map.of()));
    }

    private static List<String> indexes(Handle h)
    {
        return h.createQuery("""
                        SELECT CONCAT_WS(' ', tablename, indexname, indexdef)
                        FROM pg_indexes WHERE schemaname = current_schema() AND tablename <> 'uqp_schema_history'
                        ORDER BY tablename, indexname
                        """)
                .mapTo(String.class)
                .list();
    }

    private static Set<String> tables(Jdbi jdbi)
    {
        return jdbi.withHandle(SchemaMigrationTest::tables);
    }

    private static Set<String> tables(Handle h)
    {
        return new TreeSet<>(h.createQuery("SELECT table_name FROM information_schema.tables WHERE table_schema = current_schema() AND table_type = 'BASE TABLE'")
                .mapTo(String.class)
                .list());
    }

    /** The console's history as "version description", R for a repeatable migration. */
    private static List<String> history(Jdbi jdbi)
    {
        return jdbi.withHandle(h -> h.createQuery("SELECT CONCAT(COALESCE(version, 'R'), ' ', description) FROM uqp_schema_history ORDER BY installed_rank")
                .mapTo(String.class)
                .list());
    }

    private static List<String> backends(Jdbi jdbi)
    {
        return jdbi.withHandle(h -> h.createQuery("SELECT name FROM gateway_backend ORDER BY name").mapTo(String.class).list());
    }

    private static int count(Jdbi jdbi, String sql)
    {
        return jdbi.withHandle(h -> h.createQuery(sql).mapTo(Integer.class).one());
    }

    private static String text(Jdbi jdbi, String sql)
    {
        return jdbi.withHandle(h -> h.createQuery(sql).mapTo(String.class).one());
    }
}
