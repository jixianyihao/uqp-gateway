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
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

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

    private record Answer(int status, JsonNode json)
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
        writer = new TrinoBackstopWriter(jdbi, rg, null, 2);
        // Callers sign in with a real session cookie; there are no internal tokens here.
        AccessGuard guard = new AccessGuard(sessions, new InternalTokens(keys.resolve("no-internal-tokens"), Clock.systemUTC()), users::of);
        console = WebServer.create(guard::check,
                router -> ConsoleApp.routes(router, config, jdbi, crypto, tokens, new GatewayClient(fakeBase, CLIENT, tokens), sessions,
                        new SsoClient(fakeBase, "uqp-gateway", CLIENT), new EnterpriseDirectory(fakeBase, fakeBase, CLIENT), writer, new TrinoInfoClient(CLIENT)),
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
                    String tenant = query.substring("tenant=".length());
                    int[] n = TENANT_COUNTS.getOrDefault(tenant, new int[] {0, 0});
                    reply(ex, 200, "{\"tenant\":\"" + tenant + "\",\"trinoConcurrency\":" + n[0] + ",\"sparkConcurrency\":" + n[1] + "}");
                }
                else {
                    reply(ex, 200, "{\"groupConcurrency\":1,\"cpu1dMs\":5,\"cpu7dMs\":9,\"spark1dMs\":0,\"spark7dMs\":0,\"sparkPoolConcurrency\":2}");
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
        if (user != null) {
            b.header("Cookie", SessionService.COOKIE_NAME + "=" + sessions.encode(sessions.start(user)));
        }
        HttpResponse<String> r = CLIENT.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        return new Answer(r.statusCode(), Json.tryParse(r.body()));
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
    @Order(11)
    void tenantAdminsReadDataSourcesAndNeverSeeThePlatformsPages()
            throws Exception
    {
        Answer ds = li("GET", "/api/v1/datasources", null);
        ok(ds);
        assertTrue(ds.json().path("datasources").size() >= 3);
        ds.json().path("datasources").forEach(d -> assertEquals(List.of("cid", "name", "engine"), List.copyOf(Json.MAPPER.convertValue(d, Map.class).keySet())));
        assertTrue(root("GET", "/api/v1/datasources", null).json().path("datasources").path(0).has("secrets"));
        refused(li("POST", "/api/v1/datasources", bi("cid", "77", "name", "x", "engine", "MYSQL")), 403, "PLATFORM_ADMIN_ONLY");
        for (String path : List.of("/api/v1/allowed-networks", "/api/v1/guard-rules", "/api/v1/spark-pools", "/api/v1/query-ceiling",
                "/api/v1/trino-backends", "/api/v1/trino-backstop", "/api/v1/person-revocations", "/api/v1/adapter-caps", "/api/v1/adapter-groups")) {
            refused(li("GET", path, null), 403, "PLATFORM_ADMIN_ONLY");
        }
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
        ok(li("PUT", "/api/v1/resource-groups", bi("name", "rg_bi_etl", "maxConcurrency", 9)));
        Answer changes = li("GET", "/api/v1/changes", null);
        ok(changes);
        changes.json().path("entries").forEach(e -> assertEquals("bi", e.path("tenant").asText(), "only his tenants' records: " + e));

        long update = lastChange("resource-group", "rg_bi_etl", "UPDATE");
        ok(li("POST", "/api/v1/changes/" + update + "/restore", null));
        assertEquals(3, count("SELECT max_concurrency FROM uqp_resource_group WHERE name = 'rg_bi_etl'"));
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
        TENANT_COUNTS.put("bi", new int[] {2, 0});
        Answer li = li("GET", "/api/v1/overview", null);
        ok(li);
        JsonNode tenant = li.json().path("tenants").path(0);
        assertEquals("bi", tenant.path("id").asText());
        assertEquals(7, tenant.path("trinoQuota").asInt());
        assertEquals(2, tenant.path("trinoConcurrency").asInt());
        assertEquals(1, li.json().path("tenants").size());
        li.json().path("groups").forEach(g -> assertEquals("bi", g.path("tenant").asText()));
        assertEquals(0, li.json().path("sparkPools").size(), "Spark pool totals are the platform's");
        Answer root = root("GET", "/api/v1/overview", null);
        assertEquals(List.of("public", "bi"), names(root.json().path("tenants"), "id"));
        assertTrue(root.json().path("sparkPools").size() >= 1);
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
}
