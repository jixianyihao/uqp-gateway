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

import io.trino.gateway.uqp.config.UqpAnalyticConfigStore.LoadResult;
import io.trino.gateway.uqp.config.UqpConfig.TrinoRoutingSelectorMode;
import io.trino.gateway.uqp.config.UqpModels.AnalyticSnapshot;
import io.trino.gateway.uqp.config.UqpModels.CatalogMeta;
import io.trino.gateway.uqp.config.UqpModels.ConcurrencyGrant;
import io.trino.gateway.uqp.config.UqpModels.EngineType;
import io.trino.gateway.uqp.config.UqpModels.GuardRuleMeta;
import io.trino.gateway.uqp.config.UqpModels.QueryCeiling;
import io.trino.gateway.uqp.config.UqpModels.SelectionStrategy;
import io.trino.gateway.uqp.config.UqpModels.TenantAccount;
import io.trino.gateway.uqp.config.UqpModels.TenantEngine;
import io.trino.gateway.uqp.config.UqpModels.TenantGatewayMeta;
import io.trino.gateway.uqp.config.UqpModels.TenantMember;
import io.trino.gateway.uqp.config.UqpModels.TenantMemberKind;
import io.trino.gateway.uqp.config.UqpModels.TenantMeta;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.HandleCallback;
import org.jdbi.v3.core.Jdbi;
import org.jdbi.v3.core.result.ResultIterable;
import org.jdbi.v3.core.statement.Query;
import org.jdbi.v3.core.transaction.TransactionIsolationLevel;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TestUqpAnalyticConfigStore
{
    // Rows the console would write, one list per table
    private static Map<String, List<Map<String, Object>>> goodRows()
    {
        Map<String, List<Map<String, Object>>> rows = new HashMap<>();
        for (String table : UqpAnalyticConfigStore.QUERIES.keySet()) {
            rows.put(table, List.of());
        }
        rows.put("uqp_datasource", List.of(
                row("cid", "10", "name", "trino", "engine", "TRINO", "catalogs_json", "[{\"name\":\"tpch\",\"permissionName\":\"tpch\"},{\"name\":\"memory\"}]", "status", "ACTIVE"),
                row("cid", "48", "name", "mysql", "engine", "MYSQL", "catalogs_json", "[]", "adapter_group_analytic", "db-analytic-g1", "status", "ACTIVE")));
        rows.put("uqp_adapter_group", List.of(
                row("name", "db-analytic-g1", "group_slug", "dbag1", "kind", "DB", "entry", "analytic", "stateful_set", "db", "headless_service", "db.svc", "port", 8080, "strategy", "ROUND_ROBIN")));
        rows.put("uqp_service_account", List.of(row("account", "svc_etl_orders", "tenant", "bi", "workload", "etl", "status", "ACTIVE", "dept_path", "[\"D0\",\"D_DATA\"]")));
        rows.put("uqp_sa_token", List.of(row("jti", "j1", "level", "standard"), row("jti", "j2", "level", "trusted", "revoked_at", LocalDateTime.parse("2026-12-01T00:00:00"))));
        rows.put("uqp_tenant", List.of(
                row("id", "public", "trino_quota", 50, "spark_quota", 20),
                row("id", "bi", "trino_quota", 8, "spark_quota", 0)));
        rows.put("uqp_tenant_member", List.of(
                row("kind", "DEPT", "value", "D12", "tenant", "bi"),
                row("kind", "person", "value", "alice", "tenant", "bi")));
        rows.put("uqp_resource_group", List.of(
                row("name", "rg_default", "tenant", "public", "is_default", 1, "max_concurrency", 10, "max_concurrency_per_account", 3, "account_cpu_1d_sec", 1200L, "trino_group", "adhoc"),
                row("name", "bi_default", "tenant", "bi", "is_default", 1, "trino_group", "adhoc", "spark_pool", "pool-a", "trino_max_run_time_sec", 600)));
        rows.put("uqp_rg_rule", List.of(row("id", 1L, "priority", 10, "resource_group", "rg_vip", "accounts", "[\"vip_admin\"]", "workloads", "[\"etl\"]")));
        rows.put("uqp_query_ceiling", List.of(row("trino_max_run_time_sec", 86_400, "spark_max_run_time_sec", 10_800)));
        rows.put("uqp_guard_rule", List.of(row("data_source", "48", "workload", "adhoc", "max_run_time_sec", 60, "max_rows", 50_000L, "max_bytes", 52_428_800L, "max_concurrency_per_instance", 8)));
        rows.put("uqp_adapter_cap", List.of(row("adapter_group", "db-analytic-g1", "data_source", "48", "max_concurrency_per_instance", 4)));
        rows.put("uqp_allowed_network", List.of(row("cidr", "10.0.0.0/8")));
        return rows;
    }

    @Test
    void legacySourcesDoNotOwnTrinoCatalogs()
    {
        var rows = goodRows();
        rows.put("uqp_datasource", List.of(
                row("cid", "01", "name", "old", "engine", "MYSQL", "catalogs_json", "[{\"name\":\"MySQL\"}]", "status", "INACTIVE"),
                row("cid", "02", "name", "etl", "engine", "SPARK", "catalogs_json", "[{\"name\":\"spark_old\"}]", "status", "ACTIVE"),
                row("cid", "10", "name", "trino", "engine", "TRINO", "catalogs_json", "[{\"name\":\"mysql\"}]", "status", "ACTIVE")));
        LoadResult result = UqpAnalyticConfigStore.build(rows, AnalyticSnapshot.EMPTY);
        assertThat(result.problems()).isEmpty();
        AnalyticSnapshot snap = result.snapshot();
        assertThat(snap.dataSourcesByCid()).containsOnlyKeys("01", "02", "10");
        assertThat(snap.dataSourcesByCatalog()).containsOnlyKeys("mysql");
        assertThat(snap.dataSourcesByCatalog().get("mysql").cid()).isEqualTo("10");
    }

    @Test
    void loadsEveryTable()
    {
        LoadResult result = UqpAnalyticConfigStore.build(goodRows(), AnalyticSnapshot.EMPTY);
        assertThat(result.failedTables()).isEmpty();
        assertThat(result.problems()).isEmpty();
        AnalyticSnapshot snap = result.snapshot();
        // A catalog without permissionName is checked under its own name
        assertThat(snap.dataSourcesByCid().get("10").catalogs()).containsExactly(new CatalogMeta("tpch", "tpch"), new CatalogMeta("memory", "memory"));
        assertThat(snap.dataSourcesByCatalog()).containsKeys("tpch", "memory");
        assertThat(snap.serviceAccounts().get("svc_etl_orders").workload()).isEqualTo("ETL");
        assertThat(snap.revokedJtis()).containsExactly("j2");
        assertThat(snap.tokenLevelsByJti()).containsEntry("j2", "trusted");
        assertThat(snap.rgRules().getFirst().workloads()).containsExactly("ETL");
        // The per-instance caps are read
        assertThat(snap.guardRules()).containsExactly(new GuardRuleMeta("48", "ADHOC", 60, 50_000L, 52_428_800L, 8));
        assertThat(snap.adapterCaps()).containsEntry("db-analytic-g1:48", 4);
        assertThat(snap.allowedNetworksAnalytic()).containsExactly("10.0.0.0/8");
        assertThat(snap.adapterGroupsByName().get("db-analytic-g1").strategy()).isEqualTo(SelectionStrategy.ROUND_ROBIN);
    }

    @Test
    void loadsTheTenancyTablesAndTheCeiling()
    {
        // LLD 2.1 / 11.2: uqp_tenant, uqp_tenant_member, the tenant columns and uqp_query_ceiling are in the snapshot
        AnalyticSnapshot snap = UqpAnalyticConfigStore.build(goodRows(), AnalyticSnapshot.EMPTY).snapshot();
        assertThat(snap.tenants()).containsOnly(
                entry("public", new TenantMeta("public", 50, 20)),
                entry("bi", new TenantMeta("bi", 8, 0)));
        assertThat(snap.tenantMembers()).containsOnly(
                entry(new TenantMember(TenantMemberKind.DEPT, "D12"), "bi"),
                entry(new TenantMember(TenantMemberKind.PERSON, "alice"), "bi"));
        assertThat(snap.serviceAccounts().get("svc_etl_orders").tenant()).isEqualTo("bi");
        assertThat(snap.resourceGroups().get("rg_default").tenant()).isEqualTo("public");
        assertThat(snap.resourceGroups().get("bi_default").tenant()).isEqualTo("bi");
        assertThat(snap.queryCeiling()).isEqualTo(new QueryCeiling(86_400, 10_800));
        // The allow-list is the console's check; the gateway never reads it
        assertThat(UqpAnalyticConfigStore.QUERIES).doesNotContainKey("uqp_tenant_allow");
        assertThat(UqpAnalyticConfigStore.QUERIES.values()).noneMatch(sql -> sql.contains("uqp_tenant_allow"));
    }

    @Test
    void rowsWithoutATenantBelongToThePublicTenant()
    {
        // The console adds the tenant column as NOT NULL DEFAULT 'public'; a blank value reads the same way
        Map<String, List<Map<String, Object>>> rows = goodRows();
        rows.put("uqp_service_account", List.of(row("account", "svc_a", "workload", "ETL", "status", "ACTIVE"), row("account", "svc_b", "tenant", " ", "workload", "ETL", "status", "ACTIVE")));
        rows.put("uqp_resource_group", List.of(row("name", "rg_default", "is_default", 1, "trino_group", "adhoc"), row("name", "bi_default", "tenant", "bi", "is_default", 1, "trino_group", "adhoc")));
        AnalyticSnapshot snap = UqpAnalyticConfigStore.build(rows, AnalyticSnapshot.EMPTY).snapshot();
        assertThat(snap.serviceAccounts().get("svc_a").tenant()).isEqualTo(TenantMeta.PUBLIC);
        assertThat(snap.serviceAccounts().get("svc_b").tenant()).isEqualTo(TenantMeta.PUBLIC);
        assertThat(snap.resourceGroups().get("rg_default").tenant()).isEqualTo(TenantMeta.PUBLIC);
    }

    @Test
    void loadsTenantAccountGrantsApartFromResourceGroupOverrides()
    {
        Map<String, List<Map<String, Object>>> rows = goodRows();
        LocalDateTime end = LocalDateTime.parse("2027-01-05T12:00:00.123");
        TenantEngine trino = new TenantEngine("bi", EngineType.TRINO);
        Map<String, Object> grant = row("grant_tenant", "bi", "engine", "trino", "account", "alice", "extra_concurrency", 2, "expires_at", end);
        Map<String, Object> shared = row("grant_tenant", "bi", "engine", "trino", "account", null, "extra_concurrency", 5, "expires_at", end);
        Map<String, Object> legacy = row("resource_group", "bi_default", "account", "alice", "max_concurrency_per_account", 9, "expires_at", end);
        rows.put("uqp_tenant_quota_protection", List.of(row("tenant", "bi", "engine", "TRINO")));
        rows.put("uqp_quota_override", List.of(grant, legacy, shared));
        AnalyticSnapshot snap = UqpAnalyticConfigStore.build(rows, AnalyticSnapshot.EMPTY).snapshot();
        assertThat(snap.quotaOverrides()).extracting(UqpModels.QuotaOverrideMeta::resourceGroup).containsExactly("bi_default");
        assertThat(snap.tenantConcurrency().protectedScopes()).containsExactly(trino);
        assertThat(snap.tenantConcurrency().grants()).containsOnly(entry(
                new TenantAccount(trino, "alice"), new ConcurrencyGrant(2, Instant.parse("2027-01-05T12:00:00.123Z"))));
        assertThat(snap.tenantConcurrency().sharedGrants()).containsOnly(entry(
                trino, new ConcurrencyGrant(5, Instant.parse("2027-01-05T12:00:00.123Z"))));

        for (String table : List.of("uqp_tenant", "uqp_tenant_member", "uqp_service_account")) {
            Map<String, List<Map<String, Object>>> incomplete = new HashMap<>(rows);
            incomplete.remove(table);
            AnalyticSnapshot staleIdentity = UqpAnalyticConfigStore.build(incomplete, snap).snapshot();
            assertThat(staleIdentity.tenantConcurrency().grants()).as(table).isEmpty();
            assertThat(staleIdentity.tenantConcurrency().sharedGrants()).as(table).isEmpty();
            assertThat(staleIdentity.tenantConcurrency().protectedScopes()).as(table).containsExactly(trino);
            incomplete.put(table, List.of(Map.of()));
            AnalyticSnapshot skippedIdentity = UqpAnalyticConfigStore.build(incomplete, snap).snapshot();
            assertThat(skippedIdentity.tenantConcurrency().grants()).as(table).isEmpty();
            assertThat(skippedIdentity.tenantConcurrency().sharedGrants()).as(table).isEmpty();
        }

        rows.put("uqp_quota_override", List.of(grant, shared, legacy, grant));
        LoadResult duplicates = UqpAnalyticConfigStore.build(rows, snap);
        assertThat(duplicates.snapshot().tenantConcurrency().grants()).isEmpty();
        assertThat(duplicates.snapshot().tenantConcurrency().sharedGrants()).isEqualTo(snap.tenantConcurrency().sharedGrants());
        assertThat(duplicates.problems()).anyMatch(problem -> problem.contains("multiple active grants"));

        rows.put("uqp_quota_override", List.of(grant, shared, shared, shared));
        AnalyticSnapshot duplicateShared = UqpAnalyticConfigStore.build(rows, snap).snapshot();
        assertThat(duplicateShared.tenantConcurrency().sharedGrants()).isEmpty();
        assertThat(duplicateShared.tenantConcurrency().grants()).isEqualTo(snap.tenantConcurrency().grants());

        Map<String, Object> nullName = new HashMap<>(grant);
        nullName.put("account", "null");
        Map<String, Object> starName = new HashMap<>(grant);
        starName.put("account", "*");
        rows.put("uqp_quota_override", List.of(nullName, starName));
        AnalyticSnapshot literalAccounts = UqpAnalyticConfigStore.build(rows, snap).snapshot();
        assertThat(literalAccounts.tenantConcurrency().grants()).containsOnlyKeys(new TenantAccount(trino, "null"), new TenantAccount(trino, "*"));
        assertThat(literalAccounts.tenantConcurrency().sharedGrants()).isEmpty();

        rows.put("uqp_quota_override", List.of());
        AnalyticSnapshot revoked = UqpAnalyticConfigStore.build(rows, snap).snapshot();
        assertThat(revoked.tenantConcurrency().grants()).isEmpty();
        assertThat(revoked.tenantConcurrency().sharedGrants()).isEmpty();
        assertThat(revoked.tenantConcurrency().protectedScopes()).containsExactly(trino);

        rows.remove("uqp_tenant_quota_protection");
        rows.put("uqp_quota_override", List.of(grant, legacy, shared));
        LoadResult unavailable = UqpAnalyticConfigStore.build(rows, snap);
        assertThat(unavailable.failedTables()).contains("uqp_tenant_quota_protection");
        assertThat(unavailable.snapshot().tenantConcurrency().protectionLoaded()).isFalse();
        assertThat(unavailable.snapshot().tenantConcurrency().protectedScopes()).containsExactly(trino);
        assertThat(unavailable.snapshot().tenantConcurrency().grants()).isEmpty();
        assertThat(unavailable.snapshot().tenantConcurrency().sharedGrants()).isEmpty();
    }

    @Test
    void failedReloadDisablesOldGrantsAndRequiresPositiveAdmissionUntilRecovery()
    {
        Map<String, List<Map<String, Object>>> rows = goodRows();
        TenantEngine trino = new TenantEngine("bi", EngineType.TRINO);
        rows.put("uqp_tenant_quota_protection", List.of(row("tenant", "bi", "engine", "trino")));
        rows.put("uqp_quota_override", List.of(row("grant_tenant", "bi", "engine", "trino", "account", "alice",
                "extra_concurrency", 2, "expires_at", LocalDateTime.parse("2099-01-05T12:00:00"))));
        Jdbi jdbi = mock(Jdbi.class);
        when(jdbi.withHandle(any())).thenThrow(new IllegalStateException("configuration database unavailable"));
        UqpAnalyticConfigStore store = new UqpAnalyticConfigStore(jdbi, UqpConfig.fromProperties(Map.of()));
        assertThat(store.getSnapshot().tenantConcurrency().protectionLoaded()).isFalse();
        store.apply(UqpAnalyticConfigStore.build(rows, store.getSnapshot()), Map.of());
        assertThat(store.getSnapshot().tenantConcurrency().grants()).containsKey(new TenantAccount(trino, "alice"));

        store.reloadQuietly();
        assertThat(store.getSnapshot().tenantConcurrency().protectionLoaded()).isFalse();
        assertThat(store.getSnapshot().tenantConcurrency().protectedScopes()).containsExactly(trino);
        assertThat(store.getSnapshot().tenantConcurrency().grants()).isEmpty();

        rows.put("uqp_quota_override", List.of());
        store.apply(UqpAnalyticConfigStore.build(rows, store.getSnapshot()), Map.of());
        assertThat(store.getSnapshot().tenantConcurrency().protectionLoaded()).isTrue();
        assertThat(store.getSnapshot().tenantConcurrency().protectedScopes()).containsExactly(trino);
        assertThat(store.getSnapshot().tenantConcurrency().grants()).isEmpty();
    }

    @Test
    void badTenancyRowsAreSkippedAndReported()
    {
        // A tenant row that cannot be read leaves the tenant without quota (0: its Trino and Spark queries are refused)
        Map<String, List<Map<String, Object>>> rows = goodRows();
        rows.put("uqp_tenant", List.of(
                row("id", "public", "trino_quota", 50, "spark_quota", 20),
                row("id", "bi", "trino_quota", -1, "spark_quota", 2),
                row("id", "ops", "trino_quota", 3)));
        rows.put("uqp_tenant_member", List.of(
                row("kind", "TEAM", "value", "t1", "tenant", "bi"),
                row("kind", "PERSON", "value", "bob", "tenant", " "),
                row("kind", "PERSON", "value", "carol", "tenant", "ops")));
        LoadResult result = UqpAnalyticConfigStore.build(rows, AnalyticSnapshot.EMPTY);
        assertThat(result.failedTables()).isEmpty();
        assertThat(result.snapshot().tenants()).containsOnlyKeys("public");
        assertThat(result.snapshot().tenantMembers()).containsOnlyKeys(new TenantMember(TenantMemberKind.PERSON, "carol"));
        assertThat(result.problems()).anySatisfy(p -> assertThat(p).contains("uqp_tenant [bi]", "trino_quota must be a whole number from 0"));
        assertThat(result.problems()).anySatisfy(p -> assertThat(p).contains("uqp_tenant [ops]", "spark_quota"));
        assertThat(result.problems()).anySatisfy(p -> assertThat(p).contains("uqp_tenant_member [TEAM:t1]", "DEPT or PERSON"));
        assertThat(result.problems()).anySatisfy(p -> assertThat(p).contains("uqp_tenant_member [PERSON:bob]", "tenant is empty"));
    }

    @Test
    void eachTenantNeedsExactlyOneDefaultGroup()
    {
        // LLD 11.1: one default group per tenant, the public tenant included
        Map<String, List<Map<String, Object>>> rows = goodRows();
        rows.put("uqp_tenant", List.of(row("id", "bi", "trino_quota", 1, "spark_quota", 1), row("id", "ops", "trino_quota", 1, "spark_quota", 1)));
        rows.put("uqp_resource_group", List.of(
                row("name", "bi_b", "tenant", "bi", "is_default", 1, "trino_group", "adhoc"),
                row("name", "bi_a", "tenant", "bi", "is_default", 1, "trino_group", "adhoc"),
                row("name", "ops_etl", "tenant", "ops", "is_default", 0, "trino_group", "adhoc")));
        assertThat(UqpAnalyticConfigStore.build(rows, AnalyticSnapshot.EMPTY).problems()).containsExactlyInAnyOrder(
                "uqp_resource_group tenant bi has several default resource groups [bi_a, bi_b]; bi_a is used",
                "uqp_resource_group tenant ops has no default resource group (is_default=1); its queries that match no rule are rejected",
                "uqp_resource_group tenant public has no default resource group (is_default=1); its queries that match no rule are rejected",
                "uqp_tenant [public] is missing; its quotas count as 0, so its Trino and Spark queries are rejected");
    }

    @Test
    void theCeilingRowIsOptionalAndOnlyPositiveValuesApply()
    {
        Map<String, List<Map<String, Object>>> rows = goodRows();
        rows.put("uqp_query_ceiling", List.of());
        LoadResult none = UqpAnalyticConfigStore.build(rows, AnalyticSnapshot.EMPTY);
        assertThat(none.snapshot().queryCeiling()).isEqualTo(QueryCeiling.NONE);
        assertThat(none.problems()).containsExactly("uqp_query_ceiling has no row id=1; only the resource groups' run times apply (Spark at most 3 hours)");

        rows.put("uqp_query_ceiling", List.of(row("trino_max_run_time_sec", 0, "spark_max_run_time_sec", 7200)));
        LoadResult zero = UqpAnalyticConfigStore.build(rows, AnalyticSnapshot.EMPTY);
        assertThat(zero.snapshot().queryCeiling()).isEqualTo(new QueryCeiling(null, 7200));
        assertThat(zero.problems()).containsExactly("uqp_query_ceiling [trino_max_run_time_sec] is not a positive number of seconds (0); not applied");
    }

    @Test
    void aTenancyTableThatFailsKeepsItsPreviousContent()
    {
        AnalyticSnapshot previous = UqpAnalyticConfigStore.build(goodRows(), AnalyticSnapshot.EMPTY).snapshot();
        Map<String, List<Map<String, Object>>> rows = goodRows();
        rows.remove("uqp_tenant");
        rows.remove("uqp_tenant_member");
        rows.remove("uqp_query_ceiling");
        LoadResult result = UqpAnalyticConfigStore.build(rows, previous);
        assertThat(result.failedTables()).containsExactlyInAnyOrder("uqp_tenant", "uqp_tenant_member", "uqp_query_ceiling");
        assertThat(result.snapshot().tenants()).isEqualTo(previous.tenants());
        assertThat(result.snapshot().tenantMembers()).isEqualTo(previous.tenantMembers());
        assertThat(result.snapshot().queryCeiling()).isEqualTo(previous.queryCeiling());
    }

    @Test
    void oneReloadReadsEveryTableInOneReadOnlyTransaction()
    {
        // LLD 2.1: every table of a reload comes from one committed state of the console's changes
        Handle handle = mock(Handle.class);
        AtomicBoolean inTransaction = new AtomicBoolean();
        List<String> readInTransaction = new ArrayList<>();
        when(handle.createQuery(anyString())).thenAnswer(inv -> {
            if (inTransaction.get()) {
                readInTransaction.add(inv.getArgument(0));
            }
            if (inv.<String>getArgument(0).contains("uqp_tenant_member")) {
                throw new IllegalStateException("Table 'uqp_tenant_member' doesn't exist");
            }
            return emptyQuery();
        });
        when(handle.inTransaction(eq(TransactionIsolationLevel.REPEATABLE_READ), any())).thenAnswer(inv -> {
            inTransaction.set(true);
            try {
                return inv.<HandleCallback<?, ?>>getArgument(1).withHandle(handle);
            }
            finally {
                inTransaction.set(false);
            }
        });

        UqpAnalyticConfigStore.Fetched fetched = UqpAnalyticConfigStore.readTables(handle);
        List<String> expectedQueries = new ArrayList<>(UqpAnalyticConfigStore.QUERIES.values());
        expectedQueries.add(UqpAnalyticConfigStore.OPTIONAL_ROUTING_POLICY_QUERY);
        expectedQueries.add(UqpAnalyticConfigStore.OPTIONAL_TENANT_ALLOW_QUERY);
        expectedQueries.add(UqpAnalyticConfigStore.OPTIONAL_TENANT_QUERY_CEILING_QUERY);
        expectedQueries.add(UqpAnalyticConfigStore.OPTIONAL_TENANT_GATEWAY_QUERY);
        assertThat(readInTransaction).containsExactlyInAnyOrderElementsOf(expectedQueries);
        // A table that fails rolls back its savepoint and still lets the others load
        assertThat(fetched.errors()).containsOnlyKeys("uqp_tenant_member");
        assertThat(fetched.rows()).hasSize(UqpAnalyticConfigStore.QUERIES.size() + 3);
        verify(handle).rollbackToSavepoint("sp_uqp_tenant_member");
        InOrder order = inOrder(handle);
        order.verify(handle).setReadOnly(true);
        order.verify(handle).inTransaction(eq(TransactionIsolationLevel.REPEATABLE_READ), any());
        // The pooled connection is writable again for the token map
        order.verify(handle).setReadOnly(false);
    }

    @Test
    void retiredTablesMissingInPostgresDoNotBlockReadiness()
    {
        Handle handle = mock(Handle.class);
        when(handle.createQuery(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            if (sql.contains("uqp_adapter_group") || sql.contains("uqp_adapter_cap")
                    || sql.contains("uqp_guard_rule") || sql.contains("uqp_spark_pool")) {
                throw new IllegalStateException("missing retired table", new java.sql.SQLException("relation does not exist", "42P01"));
            }
            return emptyQuery();
        });
        when(handle.inTransaction(eq(TransactionIsolationLevel.REPEATABLE_READ), any()))
                .thenAnswer(inv -> inv.<HandleCallback<?, ?>>getArgument(1).withHandle(handle));

        UqpAnalyticConfigStore.Fetched fetched = UqpAnalyticConfigStore.readTables(handle);
        assertThat(fetched.errors()).isEmpty();
        assertThat(fetched.rows().get("uqp_adapter_group")).isEmpty();
        assertThat(fetched.rows().get("uqp_adapter_cap")).isEmpty();
        assertThat(fetched.rows().get("uqp_guard_rule")).isEmpty();
        assertThat(fetched.rows().get("uqp_spark_pool")).isEmpty();
    }

    @Test
    void theConnectionIsWritableAgainWhenTheTransactionFails()
    {
        Handle handle = mock(Handle.class);
        when(handle.inTransaction(eq(TransactionIsolationLevel.REPEATABLE_READ), any())).thenThrow(new IllegalStateException("connection lost"));
        assertThatThrownBy(() -> UqpAnalyticConfigStore.readTables(handle)).hasMessage("connection lost");
        verify(handle).setReadOnly(false);
    }

    @Test
    void aBadRowIsSkippedAndNeverFreezesTheRest()
    {
        Map<String, List<Map<String, Object>>> rows = goodRows();
        rows.put("uqp_datasource", List.of(
                row("cid", "10", "name", "trino", "engine", "TRINO", "catalogs_json", "[{\"name\":\"tpch\",\"comment\":\"extra field\"}]", "status", "ACTIVE"),
                row("cid", "11", "name", "ck", "engine", "CK", "status", "ACTIVE"),
                row("cid", "12", "name", "broken", "engine", "MYSQL", "catalogs_json", "[{\"permissionName\":\"x\"}]", "status", "ACTIVE"),
                row("cid", "13", "name", "dup", "engine", "TRINO", "catalogs_json", "[{\"name\":\"tpch\"}]", "status", "ACTIVE")));
        rows.put("uqp_adapter_group", List.of(
                row("name", "g1", "group_slug", "g1", "stateful_set", "s", "headless_service", "h", "strategy", "least-load"),
                row("name", "g2", "group_slug", "g2", "stateful_set", "s", "headless_service", "h", "strategy", "WEIGHTED"),
                row("name", "g3", "group_slug", "g3", "kind", "DB", "entry", "analytic", "stateful_set", "s", "headless_service", "h", "strategy", "random")));
        rows.put("uqp_rg_rule", List.of(
                row("id", 1L, "priority", 1, "resource_group", "rg_vip", "accounts", "[\"vip_admin\""),
                row("id", 2L, "priority", 2, "resource_group", "rg_vip", "accounts", "[null]"),
                row("id", 3L, "priority", 3, "resource_group", "rg_x", "data_roles", "[\"r1\", null, \" \"]", "time_windows", "[\"09:00-18:00\"]"),
                row("id", 4L, "priority", 4, "resource_group", "rg_y", "time_windows", "[\"nine-to-five\"]")));
        rows.put("uqp_allowed_network", List.of(row("cidr", "10.0.0.0/8"), row("cidr", "not-a-cidr")));
        rows.put("uqp_sa_token", List.of(row("jti", "j9", "revoked_at", LocalDateTime.parse("2026-12-01T00:00:00"))));

        LoadResult result = UqpAnalyticConfigStore.build(rows, AnalyticSnapshot.EMPTY);
        AnalyticSnapshot snap = result.snapshot();
        assertThat(result.failedTables()).isEmpty();
        assertThat(snap.dataSourcesByCid()).containsOnlyKeys("10", "13");
        assertThat(snap.dataSourcesByCatalog().get("tpch").cid()).isEqualTo("10");
        // Unsupported strategies are refused, not run as round robin
        assertThat(snap.adapterGroupsByName()).containsOnlyKeys("g3");
        assertThat(snap.adapterGroupsByName().get("g3").strategy()).isEqualTo(SelectionStrategy.RANDOM);
        // A rule that cannot be read is dropped, never turned into "matches everyone"
        assertThat(snap.rgRules()).hasSize(1);
        assertThat(snap.rgRules().getFirst().dataRoles()).containsExactly("r1");
        assertThat(snap.allowedNetworksAnalytic()).containsExactly("10.0.0.0/8");
        // Revocations still load while other tables carry bad rows
        assertThat(snap.revokedJtis()).containsExactly("j9");
        assertThat(result.problems()).anySatisfy(p -> assertThat(p).contains("uqp_datasource [11]", "unknown engine CK"));
        assertThat(result.problems()).anySatisfy(p -> assertThat(p).contains("catalog tpch already belongs to cid 10"));
        assertThat(result.problems()).anySatisfy(p -> assertThat(p).contains("uqp_adapter_group [g2]", "WEIGHTED"));
    }

    @Test
    void onlyAnalyticGroupsAreDiscoveredAndOnlySparkGroupsClaimPools()
    {
        Map<String, List<Map<String, Object>>> rows = goodRows();
        rows.put("uqp_adapter_group", List.of(
                groupRow("wrongentry", "spark", "SPARK", "serving"),
                groupRow("unknown", "spark", "OTHER", "analytic"),
                groupRow("db", "db", "DB", "analytic"),
                groupRow("spark", "spark", "SPARK", "analytic")));
        AnalyticSnapshot snap = UqpAnalyticConfigStore.build(rows, AnalyticSnapshot.EMPTY).snapshot();
        assertThat(snap.adapterGroupsByName()).containsOnlyKeys("db", "spark");
        assertThat(snap.adapterGroupsBySlug()).containsOnlyKeys("db", "spark");
        assertThat(snap.adapterGroupsBySparkPool().get("shared").name()).isEqualTo("spark");
    }

    private static Map<String, Object> groupRow(String name, String slug, String kind, String entry)
    {
        return row("name", name, "group_slug", slug, "kind", kind, "entry", entry, "stateful_set", name,
                "headless_service", name, "spark_pool", "shared");
    }

    @Test
    void aTableThatFailsKeepsItsPreviousContentAndBlocksReadiness()
    {
        AnalyticSnapshot previous = UqpAnalyticConfigStore.build(goodRows(), AnalyticSnapshot.EMPTY).snapshot();
        Map<String, List<Map<String, Object>>> rows = goodRows();
        rows.remove("uqp_sa_token");
        rows.put("uqp_resource_group", List.of());

        LoadResult result = UqpAnalyticConfigStore.build(rows, previous);
        assertThat(result.failedTables()).containsExactly("uqp_sa_token");
        assertThat(result.snapshot().revokedJtis()).containsExactly("j2");
        assertThat(result.snapshot().resourceGroups()).isEmpty();
        assertThat(result.problems()).anySatisfy(p -> assertThat(p).contains("no default resource group"));

        // A missing security table counts as a failed load, so a fresh pod stays not ready
        UqpAnalyticConfigStore store = new UqpAnalyticConfigStore(mock(Jdbi.class), UqpConfig.fromProperties(Map.of()));
        store.apply(UqpAnalyticConfigStore.build(rows, AnalyticSnapshot.EMPTY), Map.of("uqp_sa_token", "Table 'uqp_sa_token' doesn't exist"));
        assertThat(store.isLoaded()).isFalse();
        assertThat(store.getReloadFailures()).isEqualTo(1);
        assertThat(store.getConfigAgeSeconds()).isEqualTo(-1);
        store.apply(UqpAnalyticConfigStore.build(goodRows(), store.getSnapshot()), Map.of());
        assertThat(store.isLoaded()).isTrue();
        assertThat(store.getConfigAgeSeconds()).isBetween(0L, 1L);
    }

    @Test
    void aMissingSecurityTableKeepsTheLastGoodContent()
    {
        // A missing account, token or person-revocation table is a failed reload, never "nothing registered or revoked"
        Map<String, List<Map<String, Object>>> good = goodRows();
        good.put("uqp_person_revocation", List.of(row("account", "alice", "revoked_before", LocalDateTime.parse("2026-12-01T08:00:00"))));
        AnalyticSnapshot lastGood = UqpAnalyticConfigStore.build(good, AnalyticSnapshot.EMPTY).snapshot();
        for (String table : List.of("uqp_service_account", "uqp_sa_token", "uqp_person_revocation")) {
            Map<String, List<Map<String, Object>>> rows = new HashMap<>(good);
            rows.remove(table);
            UqpAnalyticConfigStore store = new UqpAnalyticConfigStore(mock(Jdbi.class), UqpConfig.fromProperties(Map.of()));
            store.apply(new LoadResult(lastGood, List.of(), List.of()), Map.of());
            assertThat(store.isLoaded()).isTrue();

            store.apply(UqpAnalyticConfigStore.build(rows, store.getSnapshot()), Map.of(table, "Table '" + table + "' doesn't exist"));
            AnalyticSnapshot snap = store.getSnapshot();
            assertThat(store.getReloadFailures()).as(table).isEqualTo(1);
            assertThat(snap.serviceAccounts()).as(table).containsOnlyKeys("svc_etl_orders");
            assertThat(snap.revokedJtis()).as(table).containsExactly("j2");
            assertThat(snap.tokenLevelsByJti()).as(table).containsEntry("j2", "trusted");
            assertThat(snap.personRevokedBefore()).as(table).containsOnlyKeys("alice");
        }
    }

    @Test
    void aResourceGroupWithoutTrinoGroupIsReportedAtLoad()
    {
        // Round-2 item e: no silent 'adhoc'; the group stays (its Spark and DB queries work) and the problem is logged
        Map<String, List<Map<String, Object>>> rows = goodRows();
        rows.put("uqp_resource_group", List.of(
                row("name", "rg_default", "is_default", 1, "trino_group", "adhoc"),
                row("name", "bi_default", "tenant", "bi", "is_default", 1, "trino_group", "adhoc"),
                row("name", "rg_spark_only", "is_default", 0, "trino_group", " ")));
        LoadResult result = UqpAnalyticConfigStore.build(rows, AnalyticSnapshot.EMPTY);
        assertThat(result.snapshot().resourceGroups().get("rg_spark_only").trinoGroup()).isNull();
        assertThat(result.problems()).containsExactly("uqp_resource_group [rg_spark_only] has no trino_group; its Trino queries are refused until the console sets one");
    }

    @Test
    void anEmptyNetworkTableAdmitsNobody()
    {
        // No implicit 0.0.0.0/0
        Map<String, List<Map<String, Object>>> rows = goodRows();
        rows.put("uqp_allowed_network", List.of());
        assertThat(UqpAnalyticConfigStore.build(rows, AnalyticSnapshot.EMPTY).snapshot().allowedNetworksAnalytic()).isEmpty();
    }

    @Test
    void timestampsAreUtcWallClockWhateverTheJvmZone()
    {
        TimeZone original = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"));
            Map<String, List<Map<String, Object>>> rows = goodRows();
            rows.put("uqp_person_revocation", List.of(row("account", "alice", "revoked_before", Timestamp.valueOf(LocalDateTime.parse("2026-12-01T08:00:00")))));
            assertThat(UqpAnalyticConfigStore.build(rows, AnalyticSnapshot.EMPTY).snapshot().personRevokedBefore())
                    .containsEntry("alice", Instant.parse("2026-12-01T08:00:00Z"));
        }
        finally {
            TimeZone.setDefault(original);
        }
    }

    @Test
    void loadsOwnerTenantAndOptionalTenantAllowLists()
    {
        Map<String, List<Map<String, Object>>> rows = goodRows();
        rows.put("uqp_adapter_group", List.of(row(
                "name", "db-bi-dedicated",
                "group_slug", "dbbi1",
                "kind", "DB",
                "entry", "analytic",
                "stateful_set", "uqp-db-adapter-bi",
                "headless_service", "uqp-db-adapter-bi.uqp.svc.cluster.local",
                "port", 8080,
                "strategy", "ROUND_ROBIN",
                "owner_tenant", "bi")));
        rows.put(UqpAnalyticConfigStore.OPTIONAL_TENANT_ALLOW_TABLE, List.of(
                row("tenant", "bi", "kind", "TRINO", "target", "bi_trino"),
                row("tenant", "bi", "kind", "SPARK", "target", "pool-bi")));
        rows.put(UqpAnalyticConfigStore.OPTIONAL_TENANT_QUERY_CEILING_TABLE, List.of(
                row("tenant", "bi", "trino_max_run_time_sec", 7200, "spark_max_run_time_sec", null)));
        rows.put("uqp_guard_rule", List.of(
                row("tenant", "*", "data_source", "48", "workload", "ADHOC", "max_run_time_sec", 60, "max_rows", 50_000L, "max_bytes", 52_428_800L, "max_concurrency_per_instance", 8),
                row("tenant", "bi", "data_source", "48", "workload", "ADHOC", "max_run_time_sec", 120, "max_rows", 100_000L, "max_bytes", 104_857_600L, "max_concurrency_per_instance", 4)));
        AnalyticSnapshot snap = UqpAnalyticConfigStore.build(rows, AnalyticSnapshot.EMPTY).snapshot();
        assertThat(snap.adapterGroupsByName().get("db-bi-dedicated").ownerTenant()).isEqualTo("bi");
        assertThat(snap.tenantAllowedTrinoGroups()).containsEntry("bi", Set.of("bi_trino"));
        assertThat(snap.tenantAllowedSparkPools()).containsEntry("bi", Set.of("pool-bi"));
        assertThat(snap.tenantQueryCeilings()).containsEntry("bi", new UqpModels.QueryCeiling(7200, null));
        assertThat(snap.guardRules()).containsExactly(
                new GuardRuleMeta("*", "48", "ADHOC", 60, 50_000L, 52_428_800L, 8),
                new GuardRuleMeta("bi", "48", "ADHOC", 120, 100_000L, 104_857_600L, 4));
    }

    @Test
    void routingPolicyValidatesExternalUrlSyntaxAndScheme()
    {
        for (String badUrl : List.of("ftp://router.internal/route", "not a url", "http://", "javascript:alert(1)", "/relative/path")) {
            Map<String, List<Map<String, Object>>> rows = goodRows();
            rows.put(UqpAnalyticConfigStore.OPTIONAL_ROUTING_POLICY_TABLE, List.of(row(
                    "mode", "ACTIVE",
                    "canary_percent", 100,
                    "external_url", badUrl,
                    "timeout_ms", 150)));
            LoadResult result = UqpAnalyticConfigStore.build(rows, AnalyticSnapshot.EMPTY);
            assertThat(result.snapshot().trinoRoutingPolicy().mode()).as(badUrl).isEqualTo(TrinoRoutingSelectorMode.OFF);
            assertThat(result.problems()).as(badUrl).anySatisfy(p -> assertThat(p).contains(UqpAnalyticConfigStore.OPTIONAL_ROUTING_POLICY_TABLE, "invalid external_url"));
        }

        Map<String, List<Map<String, Object>>> validRows = goodRows();
        validRows.put(UqpAnalyticConfigStore.OPTIONAL_ROUTING_POLICY_TABLE, List.of(row(
                "mode", "ACTIVE",
                "canary_percent", 50,
                "external_url", "https://router.internal:8443/v1/route",
                "timeout_ms", 200)));
        LoadResult valid = UqpAnalyticConfigStore.build(validRows, AnalyticSnapshot.EMPTY);
        assertThat(valid.problems()).isEmpty();
        assertThat(valid.snapshot().trinoRoutingPolicy().mode()).isEqualTo(TrinoRoutingSelectorMode.ACTIVE);
        assertThat(valid.snapshot().trinoRoutingPolicy().externalUrl()).isEqualTo("https://router.internal:8443/v1/route");
    }

    @Test
    void loadsPerEngineConcurrencyColumnsAndHandlesUnmigratedRows()
    {
        Map<String, List<Map<String, Object>>> rows = goodRows();
        LocalDateTime end = LocalDateTime.parse("2027-01-05T12:00:00");
        rows.put("uqp_resource_group", List.of(
                row("name", "rg_default", "tenant", "public", "is_default", 1, "max_concurrency", 10, "max_concurrency_per_account", 3,
                        "trino_group", "adhoc",
                        "trino_max_concurrency", 25, "trino_max_concurrency_per_account", 6,
                        "spark_max_concurrency", 8, "spark_max_concurrency_per_account", 2,
                        "db_max_concurrency", 40, "db_max_concurrency_per_account", 10),
                row("name", "bi_default", "tenant", "bi", "is_default", 1, "max_concurrency", 12, "max_concurrency_per_account", 4,
                        "trino_group", "adhoc")));
        rows.put("uqp_quota_override", List.of(
                row("resource_group", "rg_default", "account", "alice", "expires_at", end,
                        "trino_max_concurrency", 30, "trino_max_concurrency_per_account", 9,
                        "spark_max_concurrency", 12, "spark_max_concurrency_per_account", 4,
                        "db_max_concurrency", 50, "db_max_concurrency_per_account", 15),
                row("resource_group", "bi_default", "max_concurrency", 20, "expires_at", end)));

        LoadResult result = UqpAnalyticConfigStore.build(rows, AnalyticSnapshot.EMPTY);
        assertThat(result.problems()).isEmpty();
        UqpModels.ResourceGroupMeta migrated = result.snapshot().resourceGroups().get("rg_default");
        assertThat(migrated.trinoMaxConcurrency()).isEqualTo(25);
        assertThat(migrated.trinoMaxConcurrencyPerAccount()).isEqualTo(6);
        assertThat(migrated.sparkMaxConcurrency()).isEqualTo(8);
        assertThat(migrated.sparkMaxConcurrencyPerAccount()).isEqualTo(2);
        assertThat(migrated.dbMaxConcurrency()).isEqualTo(40);
        assertThat(migrated.dbMaxConcurrencyPerAccount()).isEqualTo(10);

        UqpModels.ResourceGroupMeta unmigrated = result.snapshot().resourceGroups().get("bi_default");
        assertThat(unmigrated.trinoMaxConcurrency()).isNull();
        assertThat(unmigrated.maxConcurrencyFor("trino")).isEqualTo(12);
        assertThat(unmigrated.maxConcurrencyFor("spark")).isEqualTo(12);
        assertThat(unmigrated.maxConcurrencyFor("db")).isEqualTo(12);
        assertThat(unmigrated.maxConcurrencyPerAccountFor("db")).isEqualTo(4);

        assertThat(result.snapshot().quotaOverrides()).hasSize(2);
        UqpModels.QuotaOverrideMeta engineOverride = result.snapshot().quotaOverrides().getFirst();
        assertThat(engineOverride.trinoMaxConcurrency()).isEqualTo(30);
        assertThat(engineOverride.trinoMaxConcurrencyPerAccount()).isEqualTo(9);
        assertThat(engineOverride.sparkMaxConcurrency()).isEqualTo(12);
        assertThat(engineOverride.sparkMaxConcurrencyPerAccount()).isEqualTo(4);
        assertThat(engineOverride.dbMaxConcurrency()).isEqualTo(50);
        assertThat(engineOverride.dbMaxConcurrencyPerAccount()).isEqualTo(15);

        UqpModels.QuotaOverrideMeta legacyOverride = result.snapshot().quotaOverrides().get(1);
        assertThat(legacyOverride.maxConcurrency()).isEqualTo(20);
        assertThat(legacyOverride.trinoMaxConcurrency()).isNull();
        assertThat(legacyOverride.sparkMaxConcurrency()).isNull();
        assertThat(legacyOverride.dbMaxConcurrency()).isNull();
    }

    @Test
    void loadsDedicatedAnalyticGatewaysIgnoresServingSkipsBadRowsAndFallsBackWhenTableMissing()
    {
        Map<String, List<Map<String, Object>>> rows = goodRows();
        rows.put(UqpAnalyticConfigStore.OPTIONAL_TENANT_GATEWAY_TABLE, List.of(
                row("tenant", "bi", "mode", "analytic", "gateway_name", "uqp-gateway-analytic-bi", "endpoint_url", "https://trino-bi.uqp.local:8443"),
                row("tenant", "risk", "mode", "ANALYTIC", "gateway_name", null, "endpoint_url", "https://trino-risk.uqp.local:8443"),
                row("tenant", "bi", "mode", "serving", "gateway_name", "uqp-gateway-serving-bi", "endpoint_url", "https://serving-bi.uqp.local:8443"),
                row("tenant", "ops", "mode", "SERVING", "gateway_name", "uqp-gateway-serving-ops", "endpoint_url", "https://serving-ops.uqp.local:8443")));
        LoadResult loaded = UqpAnalyticConfigStore.build(rows, AnalyticSnapshot.EMPTY);
        assertThat(loaded.failedTables()).isEmpty();
        assertThat(loaded.problems()).isEmpty();
        assertThat(loaded.snapshot().dedicatedAnalyticGateways()).containsOnly(
                entry("bi", new TenantGatewayMeta("bi", "analytic", "uqp-gateway-analytic-bi", "https://trino-bi.uqp.local:8443")),
                entry("risk", new TenantGatewayMeta("risk", "analytic", "", "https://trino-risk.uqp.local:8443")));

        // withTenantConcurrency preserves dedicatedAnalyticGateways
        AnalyticSnapshot updatedPolicy = loaded.snapshot().withTenantConcurrency(UqpModels.TenantConcurrencyPolicy.EMPTY);
        assertThat(updatedPolicy.dedicatedAnalyticGateways()).isEqualTo(loaded.snapshot().dedicatedAnalyticGateways());

        // Missing optional table keeps previous snapshot's dedicatedAnalyticGateways without failing reload
        Map<String, List<Map<String, Object>>> missingTable = goodRows();
        LoadResult fallback = UqpAnalyticConfigStore.build(missingTable, loaded.snapshot());
        assertThat(fallback.failedTables()).isEmpty();
        assertThat(fallback.problems()).isEmpty();
        assertThat(fallback.snapshot().dedicatedAnalyticGateways()).isEqualTo(loaded.snapshot().dedicatedAnalyticGateways());

        // Malformed analytic rows are skipped and reported; valid rows still load
        Map<String, List<Map<String, Object>>> withBadRows = goodRows();
        withBadRows.put(UqpAnalyticConfigStore.OPTIONAL_TENANT_GATEWAY_TABLE, List.of(
                row("tenant", "bi", "mode", "analytic", "gateway_name", "gw-bi", "endpoint_url", "https://trino-bi.uqp.local:8443"),
                row("tenant", " ", "mode", "analytic", "gateway_name", "gw-empty", "endpoint_url", "https://bad.local:8443"),
                row("tenant", "broken", "mode", "analytic", "gateway_name", "gw-no-url", "endpoint_url", " "),
                row("tenant", "weird", "mode", "hybrid", "gateway_name", "gw-hybrid", "endpoint_url", "https://hybrid.local:8443")));
        LoadResult partial = UqpAnalyticConfigStore.build(withBadRows, AnalyticSnapshot.EMPTY);
        assertThat(partial.failedTables()).isEmpty();
        assertThat(partial.snapshot().dedicatedAnalyticGateways()).containsOnlyKeys("bi");
        assertThat(partial.problems()).hasSize(3)
                .anyMatch(p -> p.contains("uqp_tenant_gateway") && p.contains("tenant is empty"))
                .anyMatch(p -> p.contains("uqp_tenant_gateway [broken]") && p.contains("endpoint_url is empty"))
                .anyMatch(p -> p.contains("uqp_tenant_gateway [weird]") && p.contains("invalid mode"));
    }

    // A query that returns no rows: createQuery(sql).setQueryTimeout(..).mapToMap().list()
    @SuppressWarnings("unchecked")
    private static Query emptyQuery()
    {
        Query query = mock(Query.class);
        ResultIterable<Map<String, Object>> rows = mock(ResultIterable.class);
        when(query.setQueryTimeout(anyInt())).thenReturn(query);
        when(query.mapToMap()).thenReturn(rows);
        when(rows.list()).thenReturn(List.of());
        return query;
    }

    private static Map<String, Object> row(Object... keyValues)
    {
        Map<String, Object> row = new HashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            row.put((String) keyValues[i], keyValues[i + 1]);
        }
        return row;
    }
}
