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
package io.trino.gateway.uqp.serving;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.inject.Inject;
import io.airlift.log.Logger;
import io.trino.gateway.uqp.auth.UqpAuthService;
import io.trino.gateway.uqp.auth.UqpAuthService.AuthFailureException;
import io.trino.gateway.uqp.auth.UqpForwardJwtSigner;
import io.trino.gateway.uqp.config.UqpConfig;
import io.trino.gateway.uqp.config.UqpConfig.Mode;
import io.trino.gateway.uqp.config.UqpModels.AuthenticatedIdentity;
import io.trino.gateway.uqp.config.UqpModels.ServingSnapshot;
import io.trino.gateway.uqp.config.UqpServingSnapshotStore;
import io.trino.gateway.uqp.routing.HeadlessAdapterDiscovery;
import io.trino.gateway.uqp.routing.HeadlessAdapterDiscovery.OwnerRouteException;
import io.trino.gateway.uqp.serving.ServingAdmission.Admitted;
import io.trino.gateway.uqp.serving.ServingAdmission.Refusal;
import io.trino.gateway.uqp.serving.ServingAdmission.Target;
import io.trino.gateway.uqp.spi.UqpSpis.AuditPublisher;
import jakarta.annotation.Nullable;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static java.util.Objects.requireNonNull;

/**
 * The website entry's own JSON API (POST /uqp/v1/query/sync, POST/GET/DELETE /uqp/v1/query/async), kept behind
 * {@code uqp.serving.http-api.enabled} (default off) until it is redone; the website uses the Trino protocol.
 * Admission is the same as on the Trino protocol ({@link ServingAdmission}).
 */
@Path("/uqp/v1/query")
@Produces(MediaType.APPLICATION_JSON)
public class UqpServingQueryResource
{
    private static final Logger log = Logger.get(UqpServingQueryResource.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String AUDIT_TOPIC = "uqp-audit-gateway";
    private static final String QUERY_TOKEN = "query-v2";
    private static final String CURSOR_TOKEN = "cursor-v2";
    private static final Duration MAX_POLL_WAIT = Duration.ofSeconds(30);
    private static final String BACKEND_UNAVAILABLE_MESSAGE = "后端暂时不可用，请稍后重试";

    private final UqpConfig config;
    private final UqpAuthService authService;
    private final UqpForwardJwtSigner jwtSigner;
    @Nullable
    private final UqpServingSnapshotStore snapshotStore;
    private final HeadlessAdapterDiscovery adapterDiscovery;
    private final AuditPublisher auditPublisher;
    private final HttpClient backendClient;
    private final byte[] hmacKeyBytes;

    @Inject
    public UqpServingQueryResource(
            UqpConfig config,
            UqpAuthService authService,
            UqpForwardJwtSigner jwtSigner,
            @Nullable UqpServingSnapshotStore snapshotStore,
            HeadlessAdapterDiscovery adapterDiscovery,
            AuditPublisher auditPublisher)
    {
        this.config = requireNonNull(config, "config is null");
        this.authService = requireNonNull(authService, "authService is null");
        this.jwtSigner = requireNonNull(jwtSigner, "jwtSigner is null");
        this.snapshotStore = snapshotStore;
        this.adapterDiscovery = requireNonNull(adapterDiscovery, "adapterDiscovery is null");
        this.auditPublisher = requireNonNull(auditPublisher, "auditPublisher is null");
        this.backendClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        this.hmacKeyBytes = loadHmacKey(config.servingHmacKeyFile());
        if (enabled() && hmacKeyBytes.length == 0) {
            log.warn("No serving query id HMAC key in %s; async queries are unavailable", config.servingHmacKeyFile());
        }
    }

    public record ServingQueryRequest(String cid, String sql, List<Object> params, Integer timeoutSec) {}

    // A query admitted and sent: where it runs and the run-time limit it got
    private record Sent(Admitted admitted, int timeoutSec, JsonNode firstPage) {}

    @POST
    @Path("/sync")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response executeSync(@Context HttpServletRequest servletReq, ServingQueryRequest req)
    {
        long startMs = System.currentTimeMillis();
        if (!enabled()) {
            return disabled(servletReq);
        }
        AuthenticatedIdentity identity;
        try {
            identity = authService.authenticateRequest(servletReq);
        }
        catch (AuthFailureException e) {
            authService.publishRejected(servletReq, e);
            return authError(e);
        }
        Sent sent;
        try {
            sent = submit(servletReq, identity, req, 200);
        }
        catch (ApiError e) {
            return e.response;
        }
        Target target = sent.admitted().target();
        JsonNode page = sent.firstPage();
        String nativeQueryId = page.path("id").asText("");
        List<Map<String, Object>> columns = extractColumns(page);
        List<Object> rows = new ArrayList<>();
        appendRows(page, rows);

        long deadlineMs = startMs + sent.timeoutSec() * 1000L;
        String nextUri = page.path("nextUri").asText("");
        try {
            while (!nextUri.isBlank()) {
                long remainingMs = deadlineMs - System.currentTimeMillis();
                if (remainingMs <= 0) {
                    cancelQuietly(target, nextUri);
                    return err(504, "QUERY_TIMEOUT", "同步查询超过了 " + sent.timeoutSec() + " 秒", nativeQueryId);
                }
                // F18: one poll never outlasts the caller's deadline
                page = pollBackendUri(resolveAbsoluteNextUri(target.baseUrl(), nextUri), Duration.ofMillis(Math.min(MAX_POLL_WAIT.toMillis(), remainingMs)));
                if (columns.isEmpty()) {
                    columns = extractColumns(page);
                }
                appendRows(page, rows);
                if (page.hasNonNull("error")) {
                    return mapBackendError(page.path("error"), nativeQueryId);
                }
                nextUri = page.path("nextUri").asText("");
            }
        }
        catch (BackendHttpException e) {
            cancelQuietly(target, nextUri);
            return err(e.statusCode, e.code, e.getMessage(), nativeQueryId);
        }
        catch (Exception e) {
            // The backend query would otherwise run on to its own limit
            cancelQuietly(target, nextUri);
            if (System.currentTimeMillis() >= deadlineMs) {
                return err(504, "QUERY_TIMEOUT", "同步查询超过了 " + sent.timeoutSec() + " 秒", nativeQueryId);
            }
            log.warn(e, "Serving sync query %s failed", nativeQueryId);
            return err(503, "BACKEND_UNAVAILABLE", BACKEND_UNAVAILABLE_MESSAGE, nativeQueryId);
        }
        if (page.hasNonNull("error")) {
            return mapBackendError(page.path("error"), nativeQueryId);
        }

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("queryId", nativeQueryId);
        resp.put("state", "FINISHED");
        resp.put("cid", sent.admitted().cid());
        resp.put("columns", columns);
        resp.put("rows", rows);
        resp.put("rowCount", rows.size());
        resp.put("elapsedMs", System.currentTimeMillis() - startMs);
        return Response.ok(resp).build();
    }

    @POST
    @Path("/async")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response submitAsync(@Context HttpServletRequest servletReq, ServingQueryRequest req)
    {
        if (!enabled()) {
            return disabled(servletReq);
        }
        AuthenticatedIdentity identity;
        try {
            identity = authService.authenticateRequest(servletReq);
        }
        catch (AuthFailureException e) {
            authService.publishRejected(servletReq, e);
            return authError(e);
        }
        if (hmacKeyBytes.length == 0) {
            // Without the key no query id can be handed out, so nothing is submitted
            return err(503, "BACKEND_UNAVAILABLE", "异步查询暂时不可用：网关没有配置查询号签名密钥", null);
        }
        Sent sent;
        try {
            sent = submit(servletReq, identity, req, 0);
        }
        catch (ApiError e) {
            return e.response;
        }
        JsonNode firstPage = sent.firstPage();
        String nativeQueryId = firstPage.path("id").asText("");
        String nextUri = firstPage.path("nextUri").asText("");
        String publicId = encodePublicQueryId(identity.account(), backendKey(sent.admitted().target()), nativeQueryId);
        String state = nextUri.isBlank()
                ? (firstPage.hasNonNull("error") ? "FAILED" : "FINISHED")
                : "RUNNING";
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("queryId", publicId);
        out.put("state", state);
        out.put("columns", extractColumns(firstPage));
        List<Object> rows = new ArrayList<>();
        appendRows(firstPage, rows);
        out.put("rows", rows);
        out.put("rowCount", rows.size());
        if (!nextUri.isBlank()) {
            out.put("nextCursor", signToken(CURSOR_TOKEN, publicId, extractPathAndQuery(nextUri)));
        }
        else if (firstPage.hasNonNull("error")) {
            out.put("error", firstPage.path("error"));
        }
        return Response.ok(out).build();
    }

    @GET
    @Path("/async/{queryId}")
    public Response pollAsync(
            @Context HttpServletRequest servletReq,
            @PathParam("queryId") String publicQueryId,
            @QueryParam("cursor") String cursor)
    {
        if (!enabled()) {
            return disabled(servletReq);
        }
        AuthenticatedIdentity identity;
        try {
            identity = authService.authenticateRequest(servletReq);
        }
        catch (AuthFailureException e) {
            authService.publishRejected(servletReq, e);
            return authError(e);
        }
        DecodedQueryHandle handle = decodePublicQueryId(identity.account(), publicQueryId);
        if (handle == null) {
            return err(400, "INVALID_QUERY_ID", "查询号无效或被改动过", publicQueryId);
        }
        String relPath = decodeCursor(publicQueryId, cursor);
        if (relPath == null) {
            return err(400, "INVALID_CURSOR", "缺少或无效的 cursor 参数", publicQueryId);
        }
        try {
            String baseUrl = resolveBackendBaseUrl(snapshotStore.getSnapshot(), handle.backendKey(), handle.nativeQueryId());
            if (baseUrl == null) {
                return err(404, "QUERY_NOT_FOUND", "找不到这个查询所在的后端", publicQueryId);
            }
            JsonNode page = pollBackendUri(baseUrl + relPath, MAX_POLL_WAIT);
            String nextUri = page.path("nextUri").asText("");
            String state = nextUri.isBlank()
                    ? (page.hasNonNull("error") ? "FAILED" : "FINISHED")
                    : "RUNNING";
            List<Object> rows = new ArrayList<>();
            appendRows(page, rows);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("queryId", publicQueryId);
            out.put("state", state);
            out.put("columns", extractColumns(page));
            out.put("rows", rows);
            out.put("rowCount", rows.size());
            out.put("nextCursor", nextUri.isBlank() ? null : signToken(CURSOR_TOKEN, publicQueryId, extractPathAndQuery(nextUri)));
            out.put("error", page.hasNonNull("error") ? page.path("error") : null);
            out.put("elapsedMs", page.path("stats").path("elapsedTimeMillis").asLong(0));
            return Response.ok(out).build();
        }
        catch (OwnerRouteException e) {
            return err(e.status(), e.code(), e.getMessage(), publicQueryId);
        }
        catch (BackendHttpException e) {
            return err(e.statusCode, e.code, e.getMessage(), publicQueryId);
        }
        catch (Exception e) {
            log.warn(e, "Serving async poll of %s failed", handle.nativeQueryId());
            return err(503, "BACKEND_UNAVAILABLE", BACKEND_UNAVAILABLE_MESSAGE, publicQueryId);
        }
    }

    @DELETE
    @Path("/async/{queryId}")
    public Response cancelAsync(
            @Context HttpServletRequest servletReq,
            @PathParam("queryId") String publicQueryId,
            @QueryParam("cursor") String cursor)
    {
        if (!enabled()) {
            return disabled(servletReq);
        }
        AuthenticatedIdentity identity;
        try {
            identity = authService.authenticateRequest(servletReq);
        }
        catch (AuthFailureException e) {
            authService.publishRejected(servletReq, e);
            return authError(e);
        }
        DecodedQueryHandle handle = decodePublicQueryId(identity.account(), publicQueryId);
        if (handle == null) {
            return err(400, "INVALID_QUERY_ID", "查询号无效或被改动过", publicQueryId);
        }
        String relPath = decodeCursor(publicQueryId, cursor);
        if (relPath == null) {
            return err(400, "INVALID_CURSOR", "取消查询需要最近一次返回的 cursor", publicQueryId);
        }
        String baseUrl;
        try {
            baseUrl = resolveBackendBaseUrl(snapshotStore.getSnapshot(), handle.backendKey(), handle.nativeQueryId());
        }
        catch (OwnerRouteException e) {
            return err(e.status(), e.code(), e.getMessage(), publicQueryId);
        }
        if (baseUrl == null) {
            return err(404, "QUERY_NOT_FOUND", "找不到这个查询所在的后端", publicQueryId);
        }
        int status = cancelBackendUri(baseUrl + relPath);
        if (status >= 200 && status < 300) {
            return Response.ok(Map.of("queryId", publicQueryId, "state", "CANCELED")).build();
        }
        if (status == 410 && "adapter-qid".equals(handle.backendKey())) {
            return err(410, "ADAPTER_OWNER_GONE", "原 Adapter 进程已失效", publicQueryId);
        }
        return status == 404 || status == 410
                ? err(404, "QUERY_NOT_FOUND", "查询不存在或已结束", publicQueryId)
                : err(503, "BACKEND_UNAVAILABLE", BACKEND_UNAVAILABLE_MESSAGE, publicQueryId);
    }

    private boolean enabled()
    {
        return config.mode() == Mode.SERVING && config.servingHttpApiEnabled() && snapshotStore != null;
    }

    private static Response disabled(HttpServletRequest servletReq)
    {
        return err(403, "PATH_DENIED", "网关不开放这个请求：" + servletReq.getMethod() + " " + servletReq.getRequestURI(), null);
    }

    /**
     * Admits the query (refusals are audited) and sends it to its backend; the run-time limit is the guard rule's,
     * lowered to the caller's timeout when it asks for less (F23: the guard rule is a cap, not a floor).
     */
    private Sent submit(HttpServletRequest servletReq, AuthenticatedIdentity identity, ServingQueryRequest req, int syncWaitMs)
            throws ApiError
    {
        if (req == null || req.sql() == null || req.sql().isBlank()) {
            throw new ApiError(reject(servletReq, identity, req, "PARSE", "INVALID_CID", err(400, "INVALID_CID", "cid 和 sql 都必须填写", null)));
        }
        ServingSnapshot snap = snapshotStore.getSnapshot();
        Admitted admitted;
        try {
            admitted = ServingAdmission.admit(snap, identity.account(), req.cid(), req.sql(), null, null, adapterDiscovery);
        }
        catch (Refusal r) {
            throw new ApiError(reject(servletReq, identity, req, r.stage(), r.reason(), err(r.httpStatus(), r.reason(), r.getMessage(), null)));
        }
        int guardSec = admitted.guardRule().maxRunTimeSec();
        int timeoutSec = req.timeoutSec() != null && req.timeoutSec() > 0 ? Math.min(req.timeoutSec(), guardSec) : guardSec;
        Map<String, String> limits = ServingAdmission.sessionLimits(admitted.datasource().engine(), admitted.guardRule(), timeoutSec);
        if (!admitted.target().isTrino()) {
            // Trino refuses unknown session properties; the fast-return window is the adapters' own
            limits.put("uqp_sync_wait_ms", String.valueOf(syncWaitMs));
        }
        JsonNode firstPage;
        try {
            firstPage = submitToBackend(admitted, identity, req, limits, timeoutSec);
        }
        catch (BackendHttpException e) {
            throw new ApiError(reject(servletReq, identity, req, "FORWARD", e.code, err(e.statusCode, e.code, e.getMessage(), null)));
        }
        catch (Exception e) {
            log.warn(e, "Serving query on cid=%s could not be submitted", admitted.cid());
            throw new ApiError(reject(servletReq, identity, req, "FORWARD", "BACKEND_UNAVAILABLE", err(503, "BACKEND_UNAVAILABLE", BACKEND_UNAVAILABLE_MESSAGE, null)));
        }
        emitSubmitAudit(servletReq, identity, req, admitted, limits, firstPage.path("id").asText(""));
        return new Sent(admitted, timeoutSec, firstPage);
    }

    private JsonNode submitToBackend(Admitted admitted, AuthenticatedIdentity identity, ServingQueryRequest req, Map<String, String> limits, int timeoutSec)
            throws Exception
    {
        Target target = admitted.target();
        String session = String.join(",", limits.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).toList());
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(target.baseUrl() + "/v1/statement"))
                .timeout(Duration.ofSeconds(Math.max(10, timeoutSec + 5)))
                .header("Authorization", "Bearer " + jwtSigner.signForSubject(identity.account()))
                .header("X-Trino-User", identity.account())
                .header("X-Uqp-Data-Source", admitted.cid())
                .header("X-Uqp-Read-Only", "true")
                .header("X-Trino-Client-Tags", "uqp.wl=SERVING,uqp.ds=" + admitted.cid())
                .header("X-Trino-Session", session)
                .header("X-Forwarded-Proto", "https")
                .header("Content-Type", "text/plain; charset=utf-8");
        if (!target.isTrino()) {
            builder.header("X-Trino-Catalog", "c" + admitted.cid());
        }
        if (req.params() != null && !req.params().isEmpty()) {
            builder.header("X-Uqp-Params", Base64.getEncoder().encodeToString(MAPPER.writeValueAsBytes(req.params())));
        }
        HttpResponse<String> resp = backendClient.send(
                builder.POST(HttpRequest.BodyPublishers.ofString(req.sql(), StandardCharsets.UTF_8)).build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        checkBackendStatus(resp, "submit");
        return MAPPER.readTree(resp.body());
    }

    private JsonNode pollBackendUri(String uri, Duration wait)
            throws Exception
    {
        HttpRequest req = HttpRequest.newBuilder(URI.create(uri))
                .timeout(wait.isZero() || wait.isNegative() ? Duration.ofMillis(1) : wait)
                .header("Authorization", "Bearer " + jwtSigner.signForSubject(UqpForwardJwtSigner.INTERNAL_SUBJECT))
                .header("X-Forwarded-Proto", "https")
                .GET()
                .build();
        HttpResponse<String> resp = backendClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() == 410 && hasBackendCode(resp, "ADAPTER_OWNER_GONE")) {
            throw new BackendHttpException(410, "ADAPTER_OWNER_GONE", "原 Adapter 进程已失效");
        }
        if (resp.statusCode() == 404 || resp.statusCode() == 410) {
            throw new BackendHttpException(404, "QUERY_NOT_FOUND", "查询不存在或已结束");
        }
        checkBackendStatus(resp, "poll");
        return MAPPER.readTree(resp.body());
    }

    // F22: a busy adapter is 429 with Retry-After; anything else is the backend's trouble, not the caller's request
    private static void checkBackendStatus(HttpResponse<String> resp, String what)
            throws BackendHttpException
    {
        if (resp.statusCode() == 200) {
            return;
        }
        if (resp.statusCode() == 429) {
            throw new BackendHttpException(429, "ADAPTER_FULL", "数据源并发已满，请稍后重试");
        }
        if (resp.statusCode() == 503 && hasBackendCode(resp, "ADAPTER_OWNER_UNAVAILABLE")) {
            throw new BackendHttpException(503, "ADAPTER_OWNER_UNAVAILABLE", "Adapter 归属登记暂不可用");
        }
        String body = resp.body() == null ? "" : resp.body();
        log.warn("Backend %s answered HTTP %s: %s", what, resp.statusCode(), body.length() > 500 ? body.substring(0, 500) : body);
        throw new BackendHttpException(503, "BACKEND_UNAVAILABLE", BACKEND_UNAVAILABLE_MESSAGE);
    }

    private static boolean hasBackendCode(HttpResponse<String> response, String code)
    {
        try {
            JsonNode body = MAPPER.readTree(response.body());
            return body != null && code.equals(body.path("code").asText());
        }
        catch (IOException e) {
            return false;
        }
    }

    private void cancelQuietly(Target target, String nextUri)
    {
        if (!nextUri.isBlank()) {
            var _ = cancelBackendUri(resolveAbsoluteNextUri(target.baseUrl(), nextUri));
        }
    }

    // The backend's status, or -1 when it could not be reached
    private int cancelBackendUri(String uri)
    {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(uri))
                    .timeout(Duration.ofSeconds(5))
                    .header("Authorization", "Bearer " + jwtSigner.signForSubject(UqpForwardJwtSigner.INTERNAL_SUBJECT))
                    .header("X-Forwarded-Proto", "https")
                    .DELETE()
                    .build();
            return backendClient.send(req, HttpResponse.BodyHandlers.discarding()).statusCode();
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return -1;
        }
        catch (Exception e) {
            log.debug("Cancel of %s failed: %s", uri, e.getMessage());
            return -1;
        }
    }

    // gw-auth-serving F15: every refusal on the website entry leaves a REJECTED record
    private Response reject(HttpServletRequest servletReq, AuthenticatedIdentity identity, @Nullable ServingQueryRequest req, String stage, String reason, Response response)
    {
        Map<String, Object> rec = record("REJECTED", servletReq, identity, req);
        rec.put("stage", stage);
        rec.put("reason", reason);
        rec.put("httpStatus", response.getStatus());
        auditPublisher.publish(AUDIT_TOPIC, null, rec);
        return response;
    }

    private void emitSubmitAudit(HttpServletRequest servletReq, AuthenticatedIdentity identity, ServingQueryRequest req, Admitted admitted, Map<String, String> limits, String queryId)
    {
        Map<String, Object> rec = record("SUBMITTED", servletReq, identity, req);
        rec.put("queryId", queryId);
        rec.put("engine", admitted.datasource().engine().name());
        rec.put("forwardGroup", admitted.target().forwardGroup());
        rec.put("backend", admitted.target().baseUrl());
        rec.put("tables", List.of());
        rec.put("limits", limits);
        auditPublisher.publish(AUDIT_TOPIC, queryId, rec);
    }

    private Map<String, Object> record(String recordType, HttpServletRequest servletReq, AuthenticatedIdentity identity, @Nullable ServingQueryRequest req)
    {
        Map<String, Object> rec = new LinkedHashMap<>();
        rec.put("recordType", recordType);
        rec.put("recordId", UUID.randomUUID().toString());
        rec.put("recordTime", Instant.now().toEpochMilli());
        rec.put("entry", "serving");
        rec.put("gatewayInstance", config.gatewayInstanceId());
        rec.put("account", identity.account());
        rec.put("accountType", identity.accountType().name());
        rec.put("workload", identity.workload());
        rec.put("level", identity.level());
        rec.put("jti", identity.jti());
        rec.put("clientIp", identity.clientIp());
        rec.put("method", servletReq.getMethod());
        rec.put("path", servletReq.getRequestURI());
        rec.put("cid", req == null ? null : req.cid());
        String sql = req == null ? null : req.sql();
        rec.put("sql", sql);
        rec.put("sqlHash", sql == null ? null : sha256(sql));
        return rec;
    }

    private record DecodedQueryHandle(String backendKey, String nativeQueryId) {}

    // An adapter query id names its pod; a Trino query is found through its cluster's name
    private static String backendKey(Target target)
    {
        return target.isTrino() ? "trino:" + target.trinoCluster() : "adapter-qid";
    }

    private String resolveBackendBaseUrl(ServingSnapshot snap, String backendKey, String nativeQueryId)
    {
        if ("adapter-qid".equals(backendKey)) {
            return adapterDiscovery.resolveDirectPodUrlByQueryId(nativeQueryId).orElse(null);
        }
        if (backendKey.startsWith("trino:")) {
            return snap.trinoBackends().get(backendKey.substring("trino:".length()));
        }
        return null;
    }

    private String encodePublicQueryId(String account, String backendKey, String nativeQueryId)
    {
        return signToken(QUERY_TOKEN, account, encodeText(backendKey) + "~" + nativeQueryId);
    }

    private DecodedQueryHandle decodePublicQueryId(String account, String encoded)
    {
        String payload = verifyToken(QUERY_TOKEN, account, encoded);
        if (payload == null) {
            return null;
        }
        int separator = payload.indexOf('~');
        if (separator <= 0 || separator == payload.length() - 1) {
            return null;
        }
        return new DecodedQueryHandle(decodeText(payload.substring(0, separator)), payload.substring(separator + 1));
    }

    private String signToken(String purpose, String binding, String payload)
    {
        return encodeText(payload + "~" + signature(purpose, binding, payload));
    }

    private String verifyToken(String purpose, String binding, String token)
    {
        if (token == null || token.isBlank() || hmacKeyBytes.length == 0) {
            return null;
        }
        String raw;
        try {
            raw = decodeText(token);
        }
        catch (IllegalArgumentException _) {
            return null;
        }
        int separator = raw.lastIndexOf('~');
        if (separator <= 0) {
            return null;
        }
        String payload = raw.substring(0, separator);
        String expected = signature(purpose, binding, payload);
        if (!MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII), raw.substring(separator + 1).getBytes(StandardCharsets.UTF_8))) {
            return null;
        }
        return payload;
    }

    private String signature(String purpose, String binding, String payload)
    {
        if (hmacKeyBytes.length == 0) {
            throw new IllegalStateException("No serving query id HMAC key in " + config.servingHmacKeyFile());
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(hmacKeyBytes, "HmacSHA256"));
            // The binding is the submitting service account or its signed query ID. Base64url has no dots.
            byte[] full = mac.doFinal((purpose + "." + encodeText(binding) + "." + payload).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(full, 0, 16);
        }
        catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // The key comes only from its secret file; there is no built-in key (an empty one makes async queries unavailable)
    static byte[] loadHmacKey(String pathStr)
    {
        try {
            java.nio.file.Path p = java.nio.file.Path.of(pathStr);
            if (Files.isRegularFile(p)) {
                return Files.readString(p, StandardCharsets.UTF_8).trim().getBytes(StandardCharsets.UTF_8);
            }
        }
        catch (Exception e) {
            log.warn(e, "Cannot read the serving query id HMAC key %s", pathStr);
        }
        return new byte[0];
    }

    private static String encodeText(String text)
    {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    private static String decodeText(String text)
    {
        return new String(Base64.getUrlDecoder().decode(text), StandardCharsets.UTF_8);
    }

    private String decodeCursor(String publicQueryId, String cursor)
    {
        String path = verifyToken(CURSOR_TOKEN, publicQueryId, cursor);
        if (path == null || !path.startsWith("/v1/statement/") || path.contains("..") || path.contains("//")) {
            return null;
        }
        return path;
    }

    private static String extractPathAndQuery(String uri)
    {
        URI parsed = URI.create(uri);
        return parsed.getRawPath() + (parsed.getRawQuery() != null ? "?" + parsed.getRawQuery() : "");
    }

    // F18: the backend's nextUri carries the gateway's https scheme and port, so the backend is addressed directly
    static String resolveAbsoluteNextUri(String baseUrl, String nextUri)
    {
        return baseUrl + extractPathAndQuery(nextUri);
    }

    private static List<Map<String, Object>> extractColumns(JsonNode page)
    {
        List<Map<String, Object>> cols = new ArrayList<>();
        if (page.has("columns") && page.get("columns").isArray()) {
            for (JsonNode c : page.get("columns")) {
                cols.add(Map.of("name", c.path("name").asText(), "type", c.path("type").asText()));
            }
        }
        return cols;
    }

    private static void appendRows(JsonNode page, List<Object> target)
    {
        if (page.has("data") && page.get("data").isArray()) {
            for (JsonNode row : page.get("data")) {
                target.add(MAPPER.convertValue(row, List.class));
            }
        }
    }

    private static Response mapBackendError(JsonNode errNode, String queryId)
    {
        String errName = errNode.path("errorName").asText("BACKEND_ERROR");
        String msg = errNode.path("message").asText("查询失败");
        int status = switch (errName) {
            case "EXCEEDED_RESULT_LIMIT" -> 422;
            case "EXCEEDED_TIME_LIMIT" -> 504;
            case "SYNTAX_ERROR", "GENERIC_USER_ERROR" -> 400;
            default -> 500;
        };
        return err(status, errName, msg, queryId);
    }

    private static Response err(int status, String code, String msg, String queryId)
    {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", msg);
        if (queryId != null) {
            body.put("queryId", queryId);
        }
        Response.ResponseBuilder builder = Response.status(status).type(MediaType.APPLICATION_JSON_TYPE).entity(body);
        if (status == 429) {
            // LLD 4.1: ADAPTER_FULL carries Retry-After: 1
            builder.header("Retry-After", "1");
        }
        return builder.build();
    }

    private static Response authError(AuthFailureException e)
    {
        Response.ResponseBuilder b = Response.status(e.httpStatus())
                .type(MediaType.APPLICATION_JSON_TYPE)
                .entity(Map.of("code", e.reason(), "message", e.getMessage(), "clientIp", e.clientIp()));
        if (e.httpStatus() == 401) {
            b.header("WWW-Authenticate", "Bearer");
        }
        return b.build();
    }

    private static String sha256(String text)
    {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        }
        catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // A refusal already turned into its answer
    private static final class ApiError
            extends Exception
    {
        private final Response response;

        ApiError(Response response)
        {
            super(null, null, false, false);
            this.response = response;
        }
    }

    private static final class BackendHttpException
            extends Exception
    {
        final int statusCode;
        final String code;

        BackendHttpException(int statusCode, String code, String message)
        {
            super(message);
            this.statusCode = statusCode;
            this.code = code;
        }
    }
}
