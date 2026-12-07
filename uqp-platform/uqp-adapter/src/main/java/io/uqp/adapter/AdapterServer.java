package io.uqp.adapter;

import com.auth0.jwt.interfaces.DecodedJWT;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;
import io.javalin.Javalin;
import io.javalin.compression.CompressionStrategy;
import io.javalin.config.JavalinConfig;
import io.javalin.http.Context;
import io.javalin.http.HandlerType;
import io.javalin.http.MethodNotAllowedResponse;
import io.javalin.http.NotFoundResponse;
import io.prometheus.metrics.core.datapoints.CounterDataPoint;
import io.trino.client.QueryDataJacksonModule;
import io.uqp.adapter.QueryEngineDriver.ColumnDef;
import io.uqp.adapter.QuerySession.Page;
import io.uqp.adapter.QuerySession.PageResult;
import io.uqp.adapter.QuerySession.State;
import org.eclipse.jetty.server.ForwardedRequestCustomizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Trino-protocol HTTP shell shared by {@code uqp-db-adapter} and {@code uqp-spark-adapter}, on Javalin with the
 * trino-client protocol objects: forward-JWT check, submit / page / heartbeat / cancel with the random nextUri slug,
 * per-datasource concurrency, result and run-time limits, idle cancel, draining and the COMPLETED audit record.
 */
public final class AdapterServer
{
    private static final Logger log = LoggerFactory.getLogger(AdapterServer.class);
    /**
     * Protocol JSON as Trino writes it: only annotated properties, absent values left out, rows through the
     * client's own QueryData serializer.
     */
    static final ObjectMapper JSON = JsonMapper.builder()
            .disable(MapperFeature.AUTO_DETECT_CREATORS, MapperFeature.AUTO_DETECT_FIELDS, MapperFeature.AUTO_DETECT_SETTERS,
                    MapperFeature.AUTO_DETECT_GETTERS, MapperFeature.AUTO_DETECT_IS_GETTERS)
            .defaultPropertyInclusion(JsonInclude.Value.construct(JsonInclude.Include.NON_ABSENT, JsonInclude.Include.ALWAYS))
            .addModule(new Jdk8Module())
            .addModule(new QueryDataJacksonModule())
            .build();
    private static final String JSON_CONTENT_TYPE = "application/json; charset=utf-8";
    private static final DateTimeFormatter QID_TIME = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.ROOT).withZone(ZoneOffset.UTC);
    private static final Pattern ORDINAL_PATTERN = Pattern.compile(".*-(\\d+)$");
    private static final Pattern PATH_PART = Pattern.compile("[A-Za-z0-9_]{1,128}");
    private static final Pattern TOKEN = Pattern.compile("\\d{1,18}");
    private static final Pattern PAGE_SLUG = Pattern.compile("x[0-9a-f]{32}");
    private static final Pattern CID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final Pattern PLAIN_SECONDS = Pattern.compile("\\d+(?:\\.\\d+)?");
    static final String GROUP_SLUG = "[a-z0-9]{1,32}";
    static final Pattern OWNER_QUERY_ID = Pattern.compile("[0-9]{8}_[0-9]{6}_[0-9]{5}_uqpa([a-f0-9]{32})[a-f0-9]{32}z(" + GROUP_SLUG + ")z");
    private static final String STATEMENT = "/v1/statement";
    private static final String EXECUTING_ROUTE = TrinoResultPages.EXECUTING_PATH + "{queryId}/{slug}/{token}";
    /** Answered to GET without the gateway's forward JWT. */
    private static final Set<String> OPEN_PATHS = Set.of("/livez", "/readyz", "/v1/info");
    private static final String FORWARD_JWT = "uqp.forwardJwt";
    private static final SecureRandom RANDOM = new SecureRandom();
    /** LLD §4.3: errorMessage is at most 2 KB. */
    private static final int ERROR_MESSAGE_MAX_BYTES = 2048;
    private static final String RESULT_CACHE_FULL = "该执行实例的结果缓存已满，请稍后重试";

    /** LLD §5.1: an adapter page is at most about 1 MB of JSON. */
    static final int PAGE_MAX_BYTES = 1 << 20;
    static final int REQUEST_HEADER_MAX_BYTES = 380 << 10;
    /** Long-poll of a running query, as Trino does. */
    static final long POLL_WAIT_MS = 1_000L;
    /** LLD §5.3: the submit response waits min(uqp_sync_wait_ms, 200 ms) for a small result. */
    static final long MAX_SYNC_WAIT_MS = 200L;
    private static final long HOUSEKEEPING_INTERVAL_MS = 5_000L;
    /**
     * While the engine work still runs after the shell stopped a query, the cancel is sent again: first after
     * 5 s, then every minute. A JDBC cancel that lands just before the statement starts is otherwise lost.
     */
    static final long FIRST_RECANCEL_MS = 5_000L;
    static final long LATER_RECANCEL_MS = 60_000L;
    static final int DEFAULT_SPARK_RUN_TIME_SEC = 3 * 3600;
    static final int DEFAULT_DB_RUN_TIME_SEC = 60;
    static final long DEFAULT_RETENTION_MS = 15_000L;
    /** Safety caps for database queries whose request carries no guard rule. */
    static final long DEFAULT_DB_MAX_ROWS = 50_000L;
    static final long DEFAULT_DB_MAX_BYTES = 50L << 20;

    record Settings(
            String groupSlug,
            int podOrdinal,
            String adapterGroup,
            String instance,
            String usage,
            String kind,
            int maxConcurrency,
            long admissionWaitMs,
            long idleTimeoutMs,
            long drainTimeoutMs,
            long retentionMs,
            long resultCacheMaxBytes,
            long preDrainGraceMs)
    {
        Settings
        {
            if (resultCacheMaxBytes <= 0) {
                throw new IllegalArgumentException("UQP_RESULT_CACHE_MAX_BYTES must be positive");
            }
            if (preDrainGraceMs < 0) {
                throw new IllegalArgumentException("UQP_PRE_DRAIN_GRACE_SEC must not be negative");
            }
        }

        Settings(
                String groupSlug,
                int podOrdinal,
                String adapterGroup,
                String instance,
                String usage,
                String kind,
                int maxConcurrency,
                long admissionWaitMs,
                long idleTimeoutMs,
                long drainTimeoutMs,
                long retentionMs,
                long resultCacheMaxBytes)
        {
            this(groupSlug, podOrdinal, adapterGroup, instance, usage, kind, maxConcurrency, admissionWaitMs,
                    idleTimeoutMs, drainTimeoutMs, retentionMs, resultCacheMaxBytes, 0L);
        }

        boolean serving()
        {
            return "serving".equals(usage);
        }
    }

    private final Settings settings;
    private final QueryEngineDriver driver;
    private final Function<String, ConnectionCache.ConnectionSpec> connections;
    private final GatewayKeyStore gatewayKeys;
    private final AuditPublisher audit;
    private final String bootId = randomHex();
    private final ConcurrencyLimiter limiter;
    private final AdapterMetrics metrics;
    private final AtomicBoolean unready = new AtomicBoolean();
    private final AtomicBoolean draining = new AtomicBoolean();
    private final Object admissionGate = new Object();
    private final AtomicLong seq = new AtomicLong(1);
    private final AtomicLong cachedResultBytes = new AtomicLong();
    private final ConcurrentHashMap<String, QuerySession> sessions = new ConcurrentHashMap<>();
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledExecutorService housekeeping = Executors.newScheduledThreadPool(2, r -> {
        Thread t = new Thread(r, "uqp-adapter-housekeeping");
        t.setDaemon(true);
        return t;
    });

    AdapterServer(
            Settings settings,
            QueryEngineDriver driver,
            Function<String, ConnectionCache.ConnectionSpec> connections,
            GatewayKeyStore gatewayKeys,
            AuditPublisher audit)
    {
        if (!settings.groupSlug().matches(GROUP_SLUG)) {
            throw new IllegalArgumentException("UQP_GROUP_SLUG must be 1 to 32 lowercase ASCII letters or digits");
        }
        this.settings = settings;
        this.driver = driver;
        this.connections = connections;
        this.gatewayKeys = gatewayKeys;
        this.audit = audit;
        this.limiter = new ConcurrencyLimiter(settings.maxConcurrency());
        this.metrics = new AdapterMetrics(cachedResultBytes::get, settings.resultCacheMaxBytes(), audit::dropped,
                audit::receiptFailures, () -> unready.get() || draining.get());
    }

    public static void main(String[] args)
            throws Exception
    {
        String kind = env("UQP_ADAPTER_KIND", "DB").toUpperCase(Locale.ENGLISH);
        String usage = env("UQP_ADAPTER_USAGE", "analytic").toLowerCase(Locale.ENGLISH);
        String groupSlug = env("UQP_GROUP_SLUG", "dbag1");
        String podName = env("POD_NAME", "uqp-adapter-0");
        int maxConcurrency = Integer.parseInt(env("UQP_MAX_CONCURRENCY", "16"));
        int port = Integer.parseInt(env("UQP_ADAPTER_PORT", "8080"));
        int metricsPort = Integer.parseInt(env("UQP_METRICS_PORT", "8090"));
        boolean serving = "serving".equals(usage);
        boolean spark = "SPARK".equals(kind);
        Settings settings = new Settings(
                groupSlug,
                parseOrdinal(podName),
                env("UQP_ADAPTER_GROUP", groupSlug),
                podName,
                usage,
                kind,
                maxConcurrency,
                // LLD §5.3: wait at most 5 s (analytic) or 0.1 s (serving) for a free slot
                longEnv("UQP_ADMISSION_WAIT_MS", serving ? 100 : 5_000),
                // LLD §5.3: cancel after 5 minutes without paging or heartbeat
                longEnv("UQP_IDLE_TIMEOUT_SEC", 300) * 1_000,
                // LLD §5.3: drain_timeout_sec, 1800 s for spark-adapter and 120 s for db-adapter
                longEnv("UQP_DRAIN_TIMEOUT_SEC", spark ? 1_800 : 120) * 1_000,
                Math.max(0L, longEnv("UQP_SESSION_RETENTION_MS", DEFAULT_RETENTION_MS)),
                Long.parseLong(env("UQP_RESULT_CACHE_MAX_BYTES", Long.toString(Runtime.getRuntime().maxMemory() / 8))),
                longEnv("UQP_PRE_DRAIN_GRACE_SEC", 10) * 1_000);

        QueryEngineDriver driver;
        Function<String, ConnectionCache.ConnectionSpec> connections;
        ConnectionCache connectionCache = null;
        if (spark) {
            // LLD §5.4: the pool's own Spark Connect server with the shared token; no console credentials
            String url = env("UQP_SPARK_CONNECT_URL", "sc://uqp-spark-connect.uqp.svc.cluster.local:15002");
            String caFile = env("UQP_SPARK_CA_FILE", "");
            driver = new SparkConnectDriver(
                    url,
                    secretFile(Path.of(env("UQP_SCS_TOKEN_FILE", "/etc/uqp/scs-token/token")), "Spark Connect token"),
                    longEnv("UQP_ARROW_MEMORY_MB", 128) << 20,
                    caFile.isBlank() ? null : Path.of(caFile),
                    maxConcurrency);
            connections = cid -> new ConnectionCache.ConnectionSpec(cid, usage, "SPARK", "", url, "", "", 0);
        }
        else {
            // LLD §5.5: credentials per (cid, usage) from the console over HTTPS, with this adapter's internal token
            String consoleUrl = env("UQP_CONSOLE_URL", "https://uqp-console.uqp.svc.cluster.local:8443");
            JdbcQueryDriver jdbcDriver = new JdbcQueryDriver(serving, maxConcurrency, Boolean.parseBoolean(env("UQP_JDBC_RESOURCE_TRACE_ENABLED", "false")));
            connectionCache = new ConnectionCache(
                    consoleUrl,
                    usage,
                    secretFile(Path.of(env("UQP_INTERNAL_API_TOKEN_FILE", "/etc/uqp/internal-api/token")), "internal API token"),
                    ConnectionCache.httpClient(consoleUrl, Path.of(env("UQP_CA_CERT_FILE", "/etc/uqp/ca/ca.crt"))),
                    Duration.ofSeconds(longEnv("UQP_CONN_REFRESH_SEC", 60)),
                    settings.adapterGroup(),
                    jdbcDriver::evict);
            driver = jdbcDriver;
            connections = connectionCache::getOrFetch;
        }

        Path keysDir = Path.of(env("UQP_GATEWAY_KEYS_DIR", "/etc/uqp/gateway-keys"));
        GatewayKeyStore gatewayKeys = new GatewayKeyStore(keysDir);
        if (gatewayKeys.reload() == 0) {
            throw new IllegalStateException("No gateway forward-JWT public key (<kid>.pem) in " + keysDir);
        }
        AuditPublisher audit = AuditPublisher.kafka(env("UQP_KAFKA_BOOTSTRAP_SERVERS", ""), env("UQP_AUDIT_TOPIC", "uqp-audit-adapter"),
                env("UQP_KAFKA_CLIENT_CONFIG_FILE", ""));

        AdapterServer adapter = new AdapterServer(settings, driver, connections, gatewayKeys, audit);
        Javalin http;
        try {
            adapter.startHousekeeping();
            adapter.startMetrics(metricsPort);
            http = adapter.httpServer(config -> {}).start(port);
        }
        catch (IOException | RuntimeException e) {
            adapter.close();
            if (connectionCache != null) {
                connectionCache.close();
            }
            throw e;
        }
        log.info("uqp-adapter started kind={} usage={} group={} slug={} instance={} port={} metricsPort={} maxConcurrency={} admissionWaitMs={} idleTimeoutMs={} preDrainGraceMs={} drainTimeoutMs={}",
                kind, usage, settings.adapterGroup(), groupSlug, podName, port, metricsPort, maxConcurrency,
                settings.admissionWaitMs(), settings.idleTimeoutMs(), settings.preDrainGraceMs(), settings.drainTimeoutMs());

        ConnectionCache cacheToClose = connectionCache;
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            adapter.drain();
            http.stop();
            adapter.close();
            if (cacheToClose != null) {
                cacheToClose.close();
            }
        }, "uqp-adapter-shutdown"));
    }

    void startHousekeeping()
    {
        housekeeping.scheduleWithFixedDelay(() -> {
            try {
                reap(System.currentTimeMillis());
            }
            catch (RuntimeException e) {
                log.warn("Session reaper failed", e);
            }
        }, HOUSEKEEPING_INTERVAL_MS, HOUSEKEEPING_INTERVAL_MS, TimeUnit.MILLISECONDS);
        housekeeping.scheduleWithFixedDelay(gatewayKeys::reload, 60, 60, TimeUnit.SECONDS);
    }

    int startMetrics(int port)
            throws IOException
    {
        return metrics.start(port);
    }

    /**
     * The HTTP endpoints, plain HTTP. Jetty applies the gateway's X-Forwarded-* headers, so the request URL is the
     * gateway address the client used, and nextUri and infoUri are resolved against it.
     *
     * @param customizer further settings (tests add a TLS connector)
     */
    Javalin httpServer(Consumer<JavalinConfig> customizer)
    {
        return Javalin.create(config -> {
            config.startup.showJavalinBanner = false;
            config.concurrency.useVirtualThreads = true;
            // the gateway reads nextUri from the first 4 KB of the body as sent
            config.http.compressionStrategy = CompressionStrategy.NONE;
            config.http.prefer405over404 = true;
            // the gateway caps request bodies (proxyRequest.requestSize); no second, smaller cap here
            config.http.maxRequestSize = Long.MAX_VALUE;
            config.jetty.modifyHttpConfiguration(http -> {
                http.addCustomizer(new ForwardedRequestCustomizer());
                // X-Uqp-Params carries a query's parameters; the JDK server this replaced took 380 KiB of headers
                http.setRequestHeaderSize(REQUEST_HEADER_MAX_BYTES);
            });

            config.routes.get("/livez", this::livez);
            config.routes.get("/readyz", this::readyz);
            config.routes.get("/v1/info", this::info);
            config.routes.before(this::requireForwardJwt);
            config.routes.post(STATEMENT, this::submit);
            // the nextUri of a query: GET pages, HEAD heartbeats, DELETE cancels
            config.routes.get(EXECUTING_ROUTE, this::page);
            config.routes.head(EXECUTING_ROUTE, this::heartbeat);
            config.routes.delete(EXECUTING_ROUTE, this::cancel);
            config.routes.post("/internal/v1/queries/{queryId}/cancel", this::adminCancel);

            config.routes.exception(NotFoundResponse.class, (e, ctx) -> {
                // a malformed nextUri is an unknown query to the caller
                if (ctx.path().startsWith(TrinoResultPages.EXECUTING_PATH)) {
                    sendErrorQuietly(ctx, 404, "QUERY_NOT_FOUND", "查询不存在或已结束");
                }
                else {
                    sendErrorQuietly(ctx, 404, "NOT_FOUND", "路径不存在");
                }
            });
            config.routes.exception(MethodNotAllowedResponse.class, (e, ctx) -> sendErrorQuietly(ctx, 405, "METHOD_NOT_ALLOWED", "不支持该请求方法"));
            // only while the adapter stops; the request thread ends with this answer
            config.routes.exception(InterruptedException.class, (e, ctx) -> sendErrorQuietly(ctx, 503, "INTERRUPTED", "执行实例正在停止"));
            config.routes.exception(Exception.class, (e, ctx) -> {
                log.error("Adapter error handling {} {}", ctx.method(), ctx.path(), e);
                sendErrorQuietly(ctx, 500, "INTERNAL_ERROR", messageOf(e));
            });
            customizer.accept(config);
        });
    }

    private void livez(Context ctx)
            throws IOException
    {
        sendJson(ctx, 200, probe("ok"));
    }

    private void readyz(Context ctx)
            throws IOException
    {
        boolean stopping = unready.get() || draining.get();
        Map<String, Object> status = probe(stopping ? "draining" : "ready");
        status.put("droppedAuditRecords", audit.dropped());
        status.put("cachedResultBytes", cachedResultBytes.get());
        status.put("resultCacheMaxBytes", settings.resultCacheMaxBytes());
        status.put("activeQueries", sessions.size());
        sendJson(ctx, stopping ? 503 : 200, status);
    }

    private Map<String, Object> probe(String status)
    {
        return new LinkedHashMap<>(Map.of("status", status, "group", settings.adapterGroup(), "slug", settings.groupSlug(),
                "bootId", bootId, "ordinal", settings.podOrdinal(), "usage", settings.usage(), "kind", settings.kind()));
    }

    private void info(Context ctx)
            throws IOException
    {
        sendJson(ctx, 200, Map.of(
                "nodeVersion", Map.of("version", "uqp-adapter-1.0"),
                "environment", "uqp_" + settings.usage(),
                "coordinator", true,
                "starting", false));
    }

    /** Every call except a GET of the open paths needs a valid gateway forward JWT. */
    private void requireForwardJwt(Context ctx)
            throws IOException
    {
        if (HandlerType.GET.equals(ctx.method()) && OPEN_PATHS.contains(ctx.path())) {
            return;
        }
        DecodedJWT jwt = gatewayKeys.verify(bearerToken(ctx.header("Authorization")));
        if (jwt == null) {
            sendError(ctx, 401, "UNAUTHORIZED", "缺少网关转发凭证，或凭证无效");
            ctx.skipRemainingHandlers();
            return;
        }
        ctx.attribute(FORWARD_JWT, jwt);
    }

    private void submit(Context ctx)
            throws IOException, InterruptedException
    {
        long arrivedMs = System.currentTimeMillis();
        if (draining.get()) {
            sendError(ctx, 503, "ADAPTER_DRAINING", "该执行实例正在下线，请重新提交查询");
            return;
        }
        String sql = new String(ctx.bodyAsBytes(), StandardCharsets.UTF_8).trim();
        if (sql.isEmpty()) {
            sendError(ctx, 400, "EMPTY_SQL", "SQL 为空");
            return;
        }
        Map<String, String> tags = parseKvList(headerValues(ctx, "X-Trino-Client-Tags"), false);
        Map<String, String> props = parseKvList(headerValues(ctx, "X-Trino-Session"), true);
        String catalog = blankToNull(ctx.header("X-Trino-Catalog"));
        String schema = blankToNull(ctx.header("X-Trino-Schema"));
        String cid = firstNonBlank(ctx.header("X-Uqp-Data-Source"), tags.get("uqp.ds"), stripCatalogPrefix(catalog));
        if (!CID.matcher(cid).matches()) {
            sendError(ctx, 400, "MISSING_CID", "缺少数据源编号 cid，或格式不对");
            return;
        }
        // validate everything before taking a concurrency slot
        List<Object> params;
        try {
            params = decodeParams(ctx.header("X-Uqp-Params"));
        }
        catch (IllegalArgumentException | IOException e) {
            sendError(ctx, 400, "INVALID_PARAMS", "查询参数格式不对：X-Uqp-Params 须为 JSON 数组的 Base64 编码");
            return;
        }
        if (resultCacheFull()) {
            sendFull(ctx, RESULT_CACHE_FULL, metrics.cacheRejections);
            return;
        }
        ConnectionCache.ConnectionSpec spec;
        try {
            spec = connections.apply(cid);
        }
        catch (RuntimeException e) {
            sendError(ctx, 503, "DATASOURCE_UNAVAILABLE", messageOf(e));
            return;
        }

        int cidCap = (int) Math.min(Integer.MAX_VALUE, parseLong(props.get("uqp_max_concurrency_per_instance"), settings.maxConcurrency()));
        ConcurrencyLimiter.Permit permit = limiter.tryAcquire(cid, cidCap, settings.admissionWaitMs());
        if (permit == null) {
            sendFull(ctx, "数据源 " + cid + " 的并发已满，请稍后重试", metrics.concurrencyRejections);
            return;
        }
        QuerySession session;
        // Existing queries may have filled the cache while this request waited for a slot.
        if (resultCacheFull()) {
            permit.release();
            sendFull(ctx, RESULT_CACHE_FULL, metrics.cacheRejections);
            return;
        }
        try {
            String queryId = newQueryId();
            // the admission wait can span a credential refresh; a stale spec would move the pool back to old credentials
            spec = latestSpec(cid, spec);
            boolean readOnly = settings.serving() || "true".equalsIgnoreCase(ctx.header("X-Uqp-Read-Only"));
            session = start(queryId, ctx.attribute(FORWARD_JWT), readOnly, sql, cid, catalog, schema, params, tags, props, spec, permit, arrivedMs);
        }
        catch (RuntimeException e) {
            permit.release();
            throw e;
        }
        if (session == null) {
            permit.release();
            sendError(ctx, 503, "ADAPTER_DRAINING", "该执行实例正在下线，请重新提交查询");
            return;
        }
        long syncWaitMs = Math.min(Math.max(0, parseLong(props.get("uqp_sync_wait_ms"), 200)), MAX_SYNC_WAIT_MS);
        Page first = session.page(0, syncWaitMs).page();
        if (first.terminal()) {
            // The whole result fits in the submit response (no nextUri). Free cached page bytes now,
            // and keep the session in the map only while the driver is still running so reap can retry cancel.
            session.close(System.currentTimeMillis());
            if (!session.isDriverRunning()) {
                removeSession(session);
            }
            else {
                session.removeWhenDriverFinishes();
                if (!session.isDriverRunning()) {
                    removeSession(session);
                }
            }
        }
        sendResults(ctx, session, first);
    }

    private boolean resultCacheFull()
    {
        if (cachedResultBytes.get() < settings.resultCacheMaxBytes()) {
            return false;
        }
        evictClosedLastPages();
        return cachedResultBytes.get() >= settings.resultCacheMaxBytes();
    }

    private void evictClosedLastPages()
    {
        for (QuerySession s : sessions.values()) {
            s.evictLastPageIfClosed();
        }
    }

    private void sendFull(Context ctx, String message, CounterDataPoint rejections)
            throws IOException
    {
        rejections.inc();
        // LLD §4.1: Retry-After 5 on the analytic entry, 1 on the serving entry
        ctx.header("Retry-After", settings.serving() ? "1" : "5");
        sendError(ctx, 429, "ADAPTER_FULL", message);
    }

    private void removeSession(QuerySession session)
    {
        if (sessions.remove(session.queryId, session)) {
            session.detachFromCache();
        }
    }

    private QuerySession start(
            String queryId,
            DecodedJWT jwt,
            boolean readOnly,
            String sql,
            String cid,
            String catalog,
            String schema,
            List<Object> params,
            Map<String, String> tags,
            Map<String, String> props,
            ConnectionCache.ConnectionSpec spec,
            ConcurrencyLimiter.Permit permit,
            long arrivedMs)
    {
        String user = firstNonBlank(jwt.getSubject(), "unknown");
        String workload = tags.getOrDefault("uqp.wl", settings.serving() ? "SERVING" : "ADHOC");
        boolean spark = "SPARK".equals(settings.kind());
        // HLD §6.2 / §6.4: Spark runs up to 3 hours; database queries default to 60 s unless the guard rule says otherwise
        int maxRunTimeSec = parseDurationSec(props.get("query_max_run_time"), spark ? DEFAULT_SPARK_RUN_TIME_SEC : DEFAULT_DB_RUN_TIME_SEC);
        // HLD §5.2: row and byte caps are database guard rules; Spark gets them only when the request carries them
        long maxRows = resultCap(props.get("uqp_max_result_rows"), spark ? 0 : DEFAULT_DB_MAX_ROWS);
        long maxBytes = resultCap(props.get("uqp_max_result_bytes"), spark ? 0 : DEFAULT_DB_MAX_BYTES);

        CompletableFuture<Void> auditHandedOff = new CompletableFuture<>();
        QuerySession session = new QuerySession(
                queryId,
                newSlug(),
                // the meter charges a resource group only when the analytic gateway named one (uqp.rg)
                new QuerySession.QueryInfo(cid, user, blankToNull(tags.get("uqp.tenant")), blankToNull(tags.get("uqp.rg")), workload, spec.engine(),
                        blankToNull(tags.get("uqp.pool")), catalog, schema, sql),
                new QuerySession.Limits(maxRows, maxBytes, maxRunTimeSec * 1_000L),
                arrivedMs,
                System.currentTimeMillis() - arrivedMs,
                PAGE_MAX_BYTES,
                PAGE_MAX_BYTES,
                cachedResultBytes,
                s -> {
                    boolean handedOff = false;
                    try {
                        audit.publishAsync(queryId, completedRecord(s), workers, auditHandedOff);
                        handedOff = true;
                    }
                    catch (Throwable t) {
                        log.warn("Failed to hand off terminal audit record for query {}", queryId, t);
                    }
                    finally {
                        if (!handedOff) {
                            auditHandedOff.complete(null);
                        }
                    }
                });
        QueryEngineDriver.ExecutionRequest request = new QueryEngineDriver.ExecutionRequest(
                queryId, cid, catalog, schema, sql, params, user, workload, readOnly, maxRunTimeSec, maxRows);
        // Credential refresh may overlap a drain. Publish the session and start its worker
        // together before the drainer inspects sessions, or return without executing the SQL.
        synchronized (admissionGate) {
            if (draining.get()) {
                return null;
            }
            if (sessions.putIfAbsent(queryId, session) != null) {
                throw new IllegalStateException("重复的查询编号");
            }
            try {
                workers.execute(() -> runQuery(session, request, spec, permit, auditHandedOff));
            }
            catch (RejectedExecutionException e) {
                removeSession(session);
                throw new IllegalStateException("执行实例正在停止", e);
            }
        }
        return session;
    }

    private ConnectionCache.ConnectionSpec latestSpec(String cid, ConnectionCache.ConnectionSpec fallback)
    {
        try {
            return connections.apply(cid);
        }
        catch (RuntimeException e) {
            return fallback;
        }
    }

    private void runQuery(QuerySession session, QueryEngineDriver.ExecutionRequest request, ConnectionCache.ConnectionSpec spec,
            ConcurrencyLimiter.Permit permit, CompletableFuture<Void> auditHandedOff)
    {
        try {
            metrics.running.inc();
            try {
                driver.execute(request, spec, new SessionSink(session));
            }
            finally {
                metrics.running.dec();
            }
        }
        catch (Throwable t) {
            log.warn("Engine driver failed for query {}", session.queryId, t);
            session.fail("ADAPTER_ERROR", messageOf(t));
        }
        finally {
            try {
                // no-op unless the driver returned without an outcome
                session.fail("ADAPTER_ERROR", "执行引擎没有返回结果");
            }
            catch (Throwable t) {
                log.warn("Failed to finalize query {}", session.queryId, t);
                auditHandedOff.complete(null);
            }
            finally {
                session.driverFinished();
                if (session.shouldRemoveAfterDriver()) {
                    removeSession(session);
                }
                // One permit covers both the engine call and one producer.send, including a wait for Kafka buffer space.
                auditHandedOff.thenRun(permit::release);
            }
        }
    }

    /**
     * A valid page path for another boot in this group is gone. Locally absent sessions, wrong slugs and
     * malformed paths all return the same 404.
     */
    private QuerySession executingSession(Context ctx)
            throws IOException
    {
        String queryId = ctx.pathParam("queryId");
        String slug = ctx.pathParam("slug");
        boolean validPage = PAGE_SLUG.matcher(slug).matches() && TOKEN.matcher(ctx.pathParam("token")).matches();
        Matcher owner = OWNER_QUERY_ID.matcher(queryId);
        if (validPage && owner.matches() && owner.group(2).equals(settings.groupSlug()) && !owner.group(1).equals(bootId)) {
            sendError(ctx, 410, "ADAPTER_OWNER_GONE", "此查询所属的执行实例已更换");
            return null;
        }
        QuerySession session = validPage && PATH_PART.matcher(queryId).matches()
                ? sessions.get(queryId)
                : null;
        if (session == null || !session.slugMatches(slug)) {
            sendError(ctx, 404, "QUERY_NOT_FOUND", "查询不存在或已结束");
            return null;
        }
        return session;
    }

    private void page(Context ctx)
            throws IOException, InterruptedException
    {
        QuerySession session = executingSession(ctx);
        if (session == null) {
            return;
        }
        long token = Long.parseLong(ctx.pathParam("token"));
        PageResult result = session.page(token, POLL_WAIT_MS);
        switch (result.status()) {
            case OK -> sendResults(ctx, session, result.page());
            case GONE -> sendError(ctx, 410, "PAGE_GONE", "第 " + token + " 页已过期，不能再取");
            case NOT_FOUND -> sendError(ctx, 404, "QUERY_NOT_FOUND", "页号 " + token + " 不存在");
        }
    }

    /** Client heartbeat: 200 without a body. */
    private void heartbeat(Context ctx)
            throws IOException
    {
        QuerySession session = executingSession(ctx);
        if (session != null) {
            session.touch();
            ctx.status(200);
        }
    }

    private void cancel(Context ctx)
            throws IOException
    {
        QuerySession session = executingSession(ctx);
        if (session == null) {
            return;
        }
        long now = System.currentTimeMillis();
        if (session.terminate("USER_CANCELED", "查询已被取消")) {
            cancelEngineWork(session, now);
        }
        session.close(now);
        ctx.status(204);
    }

    private void adminCancel(Context ctx)
            throws IOException
    {
        DecodedJWT jwt = ctx.attribute(FORWARD_JWT);
        if (jwt == null || !"uqp-gateway".equals(jwt.getSubject())) {
            sendError(ctx, 403, "FORBIDDEN", "只有分析网关转发凭据可以强制终止查询");
            return;
        }
        String queryId = ctx.pathParam("queryId");
        QuerySession session = sessions.get(queryId);
        if (session == null) {
            sendJson(ctx, 200, Map.of("canceled", false, "queryId", queryId, "reason", "NOT_FOUND"));
            return;
        }
        long now = System.currentTimeMillis();
        boolean terminated = session.terminate("ADMIN_CANCELED", "查询已被平台管理员终止");
        if (terminated) {
            cancelEngineWork(session, now);
        }
        session.close(now);
        sendJson(ctx, 200, Map.of("canceled", true, "queryId", queryId, "terminated", terminated));
    }

    /** Cancels engine work in the background so the caller never waits on the database or Spark. */
    private void cancelEngineWork(QuerySession session, long nowMs)
    {
        session.cancelSent(nowMs);
        String queryId = session.queryId;
        try {
            workers.execute(() -> cancelDriverQuietly(queryId));
        }
        catch (RejectedExecutionException e) {
            cancelDriverQuietly(queryId);
        }
    }

    private void cancelDriverQuietly(String queryId)
    {
        try {
            driver.cancel(queryId);
        }
        catch (RuntimeException e) {
            log.warn("Engine cancel of {} failed: {}", queryId, e.toString());
        }
    }

    /** Run-time limit, idle cancel, cancel retries and removal of sessions the client is done with. */
    void reap(long nowMs)
    {
        for (QuerySession s : sessions.values()) {
            if (s.isDriverRunning()) {
                if (nowMs > s.deadlineMs() && s.fail("EXCEEDED_TIME_LIMIT", "查询超过最长运行时间 " + s.maxRunTimeMs() / 1000 + " 秒，已取消")) {
                    cancelEngineWork(s, nowMs);
                }
                else if (s.cancelsSent() > 0 && nowMs - s.cancelSentAtMs() >= (s.cancelsSent() == 1 ? FIRST_RECANCEL_MS : LATER_RECANCEL_MS)) {
                    log.info("Engine work of query {} still runs {} ms after the cancel; sending it again", s.queryId, nowMs - s.cancelSentAtMs());
                    cancelEngineWork(s, nowMs);
                }
            }
            if (s.closedAtMs() == 0 && nowMs - s.lastAccessedMs() > settings.idleTimeoutMs()) {
                log.info("Query {} abandoned: no paging or heartbeat for {} ms", s.queryId, nowMs - s.lastAccessedMs());
                if (s.terminate("ABANDONED_QUERY", "客户端 " + settings.idleTimeoutMs() / 1000 + " 秒没有取结果或发心跳，查询已取消")) {
                    cancelEngineWork(s, nowMs);
                }
                s.close(nowMs);
            }
            // kept while the engine work still runs, so a lost cancel is sent again
            if (s.closedAtMs() != 0 && nowMs - s.closedAtMs() > settings.retentionMs() && !s.isDriverRunning()) {
                removeSession(s);
            }
        }
    }

    /** Flips /readyz to 503, waits through the pre-drain grace window, stops admission, drains running queries, then fails the rest. */
    void drain()
    {
        unready.set(true);
        if (settings.preDrainGraceMs() > 0) {
            log.info("Pre-drain grace: /readyz answers 503; keeping submit open for {} ms so gateways stop selecting this instance",
                    settings.preDrainGraceMs());
            try {
                Thread.sleep(settings.preDrainGraceMs());
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        synchronized (admissionGate) {
            draining.set(true);
        }
        long deadline = System.currentTimeMillis() + settings.drainTimeoutMs();
        log.info("Draining: /readyz answers 503; refusing new submits and waiting up to {} ms for running queries", settings.drainTimeoutMs());
        while (sessions.values().stream().anyMatch(QuerySession::needsDrainWait)) {
            long left = deadline - System.currentTimeMillis();
            if (left <= 0) {
                break;
            }
            try {
                Thread.sleep(Math.min(500, left));
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        int stopped = 0;
        long now = System.currentTimeMillis();
        for (QuerySession s : sessions.values()) {
            // in parallel: one slow engine cancel must not use up the termination grace period
            if (s.terminate("INSTANCE_STOPPING", "执行实例正在停止，查询已取消，请重新提交")) {
                cancelEngineWork(s, now);
                stopped++;
            }
        }
        log.info("Drain finished; {} queries canceled with INSTANCE_STOPPING", stopped);
    }

    void close()
    {
        housekeeping.shutdownNow();
        // normally drain() has done this already
        long now = System.currentTimeMillis();
        for (QuerySession s : sessions.values()) {
            if (s.terminate("INSTANCE_STOPPING", "执行实例正在停止，查询已取消，请重新提交")) {
                cancelEngineWork(s, now);
            }
            removeSession(s);
        }
        // queued cancels still run; then wait briefly for the engine work to return
        workers.shutdown();
        try {
            workers.awaitTermination(5, TimeUnit.SECONDS);
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        metrics.close();
        // Flush buffered records; closing also wakes send calls still waiting for Kafka metadata or buffer space.
        audit.close(5_000);
        driver.close();
    }

    // visible for tests
    QuerySession session(String queryId)
    {
        return sessions.get(queryId);
    }

    int inFlight()
    {
        return limiter.inFlight();
    }

    private static void sendResults(Context ctx, QuerySession session, Page page)
            throws IOException
    {
        sendJson(ctx, 200, TrinoResultPages.results(URI.create(ctx.url()), session, page, System.currentTimeMillis()));
    }

    /**
     * LLD §4.3 COMPLETED record, one per query, sent when the query reaches its terminal state (finished, failed,
     * canceled, abandoned or stopped by a drain). uqp-usage-meter charges Spark usageMs, submit to terminal state.
     */
    Map<String, Object> completedRecord(QuerySession s)
    {
        long end = s.endTimeMs() > 0 ? s.endTimeMs() : System.currentTimeMillis();
        long elapsed = Math.max(0L, end - s.createdAtMs);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("recordType", "COMPLETED");
        r.put("recordId", UUID.randomUUID().toString());
        r.put("recordTime", System.currentTimeMillis());
        r.put("queryId", s.queryId);
        r.put("adapterGroup", settings.adapterGroup());
        r.put("adapterInstance", settings.instance());
        r.put("usage", settings.usage());
        r.put("account", s.info.user());
        r.put("tenant", s.info.tenant());
        // absent unless the analytic gateway tagged the query (uqp.rg); never a made-up group
        r.put("resourceGroup", s.info.resourceGroup());
        r.put("sparkPool", s.info.sparkPool());
        r.put("workload", s.info.workload());
        r.put("cid", s.info.cid());
        r.put("engine", s.info.engine());
        r.put("catalog", s.info.catalog());
        r.put("schema", s.info.schema());
        r.put("sql", s.info.sql());
        r.put("state", s.state().name());
        r.put("errorName", s.errorName());
        r.put("errorMessage", truncateUtf8(s.errorMessage(), ERROR_MESSAGE_MAX_BYTES));
        r.put("createTime", s.createdAtMs);
        r.put("endTime", end);
        r.put("elapsedMs", elapsed);
        r.put("queuedMs", s.queuedMs);
        r.put("usageMs", "SPARK".equals(settings.kind()) ? elapsed : null);
        r.put("rows", s.rowCount());
        r.put("bytes", s.totalBytes());
        if (s.backendQueryId() != null) {
            r.put("backendQueryId", s.backendQueryId());
        }
        if (s.jdbcTraceId() != null) {
            r.put("jdbcTraceId", s.jdbcTraceId());
        }
        QueryEngineDriver.SparkScanMetrics scan = s.sparkScanMetrics();
        if (scan != null) {
            r.put("sparkScanOutputRows", scan.scanOutputRows());
            r.put("sparkScanFileBytes", scan.scanFileBytes());
            r.put("sparkObservedStageInputBytes", scan.observedStageInputBytes());
        }
        return Collections.unmodifiableMap(r);
    }

    private static String bearerToken(String authorization)
    {
        return authorization != null && authorization.regionMatches(true, 0, "Bearer ", 0, 7) ? authorization.substring(7).trim() : null;
    }

    private static List<String> headerValues(Context ctx, String name)
    {
        return Collections.list(ctx.req().getHeaders(name));
    }

    static List<Object> decodeParams(String header)
            throws IOException
    {
        if (header == null || header.isBlank()) {
            return List.of();
        }
        byte[] json = Base64.getDecoder().decode(header.trim());
        return JSON.readValue(json, new TypeReference<List<Object>>() {});
    }

    /** Reads a mounted secret; a missing or empty file stops the adapter (no built-in fallback). */
    static String readSecret(Path file, String name)
            throws IOException
    {
        if (!Files.isRegularFile(file)) {
            throw new IllegalStateException("Missing " + name + " file " + file);
        }
        String value = Files.readString(file, StandardCharsets.UTF_8).trim();
        if (value.isEmpty()) {
            throw new IllegalStateException("Empty " + name + " file " + file);
        }
        return value;
    }

    /**
     * A mounted secret read on every use, so a rotated Secret takes effect without a restart. It must be readable
     * at startup; a later failed read (the file is being swapped) returns the last value read.
     */
    static Supplier<String> secretFile(Path file, String name)
            throws IOException
    {
        AtomicReference<String> last = new AtomicReference<>(readSecret(file, name));
        return () -> {
            try {
                last.set(readSecret(file, name));
            }
            catch (IOException | RuntimeException e) {
                log.warn("Cannot re-read {} file {}; using the last value read: {}", name, file, e.toString());
            }
            return last.get();
        };
    }

    private String newQueryId()
    {
        String suffix = "uqpa" + bootId + randomHex() + "z" + settings.groupSlug() + "z";
        return QID_TIME.format(Instant.now()) + "_" + String.format(Locale.ROOT, "%05d", seq.getAndIncrement() % 100_000) + "_" + suffix;
    }

    /** LLD §5.2: 128 random bits in nextUri. */
    static String newSlug()
    {
        return "x" + randomHex();
    }

    private static String randomHex()
    {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private static Map<String, String> parseKvList(List<String> headers, boolean urlDecodeValues)
    {
        Map<String, String> m = new HashMap<>();
        if (headers == null) {
            return m;
        }
        for (String header : headers) {
            if (header == null) {
                continue;
            }
            for (String item : header.split(",")) {
                int eq = item.indexOf('=');
                if (eq > 0) {
                    String value = item.substring(eq + 1).trim();
                    m.put(item.substring(0, eq).trim(), urlDecodeValues ? urlDecode(value) : value);
                }
            }
        }
        return m;
    }

    private static String urlDecode(String value)
    {
        try {
            return URLDecoder.decode(value, StandardCharsets.UTF_8);
        }
        catch (IllegalArgumentException e) {
            return value;
        }
    }

    private static String stripCatalogPrefix(String catalog)
    {
        if (catalog == null) {
            return "";
        }
        String t = catalog.trim();
        if (t.length() > 1 && (t.charAt(0) == 'c' || t.charAt(0) == 'C') && t.substring(1).chars().allMatch(Character::isDigit)) {
            return t.substring(1);
        }
        return "";
    }

    private static int parseOrdinal(String podName)
    {
        Matcher m = ORDINAL_PATTERN.matcher(podName == null ? "" : podName.trim());
        return m.matches() ? Integer.parseInt(m.group(1)) : 0;
    }

    /** A positive cap from the request, else the default (0 = no cap). */
    static long resultCap(String requested, long def)
    {
        long value = parseLong(requested, 0);
        return value > 0 ? value : def;
    }

    private static long parseLong(String s, long def)
    {
        if (s == null || s.isBlank()) {
            return def;
        }
        try {
            return Long.parseLong(s.trim());
        }
        catch (NumberFormatException e) {
            return def;
        }
    }

    /**
     * A Trino duration such as 300s, 5m, 1.5h or 500ms in whole seconds (at least 1), parsed the way Trino parses
     * it; a number without a unit is seconds.
     */
    static int parseDurationSec(String s, int def)
    {
        if (s == null || s.isBlank()) {
            return def;
        }
        String text = s.trim();
        double seconds;
        try {
            seconds = PLAIN_SECONDS.matcher(text).matches()
                    ? Double.parseDouble(text)
                    : io.airlift.units.Duration.valueOf(text).getValue(TimeUnit.SECONDS);
        }
        catch (IllegalArgumentException e) {
            return def;
        }
        return (int) Math.max(1, Math.min(Integer.MAX_VALUE, Math.ceil(seconds)));
    }

    private static String firstNonBlank(String... values)
    {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return "";
    }

    private static String blankToNull(String s)
    {
        return s == null || s.isBlank() ? null : s.trim();
    }

    /** Cuts s to at most maxBytes of UTF-8 without splitting a character. */
    static String truncateUtf8(String s, int maxBytes)
    {
        if (s == null || s.length() * 3L <= maxBytes) {
            return s;
        }
        int bytes = 0;
        int i = 0;
        while (i < s.length()) {
            int cp = s.codePointAt(i);
            int n = cp < 0x80 ? 1 : cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4;
            if (bytes + n > maxBytes) {
                break;
            }
            bytes += n;
            i += Character.charCount(cp);
        }
        return s.substring(0, i);
    }

    private static String messageOf(Throwable t)
    {
        return t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
    }

    private static String env(String key, String def)
    {
        String v = System.getenv(key);
        return (v == null || v.isBlank()) ? def : v.trim();
    }

    private static long longEnv(String key, long def)
    {
        return parseLong(System.getenv(key), def);
    }

    private static void sendError(Context ctx, int status, String code, String message)
            throws IOException
    {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", message);
        sendJson(ctx, status, body);
    }

    private static void sendErrorQuietly(Context ctx, int status, String code, String message)
    {
        try {
            sendError(ctx, status, code, message);
        }
        catch (IOException | RuntimeException e) {
            log.warn("Cannot answer {} {} with {}: {}", ctx.method(), ctx.path(), status, e.toString());
        }
    }

    /** A JSON body with its length declared, so the gateway can refuse an oversized one before streaming it. */
    private static void sendJson(Context ctx, int status, Object body)
            throws IOException
    {
        byte[] bytes = JSON.writeValueAsBytes(body);
        ctx.res().setContentLength(bytes.length);
        ctx.status(status).contentType(JSON_CONTENT_TYPE).result(bytes);
    }

    /** Sink between a driver and its session. */
    private static final class SessionSink
            implements QueryEngineDriver.ResultSink
    {
        private final QuerySession session;

        SessionSink(QuerySession session)
        {
            this.session = session;
        }

        @Override
        public void onColumns(List<ColumnDef> columns)
        {
            session.setColumns(columns);
        }

        @Override
        public boolean onRow(List<Object> row)
        {
            try {
                return session.offer(row);
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                session.fail("ADAPTER_ERROR", "查询被中断");
                return false;
            }
        }

        @Override
        public void onCompleted(long cpuTimeMs)
        {
            session.complete(cpuTimeMs);
        }

        @Override
        public void onCompleted(long driverTimeMs, QueryEngineDriver.SparkScanMetrics metrics)
        {
            session.complete(driverTimeMs, metrics);
        }

        @Override
        public void onBackendQueryId(String queryId)
        {
            session.setBackendQueryId(queryId);
        }

        @Override
        public void onJdbcTraceId(String traceId)
        {
            session.setJdbcTraceId(traceId);
        }

        @Override
        public void onFailed(String errorName, String message)
        {
            session.fail(errorName, message);
        }

        @Override
        public boolean isCancelled()
        {
            return session.state() != State.RUNNING;
        }
    }
}
