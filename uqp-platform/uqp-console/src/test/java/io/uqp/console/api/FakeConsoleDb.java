package io.uqp.console.api;

import org.jdbi.v3.core.Jdbi;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Lightweight in-memory JDBC test double for JDBI 3 handlers so unit tests can exercise real SQL paths
 * in {@link TenantHandler}, {@link ApprovalHandler}, and {@link ServingSnapshot} without a live PostgreSQL server.
 */
final class FakeConsoleDb
{
    final Set<String> tables = new HashSet<>(Set.of(
            "uqp_tenant", "uqp_tenant_allow", "uqp_tenant_admin", "uqp_tenant_member",
            "uqp_resource_group", "uqp_service_account", "uqp_adapter_group",
            "uqp_tenant_gateway", "uqp_approval_request", "uqp_console_audit",
            "uqp_spark_pool", "uqp_allowed_network", "uqp_sa_token",
            "uqp_datasource", "uqp_serving_grant", "uqp_guard_rule", "uqp_adapter_cap"));

    final Map<String, Map<String, Object>> tenants = new LinkedHashMap<>();
    final List<Map<String, Object>> tenantAllows = new ArrayList<>();
    final List<Map<String, Object>> tenantAdmins = new ArrayList<>();
    final Map<String, Map<String, Object>> tenantGateways = new LinkedHashMap<>();
    final Map<Long, Map<String, Object>> approvals = new LinkedHashMap<>();
    final List<Map<String, Object>> serviceAccounts = new ArrayList<>();
    final List<Map<String, Object>> audits = new ArrayList<>();
    final Set<String> sparkPools = new HashSet<>();
    final Map<String, Map<String, Object>> adapterGroups = new LinkedHashMap<>();
    final List<Map<String, Object>> adapterCaps = new ArrayList<>();
    final List<Map<String, Object>> dataSources = new ArrayList<>();

    private final AtomicLong approvalSeq = new AtomicLong(1);
    private final AtomicLong auditSeq = new AtomicLong(1);
    private boolean autoCommit = true;
    private Snapshot txSnapshot;

    private record Snapshot(
            Map<String, Map<String, Object>> tenants,
            List<Map<String, Object>> tenantAllows,
            List<Map<String, Object>> tenantAdmins,
            Map<String, Map<String, Object>> tenantGateways,
            Map<Long, Map<String, Object>> approvals,
            List<Map<String, Object>> audits,
            Map<String, Map<String, Object>> adapterGroups,
            List<Map<String, Object>> adapterCaps,
            List<Map<String, Object>> dataSources) {}

    FakeConsoleDb()
    {
        addTenant("public", "公共租户", 1000, 1000, List.of("adhoc"), List.of(), List.of(), "NONE", "{}");
    }

    void addTenant(
            String id,
            String name,
            int trinoQuota,
            int sparkQuota,
            List<String> trinoGroups,
            List<String> sparkPoolsList,
            List<String> admins,
            String vipTier,
            String isolationJson)
    {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("name", name);
        row.put("trino_quota", trinoQuota);
        row.put("spark_quota", sparkQuota);
        row.put("vip_tier", vipTier);
        row.put("isolation_json", isolationJson);
        row.put("updated_by", "root");
        row.put("updated_at", Timestamp.from(Instant.parse("2026-12-01T00:00:00Z")));
        tenants.put(id, row);
        for (String g : trinoGroups) {
            tenantAllows.add(new LinkedHashMap<>(Map.of("tenant", id, "kind", "TRINO", "target", g)));
        }
        for (String p : sparkPoolsList) {
            tenantAllows.add(new LinkedHashMap<>(Map.of("tenant", id, "kind", "SPARK", "target", p)));
            sparkPools.add(p);
        }
        for (String a : admins) {
            tenantAdmins.add(new LinkedHashMap<>(Map.of("tenant", id, "account", a)));
        }
    }

    void addServiceAccount(String account, String workload, String status, String tenant)
    {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("account", account);
        row.put("workload", workload);
        row.put("status", status);
        row.put("tenant", tenant);
        serviceAccounts.add(row);
    }

    void addDataSource(String cid, String name, String engine, String adapterGroupAnalytic, String adapterGroupServing)
    {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("cid", cid);
        row.put("name", name);
        row.put("engine", engine);
        row.put("adapter_group_analytic", adapterGroupAnalytic);
        row.put("adapter_group_serving", adapterGroupServing);
        dataSources.add(row);
    }

    void addAdapterCap(String adapterGroup, String dataSource, int maxConcurrencyPerInstance)
    {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("adapter_group", adapterGroup);
        row.put("data_source", dataSource);
        row.put("max_concurrency_per_instance", maxConcurrencyPerInstance);
        adapterCaps.add(row);
    }

    long insertApproval(String tenant, String kind, String requester, String payloadJson, String reason, String status)
    {
        long id = approvalSeq.getAndIncrement();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("tenant", tenant);
        row.put("kind", kind);
        row.put("requester", requester);
        row.put("payload_json", payloadJson);
        row.put("reason", reason);
        row.put("status", status);
        row.put("reviewer", "PENDING".equals(status) ? null : "root");
        row.put("review_note", "PENDING".equals(status) ? null : "approved");
        row.put("created_at", Timestamp.from(Instant.parse("2026-12-01T00:00:00Z")));
        row.put("reviewed_at", "PENDING".equals(status) ? null : Timestamp.from(Instant.parse("2026-12-01T00:05:00Z")));
        row.put("delivery_ref", null);
        row.put("delivered_by", null);
        row.put("delivered_at", null);
        approvals.put(id, row);
        return id;
    }

    Jdbi jdbi()
    {
        return Jdbi.create(this::connection);
    }

    private Connection connection()
    {
        return (Connection) Proxy.newProxyInstance(
                FakeConsoleDb.class.getClassLoader(),
                new Class<?>[] {Connection.class},
                (_, method, args) -> switch (method.getName()) {
                    case "prepareStatement" -> prepareStatement((String) args[0]);
                    case "getAutoCommit" -> autoCommit;
                    case "setAutoCommit" -> {
                        boolean next = (Boolean) args[0];
                        if (autoCommit && !next) {
                            txSnapshot = takeSnapshot();
                        }
                        autoCommit = next;
                        yield null;
                    }
                    case "commit" -> {
                        txSnapshot = null;
                        yield null;
                    }
                    case "rollback" -> {
                        if (txSnapshot != null) {
                            restoreSnapshot(txSnapshot);
                            txSnapshot = null;
                        }
                        yield null;
                    }
                    case "close", "clearWarnings" -> null;
                    case "isClosed" -> false;
                    case "isValid" -> true;
                    case "getWarnings" -> null;
                    case "getMetaData" -> databaseMetaData();
                    case "getTransactionIsolation" -> Connection.TRANSACTION_READ_COMMITTED;
                    case "toString" -> "FakeConsoleDb.Connection";
                    default -> throw new UnsupportedOperationException("Connection." + method.getName());
                });
    }

    private DatabaseMetaData databaseMetaData()
    {
        return (DatabaseMetaData) Proxy.newProxyInstance(
                FakeConsoleDb.class.getClassLoader(),
                new Class<?>[] {DatabaseMetaData.class},
                (_, method, _) -> switch (method.getName()) {
                    case "supportsGetGeneratedKeys" -> true;
                    case "getDatabaseProductName" -> "PostgreSQL";
                    case "getDatabaseProductVersion" -> "15.0";
                    case "getDriverName" -> "FakeConsoleDb";
                    default -> null;
                });
    }

    private Snapshot takeSnapshot()
    {
        Map<String, Map<String, Object>> tCopy = new LinkedHashMap<>();
        tenants.forEach((k, v) -> tCopy.put(k, new LinkedHashMap<>(v)));
        List<Map<String, Object>> allowCopy = tenantAllows.stream().map(m -> (Map<String, Object>) new LinkedHashMap<>(m)).toList();
        List<Map<String, Object>> adminCopy = tenantAdmins.stream().map(m -> (Map<String, Object>) new LinkedHashMap<>(m)).toList();
        Map<String, Map<String, Object>> gwCopy = new LinkedHashMap<>();
        tenantGateways.forEach((k, v) -> gwCopy.put(k, new LinkedHashMap<>(v)));
        Map<Long, Map<String, Object>> appCopy = new LinkedHashMap<>();
        approvals.forEach((k, v) -> appCopy.put(k, new LinkedHashMap<>(v)));
        List<Map<String, Object>> auditCopy = audits.stream().map(m -> (Map<String, Object>) new LinkedHashMap<>(m)).toList();
        Map<String, Map<String, Object>> agCopy = new LinkedHashMap<>();
        adapterGroups.forEach((k, v) -> agCopy.put(k, new LinkedHashMap<>(v)));
        List<Map<String, Object>> capCopy = adapterCaps.stream().map(m -> (Map<String, Object>) new LinkedHashMap<>(m)).toList();
        List<Map<String, Object>> dsCopy = dataSources.stream().map(m -> (Map<String, Object>) new LinkedHashMap<>(m)).toList();
        return new Snapshot(tCopy, new ArrayList<>(allowCopy), new ArrayList<>(adminCopy), gwCopy, appCopy,
                new ArrayList<>(auditCopy), agCopy, new ArrayList<>(capCopy), new ArrayList<>(dsCopy));
    }

    private void restoreSnapshot(Snapshot s)
    {
        tenants.clear();
        tenants.putAll(s.tenants());
        tenantAllows.clear();
        tenantAllows.addAll(s.tenantAllows());
        tenantAdmins.clear();
        tenantAdmins.addAll(s.tenantAdmins());
        tenantGateways.clear();
        tenantGateways.putAll(s.tenantGateways());
        approvals.clear();
        approvals.putAll(s.approvals());
        audits.clear();
        audits.addAll(s.audits());
        adapterGroups.clear();
        adapterGroups.putAll(s.adapterGroups());
        adapterCaps.clear();
        adapterCaps.addAll(s.adapterCaps());
        dataSources.clear();
        dataSources.addAll(s.dataSources());
    }

    private PreparedStatement prepareStatement(String rawSql)
    {
        String sql = rawSql.replaceAll("\\s+", " ").trim();
        Map<Integer, Object> params = new HashMap<>();
        final ResultSet[] lastResult = new ResultSet[1];
        final ResultSet[] lastKeys = new ResultSet[1];
        final int[] lastUpdateCount = new int[] {-1};

        return (PreparedStatement) Proxy.newProxyInstance(
                FakeConsoleDb.class.getClassLoader(),
                new Class<?>[] {PreparedStatement.class},
                (_, method, args) -> switch (method.getName()) {
                    case "setObject", "setString", "setInt", "setLong", "setBoolean", "setTimestamp" -> {
                        params.put((Integer) args[0], args[1]);
                        yield null;
                    }
                    case "setNull" -> {
                        params.put((Integer) args[0], null);
                        yield null;
                    }
                    case "executeQuery" -> {
                        lastResult[0] = runQuery(sql, params);
                        yield lastResult[0];
                    }
                    case "executeUpdate" -> {
                        UpdateOutcome out = runUpdate(sql, params);
                        lastUpdateCount[0] = out.count();
                        lastKeys[0] = out.keys();
                        yield out.count();
                    }
                    case "execute" -> {
                        if (sql.toUpperCase(Locale.ROOT).startsWith("SELECT")) {
                            lastResult[0] = runQuery(sql, params);
                            lastUpdateCount[0] = -1;
                            yield true;
                        }
                        UpdateOutcome out = runUpdate(sql, params);
                        lastResult[0] = null;
                        lastUpdateCount[0] = out.count();
                        lastKeys[0] = out.keys();
                        yield false;
                    }
                    case "getResultSet" -> lastResult[0];
                    case "getGeneratedKeys" -> lastKeys[0] != null ? lastKeys[0] : resultSet(List.of("id"), List.of());
                    case "getUpdateCount" -> lastUpdateCount[0];
                    case "getMoreResults" -> false;
                    case "close", "clearParameters", "clearWarnings", "setMaxRows", "setFetchSize", "setQueryTimeout", "setFetchDirection" -> null;
                    case "getMaxRows", "getFetchSize", "getQueryTimeout" -> 0;
                    case "getWarnings" -> null;
                    case "isClosed" -> false;
                    case "toString" -> "FakePreparedStatement[" + sql + "]";
                    default -> throw new UnsupportedOperationException("PreparedStatement." + method.getName() + " for " + sql);
                });
    }

    private record UpdateOutcome(int count, ResultSet keys) {}

    private ResultSet runQuery(String sql, Map<Integer, Object> params)
            throws SQLException
    {
        if (sql.startsWith("SELECT COUNT(*) FROM information_schema.tables")) {
            String table = Objects.toString(params.get(1), "");
            return resultSet(List.of("count"), List.of(Map.of("count", tables.contains(table) ? 1 : 0)));
        }
        if (sql.startsWith("SELECT 1 FROM uqp_tenant WHERE id = ?")) {
            String id = (String) params.get(1);
            List<Map<String, Object>> rows = tenants.containsKey(id) ? List.of(Map.of("one", 1)) : List.of();
            return resultSet(List.of("one"), rows);
        }
        if (sql.startsWith("SELECT id, name, trino_quota, spark_quota, vip_tier, isolation_json FROM uqp_tenant WHERE id = ?")) {
            Map<String, Object> row = tenants.get(params.get(1));
            return resultSet(List.of("id", "name", "trino_quota", "spark_quota", "vip_tier", "isolation_json"),
                    row == null ? List.of() : List.of(row));
        }
        if (sql.startsWith("SELECT id, name, trino_quota, spark_quota, vip_tier, isolation_json FROM uqp_tenant ORDER BY")) {
            List<Map<String, Object>> rows = tenants.values().stream()
                    .sorted(Comparator.comparing((Map<String, Object> r) -> !"public".equals(r.get("id")))
                            .thenComparing(r -> String.valueOf(r.get("id"))))
                    .toList();
            return resultSet(List.of("id", "name", "trino_quota", "spark_quota", "vip_tier", "isolation_json"), rows);
        }
        if (sql.equals("SELECT id, updated_by, updated_at FROM uqp_tenant")) {
            return resultSet(List.of("id", "updated_by", "updated_at"), new ArrayList<>(tenants.values()));
        }
        if (sql.startsWith("SELECT target FROM uqp_tenant_allow WHERE tenant = ? AND kind = ?")) {
            String tenant = (String) params.get(1);
            String kind = (String) params.get(2);
            List<Map<String, Object>> rows = tenantAllows.stream()
                    .filter(r -> tenant.equals(r.get("tenant")) && kind.equals(r.get("kind")))
                    .sorted(Comparator.comparing(r -> String.valueOf(r.get("target"))))
                    .map(r -> Map.<String, Object>of("target", r.get("target")))
                    .toList();
            return resultSet(List.of("target"), rows);
        }
        if (sql.startsWith("SELECT tenant, kind, target FROM uqp_tenant_allow")) {
            return resultSet(List.of("tenant", "kind", "target"), tenantAllows);
        }
        if (sql.startsWith("SELECT account FROM uqp_tenant_admin WHERE tenant = ?")) {
            String tenant = (String) params.get(1);
            List<Map<String, Object>> rows = tenantAdmins.stream()
                    .filter(r -> tenant.equals(r.get("tenant")))
                    .sorted(Comparator.comparing(r -> String.valueOf(r.get("account"))))
                    .map(r -> Map.<String, Object>of("account", r.get("account")))
                    .toList();
            return resultSet(List.of("account"), rows);
        }
        if (sql.startsWith("SELECT tenant, account FROM uqp_tenant_admin")) {
            return resultSet(List.of("tenant", "account"), tenantAdmins);
        }
        if (sql.startsWith("SELECT tenant, mode, gateway_name, endpoint_url, delivery_ref, updated_by, updated_at FROM uqp_tenant_gateway WHERE tenant = ? AND mode = ?")) {
            String key = params.get(1) + ":" + params.get(2);
            Map<String, Object> row = tenantGateways.get(key);
            return resultSet(List.of("tenant", "mode", "gateway_name", "endpoint_url", "delivery_ref", "updated_by", "updated_at"),
                    row == null ? List.of() : List.of(row));
        }
        if (sql.startsWith("SELECT tenant, mode, gateway_name, endpoint_url, delivery_ref, updated_by, updated_at FROM uqp_tenant_gateway ORDER BY")) {
            List<Map<String, Object>> rows = tenantGateways.values().stream()
                    .sorted(Comparator.comparing((Map<String, Object> r) -> String.valueOf(r.get("tenant")))
                            .thenComparing(r -> String.valueOf(r.get("mode"))))
                    .toList();
            return resultSet(List.of("tenant", "mode", "gateway_name", "endpoint_url", "delivery_ref", "updated_by", "updated_at"), rows);
        }
        if (sql.startsWith("SELECT tenant, gateway_name, endpoint_url FROM uqp_tenant_gateway WHERE mode = 'serving'")) {
            List<Map<String, Object>> rows = tenantGateways.values().stream()
                    .filter(r -> "serving".equals(r.get("mode")))
                    .sorted(Comparator.comparing(r -> String.valueOf(r.get("tenant"))))
                    .toList();
            return resultSet(List.of("tenant", "gateway_name", "endpoint_url"), rows);
        }
        if (sql.startsWith("SELECT * FROM uqp_approval_request WHERE id = ?")) {
            long id = ((Number) params.get(1)).longValue();
            Map<String, Object> row = approvals.get(id);
            return resultSet(List.of("id", "tenant", "kind", "requester", "payload_json", "reason", "status",
                    "reviewer", "review_note", "created_at", "reviewed_at", "delivery_ref", "delivered_by", "delivered_at"),
                    row == null ? List.of() : List.of(row));
        }
        if (sql.startsWith("SELECT account, workload, status, tenant FROM uqp_service_account")) {
            List<Map<String, Object>> rows = serviceAccounts.stream()
                    .sorted(Comparator.comparing(r -> String.valueOf(r.get("account"))))
                    .toList();
            return resultSet(List.of("account", "workload", "status", "tenant"), rows);
        }
        if (sql.startsWith("SELECT tenant, COUNT(*) AS n FROM uqp_service_account")) {
            Map<String, Long> counts = new LinkedHashMap<>();
            for (Map<String, Object> sa : serviceAccounts) {
                if (!"CONSOLE".equals(sa.get("workload"))) {
                    counts.merge(String.valueOf(sa.get("tenant")), 1L, Long::sum);
                }
            }
            List<Map<String, Object>> rows = counts.entrySet().stream()
                    .map(e -> Map.<String, Object>of("tenant", e.getKey(), "n", e.getValue()))
                    .toList();
            return resultSet(List.of("tenant", "n"), rows);
        }
        if (sql.startsWith("SELECT 1 FROM uqp_spark_pool WHERE name = ?")) {
            String pool = (String) params.get(1);
            List<Map<String, Object>> rows = sparkPools.contains(pool) ? List.of(Map.of("one", 1)) : List.of();
            return resultSet(List.of("one"), rows);
        }
        if (sql.startsWith("SELECT name FROM uqp_spark_pool")) {
            List<Map<String, Object>> rows = sparkPools.stream().sorted().map(n -> Map.<String, Object>of("name", n)).toList();
            return resultSet(List.of("name"), rows);
        }
        if (sql.startsWith("SELECT 1 FROM uqp_adapter_group WHERE name = ?")) {
            String name = (String) params.get(1);
            List<Map<String, Object>> rows = adapterGroups.containsKey(name) ? List.of(Map.of("one", 1)) : List.of();
            return resultSet(List.of("one"), rows);
        }
        if (sql.startsWith("SELECT 1 FROM uqp_adapter_group WHERE group_slug = ?")) {
            String slug = (String) params.get(1);
            boolean exists = adapterGroups.values().stream().anyMatch(r -> Objects.equals(slug, r.get("group_slug")));
            return resultSet(List.of("one"), exists ? List.of(Map.of("one", 1)) : List.of());
        }
        if (sql.startsWith("SELECT name FROM uqp_adapter_group WHERE kind = 'SPARK' AND spark_pool = ?")) {
            String pool = (String) params.get(1);
            List<Map<String, Object>> rows = adapterGroups.values().stream()
                    .filter(r -> "SPARK".equals(r.get("kind")) && Objects.equals(pool, r.get("spark_pool")))
                    .limit(1)
                    .map(r -> Map.<String, Object>of("name", r.get("name")))
                    .toList();
            return resultSet(List.of("name"), rows);
        }
        if (sql.startsWith("SELECT name, group_slug, kind, entry, spark_pool, stateful_set, headless_service, port, strategy, owner_tenant FROM uqp_adapter_group WHERE name = ?")) {
            Map<String, Object> row = adapterGroups.get(params.get(1));
            return resultSet(List.of("name", "group_slug", "kind", "entry", "spark_pool", "stateful_set", "headless_service", "port", "strategy", "owner_tenant"),
                    row == null ? List.of() : List.of(row));
        }
        if (sql.startsWith("SELECT name, group_slug, kind, entry, spark_pool, stateful_set, headless_service, port, strategy, owner_tenant FROM uqp_adapter_group ORDER BY")) {
            List<Map<String, Object>> rows = adapterGroups.values().stream()
                    .sorted(Comparator.comparing(r -> String.valueOf(r.get("name"))))
                    .toList();
            return resultSet(List.of("name", "group_slug", "kind", "entry", "spark_pool", "stateful_set", "headless_service", "port", "strategy", "owner_tenant"), rows);
        }
        if (sql.startsWith("SELECT name, strategy, owner_tenant FROM uqp_adapter_group WHERE name = ?")) {
            Map<String, Object> row = adapterGroups.get(params.get(1));
            return resultSet(List.of("name", "strategy", "owner_tenant"), row == null ? List.of() : List.of(row));
        }
        if (sql.startsWith("SELECT cid, name FROM uqp_datasource WHERE adapter_group_analytic = ? OR adapter_group_serving = ?")) {
            String name = (String) params.get(1);
            List<Map<String, Object>> rows = dataSources.stream()
                    .filter(r -> Objects.equals(name, r.get("adapter_group_analytic"))
                            || Objects.equals(name, r.get("adapter_group_serving")))
                    .sorted(Comparator.comparing(r -> String.valueOf(r.get("cid"))))
                    .map(r -> {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("cid", r.get("cid"));
                        m.put("name", r.get("name"));
                        return m;
                    })
                    .toList();
            return resultSet(List.of("cid", "name"), rows);
        }
        if (sql.startsWith("SELECT kind, value, tenant FROM uqp_tenant_member")
                || sql.startsWith("SELECT name, tenant, is_default FROM uqp_resource_group")
                || sql.startsWith("SELECT name FROM uqp_resource_group WHERE tenant = ?")
                || sql.startsWith("SELECT name, kind, entry, spark_pool, owner_tenant FROM uqp_adapter_group")
                || sql.startsWith("SELECT cidr FROM uqp_allowed_network")
                || sql.startsWith("SELECT jti, account,")
                || sql.startsWith("SELECT name, group_slug, kind, entry, spark_pool")
                || sql.startsWith("SELECT cid, engine, catalogs_json")
                || sql.startsWith("SELECT account, cid FROM uqp_serving_grant")
                || sql.startsWith("SELECT data_source, workload, max_run_time_sec")
                || sql.startsWith("SELECT adapter_group, data_source, max_concurrency_per_instance FROM uqp_adapter_cap")) {
            return resultSet(List.of(), List.of());
        }
        throw new SQLException("Unhandled SELECT in FakeConsoleDb: " + sql);
    }

    private UpdateOutcome runUpdate(String sql, Map<Integer, Object> params)
            throws SQLException
    {
        if (sql.startsWith("INSERT INTO uqp_tenant_gateway")) {
            String tenant = (String) params.get(1);
            String mode = (String) params.get(2);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("tenant", tenant);
            row.put("mode", mode);
            row.put("gateway_name", params.get(3));
            row.put("endpoint_url", params.get(4));
            row.put("delivery_ref", params.get(5));
            row.put("updated_by", params.get(6));
            row.put("updated_at", Timestamp.from(Instant.now()));
            tenantGateways.put(tenant + ":" + mode, row);
            return new UpdateOutcome(1, null);
        }
        if (sql.startsWith("DELETE FROM uqp_tenant_gateway WHERE tenant = ? AND mode = ?")) {
            String key = params.get(1) + ":" + params.get(2);
            return new UpdateOutcome(tenantGateways.remove(key) != null ? 1 : 0, null);
        }
        if (sql.startsWith("UPDATE uqp_tenant SET isolation_json = ?")) {
            String iso = (String) params.get(1);
            String by = (String) params.get(2);
            String id = (String) params.get(3);
            Map<String, Object> row = tenants.get(id);
            if (row == null) {
                return new UpdateOutcome(0, null);
            }
            row.put("isolation_json", iso);
            row.put("updated_by", by);
            row.put("updated_at", Timestamp.from(Instant.now()));
            return new UpdateOutcome(1, null);
        }
        if (sql.startsWith("UPDATE uqp_tenant SET name = ?")) {
            String name = (String) params.get(1);
            int tq = ((Number) params.get(2)).intValue();
            int sq = ((Number) params.get(3)).intValue();
            String vip = (String) params.get(4);
            String iso = (String) params.get(5);
            String by = (String) params.get(6);
            String id = (String) params.get(7);
            Map<String, Object> row = tenants.get(id);
            if (row == null) {
                return new UpdateOutcome(0, null);
            }
            row.put("name", name);
            row.put("trino_quota", tq);
            row.put("spark_quota", sq);
            row.put("vip_tier", vip);
            row.put("isolation_json", iso);
            row.put("updated_by", by);
            row.put("updated_at", Timestamp.from(Instant.now()));
            return new UpdateOutcome(1, null);
        }
        if (sql.startsWith("INSERT INTO uqp_tenant_allow")) {
            tenantAllows.add(new LinkedHashMap<>(Map.of("tenant", params.get(1), "kind", params.get(2), "target", params.get(3))));
            return new UpdateOutcome(1, null);
        }
        if (sql.startsWith("DELETE FROM uqp_tenant_allow")) {
            boolean removed = tenantAllows.removeIf(r -> Objects.equals(r.get("tenant"), params.get(1))
                    && Objects.equals(r.get("kind"), params.get(2))
                    && Objects.equals(r.get("target"), params.get(3)));
            return new UpdateOutcome(removed ? 1 : 0, null);
        }
        if (sql.startsWith("INSERT INTO uqp_tenant_admin")) {
            tenantAdmins.add(new LinkedHashMap<>(Map.of("tenant", params.get(1), "account", params.get(2))));
            return new UpdateOutcome(1, null);
        }
        if (sql.startsWith("DELETE FROM uqp_tenant_admin")) {
            boolean removed = tenantAdmins.removeIf(r -> Objects.equals(r.get("tenant"), params.get(1))
                    && Objects.equals(r.get("account"), params.get(2)));
            return new UpdateOutcome(removed ? 1 : 0, null);
        }
        if (sql.startsWith("INSERT INTO uqp_approval_request")) {
            long id = insertApproval(
                    (String) params.get(1),
                    (String) params.get(2),
                    (String) params.get(3),
                    (String) params.get(4),
                    (String) params.get(5),
                    "PENDING");
            return new UpdateOutcome(1, resultSet(List.of("id"), List.of(Map.of("id", id))));
        }
        if (sql.startsWith("UPDATE uqp_approval_request SET status = 'APPROVED'")) {
            String deliveryRef = (String) params.get(1);
            String deliveredBy = (String) params.get(2);
            String note = Objects.toString(params.get(3), "");
            long id = ((Number) params.get(5)).longValue();
            Map<String, Object> row = approvals.get(id);
            if (row == null) {
                return new UpdateOutcome(0, null);
            }
            row.put("status", "APPROVED");
            if (deliveryRef != null) {
                row.put("delivery_ref", deliveryRef);
            }
            row.put("delivered_by", deliveredBy);
            row.put("delivered_at", Timestamp.from(Instant.now()));
            if (!note.isEmpty()) {
                row.put("review_note", note);
            }
            return new UpdateOutcome(1, null);
        }
        if (sql.startsWith("UPDATE uqp_approval_request SET status = ?")) {
            String status = (String) params.get(1);
            String reviewer = (String) params.get(2);
            String note = (String) params.get(3);
            long id = ((Number) params.get(4)).longValue();
            Map<String, Object> row = approvals.get(id);
            if (row == null) {
                return new UpdateOutcome(0, null);
            }
            row.put("status", status);
            row.put("reviewer", reviewer);
            row.put("review_note", note);
            row.put("reviewed_at", Timestamp.from(Instant.now()));
            return new UpdateOutcome(1, null);
        }
        if (sql.startsWith("INSERT INTO uqp_adapter_group")) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", params.get(1));
            row.put("group_slug", params.get(2));
            row.put("kind", params.get(3));
            row.put("entry", params.get(4));
            row.put("spark_pool", params.get(5));
            row.put("stateful_set", params.get(6));
            row.put("headless_service", params.get(7));
            row.put("port", params.get(8));
            row.put("strategy", params.get(9));
            row.put("owner_tenant", params.get(10));
            adapterGroups.put((String) params.get(1), row);
            return new UpdateOutcome(1, null);
        }
        if (sql.startsWith("UPDATE uqp_adapter_group SET strategy = ?, owner_tenant = ? WHERE name = ?")) {
            Map<String, Object> row = adapterGroups.get(params.get(3));
            if (row == null) {
                return new UpdateOutcome(0, null);
            }
            row.put("strategy", params.get(1));
            row.put("owner_tenant", params.get(2));
            return new UpdateOutcome(1, null);
        }
        if (sql.startsWith("DELETE FROM uqp_adapter_cap WHERE adapter_group = ?")) {
            String name = (String) params.get(1);
            int before = adapterCaps.size();
            adapterCaps.removeIf(r -> Objects.equals(name, r.get("adapter_group")));
            return new UpdateOutcome(before - adapterCaps.size(), null);
        }
        if (sql.startsWith("DELETE FROM uqp_adapter_group WHERE name = ?")) {
            return new UpdateOutcome(adapterGroups.remove(params.get(1)) != null ? 1 : 0, null);
        }
        if (sql.startsWith("INSERT INTO uqp_console_audit")) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", auditSeq.getAndIncrement());
            row.put("operator", params.get(1));
            row.put("action", params.get(2));
            row.put("target_type", params.get(3));
            row.put("target_id", params.get(4));
            row.put("detail_json", params.get(5));
            row.put("tenant", params.get(6));
            audits.add(row);
            return new UpdateOutcome(1, null);
        }
        throw new SQLException("Unhandled UPDATE in FakeConsoleDb: " + sql);
    }

    private static ResultSet resultSet(List<String> columns, List<Map<String, Object>> rows)
    {
        int[] index = new int[] {-1};
        boolean[] lastNull = new boolean[] {false};

        ResultSetMetaData meta = (ResultSetMetaData) Proxy.newProxyInstance(
                FakeConsoleDb.class.getClassLoader(),
                new Class<?>[] {ResultSetMetaData.class},
                (_, method, args) -> switch (method.getName()) {
                    case "getColumnCount" -> columns.size();
                    case "getColumnLabel", "getColumnName" -> columns.get(((Integer) args[0]) - 1);
                    default -> null;
                });

        return (ResultSet) Proxy.newProxyInstance(
                FakeConsoleDb.class.getClassLoader(),
                new Class<?>[] {ResultSet.class},
                (_, method, args) -> switch (method.getName()) {
                    case "next" -> {
                        index[0]++;
                        yield index[0] < rows.size();
                    }
                    case "getMetaData" -> meta;
                    case "wasNull" -> lastNull[0];
                    case "close" -> null;
                    case "isClosed" -> false;
                    case "getObject", "getString", "getInt", "getLong", "getBoolean", "getTimestamp" -> {
                        Map<String, Object> row = rows.get(index[0]);
                        String col = args[0] instanceof Integer i ? columns.get(i - 1) : (String) args[0];
                        Object val = row.get(col);
                        lastNull[0] = (val == null);
                        yield switch (method.getName()) {
                            case "getString" -> val == null ? null : val.toString();
                            case "getInt" -> val == null ? 0 : ((Number) val).intValue();
                            case "getLong" -> val == null ? 0L : ((Number) val).longValue();
                            case "getBoolean" -> Boolean.TRUE.equals(val);
                            case "getTimestamp" -> val instanceof Timestamp ts ? ts : null;
                            default -> val;
                        };
                    }
                    default -> throw new UnsupportedOperationException("ResultSet." + method.getName());
                });
    }
}
