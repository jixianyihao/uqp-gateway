package io.uqp.workspace.gateway;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.support.SpillStorage;
import io.uqp.workspace.support.WorkspaceMetrics;
import org.jdbi.v3.core.Jdbi;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redis.clients.jedis.JedisPubSub;
import redis.clients.jedis.UnifiedJedis;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Real Trino-protocol statement bridge and pure Trino ANSI metadata discovery client against {@code uqp-gateway}.
 *
 * <p>Guarantees:
 * <ul>
 *   <li>Every gateway call uses the authenticated user's real SSO Bearer token and client {@code X-Real-IP}.</li>
 *   <li>Handles {@code 403 USE_DEDICATED_GATEWAY} with SSRF host allowlist validation before re-dispatch.</li>
 *   <li>Always issues {@code DELETE} to active {@code nextUri} on cancel, error, or idle timeout so gateway Redis
 *       concurrency slots never leak.</li>
 *   <li>Multi-replica HA: mirrors execution state to Redis ({@code ws:exec:{id}}), propagates cross-Pod cancellation
 *       over Redis Pub/Sub ({@code ws:exec:cancel}), and stores export spills in pluggable {@link SpillStorage}.</li>
 *   <li>Permission-aware Redis result cache keyed by {@code (tenant, account, cid, catalog, schema, sql)} for
 *       repeatable read-only queries.</li>
 * </ul>
 */
public final class TrinoStatementBridge
{
    private static final Logger log = LoggerFactory.getLogger(TrinoStatementBridge.class);
    private static final Duration CALL_TIMEOUT = Duration.ofSeconds(30);
    private static final int MAX_SPILL_ROWS = 50_000;
    private static final int MAX_SPILL_BYTES = 32 * 1024 * 1024;
    private static final long METADATA_CACHE_TTL_MS = 60_000L;
    private static final long EXEC_REDIS_TTL_SEC = 1800L;
    private static final int MAX_RESULT_CACHE_BYTES = 512 * 1024;
    private static final String EXEC_KEY_PREFIX = "ws:exec:";
    private static final String EXEC_TOUCH_PREFIX = "ws:exec:touch:";
    private static final String EXEC_CANCEL_FLAG_PREFIX = "ws:exec:cancelled:";
    private static final String EXEC_CANCEL_CHANNEL = "ws:exec:cancel";
    private static final String RESULT_CACHE_PREFIX = "ws:rcache:";
    private static final ObjectReader STATEMENT_PAGE = WorkspaceJson.MAPPER.readerFor(JsonNode.class)
            .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final String INVALID_TRINO_PAGE = "INVALID_TRINO_PAGE";

    public record ColumnInfo(String name, String type) {}

    public record DownloadPayload(String id, String cid, List<ColumnInfo> columns, byte[] jsonlBytes) {}

    /** Current request only. Never put this object in a result, log or cache. */
    public record ResultReader(String tenant, String account, String bearerToken, String clientIp, String dedicatedEndpoint)
    {
        @Override
        public String toString()
        {
            return "ResultReader[redacted]";
        }
    }

    private record Statement(String cid, String catalog, String schema, String sql, boolean readOnly) {}

    public record ExecutionError(
            String code,
            String message,
            int line,
            int column,
            Integer retryAfterSeconds,
            String resetAt,
            String endpointUrl,
            List<String> deniedTables,
            int httpStatus) {}

    public static final class ExecutionSession
    {
        public final String id;
        public final String tenant;
        public final String account;
        public final String queryId;
        public final String queryName;
        public final String cid;
        public final String engine;
        public final String catalog;
        public final String schema;
        public final String sql;
        public final boolean readOnly;
        private final String fingerprint;
        public final String ownerPod;
        public final Instant startedAt;
        public volatile Instant finishedAt;
        public volatile String status = "RUNNING";
        public volatile String gatewayQueryId;
        public volatile String activeNextUri;
        public volatile List<ColumnInfo> columns = List.of();
        public final List<List<Object>> previewRows = new ArrayList<>();
        public volatile long totalRows = 0;
        public volatile boolean truncated = false;
        public volatile boolean cacheHit = false;
        public volatile boolean spillAvailable = false;
        public volatile ExecutionError error;
        public volatile Path spillFile;
        public volatile String bearerToken;
        public volatile String clientIp;
        public final AtomicBoolean cancelled = new AtomicBoolean(false);
        public volatile long lastTouchedMs = System.currentTimeMillis();

        ExecutionSession(
                String id,
                String tenant,
                String account,
                String queryId,
                String queryName,
                String cid,
                String engine,
                String catalog,
                String schema,
                String sql,
                boolean readOnly,
                String ownerPod,
                String bearerToken,
                String clientIp,
                String fingerprint)
        {
            this.id = id;
            this.fingerprint = fingerprint;
            this.tenant = tenant;
            this.account = account;
            this.queryId = queryId;
            this.queryName = queryName;
            this.cid = cid;
            this.engine = engine;
            this.catalog = catalog;
            this.schema = schema;
            this.sql = sql;
            this.readOnly = readOnly;
            this.ownerPod = ownerPod;
            this.startedAt = Instant.now();
            this.bearerToken = bearerToken;
            this.clientIp = clientIp;
        }

        public synchronized Map<String, Object> toView()
        {
            return toView(true);
        }

        public synchronized Map<String, Object> toView(boolean touch)
        {
            if (touch) {
                lastTouchedMs = System.currentTimeMillis();
            }
            long elapsed = (finishedAt != null ? finishedAt.toEpochMilli() : System.currentTimeMillis()) - startedAt.toEpochMilli();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("status", status);
            m.put("gatewayQueryId", gatewayQueryId);
            m.put("cid", cid);
            m.put("engine", engine);
            m.put("catalog", catalog);
            m.put("schema", schema);
            m.put("readOnly", readOnly);
            m.put("ownerPod", ownerPod);
            m.put("cacheHit", cacheHit);
            m.put("startedAt", startedAt);
            m.put("finishedAt", finishedAt);
            m.put("durationMs", Math.max(0L, elapsed));
            m.put("columns", columns);
            m.put("rows", new ArrayList<>(previewRows));
            m.put("rowCount", totalRows);
            m.put("previewRowCount", previewRows.size());
            m.put("truncated", truncated);
            m.put("error", error);
            m.put("downloadAvailable", totalRows > 0 && (spillAvailable || (spillFile != null && Files.isRegularFile(spillFile))));
            return m;
        }
    }

    private final String defaultGatewayUrl;
    private final Set<String> allowedDedicatedHosts;
    private final HttpClient http;
    private final Jdbi jdbi;
    private final int previewMaxRows;
    private final int idleTimeoutSec;
    private final Path spillDir;
    private final UnifiedJedis redis;
    private final SpillStorage spillStorage;
    private final WorkspaceMetrics metrics;
    private final String podName;
    private final int resultCacheTtlSec;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private volatile JedisPubSub cancelSubscriber;
    private final ConcurrentHashMap<String, ExecutionSession> sessions = new ConcurrentHashMap<>();
    private final Cache<String, Object> metadataCache = Caffeine.newBuilder()
            .maximumSize(4096)
            .expireAfterWrite(Duration.ofMillis(METADATA_CACHE_TTL_MS))
            .build();
    private final ScheduledExecutorService reaper = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "ws-exec-reaper");
        t.setDaemon(true);
        return t;
    });

    public TrinoStatementBridge(
            String defaultGatewayUrl,
            Set<String> allowedDedicatedHosts,
            HttpClient http,
            Jdbi jdbi,
            int previewMaxRows,
            int idleTimeoutSec,
            Path spillDir)
    {
        this(defaultGatewayUrl, allowedDedicatedHosts, http, jdbi, previewMaxRows, idleTimeoutSec, spillDir,
                null, new SpillStorage.LocalSpillStorage(spillDir, null), null, "ws-local", 0);
    }

    public TrinoStatementBridge(
            String defaultGatewayUrl,
            Set<String> allowedDedicatedHosts,
            HttpClient http,
            Jdbi jdbi,
            int previewMaxRows,
            int idleTimeoutSec,
            Path spillDir,
            UnifiedJedis redis,
            SpillStorage spillStorage,
            WorkspaceMetrics metrics,
            String podName,
            int resultCacheTtlSec)
    {
        this.defaultGatewayUrl = defaultGatewayUrl.replaceAll("/+$", "");
        this.allowedDedicatedHosts = Set.copyOf(allowedDedicatedHosts);
        this.http = http;
        this.jdbi = jdbi;
        this.previewMaxRows = previewMaxRows;
        this.idleTimeoutSec = idleTimeoutSec;
        this.spillDir = spillDir;
        this.redis = redis;
        this.spillStorage = spillStorage != null ? spillStorage : new SpillStorage.LocalSpillStorage(spillDir, redis);
        this.metrics = metrics;
        this.podName = (podName == null || podName.isBlank()) ? "ws-local" : podName.trim();
        this.resultCacheTtlSec = Math.max(0, resultCacheTtlSec);
        try {
            Files.createDirectories(spillDir);
        }
        catch (IOException e) {
            log.warn("Could not create spill directory {}: {}", spillDir, e.getMessage());
        }
        reaper.scheduleAtFixedRate(this::reapExpired, 30, 30, TimeUnit.SECONDS);
        if (this.redis != null) {
            startCancelSubscriber();
        }
    }

    public int activeSessionCount()
    {
        return (int) sessions.values().stream().filter(s -> "RUNNING".equals(s.status)).count();
    }

    public void shutdown()
    {
        closed.set(true);
        if (cancelSubscriber != null) {
            try {
                cancelSubscriber.unsubscribe();
            }
            catch (RuntimeException ignored) {
            }
        }
        reaper.shutdownNow();
        for (ExecutionSession s : sessions.values()) {
            if ("RUNNING".equals(s.status)) {
                s.cancelled.set(true);
                sendCancelDelete(s.activeNextUri, s.bearerToken, s.clientIp);
            }
        }
    }

    private void startCancelSubscriber()
    {
        Thread.ofVirtual().name("ws-exec-cancel-sub").start(() -> {
            while (!closed.get()) {
                try {
                    JedisPubSub sub = new JedisPubSub()
                    {
                        @Override
                        public void onMessage(String channel, String message)
                        {
                            if (message == null || message.isBlank()) {
                                return;
                            }
                            ExecutionSession local = sessions.get(message.trim());
                            if (local != null && "RUNNING".equals(local.status)) {
                                log.info("Received cross-pod cancel for {} on pod {}", local.id, podName);
                                cancelLocalSession(local);
                            }
                        }
                    };
                    cancelSubscriber = sub;
                    redis.subscribe(sub, EXEC_CANCEL_CHANNEL);
                }
                catch (RuntimeException e) {
                    if (!closed.get()) {
                        log.debug("Redis cancel Pub/Sub listener reconnecting: {}", e.getMessage());
                        try {
                            Thread.sleep(2000);
                        }
                        catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                    }
                }
            }
        });
    }

    /** Legacy requests can omit the engine. A catalog name such as mysql is independent of it. */
    public static String requireTrinoEngine(String requested)
    {
        if (requested == null || requested.isBlank() || "TRINO".equalsIgnoreCase(requested.strip())) {
            return "TRINO";
        }
        throw WorkspaceApiException.badRequest("UNSUPPORTED_ENGINE",
                "此查询入口仅支持 Trino。Spark SQL 请通过 Workspace 的 /ws/api/v1/spark/execute 单独提交，外部数据源请使用 Trino Catalog。");
    }

    public ExecutionSession submit(
            String tenant,
            String account,
            String bearerToken,
            String clientIp,
            String dedicatedEndpoint,
            String queryId,
            String queryName,
            String cid,
            String engine,
            String catalog,
            String schema,
            String sql,
            boolean readOnly,
            int requestedLimit)
    {
        return submit(tenant, account, bearerToken, clientIp, dedicatedEndpoint,
                queryId, queryName, cid, engine, catalog, schema, sql, readOnly, requestedLimit, false);
    }

    public ExecutionSession submit(
            String tenant,
            String account,
            String bearerToken,
            String clientIp,
            String dedicatedEndpoint,
            String queryId,
            String queryName,
            String cid,
            String engine,
            String catalog,
            String schema,
            String sql,
            boolean readOnly,
            int requestedLimit,
            boolean bypassCache)
    {
        if (sql == null || sql.isBlank()) {
            throw WorkspaceApiException.badRequest("EMPTY_SQL", "SQL 不能为空");
        }
        int effectiveMaxPreview = requestedLimit > 0 ? Math.min(requestedLimit, previewMaxRows) : previewMaxRows;
        String execId = "exec-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String normEngine = requireTrinoEngine(engine);
        String cleanCatalog = catalog == null ? "" : catalog.trim();
        String cleanSchema = schema == null ? "" : schema.trim();
        String cleanSql = stripTrailingSemicolon(sql);
        if (cleanSql.isEmpty()) {
            throw WorkspaceApiException.badRequest("EMPTY_SQL", "SQL 不能为空");
        }
        ResultReader reader = new ResultReader(tenant, account, bearerToken, clientIp, dedicatedEndpoint);
        String fingerprint = authorize(reader, new Statement(cid, cleanCatalog, cleanSchema, cleanSql, readOnly));
        ExecutionSession session = new ExecutionSession(
                execId, tenant, account, queryId,
                queryName == null || queryName.isBlank() ? "即席查询" : queryName.trim(),
                cid, normEngine, cleanCatalog, cleanSchema, cleanSql, readOnly, podName, bearerToken, clientIp, fingerprint);
        sessions.put(execId, session);
        persistStart(session);

        // Cache only after a successful live Gateway decision. The digest also binds the resolved catalog mapping.
        String resultCacheKey = null;
        if (!bypassCache && redis != null && resultCacheTtlSec > 0 && isCacheableSql(cleanSql)) {
            resultCacheKey = buildResultCacheKey(session, effectiveMaxPreview);
            if (tryServeFromResultCache(session, resultCacheKey)) {
                if (metrics != null) {
                    metrics.recordResultCache(true);
                }
                return session;
            }
            if (metrics != null) {
                metrics.recordResultCache(false);
            }
        }

        syncSessionToRedis(session);
        String targetBase = resolveInitialBaseUrl(dedicatedEndpoint);
        final String cacheKeyToStore = resultCacheKey;
        Thread.ofVirtual().name("ws-sql-" + execId).start(() -> runExecution(session, targetBase, effectiveMaxPreview, cacheKeyToStore));
        return session;
    }

    /**
     * Submits a SQL statement and blocks the calling virtual thread until completion or timeout, guaranteeing active
     * gateway cancellation on timeout so Redis concurrency slots never leak.
     */
    public ExecutionSession executeSync(
            String tenant,
            String account,
            String bearerToken,
            String clientIp,
            String dedicatedEndpoint,
            String queryId,
            String queryName,
            String cid,
            String engine,
            String catalog,
            String schema,
            String sql,
            boolean readOnly,
            int requestedLimit,
            long timeoutMs)
    {
        return executeSync(tenant, account, bearerToken, clientIp, dedicatedEndpoint, queryId, queryName, cid, engine,
                catalog, schema, sql, readOnly, requestedLimit, timeoutMs, false);
    }

    public ExecutionSession executeSync(
            String tenant,
            String account,
            String bearerToken,
            String clientIp,
            String dedicatedEndpoint,
            String queryId,
            String queryName,
            String cid,
            String engine,
            String catalog,
            String schema,
            String sql,
            boolean readOnly,
            int requestedLimit,
            long timeoutMs,
            boolean bypassCache)
    {
        ExecutionSession session = submit(
                tenant, account, bearerToken, clientIp, dedicatedEndpoint,
                queryId, queryName, cid, engine, catalog, schema, sql, readOnly, requestedLimit, bypassCache);
        long deadline = System.currentTimeMillis() + Math.max(5_000L, timeoutMs);
        while ("RUNNING".equals(session.status) && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(60);
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                cancelLocalSession(session);
                return session;
            }
        }
        if ("RUNNING".equals(session.status)) {
            cancelLocalSession(session);
        }
        return session;
    }

    private void checkResult(ExecutionSession session, ResultReader reader)
    {
        if (!session.tenant.equals(reader.tenant())) {
            throw WorkspaceApiException.notFound("找不到该执行记录或已过期清理");
        }
        if (!session.account.equals(reader.account())) {
            throw WorkspaceApiException.forbidden("FORBIDDEN", "无权查看其他成员的执行会话");
        }
        verifyMapping(reader, new Statement(session.cid, session.catalog, session.schema, session.sql, session.readOnly),
                session.fingerprint);
    }

    private void verifyMapping(ResultReader reader, Statement statement, String original)
    {
        if (original == null || original.isBlank() || !original.equals(authorize(reader, statement))) {
            throw WorkspaceApiException.forbidden("RESULT_SCOPE_CHANGED", "查询授权范围已变更或无法确认，请重新执行查询");
        }
    }

    private JsonNode checkedRemoteResult(String execId, ResultReader reader)
    {
        JsonNode envelope = loadRemoteSession(execId, reader.tenant(), reader.account(), false);
        // Keep SQL out of Redis and do not rebind a stored result to a mutable saved query definition.
        if (jdbi == null) {
            throw WorkspaceApiException.notFound("无法核对原始查询");
        }
        Statement original = jdbi.withHandle(h -> h.createQuery("""
                        SELECT cid, catalog_name, schema_name, sql_text, read_only
                        FROM ws_query_execution WHERE id = :id AND tenant = :tenant AND account = :account
                        """)
                .bind("id", execId).bind("tenant", reader.tenant()).bind("account", reader.account())
                .map((r, ctx) -> new Statement(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getBoolean(5)))
                .findOne().orElseThrow(() -> WorkspaceApiException.notFound("找不到原始查询或已过期清理")));
        verifyMapping(reader, original, envelope.path("fingerprint").asText(""));
        return envelope;
    }

    /**
     * Multi-replica HA view lookup: checks local memory first, then falls back to Redis snapshot {@code ws:exec:{id}}.
     */
    public Map<String, Object> getSessionView(String execId, ResultReader reader)
    {
        ExecutionSession local = sessions.get(execId);
        if (local != null) {
            checkResult(local, reader);
            return local.toView();
        }
        JsonNode remote = checkedRemoteResult(execId, reader);
        @SuppressWarnings("unchecked")
        Map<String, Object> view = WorkspaceJson.MAPPER.convertValue(remote.get("view"), LinkedHashMap.class);
        if (view != null) {
            if ("RUNNING".equals(view.get("status"))) {
                touchRemoteSession(execId);
            }
            long rowCount = view.get("rowCount") instanceof Number n ? n.longValue() : 0L;
            view.put("downloadAvailable", rowCount > 0 && spillStorage.exists(execId));
            view.put("servedByPod", podName);
            return view;
        }
        throw WorkspaceApiException.notFound("找不到该执行记录或已过期清理");
    }

    /**
     * Multi-replica HA cancel: cancels locally if owned by this pod, otherwise publishes to Redis Pub/Sub
     * {@code ws:exec:cancel} and sets {@code ws:exec:cancelled:{execId}} so the owning replica terminates the
     * upstream Trino {@code nextUri} cleanly.
     */
    public Map<String, Object> cancelView(String execId, String tenant, String account, boolean adminOfTenant)
    {
        ExecutionSession local = sessions.get(execId);
        if (local != null) {
            if (!local.tenant.equals(tenant)) {
                throw WorkspaceApiException.notFound("找不到该执行记录或已过期清理");
            }
            if (!adminOfTenant && !local.account.equals(account)) {
                throw WorkspaceApiException.forbidden("FORBIDDEN", "无权取消其他成员的执行会话");
            }
            cancelLocalSession(local);
            return cancellationStatus(local.toView());
        }
        JsonNode remote = loadRemoteSession(execId, tenant, account, adminOfTenant);
        if (redis != null) {
            try {
                redis.setex(EXEC_CANCEL_FLAG_PREFIX + execId, 300, "1");
                redis.publish(EXEC_CANCEL_CHANNEL, execId);
            }
            catch (RuntimeException e) {
                log.warn("Cross-pod cancel publish failed for {}: {}", execId, e.getMessage());
            }
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> view = WorkspaceJson.MAPPER.convertValue(remote.get("view"), LinkedHashMap.class);
        if (view != null && "RUNNING".equals(view.get("status"))) {
            Instant fin = Instant.now();
            view.put("status", "CANCELLED");
            view.put("finishedAt", fin.toString());
            view.put("error", Map.of("code", "CANCELLED", "message", "查询已跨副本取消并释放网关并发占位。"));
            writeRemoteView(execId, tenant, remote.path("account").asText(account), view, remote.path("fingerprint").asText(""));
            persistRemoteCancel(execId, tenant, fin);
        }
        return view == null ? Map.of("id", execId, "status", "CANCELLED") : cancellationStatus(view);
    }

    // Operators may terminate queries even if their own data access has been revoked.
    private static Map<String, Object> cancellationStatus(Map<String, Object> view)
    {
        Map<String, Object> status = new LinkedHashMap<>();
        for (String key : List.of("id", "gatewayQueryId", "status", "finishedAt", "durationMs")) {
            status.put(key, view.get(key));
        }
        return status;
    }

    public DownloadPayload readSpillForDownload(String execId, ResultReader reader)
            throws IOException
    {
        String cid;
        List<ColumnInfo> cols;
        ExecutionSession local = sessions.get(execId);
        if (local != null) {
            checkResult(local, reader);
            cid = local.cid;
            cols = local.columns;
        }
        else {
            JsonNode remote = checkedRemoteResult(execId, reader);
            JsonNode v = remote.get("view");
            cid = v.path("cid").asText("");
            cols = parseColumns(v.path("columns"));
        }
        Optional<byte[]> bytes = spillStorage.get(execId);
        if (bytes.isEmpty() || bytes.get().length == 0) {
            throw WorkspaceApiException.notFound("该查询结果文件已过期或无导出数据");
        }
        return new DownloadPayload(execId, cid, cols, bytes.get());
    }

    private void cancelLocalSession(ExecutionSession s)
    {
        s.cancelled.set(true);
        String nextUri = s.activeNextUri;
        if (nextUri != null) {
            sendCancelDelete(nextUri, s.bearerToken, s.clientIp);
        }
        synchronized (s) {
            if ("RUNNING".equals(s.status)) {
                s.status = "CANCELLED";
                s.finishedAt = Instant.now();
                s.error = new ExecutionError("CANCELLED", "查询已被用户取消并释放网关并发占位。", 0, 0, null, null, null, List.of(), 200);
            }
        }
        syncSessionToRedis(s);
        persistFinish(s);
    }

    /** Use the gateway's person-only registration endpoint and its token revocation policy. */
    public String verifyPersonalToken(String token, String clientIp)
    {
        HttpRequest request = HttpRequest.newBuilder(URI.create(defaultGatewayUrl + "/uqp/v1/token"))
                .timeout(Duration.ofSeconds(5))
                .header("Authorization", "Bearer " + token)
                .header("X-Real-IP", clientIp)
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        HttpResponse<String> response = send(request);
        if (response.statusCode() == 401 || response.statusCode() == 403) {
            throw new WorkspaceApiException(response.statusCode(), "PERSONAL_TOKEN_REQUIRED", "请使用当前用户有效的个人 SSO Token");
        }
        JsonNode result = response.statusCode() == 200 ? WorkspaceJson.tryParse(response.body()) : null;
        if (result == null || !result.path("account").isTextual() || result.path("account").asText().isBlank()) {
            throw new WorkspaceApiException(502, "IDENTITY_UNAVAILABLE", "分析网关未返回有效的用户身份");
        }
        try {
            if (!Instant.parse(result.path("validUntil").asText("")).isAfter(Instant.now())) {
                throw WorkspaceApiException.unauthorized("TOKEN_EXPIRED", "个人凭证已过期");
            }
        }
        catch (java.time.format.DateTimeParseException e) {
            throw new WorkspaceApiException(502, "IDENTITY_UNAVAILABLE", "分析网关未返回凭证有效期");
        }
        return result.path("account").asText();
    }

    /** Calls gateway {@code GET /uqp/v1/catalogs} with the user's real SSO Bearer token. */
    public List<Map<String, Object>> listCatalogs(String tenant, String account, String bearerToken, String clientIp, String dedicatedEndpoint)
    {
        String cacheKey = "catalogs:" + tenant + ":" + account;
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> cached = (List<Map<String, Object>>) getCached(cacheKey);
        if (cached != null) {
            return cached;
        }
        String baseUrl = resolveInitialBaseUrl(dedicatedEndpoint);
        HttpResponse<String> resp = sendGatewayGet(baseUrl + "/uqp/v1/catalogs", bearerToken, clientIp, true);
        if (resp.statusCode() != 200) {
            throw translateGatewayHttpError(resp);
        }
        JsonNode arr = WorkspaceJson.tryParse(resp.body());
        List<Map<String, Object>> out = new ArrayList<>();
        if (arr != null && arr.isArray()) {
            for (JsonNode n : arr) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("cid", n.path("cid").asText(""));
                row.put("catalog", n.path("catalog").asText(""));
                row.put("name", n.path("name").asText(""));
                row.put("engine", n.path("engine").asText("TRINO").toUpperCase(Locale.ROOT));
                row.put("dialect", n.path("dialect").asText("trino").toLowerCase(Locale.ROOT));
                String perm = n.path("permissionName").asText("");
                if (!perm.isBlank()) {
                    row.put("permissionName", perm);
                }
                out.add(row);
            }
        }
        putCached(cacheKey, out);
        return out;
    }

    public List<String> listSchemas(
            String tenant,
            String account,
            String bearerToken,
            String clientIp,
            String dedicatedEndpoint,
            String cid,
            String engine,
            String catalog)
    {
        requireTrinoEngine(engine);
        String cacheKey = "schemas:" + tenant + ":" + account + ":" + cid + ":" + catalog;
        @SuppressWarnings("unchecked")
        List<String> cached = (List<String>) getCached(cacheKey);
        if (cached != null) {
            return cached;
        }
        // Pure All-in-Trino ANSI SQL metadata discovery
        String sql = catalog != null && !catalog.isBlank()
                ? "SHOW SCHEMAS FROM " + quoteTrinoIdent(catalog)
                : "SHOW SCHEMAS";
        List<List<Object>> rows = runMetadataProbe(bearerToken, clientIp, dedicatedEndpoint, cid, catalog, null, sql);
        List<String> schemas = new ArrayList<>();
        for (List<Object> row : rows) {
            if (!row.isEmpty() && row.getFirst() != null) {
                String name = String.valueOf(row.getFirst()).trim();
                if (!name.isEmpty()) {
                    schemas.add(name);
                }
            }
        }
        putCached(cacheKey, schemas);
        return schemas;
    }

    public List<String> listTables(
            String tenant,
            String account,
            String bearerToken,
            String clientIp,
            String dedicatedEndpoint,
            String cid,
            String engine,
            String catalog,
            String schema)
    {
        requireTrinoEngine(engine);
        String cacheKey = "tables:" + tenant + ":" + account + ":" + cid + ":" + catalog + ":" + schema;
        @SuppressWarnings("unchecked")
        List<String> cached = (List<String>) getCached(cacheKey);
        if (cached != null) {
            return cached;
        }
        String safeSchema = validateSafeIdent(schema, "schema");
        String sql = catalog != null && !catalog.isBlank()
                ? "SHOW TABLES FROM " + quoteTrinoIdent(catalog) + "." + quoteTrinoIdent(safeSchema)
                : "SHOW TABLES FROM " + quoteTrinoIdent(safeSchema);
        List<List<Object>> rows = runMetadataProbe(bearerToken, clientIp, dedicatedEndpoint, cid, catalog, safeSchema, sql);
        List<String> tables = new ArrayList<>();
        for (List<Object> row : rows) {
            if (row.isEmpty() || row.getFirst() == null) {
                continue;
            }
            String name = String.valueOf(row.getFirst()).trim();
            if (!name.isEmpty()) {
                tables.add(name);
            }
        }
        putCached(cacheKey, tables);
        return tables;
    }

    public List<Map<String, Object>> listColumns(
            String tenant,
            String account,
            String bearerToken,
            String clientIp,
            String dedicatedEndpoint,
            String cid,
            String engine,
            String catalog,
            String schema,
            String table)
    {
        return listColumns(tenant, account, bearerToken, clientIp, dedicatedEndpoint, cid, engine, catalog, schema, table, false);
    }

    /** Persisted query definitions must check the live schema even if a recent answer primed the cache. */
    public List<Map<String, Object>> listColumns(
            String tenant,
            String account,
            String bearerToken,
            String clientIp,
            String dedicatedEndpoint,
            String cid,
            String engine,
            String catalog,
            String schema,
            String table,
            boolean bypassCache)
    {
        requireTrinoEngine(engine);
        String cacheKey = "cols:" + tenant + ":" + account + ":" + cid + ":" + catalog + ":" + schema + ":" + table;
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> cached = bypassCache ? null : (List<Map<String, Object>>) getCached(cacheKey);
        if (cached != null) {
            return cached;
        }
        String safeSchema = validateSafeIdent(schema, "schema");
        String safeTable = validateSafeIdent(table, "table");
        String sql = catalog != null && !catalog.isBlank()
                ? "DESCRIBE " + quoteTrinoIdent(catalog) + "." + quoteTrinoIdent(safeSchema) + "." + quoteTrinoIdent(safeTable)
                : "DESCRIBE " + quoteTrinoIdent(safeSchema) + "." + quoteTrinoIdent(safeTable);
        List<List<Object>> rows = runMetadataProbe(bearerToken, clientIp, dedicatedEndpoint, cid, catalog, safeSchema, sql);
        List<Map<String, Object>> cols = new ArrayList<>();
        for (List<Object> row : rows) {
            if (row.isEmpty() || row.getFirst() == null) {
                continue;
            }
            String name = String.valueOf(row.getFirst()).trim();
            if (name.isEmpty() || name.startsWith("#")) {
                continue;
            }
            String type = row.size() >= 2 && row.get(1) != null ? String.valueOf(row.get(1)) : "varchar";
            String comment = row.size() >= 4 && row.get(3) != null ? String.valueOf(row.get(3))
                    : (row.size() >= 3 && row.get(2) != null ? String.valueOf(row.get(2)) : "");
            Map<String, Object> col = new LinkedHashMap<>();
            col.put("name", name);
            col.put("type", normalizeColumnType(type));
            col.put("rawType", type);
            col.put("nullable", true);
            col.put("comment", comment);
            cols.add(col);
        }
        putCached(cacheKey, cols);
        return cols;
    }

    public Map<String, Object> previewTable(
            String bearerToken,
            String clientIp,
            String dedicatedEndpoint,
            String cid,
            String engine,
            String catalog,
            String schema,
            String table,
            int limit)
    {
        String safeSchema = validateSafeIdent(schema, "schema");
        String safeTable = validateSafeIdent(table, "table");
        requireTrinoEngine(engine);
        int cap = Math.max(1, Math.min(limit, 200));
        String sql = catalog != null && !catalog.isBlank()
                ? "SELECT * FROM " + quoteTrinoIdent(catalog) + "." + quoteTrinoIdent(safeSchema) + "." + quoteTrinoIdent(safeTable) + " LIMIT " + cap
                : "SELECT * FROM " + quoteTrinoIdent(safeSchema) + "." + quoteTrinoIdent(safeTable) + " LIMIT " + cap;
        long t0 = System.currentTimeMillis();
        ProbeResult res = runSyncStatement(bearerToken, clientIp, dedicatedEndpoint, cid, catalog, safeSchema, sql, true, cap);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("columns", res.columns());
        m.put("rows", res.rows());
        m.put("rowCount", res.rows().size());
        m.put("truncated", res.rows().size() >= cap);
        m.put("durationMs", System.currentTimeMillis() - t0);
        m.put("statementIndex", 0);
        m.put("statementText", sql);
        return m;
    }

    public record QueryProbe(List<ColumnInfo> columns, List<List<Object>> rows) {}

    /** Executes a bounded, read-only SQL metadata or profile probe through uqp-gateway using the caller's SSO token. */
    public QueryProbe probeReadOnly(
            String bearerToken,
            String clientIp,
            String dedicatedEndpoint,
            String cid,
            String catalog,
            String schema,
            String sql,
            int maxRows)
    {
        int cap = Math.max(1, Math.min(maxRows, 1000));
        ProbeResult res = runSyncStatement(bearerToken, clientIp, dedicatedEndpoint, cid, catalog, schema, sql, true, cap);
        return new QueryProbe(res.columns(), res.rows());
    }

    /**
     * Checks whether the current user has effective READ and WRITE permissions on a specific table via
     * {@code uqp-gateway}'s {@code /uqp/v1/authorize} endpoint without executing any query on Trino.
     */
    public Map<String, Object> checkTableReadWrite(
            String tenant,
            String account,
            String bearerToken,
            String clientIp,
            String dedicatedEndpoint,
            String cid,
            String catalog,
            String schema,
            String table)
    {
        String safeSchema = validateSafeIdent(schema, "schema");
        String safeTable = validateSafeIdent(table, "table");
        String fqn = (catalog != null && !catalog.isBlank() ? quoteTrinoIdent(catalog) + "." : "")
                + quoteTrinoIdent(safeSchema) + "." + quoteTrinoIdent(safeTable);
        ResultReader reader = new ResultReader(tenant, account, bearerToken, clientIp, dedicatedEndpoint);
        boolean canRead = false;
        boolean canWrite = false;
        String readReason = "";
        String writeReason = "";
        try {
            authorize(reader, new Statement(cid, catalog == null ? "" : catalog.trim(), safeSchema, "SELECT 1 FROM " + fqn + " LIMIT 1", true));
            canRead = true;
        }
        catch (WorkspaceApiException ex) {
            readReason = ex.getMessage();
        }
        try {
            authorize(reader, new Statement(cid, catalog == null ? "" : catalog.trim(), safeSchema, "INSERT INTO " + fqn + " SELECT * FROM " + fqn + " WHERE 1=0", false));
            canWrite = true;
        }
        catch (WorkspaceApiException ex) {
            writeReason = ex.getMessage();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("canRead", canRead);
        out.put("canWrite", canWrite);
        if (!readReason.isBlank()) {
            out.put("readReason", readReason);
        }
        if (!writeReason.isBlank()) {
            out.put("writeReason", writeReason);
        }
        return out;
    }

    private record ProbeResult(List<ColumnInfo> columns, List<List<Object>> rows) {}

    // Queued, empty and update responses can all omit data. Only a valid page can end pagination.
    private static JsonNode statementPage(String body, String expectedId, int columnCount)
    {
        if (body == null || body.isBlank()) {
            throw invalidTrinoPage();
        }
        JsonNode page;
        try {
            page = STATEMENT_PAGE.readValue(body);
        }
        catch (JsonProcessingException malformed) {
            // Jackson diagnostics can contain query results. Never propagate the body.
            throw invalidTrinoPage();
        }
        if (page == null || !page.isObject() || !page.path("id").isTextual() || page.get("id").textValue().isBlank() ||
                (expectedId != null && !expectedId.equals(page.get("id").textValue())) ||
                (page.hasNonNull("nextUri") && (!page.get("nextUri").isTextual() || page.get("nextUri").textValue().isBlank())) ||
                (page.hasNonNull("columns") && !page.get("columns").isArray()) ||
                (page.hasNonNull("data") && !page.get("data").isArray())) {
            throw invalidTrinoPage();
        }
        if (page.hasNonNull("columns")) {
            if (columnCount > 0 && page.get("columns").size() != columnCount) {
                throw invalidTrinoPage();
            }
            for (JsonNode column : page.get("columns")) {
                if (!column.path("name").isTextual() || !column.path("type").isTextual()) {
                    throw invalidTrinoPage();
                }
            }
            columnCount = page.get("columns").size();
        }
        for (JsonNode row : page.path("data")) {
            if (!row.isArray() || row.size() != columnCount) {
                throw invalidTrinoPage();
            }
        }
        return page;
    }

    private static WorkspaceApiException invalidTrinoPage()
    {
        return new WorkspaceApiException(502, INVALID_TRINO_PAGE, "分析网关返回的 Trino 结果页无效，无法确认查询结果完整。");
    }

    private List<List<Object>> runMetadataProbe(
            String bearerToken,
            String clientIp,
            String dedicatedEndpoint,
            String cid,
            String catalog,
            String schema,
            String sql)
    {
        return runSyncStatement(bearerToken, clientIp, dedicatedEndpoint, cid, catalog, schema, sql, true, 1000).rows();
    }

    private ProbeResult runSyncStatement(
            String bearerToken,
            String clientIp,
            String dedicatedEndpoint,
            String cid,
            String catalog,
            String schema,
            String sql,
            boolean readOnly,
            int maxRows)
    {
        String baseUrl = resolveInitialBaseUrl(dedicatedEndpoint);
        HttpResponse<String> resp = postSql(baseUrl, bearerToken, clientIp,
                new Statement(cid, catalog, schema, sql, readOnly), false, null, true);
        if (resp.statusCode() != 200) {
            throw translateGatewayHttpError(resp);
        }
        URI activeOrigin = resp.request().uri();
        List<ColumnInfo> cols = List.of();
        List<List<Object>> rows = new ArrayList<>();
        String nextUri = null;
        try {
            JsonNode page = statementPage(resp.body(), null, 0);
            String queryId = page.get("id").textValue();
            while (true) {
                if (page.hasNonNull("error")) {
                    throw translateTrinoPageError(page.get("error"));
                }
                if (cols.isEmpty() && page.has("columns") && page.get("columns").isArray()) {
                    cols = parseColumns(page.get("columns"));
                }
                if (page.has("data") && page.get("data").isArray()) {
                    for (JsonNode rowNode : page.get("data")) {
                        if (rows.size() >= maxRows) {
                            break;
                        }
                        rows.add(parseRow(rowNode));
                    }
                }
                nextUri = page.hasNonNull("nextUri") ? page.get("nextUri").asText() : null;
                if (nextUri != null && !nextUri.isBlank()) {
                    validateNextUriOrigin(nextUri, activeOrigin);
                }
                if (nextUri == null || nextUri.isBlank() || rows.size() >= maxRows) {
                    if (nextUri != null && !nextUri.isBlank()) {
                        sendCancelDelete(nextUri, bearerToken, clientIp);
                    }
                    break;
                }
                HttpResponse<String> nextResp = sendGatewayGet(nextUri, bearerToken, clientIp, false);
                if (nextResp.statusCode() != 200) {
                    throw translateGatewayHttpError(nextResp);
                }
                page = statementPage(nextResp.body(), queryId, cols.size());
            }
            return new ProbeResult(cols, rows);
        }
        catch (RuntimeException e) {
            if (nextUri != null) {
                sendCancelDelete(nextUri, bearerToken, clientIp);
            }
            throw e;
        }
    }

    private void runExecution(ExecutionSession session, String baseUrl, int maxPreviewRows, String resultCacheKey)
    {
        ByteArrayOutputStream spillBuffer = new ByteArrayOutputStream(8192);
        String nextUri = null;
        long lastRedisSyncMs = 0L;
        try {
            HttpResponse<String> first = postSql(baseUrl, session.bearerToken, session.clientIp,
                    new Statement(session.cid, session.catalog, session.schema, session.sql, session.readOnly),
                    false, session.fingerprint, true);
            if (first.statusCode() != 200) {
                failSession(session, extractHttpError(first));
                return;
            }
            URI activeOrigin = first.request().uri();
            JsonNode page = statementPage(first.body(), null, 0);
            session.gatewayQueryId = page.get("id").textValue();
            while (true) {
                nextUri = page.hasNonNull("nextUri") ? page.get("nextUri").asText() : null;
                if (nextUri != null && !nextUri.isBlank()) {
                    validateNextUriOrigin(nextUri, activeOrigin);
                }
                session.activeNextUri = nextUri;
                if (isCancelledOrRemoteCancelled(session)) {
                    sendCancelDelete(nextUri, session.bearerToken, session.clientIp);
                    syncSessionToRedis(session);
                    return;
                }
                if (page.hasNonNull("error")) {
                    failSession(session, extractTrinoError(page.get("error")));
                    return;
                }
                if (session.columns.isEmpty() && page.has("columns") && page.get("columns").isArray()) {
                    session.columns = parseColumns(page.get("columns"));
                }
                if (page.has("data") && page.get("data").isArray()) {
                    synchronized (session) {
                        for (JsonNode rowNode : page.get("data")) {
                            List<Object> row = parseRow(rowNode);
                            if (session.totalRows < MAX_SPILL_ROWS && spillBuffer.size() < MAX_SPILL_BYTES) {
                                byte[] lineBytes = WorkspaceJson.write(row).getBytes(StandardCharsets.UTF_8);
                                if (spillBuffer.size() + lineBytes.length + 1 <= MAX_SPILL_BYTES) {
                                    spillBuffer.write(lineBytes);
                                    spillBuffer.write('\n');
                                }
                                else {
                                    session.truncated = true;
                                }
                            }
                            else {
                                session.truncated = true;
                            }
                            if (session.previewRows.size() < maxPreviewRows) {
                                session.previewRows.add(row);
                            }
                            else {
                                session.truncated = true;
                            }
                            session.totalRows += 1;
                        }
                    }
                }
                long now = System.currentTimeMillis();
                if (now - lastRedisSyncMs >= 400L) {
                    syncSessionToRedis(session);
                    lastRedisSyncMs = now;
                }
                if (nextUri == null || nextUri.isBlank()) {
                    break;
                }
                if (isCancelledOrRemoteCancelled(session)) {
                    sendCancelDelete(nextUri, session.bearerToken, session.clientIp);
                    syncSessionToRedis(session);
                    return;
                }
                if (session.totalRows >= MAX_SPILL_ROWS || spillBuffer.size() >= MAX_SPILL_BYTES) {
                    session.truncated = true;
                    sendCancelDelete(nextUri, session.bearerToken, session.clientIp);
                    break;
                }
                HttpResponse<String> nextResp = sendGatewayGet(nextUri, session.bearerToken, session.clientIp, false);
                if (isCancelledOrRemoteCancelled(session)) {
                    sendCancelDelete(nextUri, session.bearerToken, session.clientIp);
                    syncSessionToRedis(session);
                    return;
                }
                if (nextResp.statusCode() != 200) {
                    failSession(session, extractHttpError(nextResp));
                    return;
                }
                page = statementPage(nextResp.body(), session.gatewayQueryId, session.columns.size());
            }
            if (isCancelledOrRemoteCancelled(session)) {
                syncSessionToRedis(session);
                return;
            }
            byte[] spillBytes = spillBuffer.toByteArray();
            if (session.totalRows > 0 && spillBytes.length > 0) {
                spillStorage.put(session.id, spillBytes);
                session.spillAvailable = true;
                session.spillFile = spillDir.resolve(session.id + ".jsonl");
            }
            boolean finishedAsSucceeded = false;
            synchronized (session) {
                if (!session.cancelled.get() && !isCancelledOrRemoteCancelled(session)) {
                    session.status = "SUCCEEDED";
                    session.finishedAt = Instant.now();
                    session.activeNextUri = null;
                    finishedAsSucceeded = true;
                }
            }
            if (!finishedAsSucceeded) {
                spillStorage.delete(session.id);
                session.spillAvailable = false;
                syncSessionToRedis(session);
                return;
            }
            if (resultCacheKey != null && !session.truncated) {
                storeResultCache(resultCacheKey, session);
            }
            syncSessionToRedis(session);
            persistFinish(session);
        }
        catch (Exception e) {
            if (nextUri != null) {
                sendCancelDelete(nextUri, session.bearerToken, session.clientIp);
            }
            if (!session.cancelled.get()) {
                if (e instanceof WorkspaceApiException invalid && INVALID_TRINO_PAGE.equals(invalid.code())) {
                    failSession(session, new ExecutionError(invalid.code(), invalid.getMessage(),
                            0, 0, null, null, null, List.of(), invalid.status()));
                    return;
                }
                log.warn("Execution {} failed: {}", session.id, e.toString());
                failSession(session, new ExecutionError(
                        "GATEWAY_IO_ERROR",
                        "连接查询网关时发生异常：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()),
                        0, 0, null, null, null, List.of(), 502));
            }
        }
        finally {
            // Clear Bearer token reference once execution finishes (downloads read SpillStorage only)
            session.bearerToken = null;
        }
    }

    private static void validateNextUriOrigin(String nextUri, URI expectedOrigin)
    {
        if (nextUri == null || nextUri.isBlank() || expectedOrigin == null) {
            throw invalidTrinoPage();
        }
        URI parsed;
        try {
            parsed = URI.create(nextUri.trim());
        }
        catch (IllegalArgumentException e) {
            throw invalidTrinoPage();
        }
        if (parsed.getUserInfo() != null || parsed.getScheme() == null || parsed.getHost() == null) {
            throw invalidTrinoPage();
        }
        String scheme = parsed.getScheme().toLowerCase(Locale.ROOT);
        String expectedScheme = expectedOrigin.getScheme() == null ? "" : expectedOrigin.getScheme().toLowerCase(Locale.ROOT);
        int port = parsed.getPort() > 0 ? parsed.getPort() : ("https".equals(scheme) ? 443 : 80);
        int expectedPort = expectedOrigin.getPort() > 0 ? expectedOrigin.getPort() : ("https".equals(expectedScheme) ? 443 : 80);
        if (!scheme.equals(expectedScheme)
                || !parsed.getHost().equalsIgnoreCase(expectedOrigin.getHost())
                || port != expectedPort) {
            throw invalidTrinoPage();
        }
    }

    private boolean isCancelledOrRemoteCancelled(ExecutionSession session)
    {
        if (session.cancelled.get()) {
            return true;
        }
        if (redis != null) {
            try {
                if (Boolean.TRUE.equals(redis.exists(EXEC_CANCEL_FLAG_PREFIX + session.id))) {
                    cancelLocalSession(session);
                    return true;
                }
            }
            catch (RuntimeException ignored) {
            }
        }
        return false;
    }

    private void failSession(ExecutionSession session, ExecutionError err)
    {
        synchronized (session) {
            if (session.cancelled.get() || "CANCELLED".equals(session.status)) {
                return;
            }
            if (INVALID_TRINO_PAGE.equals(err.code())) {
                session.previewRows.clear();
                session.columns = List.of();
                session.totalRows = 0;
                session.truncated = false;
            }
            session.finishedAt = Instant.now();
            session.error = err;
            session.activeNextUri = null;
            session.status = "FAILED";
        }
        syncSessionToRedis(session);
        persistFinish(session);
    }

    /** Check all task inputs and outputs before the first job side effect. Actual execution still authorizes again. */
    public void checkTaskAccess(ResultReader caller, String cid, String catalog, String schema, String sql, boolean readOnly)
    {
        authorize(caller, new Statement(cid, catalog, schema, sql, readOnly));
    }

    private String authorize(ResultReader reader, Statement statement)
    {
        HttpResponse<String> response = postSql(resolveInitialBaseUrl(reader.dedicatedEndpoint()),
                reader.bearerToken(), reader.clientIp(), statement, true, null, true);
        if (response.statusCode() != 200) {
            if (response.statusCode() == 400 || response.statusCode() == 401 || response.statusCode() == 403) {
                throw translateGatewayHttpError(response);
            }
            throw new WorkspaceApiException(503, "AUTHZ_UNAVAILABLE", "网关无法确认当前数据权限");
        }
        JsonNode result = WorkspaceJson.tryParse(response.body());
        if (result == null || !result.path("allowed").isBoolean() || !result.path("account").isTextual() ||
                !result.path("tenant").isTextual() || !result.path("fingerprint").isTextual() ||
                !result.path("fingerprint").textValue().matches("[0-9a-f]{64}")) {
            throw new WorkspaceApiException(503, "AUTHZ_UNAVAILABLE", "网关未返回完整的数据权限依据");
        }
        if (!result.path("allowed").booleanValue() || !reader.tenant().equals(result.path("tenant").textValue()) ||
                !reader.account().equals(result.path("account").textValue())) {
            throw WorkspaceApiException.forbidden("RESULT_IDENTITY_DENIED", "当前身份无权访问该查询结果");
        }
        return result.path("fingerprint").textValue();
    }

    private HttpResponse<String> postSql(String baseUrl, String bearerToken, String clientIp, Statement statement,
            boolean authorizeOnly, String expectedFingerprint, boolean allowDedicatedRedirect)
    {
        String cid = statement.cid();
        String catalog = statement.catalog();
        String schema = statement.schema();
        boolean readOnly = statement.readOnly();
        String path = authorizeOnly ? "/uqp/v1/authorize" : "/v1/statement";
        String body = authorizeOnly ? WorkspaceJson.write(Map.of("sql", statement.sql())) : statement.sql();
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(CALL_TIMEOUT)
                .header("Authorization", "Bearer " + bearerToken)
                .header("X-Trino-Source", "uqp-workspace")
                .header("Content-Type", authorizeOnly ? "application/json" : "text/plain; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        if (expectedFingerprint != null) {
            b.header("X-Uqp-Expected-Fingerprint", expectedFingerprint);
        }
        if (clientIp != null && !clientIp.isBlank()) {
            b.header("X-Real-IP", clientIp);
        }
        if (cid != null && !cid.isBlank()) {
            b.header("X-Uqp-Data-Source", cid);
        }
        if (catalog != null && !catalog.isBlank()) {
            b.header("X-Trino-Catalog", catalog);
        }
        if (schema != null && !schema.isBlank()) {
            b.header("X-Trino-Schema", schema);
        }
        if (readOnly) {
            b.header("X-Uqp-Read-Only", "true");
        }
        HttpResponse<String> resp = send(b.build());
        if (allowDedicatedRedirect && resp.statusCode() == 403) {
            String dedicated = extractDedicatedUrl(resp.body());
            if (dedicated != null && isAllowedDedicatedGateway(dedicated)) {
                log.info("Auto-routing request to validated dedicated gateway {}", dedicated);
                return postSql(dedicated.replaceAll("/+$", ""), bearerToken, clientIp, statement, authorizeOnly, expectedFingerprint, false);
            }
        }
        return resp;
    }

    private HttpResponse<String> sendGatewayGet(String url, String bearerToken, String clientIp, boolean allowDedicatedRedirect)
    {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .timeout(CALL_TIMEOUT)
                .header("Authorization", "Bearer " + bearerToken)
                .GET();
        if (clientIp != null && !clientIp.isBlank()) {
            b.header("X-Real-IP", clientIp);
        }
        HttpResponse<String> resp = send(b.build());
        if (allowDedicatedRedirect && resp.statusCode() == 403) {
            String dedicated = extractDedicatedUrl(resp.body());
            if (dedicated != null && isAllowedDedicatedGateway(dedicated)) {
                URI oldUri = URI.create(url);
                String pathAndQuery = oldUri.getRawPath() + (oldUri.getRawQuery() != null ? "?" + oldUri.getRawQuery() : "");
                return sendGatewayGet(dedicated.replaceAll("/+$", "") + pathAndQuery, bearerToken, clientIp, false);
            }
        }
        return resp;
    }

    private void sendCancelDelete(String nextUri, String bearerToken, String clientIp)
    {
        if (nextUri == null || nextUri.isBlank() || bearerToken == null) {
            return;
        }
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(nextUri))
                    .timeout(Duration.ofSeconds(5))
                    .header("Authorization", "Bearer " + bearerToken)
                    .DELETE();
            if (clientIp != null && !clientIp.isBlank()) {
                b.header("X-Real-IP", clientIp);
            }
            http.send(b.build(), HttpResponse.BodyHandlers.discarding());
        }
        catch (Exception e) {
            log.debug("Cancel DELETE {} error (often already finished): {}", nextUri, e.getMessage());
        }
    }

    private HttpResponse<String> send(HttpRequest req)
    {
        try {
            return http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new WorkspaceApiException(502, "GATEWAY_INTERRUPTED", "查询请求被中断");
        }
        catch (IOException e) {
            throw new WorkspaceApiException(502, "GATEWAY_UNREACHABLE", "暂时无法连接查询网关：" + e.getMessage());
        }
    }

    private String resolveInitialBaseUrl(String dedicatedEndpoint)
    {
        if (dedicatedEndpoint != null && !dedicatedEndpoint.isBlank() && isAllowedDedicatedGateway(dedicatedEndpoint)) {
            return dedicatedEndpoint.replaceAll("/+$", "");
        }
        return defaultGatewayUrl;
    }

    public boolean isAllowedDedicatedGateway(String rawUrl)
    {
        try {
            URI uri = URI.create(rawUrl.trim());
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null) {
                return false;
            }
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            for (String rule : allowedDedicatedHosts) {
                String r = rule.toLowerCase(Locale.ROOT);
                if (r.startsWith(".")) {
                    if (host.endsWith(r)) {
                        return true;
                    }
                }
                else if (host.equals(r)) {
                    return true;
                }
            }
            return false;
        }
        catch (Exception e) {
            return false;
        }
    }

    private static String extractDedicatedUrl(String body)
    {
        JsonNode root = WorkspaceJson.tryParse(body);
        if (root == null) {
            return null;
        }
        String code = root.path("code").asText(root.path("error").path("code").asText(""));
        if (!"USE_DEDICATED_GATEWAY".equalsIgnoreCase(code)) {
            return null;
        }
        String url = root.path("dedicatedUrl").asText(root.path("endpointUrl").asText(""));
        return url.isBlank() ? null : url.trim();
    }

    private ExecutionError extractHttpError(HttpResponse<String> resp)
    {
        JsonNode root = WorkspaceJson.tryParse(resp.body());
        String code = "GATEWAY_ERROR_" + resp.statusCode();
        String msg = "查询网关返回 HTTP " + resp.statusCode();
        String resetAt = null;
        String endpointUrl = null;
        List<String> deniedTables = new ArrayList<>();
        if (root != null) {
            if (root.hasNonNull("code")) {
                code = root.get("code").asText();
            }
            else if (root.has("error") && root.get("error").hasNonNull("errorName")) {
                code = root.get("error").get("errorName").asText();
            }
            if (root.hasNonNull("message")) {
                msg = root.get("message").asText();
            }
            else if (root.has("error") && root.get("error").hasNonNull("message")) {
                msg = root.get("error").get("message").asText();
            }
            if (root.hasNonNull("resetAt")) {
                resetAt = root.get("resetAt").asText();
            }
            if (root.hasNonNull("dedicatedUrl")) {
                endpointUrl = root.get("dedicatedUrl").asText();
            }
            else if (root.hasNonNull("endpointUrl")) {
                endpointUrl = root.get("endpointUrl").asText();
            }
            if (root.has("deniedTables") && root.get("deniedTables").isArray()) {
                root.get("deniedTables").forEach(n -> deniedTables.add(n.asText()));
            }
            else if (root.has("tables") && root.get("tables").isArray()) {
                root.get("tables").forEach(n -> deniedTables.add(n.asText()));
            }
        }
        Integer retryAfter = resp.headers().firstValue("Retry-After")
                .map(s -> {
                    try {
                        return Integer.parseInt(s.trim());
                    }
                    catch (NumberFormatException e) {
                        return null;
                    }
                })
                .orElse(null);
        return new ExecutionError(code, msg, 0, 0, retryAfter, resetAt, endpointUrl, List.copyOf(deniedTables), resp.statusCode());
    }

    private static final java.util.regex.Pattern UQP_ERROR_PREFIX = java.util.regex.Pattern.compile("^\\[([A-Z][A-Z0-9_]{1,63})\\]\\s*(.*)$", java.util.regex.Pattern.DOTALL);

    private ExecutionError extractTrinoError(JsonNode err)
    {
        String code = err.path("errorName").asText(err.path("code").asText("EXECUTION_ERROR"));
        String msg = err.path("message").asText("查询执行失败");
        java.util.regex.Matcher m = UQP_ERROR_PREFIX.matcher(msg.trim());
        if (m.matches()) {
            code = m.group(1);
            String cleanMsg = m.group(2).trim();
            if (!cleanMsg.isEmpty()) {
                msg = cleanMsg;
            }
        }
        int line = err.path("errorLocation").path("lineNumber").asInt(0);
        int col = err.path("errorLocation").path("columnNumber").asInt(0);
        return new ExecutionError(code, msg, line, col, null, null, null, List.of(), 400);
    }

    private WorkspaceApiException translateGatewayHttpError(HttpResponse<String> resp)
    {
        ExecutionError err = extractHttpError(resp);
        Map<String, Object> extra = new LinkedHashMap<>();
        if (err.retryAfterSeconds() != null) {
            extra.put("retryAfterSeconds", err.retryAfterSeconds());
        }
        if (err.resetAt() != null) {
            extra.put("resetAt", err.resetAt());
        }
        if (err.endpointUrl() != null) {
            extra.put("endpointUrl", err.endpointUrl());
        }
        if (!err.deniedTables().isEmpty()) {
            extra.put("deniedTables", err.deniedTables());
        }
        return new WorkspaceApiException(resp.statusCode(), err.code(), err.message(), extra);
    }

    private WorkspaceApiException translateTrinoPageError(JsonNode errNode)
    {
        ExecutionError err = extractTrinoError(errNode);
        return new WorkspaceApiException(400, err.code(), err.message(), Map.of("line", err.line(), "column", err.column()));
    }

    private void persistStart(ExecutionSession s)
    {
        if (jdbi == null) {
            return;
        }
        try {
            jdbi.useHandle(h -> h.createUpdate("""
                            INSERT INTO ws_query_execution
                              (id, tenant, account, query_id, query_name, cid, engine, catalog_name, schema_name,
                               sql_text, read_only, status, started_at)
                            VALUES (:id, :tenant, :account, :qid, :qname, :cid, :engine, :cat, :sch,
                                    :sql, :ro, :status, :startedAt)
                            """)
                    .bind("id", s.id)
                    .bind("tenant", s.tenant)
                    .bind("account", s.account)
                    .bind("qid", s.queryId)
                    .bind("qname", s.queryName)
                    .bind("cid", s.cid)
                    .bind("engine", s.engine)
                    .bind("cat", s.catalog)
                    .bind("sch", s.schema)
                    .bind("sql", s.sql)
                    .bind("ro", s.readOnly)
                    .bind("status", s.status)
                    .bind("startedAt", Timestamp.from(s.startedAt))
                    .execute());
        }
        catch (RuntimeException e) {
            log.warn("Failed to persist execution start {}: {}", s.id, e.getMessage());
        }
    }

    private void persistFinish(ExecutionSession s)
    {
        long dur = s.finishedAt != null ? Math.max(0L, s.finishedAt.toEpochMilli() - s.startedAt.toEpochMilli()) : 0L;
        if (metrics != null) {
            metrics.recordSql(s.status, dur);
        }
        if (jdbi == null) {
            return;
        }
        try {
            jdbi.useHandle(h -> {
                String whereClause = "SUCCEEDED".equals(s.status)
                        ? "WHERE id = :id AND tenant = :tenant AND status = 'RUNNING'"
                        : "WHERE id = :id AND tenant = :tenant";
                h.createUpdate("""
                                UPDATE ws_query_execution
                                SET gateway_query_id = :gqid, status = :status, row_count = :rows, truncated = :trunc,
                                    duration_ms = :dur, error_code = :ecode, error_message = :emsg, finished_at = :fin
                                """ + whereClause)
                        .bind("gqid", s.gatewayQueryId)
                        .bind("status", s.status)
                        .bind("rows", s.totalRows)
                        .bind("trunc", s.truncated)
                        .bind("dur", dur)
                        .bind("ecode", s.error == null ? null : s.error.code())
                        .bind("emsg", s.error == null ? null : s.error.message())
                        .bind("fin", s.finishedAt == null ? Timestamp.from(Instant.now()) : Timestamp.from(s.finishedAt))
                        .bind("id", s.id)
                        .bind("tenant", s.tenant)
                        .execute();
                if (s.queryId != null && !s.queryId.isBlank()) {
                    h.createUpdate("UPDATE ws_query SET run_count = run_count + 1, last_run_at = :now WHERE id = :qid AND tenant = :tenant")
                            .bind("now", Timestamp.from(Instant.now()))
                            .bind("qid", s.queryId)
                            .bind("tenant", s.tenant)
                            .execute();
                }
            });
        }
        catch (RuntimeException e) {
            log.warn("Failed to persist execution finish {}: {}", s.id, e.getMessage());
        }
    }

    private void persistRemoteCancel(String execId, String tenant, Instant fin)
    {
        if (jdbi == null) {
            return;
        }
        try {
            jdbi.useHandle(h -> h.createUpdate("""
                            UPDATE ws_query_execution
                            SET status = 'CANCELLED', error_code = 'CANCELLED',
                                error_message = '查询已跨副本取消并释放网关并发占位。', finished_at = :fin
                            WHERE id = :id AND tenant = :tenant AND status = 'RUNNING'
                            """)
                    .bind("fin", Timestamp.from(fin))
                    .bind("id", execId)
                    .bind("tenant", tenant)
                    .execute());
        }
        catch (RuntimeException e) {
            log.warn("Failed to persist cross-pod cancel {}: {}", execId, e.getMessage());
        }
    }

    private void syncSessionToRedis(ExecutionSession s)
    {
        if (redis == null) {
            return;
        }
        writeRemoteView(s.id, s.tenant, s.account, s.toView(false), s.fingerprint);
    }

    private void touchRemoteSession(String execId)
    {
        if (redis == null) {
            return;
        }
        try {
            redis.setex(EXEC_TOUCH_PREFIX + execId, Math.max(60L, idleTimeoutSec + 60L), Long.toString(System.currentTimeMillis()));
        }
        catch (RuntimeException ignored) {
        }
    }

    private long effectiveLastTouchedMs(ExecutionSession s)
    {
        long local = s.lastTouchedMs;
        if (redis == null) {
            return local;
        }
        try {
            String raw = redis.get(EXEC_TOUCH_PREFIX + s.id);
            if (raw != null && !raw.isBlank()) {
                return Math.max(local, Long.parseLong(raw.trim()));
            }
        }
        catch (RuntimeException ignored) {
        }
        return local;
    }

    private void writeRemoteView(String execId, String tenant, String account, Map<String, Object> view, String fingerprint)
    {
        if (redis == null) {
            return;
        }
        try {
            Map<String, Object> envelope = new LinkedHashMap<>();
            envelope.put("tenant", tenant);
            envelope.put("account", account);
            envelope.put("fingerprint", fingerprint);
            envelope.put("view", view);
            redis.setex(EXEC_KEY_PREFIX + execId, EXEC_REDIS_TTL_SEC, WorkspaceJson.write(envelope));
        }
        catch (RuntimeException e) {
            log.debug("Redis execution sync skipped for {}: {}", execId, e.getMessage());
        }
    }

    private JsonNode loadRemoteSession(String execId, String tenant, String account, boolean adminOfTenant)
    {
        if (redis == null) {
            throw WorkspaceApiException.notFound("找不到该执行记录或已过期清理");
        }
        String raw;
        try {
            raw = redis.get(EXEC_KEY_PREFIX + execId);
        }
        catch (RuntimeException e) {
            throw WorkspaceApiException.notFound("找不到该执行记录或已过期清理");
        }
        if (raw == null || raw.isBlank()) {
            throw WorkspaceApiException.notFound("找不到该执行记录或已过期清理");
        }
        JsonNode envelope = WorkspaceJson.tryParse(raw);
        if (envelope == null || !tenant.equals(envelope.path("tenant").asText(""))) {
            throw WorkspaceApiException.notFound("找不到该执行记录或已过期清理");
        }
        String ownerAccount = envelope.path("account").asText("");
        if (!adminOfTenant && !ownerAccount.equals(account)) {
            throw WorkspaceApiException.forbidden("FORBIDDEN", "无权查看其他成员的执行会话");
        }
        return envelope;
    }

    private static boolean isCacheableSql(String sql)
    {
        String stripped = sql.replaceAll("(?s)/\\*.*?\\*/", " ").replaceAll("--[^\\n]*", " ").trim().toUpperCase(Locale.ROOT);
        if (!stripped.startsWith("SELECT ") && !stripped.startsWith("SELECT\n") && !stripped.startsWith("WITH ")) {
            return false;
        }
        return !stripped.contains("NOW(") && !stripped.contains("CURRENT_TIMESTAMP")
                && !stripped.contains("RANDOM(") && !stripped.contains("UUID(");
    }

    private static String buildResultCacheKey(ExecutionSession session, int limit)
    {
        String raw = WorkspaceJson.write(List.of(session.tenant, session.account, session.cid == null ? "" : session.cid,
                session.catalog, session.schema, session.sql, session.readOnly, limit, session.fingerprint));
        try {
            return RESULT_CACHE_PREFIX + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8)));
        }
        catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private boolean tryServeFromResultCache(ExecutionSession session, String cacheKey)
    {
        try {
            String cached = redis.get(cacheKey);
            if (cached == null || cached.isBlank()) {
                return false;
            }
            JsonNode root = WorkspaceJson.tryParse(cached);
            if (root == null || !root.has("columns") || !root.has("rows")) {
                return false;
            }
            List<ColumnInfo> cols = parseColumns(root.get("columns"));
            List<List<Object>> rows = new ArrayList<>();
            ByteArrayOutputStream spillBuf = new ByteArrayOutputStream();
            for (JsonNode r : root.get("rows")) {
                List<Object> parsed = parseRow(r);
                rows.add(parsed);
                spillBuf.write(WorkspaceJson.write(parsed).getBytes(StandardCharsets.UTF_8));
                spillBuf.write('\n');
            }
            synchronized (session) {
                session.columns = cols;
                session.previewRows.addAll(rows);
                session.totalRows = root.path("rowCount").asLong(rows.size());
                session.truncated = root.path("truncated").asBoolean(false);
                session.cacheHit = true;
                session.status = "SUCCEEDED";
                session.finishedAt = Instant.now();
                session.bearerToken = null;
            }
            if (session.totalRows > 0 && spillBuf.size() > 0) {
                spillStorage.put(session.id, spillBuf.toByteArray());
                session.spillAvailable = true;
            }
            syncSessionToRedis(session);
            persistFinish(session);
            return true;
        }
        catch (Exception e) {
            log.debug("Result cache read skipped: {}", e.getMessage());
            return false;
        }
    }

    private void storeResultCache(String cacheKey, ExecutionSession session)
    {
        if (redis == null || resultCacheTtlSec <= 0) {
            return;
        }
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("columns", session.columns);
            payload.put("rows", session.previewRows);
            payload.put("rowCount", session.totalRows);
            payload.put("truncated", session.truncated);
            String json = WorkspaceJson.write(payload);
            if (json.length() <= MAX_RESULT_CACHE_BYTES) {
                redis.setex(cacheKey, resultCacheTtlSec, json);
            }
        }
        catch (RuntimeException e) {
            log.debug("Result cache write skipped: {}", e.getMessage());
        }
    }

    private void reapExpired()
    {
        long now = System.currentTimeMillis();
        long idleCutoff = now - idleTimeoutSec * 1000L;
        long doneCutoff = now - 30 * 60_000L;
        for (var entry : sessions.entrySet()) {
            ExecutionSession s = entry.getValue();
            if ("RUNNING".equals(s.status) && effectiveLastTouchedMs(s) < idleCutoff) {
                log.info("Cancelling idle running execution {} (tenant={}, account={})", s.id, s.tenant, s.account);
                String nextUri = s.activeNextUri;
                s.cancelled.set(true);
                sendCancelDelete(nextUri, s.bearerToken, s.clientIp);
                synchronized (s) {
                    if ("RUNNING".equals(s.status)) {
                        s.status = "FAILED";
                        s.finishedAt = Instant.now();
                        s.error = new ExecutionError("IDLE_TIMEOUT", "前端长时间未轮询，已自动取消查询并释放并发占位。", 0, 0, null, null, null, List.of(), 408);
                        s.activeNextUri = null;
                    }
                }
                syncSessionToRedis(s);
                persistFinish(s);
            }
            else if (!"RUNNING".equals(s.status) && s.lastTouchedMs < doneCutoff) {
                sessions.remove(entry.getKey());
                if (!hasActiveExportApproval(s.tenant, s.id)) {
                    spillStorage.delete(s.id);
                }
            }
        }
        metadataCache.cleanUp();
    }

    private boolean hasActiveExportApproval(String tenant, String statementId)
    {
        if (jdbi == null || tenant == null || statementId == null) {
            return false;
        }
        try {
            return jdbi.withHandle(h -> h.createQuery("""
                            SELECT EXISTS (
                                SELECT 1 FROM ws_approval
                                WHERE tenant = :t AND kind = 'DATA_EXPORT'
                                  AND status IN ('PENDING', 'APPROVED')
                                  AND (expires_at IS NULL OR expires_at > NOW())
                                  AND CAST(payload_json AS jsonb)->>'statementId' = :sid
                            )
                            """).bind("t", tenant).bind("sid", statementId).mapTo(Boolean.class).one());
        }
        catch (RuntimeException e) {
            // Fail safe: preserve spill file rather than deleting an export awaiting approval.
            log.debug("Active export approval lookup skipped for {}: {}", statementId, e.getMessage());
            return true;
        }
    }

    private Object getCached(String key)
    {
        return metadataCache.getIfPresent(key);
    }

    private void putCached(String key, Object value)
    {
        if (value != null) {
            metadataCache.put(key, value);
        }
    }

    private static List<ColumnInfo> parseColumns(JsonNode arr)
    {
        List<ColumnInfo> cols = new ArrayList<>();
        for (JsonNode c : arr) {
            cols.add(new ColumnInfo(c.path("name").asText(""), normalizeColumnType(c.path("type").asText("varchar"))));
        }
        return cols;
    }

    private static List<Object> parseRow(JsonNode arr)
    {
        List<Object> row = new ArrayList<>();
        if (arr != null && arr.isArray()) {
            for (JsonNode cell : arr) {
                if (cell.isNull()) {
                    row.add(null);
                }
                else if (cell.isIntegralNumber()) {
                    row.add(cell.longValue());
                }
                else if (cell.isFloatingPointNumber()) {
                    row.add(cell.doubleValue());
                }
                else if (cell.isBoolean()) {
                    row.add(cell.booleanValue());
                }
                else if (cell.isTextual()) {
                    row.add(cell.asText());
                }
                else {
                    row.add(cell.toString());
                }
            }
        }
        return row;
    }

    /**
     * Strips a single trailing semicolon (plus surrounding whitespace) so SQL editor statements like
     * {@code SELECT * FROM tpch.tiny.region LIMIT 100;} match Trino's {@code /v1/statement} wire format
     * without permitting multi-statement batching (any earlier {@code ;} stays intact and is rejected by the parser).
     */
    public static String stripTrailingSemicolon(String sql)
    {
        if (sql == null) {
            return "";
        }
        String trimmed = sql.trim();
        if (trimmed.endsWith(";")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1).trim();
        }
        return trimmed;
    }

    static String normalizeColumnType(String raw)
    {
        if (raw == null) {
            return "string";
        }
        String t = raw.toLowerCase(Locale.ROOT);
        if (t.startsWith("bigint") || t.startsWith("int64")) return "bigint";
        if (t.startsWith("int") || t.startsWith("smallint") || t.startsWith("tinyint")) return "int";
        if (t.startsWith("decimal") || t.startsWith("numeric")) return "decimal";
        if (t.startsWith("double") || t.startsWith("real") || t.startsWith("float")) return "double";
        if (t.startsWith("bool")) return "boolean";
        if (t.startsWith("timestamp") || t.startsWith("datetime")) return "timestamp";
        if (t.equals("date")) return "date";
        if (t.startsWith("array")) return "array";
        if (t.startsWith("map")) return "map";
        if (t.startsWith("row") || t.startsWith("struct")) return "struct";
        if (t.startsWith("varbinary") || t.startsWith("binary") || t.startsWith("blob")) return "binary";
        return "string";
    }

    public static String quoteTrinoIdent(String ident)
    {
        String safe = validateSafeIdent(ident, "identifier");
        return "\"" + safe.replace("\"", "\"\"") + "\"";
    }

    public static String validateSafeIdent(String raw, String field)
    {
        if (raw == null || raw.isBlank()) {
            throw WorkspaceApiException.badRequest("INVALID_" + field.toUpperCase(Locale.ROOT), field + " 不能为空");
        }
        String s = raw.trim();
        if (!s.matches("^[A-Za-z0-9_$-]{1,128}$")) {
            throw WorkspaceApiException.badRequest("INVALID_" + field.toUpperCase(Locale.ROOT), field + " 包含非法字符");
        }
        return s;
    }
}
