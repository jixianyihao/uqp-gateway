package io.uqp.console.api;

import com.fasterxml.jackson.databind.JsonNode;
import io.javalin.Javalin;
import io.javalin.testtools.JavalinTest;
import io.uqp.console.auth.AccessGuard;
import io.uqp.console.auth.ConsoleUser;
import io.uqp.console.auth.InternalTokens;
import io.uqp.console.auth.SessionService;
import io.uqp.console.http.ApiException;
import io.uqp.console.http.Json;
import io.uqp.console.http.WebServer;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for adapter-group registration ({@code POST /api/v1/adapter-groups}) and deletion
 * ({@code DELETE /api/v1/adapter-groups/{name}}) in {@link ProtectionHandler}.
 */
class ProtectionHandlerTest
{
    private static final HttpClient CLIENT = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private static final ConsoleUser ROOT = new ConsoleUser("root", true, Set.of());
    private static final ConsoleUser LI = new ConsoleUser("li", false, Set.of("bi"));

    @TempDir
    static Path noTokens;

    private static FakeConsoleDb sampleDb()
    {
        FakeConsoleDb db = new FakeConsoleDb();
        db.addTenant("bi", "商业智能", 20, 5, List.of("adhoc"), List.of("pool-a", "pool-b"), List.of("li"),
                "P1", "{}");
        return db;
    }

    private static Javalin app(FakeConsoleDb db, SessionService sessions, Restorers restorers)
    {
        Jdbi jdbi = db.jdbi();
        ProtectionHandler handler = new ProtectionHandler(jdbi, new AuditLog());
        AccessGuard guard = new AccessGuard(
                sessions,
                new InternalTokens(noTokens, Clock.systemUTC()),
                a -> "root".equals(a) ? ROOT : ("li".equals(a) ? LI : new ConsoleUser(a, false, Set.of())));
        return WebServer.create(guard::check, router -> handler.register(router, restorers), _ -> {});
    }

    private static HttpResponse<String> send(String origin, String cookie, String method, String path, Object body)
            throws Exception
    {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(origin + path))
                .header("Cookie", cookie)
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(Json.write(body)));
        if (body != null) {
            req.header("Content-Type", "application/json");
        }
        return CLIENT.send(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static JsonNode json(Map<String, Object> fields)
    {
        return Json.MAPPER.valueToTree(fields);
    }

    @Test
    void createAdapterGroupSupportsSparkAndDbWithDefaultsAndValidation()
    {
        FakeConsoleDb db = sampleDb();
        Jdbi jdbi = db.jdbi();
        ProtectionHandler handler = new ProtectionHandler(jdbi, new AuditLog());

        // 1. SPARK adapter group with default entry=analytic, port=8080, strategy=ROUND_ROBIN, dedicated ownerTenant=bi.
        Map<String, Object> sparkPayload = new LinkedHashMap<>();
        sparkPayload.put("name", " spark-pool-a ");
        sparkPayload.put("groupSlug", " spka ");
        sparkPayload.put("kind", "spark");
        sparkPayload.put("sparkPool", "pool-a");
        sparkPayload.put("statefulSet", "uqp-spark-adapter-a");
        sparkPayload.put("headlessService", "uqp-spark-adapter-a-headless.uqp.svc.cluster.local");
        sparkPayload.put("ownerTenant", "bi");

        Map<String, Object> sparkRes = jdbi.inTransaction(h -> handler.createAdapterGroup(h, ROOT, json(sparkPayload)));
        assertEquals("ok", sparkRes.get("status"));
        @SuppressWarnings("unchecked")
        Map<String, Object> sparkGroup = (Map<String, Object>) sparkRes.get("adapterGroup");
        assertEquals("spark-pool-a", sparkGroup.get("name"));
        assertEquals("spka", sparkGroup.get("groupSlug"));
        assertEquals("SPARK", sparkGroup.get("kind"));
        assertEquals("analytic", sparkGroup.get("entry"));
        assertEquals("pool-a", sparkGroup.get("sparkPool"));
        assertEquals("uqp-spark-adapter-a", sparkGroup.get("statefulSet"));
        assertEquals("uqp-spark-adapter-a-headless.uqp.svc.cluster.local", sparkGroup.get("headlessService"));
        assertEquals(8080, sparkGroup.get("port"));
        assertEquals("ROUND_ROBIN", sparkGroup.get("strategy"));
        assertEquals("bi", sparkGroup.get("ownerTenant"));

        assertEquals(1, db.audits.size());
        assertEquals("CREATE", db.audits.getFirst().get("action"));
        assertEquals("adapter-group", db.audits.getFirst().get("target_type"));
        assertEquals("spark-pool-a", db.audits.getFirst().get("target_id"));

        // 2. DB adapter group (serving) with custom port, RANDOM strategy, and sparkPool ignored/cleared to null.
        Map<String, Object> dbPayload = new LinkedHashMap<>();
        dbPayload.put("name", "db-serving-g1");
        dbPayload.put("groupSlug", "dbs1");
        dbPayload.put("kind", "DB");
        dbPayload.put("entry", "SERVING");
        dbPayload.put("sparkPool", "pool-a");
        dbPayload.put("statefulSet", "uqp-db-serving-g1");
        dbPayload.put("headlessService", "uqp-db-serving-g1-hl");
        dbPayload.put("port", 9090);
        dbPayload.put("strategy", "random");
        dbPayload.put("ownerTenant", "  ");

        Map<String, Object> dbRes = jdbi.inTransaction(h -> handler.createAdapterGroup(h, ROOT, json(dbPayload)));
        assertEquals("ok", dbRes.get("status"));
        @SuppressWarnings("unchecked")
        Map<String, Object> dbGroup = (Map<String, Object>) dbRes.get("adapterGroup");
        assertEquals("db-serving-g1", dbGroup.get("name"));
        assertEquals("dbs1", dbGroup.get("groupSlug"));
        assertEquals("DB", dbGroup.get("kind"));
        assertEquals("serving", dbGroup.get("entry"));
        assertNull(dbGroup.get("sparkPool"), "DB adapter group must always clear sparkPool to null");
        assertEquals(9090, dbGroup.get("port"));
        assertEquals("RANDOM", dbGroup.get("strategy"));
        assertNull(dbGroup.get("ownerTenant"));

        // 3. DB analytic adapter group works too.
        Map<String, Object> dbAnalyticPayload = new LinkedHashMap<>();
        dbAnalyticPayload.put("name", "db_analytic_g1");
        dbAnalyticPayload.put("groupSlug", "dba1");
        dbAnalyticPayload.put("kind", "DB");
        dbAnalyticPayload.put("entry", "analytic");
        dbAnalyticPayload.put("statefulSet", "uqp-db-analytic-g1");
        dbAnalyticPayload.put("headlessService", "uqp-db-analytic-g1.uqp.svc");
        Map<String, Object> dbAnalyticRes = jdbi.inTransaction(h -> handler.createAdapterGroup(h, ROOT, json(dbAnalyticPayload)));
        assertEquals("ok", dbAnalyticRes.get("status"));
        assertEquals(3, db.adapterGroups.size());
    }

    @Test
    void createAdapterGroupRejectsDuplicatesConflictsAndInvalidInputs()
    {
        FakeConsoleDb db = sampleDb();
        Jdbi jdbi = db.jdbi();
        ProtectionHandler handler = new ProtectionHandler(jdbi, new AuditLog());

        // Seed one SPARK adapter group bound to pool-a.
        Map<String, Object> baseSpark = new LinkedHashMap<>();
        baseSpark.put("name", "spark-pool-a");
        baseSpark.put("groupSlug", "spka");
        baseSpark.put("kind", "SPARK");
        baseSpark.put("sparkPool", "pool-a");
        baseSpark.put("statefulSet", "uqp-spark-a");
        baseSpark.put("headlessService", "uqp-spark-a-hl");
        jdbi.inTransaction(h -> handler.createAdapterGroup(h, ROOT, json(baseSpark)));

        // Non-platform admin rejected.
        ApiException denied = assertThrows(ApiException.class,
                () -> jdbi.inTransaction(h -> handler.createAdapterGroup(h, LI, json(baseSpark))));
        assertEquals(403, denied.status());

        // Duplicate name -> 409 NAME_TAKEN on field "name".
        Map<String, Object> dupName = new LinkedHashMap<>(baseSpark);
        dupName.put("groupSlug", "spkb");
        dupName.put("sparkPool", "pool-b");
        ApiException nameTaken = assertThrows(ApiException.class,
                () -> jdbi.inTransaction(h -> handler.createAdapterGroup(h, ROOT, json(dupName))));
        assertEquals(409, nameTaken.status());
        assertEquals("NAME_TAKEN", nameTaken.code());
        assertEquals("name", nameTaken.field());

        // Duplicate slug -> 409 SLUG_TAKEN on field "groupSlug".
        Map<String, Object> dupSlug = new LinkedHashMap<>(baseSpark);
        dupSlug.put("name", "spark-pool-b");
        dupSlug.put("sparkPool", "pool-b");
        ApiException slugTaken = assertThrows(ApiException.class,
                () -> jdbi.inTransaction(h -> handler.createAdapterGroup(h, ROOT, json(dupSlug))));
        assertEquals(409, slugTaken.status());
        assertEquals("SLUG_TAKEN", slugTaken.code());
        assertEquals("groupSlug", slugTaken.field());

        // Duplicate sparkPool binding -> 409 on field "sparkPool".
        Map<String, Object> dupPool = new LinkedHashMap<>(baseSpark);
        dupPool.put("name", "spark-pool-a2");
        dupPool.put("groupSlug", "spka2");
        ApiException poolTaken = assertThrows(ApiException.class,
                () -> jdbi.inTransaction(h -> handler.createAdapterGroup(h, ROOT, json(dupPool))));
        assertEquals(409, poolTaken.status());
        assertEquals("sparkPool", poolTaken.field());

        // Missing sparkPool for SPARK -> 400 on field "sparkPool".
        Map<String, Object> missingPool = new LinkedHashMap<>(baseSpark);
        missingPool.put("name", "spark-no-pool");
        missingPool.put("groupSlug", "spknp");
        missingPool.remove("sparkPool");
        ApiException noPool = assertThrows(ApiException.class,
                () -> jdbi.inTransaction(h -> handler.createAdapterGroup(h, ROOT, json(missingPool))));
        assertEquals(400, noPool.status());
        assertEquals("sparkPool", noPool.field());

        // Unknown sparkPool in DB -> 400 on field "sparkPool".
        Map<String, Object> ghostPool = new LinkedHashMap<>(missingPool);
        ghostPool.put("sparkPool", "pool-ghost");
        ApiException badPool = assertThrows(ApiException.class,
                () -> jdbi.inTransaction(h -> handler.createAdapterGroup(h, ROOT, json(ghostPool))));
        assertEquals(400, badPool.status());
        assertEquals("sparkPool", badPool.field());

        // SPARK with entry=serving -> 400 on field "entry".
        Map<String, Object> sparkServing = new LinkedHashMap<>(baseSpark);
        sparkServing.put("name", "spark-pool-b");
        sparkServing.put("groupSlug", "spkb");
        sparkServing.put("sparkPool", "pool-b");
        sparkServing.put("entry", "serving");
        ApiException badSparkEntry = assertThrows(ApiException.class,
                () -> jdbi.inTransaction(h -> handler.createAdapterGroup(h, ROOT, json(sparkServing))));
        assertEquals(400, badSparkEntry.status());
        assertEquals("entry", badSparkEntry.field());

        // DB with missing entry -> 400 on field "entry".
        Map<String, Object> dbNoEntry = new LinkedHashMap<>();
        dbNoEntry.put("name", "db-no-entry");
        dbNoEntry.put("groupSlug", "dbne");
        dbNoEntry.put("kind", "DB");
        dbNoEntry.put("statefulSet", "uqp-db");
        dbNoEntry.put("headlessService", "uqp-db-hl");
        ApiException missingEntry = assertThrows(ApiException.class,
                () -> jdbi.inTransaction(h -> handler.createAdapterGroup(h, ROOT, json(dbNoEntry))));
        assertEquals(400, missingEntry.status());
        assertEquals("entry", missingEntry.field());

        // ownerTenant=public -> 400 on field "ownerTenant".
        Map<String, Object> pubOwner = new LinkedHashMap<>(dbNoEntry);
        pubOwner.put("entry", "analytic");
        pubOwner.put("ownerTenant", "public");
        ApiException pubEx = assertThrows(ApiException.class,
                () -> jdbi.inTransaction(h -> handler.createAdapterGroup(h, ROOT, json(pubOwner))));
        assertEquals(400, pubEx.status());
        assertEquals("ownerTenant", pubEx.field());

        // ownerTenant not found -> 400 on field "ownerTenant".
        Map<String, Object> ghostOwner = new LinkedHashMap<>(pubOwner);
        ghostOwner.put("ownerTenant", "ghost_tenant");
        ApiException ghostEx = assertThrows(ApiException.class,
                () -> jdbi.inTransaction(h -> handler.createAdapterGroup(h, ROOT, json(ghostOwner))));
        assertEquals(400, ghostEx.status());
        assertEquals("ownerTenant", ghostEx.field());

        // Format validations on every field return clean 400 with exact field names.
        Map<String, Object> validDb = new LinkedHashMap<>();
        validDb.put("name", "db-valid");
        validDb.put("groupSlug", "dbv1");
        validDb.put("kind", "DB");
        validDb.put("entry", "analytic");
        validDb.put("statefulSet", "uqp-db-valid");
        validDb.put("headlessService", "uqp-db-valid.uqp.svc");

        assertFieldInvalid(jdbi, handler, validDb, "name", "A");
        assertFieldInvalid(jdbi, handler, validDb, "name", "-bad");
        assertFieldInvalid(jdbi, handler, validDb, "name", "BadName");
        assertFieldInvalid(jdbi, handler, validDb, "groupSlug", "a");
        assertFieldInvalid(jdbi, handler, validDb, "groupSlug", "ab-1");
        assertFieldInvalid(jdbi, handler, validDb, "kind", "TRINO");
        assertFieldInvalid(jdbi, handler, validDb, "entry", "adhoc");
        assertFieldInvalid(jdbi, handler, validDb, "statefulSet", "-lead");
        assertFieldInvalid(jdbi, handler, validDb, "statefulSet", "bad_under");
        assertFieldInvalid(jdbi, handler, validDb, "headlessService", ".lead");
        assertFieldInvalid(jdbi, handler, validDb, "headlessService", "Bad.Host");
        assertFieldInvalid(jdbi, handler, validDb, "port", 0);
        assertFieldInvalid(jdbi, handler, validDb, "port", 65536);
        assertFieldInvalid(jdbi, handler, validDb, "strategy", "LEAST_LOAD");
    }

    private static void assertFieldInvalid(Jdbi jdbi, ProtectionHandler handler, Map<String, Object> base, String field, Object badValue)
    {
        Map<String, Object> copy = new LinkedHashMap<>(base);
        copy.put(field, badValue);
        ApiException e = assertThrows(ApiException.class,
                () -> jdbi.inTransaction(h -> handler.createAdapterGroup(h, ROOT, json(copy))),
                field + "=" + badValue);
        assertEquals(400, e.status(), field + "=" + badValue);
        assertEquals(field, e.field(), field + "=" + badValue);
    }

    @Test
    void deleteAdapterGroupRemovesUnusedGroupAndCapsAndRejectsReferencedGroup()
    {
        FakeConsoleDb db = sampleDb();
        Jdbi jdbi = db.jdbi();
        ProtectionHandler handler = new ProtectionHandler(jdbi, new AuditLog());

        // Create two groups: one clean, one referenced by datasources.
        Map<String, Object> clean = Map.of(
                "name", "db-clean-g1",
                "groupSlug", "dbc1",
                "kind", "DB",
                "entry", "analytic",
                "statefulSet", "uqp-db-clean-g1",
                "headlessService", "uqp-db-clean-g1-hl");
        Map<String, Object> inUseAnalytic = Map.of(
                "name", "db-busy-a",
                "groupSlug", "dbba",
                "kind", "DB",
                "entry", "analytic",
                "statefulSet", "uqp-db-busy-a",
                "headlessService", "uqp-db-busy-a-hl");
        Map<String, Object> inUseServing = Map.of(
                "name", "db-busy-s",
                "groupSlug", "dbbs",
                "kind", "DB",
                "entry", "serving",
                "statefulSet", "uqp-db-busy-s",
                "headlessService", "uqp-db-busy-s-hl");
        jdbi.inTransaction(h -> {
            handler.createAdapterGroup(h, ROOT, json(clean));
            handler.createAdapterGroup(h, ROOT, json(inUseAnalytic));
            handler.createAdapterGroup(h, ROOT, json(inUseServing));
            return null;
        });
        db.addAdapterCap("db-clean-g1", "*", 12);
        db.addAdapterCap("db-busy-a", "48", 8);
        db.addDataSource("48", "订单库", "MYSQL", "db-busy-a", "db-busy-s");

        // 404 when group does not exist.
        ApiException missing = assertThrows(ApiException.class,
                () -> jdbi.inTransaction(h -> handler.deleteAdapterGroup(h, ROOT, "ghost-group")));
        assertEquals(404, missing.status());

        // 403 for non-platform admin.
        ApiException forbidden = assertThrows(ApiException.class,
                () -> jdbi.inTransaction(h -> handler.deleteAdapterGroup(h, LI, "db-clean-g1")));
        assertEquals(403, forbidden.status());

        // 409 IN_USE when referenced by adapter_group_analytic.
        ApiException busyA = assertThrows(ApiException.class,
                () -> jdbi.inTransaction(h -> handler.deleteAdapterGroup(h, ROOT, "db-busy-a")));
        assertEquals(409, busyA.status());
        assertEquals("IN_USE", busyA.code());
        assertTrue(busyA.getMessage().contains("48"), busyA.getMessage());
        assertTrue(busyA.getMessage().contains("订单库"), busyA.getMessage());
        assertEquals(List.of("48"), busyA.body().get("dataSources"));
        assertTrue(db.adapterGroups.containsKey("db-busy-a"));
        assertEquals(2, db.adapterCaps.size(), "caps must not be deleted on rejected delete");

        // 409 IN_USE when referenced by adapter_group_serving.
        ApiException busyS = assertThrows(ApiException.class,
                () -> jdbi.inTransaction(h -> handler.deleteAdapterGroup(h, ROOT, "db-busy-s")));
        assertEquals(409, busyS.status());
        assertEquals("IN_USE", busyS.code());
        assertTrue(busyS.getMessage().contains("48"), busyS.getMessage());

        // Clean delete removes group and its caps and records DELETE audit.
        Map<String, Object> delRes = jdbi.inTransaction(h -> handler.deleteAdapterGroup(h, ROOT, "db-clean-g1"));
        assertEquals("ok", delRes.get("status"));
        assertEquals("db-clean-g1", delRes.get("name"));
        assertFalse(db.adapterGroups.containsKey("db-clean-g1"));
        assertTrue(db.adapterCaps.stream().noneMatch(c -> "db-clean-g1".equals(c.get("adapter_group"))));
        assertTrue(db.adapterCaps.stream().anyMatch(c -> "db-busy-a".equals(c.get("adapter_group"))));
        assertTrue(db.audits.stream().anyMatch(a -> "DELETE".equals(a.get("action"))
                && "adapter-group".equals(a.get("target_type"))
                && "db-clean-g1".equals(a.get("target_id"))));
    }

    @Test
    void httpRoutesEnforcePlatformAdminAndSupportCreateListDeleteAndRestore()
    {
        FakeConsoleDb db = sampleDb();
        Restorers restorers = new Restorers();
        SessionService sessions = new SessionService(() -> new byte[32], Set.of("root"), Clock.systemUTC());
        String rootCookie = SessionService.COOKIE_NAME + "=" + sessions.encode(sessions.start("root"));
        String liCookie = SessionService.COOKIE_NAME + "=" + sessions.encode(sessions.start("li"));

        JavalinTest.test(app(db, sessions, restorers), (_, client) -> {
            String origin = client.getOrigin();
            Map<String, Object> payload = Map.of(
                    "name", "spark-pool-a",
                    "groupSlug", "spka",
                    "kind", "SPARK",
                    "sparkPool", "pool-a",
                    "statefulSet", "uqp-spark-adapter-a",
                    "headlessService", "uqp-spark-adapter-a-headless");

            // Tenant admin gets 403 on POST and DELETE.
            HttpResponse<String> deniedPost = send(origin, liCookie, "POST", "/api/v1/adapter-groups", payload);
            assertEquals(403, deniedPost.statusCode(), deniedPost.body());
            assertEquals("PLATFORM_ADMIN_ONLY", Json.tryParse(deniedPost.body()).path("code").asText());

            HttpResponse<String> deniedDel = send(origin, liCookie, "DELETE", "/api/v1/adapter-groups/spark-pool-a", null);
            assertEquals(403, deniedDel.statusCode(), deniedDel.body());

            // Platform admin creates group via POST /api/v1/adapter-groups.
            HttpResponse<String> created = send(origin, rootCookie, "POST", "/api/v1/adapter-groups", payload);
            assertEquals(200, created.statusCode(), created.body());
            JsonNode createdBody = Json.tryParse(created.body());
            assertEquals("ok", createdBody.path("status").asText());
            assertEquals("spark-pool-a", createdBody.path("adapterGroup").path("name").asText());
            assertEquals("analytic", createdBody.path("adapterGroup").path("entry").asText());
            assertEquals(8080, createdBody.path("adapterGroup").path("port").asInt());

            // GET /api/v1/adapter-groups returns the created group.
            HttpResponse<String> listed = send(origin, rootCookie, "GET", "/api/v1/adapter-groups", null);
            assertEquals(200, listed.statusCode(), listed.body());
            JsonNode groups = Json.tryParse(listed.body()).path("adapterGroups");
            assertEquals(1, groups.size());
            assertEquals("spark-pool-a", groups.get(0).path("name").asText());

            // DELETE /api/v1/adapter-groups/spark-pool-a removes it.
            HttpResponse<String> deleted = send(origin, rootCookie, "DELETE", "/api/v1/adapter-groups/spark-pool-a", null);
            assertEquals(200, deleted.statusCode(), deleted.body());
            assertEquals("ok", Json.tryParse(deleted.body()).path("status").asText());
            assertEquals(0, db.adapterGroups.size());

            // Restorer can re-create from DELETE snapshot and remove on CREATE rollback.
            Restorers.Entry entry = restorers.forType("adapter-group").orElse(null);
            assertNotNull(entry);
            assertEquals(Restorers.ALL_CHANGES, entry.actions());
            db.jdbi().useTransaction(h -> entry.restorer().restore(h, ROOT, "spark-pool-a", createdBody.path("adapterGroup")));
            assertTrue(db.adapterGroups.containsKey("spark-pool-a"));
            db.jdbi().useTransaction(h -> entry.restorer().restore(h, ROOT, "spark-pool-a", null));
            assertFalse(db.adapterGroups.containsKey("spark-pool-a"));
        });
    }
}
