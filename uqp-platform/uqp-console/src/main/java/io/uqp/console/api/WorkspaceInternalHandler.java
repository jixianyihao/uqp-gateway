package io.uqp.console.api;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.console.auth.ConsoleUser;
import io.uqp.console.auth.ConsoleUsers;
import io.uqp.console.clients.EnterpriseDirectory;
import io.uqp.console.clients.GatewayClient;
import io.uqp.console.db.Rows;
import io.uqp.console.http.ApiException;
import io.uqp.console.http.Request;
import io.uqp.console.http.Response;
import io.uqp.console.http.Router;
import io.uqp.console.tenant.TenantResolver;
import io.uqp.console.tenant.Tenants;
import org.jdbi.v3.core.Jdbi;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.uqp.console.http.Router.Access.WORKSPACE_TOKEN;

/**
 * Read-only internal bridge for {@code uqp-workspace}, guarded exclusively by the dedicated {@code workspace}
 * internal token. Exposes authoritative tenant resolution, revocation timestamps, admin roles, and real quota/usage
 * summaries without ever exposing {@code uqp_datasource_secret} or master encryption keys.
 */
public final class WorkspaceInternalHandler
{
    private static final Logger log = LoggerFactory.getLogger(WorkspaceInternalHandler.class);
    private static final long DEPT_CACHE_TTL_MS = 5 * 60_000L;
    private static final int MAX_DEPT_CACHE_ENTRIES = 4096;

    private record CachedDept(List<String> deptPath, long cachedAtMs) {}

    private final Jdbi jdbi;
    private final ConsoleUsers users;
    private final EnterpriseDirectory directory;
    private final GatewayClient gateway;
    private final int reloadSeconds;
    private final ZoneOffset dayOffset;
    private final java.util.concurrent.ConcurrentHashMap<String, CachedDept> lastGoodDeptCache = new java.util.concurrent.ConcurrentHashMap<>();

    public WorkspaceInternalHandler(
            Jdbi jdbi,
            ConsoleUsers users,
            EnterpriseDirectory directory,
            GatewayClient gateway,
            int reloadSeconds,
            ZoneOffset dayOffset)
    {
        this.jdbi = jdbi;
        this.users = users;
        this.directory = directory;
        this.gateway = gateway;
        this.reloadSeconds = reloadSeconds;
        this.dayOffset = dayOffset;
    }

    public void register(Router router)
    {
        router.get("/internal/v1/workspace/identity/{account}", WORKSPACE_TOKEN, this::identity)
                .get("/internal/v1/workspace/quota", WORKSPACE_TOKEN, this::quota)
                .get("/internal/v1/workspace/service-accounts", WORKSPACE_TOKEN, this::serviceAccounts);
    }

    List<String> resolveDeptPath(String trimmed)
    {
        if (directory == null) {
            return List.of();
        }
        long now = System.currentTimeMillis();
        try {
            List<String> deptPath = directory.deptPath(trimmed).orElse(List.of());
            if (lastGoodDeptCache.size() >= MAX_DEPT_CACHE_ENTRIES) {
                lastGoodDeptCache.entrySet().removeIf(e -> now - e.getValue().cachedAtMs() > DEPT_CACHE_TTL_MS);
            }
            lastGoodDeptCache.put(trimmed, new CachedDept(deptPath, now));
            return deptPath;
        }
        catch (IOException e) {
            CachedDept cached = lastGoodDeptCache.get(trimmed);
            if (cached != null && now - cached.cachedAtMs() <= DEPT_CACHE_TTL_MS) {
                log.warn("HR deptPath lookup failed for {}; reusing recent cached deptPath ({}ms old): {}",
                        trimmed, now - cached.cachedAtMs(), e.toString());
                return cached.deptPath();
            }
            log.warn("HR deptPath lookup failed for {} with no fresh cache (fail-closed 503): {}", trimmed, e.toString());
            throw new ApiException(503, "HR_UNAVAILABLE", "企业 HR 组织架构服务暂不可用，出于多租户隔离保护拒绝降级归属到公共租户");
        }
    }

    private Object identity(Request req)
    {
        String account = req.path("account");
        if (account == null || account.isBlank()) {
            throw ApiException.invalid("account", "账号不能为空");
        }
        String trimmed = account.trim();
        final List<String> resolvedDeptPath = resolveDeptPath(trimmed);

        ConsoleUser consoleUser = users.of(trimmed);
        List<Map<String, Object>> visibleTenants = consoleUser.hasRole() ? users.visibleTenants(consoleUser) : List.of();

        Map<String, Object> out = jdbi.withHandle(h -> {
            TenantResolver.Snapshot snap = TenantResolver.load(h);
            String tenantId = TenantResolver.resolve(snap, trimmed, false, resolvedDeptPath);

            Optional<Map<String, Object>> tenantRow = h.createQuery(
                            "SELECT id, name, trino_quota, spark_quota FROM uqp_tenant WHERE id = :id")
                    .bind("id", tenantId)
                    .mapToMap()
                    .findOne();
            String tenantName = tenantRow.map(r -> String.valueOf(r.get("name"))).orElse(Tenants.PUBLIC.equals(tenantId) ? "公共租户" : tenantId);
            int trinoQuota = tenantRow.map(r -> Rows.intOr(r.get("trino_quota"), 0)).orElse(0);
            int sparkQuota = tenantRow.map(r -> Rows.intOr(r.get("spark_quota"), 0)).orElse(0);

            String vipTier = "NONE";
            try {
                vipTier = h.createQuery("SELECT vip_tier FROM uqp_tenant WHERE id = :id")
                        .bind("id", tenantId)
                        .mapTo(String.class)
                        .findOne()
                        .orElse("NONE");
            }
            catch (RuntimeException ignored) {
                // Backward-compatible if running against a minimal schema without V5
            }

            String dedicatedEndpoint = null;
            try {
                dedicatedEndpoint = h.createQuery(
                                "SELECT endpoint_url FROM uqp_tenant_gateway WHERE tenant = :t AND mode = 'analytic'")
                        .bind("t", tenantId)
                        .mapTo(String.class)
                        .findOne()
                        .orElse(null);
            }
            catch (RuntimeException ignored) {
                // V9 table may not exist in older minimal test schemas
            }

            Instant revokedBefore = h.createQuery("SELECT revoked_before FROM uqp_person_revocation WHERE account = :a")
                    .bind("a", trimmed)
                    .mapToMap()
                    .findOne()
                    .map(r -> Rows.instant(r.get("revoked_before")))
                    .orElse(null);

            String defaultRg = h.createQuery("SELECT name FROM uqp_resource_group WHERE tenant = :t AND is_default = 1 ORDER BY name ASC LIMIT 1")
                    .bind("t", tenantId)
                    .mapTo(String.class)
                    .findOne()
                    .orElse(null);

            Map<String, Object> m = new LinkedHashMap<>();
            m.put("account", trimmed);
            m.put("deptPath", resolvedDeptPath);
            m.put("tenant", tenantId);
            m.put("tenantName", tenantName);
            m.put("vipTier", vipTier);
            m.put("trinoQuota", trinoQuota);
            m.put("sparkQuota", sparkQuota);
            m.put("defaultResourceGroup", defaultRg);
            m.put("dedicatedGateway", dedicatedEndpoint != null && !dedicatedEndpoint.isBlank());
            m.put("dedicatedEndpoint", dedicatedEndpoint);
            m.put("platformAdmin", consoleUser.platformAdmin());
            m.put("adminTenants", new ArrayList<>(consoleUser.tenants()));
            m.put("visibleTenants", visibleTenants);
            m.put("revokedBefore", revokedBefore);
            m.put("reloadSeconds", reloadSeconds);
            m.put("dayOffset", ZoneOffset.UTC.equals(dayOffset) ? "+00:00" : dayOffset.getId());
            return m;
        });
        return Response.json(200, out).header("Cache-Control", "no-store");
    }

    private Object quota(Request req)
    {
        String tenant = req.query("tenant");
        String account = req.query("account");
        if (tenant == null || tenant.isBlank()) {
            throw ApiException.invalid("tenant", "tenant 不能为空");
        }
        String t = tenant.trim();
        String acct = account == null ? "" : account.trim();

        Map<String, Object> out = jdbi.withHandle(h -> {
            Map<String, Object> tenantRow = h.createQuery(
                            "SELECT id, name, trino_quota, spark_quota FROM uqp_tenant WHERE id = :id")
                    .bind("id", t)
                    .mapToMap()
                    .findOne()
                    .orElseThrow(() -> ApiException.notFound("租户 " + t + " 不存在"));

            Map<String, Object> rgRow = h.createQuery("""
                            SELECT name, max_concurrency, max_concurrency_per_account,
                                   trino_max_concurrency, trino_max_concurrency_per_account,
                                   spark_max_concurrency, spark_max_concurrency_per_account,
                                   cpu_1d_sec, cpu_7d_sec, account_cpu_1d_sec, account_cpu_7d_sec,
                                   spark_1d_sec, spark_7d_sec, account_spark_1d_sec, account_spark_7d_sec
                            FROM uqp_resource_group
                            WHERE tenant = :t
                            ORDER BY is_default DESC, name ASC
                            LIMIT 1
                            """)
                    .bind("t", t)
                    .mapToMap()
                    .findOne()
                    .orElse(null);

            String dedicatedEndpoint = null;
            try {
                dedicatedEndpoint = h.createQuery(
                                "SELECT endpoint_url FROM uqp_tenant_gateway WHERE tenant = :t AND mode = 'analytic'")
                        .bind("t", t)
                        .mapTo(String.class)
                        .findOne()
                        .orElse(null);
            }
            catch (RuntimeException ignored) {
            }

            Map<String, Object> m = new LinkedHashMap<>();
            m.put("tenantId", String.valueOf(tenantRow.get("id")));
            m.put("tenantName", String.valueOf(tenantRow.get("name")));
            m.put("trinoQuota", Rows.intOr(tenantRow.get("trino_quota"), 0));
            m.put("sparkQuota", Rows.intOr(tenantRow.get("spark_quota"), 0));
            m.put("dedicatedGateway", dedicatedEndpoint != null && !dedicatedEndpoint.isBlank());
            m.put("dedicatedEndpoint", dedicatedEndpoint);
            if (rgRow != null) {
                int legacyMax = Rows.intOr(rgRow.get("max_concurrency"), 0);
                int legacyPerAcct = Rows.intOr(rgRow.get("max_concurrency_per_account"), 0);
                Integer trinoMax = Rows.intOrNull(rgRow.get("trino_max_concurrency"));
                Integer trinoPerAcct = Rows.intOrNull(rgRow.get("trino_max_concurrency_per_account"));
                Integer sparkMax = Rows.intOrNull(rgRow.get("spark_max_concurrency"));
                Integer sparkPerAcct = Rows.intOrNull(rgRow.get("spark_max_concurrency_per_account"));
                m.put("resourceGroup", String.valueOf(rgRow.get("name")));
                m.put("maxConcurrency", (legacyMax == 0 && trinoMax != null && trinoMax > 0) ? trinoMax : legacyMax);
                m.put("maxConcurrencyPerAccount", (legacyPerAcct == 0 && trinoPerAcct != null && trinoPerAcct > 0) ? trinoPerAcct : legacyPerAcct);
                m.put("trinoMaxConcurrency", trinoMax != null ? trinoMax : legacyMax);
                m.put("trinoMaxConcurrencyPerAccount", trinoPerAcct != null ? trinoPerAcct : legacyPerAcct);
                m.put("sparkMaxConcurrency", sparkMax != null ? sparkMax : legacyMax);
                m.put("sparkMaxConcurrencyPerAccount", sparkPerAcct != null ? sparkPerAcct : legacyPerAcct);
                m.put("cpu1dLimitSec", Rows.longOrNull(rgRow.get("cpu_1d_sec")));
                m.put("cpu7dLimitSec", Rows.longOrNull(rgRow.get("cpu_7d_sec")));
                m.put("accountCpu1dLimitSec", Rows.longOrNull(rgRow.get("account_cpu_1d_sec")));
                m.put("accountCpu7dLimitSec", Rows.longOrNull(rgRow.get("account_cpu_7d_sec")));
                m.put("spark1dLimitSec", Rows.longOrNull(rgRow.get("spark_1d_sec")));
                m.put("spark7dLimitSec", Rows.longOrNull(rgRow.get("spark_7d_sec")));
                m.put("accountSpark1dLimitSec", Rows.longOrNull(rgRow.get("account_spark_1d_sec")));
                m.put("accountSpark7dLimitSec", Rows.longOrNull(rgRow.get("account_spark_7d_sec")));
            }
            return m;
        });

        boolean liveAvailable = false;
        if (gateway != null) {
            StringBuilder qs = new StringBuilder("/uqp/v1/usage?tenant=").append(GatewayClient.encode(t));
            Object rgObj = out.get("resourceGroup");
            if (rgObj instanceof String rg && !rg.isBlank()) {
                qs.append("&resourceGroup=").append(GatewayClient.encode(rg));
            }
            if (!acct.isBlank()) {
                qs.append("&account=").append(GatewayClient.encode(acct));
            }
            try {
                GatewayClient.Result res = gateway.get(qs.toString());
                if (res.ok()) {
                    JsonNode body = res.json();
                    if (body != null && body.isObject()) {
                        liveAvailable = true;
                        out.put("liveUsage", body);
                    }
                }
            }
            catch (IOException e) {
                log.warn("Live gateway usage lookup failed for tenant={}: {}", t, e.toString());
            }
        }
        out.put("liveUsageAvailable", liveAvailable);
        return Response.json(200, out).header("Cache-Control", "no-store");
    }

    private Object serviceAccounts(Request req)
    {
        String tenant = req.query("tenant");
        if (tenant == null || tenant.isBlank()) {
            throw ApiException.invalid("tenant", "tenant 不能为空");
        }
        String t = tenant.trim();
        List<Map<String, Object>> items = jdbi.withHandle(h -> h.createQuery("""
                        SELECT account, tenant, owner_type, owner_id, dept_id, workload, status
                        FROM uqp_service_account
                        WHERE tenant = :t AND COALESCE(UPPER(workload), '') <> 'CONSOLE'
                        ORDER BY account ASC
                        """)
                .bind("t", t)
                .mapToMap()
                .list()
                .stream()
                .map(r -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("account", String.valueOf(r.get("account")));
                    m.put("tenant", String.valueOf(r.get("tenant")));
                    m.put("ownerType", r.get("owner_type") == null ? "" : String.valueOf(r.get("owner_type")));
                    m.put("ownerId", r.get("owner_id") == null ? "" : String.valueOf(r.get("owner_id")));
                    m.put("deptId", r.get("dept_id") == null ? "" : String.valueOf(r.get("dept_id")));
                    m.put("workload", r.get("workload") == null ? "ETL" : String.valueOf(r.get("workload")));
                    m.put("status", r.get("status") == null ? "ACTIVE" : String.valueOf(r.get("status")));
                    return m;
                })
                .toList());
        return Response.json(200, Map.of("tenant", t, "serviceAccounts", items)).header("Cache-Control", "no-store");
    }
}
