package io.uqp.console.clients;

import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import com.auth0.jwt.interfaces.DecodedJWT;
import io.javalin.Javalin;
import io.javalin.testtools.JavalinTest;
import io.uqp.console.ServiceTokenService;
import io.uqp.console.clients.GatewayClient.Result;
import io.uqp.console.http.ApiException;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.Writer;
import java.net.ConnectException;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GatewayClientTest
{
    /**
     * Each call carries a fresh svc_uqp_console JWT signed with the console key, whether {@code <kid>.key} is PKCS#8
     * ({@code BEGIN PRIVATE KEY}), PKCS#1 ({@code BEGIN RSA PRIVATE KEY}) or a file with other PEM sections before the key.
     */
    @Test
    void callsAreSignedWithTheConsoleKeyInPkcs8OrPkcs1(@TempDir Path dir)
            throws Exception
    {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair pair = generator.generateKeyPair();
        Files.writeString(dir.resolve("c1.key"), "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getMimeEncoder().encodeToString(pair.getPrivate().getEncoded()) + "\n-----END PRIVATE KEY-----\n");
        try (Writer out = Files.newBufferedWriter(dir.resolve("c2.key"), StandardCharsets.US_ASCII); JcaPEMWriter pem = new JcaPEMWriter(out)) {
            pem.writeObject(pair.getPrivate());
        }
        assertTrue(Files.readString(dir.resolve("c2.key")).startsWith("-----BEGIN RSA PRIVATE KEY-----"), "PKCS#1");
        try (Writer out = Files.newBufferedWriter(dir.resolve("c3.key"), StandardCharsets.US_ASCII); JcaPEMWriter pem = new JcaPEMWriter(out)) {
            pem.writeObject(pair.getPublic());
            pem.writeObject(pair.getPrivate());
        }

        AtomicReference<String> authorization = new AtomicReference<>();
        Javalin gateway = Javalin.create(config -> config.routes.get("/uqp/v1/usage", ctx -> {
            authorization.set(ctx.header("Authorization"));
            ctx.result("{}");
        }));
        JavalinTest.test(gateway, (_, client) -> {
            for (String kid : new String[] {"c1", "c2", "c3"}) {
                GatewayClient calls = new GatewayClient(client.getOrigin(), HttpClient.newHttpClient(), new ServiceTokenService(dir, kid));
                assertEquals(200, calls.get("/uqp/v1/usage").status(), kid);
                DecodedJWT jwt = JWT.require(Algorithm.RSA256((RSAPublicKey) pair.getPublic(), null))
                        .withSubject(ServiceTokenService.CONSOLE_ACCOUNT)
                        .withAudience("uqp-gateway")
                        .build()
                        .verify(authorization.get().substring("Bearer ".length()));
                assertEquals(kid, jwt.getKeyId());
            }
        });
    }

    @Test
    void gatewayRefusalsAreExplainedInPlainWords()
    {
        String source = GatewayClient.explain(new Result(403, "{\"code\":\"SOURCE_NOT_ALLOWED\",\"message\":\"x\",\"clientIp\":\"10.244.1.7\"}"));
        assertTrue(source.contains("入口允许网段"), source);
        assertTrue(GatewayClient.explain(new Result(401, "{\"code\":\"REVOKED\"}")).contains("svc_uqp_console"));
        assertTrue(GatewayClient.explain(new Result(401, "{\"code\":\"BAD_TOKEN\"}")).contains("公钥"));
        assertTrue(GatewayClient.explain(new Result(503, "{\"code\":\"USAGE_UNAVAILABLE\",\"message\":\"redis down\"}")).contains("Redis"));

        String unknownCode = GatewayClient.explain(new Result(409, "{\"code\":\"SOMETHING_NEW\"}"));
        assertTrue(unknownCode.contains("HTTP 409") && unknownCode.contains("SOMETHING_NEW"), unknownCode);
        String notJson = GatewayClient.explain(new Result(500, "<html>boom</html>"));
        assertTrue(notJson.contains("HTTP 500") && !notJson.contains("html"), notJson);
    }

    @Test
    void failedCallsCarryTheGatewayAnswerButUnreachableOnesHaveNoStatus()
    {
        ApiException failed = GatewayClient.failed("读取 Trino 转发组", new Result(403, "{\"code\":\"SOURCE_NOT_ALLOWED\"}"));
        assertEquals(502, failed.status());
        assertEquals("GATEWAY_ERROR", failed.code());
        assertTrue(failed.getMessage().startsWith("读取 Trino 转发组没有成功：网关拒绝了控制台的来源地址"), failed.getMessage());
        Map<String, Object> body = failed.body();
        assertEquals(403, body.get("gatewayStatus"));
        assertEquals("SOURCE_NOT_ALLOWED", ((com.fasterxml.jackson.databind.JsonNode) body.get("gatewayBody")).get("code").asText());

        ApiException unreachable = GatewayClient.unreachable("查用量", new ConnectException("Connection refused"));
        assertEquals(502, unreachable.status());
        assertFalse(unreachable.body().containsKey("gatewayStatus"), "there is no gateway status when nothing answered");
        assertTrue(unreachable.getMessage().contains("连不上分析网关（ConnectException）"), unreachable.getMessage());
    }

    @Test
    void gatewayClientBlocksCloudMetadataTargets(@TempDir Path dir)
            throws Exception
    {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair pair = generator.generateKeyPair();
        Files.writeString(dir.resolve("c1.key"), "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getMimeEncoder().encodeToString(pair.getPrivate().getEncoded()) + "\n-----END PRIVATE KEY-----\n");
        ServiceTokenService tokens = new ServiceTokenService(dir, "c1");
        HttpClient http = HttpClient.newHttpClient();
        for (String blocked : new String[] {"http://169.254.169.254", "http://metadata.google.internal"}) {
            GatewayClient gw = new GatewayClient(blocked, http, tokens);
            IOException ex = assertThrows(IOException.class, () -> gw.get("/uqp/readyz"), blocked);
            assertTrue(ex.getMessage().contains("blocked outbound"), ex.getMessage());
        }
    }
}
