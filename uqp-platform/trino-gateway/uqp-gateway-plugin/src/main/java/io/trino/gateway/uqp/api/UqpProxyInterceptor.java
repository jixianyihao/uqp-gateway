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

import com.google.common.base.Splitter;
import com.google.inject.Inject;
import io.airlift.log.Logger;
import io.trino.gateway.ha.handler.schema.RoutingDestination;
import io.trino.gateway.proxyserver.MultiReadHttpServletRequest;
import io.trino.gateway.proxyserver.extension.ProxyRequestInterceptor;
import io.trino.gateway.uqp.auth.UqpAuthService;
import io.trino.gateway.uqp.auth.UqpAuthService.AuthFailureException;
import io.trino.gateway.uqp.auth.UqpForwardJwtSigner;
import io.trino.gateway.uqp.config.UqpAnalyticConfigStore;
import io.trino.gateway.uqp.config.UqpConfig;
import io.trino.gateway.uqp.config.UqpModels.AnalyticSnapshot;
import io.trino.gateway.uqp.config.UqpModels.AuthenticatedIdentity;
import io.trino.gateway.uqp.config.UqpModels.AuthzDecision;
import io.trino.gateway.uqp.config.UqpModels.CatalogMeta;
import io.trino.gateway.uqp.config.UqpModels.ConcurrencyGrant;
import io.trino.gateway.uqp.config.UqpModels.DataSourceMeta;
import io.trino.gateway.uqp.config.UqpModels.EngineType;
import io.trino.gateway.uqp.config.UqpModels.EnterpriseIdentity;
import io.trino.gateway.uqp.config.UqpModels.QueryCeiling;
import io.trino.gateway.uqp.config.UqpModels.ResourceGroupMeta;
import io.trino.gateway.uqp.config.UqpModels.TableAccess;
import io.trino.gateway.uqp.config.UqpModels.TableGrantResult;
import io.trino.gateway.uqp.config.UqpModels.TenantAccount;
import io.trino.gateway.uqp.config.UqpModels.TenantConcurrencyPolicy;
import io.trino.gateway.uqp.config.UqpModels.TenantEngine;
import io.trino.gateway.uqp.config.UqpModels.TenantGatewayMeta;
import io.trino.gateway.uqp.config.UqpModels.TenantMeta;
import io.trino.gateway.uqp.policy.ResourceGroupMatcher;
import io.trino.gateway.uqp.policy.ResourceGroupMatcher.MatchedResourceGroup;
import io.trino.gateway.uqp.policy.SessionProperties;
import io.trino.gateway.uqp.policy.SessionProperties.InvalidSessionException;
import io.trino.gateway.uqp.policy.SessionProperties.Property;
import io.trino.gateway.uqp.policy.TrinoSqlAnalyzer;
import io.trino.gateway.uqp.policy.TrinoSqlAnalyzer.AnalysisResult;
import io.trino.gateway.uqp.policy.TrinoSqlAnalyzer.RawTableRef;
import io.trino.gateway.uqp.policy.TrinoSqlAnalyzer.ShowCatalogsInfo;
import io.trino.gateway.uqp.quota.RedisQuotaManager;
import io.trino.gateway.uqp.quota.RedisQuotaManager.AcquireResult;
import io.trino.gateway.uqp.quota.RedisQuotaManager.TenantQuota;
import io.trino.gateway.uqp.routing.TrinoRoutingPolicyAdapter;
import io.trino.gateway.uqp.spi.UqpSpis.AccessAuthorizer;
import io.trino.gateway.uqp.spi.UqpSpis.AuditPublisher;
import io.trino.gateway.uqp.tenant.TenantResolver;
import jakarta.annotation.Nullable;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Predicate;

import static io.airlift.units.Duration.succinctDuration;
import static java.util.Objects.requireNonNull;
import static java.util.concurrent.TimeUnit.MILLISECONDS;

/**
 * Pure Trino analytic gateway interceptor: authenticates callers, enforces native Java {@link TrinoSqlAnalyzer}
 * read-only/table-level AuthZ & tenant/resource-group guardrails, acquires Redis concurrency slots, and routes
 * submissions and paging across Trino clusters.
 */
public class UqpProxyInterceptor
        implements ProxyRequestInterceptor
{
    private static final Logger log = Logger.get(UqpProxyInterceptor.class);
    private static final String ATTR_PENDING_ID = "uqp.pendingSlotId";
    private static final String ATTR_SUBMIT_META = "uqp.submitMeta";
    private static final String AUDIT_TOPIC = "uqp-audit-gateway";
    private static final String EXPECTED_FINGERPRINT = "X-Uqp-Expected-Fingerprint";
    private static final int MAX_SQL_CHARS = 512 * 1024;
    private static final int MAX_SQL_BYTES = MAX_SQL_CHARS * 4;
    private static final Set<String> PAGING_REMOVED_HEADERS = Set.of(
            "X-Forwarded-For", "X-Forwarded-Proto", "X-Forwarded-Host", "X-Forwarded-Port", "Forwarded",
            "X-Trino-Routing-Group", EXPECTED_FINGERPRINT);
    private static final Set<String> SUBMIT_REMOVED_BASE = PAGING_REMOVED_HEADERS;
    private static final Set<String> SUBMIT_REMOVED_SESSION = withExtra(SUBMIT_REMOVED_BASE, "X-Trino-Session");
    private static final Set<String> SUBMIT_REMOVED_RO = withExtra(SUBMIT_REMOVED_BASE, "X-Uqp-Read-Only");
    private static final Set<String> SUBMIT_REMOVED_RO_SESSION = withExtra(SUBMIT_REMOVED_RO, "X-Trino-Session");
    private static final Splitter TAG_SPLITTER = Splitter.on(',').trimResults().omitEmptyStrings();
    private static final String INFO_URI = "https://uqp-gateway.uqp.svc.cluster.local:8443/v1/info";
    static final String TRINO_VERSION = "484";
    private static final int VARCHAR_UNBOUNDED_LENGTH = Integer.MAX_VALUE;
    private static final List<String> CONTEXT_FIELDS = List.of(
            "entry", "gatewayInstance", "account", "accountType", "employeeId", "deptPath", "owner", "tenant", "workload", "level", "jti",
            "clientIp", "source", "method", "path", "cid", "engine", "catalog", "schema", "resourceGroup", "forwardGroup", "sql", "sqlHash");
    private static final Set<String> METADATA_STATEMENTS = Set.of("SHOW", "DESCRIBE", "SHOWSTATS");

    private final UqpConfig config;
    private final UqpAuthService authService;
    private final AuditPublisher auditPublisher;
    @Nullable
    private final UqpAnalyticConfigStore analyticStore;
    @Nullable
    private final AccessAuthorizer accessAuthorizer;
    @Nullable
    private final RedisQuotaManager quotaManager;
    @Nullable
    private final TrinoRoutingPolicyAdapter trinoRoutingPolicy;

    public UqpProxyInterceptor(
            UqpConfig config,
            UqpAuthService authService,
            AuditPublisher auditPublisher,
            @Nullable UqpAnalyticConfigStore analyticStore,
            @Nullable AccessAuthorizer accessAuthorizer,
            @Nullable RedisQuotaManager quotaManager)
    {
        this(config, authService, auditPublisher, analyticStore, accessAuthorizer, quotaManager, null);
    }

    @Inject
    public UqpProxyInterceptor(
            UqpConfig config,
            UqpAuthService authService,
            AuditPublisher auditPublisher,
            @Nullable UqpAnalyticConfigStore analyticStore,
            @Nullable AccessAuthorizer accessAuthorizer,
            @Nullable RedisQuotaManager quotaManager,
            @Nullable TrinoRoutingPolicyAdapter trinoRoutingPolicy)
    {
        this.config = requireNonNull(config, "config is null");
        this.authService = requireNonNull(authService, "authService is null");
        this.auditPublisher = requireNonNull(auditPublisher, "auditPublisher is null");
        this.analyticStore = analyticStore;
        this.accessAuthorizer = accessAuthorizer;
        this.quotaManager = quotaManager;
        this.trinoRoutingPolicy = trinoRoutingPolicy;
    }

    @Override
    public InterceptResult beforeRoute(HttpServletRequest request)
    {
        String path = request.getRequestURI();
        String method = request.getMethod();

        if ("GET".equals(method) && "/v1/info".equals(path)) {
            throw new WebApplicationException(serverInfo());
        }
        String pagingQueryId = UqpForwardJwtSigner.extractPagingQueryId(method, path);
        if (pagingQueryId != null) {
            return new InterceptResult(Optional.empty(), Optional.empty(), Map.of(), PAGING_REMOVED_HEADERS, true);
        }
        if ("POST".equals(method) && "/v1/statement".equals(path)) {
            return handleAnalyticSubmit(request);
        }
        throw new WebApplicationException(jsonError(Response.Status.FORBIDDEN.getStatusCode(), "PATH_DENIED",
                "网关不转发这个请求：" + method + " " + path));
    }

    @Override
    public boolean shouldRecordQueryHistory(RoutingDestination routingDestination)
    {
        return true;
    }

    @Override
    public void onQuerySubmitted(HttpServletRequest servletRequest, RoutingDestination routingDestination, int statusCode, Optional<String> queryId, Optional<Boolean> hasNextUri)
    {
        if (statusCode != 200 || queryId.isEmpty()) {
            rejectForwarded(servletRequest, routingDestination.clusterHost(), "BACKEND_REJECTED", statusCode);
            return;
        }
        String pendingId = pendingSlot(servletRequest);
        if (pendingId != null && quotaManager != null) {
            if (hasNextUri.equals(Optional.of(false))) {
                releaseQuietly(pendingId, true);
            }
            else {
                quotaManager.bindSlot(pendingId, queryId.get());
            }
        }
        Map<String, Object> meta = submitMeta(servletRequest);
        if (meta != null) {
            meta.put("queryId", queryId.get());
            meta.put("backend", routingDestination.clusterHost());
            auditPublisher.publish(AUDIT_TOPIC, queryId.get(), meta);
        }
    }

    @Override
    public void onQuerySubmitFailed(HttpServletRequest servletRequest, Optional<RoutingDestination> routingDestination, int statusCode, Throwable failure)
    {
        rejectForwarded(servletRequest, routingDestination.map(RoutingDestination::clusterHost).orElse(null), "FORWARD_FAILED", statusCode);
    }

    @Override
    public void onPaginationHeadPeek(String queryId, Optional<Boolean> hasNextUri, int statusCode)
    {
        if (quotaManager == null || statusCode != 200) {
            return;
        }
        if (hasNextUri.equals(Optional.of(false))) {
            releaseQuietly(queryId, false);
        }
        else if (hasNextUri.equals(Optional.of(true))) {
            quotaManager.renewSlotDebounced(queryId);
        }
    }

    @Override
    public void onQueryHeartbeat(String queryId)
    {
        if (quotaManager != null) {
            quotaManager.renewSlotDebounced(queryId);
        }
    }

    @Override
    public void onQueryCanceled(HttpServletRequest servletRequest, String queryId)
    {
        if (quotaManager != null) {
            releaseQuietly(queryId, false);
        }
    }

    private void rejectForwarded(HttpServletRequest servletRequest, @Nullable String backend, String reason, int statusCode)
    {
        String pendingId = pendingSlot(servletRequest);
        if (pendingId != null) {
            releaseQuietly(pendingId, true);
        }
        Map<String, Object> meta = submitMeta(servletRequest);
        if (meta == null) {
            return;
        }
        Map<String, Object> rec = newRecord("REJECTED");
        CONTEXT_FIELDS.forEach(field -> {
            if (meta.containsKey(field)) {
                rec.put(field, meta.get(field));
            }
        });
        rec.put("backend", backend);
        rec.put("stage", "FORWARD");
        rec.put("reason", reason);
        rec.put("httpStatus", statusCode);
        auditPublisher.publish(AUDIT_TOPIC, null, rec);
    }

    @Nullable
    private static String pendingSlot(HttpServletRequest servletRequest)
    {
        return servletRequest.getAttribute(ATTR_PENDING_ID) instanceof String s ? s : null;
    }

    @Nullable
    @SuppressWarnings("unchecked")
    private static Map<String, Object> submitMeta(HttpServletRequest servletRequest)
    {
        return servletRequest.getAttribute(ATTR_SUBMIT_META) instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
    }

    private record CheckedStatement(
            Submission submission,
            AuthenticatedIdentity caller,
            EnterpriseIdentity identity,
            String tenant,
            AnalyticSnapshot snapshot,
            DataSourceMeta dataSource,
            String catalog,
            String schema,
            boolean readOnly,
            List<Property> session,
            AnalysisResult analysis,
            List<TableAccess> tables,
            AuthzDecision decision,
            MatchedResourceGroup group) {}

    // Rechecking a result must never enter the routing, slot acquisition or submission path.
    Map<String, Object> recheck(HttpServletRequest request, String sql)
    {
        CheckedStatement checked = checkStatement(request, requireNonNull(sql, "sql is null"));
        // Successful polls are not new submissions. Only actual submits and rejections produce gateway audit events.
        return Map.of("allowed", true, "account", checked.caller().account(), "tenant", checked.tenant(), "fingerprint", fingerprint(checked));
    }

    private static String fingerprint(CheckedStatement checked)
    {
        // Length-prefix each component. Identifiers can contain punctuation, quotes and separators.
        StringBuilder key = new StringBuilder("uqp-statement-v1");
        appendParts(key, checked.caller().account(), checked.caller().accountType().name(), checked.tenant(), checked.dataSource().cid(),
                checked.catalog(), checked.schema(), Boolean.toString(checked.readOnly()), (String) checked.submission().context.get("sqlHash"));
        for (TableAccess table : checked.tables()) {
            appendParts(key, table.permissionName(), table.schema(), table.table(), table.write() ? "W" : "R");
        }
        return sha256(key.toString());
    }

    private static void appendParts(StringBuilder key, String... fields)
    {
        for (String field : fields) {
            if (field == null) {
                key.append("-1:");
            }
            else {
                key.append(field.length()).append(':').append(field);
            }
        }
    }

    private CheckedStatement checkStatement(HttpServletRequest request, @Nullable String recheckSql)
    {
        AuthenticatedIdentity auth;
        try {
            auth = authService.authenticateRequest(request);
        }
        catch (AuthFailureException e) {
            authService.publishRejected(request, e);
            throw new WebApplicationException(e.toResponse());
        }
        boolean recheck = recheckSql != null;
        Submission s = new Submission(request, auth, recheck);
        boolean bindResult = recheck || request.getHeader(EXPECTED_FINGERPRINT) != null;

        String sql = recheck ? recheckSql : readBodyOrReject(request, s);
        String sqlHash = sha256(sql);
        if (!recheck) {
            s.context.put("sql", sql);
        }
        s.context.put("sqlHash", sqlHash);
        if (sql.length() > MAX_SQL_CHARS) {
            throw s.rejectQuery("PARSE", "SQL_TOO_LONG", "SQL 超过 512KB 上限");
        }
        List<Property> clientSession;
        try {
            clientSession = SessionProperties.parse(request.getHeaders("X-Trino-Session"));
        }
        catch (InvalidSessionException e) {
            throw s.rejectQuery("PARSE", "SESSION_PROPERTY_DENIED", e.getMessage());
        }
        AnalyticSnapshot snap = analyticStore != null ? analyticStore.getSnapshot() : AnalyticSnapshot.EMPTY;
        String sessionCatalog = singleHeaderOrReject(request, s, "X-Trino-Catalog");
        String sessionSchema = singleHeaderOrReject(request, s, "X-Trino-Schema");
        String cidHeader = singleHeaderOrReject(request, s, "X-Uqp-Data-Source");
        boolean readOnlyHeader = hasTrueHeader(request, "X-Uqp-Read-Only");
        s.context.put("catalog", sessionCatalog);
        s.context.put("schema", sessionSchema);

        AnalysisResult trinoParse = null;
        if (TrinoSqlAnalyzer.couldBeLocalUseOrShowCatalogs(sql)) {
            trinoParse = TrinoSqlAnalyzer.analyzeCached(sql, sessionCatalog, sessionSchema, sqlHash, config.parseCacheMaxSqlChars());
            boolean checkLocalIsolation = config.isDedicated()
                    || (snap.dedicatedAnalyticGateways() != null && !snap.dedicatedAnalyticGateways().isEmpty());
            if (!bindResult && trinoParse.ok() && trinoParse.showCatalogs() != null) {
                if (checkLocalIsolation) {
                    EnterpriseIdentity enterpriseId = resolveEnterpriseIdentity(auth);
                    s.identify(enterpriseId);
                    String tenant = TenantResolver.resolve(snap, auth.account(), auth.accountType(), enterpriseId.deptPath());
                    s.context.put("tenant", tenant);
                    checkAnalyticGatewayIsolation(s, snap, tenant);
                }
                throw new WebApplicationException(buildShowCatalogsResponse(snap, trinoParse.showCatalogs()));
            }
            if (trinoParse.ok() && trinoParse.useInfo() != null) {
                if (!bindResult && checkLocalIsolation) {
                    EnterpriseIdentity enterpriseId = resolveEnterpriseIdentity(auth);
                    s.identify(enterpriseId);
                    String tenant = TenantResolver.resolve(snap, auth.account(), auth.accountType(), enterpriseId.deptPath());
                    s.context.put("tenant", tenant);
                    checkAnalyticGatewayIsolation(s, snap, tenant);
                }
                String targetCat = trinoParse.useInfo().catalog();
                if (targetCat == null || targetCat.isBlank()) {
                    throw s.rejectQuery("PARSE", "CATALOG_MISSING", "USE 需要指明 catalog：USE catalog.schema");
                }
                DataSourceMeta target = resolveCatalog(snap, targetCat);
                if (target == null || !target.active() || target.engine() != EngineType.TRINO) {
                    throw s.rejectTrinoError("PARSE", "CATALOG_NOT_FOUND", 44, "CATALOG_NOT_FOUND", catalogNotFound(snap, targetCat));
                }
                if (!bindResult) {
                    throw new WebApplicationException(buildUseResponse(targetCat, trinoParse.useInfo().schema()));
                }
                cidHeader = target.cid();
                sessionCatalog = targetCat;
                sessionSchema = trinoParse.useInfo().schema();
            }
        }

        DataSourceMeta ds;
        if (cidHeader != null) {
            ds = snap.dataSourcesByCid().get(cidHeader);
        }
        else if (sessionCatalog != null) {
            ds = resolveCatalog(snap, sessionCatalog);
        }
        else {
            ds = snap.dataSourcesByCid().get(config.defaultTrinoDatasource());
        }
        if (ds == null || !ds.active()) {
            String asked = cidHeader != null ? "cid=" + cidHeader : (sessionCatalog != null ? sessionCatalog : "默认 Trino 数据源 cid=" + config.defaultTrinoDatasource());
            throw s.rejectTrinoError("PARSE", "CATALOG_NOT_FOUND", 44, "CATALOG_NOT_FOUND",
                    sessionCatalog != null && cidHeader == null ? catalogNotFound(snap, sessionCatalog) : "数据源没有登记或已停用：" + asked);
        }
        if (ds.engine() != EngineType.TRINO) {
            throw s.rejectQuery("PARSE", "TRINO_ONLY",
                    "分析网关仅统一执行 Trino ANSI SQL；请将外部数据源挂载为 Trino Catalog，Spark ETL 请走工作台 Spark 通道");
        }
        if (cidHeader != null && sessionCatalog != null) {
            requireOwnCatalog(s, snap, ds, sessionCatalog);
        }
        s.context.put("cid", ds.cid());
        s.context.put("engine", ds.engine().name());

        EnterpriseIdentity enterpriseId = resolveEnterpriseIdentity(auth);
        s.identify(enterpriseId);
        String tenant = TenantResolver.resolve(snap, auth.account(), auth.accountType(), enterpriseId.deptPath());
        s.context.put("tenant", tenant);
        checkAnalyticGatewayIsolation(s, snap, tenant);

        AnalysisResult ar = trinoParse != null
                ? trinoParse
                : TrinoSqlAnalyzer.analyzeCached(sql, sessionCatalog, sessionSchema, sqlHash, config.parseCacheMaxSqlChars());
        if (!ar.ok()) {
            boolean syntax = "SYNTAX_ERROR".equals(ar.errorCode());
            throw s.rejectTrinoError("PARSE", ar.errorCode(), syntax ? 1 : 13, syntax ? "SYNTAX_ERROR" : "NOT_SUPPORTED", ar.errorMessage());
        }
        if (readOnlyHeader && !ar.readOnly()) {
            throw s.rejectQuery("PARSE", "READ_ONLY_MODE", "只读模式下不能执行写语句");
        }
        List<TableAccess> tableAccesses = new ArrayList<>();
        for (String targetCatalog : ar.targetCatalogs()) {
            if ("system".equalsIgnoreCase(targetCatalog)) {
                continue;
            }
            requireOwnCatalog(s, snap, ds, targetCatalog);
        }
        for (RawTableRef ref : ar.tables()) {
            String catalog = ref.catalog().toLowerCase(Locale.ENGLISH);
            if ("system".equals(catalog)) {
                continue;
            }
            CatalogMeta own = requireOwnCatalog(s, snap, ds, ref.catalog());
            if (!TrinoSqlAnalyzer.isSchemaProbe(ref)) {
                tableAccesses.add(new TableAccess(own.permissionName(), ref.schema().toLowerCase(Locale.ENGLISH), ref.table().toLowerCase(Locale.ENGLISH), ref.write()));
            }
        }
        s.context.put("statementType", ar.statementType());

        AuthzDecision authzDecision = new AuthzDecision(true, List.of(), List.of());
        if (!tableAccesses.isEmpty()) {
            try {
                if (accessAuthorizer == null) {
                    throw new IOException("Table authorizer is not configured");
                }
                authzDecision = accessAuthorizer.authorizeTables(enterpriseId, tableAccesses);
            }
            catch (IOException | IllegalArgumentException e) {
                log.warn(e, "Authz service unavailable");
                throw s.reject("PERMISSION", "AUTHZ_UNAVAILABLE", jsonError(503, "AUTHZ_UNAVAILABLE", "权限中心暂时不可用"), null);
            }
            if (!authzDecision.allowed()) {
                throw s.rejectTrinoError("PERMISSION", "TABLE_DENIED", 4, "PERMISSION_DENIED",
                        "没有这些表的权限：" + String.join(", ", authzDecision.deniedTables()));
            }
        }

        Optional<MatchedResourceGroup> matchedRg = ResourceGroupMatcher.match(snap, enterpriseId, ds.cid(), tenant, config.dayOffset());
        if (matchedRg.isEmpty()) {
            throw s.reject("LIMIT", "RESOURCE_GROUP_NOT_CONFIGURED",
                    jsonError(503, "RESOURCE_GROUP_NOT_CONFIGURED", "租户 " + tenant + " 里没有匹配的资源组，也没有默认资源组，请联系平台管理员"), null);
        }
        ResourceGroupMeta rg = matchedRg.get().effectiveRg();
        s.context.put("resourceGroup", rg.name());

        String trinoGroup = rg.trinoGroup();
        if (trinoGroup == null || trinoGroup.isBlank()) {
            throw s.rejectTrinoError("FORWARD", "TARGET_NOT_CONFIGURED", 65536, "GENERIC_INTERNAL_ERROR",
                    "资源组 " + rg.name() + " 没有配置 Trino 转发组");
        }
        Set<String> allowedTrino = snap.tenantAllowedTrinoGroups().get(tenant);
        boolean trinoDenied = snap.tenantAllowLoaded()
                ? (allowedTrino == null || !allowedTrino.contains(trinoGroup))
                : (allowedTrino != null && !allowedTrino.isEmpty() && !allowedTrino.contains(trinoGroup));
        if (trinoDenied) {
            throw s.reject("FORWARD", "TENANT_GROUP_FORBIDDEN",
                    jsonError(403, "TENANT_GROUP_FORBIDDEN", "租户 " + tenant + " 无权使用 Trino 转发组 " + trinoGroup), null);
        }
        s.context.put("forwardGroup", trinoGroup);
        return new CheckedStatement(s, auth, enterpriseId, tenant, snap, ds, sessionCatalog, sessionSchema, readOnlyHeader,
                clientSession, ar, tableAccesses, authzDecision, matchedRg.get());
    }

    private InterceptResult handleAnalyticSubmit(HttpServletRequest request)
    {
        CheckedStatement checked = checkStatement(request, null);
        Submission s = checked.submission();
        if (request.getHeader(EXPECTED_FINGERPRINT) != null) {
            String expected = singleHeaderOrReject(request, s, EXPECTED_FINGERPRINT);
            if (!fingerprint(checked).equals(expected)) {
                throw s.reject("PERMISSION", "AUTHORIZATION_CHANGED",
                        jsonError(403, "AUTHORIZATION_CHANGED", "查询身份或数据源授权已变化，请重新查询"), null);
            }
            if (checked.analysis().showCatalogs() != null) {
                throw new WebApplicationException(buildShowCatalogsResponse(checked.snapshot(), checked.analysis().showCatalogs()));
            }
            if (checked.analysis().useInfo() != null) {
                throw new WebApplicationException(buildUseResponse(checked.catalog(), checked.schema()));
            }
        }
        AuthenticatedIdentity auth = checked.caller();
        EnterpriseIdentity enterpriseId = checked.identity();
        String tenant = checked.tenant();
        AnalyticSnapshot snap = checked.snapshot();
        DataSourceMeta ds = checked.dataSource();
        ResourceGroupMeta rg = checked.group().effectiveRg();
        String trinoGroup = rg.trinoGroup();
        Map<String, String> limits = gatewaySessionLimits(snap, ds, rg);
        TenantMeta tenantMeta = snap.tenants().get(tenant);
        String vipTier = tenantMeta != null && tenantMeta.vipTier() != null ? tenantMeta.vipTier() : "NONE";
        List<String> tags = new ArrayList<>(clientTags(request));
        tags.add("uqp.rg=" + rg.name());
        tags.add("uqp.tenant=" + tenant);
        tags.add("uqp.wl=" + enterpriseId.workload());
        tags.add("uqp.ds=" + ds.cid());
        if (!"NONE".equalsIgnoreCase(vipTier)) {
            tags.add("uqp.vip=" + vipTier);
        }

        Map<String, Object> routingSelectorAudit = null;
        if (trinoRoutingPolicy != null && trinoRoutingPolicy.isEnabled(snap.trinoRoutingPolicy())) {
            TrinoRoutingPolicyAdapter.Selection selection = trinoRoutingPolicy.select(new TrinoRoutingPolicyAdapter.Context(
                    request,
                    auth.account(),
                    tenant,
                    enterpriseId.workload(),
                    ds.cid(),
                    rg.name(),
                    trinoGroup,
                    TrinoRoutingPolicyAdapter.allowedTrinoGroups(snap, tenant, trinoGroup),
                    tags,
                    limits,
                    snap.trinoRoutingPolicy(),
                    vipTier));
            trinoGroup = selection.trinoGroup();
            s.context.put("forwardGroup", trinoGroup);
            if (!selection.tighterLimits().isEmpty()) {
                limits.putAll(selection.tighterLimits());
            }
            if (!selection.extraClientTags().isEmpty()) {
                tags.addAll(selection.extraClientTags());
            }
            routingSelectorAudit = selection.auditInfo();
        }

        String session;
        try {
            session = SessionProperties.merge(checked.session(), limits);
        }
        catch (InvalidSessionException e) {
            throw s.rejectQuery("PARSE", "SESSION_PROPERTY_DENIED", e.getMessage());
        }

        boolean metadataQuery = checked.analysis().bypassSlotAndAuthz() || METADATA_STATEMENTS.contains(checked.analysis().statementType());
        TenantQuota tenantQuota = !metadataQuery ? tenantQuota(snap, tenant, EngineType.TRINO, auth.account(), Instant.now()) : null;
        boolean takesSlot = !metadataQuery && (!checked.tables().isEmpty() || !checked.analysis().trivialLiteralQuery() || (tenantQuota != null && tenantQuota.quota() == 0));
        if (takesSlot && quotaManager == null) {
            if (tenantQuota != null && tenantQuota.requireSlot()) {
                throw quotaUnavailable(s, RedisQuotaManager.TENANT_QUOTA_UNAVAILABLE);
            }
            if (config.redisRequireReplicaAck()) {
                throw quotaUnavailable(s, RedisQuotaManager.QUOTA_UNAVAILABLE);
            }
        }
        if (takesSlot && quotaManager != null) {
            String pendingId = "p_" + UUID.randomUUID().toString().replace("-", "");
            AcquireResult acq = quotaManager.acquireSlot(pendingId, rg, auth.account(), tenantQuota, null, 0, "cpu");
            if (!acq.admitted()) {
                throw rejectLimit(s, acq, rg, tenantQuota);
            }
            if (!acq.bypassed()) {
                request.setAttribute(ATTR_PENDING_ID, pendingId);
            }
        }

        Map<String, String> overrides = LinkedHashMap.newLinkedHashMap(8);
        boolean removeReadOnly = !checked.readOnly();
        boolean removeSession = session.isEmpty();
        Set<String> removed = analyticRemovedHeaders(removeReadOnly, removeSession);
        overrides.put("X-Trino-Client-Tags", String.join(",", tags));
        overrides.put("X-Uqp-Data-Source", ds.cid());
        if (checked.readOnly()) {
            overrides.put("X-Uqp-Read-Only", "true");
        }
        if (!removeSession) {
            overrides.put("X-Trino-Session", session);
        }
        if (checked.catalog() != null) {
            overrides.put("X-Trino-Catalog", checked.catalog());
        }
        if (checked.schema() != null) {
            overrides.put("X-Trino-Schema", checked.schema());
        }

        Map<String, Object> submitMeta = newRecord("SUBMITTED");
        submitMeta.putAll(s.context);
        submitMeta.put("tables", auditTables(checked.tables(), checked.decision()));
        submitMeta.put("ruleId", checked.group().matchedRuleId());
        submitMeta.put("limits", limits);
        if (routingSelectorAudit != null) {
            submitMeta.put("routingSelector", routingSelectorAudit);
        }
        request.setAttribute(ATTR_SUBMIT_META, submitMeta);
        request.setAttribute(UqpForwardJwtSigner.ATTR_VERIFIED_ACCOUNT, auth.account());

        return new InterceptResult(Optional.empty(), Optional.of(trinoGroup), overrides, removed, true);
    }

    @Nullable
    static TenantQuota tenantQuota(AnalyticSnapshot snap, String tenant, EngineType engine, String account, Instant now)
    {
        if (engine != EngineType.TRINO) {
            return null;
        }
        TenantMeta meta = snap.tenants().get(tenant);
        int base = meta == null ? 0 : meta.trinoQuota();
        TenantEngine scope = new TenantEngine(tenant, engine);
        TenantConcurrencyPolicy policy = snap.tenantConcurrency();
        boolean requireSlot = !policy.protectionLoaded() || policy.protectedScopes().contains(scope);
        if (base == 0 || !policy.protectionLoaded() || !requireSlot) {
            return new TenantQuota(tenant, "trino", base, 0, 0, requireSlot);
        }
        ConcurrencyGrant personal = activeGrant(policy.grants().get(new TenantAccount(scope, account)), now);
        ConcurrencyGrant shared = activeGrant(policy.sharedGrants().get(scope), now);
        return new TenantQuota(tenant, "trino", base, personal == null ? 0 : personal.extraSlots(),
                personal == null ? 0 : personal.expiresAt().toEpochMilli(), true,
                shared == null ? 0 : shared.extraSlots(), shared == null ? 0 : shared.expiresAt().toEpochMilli());
    }

    @Nullable
    private static ConcurrencyGrant activeGrant(@Nullable ConcurrencyGrant grant, Instant now)
    {
        return grant != null && grant.expiresAt().isAfter(now) ? grant : null;
    }

    private static WebApplicationException quotaUnavailable(Submission s, String reason)
    {
        String message = reason.equals(RedisQuotaManager.TENANT_QUOTA_UNAVAILABLE) ?
                "租户并发配额暂时无法校验，请稍后重试" : "并发配额占位暂时无法确认，请稍后重试";
        return s.reject("LIMIT", reason, jsonError(503, reason, message), null);
    }

    private WebApplicationException rejectLimit(Submission s, AcquireResult acq, ResourceGroupMeta rg, @Nullable TenantQuota tenantQuota)
    {
        String reason = acq.reason() == null ? "LIMIT" : acq.reason();
        if (reason.equals(RedisQuotaManager.TENANT_QUOTA_UNAVAILABLE) || reason.equals(RedisQuotaManager.QUOTA_UNAVAILABLE)) {
            return quotaUnavailable(s, reason);
        }
        boolean concurrency = reason.startsWith("CONCURRENCY") || RedisQuotaManager.TENANT_QUOTA_FULL.equals(reason);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", reason);
        body.put("current", acq.current());
        body.put("limit", acq.limit());
        if (acq.sharedLimit() != null) {
            body.put("sharedLimit", acq.sharedLimit());
            body.put("accountExtraLimit", acq.limit() - acq.sharedLimit());
        }
        String resetAt = null;
        if (!concurrency && acq.daysUntilFree() > 0) {
            ZoneOffset offset = config.dayOffset();
            resetAt = LocalDate.now(offset).plusDays(acq.daysUntilFree()).atStartOfDay().atOffset(offset).toString();
            body.put("resetAt", resetAt);
        }
        body.put("message", limitMessage(reason, rg.name(), tenantQuota, acq, resetAt));
        Response.ResponseBuilder rb = Response.status(429).type(MediaType.APPLICATION_JSON_TYPE).entity(body);
        if (concurrency) {
            rb.header("Retry-After", "5");
        }
        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("dimension", reason);
        usage.put("current", acq.current());
        usage.put("limit", acq.limit());
        return s.reject("LIMIT", reason, rb.build(), usage);
    }

    private static String limitMessage(String reason, String rg, @Nullable TenantQuota tenantQuota, AcquireResult acq, String resetAt)
    {
        String who = reason.startsWith("ACCOUNT_") || "CONCURRENCY_ACCOUNT".equals(reason) ? "你在资源组 " + rg + " 的" : "资源组 " + rg + " 的";
        String what = switch (reason) {
            case "CONCURRENCY_GROUP" -> "资源组 " + rg + " 的 Trino Engine 并发查询已满（" + acq.current() + "/" + acq.limit() + "），请稍后重试";
            case "CONCURRENCY_ACCOUNT" -> who + " Trino Engine 并发查询已满（" + acq.current() + "/" + acq.limit() + "），请稍后重试";
            case RedisQuotaManager.TENANT_QUOTA_FULL -> tenantQuotaMessage(tenantQuota, acq);
            default -> who + (reason.endsWith("_7D") ? "近 7 天" : "今天") + " Trino CPU 用量"
                    + "已用完（已用 " + acq.current() / 1000 + " 秒，上限 " + acq.limit() / 1000 + " 秒）";
        };
        if (reason.startsWith("CONCURRENCY") || RedisQuotaManager.TENANT_QUOTA_FULL.equals(reason)) {
            return what;
        }
        return what + (resetAt != null ? "，" + resetAt + " 起恢复" : "，需要管理员调整额度");
    }

    private static String tenantQuotaMessage(@Nullable TenantQuota tenantQuota, AcquireResult acq)
    {
        String tenant = tenantQuota == null ? "" : tenantQuota.tenant();
        if (acq.limit() <= 0) {
            return "租户 " + tenant + " 的 Trino 配额是 0，不能在 Trino 上查表，请联系平台管理员";
        }
        if (tenantQuota != null && tenantQuota.requireSlot()) {
            if (acq.sharedLimit() != null) {
                long personal = acq.limit() - acq.sharedLimit();
                String limits = "共享上限 " + acq.sharedLimit() + " 个" + (personal > 0 ? "，你的额外名额 " + personal + " 个" : "");
                return "租户 " + tenant + " 的 Trino 并发名额已用满（当前占用 " + acq.current() + " 个，" + limits + "），请稍后重试";
            }
            return "租户 " + tenant + " 的 Trino 并发名额已用满（当前占用 " + acq.current() + " 个，上限 " + acq.limit() + " 个），请稍后重试";
        }
        return "租户 " + tenant + " 的 Trino 配额已用满（同时在跑 " + acq.current() + " 个查询，上限 " + acq.limit() + " 个），请稍后重试";
    }

    private static List<String> clientTags(HttpServletRequest request)
    {
        Enumeration<String> headers = request.getHeaders("X-Trino-Client-Tags");
        if (headers == null || !headers.hasMoreElements()) {
            return List.of();
        }
        List<String> tags = null;
        while (headers.hasMoreElements()) {
            String header = headers.nextElement();
            if (header == null || header.isBlank()) {
                continue;
            }
            for (String tag : TAG_SPLITTER.split(header)) {
                if (!tag.regionMatches(true, 0, "uqp.", 0, 4)) {
                    if (tags == null) {
                        tags = new ArrayList<>();
                    }
                    tags.add(tag);
                }
            }
        }
        return tags == null ? List.of() : tags;
    }

    static Map<String, String> gatewaySessionLimits(AnalyticSnapshot snap, DataSourceMeta ds, ResourceGroupMeta rg)
    {
        String tenant = (rg != null && rg.tenant() != null && !rg.tenant().isBlank()) ? rg.tenant() : "*";
        Map<String, String> limits = new LinkedHashMap<>();
        Integer runTime = runTime(rg == null ? null : rg.trinoMaxRunTimeSec(), effectiveCeiling(snap, tenant));
        if (runTime != null) {
            limits.put("query_max_run_time", runTime + "s");
        }
        if (rg != null && rg.trinoMaxCpuTimeSec() != null) {
            limits.put("query_max_cpu_time", rg.trinoMaxCpuTimeSec() + "s");
        }
        if (rg != null && rg.trinoMaxScanBytes() != null) {
            limits.put("query_max_scan_physical_bytes", rg.trinoMaxScanBytes() + "B");
        }
        if (rg != null && rg.trinoMaxMemoryBytes() != null) {
            limits.put("query_max_memory", rg.trinoMaxMemoryBytes() + "B");
        }
        return limits;
    }

    @Nullable
    static Integer effectiveCeiling(AnalyticSnapshot snap, String tenant)
    {
        QueryCeiling tenantCeiling = snap.tenantQueryCeilings() == null ? null : snap.tenantQueryCeilings().get(tenant);
        Integer override = tenantCeiling == null ? null : tenantCeiling.trinoMaxRunTimeSec();
        if (override != null) {
            return override;
        }
        return snap.queryCeiling().trinoMaxRunTimeSec();
    }

    @Nullable
    static Integer runTime(@Nullable Integer groupValue, @Nullable Integer ceiling)
    {
        if (groupValue == null || ceiling == null) {
            return groupValue == null ? ceiling : groupValue;
        }
        return Math.min(groupValue, ceiling);
    }

    static List<Map<String, Object>> auditTables(List<TableAccess> accesses, AuthzDecision decision)
    {
        record AuditKey(String fullName, boolean write) {}
        Map<AuditKey, List<String>> grantedBy = new HashMap<>();
        for (TableGrantResult result : decision.results()) {
            grantedBy.put(new AuditKey(result.fullName(), result.write()), result.grantedBy());
        }
        List<Map<String, Object>> tables = new ArrayList<>();
        for (TableAccess access : accesses) {
            String name = access.tableId().fullName();
            Map<String, Object> table = new LinkedHashMap<>();
            table.put("name", name);
            table.put("access", access.write() ? "WRITE" : "READ");
            table.put("grantedBy", grantedBy.getOrDefault(new AuditKey(name, access.write()), List.of()));
            tables.add(table);
        }
        return tables;
    }

    static DataSourceMeta resolveCatalog(AnalyticSnapshot snap, String catalog)
    {
        String key = catalog.toLowerCase(Locale.ENGLISH);
        DataSourceMeta byCatalog = snap.dataSourcesByCatalog().get(key);
        return (byCatalog != null && byCatalog.engine() == EngineType.TRINO) ? byCatalog : null;
    }

    private static String catalogNotFound(AnalyticSnapshot snap, String catalog)
    {
        String key = catalog.toLowerCase(Locale.ENGLISH);
        if (key.length() > 1 && key.charAt(0) == 'c') {
            DataSourceMeta byCid = snap.dataSourcesByCid().get(key.substring(1));
            if (byCid != null && byCid.engine() == EngineType.TRINO) {
                List<String> names = byCid.catalogs().stream().map(CatalogMeta::name).toList();
                return catalog + " 是 Trino 数据源 cid=" + byCid.cid() + "，Trino 数据源请直接用它的 catalog：" + String.join("、", names);
            }
        }
        return "catalog 没有登记或已停用：" + catalog;
    }

    private static CatalogMeta requireOwnCatalog(Submission s, AnalyticSnapshot snap, DataSourceMeta ds, String catalog)
    {
        CatalogMeta own = ownCatalog(ds, catalog);
        if (own == null) {
            DataSourceMeta owner = resolveCatalog(snap, catalog);
            if (owner != null && !owner.cid().equals(ds.cid())) {
                throw s.rejectQuery("PARSE", "CROSS_DATASOURCE", "不支持跨数据源查询：catalog " + catalog + " 属于数据源 cid=" + owner.cid());
            }
            throw s.rejectTrinoError("PARSE", "CATALOG_NOT_FOUND", 44, "CATALOG_NOT_FOUND",
                    "catalog " + catalog + " 没有登记在数据源 cid=" + ds.cid() + " 下");
        }
        return own;
    }

    private static CatalogMeta ownCatalog(DataSourceMeta ds, String catalog)
    {
        for (CatalogMeta c : ds.catalogs()) {
            if (c.name().equalsIgnoreCase(catalog)) {
                return c;
            }
        }
        return null;
    }

    private static Set<String> withExtra(Set<String> base, String... extra)
    {
        Set<String> out = new HashSet<>(base);
        Collections.addAll(out, extra);
        return Set.copyOf(out);
    }

    private static Set<String> analyticRemovedHeaders(boolean removeReadOnly, boolean removeSession)
    {
        if (removeReadOnly) {
            return removeSession ? SUBMIT_REMOVED_RO_SESSION : SUBMIT_REMOVED_RO;
        }
        return removeSession ? SUBMIT_REMOVED_SESSION : SUBMIT_REMOVED_BASE;
    }

    private void releaseQuietly(String id, boolean pending)
    {
        if (quotaManager == null) {
            return;
        }
        try {
            quotaManager.releaseSlot(id, pending);
        }
        catch (RuntimeException e) {
            log.debug(e, "Releasing slot %s failed", id);
        }
    }

    private Map<String, Object> newRecord(String recordType)
    {
        Map<String, Object> rec = new LinkedHashMap<>();
        rec.put("recordType", recordType);
        rec.put("recordId", UUID.randomUUID().toString());
        rec.put("recordTime", Instant.now().toEpochMilli());
        return rec;
    }

    private final class Submission
    {
        private final Map<String, Object> context = new LinkedHashMap<>();

        private final boolean recheck;

        Submission(HttpServletRequest request, AuthenticatedIdentity auth, boolean recheck)
        {
            this.recheck = recheck;
            context.put("entry", config.mode().name().toLowerCase(Locale.ENGLISH));
            context.put("gatewayInstance", config.gatewayInstanceId());
            context.put("account", auth.account());
            context.put("accountType", auth.accountType().name());
            context.put("workload", auth.workload());
            context.put("level", auth.level());
            context.put("jti", auth.jti());
            context.put("clientIp", auth.clientIp());
            context.put("source", request.getHeader("X-Trino-Source"));
            context.put("method", request.getMethod());
            context.put("path", request.getRequestURI());
        }

        void identify(EnterpriseIdentity identity)
        {
            context.put("employeeId", identity.employeeId());
            context.put("deptPath", identity.deptPath());
            context.put("owner", identity.ownerId() == null ? null : identity.ownerType() + "/" + identity.ownerId());
            context.put("workload", identity.workload());
        }

        WebApplicationException rejectTrinoError(String stage, String reason, int errorCode, String errorName, String message)
        {
            if (recheck) {
                return publishRejected(stage, reason, jsonError(403, reason, "未通过数据权限校验"), errorName, null);
            }
            String errorType = "GENERIC_INTERNAL_ERROR".equals(errorName) ? "INTERNAL_ERROR" : "USER_ERROR";
            return publishRejected(stage, reason, trinoError(errorName, errorCode, errorType, reason, message), errorName, null);
        }

        WebApplicationException rejectQuery(String stage, String reason, String message)
        {
            return rejectTrinoError(stage, reason, 13, "NOT_SUPPORTED", message);
        }

        WebApplicationException reject(String stage, String reason, Response response, Map<String, Object> usage)
        {
            return publishRejected(stage, reason, response, null, usage);
        }

        private WebApplicationException publishRejected(String stage, String reason, Response response, String errorName, Map<String, Object> usage)
        {
            Map<String, Object> rec = newRecord("REJECTED");
            rec.putAll(context);
            rec.put("stage", stage);
            rec.put("reason", reason);
            rec.put("httpStatus", response.getStatus());
            rec.put("errorName", errorName);
            if (usage != null) {
                rec.put("usage", usage);
            }
            auditPublisher.publish(AUDIT_TOPIC, null, rec);
            return new WebApplicationException(response);
        }
    }

    private EnterpriseIdentity resolveEnterpriseIdentity(AuthenticatedIdentity auth)
    {
        EnterpriseIdentity resolved = accessAuthorizer != null
                ? accessAuthorizer.resolveIdentity(auth.account(), auth.accountType(), auth.workload())
                : null;
        return resolved != null
                ? resolved
                : new EnterpriseIdentity(auth.account(), auth.accountType(), null, List.of(), null, null, auth.workload(), Set.of(), Map.of());
    }

    private void checkAnalyticGatewayIsolation(Submission s, AnalyticSnapshot snap, String tenant)
    {
        if (config.isDedicated()) {
            if (!config.ownerTenant().equals(tenant)) {
                throw s.reject(
                        "AUTH",
                        "TENANT_GATEWAY_MISMATCH",
                        jsonError(
                                403,
                                "TENANT_GATEWAY_MISMATCH",
                                "当前为租户 " + config.ownerTenant() + " 的独占分析网关，租户 " + tenant + " 无权访问，请改连对应入口",
                                Map.of("ownerTenant", config.ownerTenant(), "tenant", tenant)),
                        null);
            }
        }
        else {
            Map<String, TenantGatewayMeta> dedicatedMap = snap.dedicatedAnalyticGateways();
            TenantGatewayMeta dedicated = dedicatedMap != null ? dedicatedMap.get(tenant) : null;
            if (dedicated != null) {
                throw s.reject(
                        "AUTH",
                        "USE_DEDICATED_GATEWAY",
                        jsonError(
                                403,
                                "USE_DEDICATED_GATEWAY",
                                "租户 " + tenant + " 已启用独占分析网关，请改连 " + dedicated.endpointUrl(),
                                Map.of("dedicatedUrl", dedicated.endpointUrl(), "tenant", tenant)),
                        null);
            }
        }
    }

    private static Response jsonError(int status, String code, String message)
    {
        return jsonError(status, code, message, Map.of());
    }

    private static Response jsonError(int status, String code, String message, Map<String, Object> extra)
    {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", message);
        if (extra != null) {
            extra.forEach((k, v) -> {
                if (v != null) {
                    body.put(k, v);
                }
            });
        }
        return Response.status(status).type(MediaType.APPLICATION_JSON_TYPE).entity(body).build();
    }

    private static Response buildUseResponse(String catalog, String schema)
    {
        String qid = "uqp_local_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Map<String, Object> body = Map.of(
                "id", qid,
                "infoUri", INFO_URI,
                "updateType", "USE",
                "stats", Map.of("state", "FINISHED", "queued", false, "scheduled", false, "nodes", 1));
        return Response.ok(body)
                .type(MediaType.APPLICATION_JSON_TYPE)
                .header("X-Trino-Set-Catalog", catalog)
                .header("X-Trino-Set-Schema", schema)
                .build();
    }

    private static Response buildShowCatalogsResponse(AnalyticSnapshot snap, ShowCatalogsInfo show)
    {
        String qid = "uqp_local_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Set<String> names = new TreeSet<>();
        for (DataSourceMeta ds : snap.dataSourcesByCid().values()) {
            if (!ds.active() || ds.engine() != EngineType.TRINO) {
                continue;
            }
            ds.catalogs().forEach(c -> names.add(c.name()));
        }
        Predicate<String> nameFilter = show.matcher();
        List<List<String>> rows = new ArrayList<>();
        for (String name : names) {
            DataSourceMeta owner = resolveCatalog(snap, name);
            if (owner != null && owner.active() && nameFilter.test(name)) {
                rows.add(List.of(name, owner.engine().name()));
            }
        }
        Map<String, Object> varchar = Map.of("rawType", "varchar", "arguments", List.of(Map.of("kind", "LONG", "value", VARCHAR_UNBOUNDED_LENGTH)));
        Map<String, Object> body = Map.of(
                "id", qid,
                "infoUri", INFO_URI,
                "columns", List.of(
                        Map.of("name", "Catalog", "type", "varchar", "typeSignature", varchar),
                        Map.of("name", "Engine", "type", "varchar", "typeSignature", varchar)),
                "data", rows,
                "stats", Map.of("state", "FINISHED", "queued", false, "scheduled", false, "nodes", 1));
        return Response.ok(body).type(MediaType.APPLICATION_JSON_TYPE).build();
    }

    private Response serverInfo()
    {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("nodeVersion", Map.of("version", TRINO_VERSION));
        body.put("environment", "uqp_" + config.mode().name().toLowerCase(Locale.ENGLISH));
        body.put("coordinator", true);
        body.put("starting", false);
        body.put("uptime", succinctDuration((double) ManagementFactory.getRuntimeMXBean().getUptime(), MILLISECONDS).toString());
        return Response.ok(body).type(MediaType.APPLICATION_JSON_TYPE).build();
    }

    private static Response trinoError(String errorName, int errorCode, String errorType, String reason, String message)
    {
        String qid = "uqp_err_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Map<String, Object> body = Map.of(
                "id", qid,
                "infoUri", INFO_URI,
                "stats", Map.of("state", "FAILED", "queued", false, "scheduled", false, "nodes", 0),
                "error", Map.of(
                        "message", "[" + reason + "] " + message,
                        "errorCode", errorCode,
                        "errorName", errorName,
                        "errorType", errorType));
        return Response.ok(body).type(MediaType.APPLICATION_JSON_TYPE).build();
    }

    private static final class SqlBodyTooLongException
            extends RuntimeException
    {
        private SqlBodyTooLongException()
        {
            super("SQL body exceeds " + MAX_SQL_BYTES + " bytes");
        }
    }

    private static String readBodyOrReject(HttpServletRequest req, Submission s)
    {
        try {
            return readBody(req);
        }
        catch (SqlBodyTooLongException e) {
            throw s.rejectQuery("PARSE", "SQL_TOO_LONG", "SQL 超过 512KB 上限");
        }
    }

    private static String readBody(HttpServletRequest req)
    {
        HttpServletRequest current = req;
        while (current != null) {
            if (current instanceof MultiReadHttpServletRequest multiRead) {
                String body = multiRead.getBody();
                if (body.length() > MAX_SQL_BYTES) {
                    throw new SqlBodyTooLongException();
                }
                return body;
            }
            if (current instanceof HttpServletRequestWrapper wrapper && wrapper.getRequest() instanceof HttpServletRequest inner) {
                current = inner;
            }
            else {
                break;
            }
        }
        long contentLength = req.getContentLengthLong();
        if (contentLength > MAX_SQL_BYTES) {
            throw new SqlBodyTooLongException();
        }
        try (InputStream in = req.getInputStream()) {
            int initial = contentLength > 0 && contentLength <= MAX_SQL_BYTES ? (int) contentLength : 4096;
            ByteArrayOutputStream out = new ByteArrayOutputStream(initial);
            byte[] buf = new byte[8192];
            int total = 0;
            int read;
            while ((read = in.read(buf)) != -1) {
                total += read;
                if (total > MAX_SQL_BYTES) {
                    throw new SqlBodyTooLongException();
                }
                out.write(buf, 0, read);
            }
            return out.toString(StandardCharsets.UTF_8);
        }
        catch (IOException e) {
            throw new WebApplicationException(jsonError(400, "BAD_REQUEST", "读取 SQL 请求体失败：" + e.getMessage()));
        }
    }

    private static String singleHeaderOrReject(HttpServletRequest req, Submission s, String name)
    {
        Enumeration<String> values = req.getHeaders(name);
        if (values == null || !values.hasMoreElements()) {
            return headerOrNull(req, name);
        }
        String chosen = null;
        while (values.hasMoreElements()) {
            String raw = values.nextElement();
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String trimmed = raw.trim();
            if (chosen == null) {
                chosen = trimmed;
            }
            else if (!chosen.equals(trimmed)) {
                throw s.rejectQuery("PARSE", "DUPLICATE_HEADER", "请求头 " + name + " 包含多个不同的值");
            }
        }
        return chosen;
    }

    private static boolean hasTrueHeader(HttpServletRequest req, String name)
    {
        Enumeration<String> values = req.getHeaders(name);
        if (values == null || !values.hasMoreElements()) {
            return "true".equalsIgnoreCase(headerOrNull(req, name));
        }
        while (values.hasMoreElements()) {
            String raw = values.nextElement();
            if (raw != null && "true".equalsIgnoreCase(raw.trim())) {
                return true;
            }
        }
        return false;
    }

    private static String headerOrNull(HttpServletRequest req, String name)
    {
        String v = req.getHeader(name);
        return (v == null || v.isBlank()) ? null : v.trim();
    }

    private static String sha256(String s)
    {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        }
        catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
