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
import io.trino.client.Column;
import io.trino.client.QueryData;
import io.trino.client.QueryDataJacksonModule;
import io.trino.client.QueryError;
import io.trino.client.QueryResults;
import io.trino.client.StatementStats;
import io.trino.client.TypedQueryData;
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
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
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
    private static final DateTimeFormatter QID_TIME = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss").withZone(ZoneOffset.UTC);
    private static final Pattern ORDINAL_PATTERN = Pattern.compile(".*-(\\d+)$");
    private static final Pattern PATH_PART = Pattern.compile("[A-Za-z0-9_]{1,128}");
    private static final Pattern TOKEN = Pattern.compile("\\d{1,18}");
    private static final Pattern CID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final Pattern PLAIN_SECONDS = Pattern.compile("\\d+(?:\\.\\d+)?");
    private static final String STATEMENT = "/v1/statement";
    private static final String EXECUTING = "/v1/statement/executing/";
    private static final String EXECUTING_ROUTE = EXECUTING + "{queryId}/{slug}/{token}";
    /** Answered to GET without the gateway's forward JWT. */
    private static final Set<String> OPEN_PATHS = Set.of("/livez", "/readyz", "/v1/info");
    private static final String FORWARD_JWT = "uqp.forwardJwt";
    private static final SecureRandom RANDOM = new SecureRandom();
    /** LLD §4.3: errorMessage is at most 2 KB. */
    private static final int ERROR_MESSAGE_MAX_BYTES = 2048;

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
            long retentionMs)
    {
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
    private final ConcurrencyLimiter limiter;
    private final AtomicBoolean draining = new AtomicBoolean();
    private final AtomicLong seq = new AtomicLong(1);
    private final ConcurrentHashMap<String, QuerySession> sessions = new ConcurrentHashMap<>();
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledExecutorService housekeeping = Executors.newSingleThreadScheduledExecutor(r -> {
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
        this.settings = settings;
        this.driver = driver;
        this.connections = connections;
        this.gatewayKeys = gatewayKeys;
        this.audit = audit;
        this.limiter = new ConcurrencyLimiter(settings.maxConcurrency());
    }

    public static void main(String[] args)
            throws Exception
    {
        String kind = env("UQP_ADAPTER_KIND", "DB").toUpperCase(Locale.ENGLISH);
        String usage = env("UQP_ADAPTER_USAGE", "analytic").toLowerCase(Locale.ENGLISH);
        String groupSlug = env("UQP_GROUP_SLUG", "dbag1");
        String podName = env("POD_NAME", "uqp-adapter-0");
        int maxConcurrency = Integer.parseInt(env("UQP_MAX_CONCURRENCY", "16"));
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
                60_000L);

        QueryEngineDriver driver;
        Function<String, ConnectionCache.ConnectionSpec> connections;
        ConnectionCache connectionCache = null;
        if (spark) {
            // LLD §5.4: the pool's own Spark Connect server with the shared token; no console credentials
            String url = env("UQP_SPARK_CONNECT_URL", "sc://uqp-spark-connect.uqp.svc.cluster.local:15002");
            driver = new SparkConnectDriver(
                    url,
                    secretFile(Path.of(env("UQP_SCS_TOKEN_FILE", "/etc/uqp/scs-token/token")), "Spark Connect token"),
                    longEnv("UQP_ARROW_MEMORY_MB", 128) << 20);
            connections = cid -> new ConnectionCache.ConnectionSpec(cid, usage, "SPARK", "", url, "", "", 0);
        }
        else {
            // LLD §5.5: credentials per (cid, usage) from the console over HTTPS, with this adapter's internal token
            String consoleUrl = env("UQP_CONSOLE_URL", "https://uqp-console.uqp.svc.cluster.local:8443");
            connectionCache = new ConnectionCache(
                    consoleUrl,
                    usage,
                    secretFile(Path.of(env("UQP_INTERNAL_API_TOKEN_FILE", "/etc/uqp/internal-api/token")), "internal API token"),
                    ConnectionCache.httpClient(consoleUrl, Path.of(env("UQP_CA_CERT_FILE", "/etc/uqp/ca/ca.crt"))),
                    Duration.ofSeconds(longEnv("UQP_CONN_REFRESH_SEC", 60)));
            driver = new JdbcQueryDriver(serving, maxConcurrency);
            connections = connectionCache::getOrFetch;
        }

        Path keysDir = Path.of(env("UQP_GATEWAY_KEYS_DIR", "/etc/uqp/gateway-keys"));
        GatewayKeyStore gatewayKeys = new GatewayKeyStore(keysDir);
        if (gatewayKeys.reload() == 0) {
            throw new IllegalStateException("No gateway forward-JWT public key (<kid>.pem) in " + keysDir);
        }
        AuditPublisher audit = AuditPublisher.kafka(env("UQP_KAFKA_BOOTSTRAP_SERVERS", ""), env("UQP_AUDIT_TOPIC", "uqp-audit-adapter"));

        AdapterServer adapter = new AdapterServer(settings, driver, connections, gatewayKeys, audit);
        adapter.startHousekeeping();
        int port = Integer.parseInt(env("UQP_ADAPTER_PORT", "8080"));
        Javalin http = adapter.httpServer(config -> {}).start(port);
        log.info("uqp-adapter started kind={} usage={} group={} slug={} instance={} port={} maxConcurrency={} admissionWaitMs={} idleTimeoutMs={} drainTimeoutMs={}",
                kind, usage, settings.adapterGroup(), groupSlug, podName, port, maxConcurrency,
                settings.admissionWaitMs(), settings.idleTimeoutMs(), settings.drainTimeoutMs());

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

            config.routes.exception(NotFoundResponse.class, (e, ctx) -> {
                // a malformed nextUri is an unknown query to the caller
                if (ctx.path().startsWith(EXECUTING)) {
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
        sendJson(ctx, 200, Map.of("status", "ok", "slug", settings.groupSlug(), "ordinal", settings.podOrdinal()));
    }

    private void readyz(Context ctx)
            throws IOException
    {
        if (draining.get()) {
            sendJson(ctx, 503, Map.of("status", "draining", "activeQueries", sessions.size()));
            return;
        }
        sendJson(ctx, 200, Map.of(
                "status", "ready",
                "slug", settings.groupSlug(),
                "ordinal", settings.podOrdinal(),
                "usage", settings.usage(),
                "kind", settings.kind(),
                "activeQueries", sessions.size()));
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
            // LLD §4.1: Retry-After 5 on the analytic entry, 1 on the serving entry
            ctx.header("Retry-After", settings.serving() ? "1" : "5");
            sendError(ctx, 429, "ADAPTER_FULL", "数据源 " + cid + " 的并发已满，请稍后重试");
            return;
        }
        QuerySession session;
        try {
            // the admission wait can span a credential refresh; a stale spec would move the pool back to old credentials
            spec = latestSpec(cid, spec);
            boolean readOnly = settings.serving() || "true".equalsIgnoreCase(ctx.header("X-Uqp-Read-Only"));
            session = start(ctx.attribute(FORWARD_JWT), readOnly, sql, cid, catalog, schema, params, tags, props, spec, permit, arrivedMs);
        }
        catch (RuntimeException e) {
            permit.release();
            throw e;
        }
        long syncWaitMs = Math.min(Math.max(0, parseLong(props.get("uqp_sync_wait_ms"), 200)), MAX_SYNC_WAIT_MS);
        Page first = session.page(0, syncWaitMs).page();
        if (first.terminal()) {
            // the whole result fits in the submit response
            sessions.remove(session.queryId, session);
        }
        sendResults(ctx, session, first);
    }

    private QuerySession start(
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

        String queryId = newQueryId();
        QuerySession session = new QuerySession(
                queryId,
                newSlug(),
                // the meter charges a resource group only when the analytic gateway named one (uqp.rg)
                new QuerySession.QueryInfo(cid, user, blankToNull(tags.get("uqp.rg")), workload, spec.engine(),
                        blankToNull(tags.get("uqp.pool")), catalog, schema, sql),
                new QuerySession.Limits(maxRows, maxBytes, maxRunTimeSec * 1_000L),
                arrivedMs,
                System.currentTimeMillis() - arrivedMs,
                PAGE_MAX_BYTES,
                PAGE_MAX_BYTES,
                this::publishCompleted);
        QueryEngineDriver.ExecutionRequest request = new QueryEngineDriver.ExecutionRequest(
                queryId, cid, catalog, schema, sql, params, user, workload, readOnly, maxRunTimeSec, maxRows);
        sessions.put(queryId, session);
        try {
            workers.execute(() -> runQuery(session, request, spec, permit));
        }
        catch (RejectedExecutionException e) {
            sessions.remove(queryId, session);
            throw new IllegalStateException("执行实例正在停止", e);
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

    private void runQuery(QuerySession session, QueryEngineDriver.ExecutionRequest request, ConnectionCache.ConnectionSpec spec, ConcurrencyLimiter.Permit permit)
    {
        try {
            driver.execute(request, spec, new SessionSink(session));
        }
        catch (Throwable t) {
            log.warn("Engine driver failed for query {}", session.queryId, t);
            session.fail("ADAPTER_ERROR", messageOf(t));
        }
        finally {
            // no-op unless the driver returned without an outcome
            session.fail("ADAPTER_ERROR", "执行引擎没有返回结果");
            session.driverFinished();
            // the slot is free only once the engine work has really returned
            permit.release();
        }
    }

    /**
     * The query a nextUri names. An unknown query, a wrong slug and a malformed part look the same to the caller:
     * 404, and null is returned.
     */
    private QuerySession executingSession(Context ctx)
            throws IOException
    {
        String queryId = ctx.pathParam("queryId");
        String slug = ctx.pathParam("slug");
        QuerySession session = PATH_PART.matcher(queryId).matches() && PATH_PART.matcher(slug).matches() && TOKEN.matcher(ctx.pathParam("token")).matches()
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
                sessions.remove(s.queryId, s);
            }
        }
    }

    /** Flips /readyz to 503, waits for running queries up to the drain timeout, then fails the rest. */
    void drain()
    {
        draining.set(true);
        long deadline = System.currentTimeMillis() + settings.drainTimeoutMs();
        log.info("Draining: /readyz answers 503; waiting up to {} ms for running queries", settings.drainTimeoutMs());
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
        }
        // queued cancels still run; then wait briefly for the engine work to return
        workers.shutdown();
        try {
            workers.awaitTermination(5, TimeUnit.SECONDS);
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        // COMPLETED records of the canceled queries are with the producer by now; closing sends what it still buffers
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
        sendJson(ctx, 200, results(URI.create(ctx.url()), session, page));
    }

    /**
     * The Trino QueryResults of a page. It writes id, infoUri and nextUri before columns and data: the gateway looks
     * for nextUri in the first 4 KB. Both URIs are resolved against the request URL, the gateway address the client used.
     */
    static QueryResults results(URI requestUrl, QuerySession session, Page page)
    {
        List<ColumnDef> defs = session.columns();
        List<Column> columns = defs.isEmpty() ? null : defs.stream().map(c -> c.type().column(c.name())).toList();
        // Trino clients refuse rows without columns
        QueryData data = columns == null || page.rows().isEmpty() ? null : TypedQueryData.of(page.rows());
        return new QueryResults(
                session.queryId,
                requestUrl.resolve("/ui/query.html?" + session.queryId),
                null,
                page.terminal() ? null : requestUrl.resolve(EXECUTING + session.queryId + "/" + session.slug + "/" + (page.token() + 1)),
                columns,
                data,
                stats(session, page),
                page.state() == State.FAILED ? queryError(page.errorName(), page.errorMessage()) : null,
                List.of(),
                null,
                OptionalLong.empty());
    }

    private static StatementStats stats(QuerySession session, Page page)
    {
        long end = page.terminal() && session.endTimeMs() > 0 ? session.endTimeMs() : System.currentTimeMillis();
        long elapsed = Math.max(1L, end - session.createdAtMs);
        // one node; splits, input, memory and spill are not measured and stay 0
        return StatementStats.builder()
                .setState(page.state().name())
                .setQueued(false)
                .setScheduled(true)
                .setProgressPercentage(OptionalDouble.empty())
                .setRunningPercentage(OptionalDouble.empty())
                .setNodes(1)
                .setCpuTimeMillis(session.cpuTimeMs())
                .setWallTimeMillis(elapsed)
                .setQueuedTimeMillis(session.queuedMs)
                .setElapsedTimeMillis(elapsed)
                .setProcessedRows(session.rowCount())
                .setProcessedBytes(session.totalBytes())
                .build();
    }

    /** The error of a failed query, with Trino's standard error code where one exists. */
    static QueryError queryError(String name, String message)
    {
        String errorName = name == null ? "GENERIC_INTERNAL_ERROR" : name;
        int code;
        String type;
        switch (errorName) {
            case "USER_CANCELED" -> {
                code = 3;
                type = "USER_ERROR";
            }
            case "ABANDONED_QUERY" -> {
                code = 2;
                type = "USER_ERROR";
            }
            case "EXCEEDED_TIME_LIMIT" -> {
                code = 131075;
                type = "INSUFFICIENT_RESOURCES";
            }
            case "EXCEEDED_RESULT_LIMIT" -> {
                code = 131072;
                type = "INSUFFICIENT_RESOURCES";
            }
            case "INSTANCE_STOPPING", "ADAPTER_ERROR", "GENERIC_INTERNAL_ERROR" -> {
                code = 65536;
                type = "INTERNAL_ERROR";
            }
            default -> {
                code = 0;
                type = "USER_ERROR";
            }
        }
        return new QueryError(message == null ? "查询失败" : message, null, code, errorName, type, null, null);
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
        return r;
    }

    private void publishCompleted(QuerySession session)
    {
        audit.publish(session.queryId, completedRecord(session));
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
        return QID_TIME.format(Instant.now()) + "_" + String.format("%05d", seq.getAndIncrement() % 100_000)
                + "_" + settings.groupSlug() + "x" + settings.podOrdinal();
    }

    /** LLD §5.2: 128 random bits in nextUri. */
    static String newSlug()
    {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return "x" + HexFormat.of().formatHex(bytes);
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
