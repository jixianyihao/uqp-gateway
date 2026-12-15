package io.uqp.console.api;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.console.auth.ConsoleUser;
import io.uqp.console.clients.GatewayClient;
import io.uqp.console.db.Rows;
import io.uqp.console.http.Request;
import io.uqp.console.http.Router;
import io.uqp.console.policy.QuotaOverride;
import io.uqp.console.policy.ResourceGroup;
import io.uqp.console.policy.ResourceGroupMatcher;
import io.uqp.console.tenant.Tenants;
import io.uqp.console.tenant.Tenants.Tenant;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static io.uqp.console.http.Router.Access.ADMIN;

/**
 * 概览: each tenant's running queries on Trino and on Spark next to its quotas; every resource group with its limits,
 * the limits in force after whole-group temporary raises, and current usage from the gateway (one call per tenant and
 * per group, all at once); Spark pool load (platform admins); a few counts. A tenant admin sees his tenants only.
 */
public final class OverviewHandler
{
    private static final Logger log = LoggerFactory.getLogger(OverviewHandler.class);

    record Data(
            List<Tenant> tenants,
            Map<String, ResourceGroup> groups,
            List<QuotaOverride> overrides,
            List<Map<String, Object>> sparkPools,
            Map<String, Object> counts,
            String trinoRoutingMode) {}

    private record Answer(JsonNode json, String error) {}

    private record CachedOverview(long expiresAtNanos, Map<String, Object> payload) {}

    private static final long CACHE_TTL_NS = TimeUnit.SECONDS.toNanos(5);
    private static final int MAX_CACHE_ENTRIES = 64;
    private static final int MAX_GATEWAY_CONCURRENCY = 8;

    private final Jdbi jdbi;
    private final GatewayClient gateway;
    private final int reloadSeconds;
    private final ConcurrentHashMap<String, CachedOverview> cache = new ConcurrentHashMap<>();
    private final Semaphore gatewayPermits = new Semaphore(MAX_GATEWAY_CONCURRENCY);

    /**
     * @param reloadSeconds how often the gateways re-read the configuration, shown as "保存后约 N 秒生效"
     */
    public OverviewHandler(Jdbi jdbi, GatewayClient gateway, int reloadSeconds)
    {
        this.jdbi = jdbi;
        this.gateway = gateway;
        this.reloadSeconds = reloadSeconds;
    }

    public void register(Router router)
    {
        router.get("/api/v1/overview", ADMIN, this::overview);
    }

    static String cacheKey(ConsoleUser user, String only)
    {
        if (user.platformAdmin()) {
            return "P:" + (only == null ? "*" : only);
        }
        String tenants = user.tenants().stream().sorted().collect(Collectors.joining(","));
        return "T:" + user.account() + ":[" + tenants + "]:" + (only == null ? "*" : only);
    }

    private Object overview(Request req)
    {
        ConsoleUser user = req.user();
        String only = user.listFilter(req.query("tenant"));
        return overview(user, only, () -> loadData(user, only));
    }

    private Data loadData(ConsoleUser user, String only)
    {
        return jdbi.withHandle(h -> {
            List<Tenant> tenants = Tenants.all(h).stream()
                    .filter(t -> user.canSee(t.id()) && (only == null || only.equals(t.id())))
                    .toList();
            Set<String> ids = tenants.stream().map(Tenant::id).collect(Collectors.toSet());
            Map<String, ResourceGroup> groups = new LinkedHashMap<>();
            Governance.groups(h).forEach((name, g) -> {
                if (ids.contains(g.tenant())) {
                    groups.put(name, g);
                }
            });
            String routingMode = h.createQuery("SELECT mode FROM uqp_trino_routing_policy WHERE id = 1")
                    .mapTo(String.class)
                    .findOne()
                    .orElse("OFF");
            return new Data(tenants, groups, Governance.activeOverrides(h),
                    user.platformAdmin() && only == null ? h.createQuery("SELECT name, max_concurrency FROM uqp_spark_pool ORDER BY name").mapToMap().list() : List.of(),
                    counts(h, user.platformAdmin() && only == null ? null : ids),
                    routingMode);
        });
    }

    Map<String, Object> overview(ConsoleUser user, String only, Supplier<Data> dataLoader)
    {
        String cacheKey = cacheKey(user, only);
        long nowNs = System.nanoTime();
        CachedOverview cached = cache.get(cacheKey);
        if (cached != null && nowNs < cached.expiresAtNanos()) {
            return cached.payload();
        }
        Data data = dataLoader.get();
        Instant now = Instant.now();
        List<ResourceGroup> groups = new ArrayList<>(data.groups().values());
        groups.sort(Comparator.comparing(ResourceGroup::tenant).thenComparing((ResourceGroup g) -> !g.isDefault()).thenComparing(ResourceGroup::name));

        List<Map<String, Object>> tenantRows = new ArrayList<>();
        List<Map<String, Object>> groupRows = new ArrayList<>();
        List<Map<String, Object>> poolRows = new ArrayList<>();
        boolean hadUsageError = false;
        try (ExecutorService calls = Executors.newVirtualThreadPerTaskExecutor()) {
            Map<String, Future<GatewayClient.Result>> tenantUsage = new LinkedHashMap<>();
            for (Tenant t : data.tenants()) {
                tenantUsage.put(t.id(), calls.submit(() -> boundedGatewayGet("/uqp/v1/usage?tenant=" + GatewayClient.encode(t.id()))));
            }
            Map<String, Future<GatewayClient.Result>> groupUsage = new LinkedHashMap<>();
            for (ResourceGroup g : groups) {
                groupUsage.put(g.name(), calls.submit(() -> boundedGatewayGet("/uqp/v1/usage?rg=" + GatewayClient.encode(g.name()))));
            }
            Map<String, Future<GatewayClient.Result>> poolUsage = new LinkedHashMap<>();
            for (Map<String, Object> pool : data.sparkPools()) {
                String name = pool.get("name").toString();
                poolUsage.put(name, calls.submit(() -> boundedGatewayGet("/uqp/v1/usage?sparkPool=" + GatewayClient.encode(name))));
            }

            for (Tenant t : data.tenants()) {
                Answer answer = await(tenantUsage.get(t.id()));
                JsonNode json = answer.json();
                boolean known = json != null && json.has("trinoConcurrency") && json.has("sparkConcurrency");
                if (answer.error() != null || !known) {
                    hadUsageError = true;
                }
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", t.id());
                row.put("name", t.name());
                row.put("vipTier", t.vipTier());
                row.put("isolation", t.isolation());
                row.put("trinoQuota", t.trinoQuota());
                row.put("sparkQuota", t.sparkQuota());
                row.put("trinoConcurrency", known ? json.get("trinoConcurrency").asLong() : null);
                row.put("sparkConcurrency", known ? json.get("sparkConcurrency").asLong() : null);
                row.put("usageError", known ? null : answer.error() != null ? answer.error() : "网关还没有按租户计数，暂时看不到在跑数");
                tenantRows.add(row);
            }
            for (ResourceGroup g : groups) {
                ResourceGroupMatcher.Applied applied = ResourceGroupMatcher.applyOverrides(g, data.overrides(), null, now);
                Answer answer = await(groupUsage.get(g.name()));
                if (answer.error() != null) {
                    hadUsageError = true;
                }
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("name", g.name());
                row.put("tenant", g.tenant());
                row.put("isDefault", g.isDefault());
                row.put("sparkPool", g.sparkPool());
                row.put("limits", Governance.limitsJson(g));
                row.put("effectiveLimits", Governance.limitsJson(applied.effective()));
                row.put("activeOverrideIds", applied.overrideIds());
                row.put("usage", answer.json() == null ? null : usage(answer.json()));
                row.put("usageError", answer.error());
                groupRows.add(row);
            }
            for (Map<String, Object> pool : data.sparkPools()) {
                String name = pool.get("name").toString();
                Answer answer = await(poolUsage.get(name));
                if (answer.error() != null) {
                    hadUsageError = true;
                }
                int max = Rows.intOr(pool.get("max_concurrency"), 0);
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("name", name);
                row.put("maxConcurrency", max > 0 ? max : null);
                row.put("concurrency", answer.json() == null || !answer.json().has("sparkPoolConcurrency")
                        ? null : answer.json().get("sparkPoolConcurrency").asLong());
                poolRows.add(row);
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("at", now);
        out.put("reloadSeconds", reloadSeconds);
        out.put("tenants", tenantRows);
        out.put("groups", groupRows);
        out.put("sparkPools", poolRows);
        out.put("counts", data.counts());
        out.put("pendingApprovals", data.counts().get("pendingApprovals"));
        out.put("deliveryPendingApprovals", data.counts().get("deliveryPendingApprovals"));
        out.put("trinoRoutingMode", data.trinoRoutingMode());
        if (!hadUsageError) {
            if (cache.size() >= MAX_CACHE_ENTRIES) {
                long t = System.nanoTime();
                cache.entrySet().removeIf(e -> t >= e.getValue().expiresAtNanos());
                if (cache.size() >= MAX_CACHE_ENTRIES) {
                    cache.clear();
                }
            }
            cache.put(cacheKey, new CachedOverview(System.nanoTime() + CACHE_TTL_NS, out));
        }
        return out;
    }

    private GatewayClient.Result boundedGatewayGet(String path)
            throws IOException, InterruptedException
    {
        if (!gatewayPermits.tryAcquire(2, TimeUnit.SECONDS)) {
            throw new IOException("网关用量探测并发已达上限，请稍后再试");
        }
        try {
            return gateway.get(path);
        }
        finally {
            gatewayPermits.release();
        }
    }

    /** A null scope means the whole platform. An empty scope has no visible tenants. */
    private static Map<String, Object> counts(Handle h, Set<String> tenants)
    {
        String accounts = tenants == null ? "" : " AND sa.tenant IN (<t>)";
        // Match DataSourceHandler.list: shared sources or a grant to any selected tenant, once per source.
        String sources = "";
        if (tenants != null) {
            sources = tenants.isEmpty() ? "WHERE FALSE" : """
                    WHERE NOT EXISTS (SELECT 1 FROM uqp_datasource_tenant_grant g WHERE g.cid = d.cid)
                       OR EXISTS (SELECT 1 FROM uqp_datasource_tenant_grant g WHERE g.cid = d.cid AND g.tenant IN (<t>))
                    """;
        }
        String raises = tenants == null ? "" : " AND COALESCE(o.grant_tenant, g.tenant) IN (<t>)";
        String approvals = tenants == null ? "" : " AND a.tenant IN (<t>)";
        var query = h.createQuery("""
                SELECT
                  (SELECT COUNT(*) FROM uqp_service_account sa WHERE sa.workload <> 'CONSOLE'%s) AS service_accounts,
                  (SELECT COUNT(*) FROM uqp_sa_token t JOIN uqp_service_account sa ON sa.account = t.account
                    WHERE t.revoked_at IS NULL AND t.expires_at > (CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC')%s) AS active_tokens,
                  (SELECT COUNT(*) FROM uqp_datasource d %s) AS data_sources,
                  (SELECT COUNT(*) FROM uqp_quota_override o LEFT JOIN uqp_resource_group g ON g.name = o.resource_group
                    WHERE o.expires_at > (CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC')%s) AS active_overrides,
                  (SELECT COUNT(*) FROM uqp_approval_request a WHERE a.status = 'PENDING'%s) AS pending_approvals,
                  (SELECT COUNT(*) FROM uqp_approval_request a WHERE a.status = 'DELIVERY_PENDING'%s) AS delivery_pending_approvals
                """.formatted(accounts, accounts, sources, raises, approvals, approvals));
        if (tenants != null) {
            query.bindList("t", tenants.isEmpty() ? List.of("") : List.copyOf(tenants));
        }
        Map<String, Object> row = query.mapToMap().one();
        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("serviceAccounts", Rows.longOrNull(row.get("service_accounts")));
        counts.put("activeTokens", Rows.longOrNull(row.get("active_tokens")));
        counts.put("dataSources", Rows.longOrNull(row.get("data_sources")));
        counts.put("activeOverrides", Rows.longOrNull(row.get("active_overrides")));
        counts.put("pendingApprovals", Rows.longOrNull(row.get("pending_approvals")));
        counts.put("deliveryPendingApprovals", Rows.longOrNull(row.get("delivery_pending_approvals")));
        return counts;
    }

    private static Map<String, Object> usage(JsonNode json)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("concurrency", json.path("groupConcurrency").asLong(0));
        m.put("trinoConcurrency", json.path("trinoGroupConcurrency").asLong(0));
        m.put("sparkConcurrency", json.path("sparkGroupConcurrency").asLong(0));
        m.put("dbConcurrency", json.path("dbGroupConcurrency").asLong(0));
        m.put("cpu1dMs", json.path("cpu1dMs").asLong(0));
        m.put("cpu7dMs", json.path("cpu7dMs").asLong(0));
        m.put("spark1dMs", json.path("spark1dMs").asLong(0));
        m.put("spark7dMs", json.path("spark7dMs").asLong(0));
        return m;
    }

    private static Answer await(Future<GatewayClient.Result> future)
    {
        try {
            GatewayClient.Result result = future.get();
            JsonNode json = result.json();
            if (result.ok() && json != null && json.isObject()) {
                return new Answer(json, null);
            }
            return new Answer(null, result.ok() ? "网关返回的用量格式不对" : GatewayClient.explain(result));
        }
        catch (ExecutionException e) {
            if (e.getCause() instanceof IOException) {
                return new Answer(null, "连不上分析网关，暂时看不到用量");
            }
            log.error("Reading usage from the gateway failed", e.getCause());
            return new Answer(null, "取用量时控制台出错，请把时间点告诉平台负责人查看 console 日志");
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Answer(null, "取用量被中断");
        }
    }
}
