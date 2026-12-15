package io.uqp.console.api;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.console.auth.ConsoleUser;
import io.uqp.console.clients.GatewayClient;
import io.uqp.console.db.Rows;
import io.uqp.console.http.ApiException;
import io.uqp.console.http.Json;
import io.uqp.console.http.Request;
import io.uqp.console.http.Response;
import io.uqp.console.http.Router;
import io.uqp.console.tenant.Tenants;
import org.jdbi.v3.core.Jdbi;
import org.jdbi.v3.core.statement.Query;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static io.uqp.console.http.Router.Access.ADMIN;
import static io.uqp.console.http.Router.Access.PLATFORM_ADMIN;

/**
 * 用量 and 清零: the gateway's usage counters (passed through unchanged), clearing them, the 清零记录, and releasing a
 * stuck concurrency slot. A clear or release is checked here first (the gateway accepts any meter name and would
 * silently clear nothing). Both audit rows are committed before forwarding and completed when the gateway answers.
 * A missing answer leaves the operator, request and reason visible with an unconfirmed result. A tenant admin sees and
 * clears only his tenants' resource groups and their tenants' running counts; Spark pool counts and releasing a slot
 * (by query id, which only clears the count and never stops the query) stay with platform admins.
 */
public final class UsageHandler
{
    private static final Logger log = LoggerFactory.getLogger(UsageHandler.class);
    private static final Set<String> METERS = Set.of("cpu", "spark");
    private static final Set<String> SCOPES = Set.of("1d", "7d");
    private static final Map<String, String> UNCONFIRMED = Map.of("state", "UNCONFIRMED");

    private record Intent(long resetLogId, long auditId) {}

    private final Jdbi jdbi;
    private final AuditLog audit;
    private final GatewayClient gateway;

    public UsageHandler(Jdbi jdbi, AuditLog audit, GatewayClient gateway)
    {
        this.jdbi = jdbi;
        this.audit = audit;
        this.gateway = gateway;
    }

    public void register(Router router)
    {
        router.get("/api/v1/usage", ADMIN, this::usage)
                .post("/api/v1/usage/reset", ADMIN, this::reset)
                .get("/api/v1/usage/reset-log", ADMIN, this::resetLog)
                .post("/api/v1/slots/release", PLATFORM_ADMIN, this::release)
                .post("/api/v1/queries/cancel", PLATFORM_ADMIN, this::cancelQuery);
    }

    private Object reset(Request req)
    {
        String group = checkReset(req.json());
        String tenant = jdbi.withHandle(h -> Tenants.tenantOfGroup(h, group))
                .orElseThrow(() -> ApiException.invalid("resourceGroup", "资源组 " + group + " 不存在"));
        req.user().requireTenant(tenant);
        return forwardAndRecord(req, tenant, "USAGE_RESET", "/uqp/v1/usage/reset", "usage", "清零用量");
    }

    private Object release(Request req)
    {
        checkRelease(req.json());
        return forwardAndRecord(req, null, "SLOT_RELEASE", "/uqp/v1/slots/release", "slot", "释放并发占位");
    }

    private Object cancelQuery(Request req)
    {
        checkRelease(req.json());
        return forwardAndRecord(req, null, "QUERY_CANCEL", "/uqp/v1/queries/cancel", "query", "终止运行中查询");
    }

    /**
     * Checks a reset the way the gateway reads it (UqpPlatformResource#resetUsage): the group from {@code resourceGroup},
     * else {@code rg}; {@code meter} exactly cpu or spark (it becomes part of the Redis key); the window from
     * {@code days} 1 or 7, else {@code scope} 1d or 7d; all but the group optional. Returns the group.
     */
    static String checkReset(JsonNode body)
    {
        JsonNode groupNode = body.hasNonNull("resourceGroup") ? body.get("resourceGroup") : body.get("rg");
        String group = groupNode == null || groupNode.isNull() || !groupNode.isValueNode() ? "" : groupNode.asText();
        if (group.isBlank()) {
            throw ApiException.invalid("resourceGroup", "请指明要清零哪个资源组");
        }
        JsonNode meter = body.get("meter");
        if (meter != null && !meter.isNull() && !(meter.isTextual() && METERS.contains(meter.asText()))) {
            throw ApiException.invalid("meter", "用量种类只能是 cpu（Trino CPU）或 spark（Spark）");
        }
        JsonNode days = body.get("days");
        if (days != null && !days.isNull() && !(days.isIntegralNumber() && (days.asLong() == 1 || days.asLong() == 7))) {
            throw ApiException.invalid("days", "天数只能是 1（今天）或 7（近 7 天）");
        }
        JsonNode scope = body.get("scope");
        if (scope != null && !scope.isNull() && !(scope.isTextual() && SCOPES.contains(scope.asText().toLowerCase(Locale.ROOT)))) {
            throw ApiException.invalid("scope", "时间范围只能是 1d（今天）或 7d（近 7 天）");
        }
        return group;
    }

    /** A release needs the query id of a bound slot; pending {@code p_} slots expire by themselves within 60 seconds. */
    static void checkRelease(JsonNode body)
    {
        JsonNode id = body.get("queryId");
        String queryId = id == null || id.isNull() || !id.isValueNode() ? "" : id.asText();
        if (queryId.isBlank()) {
            throw ApiException.invalid("queryId", "请填要释放的查询 ID");
        }
        if (queryId.startsWith("p_")) {
            throw ApiException.invalid("queryId", "“p_” 开头的是还在提交中的占位，60 秒内会自己释放，不用手动释放");
        }
    }

    /**
     * {@code GET /uqp/v1/usage} on the gateway, status and body unchanged: a resource group ({@code resourceGroup} or
     * {@code rg}, optionally with {@code account}), a tenant's running counts ({@code tenant}) or a Spark pool
     * ({@code sparkPool}, platform admins only).
     */
    private Object usage(Request req)
    {
        checkUsageScope(req.user(), req.query("resourceGroup") != null ? req.query("resourceGroup") : req.query("rg"),
                req.query("tenant"), req.query("sparkPool"));
        String query = req.rawQuery();
        GatewayClient.Result result;
        try {
            result = gateway.get("/uqp/v1/usage" + (query == null || query.isBlank() ? "" : "?" + query));
        }
        catch (IOException e) {
            throw GatewayClient.unreachable("查用量", e);
        }
        return Response.rawJson(result.status(), result.body());
    }

    /** What a usage query may show this caller. */
    private void checkUsageScope(ConsoleUser user, String group, String tenant, String sparkPool)
    {
        if (sparkPool != null) {
            user.requirePlatformAdmin("查看 Spark Engine 的在跑数");
        }
        if (tenant != null) {
            user.requireTenant(tenant);
        }
        if (group != null) {
            String owner = jdbi.withHandle(h -> Tenants.tenantOfGroup(h, group)).orElse(null);
            if (owner == null && !user.platformAdmin()) {
                throw ApiException.notFound("资源组 " + group + " 不存在");
            }
            if (owner != null) {
                user.requireTenant(owner);
            }
        }
        if (group == null && tenant == null && sparkPool == null && !user.platformAdmin()) {
            throw ApiException.invalid("resourceGroup", "请指明要看哪个资源组或哪个租户的用量");
        }
    }

    private Object forwardAndRecord(Request req, String tenant, String action, String gatewayPath, String targetType, String what)
    {
        Intent intent;
        try {
            intent = recordIntent(req, tenant, action, targetType);
        }
        catch (RuntimeException e) {
            log.error("Could not commit {} intent by {}; no request sent to the gateway", action, req.operator(), e);
            throw new ApiException(503, "AUDIT_UNAVAILABLE", "未能确认操作记录已保存，控制台未向网关发送" + what + "请求");
        }

        GatewayClient.Result result;
        try {
            result = gateway.postJson(gatewayPath, req.body());
        }
        catch (IOException | RuntimeException e) {
            log.warn("No confirmed gateway response for {} (reset log {})", action, intent.resetLogId(), e);
            if ("QUERY_CANCEL".equals(action)) {
                throw new ApiException(502, "GATEWAY_ERROR", "终止结果未确认。请在“全部租户”下查看操作记录 #" + intent.resetLogId()
                        + "，核对 Trino 查询状态和并发占位后再决定是否重新提交。");
            }
            throw new ApiException(502, "GATEWAY_ERROR", what + "结果未确认。请查看清零记录 #" + intent.resetLogId()
                    + " 并核对当前用量或占位，再决定是否重新提交");
        }
        try {
            recordGatewayResult(intent, action, req.json(), result);
        }
        catch (RuntimeException e) {
            log.error("Could not confirm audit for {} (reset log {}, audit {}, gateway HTTP {})",
                    action, intent.resetLogId(), intent.auditId(), result.status(), e);
        }
        return Response.rawJson(result.status(), result.body());
    }

    private Intent recordIntent(Request req, String tenant, String action, String targetType)
    {
        JsonNode request = req.json();
        String reason = request.hasNonNull("reason") ? abbreviate(request.get("reason").asText().trim(), 255) : null;
        return jdbi.inTransaction(h -> {
            long resetLogId = h.createUpdate("""
                            INSERT INTO uqp_usage_reset_log (operator, action, target_json, reason, result_json, tenant, created_at)
                            VALUES (:operator, :action, :target, :reason, :result, :tenant, CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC')
                            """)
                    .bind("operator", req.operator())
                    .bind("tenant", tenant)
                    .bind("action", action)
                    .bind("target", req.body())
                    .bind("reason", reason)
                    .bind("result", Json.write(UNCONFIRMED))
                    .executeAndReturnGeneratedKeys("id").mapTo(Long.class).one();
            long auditId = audit.insertFor(h, tenant, req.operator(), action, targetType, targetId(request),
                            Map.of("resetLogId", resetLogId, "request", request, "result", UNCONFIRMED))
                    .executeAndReturnGeneratedKeys("id").mapTo(Long.class).one();
            return new Intent(resetLogId, auditId);
        });
    }

    private void recordGatewayResult(Intent intent, String action, JsonNode request, GatewayClient.Result result)
    {
        Map<String, Object> outcome = new LinkedHashMap<>();
        Object body = Json.parseOrText(result.body());
        outcome.put("status", result.status());
        outcome.put("body", body);
        if (unconfirmed(action, result.status(), body)) {
            outcome.putAll(UNCONFIRMED);
        }
        jdbi.useTransaction(h -> {
            int resetRows = h.createUpdate("UPDATE uqp_usage_reset_log SET result_json = :outcome WHERE id = :id")
                    .bind("outcome", Json.write(outcome)).bind("id", intent.resetLogId()).execute();
            int auditRows = h.createUpdate("UPDATE uqp_console_audit SET detail_json = :detail WHERE id = :id")
                    .bind("detail", AuditLog.maskedJson(Map.of("resetLogId", intent.resetLogId(), "request", request, "result", outcome)))
                    .bind("id", intent.auditId()).execute();
            if (resetRows != 1 || auditRows != 1) {
                throw new IllegalStateException("An audit row is missing for reset log " + intent.resetLogId());
            }
        });
    }

    private static boolean unconfirmed(String action, int status, Object body)
    {
        String code = body instanceof JsonNode json ? json.path("code").asText("") : "";
        if (!"QUERY_CANCEL".equals(action)) {
            return "USAGE_RESET".equals(action) && status == 503 && "RESET_UNCONFIRMED".equals(code);
        }
        if (status >= 200 && status < 300) {
            return !(body instanceof JsonNode json && json.path("backendCanceled").isBoolean() && json.path("backendCanceled").booleanValue());
        }
        return (status >= 500 && code.isBlank())
                || ((status == 502 || status == 503) && "CANCEL_UNCONFIRMED".equals(code))
                || (status == 503 && "SLOT_RELEASE_UNCONFIRMED".equals(code));
    }

    /** {@code rg[/account]} for a reset, the query id for a release. */
    private static String targetId(JsonNode request)
    {
        if (request == null) {
            return null;
        }
        if (request.hasNonNull("queryId")) {
            return request.get("queryId").asText();
        }
        String group = request.hasNonNull("resourceGroup") ? request.get("resourceGroup").asText() : request.path("rg").asText("");
        String account = request.path("account").asText("").trim();
        return account.isEmpty() ? group : group + "/" + account;
    }

    /** {@code ?tenant=&limit=}: newest first; a tenant admin sees his tenants' clears. */
    private Object resetLog(Request req)
    {
        ConsoleUser user = req.user();
        String only = user.listFilter(req.query("tenant"));
        int limit = limit(req, 100, 1000);
        return jdbi.withHandle(h -> {
            String where = only != null ? " WHERE tenant = :tenant" : user.platformAdmin() ? "" : " WHERE tenant IN (<tenants>)";
            Query q = h.createQuery("SELECT id, operator, action, target_json, reason, result_json, tenant, created_at FROM uqp_usage_reset_log"
                    + where + " ORDER BY id DESC LIMIT :limit").bind("limit", limit);
            if (only != null) {
                q.bind("tenant", only);
            }
            else if (!user.platformAdmin()) {
                q.bindList("tenants", List.copyOf(user.tenants()));
            }
            return Map.of("entries", q.mapToMap()
                    .map(row -> {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("id", Rows.longOrNull(row.get("id")));
                        m.put("operator", row.get("operator"));
                        m.put("action", row.get("action"));
                        m.put("tenant", row.get("tenant"));
                        m.put("target", Json.parseOrText(Rows.text(row.get("target_json"))));
                        m.put("reason", row.get("reason"));
                        m.put("result", row.get("result_json") == null ? null : Json.parseOrText(row.get("result_json").toString()));
                        m.put("createdAt", Rows.instant(row.get("created_at")));
                        return m;
                    })
                    .list());
        });
    }

    /** The {@code limit} query parameter, between 1 and max. */
    static int limit(Request req, int fallback, int max)
    {
        String value = req.query("limit");
        if (value == null) {
            return fallback;
        }
        try {
            return (int) Math.max(1, Math.min(max, Long.parseLong(value)));
        }
        catch (NumberFormatException e) {
            throw ApiException.invalid("limit", "limit 要填 1 到 " + max + " 的整数");
        }
    }

    private static String abbreviate(String s, int max)
    {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
