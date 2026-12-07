package io.uqp.console.api;

import com.sun.net.httpserver.HttpServer;
import io.uqp.console.ServiceTokenService;
import io.uqp.console.auth.ConsoleUser;
import io.uqp.console.clients.GatewayClient;
import io.uqp.console.policy.ResourceGroup;
import io.uqp.console.tenant.Tenants.Tenant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Unit tests for {@link OverviewHandler} per-engine group concurrency usage fields and {@code sparkPool} exposure.
 */
class OverviewHandlerTest
{
    private static final HttpClient CLIENT = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @TempDir
    static Path tempDir;

    @Test
    @SuppressWarnings("unchecked")
    void overviewExposesPerEngineGroupConcurrencyAndSparkPoolPerResourceGroup()
            throws Exception
    {
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        KeyPair kp = gen.generateKeyPair();
        Path signDir = tempDir.resolve("ov-per-engine-keys");
        Files.createDirectories(signDir);
        Files.writeString(signDir.resolve("k1.key"),
                "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                        .encodeToString(kp.getPrivate().getEncoded()) + "\n-----END PRIVATE KEY-----\n");

        HttpServer gw = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        gw.createContext("/uqp/v1/usage", ex -> {
            String q = ex.getRequestURI().getQuery();
            String json;
            if ("tenant=bi".equals(q)) {
                json = "{\"trinoConcurrency\":5,\"sparkConcurrency\":2}";
            }
            else if ("rg=rg_bi".equals(q)) {
                json = "{\"groupConcurrency\":9,\"trinoGroupConcurrency\":5,\"sparkGroupConcurrency\":2,\"dbGroupConcurrency\":2,"
                        + "\"cpu1dMs\":12000,\"cpu7dMs\":84000,\"spark1dMs\":6000,\"spark7dMs\":30000}";
            }
            else if ("rg=rg_bi_no_spark".equals(q)) {
                // Simulate an older gateway that only returns groupConcurrency without per-engine keys.
                json = "{\"groupConcurrency\":3,\"cpu1dMs\":1000,\"cpu7dMs\":2000}";
            }
            else {
                json = "{}";
            }
            byte[] body = json.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        gw.start();
        try {
            GatewayClient gwClient = new GatewayClient("http://127.0.0.1:" + gw.getAddress().getPort(), CLIENT, new ServiceTokenService(signDir, "k1"));
            OverviewHandler handler = new OverviewHandler(null, gwClient, 30);

            Tenant bi = new Tenant("bi", "BI", 40, 4, List.of("bi"), List.of("pool-a"), List.of("li"));
            ResourceGroup rgWithSpark = new ResourceGroup(
                    "rg_bi", "bi", true, 40, 10,
                    null, null, null, null, null, null, null, null,
                    null, null, null, null, null,
                    "bi", "pool-a",
                    40, 10, 4, 2, 20, 6);
            ResourceGroup rgNoSpark = new ResourceGroup(
                    "rg_bi_no_spark", "bi", false, 10, 4,
                    null, null, null, null, null, null, null, null,
                    null, null, null, null, null,
                    "bi", null,
                    10, 4, 0, 0, 8, 3);
            Map<String, ResourceGroup> groups = new LinkedHashMap<>();
            groups.put(rgWithSpark.name(), rgWithSpark);
            groups.put(rgNoSpark.name(), rgNoSpark);

            OverviewHandler.Data data = new OverviewHandler.Data(
                    List.of(bi), groups, List.of(), List.of(),
                    Map.of("pendingApprovals", 0L, "deliveryPendingApprovals", 0L), "OFF");

            Map<String, Object> out = handler.overview(new ConsoleUser("root", true, Set.of()), null, () -> data);
            List<Map<String, Object>> groupRows = (List<Map<String, Object>>) out.get("groups");
            assertEquals(2, groupRows.size());

            // Default group comes first: has sparkPool="pool-a" and per-engine concurrencies.
            Map<String, Object> row1 = groupRows.get(0);
            assertEquals("rg_bi", row1.get("name"));
            assertEquals("pool-a", row1.get("sparkPool"));
            Map<String, Object> usage1 = (Map<String, Object>) row1.get("usage");
            assertEquals(9L, usage1.get("concurrency"));
            assertEquals(5L, usage1.get("trinoConcurrency"));
            assertEquals(2L, usage1.get("sparkConcurrency"));
            assertEquals(2L, usage1.get("dbConcurrency"));
            assertEquals(12000L, usage1.get("cpu1dMs"));
            assertEquals(84000L, usage1.get("cpu7dMs"));
            assertEquals(6000L, usage1.get("spark1dMs"));
            assertEquals(30000L, usage1.get("spark7dMs"));

            // Sub-group without Spark: sparkPool=null, missing per-engine keys default cleanly to 0L.
            Map<String, Object> row2 = groupRows.get(1);
            assertEquals("rg_bi_no_spark", row2.get("name"));
            assertNull(row2.get("sparkPool"));
            Map<String, Object> usage2 = (Map<String, Object>) row2.get("usage");
            assertEquals(3L, usage2.get("concurrency"));
            assertEquals(0L, usage2.get("trinoConcurrency"));
            assertEquals(0L, usage2.get("sparkConcurrency"));
            assertEquals(0L, usage2.get("dbConcurrency"));
        }
        finally {
            gw.stop(0);
        }
    }
}
