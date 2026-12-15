package io.uqp.workspace.api;

import com.fasterxml.jackson.databind.JsonNode;
import io.javalin.http.Context;
import io.javalin.router.JavalinDefaultRoutingApi;
import io.uqp.workspace.ConsoleInternalClient;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.auth.OidcAuthService;
import io.uqp.workspace.auth.SecurityGuards;
import io.uqp.workspace.auth.WorkspaceAuth;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;
import io.uqp.workspace.domain.governance.ApprovalService;
import io.uqp.workspace.domain.governance.PrincipalStore;
import io.uqp.workspace.gateway.TrinoStatementBridge;
import io.uqp.workspace.gateway.TrinoStatementBridge.ColumnInfo;
import io.uqp.workspace.gateway.TrinoStatementBridge.DownloadPayload;
import io.uqp.workspace.gateway.TrinoStatementBridge.ExecutionSession;
import io.uqp.workspace.gateway.TrinoStatementBridge.ResultReader;
import io.uqp.workspace.store.WorkspaceStore;
import io.uqp.workspace.support.ResourceAclService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Registers all {@code /ws/api/v1/**} endpoints for the unified UQP lakehouse workbench.
 */
public final class WorkspaceRoutes
{
    private static final Logger log = LoggerFactory.getLogger(WorkspaceRoutes.class);

    public record RuntimeInfo(
            String podName,
            boolean airflowEnabled,
            String airflowPublicUrl,
            boolean jupyterEnabled,
            String jupyterPublicUrl,
            boolean sparkEtlEnabled,
            boolean oidcEnabled,
            boolean allowTokenLogin)
    {
        public static final RuntimeInfo DEFAULT = new RuntimeInfo("ws-local", false, "", false, "", false, false, true);
    }

    private final WorkspaceAuth auth;
    private final WorkspaceStore store;
    private final TrinoStatementBridge bridge;
    private final ConsoleInternalClient consoleClient;
    private final String gatewayPublicUrl;
    private final String consolePublicUrl;
    private final boolean governanceProxyEnabled;
    private final OidcAuthService oidcAuth;
    private final SecurityGuards securityGuards;
    private final ResourceAclService aclService;
    private final RuntimeInfo runtimeInfo;
    private final PrincipalStore principalStore;
    private final ApprovalService approvalService;
    private final String defaultOidcIssuer;

    public WorkspaceRoutes(
            WorkspaceAuth auth,
            WorkspaceStore store,
            TrinoStatementBridge bridge,
            ConsoleInternalClient consoleClient)
    {
        this(auth, store, bridge, consoleClient, "", "", false, null, null, null, RuntimeInfo.DEFAULT);
    }

    public WorkspaceRoutes(
            WorkspaceAuth auth,
            WorkspaceStore store,
            TrinoStatementBridge bridge,
            ConsoleInternalClient consoleClient,
            String gatewayPublicUrl,
            String consolePublicUrl)
    {
        this(auth, store, bridge, consoleClient, gatewayPublicUrl, consolePublicUrl, false, null, null, null, RuntimeInfo.DEFAULT);
    }

    public WorkspaceRoutes(
            WorkspaceAuth auth,
            WorkspaceStore store,
            TrinoStatementBridge bridge,
            ConsoleInternalClient consoleClient,
            String gatewayPublicUrl,
            String consolePublicUrl,
            boolean governanceProxyEnabled)
    {
        this(auth, store, bridge, consoleClient, gatewayPublicUrl, consolePublicUrl, governanceProxyEnabled, null, null, null, RuntimeInfo.DEFAULT);
    }

    public WorkspaceRoutes(
            WorkspaceAuth auth,
            WorkspaceStore store,
            TrinoStatementBridge bridge,
            ConsoleInternalClient consoleClient,
            String gatewayPublicUrl,
            String consolePublicUrl,
            boolean governanceProxyEnabled,
            OidcAuthService oidcAuth,
            SecurityGuards securityGuards,
            ResourceAclService aclService,
            RuntimeInfo runtimeInfo)
    {
        this(auth, store, bridge, consoleClient, gatewayPublicUrl, consolePublicUrl, governanceProxyEnabled,
                oidcAuth, securityGuards, aclService, runtimeInfo, null, null, "corp-oidc");
    }

    public WorkspaceRoutes(
            WorkspaceAuth auth,
            WorkspaceStore store,
            TrinoStatementBridge bridge,
            ConsoleInternalClient consoleClient,
            String gatewayPublicUrl,
            String consolePublicUrl,
            boolean governanceProxyEnabled,
            OidcAuthService oidcAuth,
            SecurityGuards securityGuards,
            ResourceAclService aclService,
            RuntimeInfo runtimeInfo,
            PrincipalStore principalStore,
            ApprovalService approvalService,
            String defaultOidcIssuer)
    {
        this.auth = auth;
        this.store = store;
        this.bridge = bridge;
        this.consoleClient = consoleClient;
        this.gatewayPublicUrl = gatewayPublicUrl == null ? "" : gatewayPublicUrl;
        this.consolePublicUrl = consolePublicUrl == null ? "" : consolePublicUrl;
        this.governanceProxyEnabled = governanceProxyEnabled;
        this.oidcAuth = oidcAuth;
        this.securityGuards = securityGuards;
        this.aclService = aclService;
        this.runtimeInfo = runtimeInfo == null ? RuntimeInfo.DEFAULT : runtimeInfo;
        this.principalStore = principalStore;
        this.approvalService = approvalService;
        this.defaultOidcIssuer = (defaultOidcIssuer == null || defaultOidcIssuer.isBlank()) ? "corp-oidc" : defaultOidcIssuer.trim();
    }

    public void register(JavalinDefaultRoutingApi app)
    {
        /* ---- Session & Standard OIDC PKCE Auth ---- */
        app.get("/ws/api/v1/auth/config", this::authConfig);
        app.get("/ws/api/v1/auth/oidc/login", this::oidcLogin);
        app.get("/ws/api/v1/auth/oidc/callback", this::oidcCallback);
        app.post("/ws/api/v1/session", this::login);
        app.get("/ws/api/v1/session", this::currentSession);
        app.delete("/ws/api/v1/session", this::logout);

        /* ---- Unified V2 Resource RBAC ACLs ---- */
        app.get("/ws/api/v1/acl/{kind}/{id}", this::listResourceAcl);
        app.put("/ws/api/v1/acl/{kind}/{id}", this::replaceResourceAcl);
        app.get("/ws/api/v1/job-projects/{projectId}/members", this::listJobProjectMembers);
        app.put("/ws/api/v1/job-projects/{projectId}/members", this::replaceJobProjectMembers);

        /* ---- Bootstrap & Quota ---- */
        app.get("/ws/api/v1/bootstrap", this::bootstrap);
        app.get("/ws/api/v1/quota", this::quota);

        /* ---- Real Lazy Catalog Discovery ---- */
        app.get("/ws/api/v1/catalogs", this::listCatalogs);
        app.get("/ws/api/v1/catalogs/{cid}/schemas", this::listSchemas);
        app.get("/ws/api/v1/catalogs/{cid}/tables", this::listTables);
        app.get("/ws/api/v1/catalogs/{cid}/columns", this::listColumns);
        app.get("/ws/api/v1/catalogs/{cid}/preview", this::previewTable);

        /* ---- Real Statement Execution + Cancel + Audited Download ---- */
        app.post("/ws/api/v1/statements", this::submitStatement);
        app.get("/ws/api/v1/statements/{id}", this::pollStatement);
        app.delete("/ws/api/v1/statements/{id}", this::cancelStatement);
        app.get("/ws/api/v1/statements/{id}/download", this::downloadStatement);

        /* ---- Tenant-Isolated Folders ---- */
        app.get("/ws/api/v1/folders", this::listFolders);
        app.post("/ws/api/v1/folders", this::createFolder);
        app.put("/ws/api/v1/folders/{id}", this::updateFolder);
        app.delete("/ws/api/v1/folders/{id}", this::deleteFolder);

        /* ---- Tenant-Isolated Saved Queries, Versions, Comments, ACL ---- */
        app.get("/ws/api/v1/queries", this::listQueries);
        app.post("/ws/api/v1/queries", this::createQuery);
        app.get("/ws/api/v1/queries/{id}", this::getQuery);
        app.post("/ws/api/v1/queries/{id}/run", this::runSavedQuery);
        app.put("/ws/api/v1/queries/{id}", this::updateQuery);
        app.delete("/ws/api/v1/queries/{id}", this::deleteQuery);
        app.get("/ws/api/v1/queries/{id}/comments", this::listComments);
        app.post("/ws/api/v1/queries/{id}/comments", this::addComment);
        app.put("/ws/api/v1/queries/{id}/comments/{cid}/resolve", this::toggleCommentResolved);
        app.delete("/ws/api/v1/queries/{id}/comments/{cid}", this::deleteComment);
        app.get("/ws/api/v1/queries/{id}/acl", this::listAcl);
        app.put("/ws/api/v1/queries/{id}/acl", this::replaceAcl);

        /* ---- Favorites, Recents, History, Audit ---- */
        app.post("/ws/api/v1/favorites/toggle", this::toggleFavorite);
        app.get("/ws/api/v1/favorites/tables", this::listFavoriteTables);
        app.get("/ws/api/v1/recents", this::listRecents);
        app.post("/ws/api/v1/recents", this::recordRecent);
        app.get("/ws/api/v1/history", this::listHistory);
        app.delete("/ws/api/v1/history/{id}", this::deleteHistory);
        app.get("/ws/api/v1/audit", this::listAudit);
    }

    /* ==================== Session & OIDC ==================== */

    private void authConfig(Context ctx)
    {
        boolean oidcOn = oidcAuth != null && oidcAuth.isEnabled();
        boolean tokenOn = oidcAuth == null || oidcAuth.allowTokenLogin();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("oidcEnabled", oidcOn);
        out.put("allowTokenLogin", tokenOn);
        out.put("oidcLoginUrl", oidcOn ? "/ws/api/v1/auth/oidc/login" : "");
        ctx.status(200).json(out);
    }

    private void oidcLogin(Context ctx)
    {
        if (oidcAuth == null || !oidcAuth.isEnabled()) {
            throw WorkspaceApiException.badRequest("OIDC_NOT_CONFIGURED", "尚未启用标准 OIDC 单点登录");
        }
        String origin = SecurityGuards.requestOrigin(ctx.req(), securityGuards != null && securityGuards.trustsProxyHeaders());
        String next = ctx.queryParam("next");
        String authorizeUrl = oidcAuth.beginLogin(origin, next);
        ctx.redirect(authorizeUrl);
    }

    private void oidcCallback(Context ctx)
    {
        if (oidcAuth == null || !oidcAuth.isEnabled()) {
            throw WorkspaceApiException.badRequest("OIDC_NOT_CONFIGURED", "尚未启用标准 OIDC 单点登录");
        }
        if (securityGuards != null) {
            securityGuards.checkLoginRateLimit(ctx, clientIp(ctx));
        }
        String code = ctx.queryParam("code");
        String state = ctx.queryParam("state");
        OidcAuthService.CallbackOutcome outcome = oidcAuth.handleCallback(code, state);
        AuthenticatedUser user = outcome.user();
        String pid = null;
        String sub = user.account();
        if (principalStore != null) {
            OidcAuthService.OAuthProfile p = outcome.profile();
            Map<String, Object> upserted = principalStore.upsertUserPrincipal(
                    user.tenant(),
                    p != null ? p.issuer() : defaultOidcIssuer,
                    p != null ? p.sub() : user.account(),
                    p != null ? p.clientId() : "",
                    user.account(),
                    p != null ? p.displayName() : user.account(),
                    p != null ? p.email() : "",
                    user.identity().deptPath());
            pid = String.valueOf(upserted.get("id"));
            sub = String.valueOf(upserted.get("oauthSub"));
        }
        store.audit(user.tenant(), user.account(), "OIDC_LOGIN", "session", user.sid(), clientIp(ctx),
                Map.of("role", user.identity().role()), pid, sub, null);
        ctx.header("Set-Cookie", auth.setCookieHeader(user.cookie()));
        ctx.redirect(outcome.redirectAfter());
    }

    private void login(Context ctx)
    {
        if (securityGuards != null) {
            securityGuards.checkLoginRateLimit(ctx, clientIp(ctx));
        }
        if (oidcAuth != null && !oidcAuth.allowTokenLogin()) {
            throw WorkspaceApiException.forbidden("TOKEN_LOGIN_DISABLED", "当前环境已关闭手动 Token 登录，请使用企业 OIDC 单点登录");
        }
        JsonNode body = parseBody(ctx);
        String token = body.path("token").asText("").trim();
        if (token.isEmpty()) {
            throw WorkspaceApiException.badRequest("EMPTY_TOKEN", "请粘贴企业 SSO Token 后登录");
        }
        AuthenticatedUser user = auth.loginWithSsoToken(token);
        String pid = null;
        String sub = user.account();
        if (principalStore != null) {
            Map<String, Object> upserted = principalStore.upsertUserPrincipal(
                    user.tenant(), defaultOidcIssuer, user.account(), "", user.account(), user.account(), "",
                    user.identity().deptPath());
            pid = String.valueOf(upserted.get("id"));
            sub = String.valueOf(upserted.get("oauthSub"));
        }
        store.audit(user.tenant(), user.account(), "LOGIN", "session", user.sid(), clientIp(ctx),
                Map.of("role", user.identity().role()), pid, sub, null);
        ctx.header("Set-Cookie", auth.setCookieHeader(user.cookie()));
        ctx.status(200).json(sessionPayload(user));
    }

    private ResourceAclService requireAcl()
    {
        if (aclService == null) {
            throw new WorkspaceApiException(503, "ACL_UNAVAILABLE", "资源权限服务未初始化");
        }
        return aclService;
    }

    private void listJobProjectMembers(Context ctx)
    {
        AuthenticatedUser user = requireUser(ctx);
        ctx.json(requireAcl().jobs().listMembers(user, ctx.pathParam("projectId")));
    }

    private void replaceJobProjectMembers(Context ctx)
    {
        AuthenticatedUser user = requireUser(ctx);
        String project = ctx.pathParam("projectId");
        var saved = requireAcl().jobs().replaceMembers(user, project, parseBody(ctx));
        store.audit(user.tenant(), user.account(), "JOB_PROJECT_MEMBERS_UPDATE", "job_project",
                project, clientIp(ctx), Map.of("count", ((java.util.Collection<?>) saved.get("members")).size()));
        ctx.json(saved);
    }

    private void listResourceAcl(Context ctx)
    {
        AuthenticatedUser user = requireUser(ctx);
        String kind = ctx.pathParam("kind");
        String id = ctx.pathParam("id");
        if ("job".equals(kind)) {
            ctx.json(requireAcl().jobs().list(user, id));
            return;
        }
        if ("query".equals(kind)) {
            ctx.json(Map.of("entries", store.listQueryAcl(user.tenant(), user.account(), isAdminOfCurrentTenant(user), id)));
            return;
        }
        ctx.status(200).json(Map.of("entries", requireAcl().listAcl(user, kind, id)));
    }

    private void replaceResourceAcl(Context ctx)
    {
        AuthenticatedUser user = requireUser(ctx);
        if (aclService == null) {
            throw new WorkspaceApiException(503, "ACL_UNAVAILABLE", "资源权限服务未初始化");
        }
        JsonNode body = parseBody(ctx);
        String kind = ctx.pathParam("kind");
        String rid = ctx.pathParam("id");
        if ("job".equals(kind)) {
            var result = aclService.jobs().replace(user, rid, body);
            store.audit(user.tenant(), user.account(), "RESOURCE_ACL_UPDATE", kind, rid, clientIp(ctx),
                    Map.of("count", ((List<?>) result.get("entries")).size()));
            ctx.json(result);
            return;
        }
        if (!body.path("entries").isArray()) {
            throw WorkspaceApiException.badRequest("INVALID_ACL", "entries 必须为数组");
        }
        List<Map<String, String>> entries = new ArrayList<>();
        if (body.has("entries") && body.get("entries").isArray()) {
            for (JsonNode n : body.get("entries")) {
                String permission = n.path("permission").asText("VIEWER");
                if ("query".equals(kind)) {
                    permission = switch (ResourceAclService.normalizePermission(permission)) {
                        case "VIEWER" -> "VIEW";
                        case "EDITOR" -> "EDIT";
                        default -> throw WorkspaceApiException.badRequest("INVALID_ACL", "查询仅支持查看和编辑权限");
                    };
                }
                entries.add(Map.of(
                        "granteeKind", n.path("granteeKind").asText("USER"),
                        "granteeId", n.path("granteeId").asText(""),
                        "permission", permission));
            }
        }
        boolean admin = isAdminOfCurrentTenant(user);
        List<Map<String, Object>> saved = "query".equals(kind)
                ? store.replaceQueryAcl(user.tenant(), user.account(), admin, rid, entries)
                : aclService.replaceAcl(user.tenant(), user.account(), admin, kind, rid, entries);
        store.audit(user.tenant(), user.account(), "RESOURCE_ACL_UPDATE", kind, rid, clientIp(ctx), Map.of("count", saved.size()));
        ctx.status(200).json(Map.of("entries", saved));
    }

    private void currentSession(Context ctx)
    {
        AuthenticatedUser user = requireUser(ctx);
        ctx.status(200).json(sessionPayload(user));
    }

    private void logout(Context ctx)
    {
        String cookie = ctx.cookie(WorkspaceAuth.COOKIE_NAME);
        try {
            auth.verifyCookie(cookie).ifPresent(s -> {
                String tenant = "unknown";
                if (consoleClient != null) {
                    try {
                        tenant = consoleClient.fetchIdentity(s.account()).tenant();
                    }
                    catch (Exception ignored) {
                    }
                }
                store.audit(tenant, s.account(), "LOGOUT", "session", s.sid(), clientIp(ctx), Map.of());
            });
        }
        catch (RuntimeException ignored) {
        }
        auth.logout(cookie);
        ctx.header("Set-Cookie", WorkspaceAuth.clearCookieHeader());
        ctx.status(204);
    }

    /* ==================== Bootstrap & Quota ==================== */

    private void bootstrap(Context ctx)
    {
        AuthenticatedUser user = requireUser(ctx);
        Map<String, Object> payload = new LinkedHashMap<>(sessionPayload(user));
        Map<String, Object> caps = new LinkedHashMap<>();
        caps.put("workspace", true);
        caps.put("governance", governanceProxyEnabled && user.identity().canAdministerTenant());
        caps.put("dashboards", true);
        caps.put("notebooks", true);
        caps.put("jobs", true);
        caps.put("lakehouseFull", true);
        caps.put("airflow", runtimeInfo.airflowEnabled());
        caps.put("jupyter", runtimeInfo.jupyterEnabled());
        caps.put("sparkEtl", runtimeInfo.sparkEtlEnabled());
        payload.put("capabilities", caps);
        payload.put("podName", runtimeInfo.podName());
        payload.put("gatewayPublicUrl", gatewayPublicUrl);
        payload.put("consolePublicUrl", consolePublicUrl);
        payload.put("airflowEnabled", runtimeInfo.airflowEnabled());
        payload.put("airflowPublicUrl", runtimeInfo.airflowPublicUrl());
        payload.put("jupyterEnabled", runtimeInfo.jupyterEnabled());
        payload.put("jupyterPublicUrl", runtimeInfo.jupyterPublicUrl());
        payload.put("sparkEtlEnabled", runtimeInfo.sparkEtlEnabled());
        payload.put("oidcEnabled", runtimeInfo.oidcEnabled());
        payload.put("allowTokenLogin", runtimeInfo.allowTokenLogin());
        if (principalStore != null) {
            payload.put("principal", principalStore.ensureUserPrincipal(user, defaultOidcIssuer));
        }
        if (approvalService != null) {
            payload.put("governance", approvalService.publicConfig());
        }
        ctx.status(200).json(payload);
    }

    private void quota(Context ctx)
    {
        AuthenticatedUser user = requireUser(ctx);
        try {
            JsonNode q = consoleClient.fetchQuota(user.tenant(), user.account());
            ctx.status(200).json(q);
        }
        catch (IOException e) {
            log.warn("Quota fetch failed for tenant={}: {}", user.tenant(), e.toString());
            throw new WorkspaceApiException(503, "QUOTA_UNAVAILABLE", "实时配额服务暂不可达，请稍后重试");
        }
    }

    /* ==================== Catalogs ==================== */

    private void listCatalogs(Context ctx)
    {
        AuthenticatedUser user = requireUser(ctx);
        String ssoToken = auth.requireUserSsoToken(user);
        List<Map<String, Object>> list = bridge.listCatalogs(
                user.tenant(), user.account(), ssoToken, clientIp(ctx), user.identity().dedicatedEndpoint());
        ctx.status(200).json(Map.of("catalogs", list));
    }

    private void listSchemas(Context ctx)
    {
        AuthenticatedUser user = requireUser(ctx);
        String ssoToken = auth.requireUserSsoToken(user);
        String cid = ctx.pathParam("cid");
        String engine = ctx.queryParam("engine");
        String catalog = ctx.queryParam("catalog");
        List<String> schemas = bridge.listSchemas(
                user.tenant(), user.account(), ssoToken, clientIp(ctx), user.identity().dedicatedEndpoint(), cid, engine, catalog);
        ctx.status(200).json(Map.of("schemas", schemas));
    }

    private void listTables(Context ctx)
    {
        AuthenticatedUser user = requireUser(ctx);
        String ssoToken = auth.requireUserSsoToken(user);
        String cid = ctx.pathParam("cid");
        String engine = ctx.queryParam("engine");
        String catalog = ctx.queryParam("catalog");
        String schema = ctx.queryParam("schema");
        List<String> tables = bridge.listTables(
                user.tenant(), user.account(), ssoToken, clientIp(ctx), user.identity().dedicatedEndpoint(), cid, engine, catalog, schema);
        ctx.status(200).json(Map.of("tables", tables));
    }

    private void listColumns(Context ctx)
    {
        AuthenticatedUser user = requireUser(ctx);
        String ssoToken = auth.requireUserSsoToken(user);
        String cid = ctx.pathParam("cid");
        String engine = ctx.queryParam("engine");
        String catalog = ctx.queryParam("catalog");
        String schema = ctx.queryParam("schema");
        String table = ctx.queryParam("table");
        List<Map<String, Object>> cols = bridge.listColumns(
                user.tenant(), user.account(), ssoToken, clientIp(ctx), user.identity().dedicatedEndpoint(), cid, engine, catalog, schema, table);
        ctx.status(200).json(Map.of("columns", cols));
    }

    private void previewTable(Context ctx)
    {
        AuthenticatedUser user = requireUser(ctx);
        String ssoToken = auth.requireUserSsoToken(user);
        String cid = ctx.pathParam("cid");
        String engine = ctx.queryParam("engine");
        String catalog = ctx.queryParam("catalog");
        String schema = ctx.queryParam("schema");
        String table = ctx.queryParam("table");
        int limit = parseIntParam(ctx.queryParam("limit"), 50);
        Map<String, Object> result = bridge.previewTable(
                ssoToken, clientIp(ctx), user.identity().dedicatedEndpoint(), cid, engine, catalog, schema, table, limit);
        ctx.status(200).json(result);
    }

    /* ==================== Statements ==================== */

    private static String queryEngine(JsonNode body)
    {
        if (body.hasNonNull("engine") && !body.get("engine").isTextual()) {
            throw WorkspaceApiException.badRequest("INVALID_FIELD", "engine 必须是字符串");
        }
        return textOrNull(body, "engine");
    }

    private void submitStatement(Context ctx)
    {
        AuthenticatedUser user = requireUser(ctx);
        String ssoToken = auth.requireUserSsoToken(user);
        JsonNode body = parseBody(ctx);
        String engine = queryEngine(body);
        String sql = body.path("sql").asText("");
        JsonNode parameters = body.get("parameters");
        if (parameters != null && !parameters.isNull() && (!parameters.isObject() || !parameters.isEmpty())) {
            sql = SavedQueryParameters.bind(sql, parameters);
        }
        String cid = textOrNull(body, "cid");
        String catalog = body.path("catalog").asText("");
        String schema = body.path("schema").asText("");
        String queryId = textOrNull(body, "queryId");
        String queryName = body.path("queryName").asText("");
        boolean readOnly = body.path("readOnly").asBoolean(false);
        boolean bypassCache = body.path("bypassCache").asBoolean(false);
        int limit = body.path("limit").asInt(1000);
        if (!readOnly && approvalService != null) {
            approvalService.enforceDdlGate(sql, schema);
        }

        ExecutionSession session = bridge.submit(
                user.tenant(), user.account(), ssoToken, clientIp(ctx), user.identity().dedicatedEndpoint(),
                queryId, queryName, cid, engine, catalog, schema, sql, readOnly, limit, bypassCache);
        store.audit(user.tenant(), user.account(), "RUN_QUERY", "statement", session.id, clientIp(ctx),
                Map.of("cid", cid == null ? "" : cid, "engine", "TRINO", "readOnly", readOnly, "cacheHit", session.cacheHit));
        ctx.status(202).json(session.toView());
    }

    private ResultReader resultReader(Context ctx, AuthenticatedUser user)
    {
        return new ResultReader(user.tenant(), user.account(), auth.requireUserSsoToken(user), clientIp(ctx),
                user.identity().dedicatedEndpoint());
    }

    private void pollStatement(Context ctx)
    {
        AuthenticatedUser user = requireUser(ctx);
        Map<String, Object> view = bridge.getSessionView(ctx.pathParam("id"), resultReader(ctx, user));
        ctx.status(200).json(view);
    }

    private void cancelStatement(Context ctx)
    {
        AuthenticatedUser user = requireUser(ctx);
        Map<String, Object> view = bridge.cancelView(ctx.pathParam("id"), user.tenant(), user.account(), isAdminOfCurrentTenant(user));
        store.audit(user.tenant(), user.account(), "CANCEL_QUERY", "statement", ctx.pathParam("id"), clientIp(ctx),
                Map.of("gatewayQueryId", String.valueOf(view.getOrDefault("gatewayQueryId", ""))));
        ctx.status(200).json(view);
    }

    private void downloadStatement(Context ctx)
            throws IOException
    {
        AuthenticatedUser user = requireUser(ctx);
        DownloadPayload spill = bridge.readSpillForDownload(ctx.pathParam("id"), resultReader(ctx, user));
        String format = (ctx.queryParam("format") == null ? "csv" : ctx.queryParam("format")).trim().toLowerCase(Locale.ROOT);
        if (!List.of("csv", "json", "tsv").contains(format)) {
            throw WorkspaceApiException.badRequest("INVALID_FORMAT", "导出格式仅支持 csv、json 或 tsv");
        }

        // Count rows up front so the export approval threshold gate runs BEFORE emitting payload bytes.
        long totalRows = 0;
        try (BufferedReader counter = new BufferedReader(new InputStreamReader(new ByteArrayInputStream(spill.jsonlBytes()), StandardCharsets.UTF_8))) {
            String line;
            while ((line = counter.readLine()) != null) {
                if (!line.isBlank()) {
                    totalRows++;
                }
            }
        }
        String consumedApprovalId = approvalService != null
                ? approvalService.enforceAndConsumeExportGate(user, spill.id(), format, totalRows, ctx.queryParam("approvalId"))
                : null;

        List<ColumnInfo> cols = spill.columns();
        StringBuilder out = new StringBuilder();
        long exportedRows = 0;
        try {
            if ("csv".equals(format)) {
                // UTF-8 BOM for Windows Excel Chinese compatibility
                out.append('\uFEFF');
                out.append(joinCsv(cols.stream().map(c -> (Object) c.name()).toList())).append("\r\n");
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(new ByteArrayInputStream(spill.jsonlBytes()), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        JsonNode row = WorkspaceJson.tryParse(line);
                        if (row != null && row.isArray()) {
                            List<Object> vals = new ArrayList<>();
                            row.forEach(n -> vals.add(n.isNull() ? null : (n.isTextual() ? n.asText() : n.toString())));
                            out.append(joinCsv(vals)).append("\r\n");
                            exportedRows += 1;
                        }
                    }
                }
                ctx.contentType("text/csv; charset=utf-8");
            }
            else if ("tsv".equals(format)) {
                out.append(String.join("\t", cols.stream().map(ColumnInfo::name).toList())).append("\n");
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(new ByteArrayInputStream(spill.jsonlBytes()), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        JsonNode row = WorkspaceJson.tryParse(line);
                        if (row != null && row.isArray()) {
                            List<String> vals = new ArrayList<>();
                            row.forEach(n -> vals.add(n.isNull() ? "" : (n.isTextual() ? n.asText() : n.toString()).replaceAll("[\\t\\r\\n]", " ")));
                            out.append(String.join("\t", vals)).append("\n");
                            exportedRows += 1;
                        }
                    }
                }
                ctx.contentType("text/tab-separated-values; charset=utf-8");
            }
            else {
                List<Map<String, Object>> objects = new ArrayList<>();
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(new ByteArrayInputStream(spill.jsonlBytes()), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        JsonNode row = WorkspaceJson.tryParse(line);
                        if (row != null && row.isArray()) {
                            Map<String, Object> obj = new LinkedHashMap<>();
                            for (int i = 0; i < cols.size(); i++) {
                                JsonNode cell = i < row.size() ? row.get(i) : null;
                                obj.put(cols.get(i).name(), cell == null || cell.isNull() ? null : WorkspaceJson.MAPPER.convertValue(cell, Object.class));
                            }
                            objects.add(obj);
                            exportedRows += 1;
                        }
                    }
                }
                out.append(WorkspaceJson.write(objects));
                ctx.contentType("application/json; charset=utf-8");
            }
            if (approvalService != null && consumedApprovalId != null) {
                approvalService.finishExportApproval(user.tenant(), consumedApprovalId, true, exportedRows, format, null);
            }
        }
        catch (IOException | RuntimeException e) {
            if (approvalService != null && consumedApprovalId != null) {
                approvalService.finishExportApproval(user.tenant(), consumedApprovalId, false, exportedRows, format, e.getMessage());
            }
            throw e;
        }

        String pid = principalStore == null ? null : principalStore.findPrincipalIdForAccount(user.tenant(), user.account());
        store.audit(user.tenant(), user.account(), "EXPORT_RESULT", "statement", spill.id(), clientIp(ctx),
                Map.of("format", format, "exportedRows", exportedRows, "cid", spill.cid() == null ? "" : spill.cid()),
                pid, user.account(), consumedApprovalId);
        ctx.header("Content-Disposition", "attachment; filename=\"uqp-" + spill.id() + "." + format + "\"");
        ctx.header("Cache-Control", "no-store");
        ctx.status(200).result(out.toString().getBytes(StandardCharsets.UTF_8));
    }

    /* ==================== Folders ==================== */

    private void listFolders(Context ctx)
    {
        AuthenticatedUser user = requireUser(ctx);
        ctx.status(200).json(Map.of("folders", store.listFolders(user.tenant())));
    }

    private void createFolder(Context ctx)
    {
        AuthenticatedUser user = requireUser(ctx);
        JsonNode body = parseBody(ctx);
        Map<String, Object> created = store.createFolder(user.tenant(), user.account(), textOrNull(body, "parentId"), body.path("name").asText(""));
        store.audit(user.tenant(), user.account(), "FOLDER_CREATE", "folder", String.valueOf(created.get("id")), clientIp(ctx), Map.of("name", created.get("name")));
        ctx.status(201).json(created);
    }

    private void updateFolder(Context ctx)
    {
        AuthenticatedUser user = requireUser(ctx);
        JsonNode body = parseBody(ctx);
        String id = ctx.pathParam("id");
        store.updateFolder(user.tenant(), user.account(), isAdminOfCurrentTenant(user), id, textOrNull(body, "name"), textOrNull(body, "parentId"), body.has("parentId"));
        ctx.status(204);
    }

    private void deleteFolder(Context ctx)
    {
        AuthenticatedUser user = requireUser(ctx);
        String id = ctx.pathParam("id");
        store.deleteFolder(user.tenant(), user.account(), isAdminOfCurrentTenant(user), id);
        store.audit(user.tenant(), user.account(), "FOLDER_DELETE", "folder", id, clientIp(ctx), Map.of());
        ctx.status(204);
    }

    /* ==================== Queries, Comments, ACL ==================== */

    private void listQueries(Context ctx)
    {
        AuthenticatedUser user = requireUser(ctx);
        ctx.status(200).json(Map.of("queries", store.listQueries(user.tenant(), user.account(), isAdminOfCurrentTenant(user))));
    }

    private void getQuery(Context ctx)
    {
        AuthenticatedUser user = requireUser(ctx);
        ctx.status(200).json(store.getQuery(user.tenant(), user.account(), isAdminOfCurrentTenant(user), ctx.pathParam("id")));
    }

    /** The browser selects an asset and values. SQL, catalog, caller and read-only mode are server owned. */
    private void runSavedQuery(Context ctx)
    {
        AuthenticatedUser user = requireUser(ctx);
        String id = ctx.pathParam("id");
        Map<String, Object> saved = store.getQuery(user.tenant(), user.account(), isAdminOfCurrentTenant(user), id);
        JsonNode body = parseBody(ctx);
        body.fieldNames().forEachRemaining(field -> {
            if (!field.equals("parameters") && !field.equals("limit")) {
                throw WorkspaceApiException.badRequest("INVALID_FIELD", "运行已保存的查询只接受参数和预览行数");
            }
        });
        String sql = SavedQueryParameters.bind((String) saved.get("sql"), body.get("parameters"));
        String token = auth.requireUserSsoToken(user);
        String engine = TrinoStatementBridge.requireTrinoEngine((String) saved.get("engine"));
        String cid = saved.get("cid") == null ? "" : String.valueOf(saved.get("cid"));
        String catalog = (String) saved.get("catalog");
        String ip = clientIp(ctx);
        String endpoint = user.identity().dedicatedEndpoint();
        if (!cid.isBlank() || !catalog.isBlank() || "bd-cli".equals(saved.get("source"))) {
            var target = SavedQueryTarget.resolve(cid, catalog, bridge.listCatalogs(user.tenant(), user.account(), token, ip, endpoint));
            cid = target.cid();
            catalog = target.catalog();
        }
        ExecutionSession session = bridge.submit(user.tenant(), user.account(), token, ip, endpoint,
                id, (String) saved.get("name"), cid, engine, catalog, (String) saved.get("schema"), sql,
                true, body.path("limit").asInt(1000), true);
        store.audit(user.tenant(), user.account(), "RUN_QUERY", "statement", session.id, ip,
                Map.of("queryId", id, "source", saved.get("source"), "readOnly", true));
        ctx.status(202).json(session.toView());
    }

    private void createQuery(Context ctx)
    {
        AuthenticatedUser user = requireUser(ctx);
        JsonNode body = parseBody(ctx);
        List<String> tags = new ArrayList<>();
        if (body.has("tags") && body.get("tags").isArray()) {
            body.get("tags").forEach(n -> tags.add(n.asText()));
        }
        Map<String, Object> created = store.createQuery(
                user.tenant(), user.account(),
                body.path("name").asText(""),
                body.path("description").asText(""),
                body.path("sql").asText(""),
                textOrNull(body, "folderId"),
                textOrNull(body, "cid"),
                body.path("catalog").asText(""),
                body.path("schema").asText(""),
                queryEngine(body),
                tags);
        store.audit(user.tenant(), user.account(), "QUERY_CREATE", "query", String.valueOf(created.get("id")), clientIp(ctx), Map.of("name", created.get("name")));
        ctx.status(201).json(created);
    }

    private void updateQuery(Context ctx)
    {
        AuthenticatedUser user = requireUser(ctx);
        JsonNode body = parseBody(ctx);
        String id = ctx.pathParam("id");
        List<String> tags = null;
        if (body.has("tags") && body.get("tags").isArray()) {
            tags = new ArrayList<>();
            for (JsonNode n : body.get("tags")) {
                tags.add(n.asText());
            }
        }
        Map<String, Object> updated = store.updateQuery(
                user.tenant(), user.account(), isAdminOfCurrentTenant(user), id,
                body.has("name") ? body.get("name").asText() : null,
                body.has("description") ? body.get("description").asText() : null,
                body.has("sql") ? body.get("sql").asText() : null,
                textOrNull(body, "folderId"),
                body.has("folderId"),
                body.has("cid") ? textOrNull(body, "cid") : null,
                body.has("catalog") ? body.get("catalog").asText() : null,
                body.has("schema") ? body.get("schema").asText() : null,
                queryEngine(body),
                tags,
                textOrNull(body, "comment"));
        store.audit(user.tenant(), user.account(), "QUERY_UPDATE", "query", id, clientIp(ctx), Map.of("name", updated.get("name")));
        ctx.status(200).json(updated);
    }

    private void deleteQuery(Context ctx)
    {
        AuthenticatedUser user = requireUser(ctx);
        String id = ctx.pathParam("id");
        store.deleteQuery(user.tenant(), user.account(), isAdminOfCurrentTenant(user), id);
        store.audit(user.tenant(), user.account(), "QUERY_DELETE", "query", id, clientIp(ctx), Map.of());
        ctx.status(204);
    }

    private void listComments(Context ctx)
    {
        AuthenticatedUser user = requireUser(ctx);
        ctx.status(200).json(Map.of("comments", store.listComments(user.tenant(), user.account(), isAdminOfCurrentTenant(user), ctx.pathParam("id"))));
    }

    private void addComment(Context ctx)
    {
        AuthenticatedUser user = requireUser(ctx);
        JsonNode body = parseBody(ctx);
        ctx.status(201).json(store.addComment(user.tenant(), user.account(), isAdminOfCurrentTenant(user), ctx.pathParam("id"), body.path("body").asText("")));
    }

    private void toggleCommentResolved(Context ctx)
    {
        AuthenticatedUser user = requireUser(ctx);
        store.toggleCommentResolved(user.tenant(), user.account(), isAdminOfCurrentTenant(user), ctx.pathParam("id"), ctx.pathParam("cid"));
        ctx.status(204);
    }

    private void deleteComment(Context ctx)
    {
        AuthenticatedUser user = requireUser(ctx);
        store.deleteComment(user.tenant(), user.account(), isAdminOfCurrentTenant(user), ctx.pathParam("id"), ctx.pathParam("cid"));
        ctx.status(204);
    }

    private void listAcl(Context ctx)
    {
        AuthenticatedUser user = requireUser(ctx);
        ctx.status(200).json(Map.of("entries", store.listQueryAcl(user.tenant(), user.account(), isAdminOfCurrentTenant(user), ctx.pathParam("id"))));
    }

    private void replaceAcl(Context ctx)
    {
        AuthenticatedUser user = requireUser(ctx);
        JsonNode body = parseBody(ctx);
        String qid = ctx.pathParam("id");
        List<Map<String, String>> entries = new ArrayList<>();
        if (body.has("entries") && body.get("entries").isArray()) {
            for (JsonNode n : body.get("entries")) {
                entries.add(Map.of(
                        "granteeKind", n.path("granteeKind").asText("USER"),
                        "granteeId", n.path("granteeId").asText(""),
                        "permission", n.path("permission").asText("VIEW")));
            }
        }
        List<Map<String, Object>> saved = store.replaceQueryAcl(user.tenant(), user.account(), isAdminOfCurrentTenant(user), qid, entries);
        store.audit(user.tenant(), user.account(), "ACL_UPDATE", "query", qid, clientIp(ctx), Map.of("count", saved.size()));
        ctx.status(200).json(Map.of("entries", saved));
    }

    /* ==================== Favorites, Recents, History, Audit ==================== */

    private void toggleFavorite(Context ctx)
    {
        AuthenticatedUser user = requireUser(ctx);
        JsonNode body = parseBody(ctx);
        String kind = body.path("kind").asText("query");
        String targetId = body.path("targetId").asText("").trim();
        if (targetId.isEmpty()) {
            throw WorkspaceApiException.badRequest("INVALID_TARGET", "targetId 不能为空");
        }
        boolean active = store.toggleFavorite(user.tenant(), user.account(), kind, targetId);
        ctx.status(200).json(Map.of("favorite", active));
    }

    private void listFavoriteTables(Context ctx)
    {
        AuthenticatedUser user = requireUser(ctx);
        ctx.status(200).json(Map.of("tables", store.listFavoriteTables(user.tenant(), user.account())));
    }

    private void listRecents(Context ctx)
    {
        AuthenticatedUser user = requireUser(ctx);
        ctx.status(200).json(Map.of("recents", store.listRecents(user.tenant(), user.account())));
    }

    private void recordRecent(Context ctx)
    {
        AuthenticatedUser user = requireUser(ctx);
        JsonNode body = parseBody(ctx);
        store.recordRecent(user.tenant(), user.account(), body.path("kind").asText("query"),
                body.path("refId").asText(""), body.path("name").asText(""), body.path("path").asText(""));
        ctx.status(204);
    }

    private void listHistory(Context ctx)
    {
        AuthenticatedUser user = requireUser(ctx);
        int limit = parseIntParam(ctx.queryParam("limit"), 100);
        ctx.status(200).json(Map.of("history", store.listHistory(user.tenant(), user.account(), isAdminOfCurrentTenant(user), limit)));
    }

    private void deleteHistory(Context ctx)
    {
        AuthenticatedUser user = requireUser(ctx);
        store.deleteHistory(user.tenant(), user.account(), isAdminOfCurrentTenant(user), ctx.pathParam("id"));
        ctx.status(204);
    }

    private void listAudit(Context ctx)
    {
        AuthenticatedUser user = requireUser(ctx);
        int limit = parseIntParam(ctx.queryParam("limit"), 100);
        ctx.status(200).json(Map.of("logs", store.listAudit(user.tenant(), user.account(), isAdminOfCurrentTenant(user), limit)));
    }

    /* ==================== Helpers ==================== */

    private AuthenticatedUser requireUser(Context ctx)
    {
        return auth.authenticateCookie(ctx.cookie(WorkspaceAuth.COOKIE_NAME));
    }

    private static boolean isAdminOfCurrentTenant(AuthenticatedUser user)
    {
        return user.identity().canAdministerTenant();
    }

    private static Map<String, Object> sessionPayload(AuthenticatedUser user)
    {
        var id = user.identity();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("account", id.account());
        m.put("displayName", id.account());
        m.put("deptPath", id.deptPath());
        m.put("tenantId", id.tenant());
        m.put("tenantName", id.tenantName());
        m.put("vipTier", id.vipTier());
        m.put("trinoQuota", id.trinoQuota());
        m.put("sparkQuota", id.sparkQuota());
        m.put("defaultResourceGroup", id.defaultResourceGroup());
        m.put("dedicatedGateway", id.dedicatedGateway());
        m.put("dedicatedEndpoint", id.dedicatedEndpoint());
        m.put("role", id.role());
        m.put("platformAdmin", id.platformAdmin());
        m.put("adminTenants", id.adminTenants());
        m.put("visibleTenants", id.visibleTenants());
        m.put("reloadSeconds", id.reloadSeconds());
        m.put("dayOffset", id.dayOffset());
        m.put("expiresAt", user.cookie().expiresAt());
        return m;
    }

    private static JsonNode parseBody(Context ctx)
    {
        String raw = ctx.body();
        if (raw == null || raw.isBlank()) {
            return WorkspaceJson.MAPPER.createObjectNode();
        }
        JsonNode node = WorkspaceJson.tryParse(raw);
        if (node == null || !node.isObject()) {
            throw WorkspaceApiException.badRequest("INVALID_JSON", "请求体必须是合法的 JSON 对象");
        }
        return node;
    }

    private static String textOrNull(JsonNode node, String field)
    {
        if (!node.hasNonNull(field)) {
            return null;
        }
        String s = node.get(field).asText("").trim();
        return s.isEmpty() ? null : s;
    }

    private static int parseIntParam(String raw, int fallback)
    {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.trim());
        }
        catch (NumberFormatException e) {
            return fallback;
        }
    }

    private String clientIp(Context ctx)
    {
        return securityGuards != null ? securityGuards.resolveClientIp(ctx) : ctx.ip();
    }

    private static String joinCsv(List<Object> cells)
    {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cells.size(); i++) {
            if (i > 0) sb.append(',');
            Object v = cells.get(i);
            String s = v == null ? "" : String.valueOf(v);
            if (s.contains(",") || s.contains("\"") || s.contains("\n") || s.contains("\r")) {
                sb.append('"').append(s.replace("\"", "\"\"")).append('"');
            }
            else {
                sb.append(s);
            }
        }
        return sb.toString();
    }
}
