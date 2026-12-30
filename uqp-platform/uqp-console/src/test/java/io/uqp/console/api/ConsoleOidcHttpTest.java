package io.uqp.console.api;

import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.uqp.console.ConsoleConfig.OidcConfig;
import io.uqp.console.auth.AccessGuard;
import io.uqp.console.auth.ConsoleOidcService;
import io.uqp.console.auth.ConsoleUsers;
import io.uqp.console.auth.InternalTokens;
import io.uqp.console.auth.SessionService;
import io.uqp.console.clients.SsoClient;
import io.uqp.console.http.Json;
import io.uqp.console.http.WebServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConsoleOidcHttpTest
{
    @Test
    void loginExchangesTheCodeIntrospectsTheTokenAndCreatesOneConsoleSession(@TempDir Path dir)
            throws Exception
    {
        var provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String issuer = "http://127.0.0.1:" + provider.getAddress().getPort();
        var authorization = new AtomicReference<Map<String, String>>();
        var exchanges = new AtomicInteger();
        var introspections = new AtomicInteger();
        var sha256 = MessageDigest.getInstance("SHA-256");
        var signing = Algorithm.HMAC256(new SecureRandom().generateSeed(32));
        provider.createContext("/authorize", ex -> {
            try (ex) {
                var params = form(ex.getRequestURI().getRawQuery());
                authorization.set(params);
                ex.getResponseHeaders().set("Location", params.get("redirect_uri") + "?code=test-code&state=" + params.get("state"));
                ex.sendResponseHeaders(302, -1);
            }
        });
        provider.createContext("/token", ex -> {
            exchanges.incrementAndGet();
            var request = form(new String(ex.getRequestBody().readAllBytes(), UTF_8));
            var grant = authorization.getAndSet(null);
            String verifier = request.getOrDefault("code_verifier", "");
            String challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(sha256.digest(verifier.getBytes(UTF_8)));
            if (grant == null || !"POST".equals(ex.getRequestMethod()) || !"test-code".equals(request.get("code"))
                    || !"authorization_code".equals(request.get("grant_type")) || !"uqp-console".equals(request.get("client_id"))
                    || !grant.get("redirect_uri").equals(request.get("redirect_uri"))
                    || verifier.isBlank() || !challenge.equals(grant.get("code_challenge"))) {
                reply(ex, 400, Map.of("error", "invalid_grant"));
                return;
            }
            String idToken = JWT.create().withIssuer(issuer).withSubject("test-admin").withAudience("uqp-console")
                    .withClaim("nonce", grant.get("nonce")).withExpiresAt(Instant.now().plusSeconds(120)).sign(signing);
            reply(ex, 200, Map.of("access_token", "test-access", "id_token", idToken, "token_type", "Bearer"));
        });
        provider.createContext("/introspect", ex -> {
            introspections.incrementAndGet();
            boolean active = "POST".equals(ex.getRequestMethod())
                    && "token=test-access".equals(new String(ex.getRequestBody().readAllBytes(), UTF_8));
            reply(ex, 200, Map.of("active", active, "sub", "test-admin", "aud", "uqp-gateway"));
        });
        provider.start();
        try (var http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).proxy(HttpClient.Builder.NO_PROXY).build()) {
            var config = new OidcConfig(issuer, issuer + "/authorize", issuer + "/token", "", "uqp-console", "", "", "openid", false);
            var sso = new SsoClient(issuer + "/introspect", "uqp-gateway", http);
            var oidc = new ConsoleOidcService(config, sso, http);
            byte[] key = new SecureRandom().generateSeed(32);
            var sessions = new SessionService(() -> key, Set.of("test-admin"), Clock.systemUTC());
            var users = new ConsoleUsers(null, sessions::isPlatformAdmin);
            var guard = new AccessGuard(sessions, new InternalTokens(dir, Clock.systemUTC()), users::of);
            var handler = new SessionHandler(sessions, users, sso, 30, ZoneOffset.UTC, null, null, oidc);
            var app = WebServer.create(guard::check, handler::register, _ -> {}).start("127.0.0.1", 0);
            try {
                String host = "127.0.0.1:" + app.port();
                String base = "http://" + host;
                assertEquals(401, get(http, base + "/api/v1/session").statusCode());
                var login = get(http, base + "/api/v1/auth/oidc/login?next=%2Fui%2F%23%2Fgov-tenants");
                assertEquals(302, login.statusCode(), login.body());
                String stateCookie = login.headers().firstValue("Set-Cookie").orElseThrow();
                assertTrue(stateCookie.startsWith(ConsoleOidcService.STATE_COOKIE_NAME + "="));
                String authorize = login.headers().firstValue("Location").orElseThrow();
                assertTrue(authorize.startsWith(issuer + "/authorize?"));
                var params = form(URI.create(authorize).getRawQuery());
                assertEquals("code", params.get("response_type"));
                assertEquals("uqp-console", params.get("client_id"));
                assertEquals("openid", params.get("scope"));
                assertEquals("S256", params.get("code_challenge_method"));
                assertFalse(params.get("nonce").isBlank());
                assertFalse(params.get("state").isBlank());
                assertEquals("https://" + host + "/api/v1/auth/oidc/callback", params.get("redirect_uri"));

                var consent = get(http, authorize);
                assertEquals(302, consent.statusCode());
                URI redirect = URI.create(consent.headers().firstValue("Location").orElseThrow());
                // Console advertises HTTPS. Exercise the same path and parameters on its loopback HTTP listener.
                String callback = base + redirect.getRawPath() + "?" + redirect.getRawQuery();
                // Missing state cookie must be rejected (Login CSRF protection)
                var noCookie = get(http, callback);
                assertEquals(401, noCookie.statusCode());
                assertEquals("OIDC_INVALID_STATE", Json.tryParse(noCookie.body()).path("code").asText());

                var signedIn = http.send(HttpRequest.newBuilder(URI.create(callback))
                        .header("Cookie", stateCookie.split(";", 2)[0]).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(302, signedIn.statusCode(), signedIn.body());
                assertEquals("/ui/#/gov-tenants", signedIn.headers().firstValue("Location").orElseThrow());
                String cookie = signedIn.headers().firstValue("Set-Cookie").orElseThrow();
                assertTrue(cookie.startsWith(SessionService.COOKIE_NAME + "="));
                assertTrue(cookie.contains("Secure") && cookie.contains("HttpOnly"));
                var current = http.send(HttpRequest.newBuilder(URI.create(base + "/api/v1/session"))
                        .header("Cookie", cookie.split(";", 2)[0]).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(200, current.statusCode(), current.body());
                assertEquals("test-admin", Json.tryParse(current.body()).path("account").asText());
                assertTrue(Json.tryParse(current.body()).path("platformAdmin").asBoolean());

                var replay = http.send(HttpRequest.newBuilder(URI.create(callback))
                        .header("Cookie", stateCookie.split(";", 2)[0]).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(401, replay.statusCode());
                assertEquals("OIDC_INVALID_STATE", Json.tryParse(replay.body()).path("code").asText());
                assertTrue(replay.headers().firstValue("Set-Cookie").isEmpty());
                assertEquals(1, exchanges.get());
                assertEquals(1, introspections.get());
            }
            finally {
                app.stop();
            }
        }
        finally {
            provider.stop(0);
        }
    }

    private static HttpResponse<String> get(HttpClient http, String url)
            throws IOException, InterruptedException
    {
        return http.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static Map<String, String> form(String encoded)
    {
        Map<String, String> params = new HashMap<>();
        for (String pair : encoded.split("&")) {
            String[] parts = pair.split("=", 2);
            params.put(parts[0], URLDecoder.decode(parts[1], UTF_8));
        }
        return params;
    }

    private static void reply(HttpExchange ex, int status, Map<String, Object> json)
            throws IOException
    {
        try (ex) {
            byte[] body = Json.write(json).getBytes(UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(status, body.length);
            ex.getResponseBody().write(body);
        }
    }
}
