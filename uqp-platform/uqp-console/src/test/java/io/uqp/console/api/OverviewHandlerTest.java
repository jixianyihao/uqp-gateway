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
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link OverviewHandler} Trino metering and Spark configuration.
 */
class OverviewHandlerTest
{
    private static final HttpClient CLIENT = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @TempDir
    static Path tempDir;

    @Test
    @SuppressWarnings("unchecked")
    void overviewUsesTrinoCountersAndRegisteredSparkCapacityOnly()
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

        AtomicInteger requests = new AtomicInteger();
        AtomicInteger pass = new AtomicInteger();
        HttpServer gw = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        gw.createContext("/uqp/v1/usage", ex -> {
            requests.incrementAndGet();
            String q = ex.getRequestURI().getQuery();
            String json;
            if ("tenant=bi".equals(q)) {
                json = switch (pass.get()) {
                    case 0 -> "{\"trinoConcurrency\":5}";
                    case 1 -> "{\"trinoConcurrency\":null,\"sparkConcurrency\":2}";
                    default -> "{\"trinoConcurrency\":0,\"sparkConcurrency\":2}";
                };
            }
            else if ("rg=rg_bi".equals(q)) {
                json = "{\"groupConcurrency\":9,\"trinoGroupConcurrency\":5,\"sparkGroupConcurrency\":2,\"dbGroupConcurrency\":2,"
                        + "\"cpu1dMs\":12000,\"cpu7dMs\":84000,\"spark1dMs\":6000,\"spark7dMs\":30000}";
            }
            else if ("rg=rg_bi_no_spark".equals(q)) {
                json = switch (pass.get()) {
                    case 0 -> "{\"groupConcurrency\":3,\"cpu1dMs\":1000,\"cpu7dMs\":2000}";
                    case 1 -> "{\"trinoGroupConcurrency\":\"0\",\"cpu1dMs\":-1,\"cpu7dMs\":1.5}";
                    default -> "{\"trinoGroupConcurrency\":0,\"cpu1dMs\":0,\"cpu7dMs\":0}";
                };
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
                    List.of(bi), groups, List.of(), List.of(Map.of("name", "pool-a", "max_concurrency", 12)),
                    Map.of("pendingApprovals", 0L, "deliveryPendingApprovals", 0L), "OFF");

            ConsoleUser root = new ConsoleUser("root", true, Set.of());
            Map<String, Object> out = handler.overview(root, null, () -> data);
            assertEquals(3, requests.get(), "only one tenant and two group requests, no pool gateway probe");
            Map<String, Object> tenant = ((List<Map<String, Object>>) out.get("tenants")).getFirst();
            assertEquals(5L, tenant.get("trinoConcurrency"));
            assertNull(tenant.get("usageError"));
            assertEquals(4, tenant.get("sparkQuota"));
            assertTrue(tenant.containsKey("sparkConcurrency"));
            assertNull(tenant.get("sparkConcurrency"));
            Map<String, Object> pool = ((List<Map<String, Object>>) out.get("sparkPools")).getFirst();
            assertEquals("pool-a", pool.get("name"));
            assertEquals(12, pool.get("maxConcurrency"));
            assertTrue(pool.containsKey("concurrency"));
            assertNull(pool.get("concurrency"));
            List<Map<String, Object>> groupRows = (List<Map<String, Object>>) out.get("groups");
            assertEquals(2, groupRows.size());

            // Never use old proxy traffic as measured Spark jobs or as a Trino total.
            Map<String, Object> row1 = groupRows.get(0);
            assertEquals("rg_bi", row1.get("name"));
            assertEquals("pool-a", row1.get("sparkPool"));
            Map<String, Object> usage1 = (Map<String, Object>) row1.get("usage");
            assertEquals(5L, usage1.get("trinoConcurrency"));
            assertEquals(12000L, usage1.get("cpu1dMs"));
            assertEquals(84000L, usage1.get("cpu7dMs"));
            for (String retired : List.of("concurrency", "sparkConcurrency", "dbConcurrency", "spark1dMs", "spark7dMs")) {
                assertTrue(usage1.containsKey(retired));
                assertNull(usage1.get(retired));
            }

            // A legacy aggregate is not a valid substitute for missing Trino concurrency.
            Map<String, Object> row2 = groupRows.get(1);
            assertEquals("rg_bi_no_spark", row2.get("name"));
            assertNull(row2.get("sparkPool"));
            Map<String, Object> usage2 = (Map<String, Object>) row2.get("usage");
            assertNull(usage2.get("trinoConcurrency"));
            assertEquals(1000L, usage2.get("cpu1dMs"));
            assertNotNull(row2.get("usageError"));

            pass.incrementAndGet();
            Map<String, Object> invalid = handler.overview(root, null, () -> data);
            assertEquals(6, requests.get(), "incomplete groups must not poison the cache");
            Map<String, Object> badTenant = ((List<Map<String, Object>>) invalid.get("tenants")).getFirst();
            assertNull(badTenant.get("trinoConcurrency"));
            assertNotNull(badTenant.get("usageError"));
            Map<String, Object> badGroup = ((List<Map<String, Object>>) invalid.get("groups")).get(1);
            Map<String, Object> badUsage = (Map<String, Object>) badGroup.get("usage");
            assertNull(badUsage.get("trinoConcurrency"));
            assertNull(badUsage.get("cpu1dMs"));
            assertNull(badUsage.get("cpu7dMs"));

            pass.incrementAndGet();
            Map<String, Object> valid = handler.overview(root, null, () -> data);
            Map<String, Object> recoveredTenant = ((List<Map<String, Object>>) valid.get("tenants")).getFirst();
            assertEquals(0L, recoveredTenant.get("trinoConcurrency"));
            assertNull(recoveredTenant.get("sparkConcurrency"));
            Map<String, Object> recoveredGroup = ((List<Map<String, Object>>) valid.get("groups")).get(1);
            assertNull(recoveredGroup.get("usageError"));
            Map<String, Object> recoveredUsage = (Map<String, Object>) recoveredGroup.get("usage");
            assertEquals(0L, recoveredUsage.get("trinoConcurrency"));
            assertEquals(0L, recoveredUsage.get("cpu1dMs"));
            assertEquals(0L, recoveredUsage.get("cpu7dMs"));
            handler.overview(root, null, () -> data);
            assertEquals(9, requests.get(), "healthy Trino usage including real zeroes should be cached");
        }
        finally {
            gw.stop(0);
        }
    }
}
