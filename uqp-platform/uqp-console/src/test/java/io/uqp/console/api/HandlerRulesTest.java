package io.uqp.console.api;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.console.http.ApiException;
import io.uqp.console.http.Json;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The input rules of the management API that keep the gateways' view consistent: empty network lists, adapter-group
 * strategies, guard rules and adapter caps, Trino forwarding groups, token lifetimes and service-account workloads.
 */
class HandlerRulesTest
{
    private static JsonNode json(String text)
    {
        return Json.tryParse(text);
    }

    @Test
    void lastNetworkMessageSaysAnEmptyListAdmitsNobody()
    {
        String message = NetworkHandler.lastNetworkMessage("analytic");
        assertTrue(message.contains("分析入口"), message);
        assertTrue(message.contains("不再放行任何普通 token"), message);
        assertFalse(message.contains("放行所有来源"), "the old, wrong explanation is gone: " + message);
        assertTrue(NetworkHandler.lastNetworkMessage("serving").contains("网站入口"));
    }

    @Test
    void adapterGroupsOfferOnlyTheStrategiesTheGatewayImplements()
    {
        assertEquals("ROUND_ROBIN", ProtectionHandler.adapterStrategy(" round_robin "));
        assertEquals("RANDOM", ProtectionHandler.adapterStrategy("RANDOM"));
        for (String bad : List.of("LEAST_LOAD", "WEIGHTED", "", "rr")) {
            ApiException e = assertThrows(ApiException.class, () -> ProtectionHandler.adapterStrategy(bad), bad);
            assertEquals("strategy", e.field());
        }
    }

    @Test
    void guardRulesAreForExtensionDatabasesOnly()
    {
        ProtectionHandler.checkGuardedEngine("48", "MYSQL");
        ProtectionHandler.checkGuardedEngine("12", "clickhouse");
        ProtectionHandler.checkGuardedEngine("20", "DORIS");
        for (String engine : List.of("SPARK", "TRINO")) {
            ApiException e = assertThrows(ApiException.class, () -> ProtectionHandler.checkGuardedEngine("30", engine), engine);
            assertEquals("dataSource", e.field());
            assertTrue(e.getMessage().contains("资源组"), e.getMessage());
        }
        assertEquals("dataSource", assertThrows(ApiException.class, () -> ProtectionHandler.checkGuardedEngine("404", null)).field());
    }

    private static Map<String, Object> ds(String cid, String engine, String analytic, String serving)
    {
        Map<String, Object> m = new HashMap<>();
        m.put("cid", cid);
        m.put("engine", engine);
        m.put("adapter_group_analytic", analytic);
        m.put("adapter_group_serving", serving);
        return m;
    }

    @Test
    void anAdapterCapMustNameADataSourceTheGroupServes()
    {
        ProtectionHandler.checkCapTarget("db-analytic-g1", "DB", "48", ds("48", "MYSQL", "db-analytic-g1", "db-serving-g1"));
        ProtectionHandler.checkCapTarget("db-serving-g1", "DB", "48", ds("48", "MYSQL", "db-analytic-g1", "db-serving-g1"));
        ProtectionHandler.checkCapTarget("spark-pool-a", "SPARK", "30", ds("30", "SPARK", "spark-pool-a", null));
        assertEquals("dataSource", assertThrows(ApiException.class,
                () -> ProtectionHandler.checkCapTarget("db-analytic-g1", "DB", "49", ds("49", "MYSQL", "db-analytic-g2", null))).field());
        assertEquals("dataSource", assertThrows(ApiException.class,
                () -> ProtectionHandler.checkCapTarget("spark-pool-a", "SPARK", "48", ds("48", "MYSQL", "db-analytic-g1", null))).field());
        assertEquals("dataSource", assertThrows(ApiException.class,
                () -> ProtectionHandler.checkCapTarget("db-analytic-g1", "DB", "404", null)).field());
    }

    @Test
    void aResourceGroupNeedsATrinoForwardingGroup()
    {
        // No handle is touched when the value is missing or malformed, or unchanged.
        ApiException missing = assertThrows(ApiException.class, () -> ResourceGroupHandler.checkTrinoGroup(null, null, true));
        assertEquals("trinoGroup", missing.field());
        assertEquals("trinoGroup", assertThrows(ApiException.class, () -> ResourceGroupHandler.checkTrinoGroup(null, "ad hoc", true)).field());
        assertEquals("trinoGroup", assertThrows(ApiException.class, () -> ResourceGroupHandler.checkTrinoGroup(null, "a/b", false)).field());
        ResourceGroupHandler.checkTrinoGroup(null, "adhoc", false);
        assertFalse(ResourceGroupHandler.defaults().containsValue("adhoc"), "no silent default forwarding group");
        assertFalse(ResourceGroupHandler.defaults().containsValue("pool-a"), "no silent default Spark pool");
    }

    @Test
    void websiteGrantsAreForServingAccountsOnly()
    {
        ServiceAccountHandler.checkGrantable("svc_web_portal", "SERVING");
        ServiceAccountHandler.checkGrantable("svc_web_portal", " serving ");
        for (String workload : new String[] {"ETL", "AGENT", "CONSOLE", "", null}) {
            ApiException e = assertThrows(ApiException.class, () -> ServiceAccountHandler.checkGrantable("svc_x", workload), String.valueOf(workload));
            assertEquals("account", e.field());
        }
    }

    @Test
    void onlyTrinoDataSourcesNameAWebsiteTrinoCluster()
    {
        // The engine is checked before the backend lookup, so no handle is touched here.
        for (String engine : List.of("MYSQL", "SPARK", "DORIS")) {
            ApiException e = assertThrows(ApiException.class, () -> DataSourceHandler.checkTrinoCluster(null, "trino-local-1", engine), engine);
            assertEquals("trinoClusterServing", e.field());
        }
    }

    @Test
    void aNewTrinoBackendNeedsAPlainNameAndAForwardingGroup()
    {
        TrinoBackendHandler.checkNewBackend("trino-bi_1", json("{\"routingGroup\":\"bi\"}"));
        for (String name : List.of("trino.bi", "trino bi", "trino%2Fbi", "-trino")) {
            assertEquals("name", assertThrows(ApiException.class, () -> TrinoBackendHandler.checkNewBackend(name, json("{\"routingGroup\":\"bi\"}")), name).field());
        }
        assertEquals("routingGroup", assertThrows(ApiException.class, () -> TrinoBackendHandler.checkNewBackend("trino-bi", json("{}"))).field(),
                "no silent adhoc group for a new backend");
        assertEquals("routingGroup", assertThrows(ApiException.class, () -> TrinoBackendHandler.checkNewBackend("trino-bi", json("{\"routingGroup\":null}"))).field());
    }

    @Test
    void trinoBackendPayloadNeverLeaksConsoleOnlyFields()
    {
        var created = TrinoBackendHandler.backendPayload("trino-bi-2", null,
                json("{\"name\":\"trino-bi-2\",\"proxyTo\":\"http://trino-bi-2:8080\",\"routingGroup\":\"bi\",\"memoryMb\":2048,\"backstop\":{\"global\":{}}}"));
        assertEquals(java.util.Set.of("name", "proxyTo", "routingGroup", "active", "tags"), created.properties().stream().map(Map.Entry::getKey).collect(java.util.stream.Collectors.toSet()));
        assertEquals("http://trino-bi-2:8080", created.get("proxyTo").asText());
        assertTrue(created.get("active").asBoolean());

        var existing = json("{\"name\":\"trino-bi-2\",\"proxyTo\":\"http://old:8080\",\"externalUrl\":\"http://old:8080\",\"routingGroup\":\"bi\",\"active\":true,\"tags\":[]}");
        var moved = TrinoBackendHandler.backendPayload("trino-bi-2", existing, json("{\"proxyTo\":\"http://new:8080\"}"));
        assertEquals("http://new:8080", moved.get("proxyTo").asText());
        assertFalse(moved.has("externalUrl"), "default externalUrl equal to old proxyTo must not be pinned");

        var withExt = json("{\"name\":\"trino-bi-2\",\"proxyTo\":\"http://new:8080\",\"externalUrl\":\"https://ext:8443\",\"routingGroup\":\"bi\",\"active\":true,\"tags\":[]}");
        var cleared = TrinoBackendHandler.backendPayload("trino-bi-2", withExt, json("{\"externalUrl\":\"\"}"));
        assertFalse(cleared.has("externalUrl"), "blank externalUrl clears it");
    }

    @Test
    void trustedTokensAreShortLived()
    {
        long year = 365L * 24 * 3600;
        assertEquals(year, ServiceAccountHandler.tokenTtl("standard", null));
        assertEquals(3600, ServiceAccountHandler.tokenTtl("standard", json("3600")));
        assertEquals(ServiceAccountHandler.MAX_TRUSTED_TTL_SECONDS, ServiceAccountHandler.tokenTtl("trusted", null), "a trusted token defaults to the cap");
        assertEquals(86400, ServiceAccountHandler.tokenTtl("trusted", json("86400")));
        ApiException tooLong = assertThrows(ApiException.class, () -> ServiceAccountHandler.tokenTtl("trusted", json(String.valueOf(year))));
        assertEquals("ttlSeconds", tooLong.field());
        assertThrows(ApiException.class, () -> ServiceAccountHandler.tokenTtl("standard", json(String.valueOf(year + 1))));
        assertThrows(ApiException.class, () -> ServiceAccountHandler.tokenTtl("standard", json("59")));
    }

    @Test
    void onlyTheConsoleAccountIsAConsoleWorkload()
    {
        Map<String, Object> row = new HashMap<>(Map.of("workload", "CONSOLE"));
        ApiException e = assertThrows(ApiException.class,
                () -> ServiceAccountHandler.checkWorkload("svc_etl_orders", json("{\"workload\":\"CONSOLE\"}"), row));
        assertEquals("workload", e.field());
        // svc_uqp_console sending its own workload back unchanged is fine (its protection is checked separately).
        ServiceAccountHandler.checkWorkload("svc_uqp_console", json("{\"workload\":\"CONSOLE\"}"), row);
        // A body without a workload keeps the stored one.
        ServiceAccountHandler.checkWorkload("svc_x", json("{}"), row);
    }

    @Test
    void serviceAccountWorkloadsAreTheOnesTheEntriesAccept()
    {
        assertEquals("ETL", ServiceAccountHandler.parseWorkload(json("\"etl\"")));
        assertEquals("SERVING", ServiceAccountHandler.parseWorkload(json("\"SERVING\"")));
        assertEquals("AGENT", ServiceAccountHandler.parseWorkload(json("\"agent\"")));
        ApiException adhoc = assertThrows(ApiException.class, () -> ServiceAccountHandler.parseWorkload(json("\"ADHOC\"")));
        assertEquals("workload", adhoc.field(), "the analytic entry refuses ADHOC service accounts");
        assertFalse(adhoc.getMessage().contains("CONSOLE"), "CONSOLE is not offered: " + adhoc.getMessage());
        assertEquals("CONSOLE", ServiceAccountHandler.parseWorkload(json("\"console\"")), "svc_uqp_console may send its own value back");
    }
}
