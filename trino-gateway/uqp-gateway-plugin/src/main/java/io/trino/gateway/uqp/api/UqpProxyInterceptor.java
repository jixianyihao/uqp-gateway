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
import io.trino.gateway.uqp.config.UqpConfig.Mode;
import io.trino.gateway.uqp.config.UqpServingSnapshotStore;
import io.trino.gateway.uqp.config.UqpModels.AdapterGroupMeta;
import io.trino.gateway.uqp.config.UqpModels.AnalyticSnapshot;
import io.trino.gateway.uqp.config.UqpModels.AuthenticatedIdentity;
import io.trino.gateway.uqp.config.UqpModels.AuthzDecision;
import io.trino.gateway.uqp.config.UqpModels.CatalogMeta;
import io.trino.gateway.uqp.config.UqpModels.ConcurrencyGrant;
import io.trino.gateway.uqp.config.UqpModels.DataSourceMeta;
import io.trino.gateway.uqp.config.UqpModels.EngineType;
import io.trino.gateway.uqp.config.UqpModels.EnterpriseIdentity;
import io.trino.gateway.uqp.config.UqpModels.GuardRuleMeta;
import io.trino.gateway.uqp.config.UqpModels.QueryCeiling;
import io.trino.gateway.uqp.config.UqpModels.ResourceGroupMeta;
import io.trino.gateway.uqp.config.UqpModels.ServingDataSource;
import io.trino.gateway.uqp.config.UqpModels.ServingSnapshot;
import io.trino.gateway.uqp.config.UqpModels.TableAccess;
import io.trino.gateway.uqp.config.UqpModels.TableGrantResult;
import io.trino.gateway.uqp.config.UqpModels.TenantAccount;
import io.trino.gateway.uqp.config.UqpModels.TenantConcurrencyPolicy;
import io.trino.gateway.uqp.config.UqpModels.TenantEngine;
import io.trino.gateway.uqp.config.UqpModels.TenantGatewayMeta;
import io.trino.gateway.uqp.config.UqpModels.TenantMeta;
import io.trino.gateway.uqp.policy.ExternalSqlParserClient;
import io.trino.gateway.uqp.policy.ExternalSqlParserClient.ExternalParseResult;
import io.trino.gateway.uqp.policy.ExternalSqlParserClient.ParsedTable;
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
import io.trino.gateway.uqp.routing.HeadlessAdapterDiscovery;
import io.trino.gateway.uqp.routing.HeadlessAdapterDiscovery.AdapterInstance;
import io.trino.gateway.uqp.routing.HeadlessAdapterDiscovery.OwnerRouteException;
import io.trino.gateway.uqp.routing.TrinoRoutingPolicyAdapter;
import io.trino.gateway.uqp.serving.ServingAdmission;
import io.trino.gateway.uqp.serving.ServingAdmission.Admitted;
import io.trino.gateway.uqp.serving.ServingAdmission.Refusal;
import io.trino.gateway.uqp.serving.ServingAdmission.Target;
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
import java.net.URI;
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
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.airlift.units.Duration.succinctDuration;
import static java.util.Objects.requireNonNull;
import static java.util.concurrent.TimeUnit.MILLISECONDS;

/**
 * Governs Trino-protocol traffic before upstream routing. On the analytic entry (LLD 2.3 to 2.6) it authenticates and
 * checks each submission, picks its resource group, slot and target. On the website entry (LLD 2.7) it admits
 * SERVING accounts on their granted data sources with read-only SQL and the guard rule, from the serving snapshot only.
 * On both it routes paging and cancel back to the query's backend. Every request it does not recognize is refused,
 * so nothing reaches a backend without passing through it.
 */
public class UqpProxyInterceptor
        implements ProxyRequestInterceptor
{
    private static final Logger log = Logger.get(UqpProxyInterceptor.class);
    private static final String ATTR_PENDING_ID = "uqp.pendingSlotId";
    private static final String ATTR_SUBMIT_META = "uqp.submitMeta";
    private static final String AUDIT_TOPIC = "uqp-audit-gateway";
    private static final int MAX_SQL_CHARS = 512 * 1024;
    private static final int MAX_SQL_BYTES = MAX_SQL_CHARS * 4;
    // HLD 5.2: Spark queries run at most 3 hours unless the resource group says otherwise
    private static final int SPARK_DEFAULT_MAX_RUN_TIME_SEC = 10_800;
    // Per-instance cap of a Spark adapter when uqp_adapter_cap has no row for it
    private static final int SPARK_DEFAULT_INSTANCE_CAP = 20;
    private static final int DEFAULT_SPARK_POOL_CAP = 20;
    private static final GuardRuleMeta DEFAULT_GUARD_RULE = new GuardRuleMeta("*", "*", 300, 100_000L, 67_108_864L, 10);
    private static final Set<String> PAGING_REMOVED_HEADERS = Set.of(
            "X-Forwarded-For", "X-Forwarded-Proto", "X-Forwarded-Host", "X-Forwarded-Port", "Forwarded",
            "X-Trino-Routing-Group");
    // Precomputed immutable removed-header sets for submit paths (avoids HashSet allocation per request)
    private static final Set<String> SUBMIT_REMOVED_BASE = PAGING_REMOVED_HEADERS;
    private static final Set<String> SUBMIT_REMOVED_SESSION = withExtra(SUBMIT_REMOVED_BASE, "X-Trino-Session");
    private static final Set<String> SUBMIT_REMOVED_CATALOG = withExtra(SUBMIT_REMOVED_BASE, "X-Trino-Catalog");
    private static final Set<String> SUBMIT_REMOVED_SESSION_CATALOG = withExtra(SUBMIT_REMOVED_SESSION, "X-Trino-Catalog");
    private static final Set<String> SUBMIT_REMOVED_RO = withExtra(SUBMIT_REMOVED_BASE, "X-Uqp-Read-Only");
    private static final Set<String> SUBMIT_REMOVED_RO_SESSION = withExtra(SUBMIT_REMOVED_RO, "X-Trino-Session");
    private static final Set<String> SUBMIT_REMOVED_PROBE = withExtra(SUBMIT_REMOVED_BASE, "X-Trino-Catalog", "X-Trino-Schema");
    private static final Set<String> SUBMIT_REMOVED_PROBE_SESSION = withExtra(SUBMIT_REMOVED_PROBE, "X-Trino-Session");
    private static final Set<String> SUBMIT_REMOVED_RO_PROBE = withExtra(SUBMIT_REMOVED_RO, "X-Trino-Catalog", "X-Trino-Schema");
    private static final Set<String> SUBMIT_REMOVED_RO_PROBE_SESSION = withExtra(SUBMIT_REMOVED_RO_PROBE, "X-Trino-Session");
    private static final Set<String> UNSUPPORTED_EXTERNAL_STATEMENTS = Set.of("USE", "SET");
    private static final Pattern TRIVIAL_LITERAL_SQL = Pattern.compile(
            "(?i)^\\s*SELECT\\s+(?:[+-]?\\d+(?:\\.\\d+)?|TRUE|FALSE|NULL|__STR__)(?:\\s+(?:AS\\s+)?[A-Za-z_][A-Za-z0-9_]*)?\\s*;?\\s*$");
    private static final Splitter TAG_SPLITTER = Splitter.on(',').trimResults().omitEmptyStrings();
    private static final String INFO_URI = "https://uqp-gateway.uqp.svc.cluster.local:8443/v1/info";
    // A Spark or extension-DB data source named by catalog: c<cid>
    private static final Pattern CID_CATALOG = Pattern.compile("[cC](\\d+)");
    private static final Pattern INVALID_OWNER_PATH = Pattern.compile("/v1/statement/(?:queued|executing)/(?:partialCancel/)?[0-9]+_[0-9]+_[0-9]+_uqpa[^/]*(?:/|$)");
    // The Trino version behind the gateway (LLD 0); its SQL parser is built for the same version
    static final String TRINO_VERSION = "484";
    private static final int VARCHAR_UNBOUNDED_LENGTH = Integer.MAX_VALUE;
    // Fields of a submission's audit context that a FORWARD rejection repeats
    private static final List<String> CONTEXT_FIELDS = List.of(
            "entry", "gatewayInstance", "account", "accountType", "employeeId", "deptPath", "owner", "tenant", "workload", "level", "jti",
            "clientIp", "source", "method", "path", "cid", "engine", "catalog", "schema", "resourceGroup", "forwardGroup", "sql", "sqlHash");
    // Statement types of the SQL parsing service that only read metadata; like Trino's SHOW and DESCRIBE they take no slot
    private static final Set<String> METADATA_STATEMENTS = Set.of("SHOW", "DESCRIBE");

    private record CachedServingTrino(ServingSnapshot snapshot, Optional<Map.Entry<String, String>> onlyCluster) {}

    private volatile CachedServingTrino cachedServingTrino;

    private final UqpConfig config;
    private final UqpAuthService authService;
    private final HeadlessAdapterDiscovery adapterDiscovery;
    private final AuditPublisher auditPublisher;
    @Nullable
    private final UqpAnalyticConfigStore analyticStore;
    @Nullable
    private final AccessAuthorizer accessAuthorizer;
    @Nullable
    private final ExternalSqlParserClient externalSqlParser;
    @Nullable
    private final RedisQuotaManager quotaManager;
    @Nullable
    private final UqpServingSnapshotStore servingStore;
    @Nullable
    private final TrinoRoutingPolicyAdapter trinoRoutingPolicy;

    public UqpProxyInterceptor(
            UqpConfig config,
            UqpAuthService authService,
            HeadlessAdapterDiscovery adapterDiscovery,
            AuditPublisher auditPublisher,
            @Nullable UqpAnalyticConfigStore analyticStore,
            @Nullable AccessAuthorizer accessAuthorizer,
            @Nullable ExternalSqlParserClient externalSqlParser,
            @Nullable RedisQuotaManager quotaManager,
            @Nullable UqpServingSnapshotStore servingStore)
    {
        this(config, authService, adapterDiscovery, auditPublisher, analyticStore, accessAuthorizer, externalSqlParser, quotaManager, servingStore, null);
    }

    @Inject
    public UqpProxyInterceptor(
            UqpConfig config,
            UqpAuthService authService,
            HeadlessAdapterDiscovery adapterDiscovery,
            AuditPublisher auditPublisher,
            @Nullable UqpAnalyticConfigStore analyticStore,
            @Nullable AccessAuthorizer accessAuthorizer,
            @Nullable ExternalSqlParserClient externalSqlParser,
            @Nullable RedisQuotaManager quotaManager,
            @Nullable UqpServingSnapshotStore servingStore,
            @Nullable TrinoRoutingPolicyAdapter trinoRoutingPolicy)
    {
        this.config = requireNonNull(config, "config is null");
        this.authService = requireNonNull(authService, "authService is null");
        this.adapterDiscovery = requireNonNull(adapterDiscovery, "adapterDiscovery is null");
        this.auditPublisher = requireNonNull(auditPublisher, "auditPublisher is null");
        this.analyticStore = analyticStore;
        this.accessAuthorizer = accessAuthorizer;
        this.externalSqlParser = externalSqlParser;
        this.quotaManager = quotaManager;
        this.servingStore = servingStore;
        this.trinoRoutingPolicy = trinoRoutingPolicy;
    }

    @Override
    public InterceptResult beforeRoute(HttpServletRequest request)
    {
        String path = request.getRequestURI();
        String method = request.getMethod();

        // LLD 2.1: the version probe is answered here, so clients get a server version without any backend
        // (routing has no default group to send it to) and the serving entry answers it with everything else down
        if ("GET".equals(method) && "/v1/info".equals(path)) {
            throw new WebApplicationException(serverInfo());
        }
        // Paging, cancel and heartbeat on Trino's URI shape: the random slug in the URI is the credential
        String pagingQueryId = UqpForwardJwtSigner.extractPagingQueryId(method, path);
        if (pagingQueryId != null) {
            return routePaging(request, path, pagingQueryId);
        }
        if (("GET".equals(method) || "HEAD".equals(method) || "DELETE".equals(method))
                && path != null && INVALID_OWNER_PATH.matcher(path).lookingAt()) {
            throw new WebApplicationException(jsonError(410, "ADAPTER_OWNER_GONE", "无效的 Adapter 查询号"));
        }
        if ("POST".equals(method) && "/v1/statement".equals(path)) {
            return config.mode() == Mode.SERVING ? handleServingSubmit(request) : handleAnalyticSubmit(request);
        }
        // Fail closed: anything else, such as POST /v1/statement/ or another upstream path, never reaches a backend
        throw new WebApplicationException(jsonError(Response.Status.FORBIDDEN.getStatusCode(), "PATH_DENIED",
                "网关不转发这个请求：" + method + " " + path));
    }

    @Override
    public boolean shouldRecordQueryHistory(RoutingDestination routingDestination)
    {
        // Only Trino queries are recorded; an adapter query id names its pod. The website entry has no query_history,
        // so there the record stays in this pod's memory (upstream's cache), for paging when it has several Trino clusters
        return routingDestination.routingGroup() == null || !routingDestination.routingGroup().startsWith("uqp-adapter");
    }

    @Override
    public void onQuerySubmitted(HttpServletRequest servletRequest, RoutingDestination routingDestination, int statusCode, Optional<String> queryId, Optional<Boolean> hasNextUri)
    {
        if (statusCode != 200 || queryId.isEmpty()) {
            // LLD 2.6: the backend did not take the query, so its slot is released at once and the refusal is recorded
            rejectForwarded(servletRequest, routingDestination.clusterHost(), "BACKEND_REJECTED", statusCode);
            return;
        }
        String pendingId = pendingSlot(servletRequest);
        if (pendingId != null && quotaManager != null) {
            if (hasNextUri.equals(Optional.of(false))) {
                // LLD 5.3: the whole result came back in this answer, so the query is over and holds no slot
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
        // No healthy backend, a forwarding error or a timeout: the query never started (HLD 4.1 item 4)
        rejectForwarded(servletRequest, routingDestination.map(RoutingDestination::clusterHost).orElse(null), "FORWARD_FAILED", statusCode);
    }

    @Override
    public void onPaginationHeadPeek(String queryId, Optional<Boolean> hasNextUri, int statusCode)
    {
        if (quotaManager == null || config.mode() != Mode.ANALYTIC || statusCode != 200) {
            // A 404 or 410 also answers a wrong slug or an old token while the query runs on, so only a page ends the slot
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
        if (quotaManager == null || config.mode() != Mode.ANALYTIC) {
            return;
        }
        // A client that pauses fetching keeps its query alive with heartbeats, and so keeps its slot
        quotaManager.renewSlotDebounced(queryId);
    }

    @Override
    public void onQueryCanceled(HttpServletRequest servletRequest, String queryId)
    {
        if (quotaManager == null || config.mode() != Mode.ANALYTIC) {
            return;
        }
        // Reported only for a whole-query cancel the backend confirmed
        releaseQuietly(queryId, false);
    }

    // Releases the pending slot of a submission that did not start, and records why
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

    private InterceptResult routePaging(HttpServletRequest request, String path, String queryId)
    {
        String pathAndQuery = path + (request.getQueryString() != null ? "?" + request.getQueryString() : "");
        Optional<String> adapterUrl;
        try {
            adapterUrl = adapterDiscovery.resolveDirectPodUrlByQueryId(queryId);
        }
        catch (OwnerRouteException e) {
            throw new WebApplicationException(jsonError(e.status(), e.code(), e.getMessage()));
        }
        if (adapterUrl.isPresent()) {
            RoutingDestination dest = new RoutingDestination("uqp-adapter-direct", adapterUrl.get(), URI.create(adapterUrl.get() + pathAndQuery), adapterUrl.get());
            return new InterceptResult(Optional.of(dest), Optional.empty(), Map.of(), PAGING_REMOVED_HEADERS, true);
        }
        if (config.mode() == Mode.SERVING) {
            Optional<Map.Entry<String, String>> trino = onlyServingTrinoCluster(servingSnapshot());
            if (trino.isPresent()) {
                String url = trino.get().getValue();
                RoutingDestination dest = new RoutingDestination("uqp-serving-trino:" + trino.get().getKey(), url, URI.create(url + pathAndQuery), url);
                return new InterceptResult(Optional.of(dest), Optional.empty(), Map.of(), PAGING_REMOVED_HEADERS, true);
            }
        }
        // A Trino query: upstream finds its backend (query_history, or this pod's memory on the website entry), else 404
        return new InterceptResult(Optional.empty(), Optional.empty(), Map.of(), PAGING_REMOVED_HEADERS, true);
    }

    /**
     * The serving entry's only Trino cluster, when its Trino data sources all run on one. Cached per snapshot
     * reference so serving submit and pagination avoid scanning datasources on every request.
     */
    private Optional<Map.Entry<String, String>> onlyServingTrinoCluster(ServingSnapshot snap)
    {
        CachedServingTrino cached = cachedServingTrino;
        if (cached != null && cached.snapshot() == snap) {
            return cached.onlyCluster();
        }
        Optional<Map.Entry<String, String>> computed = computeOnlyServingTrinoCluster(snap);
        cachedServingTrino = new CachedServingTrino(snap, computed);
        return computed;
    }

    static Optional<Map.Entry<String, String>> computeOnlyServingTrinoCluster(ServingSnapshot snap)
    {
        Map<String, String> clustersByUrl = new TreeMap<>();
        for (ServingDataSource ds : snap.datasources().values()) {
            String url = ds.engine() == EngineType.TRINO ? snap.trinoBackends().get(ds.trinoCluster()) : null;
            if (url != null) {
                clustersByUrl.putIfAbsent(url, ds.trinoCluster());
            }
        }
        if (clustersByUrl.size() != 1) {
            return Optional.empty();
        }
        Map.Entry<String, String> only = clustersByUrl.entrySet().iterator().next();
        return Optional.of(Map.entry(only.getValue(), only.getKey()));
    }

    private ServingSnapshot servingSnapshot()
    {
        return servingStore != null ? servingStore.getSnapshot() : ServingSnapshot.EMPTY;
    }

    /**
     * A website query on the Trino protocol: a SERVING account, a data source it was granted,
     * read-only SQL and the guard rule as session limits; routed straight to the adapter or Trino cluster. No config
     * database, Redis or SQL parsing service: both Trino and Adapter routes use the snapshot and headless /livez discovery alone.
     */
    private InterceptResult handleServingSubmit(HttpServletRequest request)
    {
        AuthenticatedIdentity auth;
        try {
            auth = authService.authenticateRequest(request);
        }
        catch (AuthFailureException e) {
            authService.publishRejected(request, e);
            throw new WebApplicationException(e.toResponse());
        }
        Submission s = new Submission(request, auth);

        String sql = readBodyOrReject(request, s);
        String sqlHash = sha256(sql);
        s.context.put("sql", sql);
        s.context.put("sqlHash", sqlHash);
        String sessionCatalog = singleHeaderOrReject(request, s, "X-Trino-Catalog");
        String sessionSchema = singleHeaderOrReject(request, s, "X-Trino-Schema");
        // The data source: X-Uqp-Data-Source, else the catalog written as c<cid>; the website entry has no default one
        String catalogCid = catalogCid(sessionCatalog);
        String cid = singleHeaderOrReject(request, s, "X-Uqp-Data-Source");
        if (cid == null) {
            cid = catalogCid;
        }
        s.context.put("cid", cid);
        s.context.put("catalog", sessionCatalog);
        s.context.put("schema", sessionSchema);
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

        ServingSnapshot snap = servingSnapshot();
        // c<cid> names the data source, not a Trino catalog, so Trino never sees it
        boolean aliasCatalog = catalogCid != null && catalogCid.equals(cid);
        ServingDataSource requested = cid == null ? null : snap.datasources().get(cid);
        boolean trinoTarget = requested != null && requested.engine() == EngineType.TRINO;
        Admitted admitted;
        try {
            admitted = ServingAdmission.admit(
                    snap,
                    auth.account(),
                    cid,
                    sql,
                    trinoTarget && aliasCatalog ? null : sessionCatalog,
                    sessionSchema,
                    adapterDiscovery,
                    sqlHash,
                    config.parseCacheMaxSqlChars());
        }
        catch (Refusal r) {
            if (r.errorName().isPresent()) {
                throw s.rejectTrinoError(r.stage(), r.reason(), r.errorCode(), r.errorName().get(), r.getMessage());
            }
            throw s.reject(r.stage(), r.reason(), jsonError(r.httpStatus(), r.reason(), r.getMessage()), null);
        }
        Target target = admitted.target();
        s.context.put("engine", admitted.datasource().engine().name());
        s.context.put("forwardGroup", target.forwardGroup());
        if (target.isTrino() && config.servingTrinoSingleCoordinatorRequired() && onlyServingTrinoCluster(snap).isEmpty()) {
            throw s.rejectQuery("FORWARD", "MULTIPLE_SERVING_TRINO_COORDINATORS",
                    "在线入口标准协议当前配置了多个 Trino 协调器地址，无法保证跨网关副本取页。请联系管理员将在线 Trino 数据源配置到同一协调器。");
        }

        Map<String, String> limits = ServingAdmission.sessionLimits(admitted.datasource().engine(), admitted.guardRule(), admitted.guardRule().maxRunTimeSec());
        String session;
        try {
            session = SessionProperties.merge(clientSession, limits);
        }
        catch (InvalidSessionException e) {
            throw s.rejectQuery("PARSE", "SESSION_PROPERTY_DENIED", e.getMessage());
        }

        Map<String, String> overrides = LinkedHashMap.newLinkedHashMap(8);
        boolean removeSession = session.isEmpty();
        boolean removeCatalog = target.isTrino() && aliasCatalog;
        Set<String> removed = servingRemovedHeaders(removeSession, removeCatalog);
        // LLD 2.7: the website's queries carry uqp.wl=SERVING and no resource group, so the meter charges nobody
        List<String> tags = new ArrayList<>(clientTags(request));
        tags.add("uqp.wl=SERVING");
        tags.add("uqp.ds=" + admitted.cid());
        overrides.put("X-Trino-Client-Tags", String.join(",", tags));
        overrides.put("X-Uqp-Data-Source", admitted.cid());
        overrides.put("X-Uqp-Read-Only", "true");
        if (!removeSession) {
            overrides.put("X-Trino-Session", session);
        }
        if (!removeCatalog && sessionCatalog != null) {
            overrides.put("X-Trino-Catalog", sessionCatalog);
        }
        if (sessionSchema != null) {
            overrides.put("X-Trino-Schema", sessionSchema);
        }

        Map<String, Object> submitMeta = newRecord("SUBMITTED");
        submitMeta.putAll(s.context);
        // LLD 4.2: the website entry checks data sources, not tables
        submitMeta.put("tables", List.of());
        submitMeta.put("limits", limits);
        request.setAttribute(ATTR_SUBMIT_META, submitMeta);
        // Only now may the signer forward this request with the caller's identity
        request.setAttribute(UqpForwardJwtSigner.ATTR_VERIFIED_ACCOUNT, auth.account());

        RoutingDestination dest = new RoutingDestination(target.routingGroup(), target.baseUrl(), URI.create(target.baseUrl() + "/v1/statement"), target.baseUrl());
        return new InterceptResult(Optional.of(dest), Optional.empty(), overrides, removed, true);
    }

    // The cid of a catalog written as c<cid>, else null
    @Nullable
    private static String catalogCid(@Nullable String catalog)
    {
        if (catalog == null) {
            return null;
        }
        Matcher matcher = CID_CATALOG.matcher(catalog);
        return matcher.matches() ? matcher.group(1) : null;
    }

    private InterceptResult handleAnalyticSubmit(HttpServletRequest request)
    {
        AuthenticatedIdentity auth;
        try {
            auth = authService.authenticateRequest(request);
        }
        catch (AuthFailureException e) {
            authService.publishRejected(request, e);
            throw new WebApplicationException(e.toResponse());
        }
        // TRUSTED_ACCESS is recorded by UqpAuthService on every trusted use
        Submission s = new Submission(request, auth);

        String sql = readBodyOrReject(request, s);
        String sqlHash = sha256(sql);
        s.context.put("sql", sql);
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
        List<String> clientTags = clientTags(request);

        AnalyticSnapshot snap = analyticStore != null ? analyticStore.getSnapshot() : AnalyticSnapshot.EMPTY;
        String sessionCatalog = singleHeaderOrReject(request, s, "X-Trino-Catalog");
        String sessionSchema = singleHeaderOrReject(request, s, "X-Trino-Schema");
        String cidHeader = singleHeaderOrReject(request, s, "X-Uqp-Data-Source");
        boolean readOnlyHeader = hasTrueHeader(request, "X-Uqp-Read-Only");
        s.context.put("catalog", sessionCatalog);
        s.context.put("schema", sessionSchema);

        // USE and SHOW CATALOGS are answered here (LLD 2.3): only run Trino ANTLR parsing pre-routing when the
        // first non-comment token can actually be USE or SHOW CATALOGS, skipping Trino parsing for non-Trino SQL.
        AnalysisResult trinoParse = null;
        if (TrinoSqlAnalyzer.couldBeLocalUseOrShowCatalogs(sql)) {
            trinoParse = TrinoSqlAnalyzer.analyzeCached(sql, sessionCatalog, sessionSchema, sqlHash, config.parseCacheMaxSqlChars());
            boolean checkLocalIsolation = config.isDedicated()
                    || (snap.dedicatedAnalyticGateways() != null && !snap.dedicatedAnalyticGateways().isEmpty());
            if (trinoParse.ok() && trinoParse.showCatalogs() != null) {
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
                if (checkLocalIsolation) {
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
                if (target == null || !target.active()) {
                    throw s.rejectTrinoError("PARSE", "CATALOG_NOT_FOUND", 44, "CATALOG_NOT_FOUND", catalogNotFound(snap, targetCat));
                }
                throw new WebApplicationException(buildUseResponse(targetCat, trinoParse.useInfo().schema()));
            }
        }

        // The datasource: X-Uqp-Data-Source (cid), else X-Trino-Catalog (catalog name or c<cid>), else the default Trino one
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
        // HLD 4.2: a query that only reads Trino's system.jdbc / system.metadata (JDBC metadata calls) goes to the default
        // Trino datasource when the session is on a Spark or extension-DB datasource. Only invoke Trino ANTLR parsing
        // on non-Trino sessions when the SQL or session catalog mentions "system".
        boolean systemProbe = false;
        if (ds.engine() != EngineType.TRINO && TrinoSqlAnalyzer.couldBeSystemProbe(sql, sessionCatalog)) {
            if (trinoParse == null) {
                trinoParse = TrinoSqlAnalyzer.analyzeCached(sql, sessionCatalog, sessionSchema, sqlHash, config.parseCacheMaxSqlChars());
            }
            systemProbe = isTrinoSystemProbe(trinoParse);
        }
        if (systemProbe) {
            DataSourceMeta trino = snap.dataSourcesByCid().get(config.defaultTrinoDatasource());
            if (trino == null || !trino.active() || trino.engine() != EngineType.TRINO) {
                throw s.rejectTrinoError("PARSE", "CATALOG_NOT_FOUND", 44, "CATALOG_NOT_FOUND", "没有可用的默认 Trino 数据源来回答 system 表查询");
            }
            ds = trino;
        }
        if (!systemProbe && cidHeader != null && ds.engine() == EngineType.TRINO && sessionCatalog != null) {
            requireOwnCatalog(s, snap, ds, sessionCatalog);
        }
        s.context.put("cid", ds.cid());
        s.context.put("engine", ds.engine().name());

        EnterpriseIdentity enterpriseId = resolveEnterpriseIdentity(auth);
        s.identify(enterpriseId);
        // LLD 11.2: the tenant comes first; the resource group is then matched only among the tenant's groups.
        // A person HR does not know has an empty deptPath, so a PERSON mapping or the public tenant decides.
        String tenant = TenantResolver.resolve(snap, auth.account(), auth.accountType(), enterpriseId.deptPath());
        s.context.put("tenant", tenant);
        checkAnalyticGatewayIsolation(s, snap, tenant);

        // Parse the SQL and list the tables it reads and writes
        boolean bypassSlotAndAuthz;
        boolean trivialLiteralQuery;
        boolean externalMetadataOnly = false;
        String statementType;
        List<TableAccess> tableAccesses = new ArrayList<>();
        if (ds.engine() == EngineType.TRINO) {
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
            statementType = ar.statementType();
            bypassSlotAndAuthz = ar.bypassSlotAndAuthz();
            trivialLiteralQuery = ar.trivialLiteralQuery();
            for (String targetCatalog : ar.targetCatalogs()) {
                if ("system".equalsIgnoreCase(targetCatalog)) {
                    continue;
                }
                requireOwnCatalog(s, snap, ds, targetCatalog);
            }
            for (RawTableRef ref : ar.tables()) {
                String catalog = ref.catalog().toLowerCase(Locale.ENGLISH);
                if ("system".equals(catalog)) {
                    // system.jdbc / system.metadata only (the analyzer refuses the rest): schema probes, no table permission
                    continue;
                }
                CatalogMeta own = requireOwnCatalog(s, snap, ds, ref.catalog());
                if (!TrinoSqlAnalyzer.isSchemaProbe(ref)) {
                    tableAccesses.add(new TableAccess(own.permissionName(), ref.schema().toLowerCase(Locale.ENGLISH), ref.table().toLowerCase(Locale.ENGLISH), ref.write()));
                }
            }
        }
        else {
            if (externalSqlParser == null) {
                throw s.reject("PARSE", "PARSER_UNAVAILABLE", jsonError(503, "PARSER_UNAVAILABLE", "SQL 解析服务没有配置"), null);
            }
            ExternalParseResult pr;
            try {
                pr = externalSqlParser.analyze(ds.engine().name().toLowerCase(Locale.ENGLISH), sql, sessionSchema, sqlHash);
            }
            catch (IOException e) {
                log.warn(e, "uqp-sql-parser unavailable");
                throw s.reject("PARSE", "PARSER_UNAVAILABLE", jsonError(503, "PARSER_UNAVAILABLE", "SQL 解析服务暂时不可用：" + e.getMessage()), null);
            }
            if (!pr.ok()) {
                throw s.rejectQuery("PARSE", pr.errorCode(), pr.errorMessage());
            }
            if (readOnlyHeader && !pr.readOnly()) {
                throw s.rejectQuery("PARSE", "READ_ONLY_MODE", "只读模式下不能执行写语句");
            }
            if (UNSUPPORTED_EXTERNAL_STATEMENTS.contains(pr.statementType())) {
                // Changes the state of a pooled connection that other users share
                throw s.rejectQuery("PARSE", "UNSUPPORTED_STATEMENT", "网关不支持 " + pr.statementType() + " 语句；切换库请用 Trino 写法 USE catalog.schema");
            }
            if (!pr.readOnly() && !hasWriteTable(pr.tables())) {
                // Fail closed: a write whose target is unknown cannot be authorized
                throw s.rejectQuery("PARSE", "PARSE_INCOMPLETE", "无法确定这条写语句的目标表");
            }
            statementType = pr.statementType();
            bypassSlotAndAuthz = METADATA_STATEMENTS.contains(statementType);
            List<CatalogMeta> dsCatalogs = ds.catalogs();
            String permName = dsCatalogs.isEmpty() ? ("c" + ds.cid()) : dsCatalogs.getFirst().permissionName();
            boolean conflictingPermissions = hasConflictingPermissionName(dsCatalogs, permName);
            if (!bypassSlotAndAuthz) {
                for (ParsedTable pt : pr.tables()) {
                    if (pt.schema().isBlank()) {
                        // The adapter would run it in the connection's own database, which the gateway cannot see (LLD 2.4 item 3)
                        throw s.rejectQuery("PARSE", "PARSE_INCOMPLETE", "表 " + pt.table() + " 没写库名，会话里也没有设置库；请写成 库名.表名，或先 USE " + "c" + ds.cid() + ".库名");
                    }
                    if (!pt.write() && isExternalMetadataSchema(ds.engine(), pt.schema())) {
                        continue;
                    }
                    if (conflictingPermissions) {
                        throw s.reject("PERMISSION", "AMBIGUOUS_PERMISSION_NAME", jsonError(503, "AMBIGUOUS_PERMISSION_NAME",
                                "数据源 cid=" + ds.cid() + " 的 catalog 别名配置了不同的权限名，请在管理台统一权限名"), null);
                    }
                    tableAccesses.add(new TableAccess(permName, pt.schema(), pt.table(), pt.write()));
                }
            }
            externalMetadataOnly = pr.readOnly() && !pr.tables().isEmpty() && tableAccesses.isEmpty();
            trivialLiteralQuery = pr.readOnly() && pr.tables().isEmpty() && isTrivialLiteralSql(sql);
        }
        s.context.put("statementType", statementType);

        // Table-level authorization
        AuthzDecision authzDecision = new AuthzDecision(true, List.of(), List.of());
        if (!bypassSlotAndAuthz && !tableAccesses.isEmpty() && accessAuthorizer != null) {
            try {
                authzDecision = accessAuthorizer.authorizeTables(enterpriseId, tableAccesses);
            }
            catch (IOException e) {
                log.warn(e, "Authz service unavailable");
                throw s.reject("PERMISSION", "AUTHZ_UNAVAILABLE", jsonError(503, "AUTHZ_UNAVAILABLE", "权限中心暂时不可用：" + e.getMessage()), null);
            }
            if (!authzDecision.allowed()) {
                throw s.rejectTrinoError("PERMISSION", "TABLE_DENIED", 4, "PERMISSION_DENIED",
                        "没有这些表的权限：" + String.join(", ", authzDecision.deniedTables()));
            }
        }

        // Resource group: never run without one (no rule matched and no default group is a config error)
        Optional<MatchedResourceGroup> matchedRg = ResourceGroupMatcher.match(snap, enterpriseId, ds.cid(), tenant, config.dayOffset());
        if (matchedRg.isEmpty()) {
            throw s.reject("LIMIT", "RESOURCE_GROUP_NOT_CONFIGURED",
                    jsonError(503, "RESOURCE_GROUP_NOT_CONFIGURED", "租户 " + tenant + " 里没有匹配的资源组，也没有默认资源组，请联系平台管理员"), null);
        }
        ResourceGroupMeta rg = matchedRg.get().effectiveRg();
        s.context.put("resourceGroup", rg.name());
        String sparkPool = ds.engine() == EngineType.SPARK ? rg.sparkPool() : null;

        // Target: the resource group's Trino group, or an adapter instance; resolved before a slot is taken
        String trinoGroup = null;
        AdapterGroupMeta adapterGroup = null;
        AdapterInstance instance = null;
        if (ds.engine() == EngineType.TRINO) {
            trinoGroup = rg.trinoGroup();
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
        }
        else {
            if (ds.engine() == EngineType.SPARK) {
                Set<String> allowedSpark = snap.tenantAllowedSparkPools().get(tenant);
                boolean sparkDenied = snap.tenantAllowLoaded()
                        ? (sparkPool == null || allowedSpark == null || !allowedSpark.contains(sparkPool))
                        : (allowedSpark != null && !allowedSpark.isEmpty() && (sparkPool == null || !allowedSpark.contains(sparkPool)));
                if (sparkDenied) {
                    throw s.reject("FORWARD", "TENANT_POOL_FORBIDDEN",
                            jsonError(403, "TENANT_POOL_FORBIDDEN", "租户 " + tenant + " 无权使用 Spark 池 " + (sparkPool == null ? "（未指定）" : sparkPool)), null);
                }
            }
            adapterGroup = ds.engine() == EngineType.SPARK
                    ? (sparkPool != null ? snap.adapterGroupsBySparkPool().get(sparkPool) : null)
                    : (ds.adapterGroupAnalytic() != null ? snap.adapterGroupsByName().get(ds.adapterGroupAnalytic()) : null);
            if (adapterGroup == null || !adapterGroup.servesEntry("analytic") || !adapterGroup.supports(ds.engine())) {
                throw s.rejectTrinoError("FORWARD", "TARGET_NOT_CONFIGURED", 65536, "GENERIC_INTERNAL_ERROR",
                        "数据源 cid=" + ds.cid() + " 没有配置可用的 Adapter 组");
            }
            if (adapterGroup.ownerTenant() != null && !adapterGroup.ownerTenant().isBlank() && !adapterGroup.ownerTenant().equals(tenant)) {
                throw s.reject("FORWARD", "ADAPTER_POOL_FORBIDDEN",
                        jsonError(403, "ADAPTER_POOL_FORBIDDEN",
                                "查询代理池 " + adapterGroup.name() + " 为租户 " + adapterGroup.ownerTenant() + " 独占，当前租户 " + tenant + " 无权访问"),
                        null);
            }
            s.context.put("forwardGroup", adapterGroup.name());
            Optional<AdapterInstance> selected = adapterDiscovery.selectHealthyInstance(adapterGroup);
            if (selected.isEmpty()) {
                throw s.reject("FORWARD", "NO_HEALTHY_ADAPTER",
                        jsonError(503, "NO_HEALTHY_ADAPTER", "Adapter 组 " + adapterGroup.name() + " 暂时没有健康实例"), null);
            }
            instance = selected.get();
        }

        // Per-query limits and gateway-owned client tags
        Map<String, String> limits = gatewaySessionLimits(snap, ds, rg, adapterGroup, enterpriseId.workload());
        TenantMeta tenantMeta = snap.tenants().get(tenant);
        String vipTier = tenantMeta != null && tenantMeta.vipTier() != null ? tenantMeta.vipTier() : "NONE";
        List<String> tags = new ArrayList<>(clientTags);
        tags.add("uqp.rg=" + rg.name());
        tags.add("uqp.tenant=" + tenant);
        tags.add("uqp.wl=" + enterpriseId.workload());
        tags.add("uqp.ds=" + ds.cid());
        if (!"NONE".equalsIgnoreCase(vipTier)) {
            tags.add("uqp.vip=" + vipTier);
        }
        if (sparkPool != null && !sparkPool.isBlank()) {
            tags.add("uqp.pool=" + sparkPool);
        }

        // Optional Trino routing refinement via Trino Gateway's native RoutingGroupSelector behind UQP guardrails
        Map<String, Object> routingSelectorAudit = null;
        if (ds.engine() == EngineType.TRINO && trinoRoutingPolicy != null && trinoRoutingPolicy.isEnabled(snap.trinoRoutingPolicy())) {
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

        // Per-query limits merged with what the client set (a client may only lower them)
        String session;
        try {
            session = SessionProperties.merge(clientSession, limits);
        }
        catch (InvalidSessionException e) {
            throw s.rejectQuery("PARSE", "SESSION_PROPERTY_DENIED", e.getMessage());
        }

        // Concurrency slot, tenant quota and 1-day / 7-day usage (LLD 3.3): business-table queries, non-trivial
        // compute queries (UNNEST / recursive CTE / functions / joins), and zero-quota tenants take a slot;
        // SHOW, DESCRIBE, schema probes and trivial literal probes (SELECT 1) with non-zero quota take none
        String meter = ds.engine() == EngineType.TRINO ? "cpu" : (ds.engine() == EngineType.SPARK ? "spark" : "none");
        boolean metadataQuery = bypassSlotAndAuthz || METADATA_STATEMENTS.contains(statementType) || externalMetadataOnly;
        TenantQuota tenantQuota = !metadataQuery ? tenantQuota(snap, tenant, ds.engine(), auth.account(), Instant.now()) : null;
        boolean takesSlot = !metadataQuery && (!tableAccesses.isEmpty() || !trivialLiteralQuery || (tenantQuota != null && tenantQuota.quota() == 0));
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
            int maxPoolConc = sparkPool != null ? snap.sparkPoolMaxConcurrency().getOrDefault(sparkPool, DEFAULT_SPARK_POOL_CAP) : 0;
            AcquireResult acq = quotaManager.acquireSlot(pendingId, rg, auth.account(), tenantQuota, sparkPool, maxPoolConc, meter);
            if (!acq.admitted()) {
                throw rejectLimit(s, acq, rg, tenantQuota, sparkPool, ds.engine());
            }
            if (!acq.bypassed()) {
                request.setAttribute(ATTR_PENDING_ID, pendingId);
            }
        }

        // Headers: the governed ones are always replaced, so what is forwarded is exactly what was checked
        Map<String, String> overrides = LinkedHashMap.newLinkedHashMap(8);
        boolean removeReadOnly = !readOnlyHeader;
        boolean removeSession = session.isEmpty();
        Set<String> removed = analyticRemovedHeaders(removeReadOnly, removeSession, systemProbe);
        overrides.put("X-Trino-Client-Tags", String.join(",", tags));
        overrides.put("X-Uqp-Data-Source", ds.cid());
        if (readOnlyHeader) {
            overrides.put("X-Uqp-Read-Only", "true");
        }
        if (!removeSession) {
            overrides.put("X-Trino-Session", session);
        }
        if (!systemProbe) {
            if (sessionCatalog != null) {
                overrides.put("X-Trino-Catalog", sessionCatalog);
            }
            if (sessionSchema != null) {
                overrides.put("X-Trino-Schema", sessionSchema);
            }
        }

        Map<String, Object> submitMeta = newRecord("SUBMITTED");
        submitMeta.putAll(s.context);
        submitMeta.put("tables", auditTables(tableAccesses, authzDecision));
        submitMeta.put("ruleId", matchedRg.get().matchedRuleId());
        submitMeta.put("sparkPool", sparkPool);
        submitMeta.put("limits", limits);
        if (routingSelectorAudit != null) {
            submitMeta.put("routingSelector", routingSelectorAudit);
        }
        request.setAttribute(ATTR_SUBMIT_META, submitMeta);
        // Only now may the signer forward this request with the caller's identity
        request.setAttribute(UqpForwardJwtSigner.ATTR_VERIFIED_ACCOUNT, auth.account());

        if (ds.engine() == EngineType.TRINO) {
            return new InterceptResult(Optional.empty(), Optional.of(trinoGroup), overrides, removed, true);
        }
        URI targetUri = URI.create(instance.baseUrl() + "/v1/statement");
        RoutingDestination directDest = new RoutingDestination("uqp-adapter:" + adapterGroup.name(), instance.baseUrl(), targetUri, instance.baseUrl());
        return new InterceptResult(Optional.of(directDest), Optional.empty(), overrides, removed, true);
    }

    /**
     * The tenant's quota on a Trino or Spark query's engine (LLD 3.3); null for an extension database, which has none.
     * A tenant missing from the snapshot has no quota, which is 0 and refuses every business-table query.
     */
    @Nullable
    static TenantQuota tenantQuota(AnalyticSnapshot snap, String tenant, EngineType engine, String account, Instant now)
    {
        if (engine != EngineType.TRINO && engine != EngineType.SPARK) {
            return null;
        }
        TenantMeta meta = snap.tenants().get(tenant);
        int base = meta == null ? 0 : (engine == EngineType.TRINO ? meta.trinoQuota() : meta.sparkQuota());
        TenantEngine scope = new TenantEngine(tenant, engine);
        TenantConcurrencyPolicy policy = snap.tenantConcurrency();
        boolean requireSlot = !policy.protectionLoaded() || policy.protectedScopes().contains(scope);
        String engineName = engine.name().toLowerCase(Locale.ENGLISH);
        if (base == 0 || !policy.protectionLoaded() || !requireSlot) {
            return new TenantQuota(tenant, engineName, base, 0, 0, requireSlot);
        }
        ConcurrencyGrant personal = activeGrant(policy.grants().get(new TenantAccount(scope, account)), now);
        ConcurrencyGrant shared = activeGrant(policy.sharedGrants().get(scope), now);
        return new TenantQuota(tenant, engineName, base, personal == null ? 0 : personal.extraSlots(),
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

    private WebApplicationException rejectLimit(Submission s, AcquireResult acq, ResourceGroupMeta rg, @Nullable TenantQuota tenantQuota, String sparkPool, EngineType engine)
    {
        String reason = acq.reason() == null ? "LIMIT" : acq.reason();
        if (reason.equals(RedisQuotaManager.TENANT_QUOTA_UNAVAILABLE) || reason.equals(RedisQuotaManager.QUOTA_UNAVAILABLE)) {
            return quotaUnavailable(s, reason);
        }
        // HLD 5.2: a full count is worth retrying shortly, a used-up 1-day / 7-day budget is not
        boolean concurrency = reason.startsWith("CONCURRENCY") || RedisQuotaManager.POOL_FULL.equals(reason) || RedisQuotaManager.TENANT_QUOTA_FULL.equals(reason);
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
            // HLD 4.1 item 3: a usage refusal says when quota comes back (local midnight of the day it frees enough)
            ZoneOffset offset = config.dayOffset();
            resetAt = LocalDate.now(offset).plusDays(acq.daysUntilFree()).atStartOfDay().atOffset(offset).toString();
            body.put("resetAt", resetAt);
        }
        body.put("message", limitMessage(reason, rg.name(), tenantQuota, sparkPool, engine, acq, resetAt));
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

    private static String engineDisplayName(EngineType engine)
    {
        if (engine == EngineType.TRINO) {
            return "Trino Engine";
        }
        if (engine == EngineType.SPARK) {
            return "Spark Engine";
        }
        return "DB Proxy";
    }

    private static String limitMessage(String reason, String rg, @Nullable TenantQuota tenantQuota, String sparkPool, EngineType engine, AcquireResult acq, String resetAt)
    {
        String who = reason.startsWith("ACCOUNT_") || "CONCURRENCY_ACCOUNT".equals(reason) ? "你在资源组 " + rg + " 的" : "资源组 " + rg + " 的";
        String engineLabel = engineDisplayName(engine);
        String what = switch (reason) {
            case "CONCURRENCY_GROUP" -> "资源组 " + rg + " 的 " + engineLabel + " 并发查询已满（" + acq.current() + "/" + acq.limit() + "），请稍后重试";
            case "CONCURRENCY_ACCOUNT" -> who + " " + engineLabel + " 并发查询已满（" + acq.current() + "/" + acq.limit() + "），请稍后重试";
            case RedisQuotaManager.TENANT_QUOTA_FULL -> tenantQuotaMessage(tenantQuota, acq);
            case RedisQuotaManager.POOL_FULL -> "Spark 池 " + sparkPool + " 已满（" + acq.current() + "/" + acq.limit() + "），请稍后重试";
            default -> who + (reason.endsWith("_7D") ? "近 7 天" : "今天") + (reason.contains("SPARK") ? " Spark 占用时长" : " Trino CPU 用量")
                    + "已用完（已用 " + acq.current() / 1000 + " 秒，上限 " + acq.limit() / 1000 + " 秒）";
        };
        if (reason.startsWith("CONCURRENCY") || RedisQuotaManager.POOL_FULL.equals(reason) || RedisQuotaManager.TENANT_QUOTA_FULL.equals(reason)) {
            return what;
        }
        return what + (resetAt != null ? "，" + resetAt + " 起恢复" : "，需要管理员调整额度");
    }

    // LLD 3.3: the refusal names the tenant and the engine, and how many queries run against how many allowed
    private static String tenantQuotaMessage(@Nullable TenantQuota tenantQuota, AcquireResult acq)
    {
        String tenant = tenantQuota == null ? "" : tenantQuota.tenant();
        String engine = tenantQuota != null && "spark".equals(tenantQuota.engine()) ? "Spark" : "Trino";
        if (acq.limit() <= 0) {
            return "租户 " + tenant + " 的 " + engine + " 配额是 0，不能在 " + engine + " 上查表，请联系平台管理员";
        }
        if (tenantQuota != null && tenantQuota.requireSlot()) {
            if (acq.sharedLimit() != null) {
                long personal = acq.limit() - acq.sharedLimit();
                String limits = "共享上限 " + acq.sharedLimit() + " 个" + (personal > 0 ? "，你的额外名额 " + personal + " 个" : "");
                return "租户 " + tenant + " 的 " + engine + " 并发名额已用满（当前占用 " + acq.current() + " 个，" + limits + "），请稍后重试";
            }
            return "租户 " + tenant + " 的 " + engine + " 并发名额已用满（当前占用 " + acq.current() + " 个，上限 " + acq.limit() + " 个），请稍后重试";
        }
        return "租户 " + tenant + " 的 " + engine + " 配额已用满（同时在跑 " + acq.current() + " 个查询，上限 " + acq.limit() + " 个），请稍后重试";
    }

    // Client tags are kept, except uqp.* which only the gateway sets (the meter reads uqp.rg from them)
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

    /**
     * The per-query limits the gateway sends: Trino's from the resource group; an adapter's from the resource group
     * (Spark) or the guard rule (extension DBs), plus the per-instance cap of the adapter group (HLD 5.2). A Trino or
     * Spark run time is the smaller of the group's value and the platform ceiling, or the ceiling when the group has
     * none (LLD 2.5).
     */
    static Map<String, String> gatewaySessionLimits(AnalyticSnapshot snap, DataSourceMeta ds, ResourceGroupMeta rg, AdapterGroupMeta adapterGroup, String workload)
    {
        String tenant = (rg != null && rg.tenant() != null && !rg.tenant().isBlank()) ? rg.tenant() : "*";
        Map<String, String> limits = new LinkedHashMap<>();
        if (ds.engine() == EngineType.TRINO) {
            Integer runTime = runTime(rg == null ? null : rg.trinoMaxRunTimeSec(), effectiveCeiling(snap, tenant, true));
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
        if (ds.engine() == EngineType.SPARK) {
            Integer runTime = runTime(rg == null ? null : rg.sparkMaxRunTimeSec(), effectiveCeiling(snap, tenant, false));
            limits.put("query_max_run_time", (runTime != null ? runTime : SPARK_DEFAULT_MAX_RUN_TIME_SEC) + "s");
            limits.put("uqp_max_concurrency_per_instance", String.valueOf(adapterCap(snap, adapterGroup, ds.cid(), SPARK_DEFAULT_INSTANCE_CAP, false)));
            return limits;
        }
        GuardRuleMeta guard = guardRule(snap.guardRules(), tenant, ds.cid(), workload);
        limits.put("query_max_run_time", guard.maxRunTimeSec() + "s");
        limits.put("uqp_max_result_rows", String.valueOf(guard.maxRows()));
        limits.put("uqp_max_result_bytes", String.valueOf(guard.maxBytes()));
        limits.put("uqp_max_concurrency_per_instance", String.valueOf(
                adapterCap(snap, adapterGroup, ds.cid(), guard.maxConcurrencyPerInstance(), !"*".equals(guard.tenant()))));
        return limits;
    }

    @Nullable
    static Integer effectiveCeiling(AnalyticSnapshot snap, String tenant, boolean trino)
    {
        QueryCeiling tenantCeiling = snap.tenantQueryCeilings() == null ? null : snap.tenantQueryCeilings().get(tenant);
        Integer override = tenantCeiling == null ? null : (trino ? tenantCeiling.trinoMaxRunTimeSec() : tenantCeiling.sparkMaxRunTimeSec());
        if (override != null) {
            return override;
        }
        return trino ? snap.queryCeiling().trinoMaxRunTimeSec() : snap.queryCeiling().sparkMaxRunTimeSec();
    }

    // min(group value, ceiling); the ceiling when the group has no value; null when neither is set
    @Nullable
    static Integer runTime(@Nullable Integer groupValue, @Nullable Integer ceiling)
    {
        if (groupValue == null || ceiling == null) {
            return groupValue == null ? ceiling : groupValue;
        }
        return Math.min(groupValue, ceiling);
    }

    /**
     * The most specific guard rule across tenant and global scopes:
     * (tenant, cid, wl) > (tenant, cid, *) > (tenant, *, wl) > (tenant, *, *) > (*, cid, wl) > (*, cid, *) > (*, *, wl) > (*, *, *).
     */
    static GuardRuleMeta guardRule(List<GuardRuleMeta> rules, String cid, String workload)
    {
        return guardRule(rules, "*", cid, workload);
    }

    static GuardRuleMeta guardRule(List<GuardRuleMeta> rules, String tenant, String cid, String workload)
    {
        String t = (tenant == null || tenant.isBlank()) ? "*" : tenant;
        String wl = workload == null ? "" : workload;
        GuardRuleMeta best = null;
        int bestScore = Integer.MAX_VALUE;
        for (GuardRuleMeta g : rules) {
            boolean tenantWildcard = "*".equals(g.tenant());
            if (!tenantWildcard && !g.tenant().equals(t)) {
                continue;
            }
            boolean cidWildcard = "*".equals(g.cid());
            if (!cidWildcard && !g.cid().equals(cid)) {
                continue;
            }
            boolean wlWildcard = "*".equals(g.workload());
            if (!wlWildcard && !g.workload().equalsIgnoreCase(wl)) {
                continue;
            }
            int score = (tenantWildcard ? 4 : 0) + (cidWildcard ? 2 : 0) + (wlWildcard ? 1 : 0);
            if (score < bestScore) {
                bestScore = score;
                best = g;
                if (score == 0) {
                    break;
                }
            }
        }
        return best != null ? best : DEFAULT_GUARD_RULE;
    }

    // uqp_adapter_cap for (adapter group, cid), then (adapter group, *), else the fallback;
    // when capByFallback is true (tenant-specific guard rule), never loosen above the tenant rule's cap.
    private static int adapterCap(AnalyticSnapshot snap, AdapterGroupMeta group, String cid, int fallback, boolean capByFallback)
    {
        if (group == null) {
            return fallback;
        }
        Integer cap = snap.adapterCaps().get(group.name() + ":" + cid);
        if (cap == null) {
            cap = snap.adapterCaps().get(group.name() + ":*");
        }
        if (cap == null) {
            return fallback;
        }
        return capByFallback ? Math.min(cap, fallback) : cap;
    }

    static boolean isExternalMetadataSchema(EngineType engine, String schema)
    {
        return switch (engine) {
            case MYSQL, DORIS, CLICKHOUSE -> "information_schema".equals(schema);
            case SPARK, TRINO -> false;
        };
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

    // A Spark or extension-DB datasource is named c<cid> unless it registers catalogs; a Trino one only by its own catalogs
    static DataSourceMeta resolveCatalog(AnalyticSnapshot snap, String catalog)
    {
        String key = catalog.toLowerCase(Locale.ENGLISH);
        DataSourceMeta byCatalog = snap.dataSourcesByCatalog().get(key);
        if (byCatalog != null) {
            return byCatalog;
        }
        if (key.length() > 1 && key.charAt(0) == 'c') {
            DataSourceMeta byCid = snap.dataSourcesByCid().get(key.substring(1));
            if (byCid != null && byCid.engine() != EngineType.TRINO) {
                return byCid;
            }
        }
        return null;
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

    private static boolean isTrinoSystemProbe(AnalysisResult parsed)
    {
        if (!parsed.ok() || !parsed.readOnly() || parsed.tables().isEmpty()) {
            return false;
        }
        for (RawTableRef t : parsed.tables()) {
            if (!"system".equalsIgnoreCase(t.catalog()) || !TrinoSqlAnalyzer.isSchemaProbe(t)) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasWriteTable(List<ParsedTable> tables)
    {
        for (ParsedTable pt : tables) {
            if (pt.write()) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasConflictingPermissionName(List<CatalogMeta> catalogs, String permName)
    {
        if (catalogs.size() <= 1) {
            return false;
        }
        for (int i = 1; i < catalogs.size(); i++) {
            if (!permName.equals(catalogs.get(i).permissionName())) {
                return true;
            }
        }
        return false;
    }

    private static Set<String> withExtra(Set<String> base, String... extra)
    {
        Set<String> out = new HashSet<>(base);
        Collections.addAll(out, extra);
        return Set.copyOf(out);
    }

    private static Set<String> servingRemovedHeaders(boolean removeSession, boolean removeCatalog)
    {
        if (removeSession) {
            return removeCatalog ? SUBMIT_REMOVED_SESSION_CATALOG : SUBMIT_REMOVED_SESSION;
        }
        return removeCatalog ? SUBMIT_REMOVED_CATALOG : SUBMIT_REMOVED_BASE;
    }

    private static Set<String> analyticRemovedHeaders(boolean removeReadOnly, boolean removeSession, boolean systemProbe)
    {
        if (systemProbe) {
            if (removeReadOnly) {
                return removeSession ? SUBMIT_REMOVED_RO_PROBE_SESSION : SUBMIT_REMOVED_RO_PROBE;
            }
            return removeSession ? SUBMIT_REMOVED_PROBE_SESSION : SUBMIT_REMOVED_PROBE;
        }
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
            // The slot then expires by itself (60 s pending, 6 min bound)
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

    /**
     * One submission's audit context (LLD 4.2): every refusal goes through it, so each one leaves a REJECTED record.
     */
    private final class Submission
    {
        private final Map<String, Object> context = new LinkedHashMap<>();

        Submission(HttpServletRequest request, AuthenticatedIdentity auth)
        {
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

        // A Trino QueryError answered with HTTP 200 (LLD 4.1)
        WebApplicationException rejectTrinoError(String stage, String reason, int errorCode, String errorName, String message)
        {
            String errorType = "GENERIC_INTERNAL_ERROR".equals(errorName) ? "INTERNAL_ERROR" : "USER_ERROR";
            return publishRejected(stage, reason, trinoError(errorName, errorCode, errorType, reason, message), errorName, null);
        }

        WebApplicationException rejectQuery(String stage, String reason, String message)
        {
            return rejectTrinoError(stage, reason, 13, "NOT_SUPPORTED", message);
        }

        // An HTTP error status (429, 503) with a JSON body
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

    // Every catalog open on the analytic entry: a datasource's own catalogs, or c<cid> for a Spark or extension DB without any
    private static Response buildShowCatalogsResponse(AnalyticSnapshot snap, ShowCatalogsInfo show)
    {
        String qid = "uqp_local_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Set<String> names = new TreeSet<>();
        for (DataSourceMeta ds : snap.dataSourcesByCid().values()) {
            if (!ds.active()) {
                continue;
            }
            if (ds.catalogs().isEmpty() && ds.engine() != EngineType.TRINO) {
                names.add("c" + ds.cid());
            }
            ds.catalogs().forEach(c -> names.add(c.name()));
        }
        Predicate<String> nameFilter = show.matcher();
        List<List<String>> rows = new ArrayList<>();
        for (String name : names) {
            // A registered catalog can shadow a c<cid> alias. Report the engine USE would select.
            DataSourceMeta owner = resolveCatalog(snap, name);
            if (owner != null && owner.active() && nameFilter.test(name)) {
                rows.add(List.of(name, owner.engine().name()));
            }
        }
        // An unbounded varchar carries its length as a LONG argument; trino-jdbc reads argument 0 of every varchar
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

    // Trino's /v1/info shape (ServerInfo), with this gateway's own facts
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
        // Fast path: RouteToBackendResource already decoded the body into MultiReadHttpServletRequest.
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

    private static boolean isTrivialLiteralSql(String sql)
    {
        if (sql == null || sql.isBlank() || sql.length() > 512) {
            return false;
        }
        StringBuilder cleaned = new StringBuilder(sql.length());
        int len = sql.length();
        boolean inSingleQuote = false;
        for (int i = 0; i < len; i++) {
            char c = sql.charAt(i);
            if (inSingleQuote) {
                if (c == '\'') {
                    if (i + 1 < len && sql.charAt(i + 1) == '\'') {
                        i++;
                    }
                    else {
                        inSingleQuote = false;
                    }
                }
                continue;
            }
            if (c == '-' && i + 1 < len && sql.charAt(i + 1) == '-') {
                i += 2;
                while (i < len && sql.charAt(i) != '\n') {
                    i++;
                }
                cleaned.append(' ');
                continue;
            }
            if (c == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < len && !(sql.charAt(i) == '*' && sql.charAt(i + 1) == '/')) {
                    i++;
                }
                if (i + 1 >= len) {
                    return false;
                }
                i++;
                cleaned.append(' ');
                continue;
            }
            if (c == '\'') {
                inSingleQuote = true;
                cleaned.append("__STR__");
                continue;
            }
            cleaned.append(c);
        }
        if (inSingleQuote) {
            return false;
        }
        return TRIVIAL_LITERAL_SQL.matcher(cleaned.toString()).matches();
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
