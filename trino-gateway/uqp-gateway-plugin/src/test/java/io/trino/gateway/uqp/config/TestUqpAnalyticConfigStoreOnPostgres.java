/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.trino.gateway.uqp.config;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.trino.gateway.uqp.config.UqpModels.AnalyticSnapshot;
import io.trino.gateway.uqp.config.UqpModels.ConcurrencyGrant;
import io.trino.gateway.uqp.config.UqpModels.EngineType;
import io.trino.gateway.uqp.config.UqpModels.QueryCeiling;
import io.trino.gateway.uqp.config.UqpModels.TenantAccount;
import io.trino.gateway.uqp.config.UqpModels.TenantEngine;
import io.trino.gateway.uqp.config.UqpModels.TenantMember;
import io.trino.gateway.uqp.config.UqpModels.TenantMemberKind;
import io.trino.gateway.uqp.config.UqpModels.TenantMeta;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;

/**
 * The store's SQL against a real PostgreSQL 15 migrated with uqp-console's Flyway scripts. Runs when
 * UQP_TEST_PG_URL=jdbc:postgresql://host:port/db?user=..&password=.. names a test database.
 */
@EnabledIfEnvironmentVariable(named = "UQP_TEST_PG_URL", matches = ".+")
class TestUqpAnalyticConfigStoreOnPostgres
{
    private static Path consoleMigrations()
    {
        String configured = System.getenv("UQP_CONSOLE_MIGRATIONS");
        if (configured != null && !configured.isBlank()) {
            return Path.of(configured).toAbsolutePath().normalize();
        }
        Path sibling = Path.of("..", "..", "uqp-platform", "uqp-console", "src", "main", "resources", "db", "migration")
                .toAbsolutePath()
                .normalize();
        assertThat(Files.isDirectory(sibling))
                .as("uqp-console Flyway migrations directory (or set UQP_CONSOLE_MIGRATIONS): %s", sibling)
                .isTrue();
        return sibling;
    }

    private static HikariDataSource newSingleConnectionPool()
    {
        HikariConfig poolConfig = new HikariConfig();
        poolConfig.setJdbcUrl(System.getenv("UQP_TEST_PG_URL"));
        // One connection, so the reload and the later write share it, as the token-map writes share the pool
        poolConfig.setMaximumPoolSize(1);
        return new HikariDataSource(poolConfig);
    }

    @Test
    void readsTheConsolesTablesInOneReadOnlyTransactionAndLeavesThePoolWritable()
    {
        try (HikariDataSource dataSource = newSingleConnectionPool()) {
            Jdbi jdbi = Jdbi.create(dataSource);
            jdbi.useHandle(TestUqpAnalyticConfigStoreOnPostgres::dropAllTables);
            Flyway.configure()
                    .dataSource(System.getenv("UQP_TEST_PG_URL"), null, null)
                    .table("uqp_schema_history")
                    .locations("filesystem:" + consoleMigrations())
                    .load()
                    .migrate();
            jdbi.useHandle(TestUqpAnalyticConfigStoreOnPostgres::fillFixtures);

            UqpAnalyticConfigStore store = new UqpAnalyticConfigStore(jdbi, UqpConfig.fromProperties(Map.of()));
            store.reloadQuietly();
            assertThat(store.isLoaded()).isTrue();
            assertThat(store.getReloadFailures()).isZero();
            assertThat(store.getConfigProblems()).isZero();

            AnalyticSnapshot snap = store.getSnapshot();
            assertThat(snap.tenants()).containsOnly(entry("public", new TenantMeta("public", 50, 20)), entry("bi", new TenantMeta("bi", 4, 0)));
            assertThat(snap.tenantMembers()).containsOnly(
                    entry(new TenantMember(TenantMemberKind.DEPT, "D12"), "bi"),
                    entry(new TenantMember(TenantMemberKind.PERSON, "alice"), "bi"));
            assertThat(snap.serviceAccounts().get("svc_etl_orders").tenant()).isEqualTo("bi");
            assertThat(snap.serviceAccounts().get("svc_uqp_console").tenant()).isEqualTo("public");
            assertThat(snap.resourceGroups().get("bi_default").tenant()).isEqualTo("bi");
            assertThat(snap.resourceGroups().get("bi_default").isDefault()).isTrue();
            assertThat(snap.resourceGroups().get("rg_default").tenant()).isEqualTo("public");
            assertThat(snap.queryCeiling()).isEqualTo(new QueryCeiling(86_400, 10_800));
            // Only the override that has not expired, by the database's UTC clock
            assertThat(snap.quotaOverrides()).extracting(UqpModels.QuotaOverrideMeta::account).containsExactly("alice");
            TenantEngine trino = new TenantEngine("bi", EngineType.TRINO);
            assertThat(snap.tenantConcurrency().protectionLoaded()).isTrue();
            assertThat(snap.tenantConcurrency().grants()).containsOnly(entry(
                    new TenantAccount(trino, "alice"), new ConcurrencyGrant(2, Instant.parse("2099-01-05T12:00:00.123Z"))));
            assertThat(snap.tenantConcurrency().sharedGrants()).containsOnly(entry(
                    trino, new ConcurrencyGrant(5, Instant.parse("2099-02-06T08:12:34.789Z"))));
            assertThat(snap.revokedJtis()).containsExactly("j2");

            // The pooled connection is writable again after the read-only reload
            jdbi.useHandle(h -> h.execute("INSERT INTO uqp_tenant_member (kind, value, tenant) VALUES ('PERSON', 'zed', 'bi')"));
            jdbi.useHandle(h -> h.execute("DELETE FROM uqp_quota_override WHERE grant_tenant = 'bi' AND account = 'alice'"));
            store.reloadQuietly();
            assertThat(store.getSnapshot().tenantMembers()).containsEntry(new TenantMember(TenantMemberKind.PERSON, "zed"), "bi");
            assertThat(store.getSnapshot().tenantConcurrency().grants()).isEmpty();
            assertThat(store.getSnapshot().tenantConcurrency().sharedGrants()).isEqualTo(snap.tenantConcurrency().sharedGrants());
            jdbi.useHandle(h -> h.execute("DELETE FROM uqp_quota_override WHERE grant_tenant = 'bi' AND account IS NULL"));
            store.reloadQuietly();
            assertThat(store.getSnapshot().tenantConcurrency().sharedGrants()).isEmpty();
            assertThat(store.getSnapshot().tenantConcurrency().protectedScopes()).containsExactly(trino);

            // Verify UqpAuthService's PostgreSQL upsert SQL and UTC TIMESTAMP(3) round-trip
            String tokenHash = "a".repeat(64);
            jdbi.useHandle(h -> {
                String upsert = "INSERT INTO uqp_token_map(token_hash, account, first_verified_at, valid_until) "
                        + "VALUES (:h, :a, CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC', "
                        + "(CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC') + (:ttl * INTERVAL '1 second')) "
                        + "ON CONFLICT (token_hash) DO NOTHING";
                assertThat(h.createUpdate(upsert).bind("h", tokenHash).bind("a", "alice").bind("ttl", 3600L).execute()).isEqualTo(1);
                assertThat(h.createUpdate(upsert).bind("h", tokenHash).bind("a", "alice").bind("ttl", 3600L).execute()).isEqualTo(0);
                Instant[] window = h.createQuery("SELECT first_verified_at, valid_until FROM uqp_token_map WHERE token_hash = :h")
                        .bind("h", tokenHash)
                        .map((rs, _) -> new Instant[] {
                                rs.getObject("first_verified_at", LocalDateTime.class).toInstant(ZoneOffset.UTC),
                                rs.getObject("valid_until", LocalDateTime.class).toInstant(ZoneOffset.UTC)})
                        .one();
                assertThat(window[1]).isEqualTo(window[0].plusSeconds(3600));
            });
        }
    }

    @Test
    void aFailedTableRollsBackItsSavepointAndStillLoadsTheRest()
    {
        try (HikariDataSource dataSource = newSingleConnectionPool()) {
            Jdbi jdbi = Jdbi.create(dataSource);
            jdbi.useHandle(TestUqpAnalyticConfigStoreOnPostgres::dropAllTables);
            Flyway.configure()
                    .dataSource(System.getenv("UQP_TEST_PG_URL"), null, null)
                    .table("uqp_schema_history")
                    .locations("filesystem:" + consoleMigrations())
                    .load()
                    .migrate();
            jdbi.useHandle(TestUqpAnalyticConfigStoreOnPostgres::fillFixtures);
            // Drop one table in the middle of QUERIES; without a savepoint per table PostgreSQL would abort the tx (25P02)
            jdbi.useHandle(h -> h.execute("DROP TABLE uqp_quota_override"));

            UqpAnalyticConfigStore store = new UqpAnalyticConfigStore(jdbi, UqpConfig.fromProperties(Map.of()));
            store.reloadQuietly();
            assertThat(store.isLoaded()).isFalse();
            assertThat(store.getReloadFailures()).isEqualTo(1);
            AnalyticSnapshot snap = store.getSnapshot();
            // Tables both before and after uqp_quota_override in QUERIES still loaded cleanly
            assertThat(snap.tenants()).containsKeys("public", "bi");
            assertThat(snap.revokedJtis()).containsExactly("j2");
            assertThat(snap.allowedNetworksAnalytic()).containsExactly("10.0.0.0/8");
            assertThat(snap.queryCeiling()).isEqualTo(new QueryCeiling(86_400, 10_800));
        }
    }

    private static void dropAllTables(Handle h)
    {
        List<String> existing = h.createQuery(
                "SELECT table_name FROM information_schema.tables WHERE table_schema = current_schema() AND table_type = 'BASE TABLE'")
                .mapTo(String.class)
                .list();
        for (String table : existing) {
            h.execute("DROP TABLE IF EXISTS \"" + table + "\" CASCADE");
        }
    }

    private static void fillFixtures(Handle h)
    {
        h.execute("INSERT INTO uqp_datasource (cid, name, engine, catalogs_json) VALUES ('10', 'trino', 'TRINO', '[{\"name\":\"tpch\"}]')");
        h.execute("INSERT INTO uqp_service_account (account, tenant, workload) VALUES ('svc_etl_orders', 'bi', 'ETL')");
        h.execute(
                """
                INSERT INTO uqp_sa_token (jti, account, issued_at, expires_at, revoked_at) VALUES
                ('j1', 'svc_etl_orders', CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC', (CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC') + INTERVAL '1 day', NULL),
                ('j2', 'svc_etl_orders', CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC', (CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC') + INTERVAL '1 day', CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC')
                """);
        h.execute("UPDATE uqp_tenant SET trino_quota = 50, spark_quota = 20 WHERE id = 'public'");
        h.execute("INSERT INTO uqp_tenant (id, name, trino_quota, spark_quota, updated_by, updated_at) VALUES ('bi', 'BI', 4, 0, 'uqp-console', CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC')");
        h.execute("INSERT INTO uqp_tenant_member (kind, value, tenant) VALUES ('DEPT', 'D12', 'bi'), ('PERSON', 'alice', 'bi')");
        h.execute("INSERT INTO uqp_tenant_quota_protection (tenant, engine) VALUES ('bi', 'trino')");
        h.execute("""
                INSERT INTO uqp_quota_override (grant_tenant, engine, account, extra_concurrency, expires_at) VALUES
                ('bi', 'trino', 'alice', 2, TIMESTAMP '2099-01-05 12:00:00.123'),
                ('bi', 'trino', NULL, 5, TIMESTAMP '2099-02-06 08:12:34.789'),
                ('bi', 'trino', 'bob', 2, (CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC') - INTERVAL '1 second')
                """);
        h.execute("INSERT INTO uqp_tenant_allow (tenant, kind, target) VALUES ('bi', 'TRINO', 'adhoc')");
        h.execute(
                """
                INSERT INTO uqp_resource_group (name, tenant, is_default, trino_group, spark_pool) VALUES
                ('rg_default', 'public', 1, 'adhoc', 'pool-a'),
                ('bi_default', 'bi', 1, 'adhoc', NULL)
                """);
        h.execute(
                """
                INSERT INTO uqp_quota_override (resource_group, account, max_concurrency_per_account, expires_at) VALUES
                ('bi_default', 'alice', 5, (CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC') + INTERVAL '1 hour'),
                ('bi_default', 'bob', 5, (CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC') - INTERVAL '1 second')
                """);
        h.execute("INSERT INTO uqp_allowed_network (entry, cidr) VALUES ('analytic', '10.0.0.0/8')");
    }
}
