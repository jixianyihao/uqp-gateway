package io.uqp.console.http;

import com.fasterxml.jackson.databind.JsonNode;
import io.javalin.Javalin;
import io.uqp.console.auth.AccessGuard;
import io.uqp.console.auth.ConsoleUser;
import io.uqp.console.auth.InternalTokens;
import io.uqp.console.auth.SessionService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static io.uqp.console.http.Router.Access.ADAPTER_TOKEN;
import static io.uqp.console.http.Router.Access.ADMIN;
import static io.uqp.console.http.Router.Access.PLATFORM_ADMIN;
import static io.uqp.console.http.Router.Access.PUBLIC;
import static io.uqp.console.http.Router.Access.SERVING_TOKEN;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RouterTest
{
    private static final String SERVING_TOKEN_VALUE = "serving-token-value";
    private static final String ADAPTER_TOKEN_VALUE = "adapter-token-value";
    private static final SessionService SESSIONS = new SessionService(
            () -> "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8), Set.of("vip_admin"), Clock.systemUTC());

    @TempDir
    static Path tokens;

    private static Javalin server;
    private static String base;
    private static final HttpClient CLIENT = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @BeforeAll
    static void start()
            throws Exception
    {
        Files.writeString(tokens.resolve("serving"), SERVING_TOKEN_VALUE + "\n");
        Files.writeString(tokens.resolve("adapter"), ADAPTER_TOKEN_VALUE);
        // vip_admin is a platform admin, li administers tenant bi, bob has no role any more.
        AccessGuard guard = new AccessGuard(SESSIONS, new InternalTokens(tokens, Clock.systemUTC()),
                account -> new ConsoleUser(account, SESSIONS.isPlatformAdmin(account), "li".equals(account) ? Set.of("bi") : Set.of()));
        server = WebServer.create(guard::check, router -> router
                        .get("/healthz", PUBLIC, _ -> Map.of("status", "ok"))
                        .get("/api/v1/whoami", ADMIN, req -> Map.of("operator", req.operator(), "platformAdmin", req.user().platformAdmin(),
                                "tenants", req.user().tenants()))
                        .get("/api/v1/platform-thing", PLATFORM_ADMIN, req -> Map.of("operator", req.operator()))
                        .get("/api/v1/items/{id}", ADMIN, req -> Map.of("id", req.path("id")))
                        .post("/api/v1/echo", ADMIN, req -> req.json())
                        .get("/api/v1/invalid", ADMIN, _ -> {
                            throw ApiException.invalid("maxRows", "行数要填整数");
                        })
                        .get("/api/v1/boom", ADMIN, _ -> {
                            throw new IllegalStateException("secret internal detail");
                        })
                        .get("/api/v1/created", PUBLIC, _ -> Response.json(201, Map.of("id", 7)).header("ETag", "\"e1\"").header("Set-Cookie", "a=1").header("Set-Cookie", "b=2"))
                        .get("/internal/v1/serving/thing", SERVING_TOKEN, req -> Map.of("operator", req.operator()))
                        .get("/internal/v1/datasources/{cid}/thing", ADAPTER_TOKEN, req -> Map.of("operator", req.operator())),
                _ -> {}).start("127.0.0.1", 0);
        base = "http://127.0.0.1:" + server.port();
    }

    @AfterAll
    static void stop()
    {
        server.stop();
    }

    private record Answer(int status, JsonNode json, HttpResponse<String> raw) {}

    private static Answer call(String method, String path, String body, String... headers)
            throws Exception
    {
        return send(method, path, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body), headers);
    }

    private static Answer send(String method, String path, HttpRequest.BodyPublisher body, String... headers)
            throws Exception
    {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path)).method(method, body);
        for (int i = 0; i < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        HttpResponse<String> r = CLIENT.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        return new Answer(r.statusCode(), Json.tryParse(r.body()), r);
    }

    private static String sessionCookie()
    {
        return sessionCookie("vip_admin");
    }

    private static String sessionCookie(String account)
    {
        return SessionService.COOKIE_NAME + "=" + SESSIONS.encode(SESSIONS.start(account));
    }

    @Test
    void tenantAdminsUseTheConsoleButNotThePlatformsRoutes()
            throws Exception
    {
        Answer li = call("GET", "/api/v1/whoami", null, "Cookie", sessionCookie("li"));
        assertEquals(200, li.status());
        assertEquals(false, li.json().get("platformAdmin").asBoolean());
        assertEquals("bi", li.json().get("tenants").get(0).asText(), "the roles are read on this request");

        Answer platformOnly = call("GET", "/api/v1/platform-thing", null, "Cookie", sessionCookie("li"));
        assertEquals(403, platformOnly.status());
        assertEquals("PLATFORM_ADMIN_ONLY", platformOnly.json().get("code").asText());
        assertEquals(200, call("GET", "/api/v1/platform-thing", null, "Cookie", sessionCookie()).status());

        // A signed cookie of an account that is no admin any more: refused at once, with the reason.
        Answer removed = call("GET", "/api/v1/whoami", null, "Cookie", sessionCookie("bob"));
        assertEquals(403, removed.status());
        assertEquals("NOT_ADMIN", removed.json().get("code").asText());
        assertEquals(401, call("GET", "/api/v1/platform-thing", null).status());
    }

    @Test
    void managementRoutesNeedASessionAndNoInternalTokenOpensThem()
            throws Exception
    {
        Answer anonymous = call("GET", "/api/v1/whoami", null);
        assertEquals(401, anonymous.status());
        assertEquals("LOGIN_REQUIRED", anonymous.json().get("code").asText());
        assertTrue(anonymous.json().hasNonNull("message"));

        assertEquals("vip_admin", call("GET", "/api/v1/whoami", null, "Cookie", sessionCookie()).json().get("operator").asText());
        // Neither internal token is a way into the management API.
        assertEquals(401, call("GET", "/api/v1/whoami", null, "Authorization", "Bearer " + SERVING_TOKEN_VALUE).status());
        assertEquals(401, call("GET", "/api/v1/whoami", null, "Authorization", "Bearer " + ADAPTER_TOKEN_VALUE).status());

        String expired = SessionService.COOKIE_NAME + "=" + SESSIONS.encode(new SessionService.Session("vip_admin", Instant.now().minusSeconds(1)));
        assertEquals(401, call("GET", "/api/v1/whoami", null, "Cookie", expired).status());
    }

    @Test
    void eachInternalTokenOpensOnlyItsOwnPaths()
            throws Exception
    {
        Answer serving = call("GET", "/internal/v1/serving/thing", null, "Authorization", "Bearer " + SERVING_TOKEN_VALUE);
        assertEquals(200, serving.status());
        assertEquals("internal-serving", serving.json().get("operator").asText());
        Answer adapter = call("GET", "/internal/v1/datasources/48/thing", null, "Authorization", "Bearer " + ADAPTER_TOKEN_VALUE);
        assertEquals(200, adapter.status());
        assertEquals("internal-adapter", adapter.json().get("operator").asText());

        Answer crossed = call("GET", "/internal/v1/datasources/48/thing", null, "Authorization", "Bearer " + SERVING_TOKEN_VALUE);
        assertEquals(403, crossed.status(), "the serving gateway's token cannot read credentials");
        assertEquals("WRONG_TOKEN_SCOPE", crossed.json().get("code").asText());
        assertEquals(403, call("GET", "/internal/v1/serving/thing", null, "Authorization", "Bearer " + ADAPTER_TOKEN_VALUE).status());

        Answer denied = call("GET", "/internal/v1/serving/thing", null, "Cookie", sessionCookie());
        assertEquals(401, denied.status(), "a console session does not open internal endpoints");
        assertEquals("UNAUTHORIZED", denied.json().get("code").asText());
        assertEquals(401, call("GET", "/internal/v1/serving/thing", null, "Authorization", "Bearer wrong").status());
        assertEquals(401, call("GET", "/internal/v1/serving/thing", null, "Authorization", SERVING_TOKEN_VALUE).status(), "Bearer is required");
    }

    @Test
    void errorsAreJsonWithCodeMessageAndField()
            throws Exception
    {
        Answer invalid = call("GET", "/api/v1/invalid", null, "Cookie", sessionCookie());
        assertEquals(400, invalid.status());
        assertEquals("VALIDATION_FAILED", invalid.json().get("code").asText());
        assertEquals("maxRows", invalid.json().get("field").asText());
        assertEquals("行数要填整数", invalid.json().get("message").asText());
        assertJson(invalid);
        assertEquals("nosniff", invalid.raw().headers().firstValue("X-Content-Type-Options").orElse(""));

        Answer boom = call("GET", "/api/v1/boom", null, "Cookie", sessionCookie());
        assertEquals(500, boom.status());
        assertEquals("INTERNAL_ERROR", boom.json().get("code").asText());
        assertTrue(!boom.raw().body().contains("secret internal detail"), "internal details stay in the log");
        assertEquals("nosniff", boom.raw().headers().firstValue("X-Content-Type-Options").orElse(""));

        Answer badJson = call("POST", "/api/v1/echo", "{not json", "Cookie", sessionCookie(), "Content-Type", "application/json");
        assertEquals(400, badJson.status());
        assertEquals("BAD_REQUEST", badJson.json().get("code").asText());
        assertEquals(400, call("POST", "/api/v1/echo", "[1,2]", "Cookie", sessionCookie(), "Content-Type", "application/json").status());
        assertEquals("{\"a\":1}", call("POST", "/api/v1/echo", "{\"a\":1}", "Cookie", sessionCookie(), "Content-Type", "application/json").raw().body());
        assertEquals("{}", call("POST", "/api/v1/echo", null, "Cookie", sessionCookie()).raw().body());
    }

    @Test
    void csrfHeadersAndNoStoreCacheHeadersAreEnforcedWithoutBlockingOpsCurl()
            throws Exception
    {
        // All /api/v1/** responses carry Cache-Control: no-store (success and error).
        Answer okGet = call("GET", "/api/v1/whoami", null, "Cookie", sessionCookie());
        assertEquals(200, okGet.status());
        assertEquals("no-store", okGet.raw().headers().firstValue("Cache-Control").orElse(""));
        Answer unauth = call("GET", "/api/v1/whoami", null);
        assertEquals(401, unauth.status());
        assertEquals("no-store", unauth.raw().headers().firstValue("Cache-Control").orElse(""));

        // Internal Ops curl / scripts without X-Requested-With or Origin (even curl's default form Content-Type) succeed.
        Answer curlJson = call("POST", "/api/v1/echo", "{\"a\":1}", "Cookie", sessionCookie(), "Content-Type", "application/json");
        assertEquals(200, curlJson.status());
        Answer curlDefault = call("POST", "/api/v1/echo", "{\"a\":1}", "Cookie", sessionCookie(), "Content-Type", "application/x-www-form-urlencoded");
        assertEquals(200, curlDefault.status());
        Answer sameOrigin = call("POST", "/api/v1/echo", "{\"a\":1}", "Cookie", sessionCookie(),
                "Content-Type", "application/json; charset=utf-8", "Origin", base);
        assertEquals(200, sameOrigin.status());

        // Cross-origin, null Origin, cross-site Sec-Fetch-Site, and browser form submits are blocked with 403 CSRF_REJECTED.
        Answer crossOrigin = call("POST", "/api/v1/echo", "{\"a\":1}", "Cookie", sessionCookie(),
                "Content-Type", "application/json", "Origin", "https://evil.example.com");
        assertEquals(403, crossOrigin.status());
        assertEquals("CSRF_REJECTED", crossOrigin.json().get("code").asText());
        Answer nullOrigin = call("POST", "/api/v1/echo", "{\"a\":1}", "Cookie", sessionCookie(),
                "Content-Type", "application/json", "Origin", "null");
        assertEquals(403, nullOrigin.status());
        Answer crossFetch = call("POST", "/api/v1/echo", "{\"a\":1}", "Cookie", sessionCookie(),
                "Content-Type", "application/json", "Sec-Fetch-Site", "cross-site");
        assertEquals(403, crossFetch.status());
        Answer browserForm = call("POST", "/api/v1/echo", "a=1", "Cookie", sessionCookie(),
                "Content-Type", "application/x-www-form-urlencoded", "Origin", base);
        assertEquals(403, browserForm.status());
    }

    @Test
    void handlersSetStatusAndHeaders()
            throws Exception
    {
        Answer created = call("GET", "/api/v1/created", null);
        assertEquals(201, created.status());
        assertEquals(7, created.json().get("id").asInt());
        assertEquals("\"e1\"", created.raw().headers().firstValue("ETag").orElse(""));
        assertEquals(List.of("a=1", "b=2"), created.raw().headers().allValues("Set-Cookie"));
        assertJson(created);
    }

    @Test
    void oversizedBodiesAreRefused()
            throws Exception
    {
        String big = "{\"a\":\"" + "x".repeat(Request.MAX_BODY_BYTES) + "\"}";
        Answer tooLarge = call("POST", "/api/v1/echo", big, "Cookie", sessionCookie(), "Content-Type", "application/json");
        assertEquals(413, tooLarge.status());
        assertEquals("BODY_TOO_LARGE", tooLarge.json().get("code").asText());

        // Also without a Content-Length (chunked).
        Answer chunked = send("POST", "/api/v1/echo", HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(big.getBytes(StandardCharsets.UTF_8))),
                "Cookie", sessionCookie(), "Content-Type", "application/json");
        assertEquals(413, chunked.status());
        assertEquals("BODY_TOO_LARGE", chunked.json().get("code").asText());
    }

    @Test
    void unknownPathsAndMethods()
            throws Exception
    {
        Answer missing = call("GET", "/api/v1/nothing-here", null, "Cookie", sessionCookie());
        assertEquals(404, missing.status());
        assertEquals("NOT_FOUND", missing.json().get("code").asText());
        assertJson(missing);

        Answer wrongMethod = call("DELETE", "/api/v1/whoami", null, "Cookie", sessionCookie());
        assertEquals(405, wrongMethod.status());
        assertEquals("METHOD_NOT_ALLOWED", wrongMethod.json().get("code").asText());
        assertEquals("GET", wrongMethod.json().get("allowed").get(0).asText());

        assertEquals(404, call("GET", "/api/v1/items/", null, "Cookie", sessionCookie()).status(), "an empty parameter does not match");
        assertEquals(404, call("GET", "/healthz/", null).status(), "a trailing slash is another path");
    }

    @Test
    void pathParametersAreDecoded()
            throws Exception
    {
        assertEquals("a b+c", call("GET", "/api/v1/items/a%20b+c", null, "Cookie", sessionCookie()).json().get("id").asText());
        assertEquals("a/b", call("GET", "/api/v1/items/a%2Fb", null, "Cookie", sessionCookie()).json().get("id").asText());
        assertEquals("中", call("GET", "/api/v1/items/%E4%B8%AD", null, "Cookie", sessionCookie()).json().get("id").asText());
        assertEquals(200, call("GET", "/healthz", null).status());
    }

    private static void assertJson(Answer answer)
    {
        String type = answer.raw().headers().firstValue("Content-Type").orElse("").replace(" ", "").toLowerCase(Locale.ROOT);
        assertEquals("application/json;charset=utf-8", type);
    }
}
