package io.uqp.workspace;

import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import io.uqp.workspace.auth.WorkspaceAuth;
import io.uqp.workspace.gateway.TrinoStatementBridge;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkspaceSecurityAndBridgeTest
{
    @Test
    void sparkCatalogMappingsAreAnExplicitAllowlist()
    {
        var configured = WorkspaceConfig.SparkConnectConfig.catalogPermissions("SaLeS=EnterpriseSales");
        assertEquals("EnterpriseSales", configured.get("sales"));
        assertFalse(configured.containsKey("spark_catalog"));
        assertEquals("spark", WorkspaceConfig.SparkConnectConfig.catalogPermissions("").get("spark_catalog"));
        for (String invalid : java.util.List.of("lake", "=lake", "lake=", "lake=a,LAKE=b", "lake=a,", "a.b=lake")) {
            assertThrows(IllegalArgumentException.class, () -> WorkspaceConfig.SparkConnectConfig.catalogPermissions(invalid));
        }
    }

    @Test
    void workspaceCookieRequiresItsOwnSignatureSessionIdAndIssueTime()
    {
        Instant now = Instant.parse("2026-04-15T10:00:00Z");
        Clock clock = Clock.fixed(now, ZoneOffset.UTC);
        byte[] key = "shared-uqp-session-secret-0123456789".getBytes(StandardCharsets.UTF_8);
        WorkspaceAuth auth = new WorkspaceAuth(key, null, null, null, "http://localhost/sso", "uqp-gateway", HttpClient.newHttpClient(), clock);

        WorkspaceAuth.SessionCookie cookie = new WorkspaceAuth.SessionCookie("alice", "sid-abc123", now, now.plusSeconds(3600));
        String jwt = auth.encodeCookie(cookie);

        Optional<WorkspaceAuth.SessionCookie> verified = auth.verifyCookie(jwt);
        assertTrue(verified.isPresent());
        assertEquals("alice", verified.get().account());
        assertEquals("sid-abc123", verified.get().sid());
        assertEquals("uqp_workspace_session=" + jwt + "; Max-Age=3600; Path=/ws; Secure; HttpOnly; SameSite=Strict", auth.setCookieHeader(cookie));
        assertEquals("uqp_workspace_session=; Max-Age=0; Path=/ws; Secure; HttpOnly; SameSite=Strict", WorkspaceAuth.clearCookieHeader());
        String legacy = JWT.create().withSubject("alice").withJWTId(cookie.sid()).withIssuedAt(now)
                .withExpiresAt(cookie.expiresAt()).sign(Algorithm.HMAC256(key));
        assertTrue(auth.verifyCookie(legacy).isEmpty());
        assertTrue(auth.verifyCookie(auth.encodeCookie(new WorkspaceAuth.SessionCookie("alice", " ", now, cookie.expiresAt()))).isEmpty());
        assertTrue(auth.verifyCookie(auth.encodeCookie(new WorkspaceAuth.SessionCookie("alice", "sid", null, cookie.expiresAt()))).isEmpty());

        // Encrypted with the pre-split token key and an IV of bytes 0..11.
        assertEquals("stored-workspace-secret", auth.decryptSecret("AAECAwQFBgcICQoLqCuKlnp87cDQppgBQb4Ixags22J/hexnFn8CEV8il87qPZDVQXUX"));

        // Tampered key must fail verification
        WorkspaceAuth other = new WorkspaceAuth("wrong-secret-key-0123456789abcdef".getBytes(StandardCharsets.UTF_8), null, null, null, "http://localhost/sso", "uqp-gateway", HttpClient.newHttpClient(), clock);
        assertTrue(other.verifyCookie(jwt).isEmpty());
    }

    @Test
    void consoleProxyRequiresExplicitOptIn() throws Exception
    {
        Map<String, String> env = Map.of(
                "UQP_WORKSPACE_DB_URL", "jdbc:postgresql://localhost/workspace",
                "UQP_WORKSPACE_DB_USER", "workspace",
                "UQP_WORKSPACE_DB_PASSWORD", "fixture",
                "UQP_REDIS_URI", "redis://localhost:6379",
                "UQP_CONSOLE_URL", "https://console.example",
                "UQP_GATEWAY_ANALYTIC_URL", "https://gateway.example",
                "UQP_SSO_INTROSPECT_URL", "https://sso.example");
        assertFalse(WorkspaceConfig.from(env::get).consoleProxyEnabled());
        assertTrue(WorkspaceConfig.from(name -> name.equals("UQP_CONSOLE_PROXY_ENABLED") ? "true" : env.get(name)).consoleProxyEnabled());
    }

    @Test
    void dedicatedGatewayAllowlistBlocksSsrf(@TempDir Path spillDir)
    {
        TrinoStatementBridge bridge = new TrinoStatementBridge(
                "https://uqp-gateway.uqp.svc.cluster.local:8443",
                Set.of(".uqp.svc.cluster.local", "uqp-gateway"),
                HttpClient.newHttpClient(),
                null,
                1000,
                300,
                spillDir);
        try {
            assertTrue(bridge.isAllowedDedicatedGateway("https://uqp-gateway-flagship.uqp.svc.cluster.local:8443"));
            assertTrue(bridge.isAllowedDedicatedGateway("https://uqp-gateway:8443"));
            // Must reject plain HTTP, metadata IPs, and external attacker hosts
            assertFalse(bridge.isAllowedDedicatedGateway("http://uqp-gateway-flagship.uqp.svc.cluster.local:8443"));
            assertFalse(bridge.isAllowedDedicatedGateway("https://169.254.169.254/latest/meta-data"));
            assertFalse(bridge.isAllowedDedicatedGateway("https://evil.example.com:8443"));
            assertFalse(bridge.isAllowedDedicatedGateway("https://uqp.svc.cluster.local.evil.com:8443"));
        }
        finally {
            bridge.shutdown();
        }
    }

    @Test
    void stripTrailingSemicolonPreservesMultiStatementDetection()
    {
        assertEquals("SELECT * FROM tpch.tiny.region LIMIT 100",
                TrinoStatementBridge.stripTrailingSemicolon("  SELECT * FROM tpch.tiny.region LIMIT 100;  \n"));
        assertEquals("SHOW SCHEMAS FROM \"mysql\"",
                TrinoStatementBridge.stripTrailingSemicolon("SHOW SCHEMAS FROM \"mysql\";"));
        assertEquals("SELECT 1; DROP TABLE x",
                TrinoStatementBridge.stripTrailingSemicolon("SELECT 1; DROP TABLE x;"));
        assertEquals("", TrinoStatementBridge.stripTrailingSemicolon("  ;  "));
    }
}
