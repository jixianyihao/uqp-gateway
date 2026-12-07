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
 * Unit tests for dedicated per-tenant gateway registration, validation, audit logging,
 * tenant JSON projection, and automatic cleanup on isolation downgrade.
 */
class TenantHandlerTest
{
    private static final HttpClient CLIENT = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private static final ConsoleUser ROOT = new ConsoleUser("root", true, Set.of());
    private static final ConsoleUser LI = new ConsoleUser("li", false, Set.of("bi"));

    @TempDir
    static Path noTokens;

    private static FakeConsoleDb sampleDb()
    {
        FakeConsoleDb db = new FakeConsoleDb();
        db.addTenant("bi", "商业智能", 20, 5, List.of("adhoc"), List.of("pool-a"), List.of("li"),
                "P1", "{\"trino\":\"VIP_ELASTIC\",\"dbAnalytic\":\"DEDICATED\"}");
        return db;
    }

    private static Javalin app(FakeConsoleDb db, SessionService sessions)
    {
        Jdbi jdbi = db.jdbi();
        AuditLog audit = new AuditLog();
        TenantHandler handler = new TenantHandler(jdbi, audit, new ResourceGroupHandler(jdbi, audit));
        AccessGuard guard = new AccessGuard(
                sessions,
                new InternalTokens(noTokens, Clock.systemUTC()),
                a -> "root".equals(a) ? ROOT : ("li".equals(a) ? LI : new ConsoleUser(a, false, Set.of())));
        return WebServer.create(guard::check, router -> handler.register(router, new Restorers()), _ -> {});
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

    @Test
    void putAndDeleteDedicatedGatewaysOverHttpAutoSetIsolationAndAppearInTenantsJson()
    {
        FakeConsoleDb db = sampleDb();
        SessionService sessions = new SessionService(() -> new byte[32], Set.of("root"), Clock.systemUTC());
        String rootCookie = SessionService.COOKIE_NAME + "=" + sessions.encode(sessions.start("root"));
        String liCookie = SessionService.COOKIE_NAME + "=" + sessions.encode(sessions.start("li"));

        JavalinTest.test(app(db, sessions), (_, client) -> {
            String origin = client.getOrigin();

            // Tenant admin cannot register or delete dedicated gateways.
            HttpResponse<String> deniedPut = send(origin, liCookie, "PUT", "/api/v1/tenants/bi/gateways/analytic",
                    Map.of("endpointUrl", "https://bi-uqp.internal:8443"));
            assertEquals(403, deniedPut.statusCode(), deniedPut.body());
            assertEquals("PLATFORM_ADMIN_ONLY", Json.tryParse(deniedPut.body()).path("code").asText());

            HttpResponse<String> deniedDel = send(origin, liCookie, "DELETE", "/api/v1/tenants/bi/gateways/analytic", null);
            assertEquals(403, deniedDel.statusCode(), deniedDel.body());

            // Platform admin registers analytic dedicated gateway -> auto-sets isolation.gatewayAnalytic=DEDICATED.
            HttpResponse<String> savedAnalytic = send(origin, rootCookie, "PUT", "/api/v1/tenants/bi/gateways/analytic",
                    Map.of("endpointUrl", "https://bi-analytic.internal:8443", "gatewayName", "uqp-gw-bi-analytic", "deliveryRef", "PR-101"));
            assertEquals(200, savedAnalytic.statusCode(), savedAnalytic.body());
            JsonNode analyticJson = Json.tryParse(savedAnalytic.body());
            assertEquals("ok", analyticJson.path("status").asText());
            assertEquals("analytic", analyticJson.path("gateway").path("mode").asText());
            assertEquals("uqp-gw-bi-analytic", analyticJson.path("gateway").path("gatewayName").asText());
            assertEquals("https://bi-analytic.internal:8443", analyticJson.path("gateway").path("endpointUrl").asText());
            assertEquals("PR-101", analyticJson.path("gateway").path("deliveryRef").asText());
            assertEquals("root", analyticJson.path("gateway").path("updatedBy").asText());
            assertFalse(analyticJson.path("gateway").path("updatedAt").asText("").isBlank());

            // Register serving dedicated gateway with optional fields omitted.
            HttpResponse<String> savedServing = send(origin, rootCookie, "PUT", "/api/v1/tenants/bi/gateways/serving",
                    Map.of("endpointUrl", "http://bi-serving.internal:8080"));
            assertEquals(200, savedServing.statusCode(), savedServing.body());
            JsonNode servingJson = Json.tryParse(savedServing.body());
            assertEquals("serving", servingJson.path("gateway").path("mode").asText());
            assertTrue(servingJson.path("gateway").path("gatewayName").isNull());
            assertTrue(servingJson.path("gateway").path("deliveryRef").isNull());

            // GET /api/v1/tenants/bi includes both dedicatedGateways and preserved other isolation dimensions.
            HttpResponse<String> gotBi = send(origin, liCookie, "GET", "/api/v1/tenants/bi", null);
            assertEquals(200, gotBi.statusCode(), gotBi.body());
            JsonNode biJson = Json.tryParse(gotBi.body());
            assertEquals("DEDICATED", biJson.path("isolation").path("gatewayAnalytic").asText());
            assertEquals("DEDICATED", biJson.path("isolation").path("gatewayServing").asText());
            assertEquals("VIP_ELASTIC", biJson.path("isolation").path("trino").asText());
            assertEquals("DEDICATED", biJson.path("isolation").path("dbAnalytic").asText());
            assertEquals("https://bi-analytic.internal:8443", biJson.path("dedicatedGateways").path("analytic").path("endpointUrl").asText());
            assertEquals("http://bi-serving.internal:8080", biJson.path("dedicatedGateways").path("serving").path("endpointUrl").asText());

            // Re-PUT updates existing gateway row in place (ON CONFLICT DO UPDATE).
            HttpResponse<String> updatedAnalytic = send(origin, rootCookie, "PUT", "/api/v1/tenants/bi/gateways/analytic",
                    Map.of("endpointUrl", "https://bi-analytic-v2.internal:8443", "gatewayName", "uqp-gw-bi-v2"));
            assertEquals(200, updatedAnalytic.statusCode(), updatedAnalytic.body());
            assertEquals("https://bi-analytic-v2.internal:8443",
                    Json.tryParse(updatedAnalytic.body()).path("gateway").path("endpointUrl").asText());
            assertTrue(Json.tryParse(updatedAnalytic.body()).path("gateway").path("deliveryRef").isNull());

            // GET /api/v1/tenants shows dedicatedGateways={} for public and both gateways for bi.
            HttpResponse<String> listResp = send(origin, rootCookie, "GET", "/api/v1/tenants", null);
            assertEquals(200, listResp.statusCode(), listResp.body());
            JsonNode tenantsArr = Json.tryParse(listResp.body()).path("tenants");
            assertEquals(0, tenantsArr.get(0).path("dedicatedGateways").size());
            assertEquals("https://bi-analytic-v2.internal:8443",
                    tenantsArr.get(1).path("dedicatedGateways").path("analytic").path("endpointUrl").asText());

            // DELETE serving gateway removes row and audits DELETE once; repeat DELETE is idempotent with no extra audit.
            long deletesBefore = db.audits.stream()
                    .filter(a -> "tenant-gateway".equals(a.get("target_type")) && "DELETE".equals(a.get("action")))
                    .count();
            assertEquals(0, deletesBefore);

            HttpResponse<String> del1 = send(origin, rootCookie, "DELETE", "/api/v1/tenants/bi/gateways/serving", null);
            assertEquals(200, del1.statusCode(), del1.body());
            assertFalse(db.tenantGateways.containsKey("bi:serving"));
            assertTrue(db.tenantGateways.containsKey("bi:analytic"));

            HttpResponse<String> del2 = send(origin, rootCookie, "DELETE", "/api/v1/tenants/bi/gateways/serving", null);
            assertEquals(200, del2.statusCode(), del2.body());
            long deletesAfter = db.audits.stream()
                    .filter(a -> "tenant-gateway".equals(a.get("target_type")) && "DELETE".equals(a.get("action"))
                            && "bi:serving".equals(a.get("target_id")))
                    .count();
            assertEquals(1, deletesAfter);
        });
    }

    @Test
    void downgradingGatewayIsolationViaTenantUpdateRemovesMatchingDedicatedGatewayRow()
    {
        FakeConsoleDb db = sampleDb();
        Jdbi jdbi = db.jdbi();
        AuditLog audit = new AuditLog();
        TenantHandler handler = new TenantHandler(jdbi, audit, new ResourceGroupHandler(jdbi, audit));

        jdbi.useTransaction(h -> {
            handler.upsertDedicatedGateway(h, ROOT, "bi", "analytic", "gw-bi-a", "https://bi-a.internal:8443", "PR-1");
            handler.upsertDedicatedGateway(h, ROOT, "bi", "serving", "gw-bi-s", "https://bi-s.internal:8443", "PR-2");
        });
        assertEquals(2, db.tenantGateways.size());

        // Downgrade gatewayAnalytic from DEDICATED -> SHARED: analytic row deleted, serving row stays.
        jdbi.useTransaction(h -> handler.update(h, ROOT, "bi", Json.tryParse("{\"isolation\":{\"gatewayAnalytic\":\"SHARED\"}}")));
        assertFalse(db.tenantGateways.containsKey("bi:analytic"), "downgraded analytic gateway must be removed");
        assertTrue(db.tenantGateways.containsKey("bi:serving"), "unchanged serving gateway must remain");
        assertTrue(db.audits.stream().anyMatch(a -> "DELETE".equals(a.get("action"))
                && TenantHandler.GATEWAY_TARGET.equals(a.get("target_type"))
                && "bi:analytic".equals(a.get("target_id"))));

        // Downgrade gatewayServing from DEDICATED -> VIP_ELASTIC: serving row also deleted.
        jdbi.useTransaction(h -> handler.update(h, ROOT, "bi", Json.tryParse("{\"isolation\":{\"gatewayServing\":\"VIP_ELASTIC\"}}")));
        assertFalse(db.tenantGateways.containsKey("bi:serving"), "downgraded serving gateway must be removed");
        assertTrue(db.audits.stream().anyMatch(a -> "DELETE".equals(a.get("action"))
                && TenantHandler.GATEWAY_TARGET.equals(a.get("target_type"))
                && "bi:serving".equals(a.get("target_id"))));
    }

    @Test
    void dedicatedGatewayValidationRejectsInvalidInputsPublicTenantAndMissingTenant()
    {
        FakeConsoleDb db = sampleDb();
        Jdbi jdbi = db.jdbi();
        AuditLog audit = new AuditLog();
        TenantHandler handler = new TenantHandler(jdbi, audit, new ResourceGroupHandler(jdbi, audit));

        // Mode normalization & rejection.
        assertEquals("analytic", TenantHandler.normalizeGatewayMode(" ANALYTIC "));
        assertEquals("serving", TenantHandler.normalizeGatewayMode("Serving"));
        for (String badMode : List.of("", " ", "adhoc", "both")) {
            ApiException e = assertThrows(ApiException.class,
                    () -> jdbi.useHandle(h -> handler.upsertDedicatedGateway(h, ROOT, "bi", badMode, null, "https://bi.internal:8443", null)),
                    badMode);
            assertEquals("mode", e.field());
        }

        // Public tenant rejected.
        ApiException pub = assertThrows(ApiException.class,
                () -> jdbi.useHandle(h -> handler.upsertDedicatedGateway(h, ROOT, "public", "analytic", null, "https://pub.internal:8443", null)));
        assertEquals(400, pub.status());
        assertEquals("tenant", pub.field());

        // Missing tenant -> 404 on upsert and delete.
        ApiException missingUpsert = assertThrows(ApiException.class,
                () -> jdbi.useHandle(h -> handler.upsertDedicatedGateway(h, ROOT, "ghost", "analytic", null, "https://ghost.internal:8443", null)));
        assertEquals(404, missingUpsert.status());
        ApiException missingDelete = assertThrows(ApiException.class,
                () -> jdbi.useHandle(h -> handler.deleteDedicatedGateway(h, ROOT, "ghost", "analytic")));
        assertEquals(404, missingDelete.status());

        // Endpoint URL validation.
        for (String badUrl : List.of(
                "", "   ", "ftp://bi.internal:8443", "https://", "https:///path",
                "bi.internal:8443", "https://bi.internal:8443/a b", "https://bi.internal:8443\r\nX:1",
                "https://" + "a".repeat(250) + ".com")) {
            ApiException e = assertThrows(ApiException.class,
                    () -> jdbi.useHandle(h -> handler.upsertDedicatedGateway(h, ROOT, "bi", "analytic", null, badUrl, null)),
                    badUrl);
            assertEquals("endpointUrl", e.field());
        }

        // Gateway workload name validation.
        for (String badName : List.of("Upper", "-lead", "trail-", "under_score", "a".repeat(65))) {
            ApiException e = assertThrows(ApiException.class,
                    () -> jdbi.useHandle(h -> handler.upsertDedicatedGateway(h, ROOT, "bi", "analytic", badName, "https://bi.internal:8443", null)),
                    badName);
            assertEquals("gatewayName", e.field());
        }
        assertNull(TenantHandler.validateGatewayName("  "));
        assertEquals("a", TenantHandler.validateGatewayName("a"));
        assertEquals("a".repeat(64), TenantHandler.validateGatewayName("a".repeat(64)));

        // Delivery ref max length 255.
        ApiException badRef = assertThrows(ApiException.class,
                () -> jdbi.useHandle(h -> handler.upsertDedicatedGateway(h, ROOT, "bi", "analytic", "gw-bi", "https://bi.internal:8443", "x".repeat(256))));
        assertEquals("deliveryRef", badRef.field());

        // Non-platform admin rejected even on direct call.
        ApiException forbidden = assertThrows(ApiException.class,
                () -> jdbi.useHandle(h -> handler.upsertDedicatedGateway(h, LI, "bi", "analytic", null, "https://bi.internal:8443", null)));
        assertEquals(403, forbidden.status());
    }

    @Test
    void tenantsJsonReturnsEmptyDedicatedGatewaysWhenTableNotYetMigrated()
    {
        FakeConsoleDb db = sampleDb();
        db.tables.remove("uqp_tenant_gateway");
        List<Map<String, Object>> list = db.jdbi().withHandle(h -> TenantHandler.tenantsJson(h, ROOT, "bi"));
        assertEquals(1, list.size());
        assertNotNull(list.getFirst().get("dedicatedGateways"));
        assertEquals(Map.of(), list.getFirst().get("dedicatedGateways"));
    }
}
