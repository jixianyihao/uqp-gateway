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

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.airlift.log.Logger;
import io.trino.gateway.uqp.auth.CidrMatcher;
import io.trino.gateway.uqp.config.UqpConfig.TrinoRoutingSelectorMode;
import io.trino.gateway.uqp.config.UqpModels.AdapterGroupMeta;
import io.trino.gateway.uqp.config.UqpModels.AnalyticSnapshot;
import io.trino.gateway.uqp.config.UqpModels.CatalogMeta;
import io.trino.gateway.uqp.config.UqpModels.ConcurrencyGrant;
import io.trino.gateway.uqp.config.UqpModels.DataSourceMeta;
import io.trino.gateway.uqp.config.UqpModels.EngineType;
import io.trino.gateway.uqp.config.UqpModels.GuardRuleMeta;
import io.trino.gateway.uqp.config.UqpModels.QueryCeiling;
import io.trino.gateway.uqp.config.UqpModels.QuotaOverrideMeta;
import io.trino.gateway.uqp.config.UqpModels.ResourceGroupMeta;
import io.trino.gateway.uqp.config.UqpModels.RgRuleMeta;
import io.trino.gateway.uqp.config.UqpModels.SelectionStrategy;
import io.trino.gateway.uqp.config.UqpModels.ServiceAccountMeta;
import io.trino.gateway.uqp.config.UqpModels.TenantAccount;
import io.trino.gateway.uqp.config.UqpModels.TenantConcurrencyPolicy;
import io.trino.gateway.uqp.config.UqpModels.TenantEngine;
import io.trino.gateway.uqp.config.UqpModels.TenantGatewayMeta;
import io.trino.gateway.uqp.config.UqpModels.TenantMember;
import io.trino.gateway.uqp.config.UqpModels.TenantMemberKind;
import io.trino.gateway.uqp.config.UqpModels.TenantMeta;
import io.trino.gateway.uqp.config.UqpModels.TrinoRoutingPolicyMeta;
import io.trino.gateway.uqp.spi.UqpSpis.DataSourceCatalog;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;
import org.jdbi.v3.core.transaction.TransactionIsolationLevel;
import org.weakref.jmx.MBeanExport;
import org.weakref.jmx.MBeanExporter;
import org.weakref.jmx.Managed;

import java.net.URI;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;

import static java.util.Objects.requireNonNull;

/**
 * Periodically loads active governance and non-secret datasource metadata from the config DB
 * for analytic gateway instances. Never reads {@code uqp_datasource_secret}.
 * <p>
 * One reload reads every table in one read-only transaction, so the snapshot is one committed state of the console's
 * changes (a tenant and its default group, a group moved with its rules). Each table is still loaded on its own: a
 * table whose query fails keeps its previous content, and a row that cannot be parsed is skipped and counted, so one
 * bad row or table never freezes revocations or the rest of the config. The store is ready once every table has
 * loaded in the same reload.
 */
public class UqpAnalyticConfigStore
        implements DataSourceCatalog
{
    private static final Logger log = Logger.get(UqpAnalyticConfigStore.class);
    private static final ObjectMapper MAPPER = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    private static final int QUERY_TIMEOUT_SECONDS = 10;

    // The console creates every table; a missing one is a failed load of that table, never "no rows".
    // uqp_tenant_allow is not read: the console checks the allow-list when it saves (LLD 11.2).
    static final Map<String, String> QUERIES;

    static {
        Map<String, String> queries = new LinkedHashMap<>();
        queries.put("uqp_datasource", "SELECT cid, name, engine, catalogs_json, adapter_group_analytic, adapter_group_serving, trino_cluster_serving, status FROM uqp_datasource ORDER BY cid");
        queries.put("uqp_adapter_group", "SELECT * FROM uqp_adapter_group ORDER BY name");
        queries.put("uqp_service_account", "SELECT account, tenant, owner_type, owner_id, dept_id, dept_path, workload, status FROM uqp_service_account");
        queries.put("uqp_sa_token", "SELECT jti, level, revoked_at FROM uqp_sa_token");
        queries.put("uqp_person_revocation", "SELECT account, revoked_before FROM uqp_person_revocation");
        queries.put("uqp_tenant", "SELECT * FROM uqp_tenant");
        queries.put("uqp_tenant_member", "SELECT kind, value, tenant FROM uqp_tenant_member");
        queries.put("uqp_resource_group", "SELECT * FROM uqp_resource_group ORDER BY name");
        queries.put("uqp_rg_rule", "SELECT * FROM uqp_rg_rule ORDER BY priority ASC, id ASC");
        queries.put("uqp_quota_override", "SELECT * FROM uqp_quota_override WHERE expires_at > (CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC') ORDER BY id");
        queries.put("uqp_tenant_quota_protection", "SELECT tenant, engine FROM uqp_tenant_quota_protection");
        queries.put("uqp_query_ceiling", "SELECT trino_max_run_time_sec, spark_max_run_time_sec FROM uqp_query_ceiling WHERE id = 1");
        queries.put("uqp_spark_pool", "SELECT name, max_concurrency FROM uqp_spark_pool");
        queries.put("uqp_adapter_cap", "SELECT adapter_group, data_source, max_concurrency_per_instance FROM uqp_adapter_cap");
        queries.put("uqp_guard_rule", "SELECT * FROM uqp_guard_rule");
        queries.put("uqp_allowed_network", "SELECT cidr FROM uqp_allowed_network WHERE entry = 'analytic' ORDER BY cidr");
        QUERIES = Map.copyOf(queries);
    }

    /**
     * A built snapshot, the tables that failed to load (they kept their previous content) and the problems found:
     * skipped rows and inconsistent settings.
     */
    record LoadResult(AnalyticSnapshot snapshot, List<String> failedTables, List<String> problems) {}

    // Rows per table, and the error of each table whose query failed
    record Fetched(Map<String, List<Map<String, Object>>> rows, Map<String, String> errors) {}

    private final Jdbi jdbi;
    private final UqpConfig config;
    private final AtomicReference<AnalyticSnapshot> snapshotRef = new AtomicReference<>(AnalyticSnapshot.EMPTY);
    private final AtomicBoolean loadedOnce = new AtomicBoolean(false);
    private final AtomicLong lastLoadedEpochSec = new AtomicLong(0);
    private final AtomicLong reloadFailures = new AtomicLong();
    private final AtomicLong consecutiveFailures = new AtomicLong();
    private final AtomicLong problemCount = new AtomicLong();
    private final AtomicReference<Set<String>> reportedProblems = new AtomicReference<>(Set.of());
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "uqp-analytic-config-reload");
        t.setDaemon(true);
        return t;
    });
    private volatile MBeanExport mbeanExport;

    public UqpAnalyticConfigStore(Jdbi jdbi, UqpConfig config)
    {
        this.jdbi = requireNonNull(jdbi, "jdbi is null");
        this.config = requireNonNull(config, "config is null");
    }

    @PostConstruct
    public void start()
    {
        reloadQuietly();
        long periodSec = Math.max(5L, config.configReloadInterval().toSeconds());
        var _ = scheduler.scheduleWithFixedDelay(this::reloadQuietly, periodSec, periodSec, TimeUnit.SECONDS);
        try {
            // LLD 9.1: uqp_config_age_seconds and the reload failures, scraped through JMX
            mbeanExport = MBeanExporter.withPlatformMBeanServer().exportWithGeneratedName(this);
        }
        catch (RuntimeException e) {
            log.warn(e, "Could not export UQP config store metrics");
        }
    }

    @PreDestroy
    public void stop()
    {
        scheduler.shutdownNow();
        MBeanExport export = mbeanExport;
        if (export != null) {
            export.unexport();
        }
    }

    public AnalyticSnapshot getSnapshot()
    {
        return snapshotRef.get();
    }

    public boolean isLoaded()
    {
        return loadedOnce.get();
    }

    /**
     * Seconds since every table last loaded, or -1 before the first full load.
     */
    @Managed
    public long getConfigAgeSeconds()
    {
        long ts = lastLoadedEpochSec.get();
        return ts == 0 ? -1 : Math.max(0, Instant.now().getEpochSecond() - ts);
    }

    /**
     * Reloads in which at least one table failed to load.
     */
    @Managed
    public long getReloadFailures()
    {
        return reloadFailures.get();
    }

    /**
     * Problems found in the last reload: skipped rows and inconsistent settings.
     */
    @Managed
    public long getConfigProblems()
    {
        return problemCount.get();
    }

    public Jdbi getJdbi()
    {
        return jdbi;
    }

    @Override
    public Map<String, DataSourceMeta> loadDataSources()
    {
        return snapshotRef.get().dataSourcesByCid();
    }

    public void reloadQuietly()
    {
        try {
            Fetched fetched = jdbi.withHandle(UqpAnalyticConfigStore::readTables);
            apply(build(fetched.rows(), snapshotRef.get()), fetched.errors());
        }
        catch (Throwable e) {
            // Catch everything: an escaped Error would silently cancel the reload schedule
            snapshotRef.updateAndGet(previous -> previous.withTenantConcurrency(
                    new TenantConcurrencyPolicy(Map.of(), previous.tenantConcurrency().protectedScopes(), false)));
            reloadFailures.incrementAndGet();
            if (consecutiveFailures.getAndIncrement() % 30 == 0) {
                log.warn(e, "Failed reloading UQP analytic config; tenant concurrency grants are unavailable until the next successful read");
            }
        }
    }

    void apply(LoadResult result, Map<String, String> loadErrors)
    {
        snapshotRef.set(result.snapshot());
        problemCount.set(result.problems().size());
        Set<String> problems = new HashSet<>(result.problems());
        result.failedTables().forEach(table -> problems.add(table + " load failed: " + loadErrors.getOrDefault(table, "unknown error")));
        Set<String> previous = reportedProblems.getAndSet(Set.copyOf(problems));
        // Each problem is logged when it appears, not on every reload
        problems.stream().filter(p -> !previous.contains(p)).sorted()
                .forEach(p -> log.warn("UQP analytic config: %s", p));
        if (result.failedTables().isEmpty()) {
            consecutiveFailures.set(0);
            loadedOnce.set(true);
            lastLoadedEpochSec.set(Instant.now().getEpochSecond());
        }
        else {
            reloadFailures.incrementAndGet();
        }
    }

    /**
     * Reads every table in one read-only transaction (LLD 2.1). REPEATABLE READ is asked for explicitly: in PostgreSQL
     * every plain SELECT of such a transaction reads the snapshot taken by its first one. Each table query runs inside
     * its own savepoint so a failed SELECT rolls back only its savepoint without aborting the transaction for the rest.
     */
    static Fetched readTables(Handle handle)
    {
        handle.setReadOnly(true);
        try {
            return handle.inTransaction(TransactionIsolationLevel.REPEATABLE_READ, UqpAnalyticConfigStore::queryTables);
        }
        finally {
            // The connection goes back to the pool that the token-map writes share
            handle.setReadOnly(false);
        }
    }

    static final String OPTIONAL_ROUTING_POLICY_TABLE = "uqp_trino_routing_policy";
    static final String OPTIONAL_ROUTING_POLICY_QUERY = "SELECT mode, canary_percent, external_url, timeout_ms, updated_by FROM uqp_trino_routing_policy WHERE id = 1";
    static final String OPTIONAL_TENANT_ALLOW_TABLE = "uqp_tenant_allow";
    static final String OPTIONAL_TENANT_ALLOW_QUERY = "SELECT tenant, kind, target FROM uqp_tenant_allow";
    static final String OPTIONAL_TENANT_QUERY_CEILING_TABLE = "uqp_tenant_query_ceiling";
    static final String OPTIONAL_TENANT_QUERY_CEILING_QUERY = "SELECT tenant, trino_max_run_time_sec, spark_max_run_time_sec FROM uqp_tenant_query_ceiling";
    static final String OPTIONAL_TENANT_GATEWAY_TABLE = "uqp_tenant_gateway";
    static final String OPTIONAL_TENANT_GATEWAY_QUERY = "SELECT tenant, mode, gateway_name, endpoint_url FROM uqp_tenant_gateway";
    /** Retired All-in-Trino tables: still read when present, but a missing table (SQLState 42P01) does not block readiness. */
    static final Set<String> RETIRED_OPTIONAL_TABLES = Set.of(
            "uqp_adapter_group",
            "uqp_adapter_cap",
            "uqp_guard_rule",
            "uqp_spark_pool");

    // Per table: its rows, or no entry and an error when the query failed (missing table, timeout, SQL error)
    private static Fetched queryTables(Handle handle)
    {
        Map<String, List<Map<String, Object>>> rows = new HashMap<>();
        Map<String, String> errors = new HashMap<>();
        for (Map.Entry<String, String> query : QUERIES.entrySet()) {
            queryOptionalOrRequired(handle, query.getKey(), query.getValue(), rows, errors, true);
        }
        // Optional hot-reloaded Trino routing policy table (present once Console V5 migration has run)
        queryOptionalOrRequired(handle, OPTIONAL_ROUTING_POLICY_TABLE, OPTIONAL_ROUTING_POLICY_QUERY, rows, errors, false);
        // Optional tenant allow-list enforced at runtime when present
        queryOptionalOrRequired(handle, OPTIONAL_TENANT_ALLOW_TABLE, OPTIONAL_TENANT_ALLOW_QUERY, rows, errors, false);
        // Optional tenant-level query runtime ceilings (present once Console V7 migration has run)
        queryOptionalOrRequired(handle, OPTIONAL_TENANT_QUERY_CEILING_TABLE, OPTIONAL_TENANT_QUERY_CEILING_QUERY, rows, errors, false);
        // Optional per-tenant dedicated gateway registry (present once Console migration has run)
        queryOptionalOrRequired(handle, OPTIONAL_TENANT_GATEWAY_TABLE, OPTIONAL_TENANT_GATEWAY_QUERY, rows, errors, false);
        return new Fetched(rows, errors);
    }

    private static boolean isUndefinedTableError(Throwable e)
    {
        for (Throwable cur = e; cur != null; cur = cur.getCause()) {
            if (cur instanceof java.sql.SQLException sqlEx && "42P01".equals(sqlEx.getSQLState())) {
                return true;
            }
        }
        return false;
    }

    private static void queryOptionalOrRequired(
            Handle handle,
            String table,
            String sql,
            Map<String, List<Map<String, Object>>> rows,
            Map<String, String> errors,
            boolean recordError)
    {
        String sp = "sp_" + table;
        handle.savepoint(sp);
        try {
            rows.put(table, handle.createQuery(sql)
                    .setQueryTimeout(QUERY_TIMEOUT_SECONDS)
                    .mapToMap()
                    .list());
            handle.releaseSavepoint(sp);
        }
        catch (RuntimeException e) {
            if (RETIRED_OPTIONAL_TABLES.contains(table) && isUndefinedTableError(e)) {
                rows.put(table, List.of());
            }
            else if (recordError) {
                errors.put(table, String.valueOf(e.getMessage()));
            }
            try {
                handle.rollbackToSavepoint(sp);
                handle.releaseSavepoint(sp);
            }
            catch (RuntimeException ignored) {
                // Connection lost or non-transactional mock
            }
        }
    }

    /**
     * Builds a snapshot from table rows. A table without rows in {@code rowsByTable} failed to load and keeps its
     * content from {@code previous}; a row that cannot be parsed is skipped.
     */
    static LoadResult build(Map<String, List<Map<String, Object>>> rowsByTable, AnalyticSnapshot previous)
    {
        Builder b = new Builder(rowsByTable);

        record DataSources(Map<String, DataSourceMeta> byCid, Map<String, DataSourceMeta> byCatalog) {}
        DataSources ds = b.table("uqp_datasource", rows -> {
            Map<String, DataSourceMeta> byCid = new LinkedHashMap<>();
            Map<String, DataSourceMeta> byCatalog = new HashMap<>();
            for (Map<String, Object> row : rows) {
                b.row("uqp_datasource", row.get("cid"), () -> {
                    DataSourceMeta meta = dataSource(row);
                    if (byCid.putIfAbsent(meta.cid(), meta) != null) {
                        throw new IllegalArgumentException("duplicate cid");
                    }
                    // Historical registrations remain addressable by id but own no Trino catalog names.
                    if (meta.engine() != EngineType.TRINO) {
                        return;
                    }
                    for (CatalogMeta c : meta.catalogs()) {
                        DataSourceMeta owner = byCatalog.putIfAbsent(c.name().toLowerCase(Locale.ENGLISH), meta);
                        if (owner != null) {
                            // Rows load in cid order, so the lowest cid keeps the name
                            b.problem("uqp_datasource", meta.cid(), "catalog " + c.name() + " already belongs to cid " + owner.cid() + "; ignored here");
                        }
                    }
                });
            }
            return new DataSources(Map.copyOf(byCid), Map.copyOf(byCatalog));
        }, () -> new DataSources(previous.dataSourcesByCid(), previous.dataSourcesByCatalog()));

        record AdapterGroups(Map<String, AdapterGroupMeta> byName, Map<String, AdapterGroupMeta> bySlug, Map<String, AdapterGroupMeta> byPool) {}
        AdapterGroups ag = b.table("uqp_adapter_group", rows -> {
            Map<String, AdapterGroupMeta> byName = new HashMap<>();
            Map<String, AdapterGroupMeta> bySlug = new HashMap<>();
            Map<String, AdapterGroupMeta> byPool = new HashMap<>();
            for (Map<String, Object> row : rows) {
                b.row("uqp_adapter_group", row.get("name"), () -> {
                    AdapterGroupMeta group = adapterGroup(row);
                    if ("serving".equalsIgnoreCase(group.entry())) {
                        return;
                    }
                    if (!group.servesEntry("analytic")) {
                        throw new IllegalArgumentException("invalid adapter entry or kind");
                    }
                    if (bySlug.containsKey(group.groupSlug())) {
                        throw new IllegalArgumentException("duplicate group_slug " + group.groupSlug());
                    }
                    byName.put(group.name(), group);
                    bySlug.put(group.groupSlug(), group);
                    if (group.sparkPool() != null && group.supports(EngineType.SPARK)) {
                        byPool.putIfAbsent(group.sparkPool(), group);
                    }
                });
            }
            return new AdapterGroups(Map.copyOf(byName), Map.copyOf(bySlug), Map.copyOf(byPool));
        }, () -> new AdapterGroups(previous.adapterGroupsByName(), previous.adapterGroupsBySlug(), previous.adapterGroupsBySparkPool()));

        Map<String, ServiceAccountMeta> serviceAccounts = b.table("uqp_service_account", rows -> {
            Map<String, ServiceAccountMeta> out = new HashMap<>();
            for (Map<String, Object> row : rows) {
                b.row("uqp_service_account", row.get("account"), () -> {
                    String account = required(row, "account");
                    out.put(account, new ServiceAccountMeta(
                            account,
                            tenantColumn(row),
                            str(row.get("owner_type")),
                            str(row.get("owner_id")),
                            str(row.get("dept_id")),
                            stringList(row.get("dept_path"), Function.identity()),
                            str(row.get("workload")).toUpperCase(Locale.ENGLISH),
                            "ACTIVE".equalsIgnoreCase(str(row.get("status")))));
                });
            }
            return Map.copyOf(out);
        }, previous::serviceAccounts);

        record Tokens(Set<String> revoked, Map<String, String> levels) {}
        Tokens tokens = b.table("uqp_sa_token", rows -> {
            Set<String> revoked = new HashSet<>();
            Map<String, String> levels = new HashMap<>();
            for (Map<String, Object> row : rows) {
                b.row("uqp_sa_token", row.get("jti"), () -> {
                    String jti = required(row, "jti");
                    String level = str(row.get("level"));
                    levels.put(jti, level.isEmpty() ? "standard" : level);
                    if (row.get("revoked_at") != null) {
                        revoked.add(jti);
                    }
                });
            }
            return new Tokens(Set.copyOf(revoked), Map.copyOf(levels));
        }, () -> new Tokens(previous.revokedJtis(), previous.tokenLevelsByJti()));

        Map<String, Instant> personRevokedBefore = b.table("uqp_person_revocation", rows -> {
            Map<String, Instant> out = new HashMap<>();
            for (Map<String, Object> row : rows) {
                b.row("uqp_person_revocation", row.get("account"), () -> {
                    Instant before = toInstant(row.get("revoked_before"));
                    if (before == null) {
                        throw new IllegalArgumentException("revoked_before is not a timestamp");
                    }
                    out.put(required(row, "account"), before);
                });
            }
            return Map.copyOf(out);
        }, previous::personRevokedBefore);

        Map<String, TenantMeta> tenants = b.table("uqp_tenant", rows -> {
            Map<String, TenantMeta> out = new HashMap<>();
            for (Map<String, Object> row : rows) {
                // A tenant whose row cannot be read has no quota, so its Trino and Spark queries are refused
                b.row("uqp_tenant", row.get("id"), () -> {
                    String id = required(row, "id");
                    String vipTier = str(row.get("vip_tier")).toUpperCase(Locale.ENGLISH);
                    if (vipTier.isEmpty() || !Set.of("NONE", "P0", "P1", "P2").contains(vipTier)) {
                        vipTier = "NONE";
                    }
                    out.put(id, new TenantMeta(id, quota(row, "trino_quota"), quota(row, "spark_quota"), vipTier));
                });
            }
            return Map.copyOf(out);
        }, previous::tenants);

        Map<TenantMember, String> tenantMembers = b.table("uqp_tenant_member", rows -> {
            Map<TenantMember, String> out = new HashMap<>();
            for (Map<String, Object> row : rows) {
                b.row("uqp_tenant_member", row.get("kind") + ":" + row.get("value"), () ->
                        out.put(new TenantMember(memberKind(required(row, "kind")), required(row, "value")), required(row, "tenant")));
            }
            return Map.copyOf(out);
        }, previous::tenantMembers);

        Map<String, ResourceGroupMeta> resourceGroups = b.table("uqp_resource_group", rows -> {
            Map<String, ResourceGroupMeta> out = new LinkedHashMap<>();
            for (Map<String, Object> row : rows) {
                b.row("uqp_resource_group", row.get("name"), () -> {
                    String name = required(row, "name");
                    out.put(name, new ResourceGroupMeta(
                            name,
                            tenantColumn(row),
                            toInt(row.get("is_default"), 0) == 1,
                            toInt(row.get("max_concurrency"), 0),
                            toInt(row.get("max_concurrency_per_account"), 0),
                            secToMs(row.get("cpu_1d_sec")),
                            secToMs(row.get("cpu_7d_sec")),
                            secToMs(row.get("account_cpu_1d_sec")),
                            secToMs(row.get("account_cpu_7d_sec")),
                            secToMs(row.get("spark_1d_sec")),
                            secToMs(row.get("spark_7d_sec")),
                            secToMs(row.get("account_spark_1d_sec")),
                            secToMs(row.get("account_spark_7d_sec")),
                            toIntObj(row.get("trino_max_run_time_sec")),
                            toIntObj(row.get("trino_max_cpu_time_sec")),
                            toLongObj(row.get("trino_max_scan_bytes")),
                            toLongObj(row.get("trino_max_memory_bytes")),
                            toIntObj(row.get("spark_max_run_time_sec")),
                            strOrNull(row.get("trino_group")),
                            strOrNull(row.get("spark_pool")),
                            toIntObj(row.get("trino_max_concurrency")),
                            toIntObj(row.get("trino_max_concurrency_per_account")),
                            toIntObj(row.get("spark_max_concurrency")),
                            toIntObj(row.get("spark_max_concurrency_per_account")),
                            toIntObj(row.get("db_max_concurrency")),
                            toIntObj(row.get("db_max_concurrency_per_account"))));
                });
            }
            // Every group names a Trino forwarding group (LLD 11.1), with no gateway-side default: a group without one
            // has its Trino queries refused with TARGET_NOT_CONFIGURED
            out.values().stream()
                    .filter(rg -> rg.trinoGroup() == null)
                    .forEach(rg -> b.problem("uqp_resource_group", rg.name(), "has no trino_group; its Trino queries are refused until the console sets one"));
            return Map.copyOf(out);
        }, previous::resourceGroups);

        // LLD 11.1: each tenant has exactly one default group, which its queries that match no rule of the tenant use
        Set<String> tenantIds = new TreeSet<>(tenants.keySet());
        tenantIds.add(TenantMeta.PUBLIC);
        for (String tenant : tenantIds) {
            List<String> defaults = resourceGroups.values().stream()
                    .filter(rg -> rg.isDefault() && rg.tenant().equals(tenant))
                    .map(ResourceGroupMeta::name)
                    .sorted()
                    .toList();
            if (defaults.isEmpty()) {
                b.problem("uqp_resource_group", "", "tenant " + tenant + " has no default resource group (is_default=1); its queries that match no rule are rejected");
            }
            else if (defaults.size() > 1) {
                b.problem("uqp_resource_group", "", "tenant " + tenant + " has several default resource groups " + defaults + "; " + defaults.getFirst() + " is used");
            }
        }
        if (!tenants.containsKey(TenantMeta.PUBLIC)) {
            b.problem("uqp_tenant", TenantMeta.PUBLIC, "is missing; its quotas count as 0, so its Trino and Spark queries are rejected");
        }

        List<RgRuleMeta> rgRules = b.table("uqp_rg_rule", rows -> {
            List<RgRuleMeta> out = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                // A rule that cannot be read is dropped, never widened into "matches everyone"
                b.row("uqp_rg_rule", row.get("id"), () -> out.add(new RgRuleMeta(
                        toLong(row.get("id"), 0L),
                        toInt(row.get("priority"), 100),
                        required(row, "resource_group"),
                        stringList(row.get("accounts"), Function.identity()),
                        stringList(row.get("data_roles"), Function.identity()),
                        stringList(row.get("depts"), Function.identity()),
                        stringList(row.get("workloads"), w -> w.toUpperCase(Locale.ENGLISH)),
                        stringList(row.get("data_sources"), Function.identity()),
                        stringList(row.get("time_windows"), UqpAnalyticConfigStore::timeWindow))));
            }
            return List.copyOf(out);
        }, previous::rgRules);

        Set<TenantEngine> protectedScopes = b.table("uqp_tenant_quota_protection", rows -> {
            Set<TenantEngine> out = new HashSet<>();
            for (Map<String, Object> row : rows) {
                b.row("uqp_tenant_quota_protection", row.get("tenant"), () -> out.add(tenantEngine(row, "tenant")));
            }
            return Set.copyOf(out);
        }, previous.tenantConcurrency()::protectedScopes);
        boolean protectionLoaded = b.allRowsLoaded("uqp_tenant_quota_protection", protectedScopes.size());
        // A previous or partial membership map can resolve an account to a tenant it has already left.
        boolean grantsAvailable = protectionLoaded
                && b.allRowsLoaded("uqp_tenant", tenants.size())
                && b.allRowsLoaded("uqp_tenant_member", tenantMembers.size())
                && b.allRowsLoaded("uqp_service_account", serviceAccounts.size());
        Map<TenantAccount, ConcurrencyGrant> grants = new HashMap<>();
        Map<TenantEngine, ConcurrencyGrant> sharedGrants = new HashMap<>();
        List<QuotaOverrideMeta> quotaOverrides = b.table("uqp_quota_override", rows -> {
            List<QuotaOverrideMeta> out = new ArrayList<>();
            Set<TenantAccount> seen = new HashSet<>();
            Set<TenantEngine> seenShared = new HashSet<>();
            for (Map<String, Object> row : rows) {
                b.row("uqp_quota_override", row.get("id"), () -> {
                    if (row.get("resource_group") == null) {
                        TenantEngine scope = tenantEngine(row, "grant_tenant");
                        if (!protectedScopes.contains(scope)) {
                            throw new IllegalArgumentException("grant has no matching tenant quota protection");
                        }
                        if (!row.containsKey("account")) {
                            throw new IllegalArgumentException("grant is missing its account column");
                        }
                        if (row.get("account") == null) {
                            putGrant(sharedGrants, seenShared, scope, row);
                        }
                        else {
                            putGrant(grants, seen, new TenantAccount(scope, required(row, "account")), row);
                        }
                        return;
                    }
                    out.add(new QuotaOverrideMeta(
                            required(row, "resource_group"),
                            strOrNull(row.get("account")),
                            toIntObj(row.get("max_concurrency")),
                            toIntObj(row.get("max_concurrency_per_account")),
                            secToMs(row.get("cpu_1d_sec")),
                            secToMs(row.get("cpu_7d_sec")),
                            secToMs(row.get("spark_1d_sec")),
                            secToMs(row.get("spark_7d_sec")),
                            overrideExpiry(row),
                            toIntObj(row.get("trino_max_concurrency")),
                            toIntObj(row.get("trino_max_concurrency_per_account")),
                            toIntObj(row.get("spark_max_concurrency")),
                            toIntObj(row.get("spark_max_concurrency_per_account")),
                            toIntObj(row.get("db_max_concurrency")),
                            toIntObj(row.get("db_max_concurrency_per_account"))));
                });
            }
            return List.copyOf(out);
        }, previous::quotaOverrides);

        QueryCeiling queryCeiling = b.table("uqp_query_ceiling", rows -> {
            if (rows.isEmpty()) {
                b.problem("uqp_query_ceiling", "", "has no row id=1; only the resource groups' run times apply (Spark at most 3 hours)");
                return QueryCeiling.NONE;
            }
            Map<String, Object> row = rows.getFirst();
            return new QueryCeiling(ceiling(b, row, "trino_max_run_time_sec"), ceiling(b, row, "spark_max_run_time_sec"));
        }, previous::queryCeiling);

        Map<String, Integer> sparkPools = b.table("uqp_spark_pool", rows -> {
            Map<String, Integer> out = new HashMap<>();
            for (Map<String, Object> row : rows) {
                b.row("uqp_spark_pool", row.get("name"), () -> out.put(required(row, "name"), toInt(row.get("max_concurrency"), 0)));
            }
            return Map.copyOf(out);
        }, previous::sparkPoolMaxConcurrency);

        Map<String, Integer> adapterCaps = b.table("uqp_adapter_cap", rows -> {
            Map<String, Integer> out = new HashMap<>();
            for (Map<String, Object> row : rows) {
                b.row("uqp_adapter_cap", row.get("adapter_group") + ":" + row.get("data_source"), () ->
                        out.put(required(row, "adapter_group") + ":" + required(row, "data_source"), positive(row, "max_concurrency_per_instance")));
            }
            return Map.copyOf(out);
        }, previous::adapterCaps);

        List<GuardRuleMeta> guardRules = b.table("uqp_guard_rule", rows -> {
            List<GuardRuleMeta> out = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                String tenant = str(row.get("tenant"));
                String scope = (tenant == null || tenant.isBlank()) ? "*" : tenant.trim();
                b.row("uqp_guard_rule", scope + ":" + row.get("data_source") + ":" + row.get("workload"), () -> out.add(new GuardRuleMeta(
                        scope,
                        required(row, "data_source"),
                        required(row, "workload").toUpperCase(Locale.ENGLISH),
                        positive(row, "max_run_time_sec"),
                        toLong(row.get("max_rows"), 100_000L),
                        toLong(row.get("max_bytes"), 67_108_864L),
                        positive(row, "max_concurrency_per_instance"))));
            }
            return List.copyOf(out);
        }, previous::guardRules);

        List<String> allowedNetworks = b.table("uqp_allowed_network", rows -> {
            // No implicit 0.0.0.0/0: an empty list admits no standard token (UqpAuthService)
            List<String> out = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                b.row("uqp_allowed_network", row.get("cidr"), () -> {
                    String cidr = required(row, "cidr");
                    if (!CidrMatcher.isValidCidr(cidr)) {
                        throw new IllegalArgumentException("not a CIDR");
                    }
                    out.add(cidr);
                });
            }
            return List.copyOf(out);
        }, previous::allowedNetworksAnalytic);

        TrinoRoutingPolicyMeta trinoRoutingPolicy = previous.trinoRoutingPolicy();
        List<Map<String, Object>> policyRows = rowsByTable.get(OPTIONAL_ROUTING_POLICY_TABLE);
        if (policyRows != null) {
            if (policyRows.isEmpty()) {
                trinoRoutingPolicy = TrinoRoutingPolicyMeta.DEFAULT;
            }
            else {
                Map<String, Object> row = policyRows.getFirst();
                try {
                    String modeText = str(row.get("mode")).toUpperCase(Locale.ENGLISH);
                    TrinoRoutingSelectorMode parsedMode = modeText.isEmpty()
                            ? TrinoRoutingSelectorMode.OFF
                            : TrinoRoutingSelectorMode.valueOf(modeText);
                    int canaryPercent = toInt(row.get("canary_percent"), 0);
                    String externalUrl = str(row.get("external_url"));
                    if (!externalUrl.isEmpty() && !isValidHttpUrl(externalUrl)) {
                        throw new IllegalArgumentException("invalid external_url (must be an http or https URI): " + externalUrl);
                    }
                    int timeoutMs = toInt(row.get("timeout_ms"), 150);
                    String updatedBy = str(row.get("updated_by"));
                    boolean operatorConfigured = parsedMode != TrinoRoutingSelectorMode.OFF
                            || !externalUrl.isEmpty()
                            || (!updatedBy.isEmpty() && !"system".equalsIgnoreCase(updatedBy));
                    trinoRoutingPolicy = new TrinoRoutingPolicyMeta(parsedMode, canaryPercent, externalUrl, timeoutMs, operatorConfigured);
                }
                catch (RuntimeException e) {
                    b.problem(OPTIONAL_ROUTING_POLICY_TABLE, "1", "row skipped: " + e.getMessage());
                }
            }
        }

        Map<String, Set<String>> tenantAllowedTrinoGroups = previous.tenantAllowedTrinoGroups();
        Map<String, Set<String>> tenantAllowedSparkPools = previous.tenantAllowedSparkPools();
        boolean tenantAllowLoaded = previous.tenantAllowLoaded();
        List<Map<String, Object>> allowRows = rowsByTable.get(OPTIONAL_TENANT_ALLOW_TABLE);
        if (allowRows != null) {
            tenantAllowLoaded = true;
            Map<String, Set<String>> trinoByTenant = new HashMap<>();
            Map<String, Set<String>> sparkByTenant = new HashMap<>();
            for (Map<String, Object> row : allowRows) {
                b.row(OPTIONAL_TENANT_ALLOW_TABLE, row.get("tenant"), () -> {
                    String tenantId = required(row, "tenant");
                    String kind = required(row, "kind").toUpperCase(Locale.ENGLISH);
                    String target = required(row, "target");
                    if ("TRINO".equals(kind)) {
                        trinoByTenant.computeIfAbsent(tenantId, _ -> new TreeSet<>()).add(target);
                    }
                    else if ("SPARK".equals(kind)) {
                        sparkByTenant.computeIfAbsent(tenantId, _ -> new TreeSet<>()).add(target);
                    }
                });
            }
            Map<String, Set<String>> frozenTrino = new HashMap<>();
            trinoByTenant.forEach((k, v) -> frozenTrino.put(k, Set.copyOf(v)));
            Map<String, Set<String>> frozenSpark = new HashMap<>();
            sparkByTenant.forEach((k, v) -> frozenSpark.put(k, Set.copyOf(v)));
            tenantAllowedTrinoGroups = Map.copyOf(frozenTrino);
            tenantAllowedSparkPools = Map.copyOf(frozenSpark);
        }

        Map<String, QueryCeiling> tenantQueryCeilings = previous.tenantQueryCeilings();
        List<Map<String, Object>> tenantCeilingRows = rowsByTable.get(OPTIONAL_TENANT_QUERY_CEILING_TABLE);
        if (tenantCeilingRows != null) {
            Map<String, QueryCeiling> parsed = new HashMap<>();
            for (Map<String, Object> row : tenantCeilingRows) {
                b.row(OPTIONAL_TENANT_QUERY_CEILING_TABLE, row.get("tenant"), () -> {
                    String tenantId = required(row, "tenant");
                    Integer trinoSec = optionalPositiveInt(b, OPTIONAL_TENANT_QUERY_CEILING_TABLE, row, "trino_max_run_time_sec");
                    Integer sparkSec = optionalPositiveInt(b, OPTIONAL_TENANT_QUERY_CEILING_TABLE, row, "spark_max_run_time_sec");
                    if (trinoSec != null || sparkSec != null) {
                        parsed.put(tenantId, new QueryCeiling(trinoSec, sparkSec));
                    }
                });
            }
            tenantQueryCeilings = Map.copyOf(parsed);
        }

        Map<String, TenantGatewayMeta> dedicatedAnalyticGateways = previous.dedicatedAnalyticGateways();
        List<Map<String, Object>> tenantGatewayRows = rowsByTable.get(OPTIONAL_TENANT_GATEWAY_TABLE);
        if (tenantGatewayRows != null) {
            Map<String, TenantGatewayMeta> parsed = new HashMap<>();
            for (Map<String, Object> row : tenantGatewayRows) {
                b.row(OPTIONAL_TENANT_GATEWAY_TABLE, row.get("tenant"), () -> {
                    String mode = str(row.get("mode"));
                    if ("serving".equalsIgnoreCase(mode)) {
                        return;
                    }
                    if (!"analytic".equalsIgnoreCase(mode)) {
                        throw new IllegalArgumentException("invalid mode " + (mode.isEmpty() ? "(empty)" : mode));
                    }
                    String tenantId = required(row, "tenant");
                    String endpointUrl = required(row, "endpoint_url");
                    String gatewayName = str(row.get("gateway_name"));
                    parsed.put(tenantId, new TenantGatewayMeta(tenantId, "analytic", gatewayName, endpointUrl));
                });
            }
            dedicatedAnalyticGateways = Map.copyOf(parsed);
        }

        AnalyticSnapshot snapshot = new AnalyticSnapshot(
                ds.byCid(),
                ds.byCatalog(),
                ag.byName(),
                ag.bySlug(),
                ag.byPool(),
                serviceAccounts,
                tokens.revoked(),
                tokens.levels(),
                personRevokedBefore,
                resourceGroups,
                rgRules,
                quotaOverrides,
                sparkPools,
                adapterCaps,
                guardRules,
                allowedNetworks,
                tenants,
                tenantMembers,
                queryCeiling,
                new TenantConcurrencyPolicy(grantsAvailable ? Map.copyOf(grants) : Map.of(), grantsAvailable ? Map.copyOf(sharedGrants) : Map.of(),
                        protectedScopes, protectionLoaded),
                trinoRoutingPolicy,
                tenantAllowedTrinoGroups,
                tenantAllowedSparkPools,
                tenantQueryCeilings,
                tenantAllowLoaded,
                dedicatedAnalyticGateways);
        return new LoadResult(snapshot, List.copyOf(b.failedTables), List.copyOf(b.problems));
    }

    private static boolean isValidHttpUrl(String url)
    {
        try {
            URI uri = URI.create(url);
            String scheme = uri.getScheme();
            return ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                    && uri.getHost() != null
                    && !uri.getHost().isBlank();
        }
        catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static <K> void putGrant(Map<K, ConcurrencyGrant> grants, Set<K> seen, K key, Map<String, Object> row)
    {
        if (!seen.add(key)) {
            grants.remove(key);
            throw new IllegalArgumentException("multiple active grants for one scope");
        }
        grants.put(key, new ConcurrencyGrant(positive(row, "extra_concurrency"), overrideExpiry(row)));
    }

    private static TenantEngine tenantEngine(Map<String, Object> row, String tenantColumn)
    {
        EngineType engine = EngineType.valueOf(required(row, "engine").toUpperCase(Locale.ENGLISH));
        if (engine != EngineType.TRINO && engine != EngineType.SPARK) {
            throw new IllegalArgumentException("tenant concurrency only applies to Trino or Spark");
        }
        return new TenantEngine(required(row, tenantColumn), engine);
    }

    private static Instant overrideExpiry(Map<String, Object> row)
    {
        Instant expiry = toInstant(row.get("expires_at"));
        if (expiry == null) {
            throw new IllegalArgumentException("expires_at is not a timestamp");
        }
        return expiry;
    }

    // Collects failed tables and skipped rows while one snapshot is built
    private static final class Builder
    {
        private final Map<String, List<Map<String, Object>>> rowsByTable;
        private final List<String> failedTables = new ArrayList<>();
        private final List<String> problems = new ArrayList<>();

        Builder(Map<String, List<Map<String, Object>>> rowsByTable)
        {
            this.rowsByTable = rowsByTable;
        }

        boolean allRowsLoaded(String table, int count)
        {
            List<Map<String, Object>> rows = rowsByTable.get(table);
            return rows != null && rows.size() == count;
        }

        <T> T table(String table, Function<List<Map<String, Object>>, T> parse, Supplier<T> previous)
        {
            List<Map<String, Object>> rows = rowsByTable.get(table);
            if (rows == null) {
                failedTables.add(table);
                return previous.get();
            }
            return parse.apply(rows);
        }

        void row(String table, Object key, Runnable parse)
        {
            try {
                parse.run();
            }
            catch (RuntimeException e) {
                problem(table, key, "row skipped: " + e.getMessage());
            }
        }

        void problem(String table, Object key, String message)
        {
            problems.add(table + (key == null || key.toString().isEmpty() ? "" : " [" + key + "]") + " " + message);
        }
    }

    private static DataSourceMeta dataSource(Map<String, Object> row)
    {
        String cid = required(row, "cid");
        String engineText = required(row, "engine").toUpperCase(Locale.ENGLISH);
        EngineType engine;
        try {
            engine = EngineType.valueOf(engineText);
        }
        catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("unknown engine " + engineText, e);
        }
        return new DataSourceMeta(
                cid,
                str(row.get("name")),
                engine,
                catalogs(strOrNull(row.get("catalogs_json"))),
                strOrNull(row.get("adapter_group_analytic")),
                strOrNull(row.get("adapter_group_serving")),
                strOrNull(row.get("trino_cluster_serving")),
                "ACTIVE".equalsIgnoreCase(str(row.get("status"))));
    }

    private static AdapterGroupMeta adapterGroup(Map<String, Object> row)
    {
        String strategyText = str(row.get("strategy")).toUpperCase(Locale.ENGLISH);
        // Only round robin and random are implemented for adapter groups; anything else is refused, not run as round robin
        SelectionStrategy strategy = switch (strategyText) {
            case "", "ROUND_ROBIN" -> SelectionStrategy.ROUND_ROBIN;
            case "RANDOM" -> SelectionStrategy.RANDOM;
            default -> throw new IllegalArgumentException("strategy " + strategyText + " is not supported for adapter groups (ROUND_ROBIN or RANDOM)");
        };
        return new AdapterGroupMeta(
                required(row, "name"),
                required(row, "group_slug"),
                str(row.get("kind")),
                str(row.get("entry")),
                strOrNull(row.get("spark_pool")),
                required(row, "stateful_set"),
                required(row, "headless_service"),
                toInt(row.get("port"), 8080),
                strategy,
                strOrNull(row.get("owner_tenant")));
    }

    private static List<CatalogMeta> catalogs(String json)
    {
        if (json == null) {
            return List.of();
        }
        JsonNode root;
        try {
            root = MAPPER.readTree(json);
        }
        catch (Exception e) {
            throw new IllegalArgumentException("catalogs_json is not JSON", e);
        }
        if (!root.isArray()) {
            throw new IllegalArgumentException("catalogs_json is not a JSON array");
        }
        List<CatalogMeta> out = new ArrayList<>();
        for (JsonNode entry : root) {
            String name = entry.path("name").asText("").trim();
            if (name.isEmpty()) {
                throw new IllegalArgumentException("catalogs_json has an entry without a name");
            }
            String permissionName = entry.path("permissionName").asText("").trim();
            out.add(new CatalogMeta(name, permissionName.isEmpty() ? name : permissionName));
        }
        return List.copyOf(out);
    }

    // A JSON array of strings; null and blank elements are dropped, and a non-empty array that leaves nothing is invalid
    private static List<String> stringList(Object value, Function<String, String> normalize)
    {
        String json = strOrNull(value);
        if (json == null) {
            return List.of();
        }
        JsonNode root;
        try {
            root = MAPPER.readTree(json);
        }
        catch (Exception e) {
            throw new IllegalArgumentException("not a JSON array: " + abbreviate(json), e);
        }
        if (!root.isArray()) {
            throw new IllegalArgumentException("not a JSON array: " + abbreviate(json));
        }
        List<String> out = new ArrayList<>();
        for (JsonNode element : root) {
            String text = element.isNull() ? "" : element.asText("").trim();
            if (!text.isEmpty()) {
                out.add(normalize.apply(text));
            }
        }
        if (out.isEmpty() && !root.isEmpty()) {
            throw new IllegalArgumentException("list has only empty values: " + abbreviate(json));
        }
        return List.copyOf(out);
    }

    private static String timeWindow(String window)
    {
        String[] parts = window.split("-", 2);
        if (parts.length != 2) {
            throw new IllegalArgumentException("time window is not HH:mm-HH:mm: " + window);
        }
        try {
            var _ = LocalTime.parse(parts[0].trim());
            var _ = LocalTime.parse(parts[1].trim());
        }
        catch (RuntimeException e) {
            throw new IllegalArgumentException("time window is not HH:mm-HH:mm: " + window, e);
        }
        return window;
    }

    private static String abbreviate(String text)
    {
        return text.length() <= 80 ? text : text.substring(0, 80) + "...";
    }

    private static String required(Map<String, Object> row, String column)
    {
        String value = str(row.get(column));
        if (value.isEmpty()) {
            throw new IllegalArgumentException(column + " is empty");
        }
        return value;
    }

    // The tenant column of uqp_service_account or uqp_resource_group; blank (the console not migrated yet) is public
    private static String tenantColumn(Map<String, Object> row)
    {
        String tenant = str(row.get("tenant"));
        return tenant.isEmpty() ? TenantMeta.PUBLIC : tenant;
    }

    private static TenantMemberKind memberKind(String kind)
    {
        try {
            return TenantMemberKind.valueOf(kind.toUpperCase(Locale.ENGLISH));
        }
        catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("kind must be DEPT or PERSON, not " + kind, e);
        }
    }

    // A tenant quota: a whole number from 0, where 0 runs nothing
    private static int quota(Map<String, Object> row, String column)
    {
        if (!(row.get(column) instanceof Number n) || n.longValue() < 0 || n.longValue() > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(column + " must be a whole number from 0");
        }
        return n.intValue();
    }

    // A ceiling in seconds; anything but a positive number is reported and treated as not set
    private static Integer ceiling(Builder b, Map<String, Object> row, String column)
    {
        return positiveCeiling(b, "uqp_query_ceiling", row, column);
    }

    private static Integer optionalPositiveInt(Builder b, String table, Map<String, Object> row, String column)
    {
        if (row.get(column) == null) {
            return null;
        }
        return positiveCeiling(b, table, row, column);
    }

    private static Integer positiveCeiling(Builder b, String table, Map<String, Object> row, String column)
    {
        if (row.get(column) instanceof Number n && n.longValue() > 0 && n.longValue() <= Integer.MAX_VALUE) {
            return n.intValue();
        }
        b.problem(table, column, "is not a positive number of seconds (" + row.get(column) + "); not applied");
        return null;
    }

    private static int positive(Map<String, Object> row, String column)
    {
        if (!(row.get(column) instanceof Number n) || n.longValue() <= 0 || n.longValue() > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(column + " must be a positive number");
        }
        return n.intValue();
    }

    private static String str(Object o)
    {
        return o == null ? "" : o.toString().trim();
    }

    private static String strOrNull(Object o)
    {
        if (o == null) {
            return null;
        }
        String s = o.toString().trim();
        return s.isEmpty() ? null : s;
    }

    private static int toInt(Object o, int def)
    {
        return o instanceof Number n ? n.intValue() : def;
    }

    private static Integer toIntObj(Object o)
    {
        return o instanceof Number n ? n.intValue() : null;
    }

    private static long toLong(Object o, long def)
    {
        return o instanceof Number n ? n.longValue() : def;
    }

    private static Long toLongObj(Object o)
    {
        return o instanceof Number n ? n.longValue() : null;
    }

    private static Long secToMs(Object o)
    {
        if (!(o instanceof Number n)) {
            return null;
        }
        long seconds = n.longValue();
        return seconds > Long.MAX_VALUE / 1000L ? Long.MAX_VALUE : seconds * 1000L;
    }

    // TIMESTAMP(3) columns hold UTC wall-clock time, so the JVM zone must not shift them
    private static Instant toInstant(Object o)
    {
        if (o instanceof LocalDateTime ldt) {
            return ldt.toInstant(ZoneOffset.UTC);
        }
        if (o instanceof Timestamp ts) {
            return ts.toLocalDateTime().toInstant(ZoneOffset.UTC);
        }
        return null;
    }
}
