package io.uqp.console;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.uqp.console.api.ApprovalHandler;
import io.uqp.console.api.AuditLog;
import io.uqp.console.api.ChangeHandler;
import io.uqp.console.api.DataSourceHandler;
import io.uqp.console.api.NetworkHandler;
import io.uqp.console.api.OverviewHandler;
import io.uqp.console.api.PersonRevocationHandler;
import io.uqp.console.api.ProtectionHandler;
import io.uqp.console.api.QuotaOverrideHandler;
import io.uqp.console.api.ResourceGroupHandler;
import io.uqp.console.api.Restorers;
import io.uqp.console.api.RuleHandler;
import io.uqp.console.api.ServiceAccountHandler;
import io.uqp.console.api.SessionHandler;
import io.uqp.console.api.SystemHealthHandler;
import io.uqp.console.api.TenantHandler;
import io.uqp.console.api.TrinoBackendHandler;
import io.uqp.console.api.TrinoBackstopHandler;
import io.uqp.console.api.TrinoRoutingHandler;
import io.uqp.console.api.UsageHandler;
import io.uqp.console.api.WorkspaceInternalHandler;
import io.uqp.console.auth.AccessGuard;
import io.uqp.console.auth.ConsoleOidcService;
import io.uqp.console.auth.ConsoleUsers;
import io.uqp.console.auth.InternalTokens;
import io.uqp.console.auth.SessionService;
import io.uqp.console.clients.EnterpriseDirectory;
import io.uqp.console.clients.GatewayClient;
import io.uqp.console.clients.SsoClient;
import io.javalin.Javalin;
import io.javalin.config.JavalinConfig;
import io.uqp.console.http.Response;
import io.uqp.console.http.Router;
import io.uqp.console.http.WebServer;
import io.uqp.console.tenant.TrinoBackstopWriter;
import io.uqp.console.tenant.TrinoInfoClient;
import org.jdbi.v3.core.Jdbi;
import org.jdbi.v3.core.JdbiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.http.HttpClient;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Consumer;

import static io.uqp.console.http.Router.Access.PUBLIC;

/**
 * uqp-console: the management console of the unified query platform (HTTP inside cluster behind Ingress TLS, or
 * direct HTTPS when {@code UQP_TLS_ENABLED=true}). It serves the UI
 * ({@code /ui/}), the management API for platform admins and tenant admins signed in with a console session
 * ({@code /api/v1/**}) and read-only endpoints for platform services, each with its own internal token
 * ({@code /internal/v1/**}). It writes configuration to the config database that the gateways reload on their own,
 * and each Trino cluster's backstop resource groups into Trino's resource-group database; it never orchestrates
 * containers.
 */
public final class ConsoleApp
{
    static {
        // Must run before the first logger is created. -D options given to the JVM still win.
        setDefault("org.slf4j.simpleLogger.logFile", "System.out");
        setDefault("org.slf4j.simpleLogger.showDateTime", "true");
        setDefault("org.slf4j.simpleLogger.dateTimeFormat", "yyyy-MM-dd'T'HH:mm:ss.SSSXXX");
        setDefault("org.slf4j.simpleLogger.showThreadName", "false");
        setDefault("org.slf4j.simpleLogger.defaultLogLevel", "info");
        setDefault("org.slf4j.simpleLogger.log.com.zaxxer.hikari", "warn");
    }

    private static final Logger log = LoggerFactory.getLogger(ConsoleApp.class);

    private ConsoleApp() {}

    public static void main(String[] args)
            throws Exception
    {
        ConsoleConfig config = ConsoleConfig.fromEnv();
        log.info("Starting uqp-console with {}", config);
        boolean tlsMode = config.tlsCertFile() != null && config.tlsKeyFile() != null;
        Consumer<JavalinConfig> listener = tlsMode
                ? WebServer.https(config.tlsCertFile(), config.tlsKeyFile(), config.port())
                : cfg -> {};
        InternalTokens internalTokens = new InternalTokens(config.internalTokensDir(), Clock.systemUTC());
        if (!internalTokens.present(InternalTokens.Caller.WORKSPACE)) {
            log.warn("No internal token in {}/{}: the workspace internal endpoints answer 401 until Secret uqp-internal-tokens is mounted",
                    config.internalTokensDir(), InternalTokens.Caller.WORKSPACE.file());
        }

        HikariDataSource dataSource = dataSource("uqp-console", config.dbUrl(), config.dbUser(), config.dbPassword(), 10, true);
        Jdbi jdbi = Jdbi.create(dataSource);
        SecretCrypto crypto = new SecretCrypto(config.masterKeyDir());
        SchemaMigration.migrate(dataSource, crypto, config.seedDemo());
        try {
            SecretReencryption.run(jdbi, crypto);
        }
        catch (RuntimeException e) {
            log.error("Re-encrypting stored credentials with the active master key failed; will retry at the next start", e);
        }
        ScheduledExecutorService maintenance = Maintenance.start(jdbi, config.seedDemo());

        // Trino's resource-group database, with the console's own account (rows of trino_rg only). The console still
        // starts when it cannot be reached; the backstop page then says so and saving retries the write.
        HikariDataSource trinoRgSource = dataSource("uqp-console-trino-rg", config.trinoRgDbUrl(), config.trinoRgDbUser(), config.trinoRgDbPassword(), 2, false);
        HttpClient tlsHttp = GatewayClient.httpClient(config.caCertFile());
        TrinoBackstopWriter backstop = new TrinoBackstopWriter(jdbi, Jdbi.create(trinoRgSource), null, 10, new TrinoInfoClient(tlsHttp));
        Thread.ofVirtual().name("trino-backstop-reconcile").start(backstop::reconcileAll);

        ServiceTokenService tokens = new ServiceTokenService(config.signKeyDir(), config.signKid());
        GatewayClient gateway = new GatewayClient(config.gatewayAnalyticUrl(), tlsHttp, tokens);
        java.util.function.Supplier<byte[]> sessionKey = sessionKeySupplier(config, crypto);
        SessionService sessions = new SessionService(sessionKey, config.admins(), Clock.systemUTC());
        ConsoleUsers users = new ConsoleUsers(jdbi, sessions::isPlatformAdmin);
        AccessGuard guard = new AccessGuard(sessions, internalTokens, users::of, s -> SessionService.isRevoked(jdbi, s));
        SsoClient sso = new SsoClient(config.ssoIntrospectUrl(), config.ssoAudience(), tlsHttp);
        EnterpriseDirectory directory = new EnterpriseDirectory(config.hrUrl(), config.authzUrl(), tlsHttp);

        ConsoleMetrics metrics = new ConsoleMetrics();
        Javalin server = WebServer.create(guard::check,
                router -> routes(router, config, jdbi, crypto, tokens, gateway, sessions, sso, directory, backstop, internalTokens, tlsHttp, metrics),
                listener,
                metrics);
        if (tlsMode) {
            server.start();
            log.info("uqp-console listening on HTTPS port {}; console admins: {}", config.port(), config.admins());
        }
        else {
            server.start(config.port());
            log.info("uqp-console listening on HTTP port {} (TLS offloaded to ingress); console admins: {}", config.port(), config.admins());
        }

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.stop();
            maintenance.shutdownNow();
            trinoRgSource.close();
            dataSource.close();
        }));
    }

    /** The whole HTTP surface of the console (the UI under /ui/ comes from WebServer). Registering touches no database, key file or network. */
    static void routes(
            Router router,
            ConsoleConfig config,
            Jdbi jdbi,
            SecretCrypto crypto,
            ServiceTokenService tokens,
            GatewayClient gateway,
            SessionService sessions,
            SsoClient sso,
            EnterpriseDirectory directory,
            TrinoBackstopWriter backstop)
    {
        routes(router, config, jdbi, crypto, tokens, gateway, sessions, sso, directory, backstop, null, null);
    }

    static void routes(
            Router router,
            ConsoleConfig config,
            Jdbi jdbi,
            SecretCrypto crypto,
            ServiceTokenService tokens,
            GatewayClient gateway,
            SessionService sessions,
            SsoClient sso,
            EnterpriseDirectory directory,
            TrinoBackstopWriter backstop,
            InternalTokens internalTokens,
            HttpClient plainHttp)
    {
        routes(router, config, jdbi, crypto, tokens, gateway, sessions, sso, directory, backstop, internalTokens, plainHttp, null);
    }

    static void routes(
            Router router,
            ConsoleConfig config,
            Jdbi jdbi,
            SecretCrypto crypto,
            ServiceTokenService tokens,
            GatewayClient gateway,
            SessionService sessions,
            SsoClient sso,
            EnterpriseDirectory directory,
            TrinoBackstopWriter backstop,
            InternalTokens internalTokens,
            HttpClient plainHttp,
            ConsoleMetrics metrics)
    {
        Map<String, String> health = Map.of("status", "ok", "service", "uqp-console");
        ConsoleMetrics activeMetrics = metrics != null ? metrics : new ConsoleMetrics();
        router.get("/healthz", PUBLIC, _ -> health)
                .get("/readyz", PUBLIC, _ -> configDatabaseReady(jdbi)
                        ? health
                        : Response.json(503, Map.of("status", "unavailable", "service", "uqp-console")))
                .get("/metrics", PUBLIC, _ -> Response.text(200, ConsoleMetrics.CONTENT_TYPE, activeMetrics.renderPrometheus(jdbi)))
                .get("/", PUBLIC, _ -> Response.redirect("/ui/"))
                .get("/index.html", PUBLIC, _ -> Response.redirect("/ui/"))
                .get("/ui", PUBLIC, _ -> Response.redirect("/ui/"));

        AuditLog audit = new AuditLog();
        Restorers restorers = new Restorers();
        ResourceGroupHandler groups = new ResourceGroupHandler(jdbi, audit);
        TenantHandler tenantHandler = new TenantHandler(jdbi, audit, groups, directory);
        QuotaOverrideHandler quotaOverrides = new QuotaOverrideHandler(jdbi, audit);
        ProtectionHandler protection = new ProtectionHandler(jdbi, audit);
        ConsoleOidcService oidcService = new ConsoleOidcService(
                config.oidc(), sso, plainHttp != null ? plainHttp : GatewayClient.httpClient(config.caCertFile()), sessions::signingKey);
        new SessionHandler(sessions, new ConsoleUsers(jdbi, sessions::isPlatformAdmin), sso, config.configReloadSeconds(), config.usageDayOffset(), activeMetrics, jdbi, oidcService).register(router);
        new OverviewHandler(jdbi, gateway, config.configReloadSeconds()).register(router);
        new SystemHealthHandler(jdbi, gateway, config.configReloadSeconds(), config.usageDayOffset()).register(router);
        tenantHandler.register(router, restorers);
        groups.register(router, restorers);
        new RuleHandler(jdbi, audit, directory, config.usageDayOffset(), Clock.systemUTC()).register(router, restorers);
        quotaOverrides.register(router, restorers);
        new UsageHandler(jdbi, audit, gateway).register(router);
        protection.register(router, restorers);
        new NetworkHandler(jdbi, audit).register(router, restorers);
        TrinoBackstopHandler backstopNumbers = new TrinoBackstopHandler(jdbi, audit, backstop);
        backstopNumbers.register(router, restorers);
        new TrinoBackendHandler(gateway, jdbi, audit, backstopNumbers).register(router);
        new TrinoRoutingHandler(jdbi, audit, directory, plainHttp, config.usageDayOffset(), Clock.systemUTC()).register(router, restorers);
        new ApprovalHandler(jdbi, audit, tenantHandler, groups, quotaOverrides, protection).register(router);
        new ServiceAccountHandler(jdbi, audit, tokens).register(router, restorers);
        new PersonRevocationHandler(jdbi, audit).register(router);
        new DataSourceHandler(jdbi, audit, crypto).register(router, restorers);
        new ChangeHandler(jdbi, audit, restorers).register(router);
        new WorkspaceInternalHandler(jdbi, new ConsoleUsers(jdbi, sessions::isPlatformAdmin), directory, gateway, config.configReloadSeconds(), config.usageDayOffset()).register(router);
    }

    private static java.util.function.Supplier<byte[]> sessionKeySupplier(ConsoleConfig config, SecretCrypto crypto)
    {
        java.nio.file.Path file = config.sessionKeyFile();
        if (file != null && java.nio.file.Files.isRegularFile(file)) {
            try {
                byte[] raw = java.nio.file.Files.readString(file, java.nio.charset.StandardCharsets.UTF_8).trim()
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                if (raw.length >= 16) {
                    log.info("Using dedicated shared session signing key from {}", file);
                    return () -> raw;
                }
            }
            catch (java.io.IOException e) {
                log.warn("Could not read UQP_SESSION_KEY_FILE {}; falling back to derived key: {}", file, e.toString());
            }
        }
        return () -> crypto.deriveKey(SessionService.KEY_LABEL);
    }

    private static boolean configDatabaseReady(Jdbi jdbi)
    {
        try {
            return jdbi.withHandle(handle -> handle.getConnection().isValid(1));
        }
        catch (JdbiException | SQLException _) {
            return false;
        }
    }

    /**
     * A HikariCP pool. Every TIMESTAMP(3) in uqp_gateway is UTC wall-clock time (the gateways read it that way), so
     * each session runs in UTC.
     *
     * @param failFast refuse to start when the database cannot be reached now
     */
    static HikariConfig hikariConfig(String name, String url, String user, String password, int size, boolean failFast)
    {
        HikariConfig hc = new HikariConfig();
        hc.setPoolName(name);
        hc.setJdbcUrl(url);
        hc.setUsername(user);
        hc.setPassword(password);
        hc.setMaximumPoolSize(size);
        hc.setConnectionTimeout(10_000);
        if (!failFast) {
            hc.setInitializationFailTimeout(-1);
        }
        if (url != null && url.trim().toLowerCase(Locale.ROOT).startsWith("jdbc:postgresql:")) {
            hc.addDataSourceProperty("connectTimeout", "5");
            hc.addDataSourceProperty("socketTimeout", "15");
            hc.addDataSourceProperty("options", "-c statement_timeout=15000");
        }
        hc.setConnectionInitSql("SET TIME ZONE 'UTC'");
        return hc;
    }

    static HikariDataSource dataSource(String name, String url, String user, String password, int size, boolean failFast)
    {
        return new HikariDataSource(hikariConfig(name, url, user, password, size, failFast));
    }

    private static void setDefault(String key, String value)
    {
        if (System.getProperty(key) == null) {
            System.setProperty(key, value);
        }
    }
}
