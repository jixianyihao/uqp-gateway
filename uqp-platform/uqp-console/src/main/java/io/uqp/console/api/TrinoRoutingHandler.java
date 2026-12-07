package io.uqp.console.api;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.console.auth.ConsoleUser;
import io.uqp.console.clients.EnterpriseDirectory;
import io.uqp.console.db.Rows;
import io.uqp.console.http.ApiException;
import io.uqp.console.http.Json;
import io.uqp.console.http.Request;
import io.uqp.console.http.Router;
import io.uqp.console.http.SafeOutboundHttp;
import io.uqp.console.policy.QuotaOverride;
import io.uqp.console.policy.ResourceGroup;
import io.uqp.console.policy.ResourceGroupMatcher;
import io.uqp.console.policy.ResourceGroupMatcher.Identity;
import io.uqp.console.policy.ResourceGroupMatcher.Match;
import io.uqp.console.policy.ResourceGroupMatcher.TenantView;
import io.uqp.console.tenant.TenantResolver;
import io.uqp.console.tenant.Tenants;
import io.uqp.console.tenant.Tenants.Tenant;
import io.uqp.console.validation.OneOf;
import io.uqp.console.validation.Validation;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import static io.uqp.console.http.Router.Access.ADMIN;
import static io.uqp.console.http.Router.Access.PLATFORM_ADMIN;

/**
 * Trino routing policy control plane &amp; side-by-side dry-run simulator.
 * Manages {@code uqp_trino_routing_policy} (hot-reloaded by the analytic gateway's
 * {@code TrinoRoutingPolicyAdapter} wrapping native trino-gateway {@code RoutingGroupSelector})
 * and lets admins dry-run static vs external selector decisions with UQP's exact tenant guardrails.
 */
public final class TrinoRoutingHandler
{
    static final String TARGET = "trino-routing-policy";
    static final int MAX_EXTERNAL_RESPONSE_BYTES = 256 * 1024;
    static final int MAX_CONCURRENT_EXTERNAL_CALLS = 4;

    private record PolicyInput(
            @NotBlank(message = "路由策略模式不能为空")
            @OneOf(value = {"OFF", "SHADOW", "CANARY", "ACTIVE"}, message = "模式只能是 OFF、SHADOW、CANARY 或 ACTIVE")
            String mode,
            @NotNull(message = "灰度比例不能为空")
            @Min(value = 0, message = "灰度比例不能小于 0")
            @Max(value = 100, message = "灰度比例不能大于 100")
            Integer canaryPercent,
            @Size(max = 512, message = "外部路由服务地址最多 512 个字符")
            String externalUrl,
            @NotNull(message = "超时时间不能为空")
            @Min(value = 10, message = "超时时间不能小于 10 ms")
            @Max(value = 10000, message = "超时时间不能大于 10000 ms")
            Integer timeoutMs)
    {
        PolicyInput
        {
            mode = mode == null ? null : mode.trim().toUpperCase(Locale.ROOT);
            externalUrl = externalUrl == null ? "" : externalUrl.trim();
        }
    }

    private record DryRunInput(
            @NotBlank(message = "账号不能为空")
            @Size(max = 128, message = "账号最多 128 个字符")
            String account,
            @Size(max = 16, message = "负载类型最多 16 个字符")
            @OneOf(value = {"ADHOC", "AGENT", "CONSOLE", "ETL", "SERVING"}, message = "负载类型只能是 ADHOC、AGENT、CONSOLE、ETL、SERVING")
            String workload,
            @Size(max = 64, message = "数据源最多 64 个字符")
            String dataSource,
            @Size(max = 4096, message = "SQL 最多 4096 个字符")
            String sql,
            @Size(max = 512, message = "外部路由地址最多 512 个字符")
            String externalUrlOverride,
            @Min(value = 10, message = "超时不能小于 10 ms")
            @Max(value = 10000, message = "超时不能大于 10000 ms")
            Integer timeoutMsOverride) {}

    private record StoredPolicy(String mode, int canaryPercent, String externalUrl, int timeoutMs, String updatedBy, Instant updatedAt)
    {
        static final StoredPolicy DEFAULT = new StoredPolicy("OFF", 0, "", 150, "uqp-console", null);

        Map<String, Object> auditJson()
        {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("mode", mode);
            m.put("canaryPercent", canaryPercent);
            m.put("externalUrl", externalUrl);
            m.put("timeoutMs", timeoutMs);
            return m;
        }

        Map<String, Object> apiJson(boolean canEdit, List<String> availableGroups)
        {
            Map<String, Object> m = new LinkedHashMap<>(auditJson());
            m.put("updatedBy", updatedBy);
            m.put("updatedAt", updatedAt);
            m.put("canEdit", canEdit);
            m.put("availableGroups", availableGroups);
            return m;
        }
    }

    private final Jdbi jdbi;
    private final AuditLog audit;
    private final EnterpriseDirectory directory;
    private final HttpClient http;
    private final ZoneOffset dayOffset;
    private final Clock clock;
    private final Semaphore externalCallPermits = new Semaphore(MAX_CONCURRENT_EXTERNAL_CALLS);

    public TrinoRoutingHandler(
            Jdbi jdbi,
            AuditLog audit,
            EnterpriseDirectory directory,
            HttpClient http,
            ZoneOffset dayOffset,
            Clock clock)
    {
        this.jdbi = jdbi;
        this.audit = audit;
        this.directory = directory;
        this.http = http == null
                ? HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build()
                : http;
        this.dayOffset = dayOffset == null ? ZoneOffset.ofHours(8) : dayOffset;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public void register(Router router, Restorers restorers)
    {
        router.get("/api/v1/trino-routing", ADMIN, this::getPolicy)
                .put("/api/v1/trino-routing", PLATFORM_ADMIN, req -> {
                    JsonNode body = req.json();
                    return jdbi.inTransaction(h -> savePolicy(h, req.user(), body));
                })
                .post("/api/v1/trino-routing/dry-run", ADMIN, this::dryRun);
        restorers.registerPlatform(TARGET, Set.of("UPDATE"), (h, user, id, value) -> savePolicy(h, user, value));
    }

    private Object getPolicy(Request req)
    {
        ConsoleUser user = req.user();
        return jdbi.withHandle(h -> loadPolicy(h).apiJson(user.platformAdmin(), Tenants.routingGroups(h)));
    }

    Map<String, Object> savePolicy(Handle h, ConsoleUser user, JsonNode body)
    {
        user.requirePlatformAdmin("修改 Trino 路由策略");
        StoredPolicy before = loadPolicyForUpdate(h);
        PolicyInput in = Validation.merge(body, before.auditJson(), PolicyInput.class);
        if (!in.externalUrl().isEmpty()) {
            validateHttpUrl("externalUrl", in.externalUrl());
        }
        int canary = "CANARY".equals(in.mode()) ? in.canaryPercent()
                : ("ACTIVE".equals(in.mode()) ? 100 : ("OFF".equals(in.mode()) ? 0 : in.canaryPercent()));
        h.createUpdate("""
                        INSERT INTO uqp_trino_routing_policy (id, mode, canary_percent, external_url, timeout_ms, updated_by, updated_at)
                        VALUES (1, :mode, :canary, :url, :timeout, :by, CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC')
                        ON CONFLICT (id) DO UPDATE
                        SET mode = EXCLUDED.mode,
                            canary_percent = EXCLUDED.canary_percent,
                            external_url = EXCLUDED.external_url,
                            timeout_ms = EXCLUDED.timeout_ms,
                            updated_by = EXCLUDED.updated_by,
                            updated_at = EXCLUDED.updated_at
                        """)
                .bind("mode", in.mode())
                .bind("canary", canary)
                .bind("url", in.externalUrl())
                .bind("timeout", in.timeoutMs())
                .bind("by", user.account())
                .execute();
        StoredPolicy after = loadPolicy(h);
        audit.record(h, user.account(), "UPDATE", TARGET, "platform", AuditLog.change(before.auditJson(), after.auditJson()));
        Map<String, Object> out = new LinkedHashMap<>(after.apiJson(true, Tenants.routingGroups(h)));
        out.put("status", "ok");
        return out;
    }

    private record DryRunFacts(
            StoredPolicy policy,
            Map<String, Object> serviceAccount,
            Map<String, ResourceGroup> groups,
            Governance.GatewayRules rules,
            List<QuotaOverride> overrides,
            TenantResolver.Snapshot tenancy,
            Map<String, Tenant> tenantsById) {}

    private Object dryRun(Request req)
            throws IOException
    {
        JsonNode body = req.json();
        DryRunInput in = Validation.bind(body, DryRunInput.class);
        Validation.requireSafeAccount("account", in.account());
        ConsoleUser user = req.user();
        if (in.externalUrlOverride() != null && !in.externalUrlOverride().isBlank()) {
            user.requirePlatformAdmin("自定义外部路由服务地址试算");
            validateHttpUrl("externalUrlOverride", in.externalUrlOverride().trim());
        }
        if (in.timeoutMsOverride() != null) {
            user.requirePlatformAdmin("自定义外部路由超时时间试算");
        }
        Instant now = clock.instant();
        DryRunFacts facts = jdbi.withHandle(h -> {
            Map<String, Tenant> tenants = new LinkedHashMap<>();
            for (Tenant t : Tenants.all(h)) {
                tenants.put(t.id(), t);
            }
            return new DryRunFacts(
                    loadPolicy(h),
                    h.createQuery("SELECT * FROM uqp_service_account WHERE account = :a").bind("a", in.account()).mapToMap().findOne().orElse(null),
                    Governance.groups(h),
                    Governance.gatewayRules(h),
                    Governance.activeOverrides(h),
                    TenantResolver.load(h),
                    tenants);
        });

        List<String> warnings = new ArrayList<>();
        Map<String, Object> sa = facts.serviceAccount();
        boolean service = sa != null || in.account().startsWith("svc_");
        String workload;
        List<String> deptPath;
        if (service) {
            String registered = sa == null ? "ETL" : Objects.toString(sa.get("workload"), "ETL").trim().toUpperCase(Locale.ROOT);
            workload = in.workload() != null ? in.workload().toUpperCase(Locale.ROOT) : registered;
            deptPath = sa == null ? List.of() : Rows.stringList(sa.get("dept_path"));
        }
        else {
            workload = in.workload() != null ? in.workload().toUpperCase(Locale.ROOT) : "ADHOC";
            deptPath = fetchDeptPath(in.account(), warnings);
        }
        Set<String> dataRoles = fetchDataRoles(in.account(), warnings);
        String tenantId = TenantResolver.resolve(facts.tenancy(), in.account(), service, deptPath);
        if (!user.canSee(tenantId)) {
            throw ApiException.forbidden("NOT_YOUR_TENANT", "你无权试算该账号的路由决策");
        }
        Tenant tenant = facts.tenantsById().get(tenantId);
        List<String> allowedGroups = tenant == null ? List.of() : tenant.trinoGroups();
        String vipTier = tenant == null ? "NONE" : tenant.vipTier();

        TenantView view = ResourceGroupMatcher.ofTenant(tenantId, facts.rules().rules(), facts.groups());
        Match match = ResourceGroupMatcher.match(view.rules(), view.groups(), facts.overrides(),
                new Identity(in.account(), workload, dataRoles, deptPath), in.dataSource(), now, dayOffset);
        String rgName = match.effective() == null ? null : match.effective().name();
        String staticTrinoGroup = match.effective() == null ? null : match.effective().trinoGroup();

        Map<String, Object> staticResult = new LinkedHashMap<>();
        staticResult.put("resourceGroup", rgName);
        staticResult.put("trinoGroup", staticTrinoGroup);
        staticResult.put("reason", match.reason().name());
        staticResult.put("matchedRuleId", match.rule() == null ? null : match.rule().id());

        String targetUrl = in.externalUrlOverride() != null && !in.externalUrlOverride().isBlank()
                ? in.externalUrlOverride().trim()
                : facts.policy().externalUrl();
        int timeoutMs = in.timeoutMsOverride() != null ? in.timeoutMsOverride() : facts.policy().timeoutMs();

        Map<String, Object> externalResult = simulateExternal(
                targetUrl, timeoutMs, in.account(), tenantId, rgName, workload, vipTier,
                staticTrinoGroup, allowedGroups, in.sql());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("account", in.account());
        out.put("tenant", tenantId);
        out.put("vipTier", vipTier);
        out.put("workload", workload);
        out.put("allowedTrinoGroups", allowedGroups);
        out.put("policyMode", facts.policy().mode());
        out.put("canaryPercent", facts.policy().canaryPercent());
        out.put("staticResult", staticResult);
        out.put("externalResult", externalResult);
        out.put("warnings", warnings);
        return out;
    }

    Map<String, Object> simulateExternal(
            String url,
            int timeoutMs,
            String account,
            String tenantId,
            String rgName,
            String workload,
            String vipTier,
            String staticTrinoGroup,
            List<String> allowedGroups,
            String sql)
    {
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("url", url);
        if (url == null || url.isBlank()) {
            res.put("attempted", false);
            res.put("effectiveRoutingGroup", staticTrinoGroup);
            res.put("changed", false);
            res.put("guardrailStatus", "SKIPPED");
            res.put("guardrailReason", "未配置外部路由服务地址，继续使用静态路由组（或内置 MVEL 文件规则）");
            return res;
        }
        res.put("attempted", true);
        URI targetUri;
        try {
            targetUri = URI.create(url);
            SafeOutboundHttp.validateOutboundUri(targetUri);
        }
        catch (IllegalArgumentException e) {
            res.put("latencyMs", 0L);
            res.put("effectiveRoutingGroup", staticTrinoGroup);
            res.put("changed", false);
            res.put("guardrailStatus", "FALLBACK_ERROR");
            res.put("guardrailReason", "外部路由地址未通过安全校验，安全回退到静态路由组");
            return res;
        }

        boolean acquired = false;
        long started = System.nanoTime();
        try {
            acquired = externalCallPermits.tryAcquire(500, TimeUnit.MILLISECONDS);
            if (!acquired) {
                res.put("latencyMs", 0L);
                res.put("effectiveRoutingGroup", staticTrinoGroup);
                res.put("changed", false);
                res.put("guardrailStatus", "FALLBACK_ERROR");
                res.put("guardrailReason", "外部路由试算并发已达上限，请稍后再试");
                return res;
            }
            Map<String, Object> queryProps = new LinkedHashMap<>();
            queryProps.put("body", sql == null ? "" : sql);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("trinoQueryProperties", queryProps);
            payload.put("trinoRequestUser", Map.of("user", account));
            payload.put("remoteUser", account);
            payload.put("requestURI", "/v1/statement");

            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(targetUri)
                    .timeout(Duration.ofMillis(timeoutMs))
                    .header("Content-Type", "application/json")
                    .header("X-Trino-User", account)
                    .header("X-Uqp-Tenant", tenantId)
                    .header("X-Uqp-Workload", workload)
                    .header("X-Uqp-Vip-Tier", vipTier)
                    .header("X-Uqp-Allowed-Groups", String.join(",", allowedGroups));
            if (staticTrinoGroup != null) {
                reqBuilder.header("X-Trino-Routing-Group", staticTrinoGroup);
            }
            if (rgName != null) {
                reqBuilder.header("X-Uqp-Resource-Group", rgName);
            }
            HttpRequest request = reqBuilder
                    .POST(HttpRequest.BodyPublishers.ofString(Json.write(payload), StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = http.send(request, SafeOutboundHttp.boundedString(MAX_EXTERNAL_RESPONSE_BYTES));
            long latencyMs = (System.nanoTime() - started) / 1_000_000L;
            res.put("latencyMs", latencyMs);
            res.put("httpStatus", response.statusCode());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                res.put("effectiveRoutingGroup", staticTrinoGroup);
                res.put("changed", false);
                res.put("guardrailStatus", "FALLBACK_ERROR");
                res.put("guardrailReason", "外部路由返回 HTTP " + response.statusCode() + "，安全回退到静态路由组");
                return res;
            }
            JsonNode json = Json.tryParse(response.body());
            if (json == null || !json.isObject()) {
                res.put("effectiveRoutingGroup", staticTrinoGroup);
                res.put("changed", false);
                res.put("guardrailStatus", "FALLBACK_ERROR");
                res.put("guardrailReason", "外部路由返回非 JSON 响应，安全回退到静态路由组");
                return res;
            }
            String candidate = json.path("routingGroup").isTextual() ? json.path("routingGroup").asText().trim() : "";
            res.put("rawRoutingGroup", candidate.isEmpty() ? null : candidate);
            if (json.has("externalHeaders") && json.get("externalHeaders").isObject()) {
                JsonNode extHeaders = json.get("externalHeaders");
                res.put("externalHeaders", extHeaders);
                if (hasReservedClientTagHeader(extHeaders)) {
                    res.put("effectiveRoutingGroup", staticTrinoGroup);
                    res.put("changed", false);
                    res.put("guardrailStatus", "REJECTED_FORBIDDEN_TAG");
                    res.put("guardrailReason", "外部路由尝试注入保留前缀 uqp.* 标签，已拦截并回退静态路由组");
                    return res;
                }
            }
            if (candidate.isEmpty()) {
                res.put("effectiveRoutingGroup", staticTrinoGroup);
                res.put("changed", false);
                res.put("guardrailStatus", "NO_CHANGE");
                res.put("guardrailReason", "外部路由未返回候选路由组，保持静态路由组");
                return res;
            }
            if (!allowedGroups.contains(candidate)) {
                res.put("effectiveRoutingGroup", staticTrinoGroup);
                res.put("changed", false);
                res.put("guardrailStatus", "REJECTED_NOT_ALLOWED");
                res.put("guardrailReason", "候选路由组 " + candidate + " 不在租户 " + tenantId + " 的允许清单 " + allowedGroups + " 中，护栏已拦截并回退静态路由组");
                return res;
            }
            boolean changed = !Objects.equals(candidate, staticTrinoGroup);
            res.put("effectiveRoutingGroup", candidate);
            res.put("changed", changed);
            res.put("guardrailStatus", changed ? "APPLIED" : "NO_CHANGE");
            res.put("guardrailReason", changed
                    ? "通过租户允许清单护栏校验，路由变更：" + staticTrinoGroup + " → " + candidate
                    : "与静态路由组一致，无需变更");
            return res;
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            res.put("latencyMs", (System.nanoTime() - started) / 1_000_000L);
            res.put("effectiveRoutingGroup", staticTrinoGroup);
            res.put("changed", false);
            res.put("guardrailStatus", "FALLBACK_ERROR");
            res.put("guardrailReason", "试算请求被中断，安全回退到静态路由组");
            return res;
        }
        catch (Exception e) {
            res.put("latencyMs", (System.nanoTime() - started) / 1_000_000L);
            res.put("effectiveRoutingGroup", staticTrinoGroup);
            res.put("changed", false);
            res.put("guardrailStatus", "FALLBACK_ERROR");
            res.put("guardrailReason", "调用外部路由失败（" + e.getClass().getSimpleName() + "），安全回退到静态路由组");
            return res;
        }
        finally {
            if (acquired) {
                externalCallPermits.release();
            }
        }
    }

    static boolean hasReservedClientTagHeader(JsonNode externalHeaders)
    {
        if (externalHeaders == null || !externalHeaders.isObject()) {
            return false;
        }
        for (var entry : externalHeaders.properties()) {
            if (!"x-trino-client-tags".equalsIgnoreCase(entry.getKey())) {
                continue;
            }
            JsonNode val = entry.getValue();
            if (val == null || val.isNull()) {
                continue;
            }
            if (val.isTextual() && containsReservedUqpTag(val.asText())) {
                return true;
            }
            if (val.isArray()) {
                for (JsonNode item : val) {
                    if (item != null && item.isTextual() && containsReservedUqpTag(item.asText())) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean containsReservedUqpTag(String tagHeader)
    {
        for (String part : tagHeader.split(",")) {
            if (part.trim().toLowerCase(Locale.ROOT).startsWith("uqp.")) {
                return true;
            }
        }
        return false;
    }

    void validateHttpUrl(String field, String raw)
    {
        URI uri;
        try {
            uri = URI.create(raw);
        }
        catch (IllegalArgumentException e) {
            throw ApiException.invalid(field, "外部路由地址格式不对");
        }
        String scheme = uri.getScheme();
        if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
                || uri.getHost() == null || uri.getHost().isBlank()) {
            throw ApiException.invalid(field, "外部路由地址必须为有效的 http:// 或 https:// URL");
        }
        try {
            SafeOutboundHttp.validateOutboundHostSyntaxOrResolved(uri.getHost());
        }
        catch (IllegalArgumentException e) {
            throw ApiException.invalid(field, "外部路由地址不允许指向受保护目标：" + e.getMessage());
        }
    }

    private List<String> fetchDeptPath(String account, List<String> warnings)
    {
        if (directory == null) {
            return List.of();
        }
        try {
            Optional<List<String>> path = directory.deptPath(account);
            if (path.isEmpty()) {
                warnings.add("HR 里查不到该账号，按无部门计算");
            }
            return path.orElse(List.of());
        }
        catch (IOException e) {
            warnings.add("HR 暂不可达，按无部门计算");
            return List.of();
        }
    }

    private Set<String> fetchDataRoles(String account, List<String> warnings)
    {
        if (directory == null) {
            return Set.of();
        }
        try {
            return directory.dataRoles(account);
        }
        catch (IOException e) {
            warnings.add("权限中心暂不可达，按无数据角色计算");
            return Set.of();
        }
    }

    private static StoredPolicy loadPolicy(Handle h)
    {
        return h.createQuery("SELECT mode, canary_percent, external_url, timeout_ms, updated_by, updated_at FROM uqp_trino_routing_policy WHERE id = 1")
                .mapToMap()
                .findOne()
                .map(TrinoRoutingHandler::fromRow)
                .orElse(StoredPolicy.DEFAULT);
    }

    private static StoredPolicy loadPolicyForUpdate(Handle h)
    {
        return h.createQuery("SELECT mode, canary_percent, external_url, timeout_ms, updated_by, updated_at FROM uqp_trino_routing_policy WHERE id = 1 FOR UPDATE")
                .mapToMap()
                .findOne()
                .map(TrinoRoutingHandler::fromRow)
                .orElse(StoredPolicy.DEFAULT);
    }

    private static StoredPolicy fromRow(Map<String, Object> r)
    {
        String mode = Rows.text(r.get("mode"));
        return new StoredPolicy(
                mode == null ? "OFF" : mode,
                Rows.intOr(r.get("canary_percent"), 0),
                Objects.toString(r.get("external_url"), ""),
                Rows.intOr(r.get("timeout_ms"), 150),
                Objects.toString(r.get("updated_by"), "uqp-console"),
                Rows.instant(r.get("updated_at")));
    }
}
