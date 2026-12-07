package io.uqp.console.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.uqp.console.auth.ConsoleUser;
import io.uqp.console.db.Rows;
import io.uqp.console.db.Sql;
import io.uqp.console.http.ApiException;
import io.uqp.console.http.Request;
import io.uqp.console.http.Router;
import io.uqp.console.http.SafeOutboundHttp;
import io.uqp.console.tenant.QueryCeiling;
import io.uqp.console.tenant.Tenants;
import io.uqp.console.validation.OneOf;
import io.uqp.console.validation.Validation;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import static io.uqp.console.http.Router.Access.PLATFORM_ADMIN;

/**
 * 资源池管理 (platform admins only): Spark Engine total concurrency, 平台单查询上限 (the longest a single Trino or Spark query may
 * run), 护库规则 (per data source × workload limits for database adapters), the per-instance concurrency caps of each
 * Proxy 组, and the Proxy 组 facts (scaling is done in Kubernetes; only the scheduling strategy is set here).
 */
public final class ProtectionHandler
{
    private record SparkPoolKey(
            @NotBlank(message = "Spark Engine 名称不能为空")
            @Size(max = 64, message = "Spark Engine 名称最多 64 个字符")
            String name) {}

    private record NewSparkPoolName(
            @Pattern(regexp = Validation.SPARK_POOL_NAME_REGEX,
                    message = "Spark Engine 名称只能用小写字母、数字、下划线和短横线，2 到 64 个字符，以字母或数字开头")
            String name) {}

    private record SparkPoolInput(
            @Min(value = 0, message = "Spark Engine 的总并发上限不能小于 0")
            Integer maxConcurrency) {}

    private record GuardRuleKey(
            @Size(max = 32, message = "租户最多 32 个字符")
            String tenant,
            @NotBlank(message = "数据源不能为空")
            @Size(max = 64, message = "数据源最多 64 个字符")
            String dataSource,
            @NotBlank(message = "负载类型不能为空")
            @Size(max = 16, message = "负载类型最多 16 个字符")
            @OneOf(value = {"ADHOC", "AGENT", "ETL", "SERVING", "*"}, message = "负载类型只能是 *、ADHOC、AGENT、ETL、SERVING")
            String workload) {}

    record TenantCeilingInput(
            @NotBlank(message = "租户不能为空")
            @Size(max = 32, message = "租户最多 32 个字符")
            String tenant,
            @Min(value = 1, message = "单个 Trino 查询最长运行时间上限（秒）不能小于 1")
            Integer trinoMaxRunTimeSec,
            @Min(value = 1, message = "单个 Spark 查询最长运行时间上限（秒）不能小于 1")
            Integer sparkMaxRunTimeSec) {}

    private record GuardRuleInput(
            @NotNull(message = "单个查询最长运行时间不能为空")
            @Min(value = 1, message = "单个查询最长运行时间不能小于 1")
            Integer maxRunTimeSec,
            @NotNull(message = "单个查询最多返回行数不能为空")
            @Min(value = 1, message = "单个查询最多返回行数不能小于 1")
            Long maxRows,
            @NotNull(message = "单个查询最多返回字节数不能为空")
            @Min(value = 1, message = "单个查询最多返回字节数不能小于 1")
            Long maxBytes,
            @NotNull(message = "每个 Proxy 实例的并发上限不能为空")
            @Min(value = 1, message = "每个 Proxy 实例的并发上限不能小于 1")
            Integer maxConcurrencyPerInstance) {}

    private record SparkProbeInput(
            @NotBlank(message = "Spark Connect 地址不能为空")
            @Size(max = 256, message = "地址最多 256 个字符")
            String endpoint) {}

    private record AdapterGroupInput(
            @NotBlank(message = "Proxy 组不能为空")
            @Size(max = 64, message = "Proxy 组最多 64 个字符")
            String name,
            @NotBlank(message = "分配方式不能为空")
            @Size(max = 32, message = "分配方式最多 32 个字符")
            @OneOf(value = {"ROUND_ROBIN", "RANDOM"}, message = "Proxy 组的分配方式只能是 ROUND_ROBIN（轮流分配）或 RANDOM（随机分配）")
            String strategy,
            @Size(max = 32, message = "独占归属租户最多 32 个字符")
            String ownerTenant) {}

    private record NewAdapterGroupInput(
            @NotBlank(message = "Proxy 组名称不能为空")
            @Pattern(regexp = "^[a-z0-9][a-z0-9_-]{1,63}$",
                    message = "Proxy 组名称只能用小写字母、数字、下划线和短横线，2 到 64 个字符，以字母或数字开头")
            String name,
            @NotBlank(message = "短码不能为空")
            @Pattern(regexp = "^[a-z0-9]{2,16}$",
                    message = "短码只能用小写字母和数字，2 到 16 个字符")
            String groupSlug,
            @NotBlank(message = "类型不能为空")
            @OneOf(value = {"SPARK", "DB"}, message = "Proxy 组类型只能是 SPARK 或 DB")
            String kind,
            @OneOf(value = {"analytic", "serving"}, message = "入口只能是 analytic（分析）或 serving（在线）")
            String entry,
            @Size(max = 64, message = "Spark Engine 名称最多 64 个字符")
            String sparkPool,
            @NotBlank(message = "StatefulSet 名称不能为空")
            @Pattern(regexp = "^[a-z0-9]([-a-z0-9]{0,61}[a-z0-9])?$",
                    message = "StatefulSet 名称须为合法的 Kubernetes 名称（小写字母、数字和短横线，1 到 63 个字符，以字母或数字开头和结尾）")
            String statefulSet,
            @NotBlank(message = "Headless Service 不能为空")
            @Pattern(regexp = "^[a-z0-9]([-a-z0-9.]{0,251}[a-z0-9])?$",
                    message = "Headless Service 须为合法的 DNS 名称（小写字母、数字、短横线和点，1 到 253 个字符，以字母或数字开头和结尾）")
            String headlessService,
            @Min(value = 1, message = "端口必须在 1 到 65535 之间")
            @Max(value = 65535, message = "端口必须在 1 到 65535 之间")
            Integer port,
            @OneOf(value = {"ROUND_ROBIN", "RANDOM"}, message = "Proxy 组的分配方式只能是 ROUND_ROBIN（轮流分配）或 RANDOM（随机分配）")
            String strategy,
            @Size(max = 32, message = "独占归属租户最多 32 个字符")
            String ownerTenant) {}

    private record StrategyOnly(
            @NotBlank(message = "Proxy 组的分配方式只能是 ROUND_ROBIN（轮流分配）或 RANDOM（随机分配）")
            @OneOf(value = {"ROUND_ROBIN", "RANDOM"}, message = "Proxy 组的分配方式只能是 ROUND_ROBIN（轮流分配）或 RANDOM（随机分配）")
            String strategy) {}

    private record AdapterCapKey(
            @NotBlank(message = "Proxy 组不能为空")
            @Size(max = 64, message = "Proxy 组最多 64 个字符")
            String adapterGroup,
            @NotBlank(message = "数据源不能为空")
            @Size(max = 64, message = "数据源最多 64 个字符")
            String dataSource) {}

    private record AdapterCapInput(
            @NotNull(message = "每台 Proxy 同时最多不能为空")
            @Min(value = 1, message = "每台 Proxy 同时最多不能小于 1")
            Integer maxConcurrencyPerInstance) {}

    /** Engines whose queries go through a db-adapter and obey guard rules (HLD 5.2). */
    static final Set<String> DB_ENGINES = Set.of("MYSQL", "CLICKHOUSE", "DORIS");

    private final Jdbi jdbi;
    private final AuditLog audit;

    public ProtectionHandler(Jdbi jdbi, AuditLog audit)
    {
        this.jdbi = jdbi;
        this.audit = audit;
    }

    public void register(Router router, Restorers restorers)
    {
        router.get("/api/v1/spark-pools", PLATFORM_ADMIN, this::listSparkPools)
                .put("/api/v1/spark-pools", PLATFORM_ADMIN, req -> {
                    JsonNode body = req.json();
                    return jdbi.inTransaction(h -> saveSparkPool(h, req.user(), body));
                })
                .post("/api/v1/spark-pools/probe", PLATFORM_ADMIN, this::probeSparkPool)
                .delete("/api/v1/spark-pools/{name}", PLATFORM_ADMIN, req -> jdbi.inTransaction(h -> deleteSparkPool(h, req.user(), req.path("name"))))
                .get("/api/v1/query-ceiling", PLATFORM_ADMIN, _ -> jdbi.withHandle(ProtectionHandler::queryCeilingState))
                .put("/api/v1/query-ceiling", PLATFORM_ADMIN, req -> {
                    JsonNode body = req.json();
                    return jdbi.inTransaction(h -> saveAnyCeiling(h, req.user(), body));
                })
                .delete("/api/v1/query-ceiling/{tenant}", PLATFORM_ADMIN,
                        req -> jdbi.inTransaction(h -> deleteTenantCeiling(h, req.user(), req.path("tenant"))))
                .get("/api/v1/guard-rules", PLATFORM_ADMIN, this::listGuardRules)
                .put("/api/v1/guard-rules", PLATFORM_ADMIN, req -> {
                    JsonNode body = req.json();
                    return jdbi.inTransaction(h -> saveGuardRule(h, req.user(), body));
                })
                .delete("/api/v1/guard-rules", PLATFORM_ADMIN, this::deleteGuardRule)
                .get("/api/v1/adapter-groups", PLATFORM_ADMIN, this::listAdapterGroups)
                .post("/api/v1/adapter-groups", PLATFORM_ADMIN, req -> {
                    JsonNode body = req.json();
                    return jdbi.inTransaction(h -> createAdapterGroup(h, req.user(), body));
                })
                .put("/api/v1/adapter-groups", PLATFORM_ADMIN, req -> {
                    JsonNode body = req.json();
                    return jdbi.inTransaction(h -> saveAdapterGroup(h, req.user(), body));
                })
                .delete("/api/v1/adapter-groups/{name}", PLATFORM_ADMIN,
                        req -> jdbi.inTransaction(h -> deleteAdapterGroup(h, req.user(), req.path("name"))))
                .get("/api/v1/adapter-caps", PLATFORM_ADMIN, this::listAdapterCaps)
                .put("/api/v1/adapter-caps", PLATFORM_ADMIN, req -> {
                    JsonNode body = req.json();
                    return jdbi.inTransaction(h -> saveAdapterCap(h, req.user(), body));
                })
                .delete("/api/v1/adapter-caps", PLATFORM_ADMIN, this::deleteAdapterCap);

        restorers.registerPlatform("spark-pool", Restorers.ALL_CHANGES, (h, user, name, value) -> {
            if (value == null) {
                if (Governance.exists(h, "uqp_spark_pool", "name", name)) {
                    deleteSparkPool(h, user, name);
                }
                return;
            }
            saveSparkPool(h, user, withKey(value, "name", name));
        });
        restorers.registerPlatform("query-ceiling", Set.of("UPDATE"), (h, user, id, value) -> saveCeiling(h, user, value));
        restorers.registerPlatform("tenant-query-ceiling", Restorers.ALL_CHANGES, (h, user, tenant, value) -> {
            if (value == null) {
                if (tenantCeilingRow(h, tenant).isPresent()) {
                    deleteTenantCeiling(h, user, tenant);
                }
                return;
            }
            saveTenantCeiling(h, user, withKey(value, "tenant", tenant));
        });
        restorers.registerPlatform("guard-rule", Restorers.ALL_CHANGES, (h, user, id, value) -> {
            String[] parts = id.split("/", 3);
            String tenant;
            String ds;
            String wl;
            if (parts.length == 3) {
                tenant = parts[0];
                ds = parts[1];
                wl = parts[2];
            }
            else if (parts.length == 2) {
                tenant = "*";
                ds = parts[0];
                wl = parts[1];
            }
            else {
                return;
            }
            if (value == null) {
                if (guardRule(h, tenant, ds, wl).isPresent()) {
                    deleteGuardRule(h, user, tenant, ds, wl);
                }
                return;
            }
            saveGuardRule(h, user, value.has("tenant") ? value : withKey(value, "tenant", tenant));
        });
        restorers.registerPlatform("adapter-group", Restorers.ALL_CHANGES, (h, user, name, value) -> {
            if (value == null) {
                if (Governance.exists(h, "uqp_adapter_group", "name", name)) {
                    deleteAdapterGroup(h, user, name);
                }
                return;
            }
            if (!Governance.exists(h, "uqp_adapter_group", "name", name) && value.has("groupSlug")) {
                createAdapterGroup(h, user, withKey(value, "name", name));
                return;
            }
            saveAdapterGroup(h, user, withKey(value, "name", name));
        });
        restorers.registerPlatform("adapter-cap", Restorers.ALL_CHANGES, (h, user, id, value) -> {
            String[] key = id.split("/", 2);
            if (value == null) {
                if (key.length == 2 && adapterCap(h, key[0], key[1]).isPresent()) {
                    deleteAdapterCap(h, user, key[0], key[1]);
                }
                return;
            }
            saveAdapterCap(h, user, value);
        });
    }

    private static ObjectNode withKey(JsonNode value, String field, String key)
    {
        ObjectNode body = value.deepCopy();
        body.put(field, key);
        return body;
    }

    // ------------------------------------------------------------------ Spark Engine

    private Object listSparkPools(Request req)
    {
        return jdbi.withHandle(h -> {
            Map<String, List<String>> groupsByPool = new LinkedHashMap<>();
            h.createQuery("SELECT name, spark_pool FROM uqp_adapter_group WHERE spark_pool IS NOT NULL ORDER BY name")
                    .mapToMap()
                    .forEach(r -> groupsByPool.computeIfAbsent(r.get("spark_pool").toString(), _ -> new ArrayList<>()).add(r.get("name").toString()));
            List<Map<String, Object>> pools = h.createQuery("SELECT name, max_concurrency FROM uqp_spark_pool ORDER BY name")
                    .mapToMap()
                    .map(r -> sparkPoolJson(r, groupsByPool.getOrDefault(r.get("name").toString(), List.of())))
                    .list();
            return Map.of("sparkPools", pools);
        });
    }

    private static Map<String, Object> sparkPoolJson(Map<String, Object> row, List<String> adapterGroups)
    {
        int max = Rows.intOr(row.get("max_concurrency"), 0);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", row.get("name"));
        // The gateway only enforces a positive cap (RedisQuotaManager ACQUIRE_LUA: maxPoolConc > 0).
        m.put("maxConcurrency", max > 0 ? max : null);
        if (adapterGroups != null) {
            m.put("adapterGroups", adapterGroups);
        }
        return m;
    }

    Map<String, Object> saveSparkPool(Handle h, ConsoleUser user, JsonNode body)
    {
        user.requirePlatformAdmin("设置 Spark Engine");
        String name = Validation.bind(body, SparkPoolKey.class).name();
        Map<String, Object> current = h.createQuery("SELECT * FROM uqp_spark_pool WHERE name = :name FOR UPDATE")
                .bind("name", name)
                .mapToMap()
                .findOne()
                .orElse(null);
        boolean creating = current == null;
        if (creating) {
            Validation.validate(new NewSparkPoolName(name));
        }
        SparkPoolInput in = Validation.merge(body, creating ? Map.of("maxConcurrency", 8) : sparkPoolJson(current, null), SparkPoolInput.class);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("name", name);
        row.put("max_concurrency", in.maxConcurrency() == null ? 0 : in.maxConcurrency());
        if (creating) {
            Sql.insert(h, "uqp_spark_pool", row);
        }
        else {
            Sql.update(h, "uqp_spark_pool", row, Set.of("name"));
        }
        audit.record(h, user.account(), creating ? "CREATE" : "UPDATE", "spark-pool", name,
                AuditLog.change(creating ? null : sparkPoolJson(current, null), sparkPoolJson(row, null)));
        return Map.of("status", "ok", "name", name);
    }

    /** A pool that resource groups, Adapter groups or a tenant's allow-list still name stays. */
    Map<String, Object> deleteSparkPool(Handle h, ConsoleUser user, String name)
    {
        user.requirePlatformAdmin("删除 Spark Engine");
        Map<String, Object> current = h.createQuery("SELECT * FROM uqp_spark_pool WHERE name = :name FOR UPDATE")
                .bind("name", name)
                .mapToMap()
                .findOne()
                .orElseThrow(() -> ApiException.notFound("Spark Engine " + name + " 不存在"));
        List<String> groups = h.createQuery("SELECT name FROM uqp_resource_group WHERE spark_pool = :name ORDER BY name")
                .bind("name", name).mapTo(String.class).list();
        List<String> adapterGroups = h.createQuery("SELECT name FROM uqp_adapter_group WHERE spark_pool = :name ORDER BY name")
                .bind("name", name).mapTo(String.class).list();
        List<String> tenants = Tenants.tenantsAllowing(h, Tenants.SPARK, name);
        if (!groups.isEmpty() || !adapterGroups.isEmpty() || !tenants.isEmpty()) {
            List<String> reasons = new ArrayList<>();
            if (!groups.isEmpty()) {
                reasons.add("资源组 " + String.join("、", groups) + " 的 Spark 查询在这个 Engine 里跑");
            }
            if (!adapterGroups.isEmpty()) {
                reasons.add("Proxy 组 " + String.join("、", adapterGroups) + " 属于这个 Engine");
            }
            if (!tenants.isEmpty()) {
                reasons.add("租户 " + String.join("、", tenants) + " 的允许清单里有它");
            }
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("resourceGroups", groups);
            details.put("adapterGroups", adapterGroups);
            details.put("tenants", tenants);
            throw new ApiException(409, "IN_USE", "Spark Engine " + name + " 还在用：" + String.join("；", reasons) + "。先改掉这些再删除", null, details);
        }
        h.createUpdate("DELETE FROM uqp_spark_pool WHERE name = :name").bind("name", name).execute();
        audit.record(h, user.account(), "DELETE", "spark-pool", name, AuditLog.change(sparkPoolJson(current, null), null));
        return Map.of("status", "ok", "name", name);
    }

    /** TCP connectivity probe for a Spark Connect endpoint ({@code sc://host:port}); never touches Kubernetes. */
    private Object probeSparkPool(Request req)
            throws IOException
    {
        SparkProbeInput in = Validation.bind(req.json(), SparkProbeInput.class);
        return probeSparkEndpoint(in.endpoint().trim());
    }

    Map<String, Object> probeSparkEndpoint(String raw)
    {
        if (!raw.startsWith("sc://")) {
            throw ApiException.invalid("endpoint", "Spark Connect 地址必须以 sc:// 开头（例如 sc://spark-pool-a:15002）");
        }
        URI uri;
        try {
            uri = URI.create(raw);
        }
        catch (IllegalArgumentException e) {
            throw ApiException.invalid("endpoint", "Spark Connect 地址格式不对");
        }
        String host = uri.getHost();
        int port = uri.getPort() > 0 ? uri.getPort() : 15002;
        if (host == null || host.isBlank() || port < 1 || port > 65535) {
            throw ApiException.invalid("endpoint", "地址缺少有效主机名或端口（1~65535）");
        }
        InetAddress resolved;
        try {
            resolved = SafeOutboundHttp.validateOutboundTarget(host);
        }
        catch (IllegalArgumentException e) {
            throw ApiException.invalid("endpoint", "Spark Connect 地址未通过安全校验：" + e.getMessage());
        }
        long started = System.nanoTime();
        boolean reachable = false;
        String message;
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(resolved, port), 2000);
            reachable = true;
            message = "TCP 连通正常";
        }
        catch (SocketTimeoutException e) {
            message = "连接超时（2 秒内未建立 TCP 连接）";
        }
        catch (UnknownHostException e) {
            message = "无法解析主机名";
        }
        catch (ConnectException e) {
            message = "目标端口拒绝连接";
        }
        catch (IOException e) {
            message = "TCP 连接不可达";
        }
        long latencyMs = (System.nanoTime() - started) / 1_000_000L;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("endpoint", raw);
        out.put("host", host);
        out.put("port", port);
        out.put("reachable", reachable);
        out.put("latencyMs", latencyMs);
        out.put("message", message);
        return out;
    }

    // ------------------------------------------------------------------ 单查询上限（全局与租户覆盖）

    private static Map<String, Object> queryCeilingState(Handle h)
    {
        Map<String, Object> out = QueryCeiling.loadOrDefaults(h).json();
        out.put("tenantCeilings", h.createQuery("SELECT tenant, trino_max_run_time_sec, spark_max_run_time_sec FROM uqp_tenant_query_ceiling ORDER BY tenant")
                .mapToMap()
                .map(ProtectionHandler::tenantCeilingJson)
                .list());
        return out;
    }

    private static Map<String, Object> tenantCeilingJson(Map<String, Object> row)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("tenant", row.get("tenant"));
        m.put("trinoMaxRunTimeSec", Rows.intOrNull(row.get("trino_max_run_time_sec")));
        m.put("sparkMaxRunTimeSec", Rows.intOrNull(row.get("spark_max_run_time_sec")));
        return m;
    }

    private static Optional<Map<String, Object>> tenantCeilingRow(Handle h, String tenant)
    {
        return h.createQuery("SELECT * FROM uqp_tenant_query_ceiling WHERE tenant = :tenant FOR UPDATE")
                .bind("tenant", tenant)
                .mapToMap()
                .findOne();
    }

    static TenantCeilingInput checkTenantCeilingInput(JsonNode body)
    {
        TenantCeilingInput raw = Validation.bind(body, TenantCeilingInput.class);
        String tenant = raw.tenant().trim();
        if ("*".equals(tenant) || Tenants.PUBLIC.equals(tenant)) {
            throw ApiException.invalid("tenant", "全局与 public 共享默认沿用平台全局单查询上限，无需单独设置租户覆盖");
        }
        if (tenant.contains("/")) {
            throw ApiException.invalid("tenant", "租户标识不能包含 /");
        }
        if (raw.trinoMaxRunTimeSec() == null && raw.sparkMaxRunTimeSec() == null) {
            throw ApiException.invalid("trinoMaxRunTimeSec", "Trino 上限和 Spark 上限至少填写一项；若均沿用全局请直接删除该租户覆盖");
        }
        return new TenantCeilingInput(tenant, raw.trinoMaxRunTimeSec(), raw.sparkMaxRunTimeSec());
    }

    Map<String, Object> saveAnyCeiling(Handle h, ConsoleUser user, JsonNode body)
    {
        if (body != null && body.has("tenant") && !body.get("tenant").isNull() && !body.get("tenant").asText("").isBlank()) {
            return saveTenantCeiling(h, user, body);
        }
        return saveCeiling(h, user, body);
    }

    /**
     * The gateway sends, for each query, the smaller of the resource group's run-time limit and this ceiling (the
     * ceiling when the group leaves it empty), so no group needs to be checked against it.
     */
    Map<String, Object> saveCeiling(Handle h, ConsoleUser user, JsonNode body)
    {
        user.requirePlatformAdmin("修改平台单查询上限");
        QueryCeiling before = h.createQuery("SELECT * FROM uqp_query_ceiling WHERE id = 1 FOR UPDATE").mapToMap().findOne()
                .map(QueryCeiling::fromRow)
                .orElse(QueryCeiling.DEFAULTS);
        QueryCeiling after = QueryCeiling.fromBody(body, before);
        h.createUpdate("""
                        INSERT INTO uqp_query_ceiling (id, trino_max_run_time_sec, spark_max_run_time_sec) VALUES (1, :t, :s)
                        ON CONFLICT (id) DO UPDATE SET trino_max_run_time_sec = EXCLUDED.trino_max_run_time_sec, spark_max_run_time_sec = EXCLUDED.spark_max_run_time_sec
                        """)
                .bind("t", after.trinoMaxRunTimeSec())
                .bind("s", after.sparkMaxRunTimeSec())
                .execute();
        audit.record(h, user.account(), "UPDATE", "query-ceiling", "platform", AuditLog.change(before.json(), after.json()));
        Map<String, Object> out = new LinkedHashMap<>(after.json());
        out.put("status", "ok");
        return out;
    }

    Map<String, Object> saveTenantCeiling(Handle h, ConsoleUser user, JsonNode body)
    {
        user.requirePlatformAdmin("修改租户单查询上限");
        TenantCeilingInput in = checkTenantCeilingInput(body);
        Tenants.requireExists(h, in.tenant(), "tenant");
        Map<String, Object> current = tenantCeilingRow(h, in.tenant()).orElse(null);
        boolean creating = current == null;
        h.createUpdate("""
                        INSERT INTO uqp_tenant_query_ceiling (tenant, trino_max_run_time_sec, spark_max_run_time_sec, updated_by, updated_at)
                        VALUES (:tenant, :trino, :spark, :by, CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC')
                        ON CONFLICT (tenant) DO UPDATE SET
                            trino_max_run_time_sec = EXCLUDED.trino_max_run_time_sec,
                            spark_max_run_time_sec = EXCLUDED.spark_max_run_time_sec,
                            updated_by = EXCLUDED.updated_by,
                            updated_at = CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC'
                        """)
                .bind("tenant", in.tenant())
                .bindByType("trino", in.trinoMaxRunTimeSec(), Integer.class)
                .bindByType("spark", in.sparkMaxRunTimeSec(), Integer.class)
                .bind("by", user.account())
                .execute();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("tenant", in.tenant());
        row.put("trino_max_run_time_sec", in.trinoMaxRunTimeSec());
        row.put("spark_max_run_time_sec", in.sparkMaxRunTimeSec());
        Map<String, Object> after = tenantCeilingJson(row);
        audit.record(h, user.account(), creating ? "CREATE" : "UPDATE", "tenant-query-ceiling", in.tenant(),
                AuditLog.change(creating ? null : tenantCeilingJson(current), after));
        Map<String, Object> out = new LinkedHashMap<>(after);
        out.put("status", "ok");
        return out;
    }

    Map<String, Object> deleteTenantCeiling(Handle h, ConsoleUser user, String rawTenant)
    {
        user.requirePlatformAdmin("恢复租户全局默认单查询上限");
        String tenant = rawTenant == null ? "" : rawTenant.trim();
        if (tenant.isEmpty() || "*".equals(tenant) || Tenants.PUBLIC.equals(tenant)) {
            throw ApiException.invalid("tenant", "平台全局与 public 不存在可删除的租户覆盖");
        }
        Map<String, Object> current = tenantCeilingRow(h, tenant)
                .orElseThrow(() -> ApiException.notFound("租户 " + tenant + " 没有单独的单查询上限覆盖"));
        h.createUpdate("DELETE FROM uqp_tenant_query_ceiling WHERE tenant = :tenant").bind("tenant", tenant).execute();
        audit.record(h, user.account(), "DELETE", "tenant-query-ceiling", tenant, AuditLog.change(tenantCeilingJson(current), null));
        return Map.of("status", "ok", "tenant", tenant);
    }

    // ------------------------------------------------------------------ 护库规则

    private Object listGuardRules(Request req)
    {
        String tenantFilter = req.query("tenant");
        return jdbi.withHandle(h -> {
            String sql;
            if (tenantFilter != null && !tenantFilter.isBlank() && !"ALL".equalsIgnoreCase(tenantFilter.trim())) {
                sql = "SELECT * FROM uqp_guard_rule WHERE tenant = :tenant ORDER BY data_source, workload";
                return Map.of("guardRules", h.createQuery(sql)
                        .bind("tenant", normalizeGuardTenant(tenantFilter))
                        .mapToMap()
                        .map(ProtectionHandler::guardRuleJson)
                        .list());
            }
            sql = "SELECT * FROM uqp_guard_rule ORDER BY CASE WHEN tenant = '*' THEN 0 ELSE 1 END, tenant, data_source, workload";
            return Map.of("guardRules", h.createQuery(sql)
                    .mapToMap()
                    .map(ProtectionHandler::guardRuleJson)
                    .list());
        });
    }

    private static Map<String, Object> guardRuleJson(Map<String, Object> row)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("tenant", Objects.toString(row.get("tenant"), "*"));
        m.put("dataSource", row.get("data_source"));
        m.put("workload", row.get("workload"));
        m.put("maxRunTimeSec", Rows.intOrNull(row.get("max_run_time_sec")));
        m.put("maxRows", Rows.longOrNull(row.get("max_rows")));
        m.put("maxBytes", Rows.longOrNull(row.get("max_bytes")));
        m.put("maxConcurrencyPerInstance", Rows.intOrNull(row.get("max_concurrency_per_instance")));
        return m;
    }

    static String normalizeGuardTenant(String raw)
    {
        if (raw == null || raw.isBlank()) {
            return "*";
        }
        String t = raw.trim();
        if ("*".equals(t)) {
            return "*";
        }
        if (t.contains("/")) {
            throw ApiException.invalid("tenant", "租户标识不能包含 /");
        }
        return t;
    }

    Map<String, Object> saveGuardRule(Handle h, ConsoleUser user, JsonNode body)
    {
        user.requirePlatformAdmin("设置护库规则");
        GuardRuleKey key = Validation.bind(body, GuardRuleKey.class);
        String tenant = normalizeGuardTenant(key.tenant());
        if (!"*".equals(tenant)) {
            Tenants.requireExists(h, tenant, "tenant");
        }
        String dataSource = key.dataSource().trim();
        if (dataSource.contains("/")) {
            throw ApiException.invalid("dataSource", "数据源标识不能包含 /");
        }
        String workload = key.workload().toUpperCase(Locale.ROOT);
        if (!"*".equals(tenant) && "SERVING".equals(workload)) {
            throw ApiException.invalid("workload", "在线入口（SERVING）仅读取全局（*）护库规则，不支持按租户单独配置 SERVING 规则");
        }
        if (!"*".equals(dataSource)) {
            checkGuardedEngine(dataSource, engineOf(h, dataSource));
        }
        Map<String, Object> current = guardRule(h, tenant, dataSource, workload).orElse(null);
        boolean creating = current == null;
        Map<String, Object> defaults = Map.of(
                "maxRunTimeSec", 60,
                "maxRows", 50_000L,
                "maxBytes", 52_428_800L,
                "maxConcurrencyPerInstance", 16);
        GuardRuleInput in = Validation.merge(body, creating ? defaults : guardRuleJson(current), GuardRuleInput.class);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("tenant", tenant);
        row.put("data_source", dataSource);
        row.put("workload", workload);
        row.put("max_run_time_sec", in.maxRunTimeSec());
        row.put("max_rows", in.maxRows());
        row.put("max_bytes", in.maxBytes());
        row.put("max_concurrency_per_instance", in.maxConcurrencyPerInstance());
        if (creating) {
            Sql.insert(h, "uqp_guard_rule", row);
        }
        else {
            Sql.update(h, "uqp_guard_rule", row, Set.of("tenant", "data_source", "workload"));
        }
        String auditId = tenant + "/" + dataSource + "/" + workload;
        audit.record(h, user.account(), creating ? "CREATE" : "UPDATE", "guard-rule", auditId,
                AuditLog.change(creating ? null : guardRuleJson(current), guardRuleJson(row)));
        return Map.of("status", "ok", "tenant", tenant, "dataSource", dataSource, "workload", workload);
    }

    private static Optional<Map<String, Object>> guardRule(Handle h, String tenant, String dataSource, String workload)
    {
        return h.createQuery("SELECT * FROM uqp_guard_rule WHERE tenant = :tenant AND data_source = :ds AND workload = :wl FOR UPDATE")
                .bind("tenant", tenant)
                .bind("ds", dataSource)
                .bind("wl", workload)
                .mapToMap()
                .findOne();
    }

    /**
     * Guard rules protect extension databases only: the gateway sends their caps for db-adapter data sources alone
     * (Trino and Spark queries are limited by the resource group).
     *
     * @param engine the data source's engine, or null when it does not exist
     */
    static void checkGuardedEngine(String dataSource, String engine)
    {
        if (engine == null) {
            throw ApiException.invalid("dataSource", "数据源 " + dataSource + " 不存在；要对其余所有数据源生效请填 *");
        }
        if (!DB_ENGINES.contains(engine.trim().toUpperCase(Locale.ROOT))) {
            throw ApiException.invalid("dataSource", "护库规则只管 MySQL、ClickHouse、Doris 这类扩展库；数据源 " + dataSource
                    + " 是 " + engine + "，它的单个查询上限在「资源组」里设");
        }
    }

    private static String engineOf(Handle h, String cid)
    {
        return h.createQuery("SELECT engine FROM uqp_datasource WHERE cid = :cid")
                .bind("cid", cid)
                .mapTo(String.class)
                .findOne()
                .orElse(null);
    }

    private Object deleteGuardRule(Request req)
    {
        String tenant = normalizeGuardTenant(req.query("tenant"));
        String dataSource = req.query("dataSource");
        String workloadParam = req.query("workload");
        if (dataSource == null) {
            throw ApiException.invalid("dataSource", "请指明要删除哪个数据源的护库规则");
        }
        if (workloadParam == null) {
            throw ApiException.invalid("workload", "请指明要删除哪个负载类型的护库规则");
        }
        String workload = workloadParam.toUpperCase(Locale.ROOT);
        return jdbi.inTransaction(h -> deleteGuardRule(h, req.user(), tenant, dataSource.trim(), workload));
    }

    Map<String, Object> deleteGuardRule(Handle h, ConsoleUser user, String tenant, String dataSource, String workload)
    {
        user.requirePlatformAdmin("删除护库规则");
        if ("*".equals(tenant) && "*".equals(dataSource) && "*".equals(workload)) {
            throw ApiException.invalid("dataSource", "全局兜底规则（全局 · 其余数据源 · 其余负载类型）不能删除，请直接编辑调整");
        }
        Map<String, Object> current = guardRule(h, tenant, dataSource, workload)
                .orElseThrow(() -> ApiException.notFound("没有作用域 " + ("*".equals(tenant) ? "全局" : tenant)
                        + "、数据源 " + dataSource + "、负载类型 " + workload + " 的护库规则"));
        h.createUpdate("DELETE FROM uqp_guard_rule WHERE tenant = :tenant AND data_source = :ds AND workload = :wl")
                .bind("tenant", tenant)
                .bind("ds", dataSource)
                .bind("wl", workload)
                .execute();
        audit.record(h, user.account(), "DELETE", "guard-rule", tenant + "/" + dataSource + "/" + workload,
                AuditLog.change(guardRuleJson(current), null));
        return Map.of("status", "ok", "tenant", tenant, "dataSource", dataSource, "workload", workload);
    }

    // ------------------------------------------------------------------ Proxy 组

    private Object listAdapterGroups(Request req)
    {
        return jdbi.withHandle(h -> Map.of("adapterGroups",
                h.createQuery("SELECT name, group_slug, kind, entry, spark_pool, stateful_set, headless_service, port, strategy, owner_tenant FROM uqp_adapter_group ORDER BY name")
                        .mapToMap()
                        .map(Rows::camelize)
                        .list()));
    }

    /**
     * Registers a new adapter group (Spark or DB) for Kubernetes StatefulSet discovery.
     */
    Map<String, Object> createAdapterGroup(Handle h, ConsoleUser user, JsonNode body)
    {
        user.requirePlatformAdmin("登记新 Proxy 组");
        NewAdapterGroupInput in = Validation.bind(body, NewAdapterGroupInput.class);
        String name = in.name();
        String groupSlug = in.groupSlug();
        String kind = in.kind().toUpperCase(Locale.ROOT);
        String entry;
        String sparkPool;
        if ("SPARK".equals(kind)) {
            String rawEntry = in.entry() == null ? "analytic" : in.entry().toLowerCase(Locale.ROOT);
            if (!"analytic".equals(rawEntry)) {
                throw ApiException.invalid("entry", "Spark Proxy 组只支持分析入口（analytic），不支持在线入口（serving）");
            }
            entry = "analytic";
            sparkPool = in.sparkPool();
            if (sparkPool == null) {
                throw ApiException.invalid("sparkPool", "Spark Proxy 组必须绑定一个 Spark Engine");
            }
        }
        else {
            if (in.entry() == null) {
                throw ApiException.invalid("entry", "DB Proxy 组必须指明入口（analytic 或 serving）");
            }
            entry = in.entry().toLowerCase(Locale.ROOT);
            sparkPool = null;
        }
        String statefulSet = in.statefulSet();
        String headlessService = in.headlessService();
        int port = in.port() == null ? 8080 : in.port();
        String strategy = in.strategy() == null ? "ROUND_ROBIN" : in.strategy().toUpperCase(Locale.ROOT);
        String ownerTenant = in.ownerTenant();
        if (ownerTenant != null && Tenants.PUBLIC.equals(ownerTenant)) {
            throw ApiException.invalid("ownerTenant", "共享 Proxy 组请留空归属租户，无需绑定 public");
        }

        if (h.createQuery("SELECT 1 FROM uqp_adapter_group WHERE name = :name")
                .bind("name", name)
                .mapTo(Integer.class)
                .findOne()
                .isPresent()) {
            throw new ApiException(409, "NAME_TAKEN", "Proxy 组名称 " + name + " 已存在", "name", Map.of());
        }
        if (h.createQuery("SELECT 1 FROM uqp_adapter_group WHERE group_slug = :slug")
                .bind("slug", groupSlug)
                .mapTo(Integer.class)
                .findOne()
                .isPresent()) {
            throw new ApiException(409, "SLUG_TAKEN", "Proxy 组短码 " + groupSlug + " 已存在", "groupSlug", Map.of());
        }
        if ("SPARK".equals(kind)) {
            boolean poolExists = h.createQuery("SELECT 1 FROM uqp_spark_pool WHERE name = :pool")
                    .bind("pool", sparkPool)
                    .mapTo(Integer.class)
                    .findOne()
                    .isPresent();
            if (!poolExists) {
                throw ApiException.invalid("sparkPool", "Spark Engine " + sparkPool + " 不存在，请先添加该 Spark Engine");
            }
            Optional<String> existingForPool = h.createQuery(
                            "SELECT name FROM uqp_adapter_group WHERE kind = 'SPARK' AND spark_pool = :pool LIMIT 1")
                    .bind("pool", sparkPool)
                    .mapTo(String.class)
                    .findOne();
            if (existingForPool.isPresent()) {
                throw new ApiException(409, "SPARK_POOL_TAKEN",
                        "Spark Engine " + sparkPool + " 已绑定到 Proxy 组 " + existingForPool.get() + "，不能重复绑定",
                        "sparkPool", Map.of());
            }
        }
        if (ownerTenant != null) {
            Tenants.requireExists(h, ownerTenant, "ownerTenant");
        }

        Map<String, Object> row = new LinkedHashMap<>();
        row.put("name", name);
        row.put("group_slug", groupSlug);
        row.put("kind", kind);
        row.put("entry", entry);
        row.put("spark_pool", sparkPool);
        row.put("stateful_set", statefulSet);
        row.put("headless_service", headlessService);
        row.put("port", port);
        row.put("strategy", strategy);
        row.put("owner_tenant", ownerTenant);
        Sql.insert(h, "uqp_adapter_group", row);

        Map<String, Object> createdJson = Rows.camelize(row);
        audit.record(h, user.account(), "CREATE", "adapter-group", name, AuditLog.change(null, createdJson));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "ok");
        out.put("adapterGroup", createdJson);
        return out;
    }

    /**
     * Deletes an adapter group (and its per-instance caps) when no data source references it.
     */
    Map<String, Object> deleteAdapterGroup(Handle h, ConsoleUser user, String rawName)
    {
        user.requirePlatformAdmin("删除 Proxy 组");
        String name = rawName == null ? "" : rawName.trim();
        if (name.isEmpty()) {
            throw ApiException.invalid("name", "Proxy 组名称不能为空");
        }
        Map<String, Object> current = h.createQuery(
                        "SELECT name, group_slug, kind, entry, spark_pool, stateful_set, headless_service, port, strategy, owner_tenant "
                                + "FROM uqp_adapter_group WHERE name = :name FOR UPDATE")
                .bind("name", name)
                .mapToMap()
                .findOne()
                .orElseThrow(() -> ApiException.notFound("Proxy 组 " + name + " 不存在"));
        List<Map<String, Object>> refs = h.createQuery(
                        "SELECT cid, name FROM uqp_datasource WHERE adapter_group_analytic = :name OR adapter_group_serving = :name ORDER BY cid")
                .bind("name", name)
                .mapToMap()
                .list();
        if (!refs.isEmpty()) {
            List<String> labels = new ArrayList<>();
            List<String> cids = new ArrayList<>();
            for (Map<String, Object> r : refs) {
                String cid = Objects.toString(r.get("cid"), "");
                String dsName = Rows.text(r.get("name"));
                cids.add(cid);
                labels.add(dsName == null || dsName.equals(cid) ? cid : cid + "（" + dsName + "）");
            }
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("dataSources", cids);
            throw new ApiException(409, "IN_USE",
                    "Proxy 组 " + name + " 还在被数据源使用：" + String.join("、", labels) + "。请先修改这些数据源后再删除",
                    null, details);
        }
        h.createUpdate("DELETE FROM uqp_adapter_cap WHERE adapter_group = :name")
                .bind("name", name)
                .execute();
        h.createUpdate("DELETE FROM uqp_adapter_group WHERE name = :name")
                .bind("name", name)
                .execute();
        audit.record(h, user.account(), "DELETE", "adapter-group", name, AuditLog.change(Rows.camelize(current), null));
        return Map.of("status", "ok", "name", name);
    }

    /**
     * Scheduling strategy ({@code ROUND_ROBIN} or {@code RANDOM}) and optional dedicated {@code ownerTenant} (empty/null
     * for shared pool; when set, pool-scoped adapter credentials can only read datasources granted to that tenant).
     */
    Map<String, Object> saveAdapterGroup(Handle h, ConsoleUser user, JsonNode body)
    {
        user.requirePlatformAdmin("设置 Proxy 组");
        AdapterGroupInput in = Validation.bind(body, AdapterGroupInput.class);
        String name = in.name();
        String strategy = in.strategy().toUpperCase(Locale.ROOT);
        Map<String, Object> current = h.createQuery("SELECT name, strategy, owner_tenant FROM uqp_adapter_group WHERE name = :name FOR UPDATE")
                .bind("name", name)
                .mapToMap()
                .findOne()
                .orElseThrow(() -> ApiException.notFound("Proxy 组 " + name + " 不存在；Proxy 组随部署登记"));
        String prevOwner = Rows.text(current.get("owner_tenant"));
        String ownerTenant = prevOwner;
        if (body.has("ownerTenant")) {
            String raw = in.ownerTenant();
            if (raw == null || raw.isBlank()) {
                ownerTenant = null;
            }
            else {
                ownerTenant = raw.trim();
                if (Tenants.PUBLIC.equals(ownerTenant)) {
                    throw ApiException.invalid("ownerTenant", "共享 Proxy 组请留空归属租户，无需绑定 public");
                }
                Tenants.requireExists(h, ownerTenant, "ownerTenant");
            }
        }
        h.createUpdate("UPDATE uqp_adapter_group SET strategy = :s, owner_tenant = :owner WHERE name = :name")
                .bind("s", strategy)
                .bind("owner", ownerTenant)
                .bind("name", name)
                .execute();
        Map<String, Object> beforeAudit = new LinkedHashMap<>();
        beforeAudit.put("strategy", Objects.toString(current.get("strategy"), ""));
        beforeAudit.put("ownerTenant", prevOwner);
        Map<String, Object> afterAudit = new LinkedHashMap<>();
        afterAudit.put("strategy", strategy);
        afterAudit.put("ownerTenant", ownerTenant);
        audit.record(h, user.account(), "UPDATE", "adapter-group", name, AuditLog.change(beforeAudit, afterAudit));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "ok");
        out.put("name", name);
        out.put("strategy", strategy);
        out.put("ownerTenant", ownerTenant);
        return out;
    }

    static String adapterStrategy(String value)
    {
        String trimmed = value == null ? null : value.trim();
        return Validation.validate(new StrategyOnly(trimmed)).strategy().toUpperCase(Locale.ROOT);
    }

    // ------------------------------------------------------------------ 每台 Proxy 的并发上限

    private Object listAdapterCaps(Request req)
    {
        return jdbi.withHandle(h -> Map.of("adapterCaps",
                h.createQuery("SELECT adapter_group, data_source, max_concurrency_per_instance FROM uqp_adapter_cap ORDER BY adapter_group, data_source")
                        .mapToMap()
                        .map(ProtectionHandler::adapterCapJson)
                        .list()));
    }

    private static Map<String, Object> adapterCapJson(Map<String, Object> row)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("adapterGroup", row.get("adapter_group"));
        m.put("dataSource", row.get("data_source"));
        m.put("maxConcurrencyPerInstance", Rows.intOrNull(row.get("max_concurrency_per_instance")));
        return m;
    }

    /**
     * Upsert by (adapter group, data source). The gateway sends, as each query's per-instance cap, the cap for
     * (group, cid), else (group, *), else the guard rule's (extension databases) or 20 (Spark).
     */
    Map<String, Object> saveAdapterCap(Handle h, ConsoleUser user, JsonNode body)
    {
        user.requirePlatformAdmin("设置每台 Proxy 的并发上限");
        AdapterCapKey key = Validation.bind(body, AdapterCapKey.class);
        String group = key.adapterGroup();
        String dataSource = key.dataSource();
        Map<String, Object> groupRow = h.createQuery("SELECT name, kind FROM uqp_adapter_group WHERE name = :name")
                .bind("name", group)
                .mapToMap()
                .findOne()
                .orElseThrow(() -> ApiException.invalid("adapterGroup", "Proxy 组 " + group + " 不存在"));
        if (!"*".equals(dataSource)) {
            Map<String, Object> ds = h.createQuery("SELECT cid, engine, adapter_group_analytic, adapter_group_serving FROM uqp_datasource WHERE cid = :cid")
                    .bind("cid", dataSource)
                    .mapToMap()
                    .findOne()
                    .orElse(null);
            checkCapTarget(group, Objects.toString(groupRow.get("kind"), ""), dataSource, ds);
        }
        Map<String, Object> current = adapterCap(h, group, dataSource).orElse(null);
        boolean creating = current == null;
        AdapterCapInput in = Validation.merge(body, creating ? Map.of("maxConcurrencyPerInstance", 10) : adapterCapJson(current), AdapterCapInput.class);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("adapter_group", group);
        row.put("data_source", dataSource);
        row.put("max_concurrency_per_instance", in.maxConcurrencyPerInstance());
        if (creating) {
            Sql.insert(h, "uqp_adapter_cap", row);
        }
        else {
            Sql.update(h, "uqp_adapter_cap", row, Set.of("adapter_group", "data_source"));
        }
        audit.record(h, user.account(), creating ? "CREATE" : "UPDATE", "adapter-cap", group + "/" + dataSource,
                AuditLog.change(creating ? null : adapterCapJson(current), adapterCapJson(row)));
        return Map.of("status", "ok", "adapterGroup", group, "dataSource", dataSource);
    }

    private static Optional<Map<String, Object>> adapterCap(Handle h, String group, String dataSource)
    {
        return h.createQuery("SELECT * FROM uqp_adapter_cap WHERE adapter_group = :g AND data_source = :ds FOR UPDATE")
                .bind("g", group)
                .bind("ds", dataSource)
                .mapToMap()
                .findOne();
    }

    /**
     * A cap for one data source must name one whose queries can reach the group: an extension database routed through
     * the db group (analytic or website), or a Spark data source for a Spark group.
     *
     * @param ds the data source row (cid, engine, adapter_group_analytic, adapter_group_serving), or null
     */
    static void checkCapTarget(String group, String kind, String dataSource, Map<String, Object> ds)
    {
        if (ds == null) {
            throw ApiException.invalid("dataSource", "数据源 " + dataSource + " 不存在；要对这个 Proxy 组的所有数据源生效请填 *");
        }
        String engine = Objects.toString(ds.get("engine"), "").trim().toUpperCase(Locale.ROOT);
        if ("SPARK".equalsIgnoreCase(kind.trim())) {
            if (!"SPARK".equals(engine)) {
                throw ApiException.invalid("dataSource", "Proxy 组 " + group + " 接的是 Spark，数据源 " + dataSource + " 是 " + engine + "，查询不会经过它");
            }
            return;
        }
        if (!group.equals(Rows.text(ds.get("adapter_group_analytic"))) && !group.equals(Rows.text(ds.get("adapter_group_serving")))) {
            throw ApiException.invalid("dataSource", "数据源 " + dataSource + " 的查询不经过 Proxy 组 " + group + "；先在「数据源」里把它指到这个组，或换一个数据源");
        }
    }

    private Object deleteAdapterCap(Request req)
    {
        String group = req.query("adapterGroup");
        String dataSource = req.query("dataSource");
        if (group == null) {
            throw ApiException.invalid("adapterGroup", "请指明 Proxy 组");
        }
        if (dataSource == null) {
            throw ApiException.invalid("dataSource", "请指明数据源（* 表示这个组的其余数据源）");
        }
        return jdbi.inTransaction(h -> deleteAdapterCap(h, req.user(), group, dataSource));
    }

    Map<String, Object> deleteAdapterCap(Handle h, ConsoleUser user, String group, String dataSource)
    {
        user.requirePlatformAdmin("删除每台 Proxy 的并发上限");
        Map<String, Object> current = adapterCap(h, group, dataSource)
                .orElseThrow(() -> ApiException.notFound("Proxy 组 " + group + " 没有数据源 " + dataSource + " 的并发上限"));
        h.createUpdate("DELETE FROM uqp_adapter_cap WHERE adapter_group = :g AND data_source = :ds")
                .bind("g", group)
                .bind("ds", dataSource)
                .execute();
        audit.record(h, user.account(), "DELETE", "adapter-cap", group + "/" + dataSource, AuditLog.change(adapterCapJson(current), null));
        return Map.of("status", "ok", "adapterGroup", group, "dataSource", dataSource);
    }
}
