package io.uqp.console.api;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.console.http.Json;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * C3 / gw-auth-serving F07: the serving snapshot lists only ACTIVE SERVING accounts and their grants, revokes every
 * token of an account that is not ACTIVE, never widens the network list, and folds adapter caps into guard rules.
 */
class ServingSnapshotTest
{
    @SafeVarargs
    private static Map<String, Object> row(Map.Entry<String, Object>... entries)
    {
        Map<String, Object> m = new HashMap<>();
        for (Map.Entry<String, Object> e : entries) {
            m.put(e.getKey(), e.getValue());
        }
        return m;
    }

    private static Map.Entry<String, Object> e(String k, Object v)
    {
        return new java.util.AbstractMap.SimpleEntry<>(k, v);
    }

    private static Map<String, Object> account(String name, String workload, String status)
    {
        return row(e("account", name), e("workload", workload), e("status", status));
    }

    private static Map<String, Object> token(String jti, String account, long revoked)
    {
        return row(e("jti", jti), e("account", account), e("revoked", revoked));
    }

    private static Map<String, Object> guard(String ds, String wl, int run, long rows, long bytes, int perInstance)
    {
        return row(e("data_source", ds), e("workload", wl), e("max_run_time_sec", run), e("max_rows", rows), e("max_bytes", bytes),
                e("max_concurrency_per_instance", perInstance));
    }

    private static Map<String, Object> cap(String group, String ds, int max)
    {
        return row(e("adapter_group", group), e("data_source", ds), e("max_concurrency_per_instance", max));
    }

    private static ServingSnapshot.Facts facts(List<String> networks, List<Map<String, Object>> guards, List<Map<String, Object>> caps)
    {
        Map<String, String> backends = new LinkedHashMap<>();
        backends.put("trino-local-1", "http://uqp-trino:8080");
        return new ServingSnapshot.Facts(
                networks,
                List.of(
                        account("svc_web_portal", "SERVING", "ACTIVE"),
                        account("svc_web_old", "SERVING", "DISABLED"),
                        account("svc_etl_orders", "ETL", "ACTIVE"),
                        account("svc_uqp_console", "CONSOLE", "ACTIVE")),
                List.of(
                        token("j-portal", "svc_web_portal", 0),
                        token("j-portal-revoked", "svc_web_portal", 1),
                        token("j-old", "svc_web_old", 0),
                        token("j-etl", "svc_etl_orders", 0),
                        token("j-gone", "svc_deleted", 0)),
                List.of(row(e("name", "db-serving-g1"), e("group_slug", "dbsg1"), e("kind", "DB"), e("entry", "serving"), e("spark_pool", null),
                        e("stateful_set", "uqp-db-adapter-serving"), e("headless_service", "uqp-db-adapter-serving.uqp.svc.cluster.local"),
                        e("port", 8080), e("strategy", "ROUND_ROBIN"))),
                backends,
                List.of(
                        row(e("cid", "10"), e("engine", "TRINO"), e("adapter_group_serving", null), e("trino_cluster_serving", "trino-local-1")),
                        row(e("cid", "30"), e("engine", "SPARK"), e("adapter_group_serving", null), e("trino_cluster_serving", null)),
                        row(e("cid", "48"), e("engine", "MYSQL"), e("adapter_group_serving", "db-serving-g1"), e("trino_cluster_serving", null)),
                        row(e("cid", "49"), e("engine", "MYSQL"), e("adapter_group_serving", "db-serving-g1"), e("trino_cluster_serving", " "))),
                List.of(
                        row(e("account", "svc_web_portal"), e("cid", "48")),
                        row(e("account", "svc_web_portal"), e("cid", "49")),
                        row(e("account", "svc_web_old"), e("cid", "48")),
                        row(e("account", "svc_etl_orders"), e("cid", "48"))),
                guards,
                caps);
    }

    private static JsonNode content(ServingSnapshot.Facts facts)
    {
        return Json.MAPPER.valueToTree(ServingSnapshot.content(facts));
    }

    @Test
    void onlyActiveServingAccountsAndTheirGrantsAreListed()
    {
        JsonNode c = content(facts(List.of("10.0.0.0/8"), List.of(), List.of()));
        assertEquals("{\"svc_web_portal\":{\"status\":\"ACTIVE\",\"workload\":\"SERVING\"}}", c.get("serviceAccounts").toString());
        assertEquals("{\"svc_web_portal\":[\"48\",\"49\"]}", c.get("servingGrants").toString(), "disabled and non-SERVING accounts get no grants");
    }

    @Test
    void tokensOfInactiveOrUnknownAccountsAreRevoked()
    {
        JsonNode c = content(facts(List.of("10.0.0.0/8"), List.of(), List.of()));
        assertEquals("[\"j-gone\",\"j-old\",\"j-portal-revoked\"]", c.get("revokedJtis").toString());
    }

    @Test
    void anEmptyNetworkListStaysEmpty()
    {
        // The gateway admits no standard token from an empty list; the snapshot must not turn it into 0.0.0.0/0.
        JsonNode c = content(facts(List.of(), List.of(), List.of()));
        assertTrue(c.get("allowedNetworks").isArray());
        assertEquals(0, c.get("allowedNetworks").size());
    }

    @Test
    void datasourcesNeedAServingRoute()
    {
        JsonNode ds = content(facts(List.of(), List.of(), List.of())).get("datasources");
        assertEquals(List.of("10", "48", "49"), iterable(ds));
        assertTrue(ds.get("49").get("trinoCluster").isNull(), "blank is not a cluster");
        assertEquals("db-serving-g1", ds.get("48").get("adapterGroup").asText());
    }

    @Test
    void guardRulesPreferTheServingRowAndFoldTheAdapterCap()
    {
        List<Map<String, Object>> guards = List.of(
                guard("48", "SERVING", 15, 10_000L, 20_971_520L, 16),
                guard("48", "*", 60, 50_000L, 52_428_800L, 8),
                guard("*", "SERVING", 5, 1_000L, 1_048_576L, 4));
        JsonNode rules = content(facts(List.of(), guards, List.of())).get("guardRules");
        assertEquals("{\"maxRunTimeSec\":15,\"maxRows\":10000,\"maxBytes\":20971520,\"maxConcurrencyPerInstance\":16}", rules.get("48").toString());
        assertFalse(rules.has("49"), "without a cap, 49 falls back to the * rule on the gateway");

        // A cap for the group applies to every data source of the group; a cap for one cid wins over it.
        JsonNode capped = content(facts(List.of(), guards, List.of(cap("db-serving-g1", "*", 6), cap("db-serving-g1", "48", 3)))).get("guardRules");
        assertEquals(3, capped.get("48").get("maxConcurrencyPerInstance").asInt());
        assertEquals(15, capped.get("48").get("maxRunTimeSec").asInt());
        assertEquals("{\"maxRunTimeSec\":5,\"maxRows\":1000,\"maxBytes\":1048576,\"maxConcurrencyPerInstance\":6}", capped.get("49").toString(),
                "49 gets a copy of the * rule carrying the group's cap");
        assertEquals(4, capped.get("*").get("maxConcurrencyPerInstance").asInt(), "the * rule itself is unchanged");
        assertFalse(capped.has("10"), "a Trino data source has no adapter group");

        // Without any rule to carry it, the cap is not invented into a rule.
        JsonNode noRule = content(facts(List.of(), List.of(), List.of(cap("db-serving-g1", "*", 6)))).get("guardRules");
        assertEquals(0, noRule.size());
    }

    @Test
    void theSameFactsGiveTheSameJson()
    {
        ServingSnapshot.Facts f = facts(List.of("10.0.0.0/8"), List.of(guard("48", "SERVING", 15, 1L, 1L, 1)), List.of());
        assertEquals(Json.write(ServingSnapshot.content(f)), Json.write(ServingSnapshot.content(f)), "the ETag is a hash of this text");
        assertEquals(List.of("allowedNetworks", "serviceAccounts", "revokedJtis", "adapterGroups", "trinoBackends", "datasources", "servingGrants", "guardRules"),
                iterable(content(f)));
    }

    private static List<String> iterable(JsonNode object)
    {
        List<String> names = new java.util.ArrayList<>();
        object.fieldNames().forEachRemaining(names::add);
        return names;
    }
}
