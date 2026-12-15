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
package io.trino.gateway.uqp.api;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.google.inject.Inject;
import io.airlift.log.Logger;
import io.trino.gateway.ha.router.QueryHistoryManager;
import io.trino.gateway.uqp.auth.UqpAuthService;
import io.trino.gateway.uqp.auth.UqpAuthService.AuthFailureException;
import io.trino.gateway.uqp.auth.UqpForwardJwtSigner;
import io.trino.gateway.uqp.config.PemTrust;
import io.trino.gateway.uqp.config.UqpAnalyticConfigStore;
import io.trino.gateway.uqp.config.UqpModels.CatalogMeta;
import io.trino.gateway.uqp.config.UqpModels.DataSourceMeta;
import io.trino.gateway.uqp.config.UqpModels.EngineType;
import io.trino.gateway.uqp.config.UqpModels.ResourceGroupMeta;
import io.trino.gateway.uqp.quota.RedisQuotaManager;
import jakarta.annotation.Nullable;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;

import static java.util.Objects.requireNonNull;

@Path("/uqp/v1")
@Produces(MediaType.APPLICATION_JSON)
public class UqpPlatformResource
{
    private static final Logger log = Logger.get(UqpPlatformResource.class);
    private static final Set<String> METERS = Set.of("cpu", "spark");
    private static final Duration BACKEND_CANCEL_TIMEOUT = Duration.ofSeconds(5);
    private static final ObjectReader QUERY_INFO = new ObjectMapper().reader()
            .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private final UqpAuthService authService;
    @Nullable
    private final UqpAnalyticConfigStore analyticStore;
    @Nullable
    private final RedisQuotaManager quotaManager;
    @Nullable
    private final QueryHistoryManager queryHistoryManager;
    @Nullable
    private final UqpForwardJwtSigner forwardJwtSigner;
    private final HttpClient cancelHttpClient;

    public UqpPlatformResource(
            UqpAuthService authService,
            @Nullable UqpAnalyticConfigStore analyticStore,
            @Nullable RedisQuotaManager quotaManager)
    {
        this(authService, analyticStore, quotaManager, null, null, defaultCancelClient());
    }

    @Inject
    public UqpPlatformResource(
            UqpAuthService authService,
            @Nullable UqpAnalyticConfigStore analyticStore,
            @Nullable RedisQuotaManager quotaManager,
            @Nullable QueryHistoryManager queryHistoryManager,
            @Nullable UqpForwardJwtSigner forwardJwtSigner)
    {
        this(authService, analyticStore, quotaManager, queryHistoryManager, forwardJwtSigner, defaultCancelClient());
    }

    UqpPlatformResource(
            UqpAuthService authService,
            @Nullable UqpAnalyticConfigStore analyticStore,
            @Nullable RedisQuotaManager quotaManager,
            @Nullable QueryHistoryManager queryHistoryManager,
            @Nullable UqpForwardJwtSigner forwardJwtSigner,
            HttpClient cancelHttpClient)
    {
        this.authService = requireNonNull(authService, "authService is null");
        this.analyticStore = analyticStore;
        this.quotaManager = quotaManager;
        this.queryHistoryManager = queryHistoryManager;
        this.forwardJwtSigner = forwardJwtSigner;
        this.cancelHttpClient = requireNonNull(cancelHttpClient, "cancelHttpClient is null");
    }

    private static HttpClient defaultCancelClient()
    {
        return defaultCancelClient(PemTrust.DEFAULT_CA_BUNDLE);
    }

    static HttpClient defaultCancelClient(java.nio.file.Path caBundle)
    {
        return PemTrust.configureTls(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)), caBundle).build();
    }

    @POST
    @Path("/token")
    public Response registerToken(@Context HttpServletRequest request)
    {
        try {
            return Response.ok(authService.registerPersonToken(request)).build();
        }
        catch (AuthFailureException e) {
            return rejected(request, e);
        }
    }

    @GET
    @Path("/catalogs")
    public Response listCatalogs(@Context HttpServletRequest request)
    {
        try {
            authService.authenticateRequest(request);
        }
        catch (AuthFailureException e) {
            return rejected(request, e);
        }
        if (analyticStore == null) {
            return error(Response.Status.FORBIDDEN, "WRONG_ENTRY", "网站入口不提供数据源目录");
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (DataSourceMeta ds : analyticStore.getSnapshot().dataSourcesByCid().values()) {
            if (!ds.active() || ds.engine() != EngineType.TRINO) {
                continue;
            }
            for (CatalogMeta c : ds.catalogs()) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("cid", ds.cid());
                row.put("catalog", c.name());
                row.put("catalogs", List.of(c.name()));
                row.put("name", ds.name());
                row.put("engine", ds.engine().name());
                row.put("dialect", "trino");
                out.add(row);
            }
        }
        return Response.ok(out).build();
    }

    /**
     * Usage of a resource group (and an account in it), a Spark pool, or a tenant. {@code tenant} alone answers
     * {@code {"tenant","trinoConcurrency","sparkConcurrency"}}, the tenant's queries running on each engine (LLD 2.8).
     */
    @GET
    @Path("/usage")
    public Response getUsage(
            @Context HttpServletRequest request,
            @QueryParam("resourceGroup") String resourceGroup,
            @QueryParam("rg") String rgAlias,
            @QueryParam("account") String account,
            @QueryParam("sparkPool") String sparkPool,
            @QueryParam("tenant") String tenant)
    {
        Response denied = requireConsoleAdmin(request);
        if (denied != null) {
            return denied;
        }
        if (quotaManager == null) {
            return usageUnavailable("额度服务没有启用");
        }
        if (tenant != null && tenant.isBlank()) {
            return badRequest("请填要查看的租户（tenant）");
        }
        String effectiveRg = (resourceGroup != null && !resourceGroup.isBlank()) ? resourceGroup : rgAlias;
        try {
            Map<String, Object> usage = new LinkedHashMap<>();
            if (tenant != null) {
                usage.putAll(quotaManager.tenantUsage(tenant.trim()));
            }
            ResourceGroupMeta meta = (analyticStore != null && effectiveRg != null)
                    ? analyticStore.getSnapshot().resourceGroups().get(effectiveRg)
                    : null;
            usage.putAll(quotaManager.queryUsage(effectiveRg, account, sparkPool, meta));
            return Response.ok(usage).build();
        }
        catch (RuntimeException e) {
            log.warn(e, "Usage query failed");
            return usageUnavailable("暂时查不到用量：" + describe(e));
        }
    }

    @POST
    @Path("/usage/reset")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response resetUsage(@Context HttpServletRequest request, Map<String, Object> body)
    {
        Response denied = requireConsoleAdmin(request);
        if (denied != null) {
            return denied;
        }
        if (quotaManager == null) {
            return usageUnavailable("额度服务没有启用");
        }
        Map<String, Object> fields = body == null ? Map.of() : body;
        String rg = text(fields.get("resourceGroup") != null ? fields.get("resourceGroup") : fields.get("rg"));
        if (rg.isBlank()) {
            return badRequest("请指明要清零的资源组（resourceGroup）");
        }
        // LLD 2.8: the meter becomes part of the Redis key, so only the two meters that exist are accepted
        Object meterValue = fields.get("meter");
        if (meterValue != null && !(meterValue instanceof String s && METERS.contains(s))) {
            return badRequest("用量种类（meter）只能是 cpu 或 spark");
        }
        String meter = meterValue == null ? "cpu" : (String) meterValue;
        OptionalInt days = resetDays(fields);
        if (days.isEmpty()) {
            return badRequest("清零范围只能是今天或近 7 天：days 填 1 或 7，或 scope 填 1d 或 7d");
        }
        String account = text(fields.get("account"));
        try {
            long cleared = quotaManager.resetUsage(rg, account, meter, days.getAsInt());
            return Response.ok(Map.of("resourceGroup", rg, "account", account, "meter", meter, "days", days.getAsInt(), "clearedMs", cleared)).build();
        }
        catch (RedisQuotaManager.ResetDataException e) {
            log.warn("Usage reset preflight rejected data for resource group %s", rg);
            return error(Response.Status.SERVICE_UNAVAILABLE, "RESET_INVALID_DATA", "用量数据类型、整数格式或窗口总和无效，未执行清零");
        }
        catch (RedisQuotaManager.ResetUnconfirmedException e) {
            log.warn("Usage reset outcome unconfirmed for resource group %s", rg);
            return error(Response.Status.SERVICE_UNAVAILABLE, "RESET_UNCONFIRMED", "无法确认清零结果，请核对用量和审计记录");
        }
        catch (RuntimeException e) {
            log.warn("Could not start usage reset for resource group %s", rg);
            return usageUnavailable("暂时无法连接额度服务，未执行清零");
        }
    }

    @POST
    @Path("/slots/release")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response releaseSlot(@Context HttpServletRequest request, Map<String, Object> body)
    {
        Response denied = requireConsoleAdmin(request);
        if (denied != null) {
            return denied;
        }
        if (quotaManager == null || !quotaManager.isEnabled()) {
            return usageUnavailable("额度服务没有启用");
        }
        Map<String, Object> fields = body == null ? Map.of() : body;
        String queryId = text(fields.get("queryId"));
        if (queryId.isBlank()) {
            return badRequest(fields.get("account") != null
                    ? "暂不支持按账号释放并发占位，请按查询 ID（queryId）释放"
                    : "请填要释放的查询 ID（queryId）");
        }
        boolean released;
        try {
            released = quotaManager.releaseSlot(queryId, false);
        }
        catch (RuntimeException e) {
            log.warn(e, "Slot release failed for query %s", queryId);
            return usageUnavailable("释放并发占位没有成功：" + describe(e));
        }
        // LLD 2.8: say whether a slot was actually freed
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("released", released);
        answer.put("queryId", queryId);
        if (!released) {
            answer.put("message", "这个查询没有占用并发名额：可能已经结束并释放，或查询 ID 不对");
        }
        return Response.ok(answer).build();
    }

    @POST
    @Path("/queries/cancel")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response cancelQuery(@Context HttpServletRequest request, Map<String, Object> body)
    {
        Response denied = requireConsoleAdmin(request);
        if (denied != null) {
            return denied;
        }
        Map<String, Object> fields = body == null ? Map.of() : body;
        String queryId = text(fields.get("queryId"));
        if (queryId.isBlank()) {
            return badRequest("请填要终止的查询 ID（queryId）");
        }
        if (queryId.startsWith("p_")) {
            return badRequest("“p_” 开头的是提交中的占位 ID，60 秒内会自动过期，不支持后端终止");
        }

        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("queryId", queryId);
        answer.put("target", "unknown");
        answer.put("backendStatus", null);
        answer.put("backendCanceled", false);
        answer.put("slotReleased", false);

        String backendUrl;
        try {
            backendUrl = queryHistoryManager == null ? null : queryHistoryManager.getBackendForQueryId(queryId);
        }
        catch (RuntimeException e) {
            log.warn(e, "Failed to locate backend for query %s", queryId);
            return cancelFailure(answer, Response.Status.SERVICE_UNAVAILABLE, "CANCEL_UNCONFIRMED", "查询路由暂时不可用");
        }
        if (backendUrl == null || backendUrl.isBlank()) {
            return cancelFailure(answer, Response.Status.NOT_FOUND, "QUERY_BACKEND_NOT_FOUND", "未找到该查询对应的 Trino 后端");
        }

        answer.put("target", "trino");
        if (forwardJwtSigner == null || !forwardJwtSigner.isReady()) {
            return cancelFailure(answer, Response.Status.SERVICE_UNAVAILABLE, "CANCEL_UNCONFIRMED", "网关签名服务未就绪");
        }
        try {
            String url = backendUrl.replaceAll("/+$", "") + "/v1/query/" + URLEncoder.encode(queryId, StandardCharsets.UTF_8);
            HttpRequest.Builder backend = HttpRequest.newBuilder(URI.create(url))
                    .timeout(BACKEND_CANCEL_TIMEOUT)
                    .header("X-Trino-User", UqpForwardJwtSigner.INTERNAL_SUBJECT)
                    .header("X-Trino-Original-User", UqpForwardJwtSigner.INTERNAL_SUBJECT)
                    .header("Authorization", "Bearer " + forwardJwtSigner.signForSubject(UqpForwardJwtSigner.INTERNAL_SUBJECT));
            // As on the statement path, use the actual TLS connection, never a caller-supplied forwarding header.
            if (request.isSecure()) {
                backend.header("X-Forwarded-Proto", "https");
            }
            int status = cancelHttpClient.send(backend.DELETE().build(), HttpResponse.BodyHandlers.discarding()).statusCode();
            answer.put("backendStatus", status);
            if (status != 200 && status != 202 && status != 204) {
                return cancelFailure(answer, Response.Status.BAD_GATEWAY, "CANCEL_UNCONFIRMED", "Trino 终止请求返回 HTTP " + status);
            }

            // Trino 484 also returns 204 for unknown query IDs. Verify the outcome on the same coordinator.
            HttpRequest verify = backend.uri(URI.create(url + "?pruned=true")).timeout(Duration.ofSeconds(2)).GET().build();
            HttpResponse<byte[]> response = cancelHttpClient.send(verify, HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.ofByteArray(), 4 * 1024 * 1024));
            answer.put("verificationStatus", response.statusCode());
            if (response.statusCode() != 200) {
                return cancelFailure(answer, Response.Status.BAD_GATEWAY, "CANCEL_UNCONFIRMED", "Trino 状态核验返回 HTTP " + response.statusCode());
            }
            JsonNode info = QUERY_INFO.readTree(response.body());
            if (info == null || !queryId.equals(info.path("queryId").textValue())) {
                return cancelFailure(answer, Response.Status.BAD_GATEWAY, "CANCEL_UNCONFIRMED", "Trino 返回的查询标识不匹配");
            }
            String state = info.path("state").textValue();
            if (!"FAILED".equals(state) && !"FINISHED".equals(state)) {
                return cancelFailure(answer, Response.Status.BAD_GATEWAY, "CANCEL_UNCONFIRMED", "尚未确认查询已结束");
            }
            answer.put("backendState", state);
            if (!"FAILED".equals(state) || !"USER_CANCELED".equals(info.path("errorCode").path("name").textValue())) {
                return cancelFailure(answer, Response.Status.CONFLICT, "QUERY_ALREADY_FINISHED", "查询已结束，未确认由取消操作终止");
            }
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return cancelFailure(answer, Response.Status.BAD_GATEWAY, "CANCEL_UNCONFIRMED", "Trino 终止或核验请求被中断");
        }
        catch (IOException | RuntimeException e) {
            log.warn("Could not confirm cancellation of query %s (%s)", queryId, e.getClass().getSimpleName());
            return cancelFailure(answer, Response.Status.BAD_GATEWAY, "CANCEL_UNCONFIRMED", "无法确认 Trino 终止结果");
        }

        answer.put("backendCanceled", true);
        if (quotaManager == null || !quotaManager.isEnabled()) {
            answer.put("message", "已确认 Trino 查询取消，网关未启用并发占位");
            return Response.ok(answer).build();
        }
        try {
            boolean released = quotaManager.releaseSlot(queryId, false);
            answer.put("slotReleased", released);
            answer.put("message", released ? "已确认 Trino 查询取消，并已释放并发占位" : "已确认 Trino 查询取消，未找到残留并发占位");
            return Response.ok(answer).build();
        }
        catch (RuntimeException e) {
            log.warn(e, "Slot release during cancel failed for query %s", queryId);
            answer.put("slotReleaseError", "未确认并发占位释放结果");
            answer.put("code", "SLOT_RELEASE_UNCONFIRMED");
            answer.put("message", "已确认 Trino 查询取消，请核对用量。如仍有占位，请在用量审计中选择“强制释放并发”。");
            return Response.status(Response.Status.SERVICE_UNAVAILABLE).entity(answer).build();
        }
    }

    private static Response cancelFailure(Map<String, Object> answer, Response.Status status, String code, String detail)
    {
        answer.put("code", code);
        answer.put("backendError", detail);
        answer.put("message", detail + "，本次未释放并发占位。确认查询已结束且仍有占位后，可在用量审计中选择“强制释放并发”。");
        return Response.status(status).entity(answer).build();
    }

    // Window to clear: "days" 1 or 7, else "scope" 1d or 7d, else today; anything else is invalid
    private static OptionalInt resetDays(Map<String, Object> fields)
    {
        Object days = fields.get("days");
        if (days != null) {
            if ((days instanceof Integer || days instanceof Long) && (((Number) days).longValue() == 1 || ((Number) days).longValue() == 7)) {
                return OptionalInt.of(((Number) days).intValue());
            }
            return OptionalInt.empty();
        }
        Object scope = fields.get("scope");
        if (scope == null) {
            return OptionalInt.of(1);
        }
        String normalized = scope instanceof String s ? s.trim().toLowerCase(Locale.ENGLISH) : "";
        if ("1d".equals(normalized)) {
            return OptionalInt.of(1);
        }
        if ("7d".equals(normalized)) {
            return OptionalInt.of(7);
        }
        return OptionalInt.empty();
    }

    private Response requireConsoleAdmin(HttpServletRequest request)
    {
        try {
            authService.authenticateConsoleAdmin(request);
            return null;
        }
        catch (AuthFailureException e) {
            return rejected(request, e);
        }
    }

    private Response rejected(HttpServletRequest request, AuthFailureException e)
    {
        authService.publishRejected(request, e);
        return e.toResponse();
    }

    private static String text(Object value)
    {
        return value == null ? "" : value.toString().trim();
    }

    private static String describe(RuntimeException e)
    {
        return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
    }

    private static Response badRequest(String message)
    {
        return error(Response.Status.BAD_REQUEST, "BAD_REQUEST", message);
    }

    private static Response usageUnavailable(String message)
    {
        return error(Response.Status.SERVICE_UNAVAILABLE, "USAGE_UNAVAILABLE", message);
    }

    private static Response error(Response.Status status, String code, String message)
    {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", message);
        return Response.status(status).type(MediaType.APPLICATION_JSON_TYPE).entity(body).build();
    }
}
