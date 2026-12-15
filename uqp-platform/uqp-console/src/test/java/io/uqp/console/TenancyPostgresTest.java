package io.uqp.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.javalin.Javalin;
import io.uqp.console.auth.AccessGuard;
import io.uqp.console.auth.ConsoleUsers;
import io.uqp.console.auth.InternalTokens;
import io.uqp.console.auth.SessionService;
import io.uqp.console.clients.EnterpriseDirectory;
import io.uqp.console.clients.GatewayClient;
import io.uqp.console.clients.SsoClient;
import io.uqp.console.http.Json;
import io.uqp.console.http.WebServer;
import io.uqp.console.tenant.TrinoBackstop;
import io.uqp.console.tenant.TrinoBackstopWriter;
import io.uqp.console.tenant.TrinoInfoClient;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.postgresql.ds.PGSimpleDataSource;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tenancy end to end against a real PostgreSQL 15 (LLD 11, 6.4, 8.3): the console's real router and handlers over HTTP,
 * a stand-in analytic gateway (backend and usage APIs), HR, and Trino coordinators answering {@code /v1/info}, and
 * Trino 484's own resource-group tables in a second database reached with a second connection, as in production. Runs
 * only when UQP_TEST_PG_URL (a server URL such as {@code jdbc:postgresql://host:5432/}) is set; each run creates two
 * new databases and drops them afterwards (kept when UQP_TEST_KEEP_DATABASES=1).
 */
@EnabledIfEnvironmentVariable(named = "UQP_TEST_PG_URL", matches = ".+")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class TenancyPostgresTest
{
    private static final String ROOT = "root_admin";
    private static final String LI = "li";
    private static final HttpClient CLIENT = HttpClient.newHttpClient();

    private static String configDb;
    private static String trinoDb;
    private static Jdbi server;
    private static PGSimpleDataSource configDatabase;
    private static Jdbi jdbi;
    private static Jdbi rg;
    private static SecretCrypto crypto;
    private static TrinoBackstopWriter writer;
    private static SessionService sessions;
    private static Javalin console;
    private static HttpServer fakes;
    private static HttpServer trinoLocal;
    private static HttpServer trinoBi2;
    private static String base;
    /** Running counts the stand-in gateway reports per tenant. */
    private static final Map<String, int[]> TENANT_COUNTS = new LinkedHashMap<>();

    private record Answer(int status, JsonNode json, String raw)
    {
        String code()
        {
            return json == null ? null : json.path("code").asText(null);
        }

        String field()
        {
            return json == null ? null : json.path("field").asText(null);
        }
    }

    @BeforeAll
    static void setUp()
            throws Exception
    {
        String serverUrl = System.getenv("UQP_TEST_PG_URL").replaceAll("/+$", "/");
        String user = System.getenv().getOrDefault("UQP_TEST_PG_USER", "postgres");
        String password = System.getenv().getOrDefault("UQP_TEST_PG_PASSWORD", "");
        String suffix = Long.toString(ThreadLocalRandom.current().nextLong(1L << 40), 36);
        configDb = "uqp_t_" + suffix;
        trinoDb = "trino_rg_" + suffix;
        server = Jdbi.create(serverUrl + "postgres", user, password);
        server.useHandle(h -> {
            h.execute("CREATE DATABASE " + configDb + " ENCODING 'UTF8'");
            h.execute("CREATE DATABASE " + trinoDb + " ENCODING 'UTF8'");
        });
        configDatabase = new PGSimpleDataSource();
        configDatabase.setURL(serverUrl + configDb);
        configDatabase.setUser(user);
        configDatabase.setPassword(password);
        configDatabase.setOptions("-c TimeZone=UTC");
        jdbi = Jdbi.create(configDatabase);
        PGSimpleDataSource rgDatabase = new PGSimpleDataSource();
        rgDatabase.setURL(serverUrl + trinoDb);
        rgDatabase.setUser(user);
        rgDatabase.setPassword(password);
        rgDatabase.setOptions("-c TimeZone=UTC");
        rg = Jdbi.create(rgDatabase);
        rg.useHandle(TenancyPostgresTest::createTrinoTables);

        trinoLocal = fakeTrino("uqp_local_trino");
        trinoBi2 = fakeTrino("trino_bi_2");
        fakes = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        fakes.createContext("/", TenancyPostgresTest::fakeGatewayAndHr);
        fakes.start();
        String fakeBase = "http://127.0.0.1:" + fakes.getAddress().getPort();

        // trino-gateway creates gateway_backend itself (its Flyway), here before the console's first start.
        jdbi.useHandle(h -> {
            h.execute("CREATE TABLE gateway_backend (name VARCHAR(256) PRIMARY KEY, routing_group VARCHAR(256), backend_url VARCHAR(256), external_url VARCHAR(256), active BOOLEAN)");
            h.createUpdate("INSERT INTO gateway_backend VALUES ('trino-local-1', 'adhoc', :u, :u, TRUE), ('trino-bi-1', 'bi', 'http://127.0.0.1:9', 'http://127.0.0.1:9', TRUE)")
                    .bind("u", "http://127.0.0.1:" + trinoLocal.getAddress().getPort())
                    .execute();
        });

        Path keys = Files.createTempDirectory("uqp-tenancy-keys");
        byte[] master = new byte[32];
        ThreadLocalRandom.current().nextBytes(master);
        Files.writeString(keys.resolve("v1.key"), Base64.getEncoder().encodeToString(master));
        Files.writeString(keys.resolve("active-version"), "1");
        var pair = KeyPairGenerator.getInstance("RSA");
        pair.initialize(2048);
        Files.writeString(keys.resolve("c1.key"), "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getMimeEncoder().encodeToString(pair.generateKeyPair().getPrivate().getEncoded()) + "\n-----END PRIVATE KEY-----\n");
        crypto = new SecretCrypto(keys);
        ServiceTokenService tokens = new ServiceTokenService(keys, "c1");

        SchemaMigration.migrate(configDatabase, crypto, true);
        assertEquals(0, SchemaMigration.migrate(configDatabase, crypto, true).migrationsExecuted, "a second start (or replica) changes nothing");

        ConsoleConfig config = new ConsoleConfig(0, "jdbc:postgresql://x/" + configDb, user, password, "jdbc:postgresql://x/" + trinoDb, user, password,
                keys, keys, "c1", keys.resolve("tls.crt"), keys.resolve("tls.key"), keys, fakeBase, keys.resolve("ca.crt"), fakeBase, "uqp-gateway",
                fakeBase, fakeBase, Set.of(ROOT), ZoneOffset.ofHours(8), 30, true);
        sessions = new SessionService(() -> master, config.admins(), Clock.systemUTC());
        ConsoleUsers users = new ConsoleUsers(jdbi, sessions::isPlatformAdmin);
        writer = new TrinoBackstopWriter(jdbi, rg, null, 2, new TrinoInfoClient(CLIENT));
        Path tokensDir = keys.resolve("internal-tokens");
        Files.createDirectories(tokensDir);
        Files.writeString(tokensDir.resolve("adapter"), "shared-adapter-token\n");
        Files.writeString(tokensDir.resolve("adapter-db-bi-1"), "bi-pool-token\n");
        Files.writeString(tokensDir.resolve("workspace"), "workspace-token\n");
        InternalTokens internalTokens = new InternalTokens(tokensDir, Clock.systemUTC());
        AccessGuard guard = new AccessGuard(sessions, internalTokens, users::of, s -> SessionService.isRevoked(jdbi, s));
        console = WebServer.create(guard::check,
                router -> ConsoleApp.routes(router, config, jdbi, crypto, tokens, new GatewayClient(fakeBase, CLIENT, tokens), sessions,
                        new SsoClient(fakeBase, "uqp-gateway", CLIENT), new EnterpriseDirectory(fakeBase, fakeBase, CLIENT), writer, internalTokens, CLIENT),
                _ -> {}).start("127.0.0.1", 0);
        base = "http://127.0.0.1:" + console.port();
    }

    @AfterAll
    static void tearDown()
    {
        if (console != null) {
            console.stop();
        }
        for (HttpServer s : new HttpServer[] {fakes, trinoLocal, trinoBi2}) {
            if (s != null) {
                s.stop(0);
            }
        }
        if (server != null && !"1".equals(System.getenv("UQP_TEST_KEEP_DATABASES"))) {
            server.useHandle(h -> {
                h.execute("DROP DATABASE IF EXISTS " + configDb + " WITH (FORCE)");
                h.execute("DROP DATABASE IF EXISTS " + trinoDb + " WITH (FORCE)");
            });
        }
    }

    // ------------------------------------------------------------------ stand-ins

    private static HttpServer fakeTrino(String environment)
            throws IOException
    {
        HttpServer s = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        s.createContext("/v1/info", ex -> reply(ex, 200, "{\"nodeVersion\":{\"version\":\"484\"},\"environment\":\"" + environment + "\",\"coordinator\":true}"));
        s.start();
        return s;
    }

    /** The analytic gateway's backend and usage APIs, HR and the permission center. */
    private static void fakeGatewayAndHr(HttpExchange ex)
            throws IOException
    {
        String path = ex.getRequestURI().getPath();
        String query = ex.getRequestURI().getQuery() == null ? "" : ex.getRequestURI().getQuery();
        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        switch (path) {
            case "/gateway/backend/all" -> reply(ex, 200, Json.write(jdbi.withHandle(h -> h.createQuery("SELECT * FROM gateway_backend ORDER BY name").mapToMap()
                    .map(r -> Map.of("name", r.get("name"), "proxyTo", r.get("backend_url"), "routingGroup", r.get("routing_group"),
                            "active", Boolean.TRUE.equals(r.get("active")) || Integer.valueOf(1).equals(r.get("active"))))
                    .list())));
            case "/gateway/backend/modify/add", "/gateway/backend/modify/update" -> {
                JsonNode b = Json.tryParse(body);
                jdbi.useHandle(h -> h.createUpdate(
                                "INSERT INTO gateway_backend (name, routing_group, backend_url, external_url, active) VALUES (:n, :g, :u, :u, :a) "
                                        + "ON CONFLICT (name) DO UPDATE SET routing_group = EXCLUDED.routing_group, backend_url = EXCLUDED.backend_url, "
                                        + "external_url = EXCLUDED.external_url, active = EXCLUDED.active")
                        .bind("n", b.path("name").asText()).bind("g", b.path("routingGroup").asText()).bind("u", b.path("proxyTo").asText())
                        .bind("a", b.path("active").asBoolean(true)).execute());
                reply(ex, 200, body);
            }
            case "/gateway/backend/modify/delete" -> {
                jdbi.useHandle(h -> h.createUpdate("DELETE FROM gateway_backend WHERE name = :n").bind("n", body.trim()).execute());
                reply(ex, 200, "{}");
            }
            case "/uqp/v1/usage" -> {
                if (query.startsWith("tenant=")) {
                    String tenant = query.substring("tenant=".length()).split("&", 2)[0];
                    int[] n = TENANT_COUNTS.getOrDefault(tenant, new int[] {0, 0});
                    reply(ex, 200, "{\"tenant\":\"" + tenant + "\",\"trinoConcurrency\":" + n[0] + ",\"sparkConcurrency\":" + n[1] + "}");
                }
                else {
                    reply(ex, 200, "{\"groupConcurrency\":3,\"trinoGroupConcurrency\":1,\"cpu1dMs\":5,\"cpu7dMs\":9,\"spark1dMs\":10,\"spark7dMs\":40,\"sparkPoolConcurrency\":2}");
                }
            }
            case "/uqp/v1/usage/reset" -> reply(ex, 200, "{\"clearedMs\":0}");
            case "/uqp/v1/slots/release" -> reply(ex, 200, "{\"released\":true}");
            default -> {
                if (path.startsWith("/employees/")) {
                    List<String> dept = switch (path.substring("/employees/".length())) {
                        case "zhang" -> List.of("D0", "D1", "D12");
                        case "wang" -> List.of("D0", "D12");
                        case "alice" -> List.of("D0", "D2");
                        default -> null;
                    };
                    reply(ex, dept == null ? 404 : 200, dept == null ? "{}" : Json.write(Map.of("deptPath", dept)));
                }
                else if (path.startsWith("/accounts/")) {
                    reply(ex, 200, "{\"roles\":[]}");
                }
                else {
                    reply(ex, 404, "{}");
                }
            }
        }
    }

    private static void reply(HttpExchange ex, int status, String body)
            throws IOException
    {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    /** Trino 484's PostgreSQL resource-group tables (its Flyway migrations V01–V10) and the tree uqp-postgres-setup seeds. */
    private static void createTrinoTables(Handle h)
    {
        h.execute("""
                CREATE TABLE resource_groups (
                  resource_group_id BIGSERIAL PRIMARY KEY, name VARCHAR(250) NOT NULL, soft_memory_limit VARCHAR(128) NULL,
                  max_queued INT NOT NULL, soft_concurrency_limit INT NULL, hard_concurrency_limit INT NOT NULL, scheduling_policy VARCHAR(128) NULL,
                  scheduling_weight INT NULL, jmx_export BOOLEAN NULL, soft_cpu_limit VARCHAR(128) NULL, hard_cpu_limit VARCHAR(128) NULL,
                  parent BIGINT NULL, environment VARCHAR(128) NULL, hard_physical_data_scan_limit VARCHAR(128),
                  FOREIGN KEY (parent) REFERENCES resource_groups (resource_group_id) ON DELETE CASCADE)
                """);
        h.execute("""
                CREATE TABLE selectors (
                  resource_group_id BIGINT NOT NULL, priority BIGINT NOT NULL, user_regex VARCHAR(512), source_regex VARCHAR(512),
                  query_type VARCHAR(512), client_tags VARCHAR(512), selector_resource_estimate VARCHAR(1024), user_group_regex VARCHAR(2048),
                  id BIGSERIAL PRIMARY KEY, original_user_regex VARCHAR(512), authenticated_user_regex VARCHAR(512),
                  query_text_regex VARCHAR(1024),
                  FOREIGN KEY (resource_group_id) REFERENCES resource_groups (resource_group_id) ON DELETE CASCADE)
                """);
        h.useTransaction(tx -> {
            long root = tx.createQuery("INSERT INTO resource_groups (name, soft_memory_limit, max_queued, hard_concurrency_limit, scheduling_policy, environment) "
                    + "VALUES ('global', '560MB', 100, 16, 'weighted', 'uqp_local_trino') RETURNING resource_group_id").mapTo(Long.class).one();
            tx.execute("INSERT INTO resource_groups (name, soft_memory_limit, max_queued, hard_concurrency_limit, scheduling_policy, scheduling_weight, parent, environment) VALUES "
                    + "('analytic', '420MB', 60, 12, 'fair', 3, " + root + ", 'uqp_local_trino'), ('serving', '210MB', 20, 6, 'fair', 2, " + root + ", 'uqp_local_trino'),"
                    + "('other', '70MB', 10, 2, 'fair', 1, " + root + ", 'uqp_local_trino')");
            tx.execute("INSERT INTO selectors (resource_group_id, priority, client_tags) "
                    + "SELECT resource_group_id, 50, '[\"uqp.wl=ETL\"]' FROM resource_groups WHERE name = 'analytic' UNION ALL "
                    + "SELECT resource_group_id, 40, '[\"uqp.wl=AGENT\"]' FROM resource_groups WHERE name = 'analytic' UNION ALL "
                    + "SELECT resource_group_id, 30, '[\"uqp.wl=ADHOC\"]' FROM resource_groups WHERE name = 'analytic' UNION ALL "
                    + "SELECT resource_group_id, 20, '[\"uqp.wl=SERVING\"]' FROM resource_groups WHERE name = 'serving' UNION ALL "
                    + "SELECT resource_group_id, 1, NULL FROM resource_groups WHERE name = 'other'");
        });
    }

    // ------------------------------------------------------------------ helpers

    private static Answer call(String user, String method, String path, Object body)
            throws Exception
    {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(Json.write(body)));
        if (body != null) {
            b.header("Content-Type", "application/json");
        }
        if (user != null) {
            b.header("Cookie", SessionService.COOKIE_NAME + "=" + sessions.encode(sessions.start(user)));
        }
        HttpResponse<String> r = CLIENT.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        return new Answer(r.statusCode(), Json.tryParse(r.body()), r.body());
    }

    private static Answer root(String method, String path, Object body)
            throws Exception
    {
        return call(ROOT, method, path, body);
    }

    private static Answer li(String method, String path, Object body)
            throws Exception
    {
        return call(LI, method, path, body);
    }

    private static void ok(Answer a)
    {
        assertTrue(a.status() == 200, "expected 200, got " + a.status() + " " + a.json());
    }

    private static void refused(Answer a, int status, String code)
    {
        assertEquals(status, a.status(), String.valueOf(a.json()));
        if (code != null) {
            assertEquals(code, a.code(), String.valueOf(a.json()));
        }
        assertTrue(a.json().path("message").asText("").length() > 4, "a plain-Chinese reason: " + a.json());
    }

    private static int count(String sql)
    {
        return jdbi.withHandle(h -> h.createQuery(sql).mapTo(Integer.class).one());
    }

    private static String text(String sql)
    {
        return jdbi.withHandle(h -> h.createQuery(sql).mapTo(String.class).findOne().orElse(null));
    }

    private static List<String> names(JsonNode array, String field)
    {
        List<String> out = new ArrayList<>();
        array.forEach(n -> out.add(n.path(field).asText()));
        return out;
    }

    private static long lastChange(String type, String id, String action)
    {
        return jdbi.withHandle(h -> h.createQuery("SELECT MAX(id) FROM uqp_console_audit WHERE target_type = :t AND target_id = :i AND action = :a")
                .bind("t", type).bind("i", id).bind("a", action).mapTo(Long.class).one());
    }

    @Test
    @Order(22)
    void tenantExtraGrantsAreScopedSerializedAndAudited()
            throws Exception
    {
        String path = "/api/v1/quota-overrides";
        jdbi.useTransaction(h -> {
            for (String tenant : List.of("qextra", "qextraother")) {
                h.execute("INSERT INTO uqp_tenant (id, name, updated_by, updated_at) VALUES (?, ?, 'root', CURRENT_TIMESTAMP)", tenant, tenant);
            }
            h.execute("INSERT INTO uqp_tenant_admin (tenant, account) VALUES ('qextra', ?)", LI);
        });
        Map<String, Object> grant = Map.of("tenant", "qextra", "engine", "trino", "account", "alice",
                "extraConcurrency", 2, "ttlSeconds", 3600, "reason", "backfill");
        refused(li("POST", path, grant), 403, "PLATFORM_ADMIN_ONLY");
        for (Map<String, Object> changes : List.<Map<String, Object>>of(Map.of("extraConcurrency", 0),
                Map.of("engine", "mysql"), Map.of("account", "a".repeat(129)), Map.of("ttlSeconds", 1),
                Map.of("reason", ""), Map.of("resourceGroup", "rg_default"), Map.of("maxConcurrency", 8))) {
            var invalid = new LinkedHashMap<>(grant);
            invalid.putAll(changes);
            refused(root("POST", path, invalid), 400, "VALIDATION_FAILED");
        }

        long id;
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            CountDownLatch start = new CountDownLatch(1);
            var first = workers.submit(() -> { start.await(); return root("POST", path, grant); });
            var second = workers.submit(() -> { start.await(); return root("POST", path, grant); });
            start.countDown();
            Answer a = first.get(30, TimeUnit.SECONDS);
            Answer b = second.get(30, TimeUnit.SECONDS);
            Answer winner = a.status() == 409 ? b : a;
            ok(winner);
            refused(a.status() == 409 ? a : b, 409, "ACTIVE_TENANT_EXTRA");
            id = winner.json().path("id").asLong();
        }
        assertTrue(id > 0);
        Answer visible = li("GET", path + "?tenant=qextra", null);
        ok(visible);
        JsonNode row = visible.json().path("overrides").get(0);
        assertEquals(id, row.path("id").asLong());
        assertEquals("trino", row.path("engine").asText());
        assertEquals("qextra", row.path("tenant").asText());
        assertEquals(2, row.path("extraConcurrency").asInt());
        var other = new LinkedHashMap<>(grant);
        other.put("tenant", "qextraother");
        ok(root("POST", path, other));
        refused(li("GET", path + "?tenant=qextraother", null), 403, "NOT_YOUR_TENANT");
        assertFalse(names(li("GET", path, null).json().get("overrides"), "tenant").contains("qextraother"));
        Answer overview = li("GET", "/api/v1/overview?tenant=qextra", null);
        ok(overview);
        assertEquals(1, overview.json().path("counts").path("activeOverrides").asInt());
        refused(li("DELETE", path + "/" + id, null), 403, "PLATFORM_ADMIN_ONLY");
        long created = lastChange("quota-override", Long.toString(id), "CREATE");
        refused(li("POST", "/api/v1/changes/" + created + "/restore", null), 403, "PLATFORM_ADMIN_ONLY");
        ok(root("DELETE", path + "/" + id, null));
        long deleted = lastChange("quota-override", Long.toString(id), "DELETE");
        String restore = "/api/v1/changes/" + deleted + "/restore";
        refused(li("POST", restore, null), 403, "PLATFORM_ADMIN_ONLY");
        assertEquals(1, count("SELECT count(*) FROM uqp_tenant_quota_protection WHERE tenant='qextra' AND engine='trino'"));

        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            CountDownLatch start = new CountDownLatch(1);
            var restoring = workers.submit(() -> { start.await(); return root("POST", restore, null); });
            var creating = workers.submit(() -> { start.await(); return root("POST", path, grant); });
            start.countDown();
            Answer restored = restoring.get(30, TimeUnit.SECONDS);
            Answer fresh = creating.get(30, TimeUnit.SECONDS);
            ok(restored.status() == 409 ? fresh : restored);
            refused(restored.status() == 409 ? restored : fresh, 409, "ACTIVE_TENANT_EXTRA");
        }
        long activeId = Long.parseLong(text("SELECT id FROM uqp_quota_override WHERE grant_tenant='qextra'"));
        jdbi.useHandle(h -> h.execute("UPDATE uqp_quota_override SET expires_at=(CURRENT_TIMESTAMP AT TIME ZONE 'UTC') - INTERVAL '1 minute' WHERE id=?", activeId));
        assertEquals(0, li("GET", path + "?tenant=qextra", null).json().path("overrides").size());
        ok(root("POST", path, grant));
        assertEquals(1, count("SELECT count(*) FROM uqp_tenant_quota_protection WHERE tenant='qextra' AND engine='trino'"));
        Answer legacy = root("POST", path, Map.of("resourceGroup", "rg_default", "maxConcurrency", 9, "ttlSeconds", 60));
        ok(legacy);
        ok(root("DELETE", path + "/" + legacy.json().path("id").asLong(), null));
        Answer removed = root("DELETE", "/api/v1/tenants/qextra", null);
        ok(removed);
        assertEquals(2, removed.json().path("deletedOverrides").size());
        assertEquals(0, count("SELECT count(*) FROM uqp_tenant_quota_protection WHERE tenant='qextra'"));
        assertEquals(1, count("SELECT count(*) FROM uqp_tenant_quota_protection WHERE tenant='qextraother'"));
    }

    @Test
    @Order(23)
    void sharedTenantGrantCoexistsWithNamedGrantsAndRestoresAsNull()
            throws Exception
    {
        String path = "/api/v1/quota-overrides";
        jdbi.useTransaction(h -> {
            h.execute("INSERT INTO uqp_tenant (id, name, updated_by, updated_at) VALUES ('qshared', 'shared test', 'root', CURRENT_TIMESTAMP)");
            h.execute("INSERT INTO uqp_tenant_admin (tenant, account) VALUES ('qshared', ?)", LI);
        });
        Map<String, Object> shared = Map.of("tenant", "qshared", "engine", "trino", "extraConcurrency", 4,
                "ttlSeconds", 3600, "reason", "team backfill");
        var explicitNull = new LinkedHashMap<>(shared);
        explicitNull.put("account", null);
        var blank = new LinkedHashMap<>(shared);
        blank.put("account", " \t\u3000 ");
        refused(li("POST", path, shared), 403, "PLATFORM_ADMIN_ONLY");
        var misspelled = new LinkedHashMap<>(shared);
        misspelled.put("acount", "alice");
        Answer typo = root("POST", path, misspelled);
        refused(typo, 400, "VALIDATION_FAILED");
        assertEquals("acount", typo.field());
        assertEquals(0, count("SELECT count(*) FROM uqp_quota_override WHERE grant_tenant='qshared'"));

        String id;
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            CountDownLatch start = new CountDownLatch(1);
            var a = workers.submit(() -> { start.await(); return root("POST", path, shared); });
            var b = workers.submit(() -> { start.await(); return root("POST", path, explicitNull); });
            var c = workers.submit(() -> { start.await(); return root("POST", path, blank); });
            start.countDown();
            List<Answer> answers = List.of(a.get(30, TimeUnit.SECONDS), b.get(30, TimeUnit.SECONDS), c.get(30, TimeUnit.SECONDS));
            assertEquals(2, answers.stream().filter(r -> r.status() == 409 && "ACTIVE_TENANT_EXTRA".equals(r.code())).count());
            Answer winner = answers.stream().filter(r -> r.status() != 409).findFirst().orElseThrow();
            ok(winner);
            id = winner.json().path("id").asText();
        }
        JsonNode listed = li("GET", path + "?tenant=qshared", null).json().get("overrides").get(0);
        assertEquals(id, listed.path("id").asText());
        assertTrue(listed.path("account").isNull());
        for (String name : List.of("alice", "bob")) {
            var person = new LinkedHashMap<>(shared);
            person.put("account", name);
            ok(root("POST", path, person));
        }
        var spark = new LinkedHashMap<>(shared);
        spark.put("engine", "spark");
        ok(root("POST", path, spark));
        refused(li("DELETE", path + "/" + id, null), 403, "PLATFORM_ADMIN_ONLY");
        ok(root("DELETE", path + "/" + id, null));
        long deletion = lastChange("quota-override", id, "DELETE");
        String restore = "/api/v1/changes/" + deletion + "/restore";
        assertTrue(Json.MAPPER.readTree(text("SELECT detail_json FROM uqp_console_audit WHERE id=" + deletion))
                .path("before").path("account").isNull());
        refused(li("POST", restore, null), 403, "PLATFORM_ADMIN_ONLY");
        Answer replacement = root("POST", path, blank);
        ok(replacement);
        refused(root("POST", restore, null), 409, "ACTIVE_TENANT_EXTRA");
        ok(root("DELETE", path + "/" + replacement.json().path("id").asLong(), null));
        ok(root("POST", restore, null));
        assertEquals(1, count("SELECT count(*) FROM uqp_quota_override WHERE id=" + id + " AND account IS NULL AND engine='trino'"));
        assertEquals(2, count("SELECT count(*) FROM uqp_quota_override WHERE grant_tenant='qshared' AND account IN ('alice','bob')"));
        assertEquals(1, count("SELECT count(*) FROM uqp_quota_override WHERE grant_tenant='qshared' AND account IS NULL AND engine='spark'"));
        ok(root("DELETE", "/api/v1/tenants/qshared", null));
    }

    private static Map<String, Object> bi(Object... more)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < more.length; i += 2) {
            m.put((String) more[i], more[i + 1]);
        }
        return m;
    }

    // ------------------------------------------------------------------ start

    @Test
    @Order(0)
    void readinessTracksTheConfigDatabaseWhileLivenessStaysUp()
            throws Exception
    {
        ok(call(null, "GET", "/readyz", null));
        server.useHandle(h -> h.execute("ALTER DATABASE " + configDb + " ALLOW_CONNECTIONS false"));
        try {
            Answer unavailable = call(null, "GET", "/readyz", null);
            assertEquals(503, unavailable.status());
            assertEquals("unavailable", unavailable.json().path("status").asText());
            ok(call(null, "GET", "/healthz", null));
        }
        finally {
            server.useHandle(h -> h.execute("ALTER DATABASE " + configDb + " ALLOW_CONNECTIONS true"));
        }
        ok(call(null, "GET", "/readyz", null));
    }

    @Test
    @Order(1)
    void startCreatesTheTenancyTablesAndBringsThePublicTenantUpToDate()
    {
        assertEquals(1, count("SELECT COUNT(*) FROM uqp_tenant WHERE id = 'public' AND trino_quota = 1000 AND spark_quota = 1000"));
        assertEquals("public", text("SELECT tenant FROM uqp_resource_group WHERE name = 'rg_default'"), "existing groups land in the public tenant");
        assertEquals("public", text("SELECT tenant FROM uqp_service_account WHERE account = 'svc_etl_orders'"));
        assertEquals(2, count("SELECT COUNT(*) FROM uqp_tenant_allow WHERE tenant = 'public' AND ((kind = 'TRINO' AND target = 'adhoc') OR (kind = 'SPARK' AND target = 'pool-a'))"),
                "the public allow-list covers what its groups use");
        assertEquals(1, count("SELECT COUNT(*) FROM uqp_query_ceiling WHERE id = 1 AND trino_max_run_time_sec = 86400 AND spark_max_run_time_sec = 10800"));
        assertEquals(1, count("SELECT COUNT(*) FROM uqp_resource_group WHERE tenant = 'public' AND is_default = 1"));
    }

    // ------------------------------------------------------------------ tenants

    @Test
    @Order(2)
    void onlyPlatformAdminsCreateATenantInOneSaveWithItsDefaultGroup()
            throws Exception
    {
        refused(li("GET", "/api/v1/tenants", null), 403, "NOT_ADMIN");

        Map<String, Object> body = bi("id", "bi", "name", "商业智能", "trinoQuota", 2, "sparkQuota", 1, "trinoGroups", List.of("bi"),
                "sparkPools", List.of("pool-a"), "admins", List.of(LI), "defaultGroup", Map.of("maxConcurrency", 5));
        Answer created = root("POST", "/api/v1/tenants", body);
        ok(created);
        assertEquals("rg_bi", created.json().path("defaultResourceGroup").asText());
        assertEquals(1, count("SELECT COUNT(*) FROM uqp_resource_group WHERE name = 'rg_bi' AND tenant = 'bi' AND is_default = 1 AND trino_group = 'bi'"
                + " AND spark_pool = 'pool-a' AND max_concurrency = 5"), "prefilled from the allow-list and the platform defaults");
        assertEquals(1, count("SELECT COUNT(*) FROM uqp_tenant_admin WHERE tenant = 'bi' AND account = 'li'"));
        assertEquals(1, count("SELECT COUNT(*) FROM uqp_console_audit WHERE target_type = 'tenant' AND target_id = 'bi' AND action = 'CREATE' AND tenant = 'bi'"));
        assertEquals(1, count("SELECT COUNT(*) FROM uqp_console_audit WHERE target_type = 'resource-group' AND target_id = 'rg_bi' AND tenant = 'bi'"));

        refused(root("POST", "/api/v1/tenants", body), 409, "NAME_TAKEN");
        Map<String, Object> bad = new LinkedHashMap<>(body);
        bad.put("id", "Bi");
        assertEquals("id", root("POST", "/api/v1/tenants", bad).field());
        bad.put("id", "ads2");
        bad.put("trinoGroups", List.of("nowhere"));
        assertEquals("trinoGroups", root("POST", "/api/v1/tenants", bad).field(), "a forwarding group without Trino clusters");
        bad.put("trinoGroups", List.of("bi"));
        bad.put("sparkPools", List.of("pool-z"));
        assertEquals("sparkPools", root("POST", "/api/v1/tenants", bad).field());
        bad.put("sparkPools", List.of());
        bad.put("defaultGroup", Map.of("trinoGroup", "adhoc"));
        Answer group = root("POST", "/api/v1/tenants", bad);
        assertEquals("defaultGroup.trinoGroup", group.field(), "the default group must use the allow-list: " + group.json());
        assertEquals(0, count("SELECT COUNT(*) FROM uqp_tenant WHERE id = 'ads2'"), "nothing of a refused save is kept");

        refused(li("POST", "/api/v1/tenants", bi("id", "ads3", "name", "x", "trinoQuota", 1, "sparkQuota", 1, "trinoGroups", List.of("bi"))), 403, "PLATFORM_ADMIN_ONLY");
    }

    @Test
    @Order(3)
    void aTenantAdminSeesOnlyHisTenantsAsTheAdminListSaysNow()
            throws Exception
    {
        Answer list = li("GET", "/api/v1/tenants", null);
        ok(list);
        assertEquals(List.of("bi"), names(list.json().path("tenants"), "id"));
        assertFalse(list.json().path("canEdit").asBoolean());
        assertTrue(list.json().path("targets").isMissingNode(), "the choices of forwarding groups are the platform's");
        refused(li("GET", "/api/v1/tenants/public", null), 403, "NOT_YOUR_TENANT");
        ok(li("GET", "/api/v1/tenants/bi", null));

        ok(root("PUT", "/api/v1/tenants/bi", bi("admins", List.of())));
        refused(li("GET", "/api/v1/tenants", null), 403, "NOT_ADMIN");
        ok(root("PUT", "/api/v1/tenants/bi", bi("admins", List.of(LI))));
        ok(li("GET", "/api/v1/tenants", null));
    }

    @Test
    @Order(4)
    void quotasAndAllowListAreSavedAndATargetInUseStaysOnTheList()
            throws Exception
    {
        ok(root("PUT", "/api/v1/tenants/bi", bi("trinoQuota", 7, "sparkQuota", 0)));
        assertEquals(1, count("SELECT COUNT(*) FROM uqp_tenant WHERE id = 'bi' AND trino_quota = 7 AND spark_quota = 0"));
        Answer inUse = root("PUT", "/api/v1/tenants/bi", bi("trinoGroups", List.of("adhoc")));
        refused(inUse, 409, "IN_USE");
        assertEquals("rg_bi", inUse.json().path("resourceGroups").path(0).asText());
        refused(root("PUT", "/api/v1/tenants/bi", bi("sparkPools", List.of())), 409, "IN_USE");
        ok(root("PUT", "/api/v1/tenants/bi", bi("trinoGroups", List.of("bi", "adhoc"))));
        assertEquals(2, count("SELECT COUNT(*) FROM uqp_tenant_allow WHERE tenant = 'bi' AND kind = 'TRINO'"));
        refused(li("PUT", "/api/v1/tenants/bi", bi("trinoQuota", 100)), 403, "PLATFORM_ADMIN_ONLY");
        refused(root("PUT", "/api/v1/tenants/nope", bi("trinoQuota", 1)), 404, null);
    }

    // ------------------------------------------------------------------ resource groups and rules

    @Test
    @Order(5)
    void resourceGroupsStayInTheirTenantAndUseOnlyAllowListedTargets()
            throws Exception
    {
        ok(li("POST", "/api/v1/resource-groups", bi("name", "rg_bi_etl", "tenant", "bi", "trinoGroup", "adhoc", "maxConcurrency", 3)));
        assertEquals("bi", text("SELECT tenant FROM uqp_resource_group WHERE name = 'rg_bi_etl'"));
        assertEquals(0, count("SELECT is_default FROM uqp_resource_group WHERE name = 'rg_bi_etl'"), "the tenant already has its default group");

        refused(li("POST", "/api/v1/resource-groups", bi("name", "rg_bi_x", "tenant", "public", "trinoGroup", "adhoc")), 403, "NOT_YOUR_TENANT");
        assertEquals("tenant", li("POST", "/api/v1/resource-groups", bi("name", "rg_bi_x", "trinoGroup", "adhoc")).field(), "creates name the tenant");
        refused(li("POST", "/api/v1/resource-groups", bi("name", "rg_default", "tenant", "bi", "trinoGroup", "bi")), 409, "NAME_TAKEN");
        assertEquals("trinoGroup", li("POST", "/api/v1/resource-groups", bi("name", "rg_bi_y", "tenant", "bi", "trinoGroup", "zz")).field());
        assertEquals("sparkPool", li("POST", "/api/v1/resource-groups", bi("name", "rg_bi_y", "tenant", "bi", "trinoGroup", "bi", "sparkPool", "pool-q")).field());
        refused(li("PUT", "/api/v1/resource-groups", bi("name", "rg_default", "maxConcurrency", 1)), 403, "NOT_YOUR_TENANT");
        assertEquals("tenant", li("PUT", "/api/v1/resource-groups", bi("name", "rg_bi_etl", "tenant", "public")).field(), "an update never moves a group");
        refused(li("PUT", "/api/v1/resource-groups", bi("name", "rg_missing")), 404, null);

        Answer list = li("GET", "/api/v1/resource-groups", null);
        assertEquals(List.of("rg_bi", "rg_bi_etl"), names(list.json().path("resourceGroups"), "name"));
        refused(li("GET", "/api/v1/resource-groups?tenant=public", null), 403, "NOT_YOUR_TENANT");
        refused(li("DELETE", "/api/v1/resource-groups/rg_bi", null), 409, "IN_USE");
        refused(li("POST", "/api/v1/resource-groups/rg_bi_etl/move", bi("tenant", "public")), 403, "PLATFORM_ADMIN_ONLY");
        ok(li("GET", "/api/v1/resource-groups/rg_bi_etl/effective", null));
        refused(li("GET", "/api/v1/resource-groups/rg_default/effective", null), 403, null);
    }

    @Test
    @Order(6)
    void rulesBelongToTheirGroupsTenantWithPrioritiesUniqueWithinIt()
            throws Exception
    {
        assertEquals(1, count("SELECT COUNT(*) FROM uqp_rg_rule WHERE priority = 10"), "the public tenant's demo rule");
        ok(li("POST", "/api/v1/rules", bi("priority", 10, "resourceGroup", "rg_bi_etl", "accounts", List.of("wang"))));
        Answer taken = li("POST", "/api/v1/rules", bi("priority", 10, "resourceGroup", "rg_bi"));
        refused(taken, 409, "PRIORITY_TAKEN");
        refused(li("POST", "/api/v1/rules", bi("priority", 20, "resourceGroup", "rg_vip")), 403, "NOT_YOUR_TENANT");
        long publicRule = jdbi.withHandle(h -> h.createQuery("SELECT id FROM uqp_rg_rule WHERE resource_group = 'rg_vip'").mapTo(Long.class).one());
        refused(li("PUT", "/api/v1/rules/" + publicRule, bi("priority", 11)), 403, "NOT_YOUR_TENANT");
        long biRule = jdbi.withHandle(h -> h.createQuery("SELECT id FROM uqp_rg_rule WHERE resource_group = 'rg_bi_etl'").mapTo(Long.class).one());
        refused(li("PUT", "/api/v1/rules/" + biRule, bi("resourceGroup", "rg_vip")), 403, "NOT_YOUR_TENANT");

        Answer list = li("GET", "/api/v1/rules", null);
        assertEquals(List.of("bi"), names(list.json().path("rules"), "tenant"));
        assertEquals(2, root("GET", "/api/v1/rules", null).json().path("rules").size());
    }

    @Test
    @Order(7)
    void previewFindsTheTenantFirstAndMatchesOnlyItsRules()
            throws Exception
    {
        ok(root("POST", "/api/v1/tenants/bi/members", bi("kind", "DEPT", "value", "D12")));
        Answer zhang = li("POST", "/api/v1/rules/preview", bi("account", "zhang"));
        ok(zhang);
        assertEquals("bi", zhang.json().path("tenant").asText(), "the deepest department with a tenant");
        assertEquals("rg_bi", zhang.json().path("resourceGroup").asText());
        assertEquals("DEFAULT", zhang.json().path("reason").asText());
        Answer wang = li("POST", "/api/v1/rules/preview", bi("account", "wang"));
        assertEquals("rg_bi_etl", wang.json().path("resourceGroup").asText());
        refused(li("POST", "/api/v1/rules/preview", bi("account", "alice")), 403, "NOT_YOUR_TENANT");
        Answer alice = root("POST", "/api/v1/rules/preview", bi("account", "alice"));
        assertEquals("public", alice.json().path("tenant").asText());
        assertEquals("rg_default", alice.json().path("resourceGroup").asText(), "the public tenant's own default group");
        Answer vip = root("POST", "/api/v1/rules/preview", bi("account", "vip_admin"));
        assertEquals("rg_vip", vip.json().path("resourceGroup").asText(), "unknown to HR: the public tenant and its rules");
    }

    // ------------------------------------------------------------------ members and service accounts

    @Test
    @Order(8)
    void aDepartmentOrPersonBelongsToOneTenantWithADefaultGroup()
            throws Exception
    {
        refused(root("POST", "/api/v1/tenants/bi/members", bi("kind", "DEPT", "value", "D12")), 409, "ALREADY_EXISTS");
        ok(root("POST", "/api/v1/tenants", bi("id", "ads", "name", "广告", "trinoQuota", 3, "sparkQuota", 0, "trinoGroups", List.of("bi"))));
        Answer taken = root("POST", "/api/v1/tenants/ads/members", bi("kind", "DEPT", "value", "D12"));
        refused(taken, 409, "MEMBER_TAKEN");
        assertEquals("bi", taken.json().path("tenant").asText());
        ok(root("PUT", "/api/v1/tenants/ads/members", bi("kind", "DEPT", "value", "D12")));
        assertEquals("ads", text("SELECT tenant FROM uqp_tenant_member WHERE kind = 'DEPT' AND value = 'D12'"));
        ok(root("PUT", "/api/v1/tenants/bi/members", bi("kind", "DEPT", "value", "D12")));

        jdbi.useHandle(h -> h.execute("UPDATE uqp_resource_group SET is_default = 0 WHERE name = 'rg_ads'"));
        refused(root("POST", "/api/v1/tenants/ads/members", bi("kind", "PERSON", "value", "zhao")), 409, "NO_DEFAULT_GROUP");
        refused(li("POST", "/api/v1/service-accounts", bi("account", "svc_ads_job", "tenant", "ads")), 403, "NOT_YOUR_TENANT");
        refused(root("POST", "/api/v1/service-accounts", bi("account", "svc_ads_job", "tenant", "ads")), 409, "NO_DEFAULT_GROUP");
        jdbi.useHandle(h -> h.execute("UPDATE uqp_resource_group SET is_default = 1 WHERE name = 'rg_ads'"));
        refused(li("POST", "/api/v1/tenants/bi/members", bi("kind", "PERSON", "value", "zhao")), 403, "PLATFORM_ADMIN_ONLY");

        // MySQL compares tenant ids without case: BI must not pass for bi, nor PUBLIC for the protected public tenant.
        refused(root("POST", "/api/v1/tenants/BI/members", bi("kind", "PERSON", "value", "zhao")), 404, "NOT_FOUND");
        refused(root("PUT", "/api/v1/tenants/BI", bi("trinoQuota", 9)), 404, "NOT_FOUND");
        refused(root("DELETE", "/api/v1/tenants/PUBLIC", null), 404, "NOT_FOUND");
        Answer group = root("POST", "/api/v1/resource-groups", bi("name", "rg_case", "tenant", "BI", "trinoGroup", "bi"));
        refused(group, 400, "VALIDATION_FAILED");
        assertEquals("tenant", group.field());
        assertEquals(0, count("SELECT COUNT(*) FROM uqp_tenant_member WHERE value = 'zhao'"));
        assertEquals(0, count("SELECT COUNT(*) FROM uqp_resource_group WHERE name = 'rg_case'"));
        assertEquals(7, count("SELECT trino_quota FROM uqp_tenant WHERE id = 'bi'"));
    }

    @Test
    @Order(29)
    void onlyPlatformAdminsCanGrantAndRevokeServingAccess()
            throws Exception
    {
        jdbi.useTransaction(h -> {
            h.execute("INSERT INTO uqp_tenant (id, name, updated_by, updated_at) VALUES ('webgrant', 'web grant', 'root', CURRENT_TIMESTAMP)");
            h.execute("INSERT INTO uqp_tenant_admin (tenant, account) VALUES ('webgrant', 'web_admin')");
            h.execute("INSERT INTO uqp_service_account (account, tenant, workload) VALUES ('svc_web_grant', 'webgrant', 'SERVING')");
        });
        var grant = Map.of("account", "svc_web_grant", "cid", "10");
        String row = "SELECT COUNT(*) FROM uqp_serving_grant WHERE account = 'svc_web_grant' AND cid = '10'";
        refused(call("web_admin", "POST", "/api/v1/serving-grants", grant), 403, "PLATFORM_ADMIN_ONLY");
        assertEquals(0, count(row));

        Answer added = root("POST", "/api/v1/serving-grants", grant);
        ok(added);
        assertEquals("svc_web_grant", added.json().path("account").asText());
        assertEquals("10", added.json().path("cid").asText());
        assertEquals(1, count(row));
        long created = lastChange("serving-grant", "svc_web_grant/10", "CREATE");
        Answer listed = root("GET", "/api/v1/serving-grants", null);
        ok(listed);
        assertTrue(names(listed.json().path("grants"), "account").contains("svc_web_grant"));

        refused(call("web_admin", "DELETE", "/api/v1/serving-grants?account=svc_web_grant&cid=10", null), 403, "PLATFORM_ADMIN_ONLY");
        assertEquals(1, count(row));
        Answer removed = root("DELETE", "/api/v1/serving-grants?account=svc_web_grant&cid=10", null);
        ok(removed);
        assertEquals("svc_web_grant", removed.json().path("account").asText());
        assertEquals("10", removed.json().path("cid").asText());
        assertEquals(0, count(row));
        assertTrue(lastChange("serving-grant", "svc_web_grant/10", "DELETE") > created);
    }

    @Test
    @Order(9)
    void serviceAccountsAreRegisteredInATenantAndMovedOnlyByPlatformAdmins()
            throws Exception
    {
        ok(li("POST", "/api/v1/service-accounts", bi("account", "svc_bi_etl", "tenant", "bi", "workload", "ETL")));
        refused(li("POST", "/api/v1/service-accounts", bi("account", "svc_bi_etl", "tenant", "bi")), 409, "NAME_TAKEN");
        refused(li("POST", "/api/v1/service-accounts", bi("account", "svc_bi_two", "tenant", "public")), 403, "NOT_YOUR_TENANT");
        refused(li("PUT", "/api/v1/service-accounts", bi("account", "svc_etl_orders", "status", "DISABLED")), 403, "NOT_YOUR_TENANT");
        refused(li("PUT", "/api/v1/service-accounts", bi("account", "svc_never")), 404, null);
        ok(li("PUT", "/api/v1/service-accounts", bi("account", "svc_bi_etl", "workload", "AGENT")));
        assertEquals(List.of("svc_bi_etl"), names(li("GET", "/api/v1/service-accounts", null).json().path("serviceAccounts"), "account"));
        assertFalse(names(root("GET", "/api/v1/service-accounts", null).json().path("serviceAccounts"), "account").isEmpty());

        refused(li("POST", "/api/v1/service-accounts/svc_bi_etl/tokens", bi("level", "trusted")), 403, "STANDARD_ONLY");
        Answer token = li("POST", "/api/v1/service-accounts/svc_bi_etl/tokens", bi("level", "standard", "ttlSeconds", 3600));
        ok(token);
        ok(li("GET", "/api/v1/service-accounts/svc_bi_etl/tokens", null));
        refused(li("GET", "/api/v1/service-accounts/svc_etl_orders/tokens", null), 403, "NOT_YOUR_TENANT");
        refused(li("POST", "/api/v1/service-accounts/svc_etl_orders/tokens", bi("level", "standard")), 403, "NOT_YOUR_TENANT");
        ok(li("POST", "/api/v1/tokens/" + token.json().path("jti").asText() + "/revoke", null));
        Answer publicToken = root("POST", "/api/v1/service-accounts/svc_etl_orders/tokens", bi("level", "standard", "ttlSeconds", 3600));
        refused(li("POST", "/api/v1/tokens/" + publicToken.json().path("jti").asText() + "/revoke", null), 403, "NOT_YOUR_TENANT");
        assertEquals(1, count("SELECT COUNT(*) FROM uqp_console_audit WHERE action = 'ISSUE' AND tenant = 'bi'"));

        refused(li("POST", "/api/v1/service-accounts/svc_bi_etl/move", bi("tenant", "ads")), 403, "PLATFORM_ADMIN_ONLY");
        ok(root("POST", "/api/v1/service-accounts/svc_bi_etl/move", bi("tenant", "ads")));
        assertEquals("ads", text("SELECT tenant FROM uqp_service_account WHERE account = 'svc_bi_etl'"));
        Answer stale = root("PUT", "/api/v1/service-accounts", bi("account", "svc_bi_etl", "tenant", "bi", "status", "DISABLED"));
        refused(stale, 400, "VALIDATION_FAILED");
        assertEquals("tenant", stale.field());
        assertEquals("ACTIVE", text("SELECT status FROM uqp_service_account WHERE account = 'svc_bi_etl'"));
        assertEquals(1, count("SELECT COUNT(*) FROM uqp_sa_token WHERE account = 'svc_bi_etl'"), "its tokens stay");
        refused(li("GET", "/api/v1/serving-grants", null), 403, "PLATFORM_ADMIN_ONLY");
        refused(root("POST", "/api/v1/service-accounts/svc_uqp_console/move", bi("tenant", "bi")), 403, "PROTECTED");

        // A tenant id differing only in case is no tenant: the account would otherwise land in a tenant the gateways lack.
        refused(root("POST", "/api/v1/service-accounts/svc_bi_etl/move", bi("tenant", "BI")), 400, "VALIDATION_FAILED");
        refused(root("POST", "/api/v1/service-accounts", bi("account", "svc_case_x", "tenant", "Ads", "workload", "ETL")), 400, "VALIDATION_FAILED");
        assertEquals("ads", text("SELECT tenant FROM uqp_service_account WHERE account = 'svc_bi_etl'"));
        assertEquals(0, count("SELECT COUNT(*) FROM uqp_service_account WHERE account = 'svc_case_x'"));
    }

    // ------------------------------------------------------------------ usage, data sources, platform pages

    @Test
    @Order(10)
    void usageIsScopedToTheTenantsGroupsAndSlotReleaseIsPlatformOnly()
            throws Exception
    {
        ok(li("GET", "/api/v1/usage?rg=rg_bi", null));
        refused(li("GET", "/api/v1/usage?rg=rg_default", null), 403, "NOT_YOUR_TENANT");
        ok(li("GET", "/api/v1/usage?tenant=bi", null));
        refused(li("GET", "/api/v1/usage?tenant=public", null), 403, "NOT_YOUR_TENANT");
        refused(li("GET", "/api/v1/usage?sparkPool=pool-a", null), 403, "PLATFORM_ADMIN_ONLY");
        assertEquals("resourceGroup", li("GET", "/api/v1/usage", null).field());

        ok(li("POST", "/api/v1/usage/reset", bi("rg", "rg_bi", "meter", "cpu", "scope", "1d", "reason", "test")));
        refused(li("POST", "/api/v1/usage/reset", bi("rg", "rg_default")), 403, "NOT_YOUR_TENANT");
        assertEquals(1, count("SELECT COUNT(*) FROM uqp_usage_reset_log WHERE tenant = 'bi' AND action = 'USAGE_RESET'"));
        ok(root("POST", "/api/v1/usage/reset", bi("rg", "rg_default")));
        Answer log = li("GET", "/api/v1/usage/reset-log", null);
        assertEquals(List.of("bi"), names(log.json().path("entries"), "tenant"), "a tenant admin sees his tenants' clears only");

        refused(li("POST", "/api/v1/slots/release", bi("queryId", "20261201_000000_00001_abcde")), 403, "PLATFORM_ADMIN_ONLY");
        assertEquals("queryId", root("POST", "/api/v1/slots/release", bi("account", "alice")).field(), "by query id only");
        ok(root("POST", "/api/v1/slots/release", bi("queryId", "20261201_000000_00001_abcde")));
    }

    @Test
    void gatewayMutationsCommitBothIntentsBeforeSendingAndKeepAnUncertainOutcome()
            throws Exception
    {
        String gatewayRelease = "/uqp/v1/slots/release";
        String gatewayReset = "/uqp/v1/usage/reset";
        String release = "/api/v1/slots/release";
        String failureBody = "{ \"code\": \"TEST_BUSY\", \"retry\": false }";
        String successBody = "{ \"released\": true }";
        List<String> received = new CopyOnWriteArrayList<>();
        List<List<String>> statesAtGateway = new CopyOnWriteArrayList<>();
        com.sun.net.httpserver.HttpHandler gateway = ex -> {
            JsonNode request = Json.tryParse(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String marker = request.path("reason").asText();
            received.add(marker);
            statesAtGateway.add(auditOutcomes(marker).stream().map(result -> result.path("state").asText()).toList());
            if (marker.equals("audit-disconnect")) {
                ex.close();
            }
            else if (marker.equals("audit-update")) {
                reply(ex, 200, successBody);
            }
            else {
                reply(ex, 429, failureBody);
            }
        };
        fakes.createContext(gatewayRelease, gateway);
        fakes.createContext(gatewayReset, gateway);
        try {
            // Fail only the second audit table, for one insertion and one completion.
            jdbi.useHandle(h -> h.execute("""
                    ALTER TABLE uqp_console_audit ADD CONSTRAINT test_audit_intent CHECK (
                      (detail_json::jsonb #>> '{request,reason}') IS DISTINCT FROM 'audit-insert' AND
                      ((detail_json::jsonb #>> '{request,reason}') IS DISTINCT FROM 'audit-update'
                        OR (detail_json::jsonb #>> '{result,status}') IS NULL))
                    """));
            refused(root("POST", release, bi("queryId", "audit-query-1", "reason", "audit-insert")), 503, "AUDIT_UNAVAILABLE");
            assertTrue(received.isEmpty());
            assertTrue(auditOutcomes("audit-insert").isEmpty(), "the first insert rolls back");

            refused(root("POST", release, bi("queryId", "audit-query-2", "reason", "audit-disconnect")), 502, "GATEWAY_ERROR");
            List<String> pending = List.of("UNCONFIRMED", "UNCONFIRMED");
            assertEquals(pending, auditOutcomes("audit-disconnect").stream().map(result -> result.path("state").asText()).toList());

            Answer lostUpdate = root("POST", release, bi("queryId", "audit-query-3", "reason", "audit-update"));
            assertEquals(200, lostUpdate.status());
            assertEquals(successBody, lostUpdate.raw());
            assertEquals(pending, auditOutcomes("audit-update").stream().map(result -> result.path("state").asText()).toList(),
                    "the first completion rolls back together with the second");

            Answer confirmed = root("POST", "/api/v1/usage/reset", bi("rg", "rg_default", "reason", "audit-confirmed", "password", "fixture"));
            assertEquals(429, confirmed.status());
            assertEquals(failureBody, confirmed.raw());
            JsonNode result = Json.MAPPER.valueToTree(Map.of("status", 429, "body", Json.tryParse(failureBody)));
            assertEquals(List.of(result, result), auditOutcomes("audit-confirmed"));
            assertEquals("***", text("SELECT detail_json::jsonb #>> '{request,password}' FROM uqp_console_audit WHERE detail_json::jsonb #>> '{request,reason}' = 'audit-confirmed'"));
            assertEquals(List.of("audit-disconnect", "audit-update", "audit-confirmed"), received);
            assertEquals(List.of(pending, pending, pending), statesAtGateway);
        }
        finally {
            fakes.removeContext(gatewayRelease);
            fakes.removeContext(gatewayReset);
            jdbi.useHandle(h -> h.execute("ALTER TABLE uqp_console_audit DROP CONSTRAINT IF EXISTS test_audit_intent"));
        }
    }

    private static List<JsonNode> auditOutcomes(String marker)
    {
        return jdbi.withHandle(h -> h.createQuery("""
                        SELECT result_json FROM uqp_usage_reset_log WHERE reason = :marker
                        UNION ALL
                        SELECT detail_json::jsonb ->> 'result' FROM uqp_console_audit WHERE detail_json::jsonb #>> '{request,reason}' = :marker
                        """)
                .bind("marker", marker).mapTo(String.class).map(Json::tryParse).list());
    }

    @Test
    void gatewayResetAndCancellationPreserveUnconfirmedOutcomesInBothAuditLogs()
            throws Exception
    {
        String unknown = "{ \"code\": \"RESET_UNCONFIRMED\", \"message\": \"check usage before resubmitting\" }";
        String cancelUnknown = "{\"code\":\"CANCEL_UNCONFIRMED\",\"backendCanceled\":false,\"slotReleased\":false}";
        String releaseUnknown = "{\"code\":\"SLOT_RELEASE_UNCONFIRMED\",\"backendCanceled\":true,\"slotReleased\":false}";
        record Scenario(String marker, String path, int status, String body, boolean unconfirmed) {}
        for (Scenario scenario : List.of(
                new Scenario("reset-audit-unknown", "usage/reset", 503, unknown, true),
                new Scenario("reset-audit-success", "usage/reset", 200, "{ \"clearedMs\": 9007199254740993 }", false),
                new Scenario("reset-audit-rejected", "usage/reset", 503, "{ \"code\": \"RESET_INVALID_DATA\" }", false),
                new Scenario("reset-audit-other-status", "usage/reset", 400, unknown, false),
                new Scenario("release-audit-other-action", "slots/release", 503, unknown, false),
                new Scenario("cancel-audit-unknown", "queries/cancel", 502, cancelUnknown, true),
                new Scenario("cancel-audit-unavailable", "queries/cancel", 503, cancelUnknown, true),
                new Scenario("cancel-audit-partial", "queries/cancel", 503, releaseUnknown, true),
                new Scenario("cancel-audit-incomplete", "queries/cancel", 200, "{}", true),
                new Scenario("cancel-audit-no-code", "queries/cancel", 502, "{}", true),
                new Scenario("cancel-audit-ended", "queries/cancel", 409, "{\"code\":\"QUERY_ALREADY_FINISHED\"}", false),
                new Scenario("cancel-audit-done", "queries/cancel", 200, "{\"backendCanceled\":true,\"slotReleased\":false}", false),
                new Scenario("cancel-audit-other-action", "usage/reset", 503, cancelUnknown, false))) {
            String gatewayPath = "/uqp/v1/" + scenario.path();
            List<String> received = new CopyOnWriteArrayList<>();
            fakes.createContext(gatewayPath, ex -> {
                received.add(ex.getRequestMethod());
                reply(ex, scenario.status(), scenario.body());
            });
            try {
                Map<String, Object> request = scenario.path().equals("usage/reset")
                        ? bi("rg", "rg_default", "reason", scenario.marker())
                        : bi("queryId", "q-reset-audit", "reason", scenario.marker());
                Answer response = root("POST", "/api/v1/" + scenario.path(), request);
                assertEquals(scenario.status(), response.status());
                assertEquals(scenario.body(), response.raw());
                assertEquals(List.of("POST"), received);

                var outcome = Json.MAPPER.createObjectNode().put("status", scenario.status());
                outcome.set("body", Json.tryParse(scenario.body()));
                if (scenario.unconfirmed()) {
                    outcome.put("state", "UNCONFIRMED");
                }
                assertEquals(List.of(outcome, outcome), auditOutcomes(scenario.marker()));
            }
            finally {
                fakes.removeContext(gatewayPath);
            }
        }
    }

    @Test
    @Order(11)
    void tenantAdminsReadDataSourcesAndNeverSeeThePlatformsPages()
            throws Exception
    {
        Answer ds = li("GET", "/api/v1/datasources", null);
        ok(ds);
        assertTrue(ds.json().path("datasources").size() >= 1);
        ds.json().path("datasources").forEach(d -> assertEquals(List.of("cid", "name", "engine"), List.copyOf(Json.MAPPER.convertValue(d, Map.class).keySet())));
        assertTrue(root("GET", "/api/v1/datasources", null).json().path("datasources").path(0).has("secrets"));
        refused(li("POST", "/api/v1/datasources", bi("cid", "77", "name", "x", "engine", "MYSQL")), 403, "PLATFORM_ADMIN_ONLY");
        for (String path : List.of("/api/v1/allowed-networks", "/api/v1/guard-rules", "/api/v1/spark-pools", "/api/v1/query-ceiling",
                "/api/v1/trino-backends", "/api/v1/trino-backstop", "/api/v1/person-revocations", "/api/v1/adapter-caps", "/api/v1/adapter-groups")) {
            refused(li("GET", path, null), 403, "PLATFORM_ADMIN_ONLY");
        }
    }

    @Test
    @Order(11)
    void platformAdminCreatesAndRotatesAnIsolatedDatasourceSecretOverHttp()
            throws Exception
    {
        String cid = "probe_secret_blank";
        String path = "/api/v1/datasources/" + cid + "/secret";
        jdbi.useHandle(h -> h.execute("INSERT INTO uqp_datasource (cid, name, engine, status, catalogs_json) VALUES (?, ?, 'TRINO', 'INACTIVE', '[]')", cid, cid));
        try {
            var initial = Map.of("password", "synthetic-probe-first");
            var replacement = Map.of("usage", "analytic", "password", "synthetic-probe-next");
            refused(li("PUT", path, initial), 403, "PLATFORM_ADMIN_ONLY");
            Answer created = root("PUT", path, initial);
            ok(created);
            assertEquals(cid, created.json().path("cid").asText());
            assertEquals("analytic", created.json().path("usage").asText());
            assertFalse(created.raw().contains("synthetic-probe-"));
            assertEquals(1, count("SELECT secret_version FROM uqp_datasource_secret WHERE cid = 'probe_secret_blank'"));

            refused(li("POST", path, replacement), 403, "PLATFORM_ADMIN_ONLY");
            Answer rotated = root("POST", path, replacement);
            ok(rotated);
            assertEquals(cid, rotated.json().path("cid").asText());
            assertEquals("analytic", rotated.json().path("usage").asText());
            assertFalse(rotated.raw().contains("synthetic-probe-"));
            String stored = jdbi.withHandle(h -> h.createQuery("SELECT secret_version, key_version, ciphertext FROM uqp_datasource_secret WHERE cid = :cid")
                    .bind("cid", cid)
                    .map((rs, _) -> {
                        assertEquals(2, rs.getInt("secret_version"));
                        return crypto.decrypt(rs.getBytes("ciphertext"), rs.getInt("key_version"));
                    })
                    .one());
            assertEquals(Json.MAPPER.valueToTree(replacement), Json.tryParse(stored));
            Answer directory = root("GET", "/api/v1/datasources", null);
            ok(directory);
            assertFalse(directory.raw().contains("synthetic-probe-"));
            assertEquals(2, count("SELECT COUNT(*) FROM uqp_console_audit WHERE target_type = 'datasource' AND target_id = 'probe_secret_blank' AND action = 'SET_SECRET'"));
            assertEquals(0, count("SELECT COUNT(*) FROM uqp_console_audit WHERE target_id = 'probe_secret_blank' AND detail_json LIKE '%synthetic-probe-%'"));
        }
        finally {
            jdbi.useHandle(h -> {
                h.execute("DELETE FROM uqp_datasource_secret WHERE cid = ?", cid);
                h.execute("DELETE FROM uqp_datasource WHERE cid = ?", cid);
            });
        }
    }

    @Test
    void historicalMySqlRegistrationDoesNotBlockTrinoCatalogs()
            throws Exception
    {
        String path = "/api/v1/datasources";
        jdbi.useHandle(h -> h.execute("INSERT INTO uqp_datasource (cid, name, engine, status, catalogs_json) VALUES ('old_mysql', 'old', 'MYSQL', 'INACTIVE', ?)",
                "[{\"name\":\"MySQL\"}]"));
        try {
            var catalogs = List.of(Map.of("name", "tpch"), Map.of("name", "memory"), Map.of("name", "mysql"));
            ok(root("PUT", path, Map.of("cid", "10", "catalogs", catalogs)));
            assertEquals("catalogs", root("PUT", path, Map.of("cid", "old_mysql", "engine", "TRINO")).field());
            assertEquals("catalogs", root("POST", path, Map.of("cid", "mysql_dup", "engine", "TRINO", "name", "dup",
                    "catalogs", List.of(Map.of("name", "MYSQL")))).field());
        }
        finally {
            jdbi.useHandle(h -> h.execute("DELETE FROM uqp_datasource WHERE cid = 'old_mysql'"));
        }
    }

    @Test
    void changingEngineChecksStoredCatalogsAndAllowsRepairingLegacyData()
            throws Exception
    {
        String path = "/api/v1/datasources";
        var different = List.of(Map.of("name", "archive_one"), Map.of("name", "archive_two"));
        ok(root("PUT", path, Map.of("cid", "77", "name", "archive", "engine", "trino", "catalogs", different)));
        assertEquals("catalogs", root("PUT", path, Map.of("cid", "77", "engine", "mysql")).field());
        // This row models a MySQL source saved before the one-permission-name rule existed.
        jdbi.useHandle(h -> h.execute("UPDATE uqp_datasource SET engine = 'MYSQL' WHERE cid = '77'"));
        assertEquals("catalogs", root("PUT", path, Map.of("cid", "77", "name", "archives")).field());
        var shared = List.of(Map.of("name", "archive_one"), Map.of("name", "archive_two", "permissionName", "archive_one"));
        ok(root("PUT", path, Map.of("cid", "77", "catalogs", shared)));
    }

    @Test
    void platformAdminCanUpdateALegacyAdapterGroupAndManageItsDefaultCap()
            throws Exception
    {
        String group = "legacy-caps";
        ok(root("POST", "/api/v1/adapter-groups", bi("name", group, "groupSlug", "legacycaps", "kind", "DB",
                "entry", "analytic", "statefulSet", group, "headlessService", group)));
        try {
            Answer updated = root("PUT", "/api/v1/adapter-groups", bi("name", group, "strategy", "RANDOM"));
            ok(updated);
            assertEquals("RANDOM", updated.json().path("strategy").asText());
            assertEquals("RANDOM", text("SELECT strategy FROM uqp_adapter_group WHERE name = 'legacy-caps'"));

            String cap = " FROM uqp_adapter_cap WHERE adapter_group = 'legacy-caps' AND data_source = '*'";
            for (int limit : List.of(7, 4)) {
                Answer saved = root("PUT", "/api/v1/adapter-caps", bi("adapterGroup", group, "dataSource", "*", "maxConcurrencyPerInstance", limit));
                ok(saved);
                assertEquals(group, saved.json().path("adapterGroup").asText());
                assertEquals("*", saved.json().path("dataSource").asText());
                assertEquals(limit, count("SELECT max_concurrency_per_instance" + cap));
            }

            Answer deleted = root("DELETE", "/api/v1/adapter-caps?adapterGroup=legacy-caps&dataSource=*", null);
            ok(deleted);
            assertEquals("ok", deleted.json().path("status").asText());
            assertEquals(0, count("SELECT COUNT(*)" + cap));
            assertEquals(1, count("SELECT COUNT(*) FROM uqp_adapter_group WHERE name = 'legacy-caps'"));
        }
        finally {
            ok(root("DELETE", "/api/v1/adapter-groups/" + group, null));
        }
    }

    @Test
    void adapterRoutesMustMatchTheMergedEngineAndEntry()
            throws Exception
    {
        String path = "/api/v1/datasources";
        String cid = "78";
        jdbi.useHandle(h -> h.execute("""
                INSERT INTO uqp_adapter_group (name, group_slug, kind, entry, stateful_set, headless_service)
                VALUES ('db-analytic-g1', 'dbanalyticg1', 'DB', 'analytic', 'uqp-db-analytic-g1', 'uqp-db-analytic-g1'),
                       ('db-serving-g1', 'dbservingg1', 'DB', 'serving', 'uqp-db-serving-g1', 'uqp-db-serving-g1'),
                       ('spark-pool-a', 'sparkpoola', 'SPARK', 'analytic', 'uqp-spark-pool-a', 'uqp-spark-pool-a'),
                       ('spark-web', 'sparkweb', 'SPARK', 'serving', 'spark-web', 'spark-web')
                ON CONFLICT (name) DO NOTHING
                """));
        assertEquals("adapterGroupAnalytic", root("POST", path, bi("cid", cid, "name", "routing", "engine", "MYSQL", "adapterGroupAnalytic", "spark-pool-a")).field());
        assertEquals("adapterGroupAnalytic", root("POST", path, bi("cid", cid, "name", "routing", "engine", "MYSQL", "adapterGroupAnalytic", "db-serving-g1")).field());
        ok(root("POST", path, bi("cid", cid, "name", "routing", "engine", "MYSQL", "adapterGroupAnalytic", "db-analytic-g1", "adapterGroupServing", "db-serving-g1")));
        assertEquals("adapterGroupAnalytic", root("PUT", path, bi("cid", cid, "engine", "SPARK")).field());

        // This matches a Spark row saved before kind was checked. Existing pool-based analytic bindings remain valid.
        jdbi.useHandle(h -> h.execute("UPDATE uqp_datasource SET engine = 'SPARK', adapter_group_analytic = 'spark-pool-a' WHERE cid = ?", cid));
        assertEquals("adapterGroupServing", root("PUT", path, bi("cid", cid, "name", "spark")).field());
        ok(root("PUT", path, bi("cid", cid, "adapterGroupServing", "spark-web")));
        assertEquals("adapterGroupServing", root("PUT", path, bi("cid", cid, "engine", "TRINO", "adapterGroupAnalytic", null)).field());
        ok(root("PUT", path, bi("cid", cid, "engine", "TRINO", "adapterGroupAnalytic", null, "adapterGroupServing", null, "trinoClusterServing", "trino-local-1")));
        assertEquals("trinoClusterServing", root("PUT", path, bi("cid", cid, "engine", "DORIS")).field());
        ok(root("PUT", path, bi("cid", cid, "engine", "DORIS", "trinoClusterServing", null, "adapterGroupServing", "db-serving-g1")));
    }

    @Test
    @Order(12)
    void sparkPoolProbeChecksLoopbackTcpWithoutRegisteringAPool()
            throws Exception
    {
        String path = "/api/v1/spark-pools/probe";
        // The route checks TCP reachability only. Reuse this suite's loopback listener.
        int port = fakes.getAddress().getPort();
        String endpoint = "sc://127.0.0.1:" + port;
        int before = count("SELECT COUNT(*) FROM uqp_spark_pool");
        refused(li("POST", path, bi("endpoint", endpoint)), 403, "PLATFORM_ADMIN_ONLY");
        Answer invalid = root("POST", path, bi("endpoint", "http://127.0.0.1:" + port));
        refused(invalid, 400, "VALIDATION_FAILED");
        assertEquals("endpoint", invalid.field());

        Answer result = root("POST", path, bi("endpoint", endpoint));
        ok(result);
        assertEquals(endpoint, result.json().path("endpoint").asText());
        assertEquals("127.0.0.1", result.json().path("host").asText());
        assertEquals(port, result.json().path("port").asInt());
        assertTrue(result.json().path("reachable").asBoolean(), result.raw());
        assertTrue(result.json().path("latencyMs").asLong(-1) >= 0);
        assertEquals(before, count("SELECT COUNT(*) FROM uqp_spark_pool"));
    }

    @Test
    @Order(12)
    void onlyPlatformAdminsCanDeleteAnUnusedSparkPoolAndOnlyOnce()
            throws Exception
    {
        String path = "/api/v1/spark-pools/pool-unused";
        ok(root("PUT", "/api/v1/spark-pools", bi("name", "pool-unused", "maxConcurrency", 3)));
        refused(li("DELETE", path, null), 403, "PLATFORM_ADMIN_ONLY");
        assertEquals(3, count("SELECT max_concurrency FROM uqp_spark_pool WHERE name = 'pool-unused'"));
        Answer deleted = root("DELETE", path, null);
        ok(deleted);
        assertEquals("pool-unused", deleted.json().path("name").asText());
        assertEquals("ok", deleted.json().path("status").asText());
        assertEquals(0, count("SELECT COUNT(*) FROM uqp_spark_pool WHERE name = 'pool-unused'"));
        refused(root("DELETE", path, null), 404, "NOT_FOUND");
        assertEquals(1, count("SELECT COUNT(*) FROM uqp_console_audit WHERE target_type = 'spark-pool' AND target_id = 'pool-unused' AND action = 'DELETE'"));
    }

    @Test
    @Order(12)
    void theRunTimeCeilingIsEditedByPlatformAdminsOnTheProtectionPage()
            throws Exception
    {
        assertEquals(86400, root("GET", "/api/v1/query-ceiling", null).json().path("trinoMaxRunTimeSec").asInt());
        ok(root("PUT", "/api/v1/query-ceiling", bi("trinoMaxRunTimeSec", 3600)));
        assertEquals(1, count("SELECT COUNT(*) FROM uqp_query_ceiling WHERE trino_max_run_time_sec = 3600 AND spark_max_run_time_sec = 10800"));
        refused(li("PUT", "/api/v1/query-ceiling", bi("trinoMaxRunTimeSec", 60)), 403, "PLATFORM_ADMIN_ONLY");
        assertEquals("sparkMaxRunTimeSec", root("PUT", "/api/v1/query-ceiling", bi("sparkMaxRunTimeSec", 0)).field());

        ok(root("PUT", "/api/v1/spark-pools", bi("name", "pool-b", "maxConcurrency", 4)));
        ok(root("PUT", "/api/v1/tenants/bi", bi("sparkPools", List.of("pool-a", "pool-b"))));
        Answer inUse = root("DELETE", "/api/v1/spark-pools/pool-b", null);
        refused(inUse, 409, "IN_USE");
        assertEquals("bi", inUse.json().path("tenants").path(0).asText(), "a pool on an allow-list stays");
    }

    // ------------------------------------------------------------------ change log and restore

    @Test
    @Order(13)
    void changesAreScopedAndRestoredThroughTheNormalSavePath()
            throws Exception
    {
        // Sub-group DB concurrency cannot exceed default RG DB cap (5), while Trino can scale up to tenant trinoQuota (7).
        Answer overDb = li("PUT", "/api/v1/resource-groups", bi("name", "rg_bi_etl", "dbMaxConcurrency", 6));
        refused(overDb, 400, "VALIDATION_FAILED");
        assertEquals("dbMaxConcurrency", overDb.field());
        ok(li("PUT", "/api/v1/resource-groups", bi("name", "rg_bi_etl", "trinoMaxConcurrency", 6)));
        Answer changes = li("GET", "/api/v1/changes", null);
        ok(changes);
        changes.json().path("entries").forEach(e -> assertEquals("bi", e.path("tenant").asText(), "only his tenants' records: " + e));

        long update = lastChange("resource-group", "rg_bi_etl", "UPDATE");
        ok(li("POST", "/api/v1/changes/" + update + "/restore", null));
        assertEquals(3, count("SELECT max_concurrency FROM uqp_resource_group WHERE name = 'rg_bi_etl'"));
        assertEquals(3, count("SELECT trino_max_concurrency FROM uqp_resource_group WHERE name = 'rg_bi_etl'"));
        assertEquals(1, count("SELECT COUNT(*) FROM uqp_console_audit WHERE action = 'RESTORE' AND target_id = 'rg_bi_etl' AND tenant = 'bi'"));

        // The normal save checks run: a value that no longer fits the allow-list is refused.
        ok(li("PUT", "/api/v1/resource-groups", bi("name", "rg_bi_etl", "trinoGroup", "bi")));
        long moved = lastChange("resource-group", "rg_bi_etl", "UPDATE");
        ok(root("PUT", "/api/v1/tenants/bi", bi("trinoGroups", List.of("bi"))));
        Answer blocked = li("POST", "/api/v1/changes/" + moved + "/restore", null);
        assertEquals("trinoGroup", blocked.field(), String.valueOf(blocked.json()));
        ok(root("PUT", "/api/v1/tenants/bi", bi("trinoGroups", List.of("adhoc", "bi"))));
        ok(li("POST", "/api/v1/changes/" + moved + "/restore", null));
        assertEquals("adhoc", text("SELECT trino_group FROM uqp_resource_group WHERE name = 'rg_bi_etl'"));

        // Undoing a creation removes the object; a public record and a tenant record are not his to restore.
        ok(li("POST", "/api/v1/rules", bi("priority", 30, "resourceGroup", "rg_bi")));
        long ruleId = jdbi.withHandle(h -> h.createQuery("SELECT id FROM uqp_rg_rule WHERE priority = 30").mapTo(Long.class).one());
        ok(li("POST", "/api/v1/changes/" + lastChange("rule", String.valueOf(ruleId), "CREATE") + "/restore", null));
        assertEquals(0, count("SELECT COUNT(*) FROM uqp_rg_rule WHERE priority = 30"));
        ok(li("POST", "/api/v1/changes/" + lastChange("rule", String.valueOf(ruleId), "DELETE") + "/restore", null));
        assertEquals(ruleId, (long) count("SELECT id FROM uqp_rg_rule WHERE priority = 30"), "a deleted rule comes back with its id");

        ok(root("PUT", "/api/v1/resource-groups", bi("name", "rg_default", "maxConcurrency", 11)));
        refused(li("POST", "/api/v1/changes/" + lastChange("resource-group", "rg_default", "UPDATE") + "/restore", null), 403, "NOT_YOUR_TENANT");
        long quota = lastChange("tenant", "bi", "UPDATE");
        refused(li("POST", "/api/v1/changes/" + quota + "/restore", null), 403, "PLATFORM_ADMIN_ONLY");
        assertFalse(li("GET", "/api/v1/changes?targetType=tenant", null).json().path("entries").path(0).path("restorable").asBoolean(),
                "a tenant admin sees his tenant's own changes but cannot undo them");

        ok(root("PUT", "/api/v1/spark-pools", bi("name", "pool-b", "maxConcurrency", 6)));
        ok(root("POST", "/api/v1/changes/" + lastChange("spark-pool", "pool-b", "UPDATE") + "/restore", null));
        assertEquals(4, count("SELECT max_concurrency FROM uqp_spark_pool WHERE name = 'pool-b'"));
        refused(root("POST", "/api/v1/changes/" + lastChange("token", publicTokenJti(), "ISSUE") + "/restore", null), 409, "NOT_RESTORABLE");
    }

    private static String publicTokenJti()
    {
        return text("SELECT jti FROM uqp_sa_token WHERE account = 'svc_etl_orders' ORDER BY issued_at DESC LIMIT 1");
    }

    // ------------------------------------------------------------------ move and delete

    @Test
    @Order(14)
    void aDefaultGroupStaysWhileItsTenantExistsAndOtherGroupsMoveWithTheirRules()
            throws Exception
    {
        refused(root("DELETE", "/api/v1/resource-groups/rg_bi", null), 409, "IN_USE");
        refused(root("POST", "/api/v1/resource-groups/rg_bi/move", bi("tenant", "ads")), 409, "DEFAULT_GROUP");
        assertEquals("tenant", root("POST", "/api/v1/resource-groups/rg_bi_etl/move", bi("tenant", "ads")).field(), "adhoc is not on ads' allow-list");
        ok(root("PUT", "/api/v1/tenants/ads", bi("trinoGroups", List.of("adhoc", "bi"))));
        ok(root("POST", "/api/v1/resource-groups/rg_bi_etl/move", bi("tenant", "ads")));
        assertEquals("ads", text("SELECT tenant FROM uqp_resource_group WHERE name = 'rg_bi_etl'"));
        assertEquals(List.of("bi"), names(li("GET", "/api/v1/rules", null).json().path("rules"), "tenant"), "its rule went with it");
        assertEquals(1, root("GET", "/api/v1/rules?tenant=ads", null).json().path("rules").size());
    }

    @Test
    @Order(15)
    void aTenantGoesOnlyWithoutMembersOrServiceAccountsAndTakesItsGroupsAlong()
            throws Exception
    {
        ok(root("POST", "/api/v1/tenants/ads/members", bi("kind", "PERSON", "value", "zhao")));
        Answer inUse = root("DELETE", "/api/v1/tenants/ads", null);
        refused(inUse, 409, "IN_USE");
        assertEquals("svc_bi_etl", inUse.json().path("serviceAccounts").path(0).asText());
        ok(root("DELETE", "/api/v1/tenants/ads/members?kind=PERSON&value=zhao", null));
        ok(root("POST", "/api/v1/service-accounts/svc_bi_etl/move", bi("tenant", "bi")));
        Answer gone = root("DELETE", "/api/v1/tenants/ads", null);
        ok(gone);
        assertEquals(0, count("SELECT COUNT(*) FROM uqp_resource_group WHERE tenant = 'ads'"));
        assertEquals(0, count("SELECT COUNT(*) FROM uqp_rg_rule WHERE resource_group = 'rg_bi_etl'"));
        assertEquals(0, count("SELECT COUNT(*) FROM uqp_tenant_allow WHERE tenant = 'ads'") + count("SELECT COUNT(*) FROM uqp_tenant_admin WHERE tenant = 'ads'"));
        assertEquals(1, count("SELECT COUNT(*) FROM uqp_console_audit WHERE target_type = 'resource-group' AND target_id = 'rg_ads' AND action = 'DELETE' AND tenant = 'ads'"));
        refused(root("DELETE", "/api/v1/tenants/public", null), 409, "PROTECTED");
        refused(root("POST", "/api/v1/changes/" + lastChange("tenant", "ads", "DELETE") + "/restore", null), 409, "NOT_RESTORABLE");
    }

    // ------------------------------------------------------------------ overview

    @Test
    @Order(16)
    void theOverviewShowsEachTenantsRunningQueriesNextToItsQuotas()
            throws Exception
    {
        TENANT_COUNTS.put("bi", new int[] {2, 8});
        Answer li = li("GET", "/api/v1/overview", null);
        ok(li);
        JsonNode tenant = li.json().path("tenants").path(0);
        assertEquals("bi", tenant.path("id").asText());
        assertEquals(7, tenant.path("trinoQuota").asInt());
        assertEquals(2, tenant.path("trinoConcurrency").asInt());
        assertEquals(0, tenant.path("sparkQuota").asInt(-1));
        assertTrue(tenant.path("sparkConcurrency").isNull());
        assertEquals(1, li.json().path("tenants").size());
        assertTrue(li.json().path("groups").size() > 0);
        li.json().path("groups").forEach(g -> {
            assertEquals("bi", g.path("tenant").asText());
            assertEquals(1, g.at("/usage/trinoConcurrency").asInt(-1));
            assertTrue(g.at("/usage/concurrency").isNull());
            assertTrue(g.at("/usage/spark1dMs").isNull());
        });
        assertEquals(0, li.json().path("sparkPools").size(), "Spark pool totals are the platform's");
        Answer root = root("GET", "/api/v1/overview", null);
        ok(root);
        assertEquals(List.of("public", "bi"), names(root.json().path("tenants"), "id"));
        JsonNode pools = root.json().path("sparkPools");
        pools.forEach(pool -> assertTrue(pool.path("concurrency").isNull()));
        int poolB = names(pools, "name").indexOf("pool-b");
        assertTrue(poolB >= 0);
        assertEquals(4, pools.path(poolB).path("maxConcurrency").asInt(-1));
        assertEquals(count("SELECT COUNT(*) FROM uqp_datasource"), root.json().at("/counts/dataSources").asInt(-1));
    }

    @Test
    @Order(28)
    void overviewCountsSharedAndGrantedDataSourcesOnceWithinTheSelectedTenants()
            throws Exception
    {
        jdbi.useTransaction(h -> {
            for (String tenant : List.of("ov_a", "ov_b", "ov_other")) {
                h.execute("INSERT INTO uqp_tenant (id, name, updated_by, updated_at) VALUES (?, ?, 'root', CURRENT_TIMESTAMP)", tenant, tenant);
            }
            h.execute("""
                    INSERT INTO uqp_tenant_admin (tenant, account)
                    VALUES ('ov_a', 'ov_admin'), ('ov_b', 'ov_admin'), ('ov_other', 'ov_other_admin')
                    """);
            for (String cid : List.of("ov_shared", "ov_only_a", "ov_only_b", "ov_both", "ov_hidden")) {
                h.execute("INSERT INTO uqp_datasource (cid, name, engine) VALUES (?, ?, 'MYSQL')", cid, cid);
            }
            h.execute("""
                    INSERT INTO uqp_datasource_tenant_grant (cid, tenant)
                    VALUES ('ov_only_a', 'ov_a'), ('ov_only_b', 'ov_b'), ('ov_both', 'ov_a'), ('ov_both', 'ov_b'),
                           ('ov_hidden', 'ov_other')
                    """);
        });

        Answer list = call("ov_admin", "GET", "/api/v1/datasources", null);
        ok(list);
        List<String> visible = names(list.json().path("datasources"), "cid");
        assertTrue(visible.containsAll(List.of("ov_shared", "ov_only_a", "ov_only_b", "ov_both")));
        assertFalse(visible.contains("ov_hidden"));
        assertEquals(visible.size(), overviewSourceCount("ov_admin", ""));
        assertEquals(visible.size() - 1, overviewSourceCount("ov_admin", "?tenant=ov_a"));
        assertEquals(visible.size() - 1, overviewSourceCount(ROOT, "?tenant=ov_b"));
        assertEquals(visible.size() - 2, overviewSourceCount("ov_other_admin", ""));
        assertEquals(0, overviewSourceCount(ROOT, "?tenant=ov_missing"));
        refused(call("ov_admin", "GET", "/api/v1/overview?tenant=ov_other", null), 403, "NOT_YOUR_TENANT");
    }

    private static int overviewSourceCount(String user, String query)
            throws Exception
    {
        Answer overview = call(user, "GET", "/api/v1/overview" + query, null);
        ok(overview);
        return overview.json().at("/counts/dataSources").asInt(-1);
    }

    // ------------------------------------------------------------------ Trino backstop

    @Test
    @Order(17)
    void theSeededTreeIsTakenOverAndEditsAreWrittenInPlace()
            throws Exception
    {
        Answer env = root("GET", "/api/v1/trino-backstop/trino-local-1/environment", null);
        ok(env);
        assertEquals("uqp_local_trino", env.json().path("environment").asText());
        JsonNode seeded = env.json().path("existing");
        assertEquals(560, seeded.path("global").path("memoryMb").asInt(), "the seed is read back as numbers");

        Answer save = root("PUT", "/api/v1/trino-backstop/trino-local-1", Map.of("environment", "uqp_local_trino", "parts", seeded));
        ok(save);
        assertEquals(0, save.json().path("written").path("updated").asInt() + save.json().path("written").path("inserted").asInt(), "already in sync");
        assertEquals("IN_SYNC", root("GET", "/api/v1/trino-backstop", null).json().path("clusters").path(0).path("sync").asText());

        List<Long> ids = rg.withHandle(h -> h.createQuery("SELECT resource_group_id FROM resource_groups ORDER BY resource_group_id").mapTo(Long.class).list());
        Answer bigger = root("PUT", "/api/v1/trino-backstop/trino-local-1",
                Map.of("environment", "uqp_local_trino", "parts", TrinoBackstop.partsJson(TrinoBackstop.suggested(1400))));
        ok(bigger);
        assertEquals(4, bigger.json().path("written").path("updated").asInt());
        assertEquals(ids, rg.withHandle(h -> h.createQuery("SELECT resource_group_id FROM resource_groups ORDER BY resource_group_id").mapTo(Long.class).list()),
                "updated in place: Trino keeps its groups");
        assertEquals("1120MB", rg.withHandle(h -> h.createQuery("SELECT soft_memory_limit FROM resource_groups WHERE name = 'global'").mapTo(String.class).one()));

        Answer taken = root("PUT", "/api/v1/trino-backstop/trino-bi-1", Map.of("environment", "uqp_local_trino", "parts", seeded));
        refused(taken, 409, "ENVIRONMENT_TAKEN");

        // Someone edits Trino's tables by hand: the console's numbers win at the next start.
        rg.useHandle(h -> h.execute("UPDATE resource_groups SET hard_concurrency_limit = 99 WHERE name = 'analytic'"));
        assertEquals("OUT_OF_SYNC", root("GET", "/api/v1/trino-backstop", null).json().path("clusters").path(0).path("sync").asText());
        assertTrue(writer.reconcileAll().isEmpty());
        assertEquals(12, rg.withHandle(h -> h.createQuery("SELECT hard_concurrency_limit FROM resource_groups WHERE name = 'analytic'").mapTo(Integer.class).one()).intValue());

        // Restoring the earlier numbers goes through the same path and rewrites the tree once committed.
        ok(root("POST", "/api/v1/changes/" + lastChange("trino-backstop", "trino-local-1", "UPDATE") + "/restore", null));
        assertEquals("560MB", rg.withHandle(h -> h.createQuery("SELECT soft_memory_limit FROM resource_groups WHERE name = 'global'").mapTo(String.class).one()));
    }

    @Test
    void trinoBackendActivationAndDeactivationReachTheGatewayAndAreAudited()
            throws Exception
    {
        String gatewayPath = "/gateway/backend/";
        AtomicBoolean active = new AtomicBoolean(false);
        List<String> mutations = new CopyOnWriteArrayList<>();
        fakes.createContext(gatewayPath, ex -> {
            String request = ex.getRequestMethod() + " " + ex.getRequestURI();
            if (request.equals("GET /gateway/backend/all")) {
                reply(ex, 200, Json.write(List.of(Map.of("name", "trino-toggle", "routingGroup", "bi",
                        "proxyTo", "http://127.0.0.1:9", "active", active.get()))));
                return;
            }
            mutations.add(request);
            switch (request) {
                case "POST /gateway/backend/activate/trino-toggle" -> active.set(true);
                case "POST /gateway/backend/deactivate/trino-toggle" -> active.set(false);
                default -> {
                    reply(ex, 404, "{}");
                    return;
                }
            }
            reply(ex, 200, "");
        });
        try {
            Answer enabled = root("POST", "/api/v1/trino-backends/trino-toggle/activate", null);
            ok(enabled);
            assertEquals(Json.tryParse("{\"status\":\"ok\",\"name\":\"trino-toggle\",\"active\":true}"), enabled.json());
            assertTrue(active.get());

            Answer disabled = root("POST", "/api/v1/trino-backends/trino-toggle/deactivate", null);
            ok(disabled);
            assertEquals(Json.tryParse("{\"status\":\"ok\",\"name\":\"trino-toggle\",\"active\":false}"), disabled.json());
            assertFalse(active.get());
            assertEquals(List.of("POST /gateway/backend/activate/trino-toggle", "POST /gateway/backend/deactivate/trino-toggle"), mutations);

            Answer changes = root("GET", "/api/v1/changes?targetType=trino-backend&targetId=trino-toggle", null);
            ok(changes);
            assertEquals(List.of("DEACTIVATE", "ACTIVATE"), names(changes.json().path("entries"), "action"));
        }
        finally {
            fakes.removeContext(gatewayPath);
        }
    }

    @Test
    @Order(18)
    void registeringAClusterReadsItsEnvironmentAndWritesItsTreeFirst()
            throws Exception
    {
        String url = "http://127.0.0.1:" + trinoBi2.getAddress().getPort();
        assertEquals("memoryMb", root("PUT", "/api/v1/trino-backends", bi("name", "trino-bi-2", "proxyTo", url, "routingGroup", "bi")).field(),
                "a cluster without a tree needs numbers");
        assertEquals(0, count("SELECT COUNT(*) FROM gateway_backend WHERE name = 'trino-bi-2'"), "not registered without its tree");
        ok(root("PUT", "/api/v1/trino-backends", bi("name", "trino-bi-2", "proxyTo", url, "routingGroup", "bi", "memoryMb", 2048)));
        assertEquals(1, count("SELECT COUNT(*) FROM gateway_backend WHERE name = 'trino-bi-2'"));
        assertEquals("trino_bi_2", text("SELECT environment FROM uqp_trino_backstop WHERE cluster = 'trino-bi-2' AND part = 'global'"));
        assertEquals(4, rg.withHandle(h -> h.createQuery("SELECT COUNT(*) FROM resource_groups WHERE environment = 'trino_bi_2'").mapTo(Integer.class).one()).intValue());
        assertEquals(5, rg.withHandle(h -> h.createQuery("SELECT COUNT(*) FROM selectors s JOIN resource_groups r ON r.resource_group_id = s.resource_group_id"
                + " WHERE r.environment = 'trino_bi_2'").mapTo(Integer.class).one()).intValue());

        Answer again = root("PUT", "/api/v1/trino-backends", bi("name", "trino-bi-3", "proxyTo", url, "routingGroup", "bi", "memoryMb", 2048));
        refused(again, 409, "ENVIRONMENT_TAKEN");
        assertEquals(0, count("SELECT COUNT(*) FROM gateway_backend WHERE name = 'trino-bi-3'"));
        Answer other = root("PUT", "/api/v1/trino-backends", bi("name", "trino-bi-2", "proxyTo", "http://127.0.0.1:" + trinoLocal.getAddress().getPort()));
        refused(other, 409, "ENVIRONMENT_CHANGED");

        ok(root("DELETE", "/api/v1/trino-backends/trino-bi-2", null));
        assertEquals(0, count("SELECT COUNT(*) FROM uqp_trino_backstop WHERE cluster = 'trino-bi-2'"), "its numbers go, Trino's tree stays");
        assertNotNull(rg.withHandle(h -> h.createQuery("SELECT name FROM resource_groups WHERE environment = 'trino_bi_2' AND parent IS NULL").mapTo(String.class).one()));
        ok(root("PUT", "/api/v1/trino-backends", bi("name", "trino-bi-2", "proxyTo", url, "routingGroup", "bi")));
        assertEquals(1, count("SELECT COUNT(*) FROM uqp_trino_backstop WHERE cluster = 'trino-bi-2' AND part = 'analytic'"),
                "registered again: the tree already in Trino is taken over");
    }

    @Test
    @Order(29)
    void manualApplyRepairsDriftAndDeletingBackstopKeepsTheRegisteredTree()
            throws Exception
    {
        String cluster = "manual-backstop";
        String environment = "manual_backstop";
        String path = "/api/v1/trino-backstop/" + cluster;
        HttpServer coordinator = fakeTrino(environment);
        try {
            String url = "http://127.0.0.1:" + coordinator.getAddress().getPort();
            ok(root("PUT", "/api/v1/trino-backends", bi("name", cluster, "proxyTo", url, "routingGroup", "bi", "memoryMb", 1024)));
            var expected = TrinoBackstop.suggested(1024);
            long initialWrite = lastChange("trino-backstop", cluster, "APPLY");
            rg.useHandle(h -> assertEquals(1, h.execute(
                    "UPDATE resource_groups SET hard_concurrency_limit = 99 WHERE environment = ? AND name = 'analytic'", environment)));

            Answer applied = root("POST", path + "/apply", null);
            ok(applied);
            assertEquals("ok", applied.json().path("status").asText());
            assertEquals(cluster, applied.json().path("cluster").asText());
            assertEquals(environment, applied.json().path("environment").asText());
            assertEquals(1, applied.json().at("/written/updated").asInt());
            assertEquals(expected, writer.existing(environment).orElseThrow());
            long repaired = lastChange("trino-backstop", cluster, "APPLY");
            assertTrue(repaired > initialWrite);

            Answer deleted = root("DELETE", path, null);
            ok(deleted);
            assertEquals("ok", deleted.json().path("status").asText());
            assertEquals(cluster, deleted.json().path("cluster").asText());
            assertEquals(0, count("SELECT COUNT(*) FROM uqp_trino_backstop WHERE cluster = 'manual-backstop'"));
            assertEquals(url, text("SELECT backend_url FROM gateway_backend WHERE name = 'manual-backstop'"));
            assertEquals(expected, writer.existing(environment).orElseThrow());
            assertTrue(lastChange("trino-backstop", cluster, "DELETE") > repaired);
            refused(root("POST", path + "/apply", null), 404, "NOT_FOUND");
        }
        finally {
            coordinator.stop(0);
            jdbi.useTransaction(h -> {
                h.execute("DELETE FROM uqp_trino_backstop WHERE cluster = ?", cluster);
                h.execute("DELETE FROM gateway_backend WHERE name = ?", cluster);
            });
            rg.useHandle(h -> h.execute("DELETE FROM resource_groups WHERE environment = ?", environment));
        }
    }

    @Test
    @Order(20)
    void theCoordinatorOwnsTheBackstopEnvironmentOnSaveApplyAndStartup()
            throws Exception
    {
        HttpServer coordinator = fakeTrino("guard_live");
        try {
            String cluster = "guard-trino";
            String path = "/api/v1/trino-backstop/" + cluster;
            String url = "http://127.0.0.1:" + coordinator.getAddress().getPort();
            var parts = TrinoBackstop.partsJson(TrinoBackstop.suggested(1024));
            var valid = Map.of("environment", "guard_live", "parts", parts);
            ok(root("PUT", "/api/v1/trino-backends", bi("name", cluster, "proxyTo", url, "routingGroup", "bi", "backstop", parts)));
            var saved = jdbi.withHandle(h -> TrinoBackstopWriter.stored(h, cluster).orElseThrow());
            var tree = writer.existing("guard_live");
            assertTrue(tree.isPresent());
            refused(root("PUT", path, bi("environment", "guard_foreign", "parts", TrinoBackstop.partsJson(TrinoBackstop.suggested(2048)))), 409, "ENVIRONMENT_CHANGED");
            assertEquals(saved, jdbi.withHandle(h -> TrinoBackstopWriter.stored(h, cluster).orElseThrow()));
            assertEquals(tree, writer.existing("guard_live"));
            assertEquals(0, rg.withHandle(h -> h.createQuery("SELECT COUNT(*) FROM resource_groups WHERE environment = 'guard_foreign'").mapTo(Integer.class).one()).intValue());

            // Stage a previous release's four wrong rows and a matching foreign tree. Its numbers alone look in sync.
            jdbi.useHandle(h -> h.execute("UPDATE uqp_trino_backstop SET environment = 'guard_foreign' WHERE cluster = ?", cluster));
            rg.useHandle(h -> h.execute("UPDATE resource_groups SET environment = 'guard_foreign' WHERE environment = 'guard_live'"));
            assertBackstopWritesRefused(cluster, "guard_foreign");
            ok(root("PUT", path, valid));
            assertEquals(4, count("SELECT COUNT(*) FROM uqp_trino_backstop WHERE cluster = 'guard-trino' AND environment = 'guard_live'"));
            assertEquals(tree, writer.existing("guard_live"));

            // The root still points at a matching live tree, but one child claims a different environment.
            jdbi.useHandle(h -> h.execute("UPDATE uqp_trino_backstop SET environment = 'guard_foreign' WHERE cluster = ? AND part = 'analytic'", cluster));
            String otherUrl = "http://127.0.0.1:" + trinoLocal.getAddress().getPort();
            refused(root("PUT", "/api/v1/trino-backends", bi("name", cluster, "proxyTo", otherUrl)), 409, "BACKSTOP_INCOMPLETE");
            assertEquals(url, text("SELECT backend_url FROM gateway_backend WHERE name = 'guard-trino'"));
            assertBackstopWritesRefused(cluster, "guard_live");
            ok(root("PUT", path, valid));
            assertEquals(4, count("SELECT COUNT(*) FROM uqp_trino_backstop WHERE cluster = 'guard-trino' AND environment = 'guard_live'"));
            assertEquals(tree, writer.existing("guard_live"));

            // A failed or removed gateway registration may leave four intact configuration rows.
            jdbi.useHandle(h -> h.execute("DELETE FROM gateway_backend WHERE name = ?", cluster));
            assertBackstopWritesRefused(cluster, "guard_live");
            ok(root("PUT", "/api/v1/trino-backends", bi("name", cluster, "proxyTo", url, "routingGroup", "bi", "backstop", parts)));
            assertEquals(tree, writer.existing("guard_live"), "registration may retry against the verified coordinator");
            ok(root("DELETE", "/api/v1/trino-backends/" + cluster, null));
        }
        finally {
            coordinator.stop(0);
        }
    }

    private static void assertBackstopWritesRefused(String cluster, String environment)
            throws Exception
    {
        Answer listing = root("GET", "/api/v1/trino-backstop", null);
        ok(listing);
        List<String> statuses = new ArrayList<>();
        listing.json().path("clusters").forEach(row -> {
            if (cluster.equals(row.path("cluster").asText())) {
                statuses.add(row.path("sync").asText());
            }
        });
        assertEquals(1, statuses.size());
        assertFalse(statuses.contains("IN_SYNC"), "the rows and the tree agree, but this cluster does not own that binding");
        String changed = "SELECT hard_concurrency_limit FROM resource_groups WHERE name = 'global' AND environment = ?";
        rg.useHandle(h -> h.execute("UPDATE resource_groups SET hard_concurrency_limit = 12345 WHERE name = 'global' AND environment = ?", environment));
        Answer manual = root("POST", "/api/v1/trino-backstop/" + cluster + "/apply", null);
        assertTrue(manual.status() == 409 || manual.status() == 404, String.valueOf(manual.json()));
        assertEquals(12345, rg.withHandle(h -> h.select(changed, environment).mapTo(Integer.class).one()).intValue());
        writer.reconcileAll();
        assertEquals(12345, rg.withHandle(h -> h.select(changed, environment).mapTo(Integer.class).one()).intValue());
    }

    @Test
    @Order(21)
    void manualApplyChecksTheAddressAgainAfterAnUnlockedNetworkProbe()
            throws Exception
    {
        String cluster = "probe-race";
        AtomicBoolean pause = new AtomicBoolean();
        CountDownLatch requested = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        HttpServer coordinator = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        coordinator.createContext("/v1/info", ex -> {
            if (pause.get()) {
                requested.countDown();
                try {
                    if (!resume.await(8, TimeUnit.SECONDS)) {
                        reply(ex, 503, "{}");
                        return;
                    }
                }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    ex.close();
                    return;
                }
            }
            reply(ex, 200, "{\"environment\":\"probe_race\"}");
        });
        coordinator.start();
        try (var worker = Executors.newVirtualThreadPerTaskExecutor()) {
            String url = "http://127.0.0.1:" + coordinator.getAddress().getPort();
            ok(root("PUT", "/api/v1/trino-backends", bi("name", cluster, "proxyTo", url, "routingGroup", "bi", "memoryMb", 1024)));
            rg.useHandle(h -> h.execute("UPDATE resource_groups SET hard_concurrency_limit = 12345 WHERE name = 'global' AND environment = 'probe_race'"));
            pause.set(true);
            var apply = worker.submit(() -> root("POST", "/api/v1/trino-backstop/" + cluster + "/apply", null));
            try {
                assertTrue(requested.await(5, TimeUnit.SECONDS), "the old coordinator received the request");
                rg.useHandle(h -> {
                    assertTrue(h.select("SELECT pg_try_advisory_lock(hashtext(?))", TrinoBackstopWriter.LOCK_NAME).mapTo(Boolean.class).one(),
                            "another connection can take the global RG lock while /v1/info is pending");
                    h.select("SELECT pg_advisory_unlock(hashtext(?))", TrinoBackstopWriter.LOCK_NAME).mapTo(Boolean.class).one();
                });
                jdbi.useHandle(h -> {
                    h.execute("SET lock_timeout = '2s'");
                    assertEquals(1, h.execute("UPDATE gateway_backend SET backend_url = ? WHERE name = ?",
                            "http://127.0.0.1:" + trinoLocal.getAddress().getPort(), cluster));
                });
            }
            finally {
                resume.countDown();
            }
            Answer result = apply.get(10, TimeUnit.SECONDS);
            refused(result, 409, "BACKSTOP_NOT_APPLIED");
            assertEquals("ENVIRONMENT_CHANGED", result.json().path("cause").asText());
            assertEquals(12345, rg.withHandle(h -> h.select("SELECT hard_concurrency_limit FROM resource_groups WHERE name = 'global' AND environment = 'probe_race'")
                    .mapTo(Integer.class).one()).intValue());
        }
        finally {
            resume.countDown();
            coordinator.stop(0);
            jdbi.useTransaction(h -> {
                h.execute("DELETE FROM uqp_trino_backstop WHERE cluster = ?", cluster);
                h.execute("DELETE FROM gateway_backend WHERE name = ?", cluster);
            });
            rg.useHandle(h -> h.execute("DELETE FROM resource_groups WHERE environment = 'probe_race'"));
        }
    }

    // ------------------------------------------------------------------ allowed networks

    @Test
    @Order(19)
    void networksAreStoredInOneFormTheGatewayCanMatch()
            throws Exception
    {
        Answer v4 = root("POST", "/api/v1/allowed-networks", bi("entry", "analytic", "cidr", " 10.1.2.3/8 "));
        ok(v4);
        assertEquals("10.0.0.0/8", v4.json().path("cidr").asText(), "host bits cleared");
        assertEquals("2001:db8::/32", root("POST", "/api/v1/allowed-networks", bi("entry", "analytic", "cidr", "2001:DB8:0:0::1/32")).json().path("cidr").asText());
        for (String bad : List.of("::ffff:10.0.0.1", "010.0.0.0/8", "10.1", "10.0.0.0/255.0.0.0", "example.com/8")) {
            Answer refused = root("POST", "/api/v1/allowed-networks", bi("entry", "analytic", "cidr", bad));
            refused(refused, 400, "VALIDATION_FAILED");
            assertEquals("cidr", refused.field(), bad);
        }
        // removed by any writing of the same range
        ok(root("DELETE", "/api/v1/allowed-networks?entry=analytic&cidr=10.9.9.9%2F8", null));
        ok(root("DELETE", "/api/v1/allowed-networks?entry=analytic&cidr=2001%3A0db8%3A%3A%2F32", null));
        assertEquals("0.0.0.0/0", text("SELECT STRING_AGG(cidr, ',' ORDER BY cidr) FROM uqp_allowed_network WHERE entry = 'analytic'"));
        refused(root("DELETE", "/api/v1/allowed-networks?entry=analytic&cidr=0.0.0.0%2F0", null), 400, "VALIDATION_FAILED");
    }

    // ------------------------------------------------------------------ V5 governance, routing & approvals

    @Test
    @Order(24)
    void governanceEnforcesVipIsolationDefaultRgReadOnlyIntraTenantOverrideCapAndHrLookup()
            throws Exception
    {
        // Public tenant cannot have tenant admins assigned.
        Answer pubAdmin = root("PUT", "/api/v1/tenants/public", bi("admins", List.of(LI)));
        refused(pubAdmin, 400, "VALIDATION_FAILED");
        assertEquals("admins", pubAdmin.field());

        // Platform admin updates VIP tier and 6-dimension isolation on tenant bi.
        Answer vipUpdated = root("PUT", "/api/v1/tenants/bi", bi("vipTier", "P0", "isolation", Map.of("trino", "VIP_ELASTIC", "dbAnalytic", "DEDICATED")));
        ok(vipUpdated);
        assertEquals("P0", vipUpdated.json().path("vipTier").asText());
        assertEquals("VIP_ELASTIC", vipUpdated.json().path("isolation").path("trino").asText());
        assertEquals("DEDICATED", vipUpdated.json().path("isolation").path("dbAnalytic").asText());
        assertEquals("SHARED", vipUpdated.json().path("isolation").path("spark").asText());

        // Tenant default resource group is read-only for tenant admins (both edit and quota override are forbidden).
        refused(li("PUT", "/api/v1/resource-groups", bi("name", "rg_bi", "maxConcurrency", 99)), 403, "PLATFORM_ADMIN_ONLY");
        ok(root("PUT", "/api/v1/resource-groups", bi("name", "rg_bi", "maxConcurrency", 6)));
        refused(li("POST", "/api/v1/quota-overrides", bi("resourceGroup", "rg_bi", "maxConcurrency", 5, "ttlSeconds", 300, "reason", "default rg")), 403, "DEFAULT_RG_PROTECTED");

        // Intra-tenant temporary override on a non-default sub-group cannot exceed tenant quota ceiling (bi has trinoQuota=7, sparkQuota=0).
        ok(li("POST", "/api/v1/resource-groups", bi("name", "rg_bi_sub", "tenant", "bi", "trinoGroup", "bi", "maxConcurrency", 4, "maxConcurrencyPerAccount", 2)));
        Answer tooHigh = li("POST", "/api/v1/quota-overrides", bi("resourceGroup", "rg_bi_sub", "maxConcurrency", 20, "ttlSeconds", 300, "reason", "burst"));
        refused(tooHigh, 400, "VALIDATION_FAILED");
        assertEquals("maxConcurrency", tooHigh.field());
        Answer withinCeiling = li("POST", "/api/v1/quota-overrides", bi("resourceGroup", "rg_bi_sub", "maxConcurrency", 5, "ttlSeconds", 300, "reason", "within quota"));
        ok(withinCeiling);
        ok(li("DELETE", "/api/v1/quota-overrides/" + withinCeiling.json().path("id").asLong(), null));
        Answer dbOverCap = li("POST", "/api/v1/quota-overrides", bi("resourceGroup", "rg_bi_sub", "dbMaxConcurrency", 10, "ttlSeconds", 300, "reason", "db burst"));
        refused(dbOverCap, 400, "VALIDATION_FAILED");
        assertEquals("dbMaxConcurrency", dbOverCap.field());
        Answer perEngineOv = li("POST", "/api/v1/quota-overrides", bi("resourceGroup", "rg_bi_sub", "trinoMaxConcurrency", 7, "dbMaxConcurrency", 6, "ttlSeconds", 300, "reason", "per-engine"));
        ok(perEngineOv);
        ok(li("DELETE", "/api/v1/quota-overrides/" + perEngineOv.json().path("id").asLong(), null));
        ok(li("DELETE", "/api/v1/resource-groups/rg_bi_sub", null));

        // HR lookup scopes by tenant visibility without leaking the target tenant name in 403 messages.
        Answer hrBi = li("GET", "/api/v1/hr/lookup?account=zhang", null);
        ok(hrBi);
        assertEquals("bi", hrBi.json().path("tenant").asText());
        assertTrue(hrBi.json().path("knownInHr").asBoolean());
        Answer hrDenied = li("GET", "/api/v1/hr/lookup?account=alice", null);
        refused(hrDenied, 403, "NOT_YOUR_TENANT");
        assertFalse(hrDenied.json().path("message").asText("").contains("public"), "must not leak target tenant name");
        ok(root("GET", "/api/v1/hr/lookup?account=alice", null));
    }

    @Test
    @Order(25)
    void trinoRoutingPolicyHotReloadsAndDryRunEnforcesTenantGuardrails()
            throws Exception
    {
        HttpServer routerSvc = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        routerSvc.createContext("/route-allow", ex -> reply(ex, 200, "{\"routingGroup\":\"adhoc\",\"errors\":[]}"));
        routerSvc.createContext("/route-deny", ex -> reply(ex, 200, "{\"routingGroup\":\"secret_cluster\",\"errors\":[]}"));
        routerSvc.createContext("/route-bad-tag", ex -> reply(ex, 200, "{\"routingGroup\":\"adhoc\",\"externalHeaders\":{\"X-Trino-Client-Tags\":\"uqp.vip=P0\"}}"));
        routerSvc.start();
        try {
            String baseUrl = "http://127.0.0.1:" + routerSvc.getAddress().getPort();
            Answer initial = li("GET", "/api/v1/trino-routing", null);
            ok(initial);
            assertEquals("OFF", initial.json().path("mode").asText());
            assertFalse(initial.json().path("canEdit").asBoolean());
            refused(li("PUT", "/api/v1/trino-routing", bi("mode", "SHADOW")), 403, "PLATFORM_ADMIN_ONLY");

            Answer saved = root("PUT", "/api/v1/trino-routing", bi("mode", "CANARY", "canaryPercent", 25, "externalUrl", baseUrl + "/route-allow", "timeoutMs", 500));
            ok(saved);
            assertEquals("CANARY", saved.json().path("mode").asText());
            assertEquals(25, saved.json().path("canaryPercent").asInt());

            // Dry-run applies allowed group (bi allows ["adhoc", "bi"], default rg_bi uses "bi").
            Answer applied = li("POST", "/api/v1/trino-routing/dry-run", bi("account", "zhang", "sql", "SELECT 1"));
            ok(applied);
            assertEquals("bi", applied.json().path("staticResult").path("trinoGroup").asText());
            assertEquals("adhoc", applied.json().path("externalResult").path("effectiveRoutingGroup").asText());
            assertEquals("APPLIED", applied.json().path("externalResult").path("guardrailStatus").asText());

            // Guardrail blocks unallowed group and reserved uqp.* client tags.
            Answer blocked = root("POST", "/api/v1/trino-routing/dry-run", bi("account", "zhang", "externalUrlOverride", baseUrl + "/route-deny"));
            ok(blocked);
            assertEquals("bi", blocked.json().path("externalResult").path("effectiveRoutingGroup").asText());
            assertEquals("REJECTED_NOT_ALLOWED", blocked.json().path("externalResult").path("guardrailStatus").asText());

            Answer badTag = root("POST", "/api/v1/trino-routing/dry-run", bi("account", "zhang", "externalUrlOverride", baseUrl + "/route-bad-tag"));
            ok(badTag);
            assertEquals("bi", badTag.json().path("externalResult").path("effectiveRoutingGroup").asText());
            assertEquals("REJECTED_FORBIDDEN_TAG", badTag.json().path("externalResult").path("guardrailStatus").asText());

            // Restore policy back to OFF via change log.
            long changeId = lastChange("trino-routing-policy", "platform", "UPDATE");
            ok(root("POST", "/api/v1/changes/" + changeId + "/restore", null));
            assertEquals("OFF", root("GET", "/api/v1/trino-routing", null).json().path("mode").asText());
        }
        finally {
            routerSvc.stop(0);
        }
    }

    private static JsonNode workspaceLookup(String path)
            throws Exception
    {
        HttpResponse<String> response = CLIENT.send(HttpRequest.newBuilder(URI.create(base + path))
                .header("Authorization", "Bearer workspace-token").GET().build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, response.statusCode(), response.body());
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElse(""));
        return Json.MAPPER.readTree(response.body());
    }

    @Test
    @Order(29)
    void workspaceReadsTheSameTenantForIdentityQuotaAndServiceAccounts()
            throws Exception
    {
        JsonNode identity = workspaceLookup("/internal/v1/workspace/identity/zhang");
        assertEquals("zhang", identity.path("account").asText());
        assertEquals("bi", identity.path("tenant").asText());
        assertEquals("rg_bi", identity.path("defaultResourceGroup").asText());
        assertEquals(12, identity.path("trinoQuota").asInt(-1));
        assertEquals(0, identity.path("sparkQuota").asInt(-1));

        JsonNode quota = workspaceLookup("/internal/v1/workspace/quota?tenant=bi&account=zhang");
        assertEquals("bi", quota.path("tenantId").asText());
        assertEquals("rg_bi", quota.path("resourceGroup").asText());
        assertEquals(identity.path("trinoQuota"), quota.path("trinoQuota"));
        assertEquals(identity.path("sparkQuota"), quota.path("sparkQuota"));
        assertTrue(quota.path("liveUsageAvailable").asBoolean());
        assertEquals("bi", quota.path("liveUsage").path("tenant").asText());

        JsonNode directory = workspaceLookup("/internal/v1/workspace/service-accounts?tenant=bi");
        assertEquals("bi", directory.path("tenant").asText());
        JsonNode accounts = directory.path("serviceAccounts");
        assertEquals(List.of("svc_bi_etl"), names(accounts, "account"));
        assertEquals("bi", accounts.path(0).path("tenant").asText());
        assertEquals("AGENT", accounts.path(0).path("workload").asText());
        assertEquals("ACTIVE", accounts.path(0).path("status").asText());
    }

    @Test
    @Order(30)
    void rejectingAQuotaRequestRecordsTheReviewWithoutChangingTheQuota()
            throws Exception
    {
        int before = count("SELECT trino_quota FROM uqp_tenant WHERE id = 'bi'");
        Answer submitted = li("POST", "/api/v1/approvals", bi("tenant", "bi", "kind", "TENANT_QUOTA",
                "payload", Map.of("trinoQuota", before + 1), "reason", "申请增加一个并发"));
        ok(submitted);
        long id = submitted.json().path("id").asLong();
        String path = "/api/v1/approvals/" + id + "/reject";
        refused(li("POST", path, bi("note", "self")), 403, "PLATFORM_ADMIN_ONLY");
        Answer rejected = root("POST", path, bi("note", "容量不足"));
        ok(rejected);
        assertEquals("REJECTED", rejected.json().path("requestStatus").asText());
        assertEquals(ROOT, rejected.json().path("reviewer").asText());
        assertEquals("容量不足", rejected.json().path("reviewNote").asText());
        assertEquals("REJECTED", text("SELECT status FROM uqp_approval_request WHERE id = " + id));
        assertEquals(before, count("SELECT trino_quota FROM uqp_tenant WHERE id = 'bi'"));
        refused(root("POST", "/api/v1/approvals/" + id + "/approve", bi()), 409, "ALREADY_REVIEWED");
    }

    @Test
    @Order(26)
    void approvalsCloseTheLoopAtomicallyAndPoolScopedAdapterTokensIsolateDatasources()
            throws Exception
    {
        // Tenant admin submits quota upgrade request; platform admin approves atomically.
        Answer reqQuota = li("POST", "/api/v1/approvals", bi("tenant", "bi", "kind", "TENANT_QUOTA",
                "payload", Map.of("trinoQuota", 12, "defaultMaxConcurrency", 8), "reason", "季度大促扩容"));
        ok(reqQuota);
        long quotaReqId = reqQuota.json().path("id").asLong();
        refused(li("POST", "/api/v1/approvals/" + quotaReqId + "/approve", bi("note", "self")), 403, "PLATFORM_ADMIN_ONLY");
        Answer approvedQuota = root("POST", "/api/v1/approvals/" + quotaReqId + "/approve", bi("note", "同意扩容"));
        ok(approvedQuota);
        assertEquals("APPROVED", approvedQuota.json().path("requestStatus").asText());
        assertEquals(12, count("SELECT trino_quota FROM uqp_tenant WHERE id = 'bi'"));
        assertEquals(8, count("SELECT max_concurrency FROM uqp_resource_group WHERE name = 'rg_bi'"));
        refused(root("POST", "/api/v1/approvals/" + quotaReqId + "/approve", bi("note", "dup")), 409, "ALREADY_REVIEWED");

        // Tenant admin submits extra concurrency request; approval creates a real tenant extra grant.
        Answer reqExtra = li("POST", "/api/v1/approvals", bi("tenant", "bi", "kind", "TENANT_EXTRA_CONCURRENCY",
                "payload", Map.of("engine", "trino", "extraConcurrency", 3, "ttlSeconds", 1800), "reason", "临时补数"));
        ok(reqExtra);
        ok(root("POST", "/api/v1/approvals/" + reqExtra.json().path("id").asLong() + "/approve", bi()));
        assertEquals(1, count("SELECT COUNT(*) FROM uqp_quota_override WHERE grant_tenant = 'bi' AND extra_concurrency = 3"));

        // Tenant admin submits isolation upgrade and cancels another request.
        Answer reqIso = li("POST", "/api/v1/approvals", bi("tenant", "bi", "kind", "RESOURCE_ISOLATION",
                "payload", Map.of("dimension", "spark", "targetMode", "DEDICATED"), "reason", "核心任务独占 Spark"));
        ok(reqIso);
        long isoReqId = reqIso.json().path("id").asLong();
        Answer approvedIso = root("POST", "/api/v1/approvals/" + isoReqId + "/approve", bi());
        ok(approvedIso);
        assertEquals("DELIVERY_PENDING", approvedIso.json().path("requestStatus").asText());
        assertEquals("DEDICATED", root("GET", "/api/v1/tenants/bi", null).json().path("isolation").path("spark").asText());
        Answer deliveredIso = root("POST", "/api/v1/approvals/" + isoReqId + "/deliver",
                bi("deliveryRef", "gitops-pr-42", "note", "Helm values 已更新"));
        ok(deliveredIso);
        assertEquals("APPROVED", deliveredIso.json().path("requestStatus").asText());
        assertEquals("gitops-pr-42", deliveredIso.json().path("deliveryRef").asText());

        Answer reqCancel = li("POST", "/api/v1/approvals", bi("tenant", "bi", "kind", "RESOURCE_SCALE",
                "payload", Map.of("engine", "TRINO", "targetName", "bi", "desiredSpec", "replicas=4"), "reason", "撤销测试"));
        ok(reqCancel);
        ok(li("POST", "/api/v1/approvals/" + reqCancel.json().path("id").asLong() + "/cancel", null));

        // Retired DB/Spark adapter credential endpoint is removed in All-in-Trino: even a legacy adapter token gets 404 NOT_FOUND.
        HttpResponse<String> retired = CLIENT.send(HttpRequest.newBuilder(URI.create(base + "/internal/v1/datasources/48/connection?usage=analytic"))
                .header("Authorization", "Bearer bi-pool-token").GET().build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(404, retired.statusCode(), retired.body());
        assertEquals("NOT_FOUND", Json.tryParse(retired.body()).path("code").asText());

        // Live /internal/v1/workspace/** rejects wrong-scope internal tokens with 403 WRONG_TOKEN_SCOPE.
        HttpResponse<String> wrongCaller = CLIENT.send(HttpRequest.newBuilder(URI.create(base + "/internal/v1/workspace/identity/" + LI))
                .header("Authorization", "Bearer shared-adapter-token").GET().build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(403, wrongCaller.statusCode(), wrongCaller.body());
        assertEquals("WRONG_TOKEN_SCOPE", Json.tryParse(wrongCaller.body()).path("code").asText());

        // Emergency person revocation (uqp_person_revocation) immediately invalidates previously issued console cookies.
        Instant issuedBefore = Instant.now().minusSeconds(5).truncatedTo(ChronoUnit.SECONDS);
        String liCookie = SessionService.COOKIE_NAME + "=" + sessions.encode(new SessionService.Session(LI, issuedBefore.plus(SessionService.TTL), issuedBefore));
        HttpResponse<String> beforeRevoke = CLIENT.send(HttpRequest.newBuilder(URI.create(base + "/api/v1/tenants"))
                .header("Cookie", liCookie).GET().build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, beforeRevoke.statusCode(), beforeRevoke.body());
        assertEquals(200, root("POST", "/api/v1/person-revocations", Map.of("account", LI, "reason", "emergency offboarding")).status());
        HttpResponse<String> afterRevoke = CLIENT.send(HttpRequest.newBuilder(URI.create(base + "/api/v1/tenants"))
                .header("Cookie", liCookie).GET().build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(401, afterRevoke.statusCode(), afterRevoke.body());
        assertEquals(200, root("DELETE", "/api/v1/person-revocations/" + LI, null).status());
        HttpResponse<String> afterClear = CLIENT.send(HttpRequest.newBuilder(URI.create(base + "/api/v1/tenants"))
                .header("Cookie", liCookie).GET().build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, afterClear.statusCode(), afterClear.body());
    }

    @Test
    @Order(27)
    void dedicatedGatewaysBindViaApprovalOrPutAndCleanUpOnDowngrade()
            throws Exception
    {
        // Public tenant cannot bind a dedicated gateway.
        Answer pubRefused = root("PUT", "/api/v1/tenants/public/gateways/analytic",
                bi("endpointUrl", "https://pub-gw.internal:8443"));
        refused(pubRefused, 400, "VALIDATION_FAILED");
        assertEquals("tenant", pubRefused.field());

        // Approval workflow for gatewayAnalytic -> DEDICATED requires endpointUrl on deliver.
        Answer reqGw = li("POST", "/api/v1/approvals", bi("tenant", "bi", "kind", "RESOURCE_ISOLATION",
                "payload", Map.of("dimension", "gatewayAnalytic", "targetMode", "DEDICATED"), "reason", "核心分析独占网关"));
        ok(reqGw);
        long gwReqId = reqGw.json().path("id").asLong();
        Answer approvedGw = root("POST", "/api/v1/approvals/" + gwReqId + "/approve", bi());
        ok(approvedGw);
        assertEquals("DELIVERY_PENDING", approvedGw.json().path("requestStatus").asText());

        Answer noUrl = root("POST", "/api/v1/approvals/" + gwReqId + "/deliver", bi("deliveryRef", "PR-900"));
        refused(noUrl, 400, "VALIDATION_FAILED");
        assertEquals("endpointUrl", noUrl.field());

        Answer deliveredGw = root("POST", "/api/v1/approvals/" + gwReqId + "/deliver",
                bi("deliveryRef", "PR-901", "endpointUrl", "https://bi-analytic.internal:8443", "gatewayName", "uqp-gw-bi"));
        ok(deliveredGw);
        assertEquals("APPROVED", deliveredGw.json().path("requestStatus").asText());
        assertEquals("https://bi-analytic.internal:8443", deliveredGw.json().path("gateway").path("endpointUrl").asText());
        assertEquals("https://bi-analytic.internal:8443",
                root("GET", "/api/v1/tenants/bi", null).json().path("dedicatedGateways").path("analytic").path("endpointUrl").asText());

        // Direct PUT for serving mode auto-flips isolation.gatewayServing to DEDICATED.
        Answer servingPut = root("PUT", "/api/v1/tenants/bi/gateways/serving",
                bi("endpointUrl", "https://bi-serving.internal:8443", "gatewayName", "uqp-serving-bi"));
        ok(servingPut);
        assertEquals("DEDICATED", root("GET", "/api/v1/tenants/bi", null).json().path("isolation").path("gatewayServing").asText());

        // Downgrading gatewayAnalytic -> SHARED removes only the analytic row while keeping serving.
        ok(root("PUT", "/api/v1/tenants/bi", bi("isolation", Map.of("gatewayAnalytic", "SHARED"))));
        JsonNode biGws = root("GET", "/api/v1/tenants/bi", null).json().path("dedicatedGateways");
        assertTrue(biGws.path("analytic").isMissingNode());
        assertEquals("https://bi-serving.internal:8443", biGws.path("serving").path("endpointUrl").asText());

        // Explicit DELETE removes serving row.
        ok(root("DELETE", "/api/v1/tenants/bi/gateways/serving", null));
        assertEquals(0, root("GET", "/api/v1/tenants/bi", null).json().path("dedicatedGateways").size());
    }
}
