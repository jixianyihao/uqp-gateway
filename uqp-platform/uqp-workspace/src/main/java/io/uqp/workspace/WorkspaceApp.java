package io.uqp.workspace;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.javalin.Javalin;
import io.javalin.community.ssl.SslPlugin;
import io.javalin.community.ssl.TlsConfig;
import io.javalin.config.JavalinConfig;
import io.javalin.http.HandlerType;
import io.javalin.http.staticfiles.Location;
import io.javalin.json.JavalinJackson;
import io.javalin.router.JavalinDefaultRoutingApi;
import io.uqp.workspace.api.CliQueryRoutes;
import io.uqp.workspace.api.WorkspaceRoutes;
import io.uqp.workspace.auth.OidcAuthService;
import io.uqp.workspace.auth.SecurityGuards;
import io.uqp.workspace.auth.WorkspaceAuth;
import io.uqp.workspace.domain.ai.AiGatewayService;
import io.uqp.workspace.domain.ai.AiRoutes;
import io.uqp.workspace.domain.ai.AiStore;
import io.uqp.workspace.domain.analytics.AnalyticsRoutes;
import io.uqp.workspace.domain.analytics.AnalyticsService;
import io.uqp.workspace.domain.analytics.AnalyticsStore;
import io.uqp.workspace.domain.analytics.JupyterInstanceClient;
import io.uqp.workspace.domain.catalog.CatalogGovernanceRoutes;
import io.uqp.workspace.domain.catalog.CatalogGovernanceService;
import io.uqp.workspace.domain.catalog.CatalogGovernanceStore;
import io.uqp.workspace.domain.engineering.AirflowClient;
import io.uqp.workspace.domain.engineering.EngineeringRoutes;
import io.uqp.workspace.domain.engineering.EtlRunnerRoutes;
import io.uqp.workspace.domain.engineering.EngineeringService;
import io.uqp.workspace.domain.engineering.EngineeringStore;
import io.uqp.workspace.domain.engineering.JobNotificationDispatcher;
import io.uqp.workspace.domain.engineering.JobTaskPreflight;
import io.uqp.workspace.domain.engineering.RunnerCredentials;
import io.uqp.workspace.domain.engineering.SparkEtlClient;
import io.uqp.workspace.domain.governance.ApprovalService;
import io.uqp.workspace.domain.governance.ApprovalStore;
import io.uqp.workspace.domain.governance.GitReleaseService;
import io.uqp.workspace.domain.governance.GitReviewAdapter;
import io.uqp.workspace.domain.governance.GovernanceRoutes;
import io.uqp.workspace.domain.governance.PrincipalStore;
import io.uqp.workspace.domain.hub.HubRoutes;
import io.uqp.workspace.domain.hub.HubService;
import io.uqp.workspace.domain.hub.HubStore;
import io.uqp.workspace.domain.ml.MlRoutes;
import io.uqp.workspace.domain.ml.MlService;
import io.uqp.workspace.domain.ml.MlStore;
import io.uqp.workspace.gateway.TrinoStatementBridge;
import io.uqp.workspace.proxy.ConsoleApiProxy;
import io.uqp.workspace.store.WorkspaceStore;
import io.uqp.workspace.support.OutboundUrlGuard;
import io.uqp.workspace.support.ResourceAclService;
import io.uqp.workspace.support.RetentionCleaner;
import io.uqp.workspace.support.SpillStorage;
import io.uqp.workspace.support.WorkspaceMetrics;
import org.apache.commons.pool2.impl.GenericObjectPoolConfig;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redis.clients.jedis.Connection;
import redis.clients.jedis.DefaultJedisClientConfig;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.JedisClientConfig;
import redis.clients.jedis.JedisPooled;
import redis.clients.jedis.JedisSentineled;
import redis.clients.jedis.UnifiedJedis;
import redis.clients.jedis.providers.PooledConnectionProvider;
import redis.clients.jedis.providers.SentineledConnectionProvider;
import redis.clients.jedis.util.JedisURIHelper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * {@code uqp-workspace}: the employee-facing unified UQP Lakehouse Workbench service.
 *
 * <p>Stateless multi-replica management plane assembling five strictly decoupled bounded contexts (Analytics,
 * Data Engineering, AI, ML, Hub), core Trino SQL Workspace APIs, real Apache Airflow scheduling, real JupyterLab
 * instances, direct Spark Connect ETL with 3-layer AuthN/AuthZ, and enterprise production hardening.
 */
public final class WorkspaceApp
{
    static {
        setDefault("org.slf4j.simpleLogger.logFile", "System.out");
        setDefault("org.slf4j.simpleLogger.showDateTime", "true");
        setDefault("org.slf4j.simpleLogger.dateTimeFormat", "yyyy-MM-dd'T'HH:mm:ss.SSSXXX");
        setDefault("org.slf4j.simpleLogger.showThreadName", "false");
        setDefault("org.slf4j.simpleLogger.defaultLogLevel", "info");
        setDefault("org.slf4j.simpleLogger.log.com.zaxxer.hikari", "warn");
    }

    private static final Logger log = LoggerFactory.getLogger(WorkspaceApp.class);
    private static final String HSTS = "max-age=31536000; includeSubDomains";
    private static final String UI_CSP = "default-src 'self'; script-src 'self'; worker-src 'self' blob:; "
            + "style-src 'self' 'unsafe-inline'; img-src 'self' data:; font-src 'self' data:; connect-src 'self'; "
            + "object-src 'none'; frame-ancestors 'none'; base-uri 'self'";

    private WorkspaceApp() {}

    public static void main(String[] args)
            throws Exception
    {
        WorkspaceConfig config = WorkspaceConfig.fromEnv();
        log.info("Starting uqp-workspace with {}", config);
        OutboundUrlGuard.configureAllowlist(config.security().outboundAllowlist());

        HikariDataSource ds = openDataSource(config);
        Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();
        Jdbi jdbi = Jdbi.create(ds);

        GenericObjectPoolConfig<Connection> redisPool = new GenericObjectPoolConfig<>();
        redisPool.setMaxTotal(32);
        redisPool.setMaxIdle(8);
        UnifiedJedis redis = openRedis(config.redisUri(), redisPool, 2000);

        byte[] sessionKey = readKeyFile(config.sessionKeyFile(), "UQP_SESSION_KEY_FILE");
        byte[] tokenCryptoKey = (config.tokenCryptoKeyFile() != null && Files.isRegularFile(config.tokenCryptoKeyFile()))
                ? readKeyFile(config.tokenCryptoKeyFile(), "UQP_TOKEN_CRYPTO_KEY_FILE")
                : null;

        HttpClient tlsHttp = TlsHttpClients.withPlatformCa(config.caCertFile(), Duration.ofSeconds(5));

        AtomicReference<TrinoStatementBridge> bridgeRef = new AtomicReference<>();
        WorkspaceMetrics metrics = new WorkspaceMetrics(ds, () -> bridgeRef.get() == null ? 0 : bridgeRef.get().activeSessionCount());
        SpillStorage spillStorage = SpillStorage.create(config.spill(), redis, tlsHttp);
        ResourceAclService aclService = new ResourceAclService(jdbi);

        ConsoleInternalClient consoleClient = new ConsoleInternalClient(config.consoleUrl(), config.consoleWorkspaceTokenFile(), tlsHttp);
        WorkspaceAuth auth = new WorkspaceAuth(
                sessionKey, tokenCryptoKey, redis, consoleClient,
                config.ssoIntrospectUrl(), config.ssoAudience(), tlsHttp, Clock.systemUTC());
        OidcAuthService oidcAuth = new OidcAuthService(config.oidc(), auth, redis, tlsHttp);
        SecurityGuards securityGuards = new SecurityGuards(
                config.security().csrfEnforceOrigin(), config.security().loginRateLimitPerMin(),
                config.security().trustProxyHeaders(), redis, metrics);
        WorkspaceStore workspaceStore = new WorkspaceStore(jdbi);
        TrinoStatementBridge bridge = new TrinoStatementBridge(
                config.gatewayAnalyticUrl(), config.allowedDedicatedGatewayHosts(), tlsHttp,
                jdbi, config.previewMaxRows(), config.execIdleTimeoutSec(), config.spillDir(),
                redis, spillStorage, metrics, config.podName(), config.queryOps().resultCacheTtlSec());
        bridgeRef.set(bridge);
        ConsoleApiProxy consoleProxy = config.consoleProxyEnabled()
                ? new ConsoleApiProxy(config.consoleUrl(), tlsHttp)
                : null;

        /* ---- Real Execution Backends: Apache Airflow, JupyterLab/Hub, Direct Spark Connect ETL ---- */
        AirflowClient airflowClient = new AirflowClient(config.airflow(), tlsHttp);
        JupyterInstanceClient jupyterClient = new JupyterInstanceClient(config.jupyter(), tlsHttp);
        SparkEtlClient sparkEtlClient = new SparkEtlClient(config.sparkConnect(), config.authzUrl(), redis, tlsHttp, config.caCertFile());
        RetentionCleaner retentionCleaner = new RetentionCleaner(
                jdbi, config.queryOps().retentionDays(), config.queryOps().auditRetentionDays());
        retentionCleaner.start();

        /* ---- Assemble 6 Bounded Contexts (strict DAG, zero circular deps) ---- */
        AnalyticsStore analyticsStore = new AnalyticsStore(jdbi);
        EngineeringStore engineeringStore = new EngineeringStore(jdbi);
        AiStore aiStore = new AiStore(jdbi);
        MlStore mlStore = new MlStore(jdbi);
        HubStore hubStore = new HubStore(jdbi);
        PrincipalStore principalStore = new PrincipalStore(jdbi);
        ApprovalStore approvalStore = new ApprovalStore(jdbi);

        boolean hostedDags = Boolean.parseBoolean(System.getenv("UQP_AIRFLOW_HOSTED_DAGS"));
        boolean localTrinoOnly = Boolean.parseBoolean(System.getenv("UQP_AIRFLOW_LOCAL_TRINO_ONLY"));
        String gitConfig = System.getenv("UQP_GIT_RELEASE_CONFIG");
        if ((hostedDags && (!airflowClient.isEnabled() || gitConfig != null)) || (localTrinoOnly && !hostedDags)) {
            throw new IllegalStateException("Hosted DAGs require a configured Airflow endpoint and cannot share Git release mode");
        }
        var runnerCredentials = new RunnerCredentials(System.getenv("UQP_ETL_RUNNER_CREDENTIALS"));
        String defaultOidcIssuer = (config.oidc().issuerUrl() == null || config.oidc().issuerUrl().isBlank())
                ? "corp-oidc" : config.oidc().issuerUrl();
        AiGatewayService aiService = new AiGatewayService(aiStore, auth, bridge, tlsHttp, analyticsStore::listAlerts);
        AnalyticsService analyticsService = new AnalyticsService(analyticsStore, workspaceStore, auth, bridge, aiService, tlsHttp);
        JobTaskPreflight preflight = new JobTaskPreflight(
                workspaceStore, auth, bridge, airflowClient, sparkEtlClient, engineeringStore,
                hostedDags ? runnerCredentials : null, localTrinoOnly);
        ApprovalService approvalService = new ApprovalService(
                principalStore, approvalStore, workspaceStore, engineeringStore, preflight,
                auth, bridge, sparkEtlClient, tlsHttp, config.governance(), defaultOidcIssuer);
        JobNotificationDispatcher jobNotifier = new JobNotificationDispatcher(engineeringStore, workspaceStore, tlsHttp);
        EngineeringService engineeringService = new EngineeringService(
                engineeringStore, workspaceStore, auth, bridge, airflowClient, sparkEtlClient, metrics,
                preflight, approvalService, principalStore, jobNotifier);
        if (gitConfig != null) {
            var adapters = java.util.ServiceLoader.load(GitReviewAdapter.class).stream().toList();
            if (adapters.size() > 1) throw new IllegalStateException("Configure exactly one GitReviewAdapter");
            GitReviewAdapter adapter = adapters.isEmpty() ? null : adapters.getFirst().get();
            approvalService.enableGitReleases(new GitReleaseService(jdbi, principalStore, approvalStore, engineeringStore,
                    workspaceStore, tlsHttp, gitConfig, adapter, System.getenv("UQP_AIRFLOW3_TOKEN"), jobNotifier));
            if (adapter == null) log.warn("GitReviewAdapter not installed. Git submissions are disabled.");
        }
        GitReleaseService gitReleases = approvalService.gitReleases();
        String hostedDag = hostedDags ? preflight.releaseDagId() : "";
        var runnerRoutes = new EtlRunnerRoutes(auth, jdbi, approvalService::gitReleases,
                runnerCredentials, hostedDag, jobNotifier);
        MlService mlService = new MlService(mlStore, auth, bridge, tlsHttp);
        HubService hubService = new HubService(hubStore, workspaceStore, analyticsStore, engineeringStore, aiStore, mlStore, auth, bridge, consoleClient);
        CatalogGovernanceStore catalogStore = new CatalogGovernanceStore(jdbi);
        CatalogGovernanceService catalogService = new CatalogGovernanceService(
                catalogStore, workspaceStore, engineeringStore, auth, bridge, config.authzUrl(), tlsHttp);

        List<Consumer<JavalinDefaultRoutingApi>> domainRoutes = new ArrayList<>(List.of(
                new AnalyticsRoutes(auth, analyticsStore, analyticsService, jupyterClient, aclService, metrics)::register,
                new EngineeringRoutes(auth, engineeringStore, engineeringService, runnerRoutes)::register,
                runnerRoutes::register,
                new AiRoutes(auth, aiStore, aiService)::register,
                new MlRoutes(auth, mlStore, mlService)::register,
                new HubRoutes(auth, hubStore, hubService)::register,
                new GovernanceRoutes(auth, principalStore, approvalStore, approvalService, consoleClient, defaultOidcIssuer)::register,
                new CatalogGovernanceRoutes(auth, catalogService)::register));
        if (config.security().cliQueriesEnabled()) {
            domainRoutes.add(new CliQueryRoutes(workspaceStore, bridge, consoleClient)::register);
        }

        WorkspaceRoutes.RuntimeInfo runtimeInfo = new WorkspaceRoutes.RuntimeInfo(
                config.podName(),
                airflowClient.isEnabled() || (gitReleases != null && gitReleases.connected()),
                config.airflow().publicUrl(),
                jupyterClient.isEnabled(),
                config.jupyter().publicUrl(),
                sparkEtlClient.isEnabled(),
                oidcAuth.isEnabled(),
                oidcAuth.allowTokenLogin());

        boolean tlsMode = config.tlsCertFile() != null && config.tlsKeyFile() != null;
        Javalin server = createServer(
                auth, workspaceStore, bridge, consoleClient, consoleProxy, jdbi, redis,
                config.gatewayPublicUrl(), config.consolePublicUrl(), domainRoutes,
                oidcAuth, securityGuards, aclService, metrics, runtimeInfo,
                principalStore, approvalService, defaultOidcIssuer,
                tlsMode ? https(config.tlsCertFile(), config.tlsKeyFile(), config.port()) : null);
        if (tlsMode) {
            server.start();
            log.info("uqp-workspace listening on HTTPS port {} (pod={})", config.port(), config.podName());
        }
        else {
            server.start(config.port());
            log.info("uqp-workspace listening on HTTP port {} (pod={}, TLS offloaded to ingress)", config.port(), config.podName());
        }
        if (gitReleases != null && gitReleases.connected()) gitReleases.start();
        var hostedSync = runnerRoutes.startHostedSync(airflowClient, jobNotifier);

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.stop();
            if (hostedSync != null) hostedSync.close();
            if (gitReleases != null) gitReleases.close();
            jobNotifier.close();
            retentionCleaner.close();
            sparkEtlClient.close();
            bridge.shutdown();
            redis.close();
            ds.close();
        }));
    }

    public static Javalin createServer(
            WorkspaceAuth auth,
            WorkspaceStore store,
            TrinoStatementBridge bridge,
            ConsoleInternalClient consoleClient,
            ConsoleApiProxy consoleProxy,
            Jdbi jdbi,
            UnifiedJedis redis,
            Consumer<JavalinConfig> more)
    {
        return createServer(auth, store, bridge, consoleClient, consoleProxy, jdbi, redis, "", "", List.of(), more);
    }

    public static Javalin createServer(
            WorkspaceAuth auth,
            WorkspaceStore store,
            TrinoStatementBridge bridge,
            ConsoleInternalClient consoleClient,
            ConsoleApiProxy consoleProxy,
            Jdbi jdbi,
            UnifiedJedis redis,
            String gatewayPublicUrl,
            String consolePublicUrl,
            List<Consumer<JavalinDefaultRoutingApi>> domainRouteRegistrars,
            Consumer<JavalinConfig> more)
    {
        return createServer(
                auth, store, bridge, consoleClient, consoleProxy, jdbi, redis,
                gatewayPublicUrl, consolePublicUrl, domainRouteRegistrars,
                null, null, null, new WorkspaceMetrics(null, bridge == null ? () -> 0 : bridge::activeSessionCount),
                WorkspaceRoutes.RuntimeInfo.DEFAULT, more);
    }

    public static Javalin createServer(
            WorkspaceAuth auth,
            WorkspaceStore store,
            TrinoStatementBridge bridge,
            ConsoleInternalClient consoleClient,
            ConsoleApiProxy consoleProxy,
            Jdbi jdbi,
            UnifiedJedis redis,
            String gatewayPublicUrl,
            String consolePublicUrl,
            List<Consumer<JavalinDefaultRoutingApi>> domainRouteRegistrars,
            OidcAuthService oidcAuth,
            SecurityGuards securityGuards,
            ResourceAclService aclService,
            WorkspaceMetrics metrics,
            WorkspaceRoutes.RuntimeInfo runtimeInfo,
            Consumer<JavalinConfig> more)
    {
        return createServer(
                auth, store, bridge, consoleClient, consoleProxy, jdbi, redis,
                gatewayPublicUrl, consolePublicUrl, domainRouteRegistrars,
                oidcAuth, securityGuards, aclService, metrics, runtimeInfo,
                null, null, "corp-oidc", more);
    }

    public static Javalin createServer(
            WorkspaceAuth auth,
            WorkspaceStore store,
            TrinoStatementBridge bridge,
            ConsoleInternalClient consoleClient,
            ConsoleApiProxy consoleProxy,
            Jdbi jdbi,
            UnifiedJedis redis,
            String gatewayPublicUrl,
            String consolePublicUrl,
            List<Consumer<JavalinDefaultRoutingApi>> domainRouteRegistrars,
            OidcAuthService oidcAuth,
            SecurityGuards securityGuards,
            ResourceAclService aclService,
            WorkspaceMetrics metrics,
            WorkspaceRoutes.RuntimeInfo runtimeInfo,
            PrincipalStore principalStore,
            ApprovalService approvalService,
            String defaultOidcIssuer,
            Consumer<JavalinConfig> more)
    {
        WorkspaceMetrics effectiveMetrics = metrics != null
                ? metrics
                : new WorkspaceMetrics(null, bridge == null ? () -> 0 : bridge::activeSessionCount);
        WorkspaceRoutes.RuntimeInfo info = runtimeInfo != null ? runtimeInfo : WorkspaceRoutes.RuntimeInfo.DEFAULT;

        return Javalin.create(cfg -> {
            cfg.startup.showJavalinBanner = false;
            cfg.startup.showOldJavalinVersionWarning = false;
            cfg.jsonMapper(new JavalinJackson(WorkspaceJson.MAPPER, false));
            cfg.http.maxRequestSize = 16L * 1024 * 1024;
            cfg.concurrency.useVirtualThreads = true;
            cfg.jetty.modifyServer(server -> server.setStopTimeout(2_000));
            cfg.bundledPlugins.enableGlobalHeaders(h -> h.xContentTypeOptionsNoSniff());

            if (WorkspaceApp.class.getResource("/ui/index.html") != null) {
                cfg.staticFiles.add(ui -> {
                    ui.hostedPath = "/";
                    ui.directory = "/ui";
                    ui.location = Location.CLASSPATH;
                    ui.headers = Map.of(
                            "Cache-Control", "no-cache",
                            "X-Frame-Options", "DENY",
                            "Strict-Transport-Security", HSTS,
                            "Referrer-Policy", "no-referrer",
                            "Content-Security-Policy", UI_CSP);
                    ui.mimeTypes.add("text/html; charset=utf-8", "html");
                    ui.mimeTypes.add("text/css; charset=utf-8", "css");
                    ui.mimeTypes.add("text/javascript; charset=utf-8", "js", "mjs");
                });
            }

            var routes = cfg.routes;
            routes.before(ctx -> {
                ctx.attribute("uqpReqStartNs", System.nanoTime());
                if (securityGuards != null) {
                    securityGuards.verifyCsrf(ctx);
                }
            });
            routes.after(ctx -> {
                Long startNs = ctx.attribute("uqpReqStartNs");
                long durMs = startNs == null ? 0L : Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
                effectiveMetrics.recordHttp(ctx.method().name(), ctx.statusCode(), durMs);
                ctx.header("Strict-Transport-Security", HSTS);
                ctx.header("Referrer-Policy", "no-referrer");
                if (ctx.path().startsWith("/ws/api/") || ctx.path().startsWith("/api/")) {
                    ctx.header("Cache-Control", "no-store");
                }
            });

            routes.exception(WorkspaceApiException.class, (e, ctx) -> ctx.status(e.status()).json(e.body()));
            routes.exception(Exception.class, (e, ctx) -> {
                log.error("Unhandled workspace error on {} {}: {}", ctx.method(), ctx.path(), e.toString(), e);
                ctx.status(500).json(Map.of("code", "INTERNAL_ERROR", "message", "工作台服务内部异常，请稍后重试"));
            });

            routes.get("/healthz", ctx -> ctx.json(Map.of("status", "ok", "service", "uqp-workspace", "pod", info.podName())));
            routes.get("/readyz", ctx -> {
                boolean dbOk = isDbReady(jdbi);
                boolean redisOk = isRedisReady(redis);
                if (dbOk && redisOk) {
                    ctx.json(Map.of("status", "ok", "service", "uqp-workspace", "pod", info.podName(), "db", true, "redis", true));
                }
                else {
                    ctx.status(503).json(Map.of("status", "unavailable", "service", "uqp-workspace", "pod", info.podName(), "db", dbOk, "redis", redisOk));
                }
            });
            routes.get("/metrics", ctx -> ctx.contentType(WorkspaceMetrics.CONTENT_TYPE).result(effectiveMetrics.renderPrometheus()));
            routes.get("/ui", ctx -> ctx.redirect("/"));
            routes.get("/ui/", ctx -> ctx.redirect("/"));

            new WorkspaceRoutes(
                    auth, store, bridge, consoleClient, gatewayPublicUrl, consolePublicUrl, consoleProxy != null,
                    oidcAuth, securityGuards, aclService, info, principalStore, approvalService, defaultOidcIssuer).register(routes);
            if (domainRouteRegistrars != null) {
                for (Consumer<JavalinDefaultRoutingApi> registrar : domainRouteRegistrars) {
                    registrar.accept(routes);
                }
            }

            if (consoleProxy != null) {
                for (HandlerType method : new HandlerType[] {HandlerType.GET, HandlerType.POST, HandlerType.PUT, HandlerType.DELETE}) {
                    routes.addHttpHandler(method, "/api/v1/<path>", consoleProxy::forward);
                    routes.addHttpHandler(method, "/api/v1", consoleProxy::forward);
                }
            }

            if (more != null) {
                more.accept(cfg);
            }
        });
    }

    private static Consumer<JavalinConfig> https(Path certFile, Path keyFile, int port)
            throws IOException
    {
        if (!Files.isRegularFile(certFile) || !Files.isRegularFile(keyFile)) {
            throw new IOException("HTTPS certificate or key not found: " + certFile + ", " + keyFile);
        }
        return config -> config.registerPlugin(new SslPlugin(ssl -> {
            ssl.pemFromPath(certFile.toString(), keyFile.toString());
            ssl.insecure = false;
            ssl.securePort = port;
            ssl.tlsConfig = new TlsConfig(
                    Stream.concat(Arrays.stream(TlsConfig.MODERN.getCipherSuites()), Arrays.stream(TlsConfig.INTERMEDIATE.getCipherSuites())).toArray(String[]::new),
                    new String[] {"TLSv1.3", "TLSv1.2"});
            ssl.sniHostCheck = false;
        }));
    }

    private static HikariDataSource openDataSource(WorkspaceConfig config)
    {
        HikariConfig hc = new HikariConfig();
        hc.setPoolName("uqp-workspace");
        hc.setJdbcUrl(config.dbUrl());
        hc.setUsername(config.dbUser());
        hc.setPassword(config.dbPassword());
        hc.setMaximumPoolSize(12);
        hc.setConnectionTimeout(10_000);
        hc.addDataSourceProperty("connectTimeout", "5");
        hc.addDataSourceProperty("socketTimeout", "15");
        hc.setConnectionInitSql("SET TIME ZONE 'UTC'");
        return new HikariDataSource(hc);
    }

    private static byte[] readKeyFile(Path file, String envName)
            throws IOException
    {
        if (!Files.isRegularFile(file)) {
            throw new IOException("Required key file not found (" + envName + "): " + file);
        }
        byte[] bytes = Files.readString(file, StandardCharsets.UTF_8).trim().getBytes(StandardCharsets.UTF_8);
        if (bytes.length < 16) {
            throw new IOException("Key file " + file + " must be at least 16 bytes");
        }
        return bytes;
    }

    public static UnifiedJedis openRedis(String redisUri, GenericObjectPoolConfig<Connection> pool, int timeoutMs)
    {
        return openRedis(redisUri, pool, timeoutMs, System.getenv());
    }

    static UnifiedJedis openRedis(String redisUri, GenericObjectPoolConfig<Connection> pool, int timeoutMs, Map<String, String> env)
    {
        URI uri;
        String password;
        JedisClientConfig data;
        try {
            uri = URI.create(redisUri);
            int db = JedisURIHelper.getDBIndex(uri);
            if (!"redis".equals(uri.getScheme()) || uri.getHost() == null || uri.getPort() == 0 || uri.getPort() > 65535 || db < 0) {
                throw new IllegalArgumentException();
            }
            password = JedisURIHelper.getPassword(uri);
            data = DefaultJedisClientConfig.builder().timeoutMillis(timeoutMs)
                    .user(JedisURIHelper.getUser(uri)).password(password).database(db)
                    .protocol(JedisURIHelper.getRedisProtocol(uri)).build();
        }
        catch (RuntimeException e) {
            throw new IllegalArgumentException("Invalid UQP_REDIS_URI");
        }
        String rawNodes = env.getOrDefault("UQP_REDIS_SENTINEL_NODES", "").trim();
        if (rawNodes.isEmpty()) {
            return new JedisPooled(new PooledConnectionProvider(new HostAndPort(uri.getHost(), uri.getPort() == -1 ? 6379 : uri.getPort()), data, pool));
        }
        Set<HostAndPort> nodes = new LinkedHashSet<>();
        for (String item : rawNodes.split(",", -1)) {
            URI n = URI.create("redis://" + item.trim());
            if (n.getHost() == null || n.getPort() < 1 || n.getPort() > 65535 || n.getRawUserInfo() != null || !n.getRawPath().isEmpty()) {
                throw new IllegalArgumentException("UQP_REDIS_SENTINEL_NODES requires comma-separated host:port endpoints");
            }
            nodes.add(new HostAndPort(n.getHost(), n.getPort()));
        }
        String master = env.getOrDefault("UQP_REDIS_SENTINEL_MASTER", "mymaster").trim();
        String sentinelPass = env.containsKey("UQP_REDIS_SENTINEL_PASSWORD")
                ? (env.get("UQP_REDIS_SENTINEL_PASSWORD") == null || env.get("UQP_REDIS_SENTINEL_PASSWORD").isEmpty() ? null : env.get("UQP_REDIS_SENTINEL_PASSWORD"))
                : (password == null || password.isEmpty() ? null : password);
        JedisClientConfig sentinel = DefaultJedisClientConfig.builder().timeoutMillis(timeoutMs).password(sentinelPass).build();
        return new JedisSentineled(new SentineledConnectionProvider(master.isEmpty() ? "mymaster" : master, data, pool, nodes, sentinel));
    }

    private static boolean isDbReady(Jdbi jdbi)
    {
        if (jdbi == null) return true;
        try {
            return jdbi.withHandle(h -> h.getConnection().isValid(1));
        }
        catch (RuntimeException | SQLException e) {
            return false;
        }
    }

    private static boolean isRedisReady(UnifiedJedis redis)
    {
        if (redis == null) return true;
        try {
            return "PONG".equalsIgnoreCase(redis.ping());
        }
        catch (RuntimeException e) {
            return false;
        }
    }

    private static void setDefault(String key, String value)
    {
        if (System.getProperty(key) == null) System.setProperty(key, value);
    }
}
