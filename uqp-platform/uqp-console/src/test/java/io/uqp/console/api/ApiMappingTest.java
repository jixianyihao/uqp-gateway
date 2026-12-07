package io.uqp.console.api;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.console.auth.ConsoleUser;
import io.uqp.console.auth.SessionService;
import io.uqp.console.http.ApiException;
import io.uqp.console.http.Json;
import io.uqp.console.policy.ResourceGroup;
import io.uqp.console.policy.Rule;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ApiMappingTest
{
    private static Map<String, Object> rgRow()
    {
        Map<String, Object> row = new HashMap<>();
        row.put("name", "rg_default");
        row.put("is_default", 1);
        row.put("max_concurrency", 0);
        row.put("max_concurrency_per_account", 3);
        row.put("cpu_1d_sec", 3600L);
        row.put("cpu_7d_sec", null);
        row.put("account_cpu_1d_sec", 0L);
        row.put("trino_max_run_time_sec", 120);
        row.put("trino_max_scan_bytes", 1073741824L);
        row.put("trino_group", " adhoc ");
        row.put("spark_pool", "");
        return row;
    }

    @Test
    void resourceGroupRowsAreReadLikeTheGatewayReadsThem()
    {
        ResourceGroup g = Governance.group(rgRow());
        assertTrue(g.isDefault());
        assertEquals(0, g.maxConcurrency());
        assertEquals(3600L, g.cpu1dSec());
        assertNull(g.cpu7dSec());
        assertEquals("adhoc", g.trinoGroup());
        assertNull(g.sparkPool(), "blank means not set");

        Map<String, Object> missing = new HashMap<>(Map.of("name", "x"));
        ResourceGroup defaults = Governance.group(missing);
        assertEquals(0, defaults.maxConcurrency(), "the gateway reads a NULL cap as 0, no cap");
        assertEquals(0, defaults.maxConcurrencyPerAccount());
        assertFalse(defaults.isDefault());
    }

    @Test
    void limitsUseNullForNoLimit()
    {
        Map<String, Object> limits = Governance.limitsJson(Governance.group(rgRow()));
        assertEquals(List.of("maxConcurrency", "maxConcurrencyPerAccount",
                "trinoMaxConcurrency", "trinoMaxConcurrencyPerAccount",
                "sparkMaxConcurrency", "sparkMaxConcurrencyPerAccount",
                "dbMaxConcurrency", "dbMaxConcurrencyPerAccount",
                "cpu1dSec", "cpu7dSec", "accountCpu1dSec", "accountCpu7dSec",
                "spark1dSec", "spark7dSec", "accountSpark1dSec", "accountSpark7dSec"), List.copyOf(limits.keySet()));
        assertNull(limits.get("maxConcurrency"), "a concurrency cap of 0 is no cap in the gateway");
        assertEquals(3, limits.get("maxConcurrencyPerAccount"));
        assertNull(limits.get("trinoMaxConcurrency"));
        assertEquals(3, limits.get("trinoMaxConcurrencyPerAccount"));
        assertNull(limits.get("sparkMaxConcurrency"));
        assertEquals(3, limits.get("sparkMaxConcurrencyPerAccount"));
        assertNull(limits.get("dbMaxConcurrency"));
        assertEquals(3, limits.get("dbMaxConcurrencyPerAccount"));
        assertNull(limits.get("cpu7dSec"));
        assertEquals(0L, limits.get("accountCpu1dSec"), "a usage limit of 0 blocks everything and must stay visible");
    }

    @Test
    void resourceGroupJsonHasTheSpecFields()
    {
        Map<String, Object> rg = Governance.groupJson(Governance.group(rgRow()));
        assertEquals(List.of("name", "tenant", "isDefault", "maxConcurrency", "maxConcurrencyPerAccount",
                "trinoMaxConcurrency", "trinoMaxConcurrencyPerAccount",
                "sparkMaxConcurrency", "sparkMaxConcurrencyPerAccount",
                "dbMaxConcurrency", "dbMaxConcurrencyPerAccount",
                "cpu1dSec", "cpu7dSec",
                "accountCpu1dSec", "accountCpu7dSec", "spark1dSec", "spark7dSec", "accountSpark1dSec", "accountSpark7dSec",
                "trinoMaxRunTimeSec", "trinoMaxCpuTimeSec", "trinoMaxScanBytes", "trinoMaxMemoryBytes", "sparkMaxRunTimeSec",
                "trinoGroup", "sparkPool"), List.copyOf(rg.keySet()));
        assertEquals(true, rg.get("isDefault"));
        assertEquals("public", rg.get("tenant"), "a row from before tenancy belongs to the public tenant");
        assertEquals(1073741824L, rg.get("trinoMaxScanBytes"));
    }

    @Test
    void perEngineResourceGroupAndOverrideConcurrencySerializeWithFallback()
    {
        Map<String, Object> row = rgRow();
        row.put("max_concurrency", 30);
        row.put("max_concurrency_per_account", 10);
        row.put("trino_max_concurrency", 30);
        row.put("trino_max_concurrency_per_account", 10);
        row.put("spark_max_concurrency", 4);
        row.put("spark_max_concurrency_per_account", 2);
        row.put("db_max_concurrency", 0); // explicitly unlimited
        row.put("db_max_concurrency_per_account", null); // falls back to legacy 10

        ResourceGroup g = Governance.group(row);
        assertEquals(30, g.effectiveTrinoMaxConcurrency());
        assertEquals(10, g.effectiveTrinoMaxConcurrencyPerAccount());
        assertEquals(4, g.effectiveSparkMaxConcurrency());
        assertEquals(2, g.effectiveSparkMaxConcurrencyPerAccount());
        assertEquals(0, g.effectiveDbMaxConcurrency());
        assertEquals(10, g.effectiveDbMaxConcurrencyPerAccount());

        Map<String, Object> json = Governance.groupJson(g);
        assertEquals(30, json.get("trinoMaxConcurrency"));
        assertEquals(10, json.get("trinoMaxConcurrencyPerAccount"));
        assertEquals(4, json.get("sparkMaxConcurrency"));
        assertEquals(2, json.get("sparkMaxConcurrencyPerAccount"));
        assertNull(json.get("dbMaxConcurrency"), "0 means unlimited and renders as null");
        assertEquals(10, json.get("dbMaxConcurrencyPerAccount"));

        Map<String, Object> ovRow = new HashMap<>();
        ovRow.put("id", 9L);
        ovRow.put("resource_group", "rg_default");
        ovRow.put("trino_max_concurrency", 35);
        ovRow.put("trino_max_concurrency_per_account", 12);
        ovRow.put("spark_max_concurrency", 6);
        ovRow.put("spark_max_concurrency_per_account", 3);
        ovRow.put("db_max_concurrency", 25);
        ovRow.put("db_max_concurrency_per_account", 8);
        ovRow.put("expires_at", LocalDateTime.of(2026, 12, 1, 10, 0));
        ovRow.put("created_at", LocalDateTime.of(2026, 12, 1, 9, 0));
        ovRow.put("active", true);

        var ov = Governance.override(ovRow);
        assertEquals(35, ov.trinoMaxConcurrency());
        assertEquals(12, ov.trinoMaxConcurrencyPerAccount());
        assertEquals(6, ov.sparkMaxConcurrency());
        assertEquals(3, ov.sparkMaxConcurrencyPerAccount());
        assertEquals(25, ov.dbMaxConcurrency());
        assertEquals(8, ov.dbMaxConcurrencyPerAccount());

        Map<String, Object> ovJson = QuotaOverrideHandler.json(ovRow);
        assertEquals(35, ovJson.get("trinoMaxConcurrency"));
        assertEquals(12, ovJson.get("trinoMaxConcurrencyPerAccount"));
        assertEquals(6, ovJson.get("sparkMaxConcurrency"));
        assertEquals(3, ovJson.get("sparkMaxConcurrencyPerAccount"));
        assertEquals(25, ovJson.get("dbMaxConcurrency"));
        assertEquals(8, ovJson.get("dbMaxConcurrencyPerAccount"));
    }

    @Test
    void ruleRowsBecomeRealLists()
    {
        Map<String, Object> row = new HashMap<>();
        row.put("id", 7L);
        row.put("priority", 10);
        row.put("resource_group", "rg_vip");
        row.put("accounts", "[\"vip_admin\"]");
        row.put("workloads", "not json");
        row.put("time_windows", null);
        Rule r = Governance.rule(row);
        assertEquals(7L, r.id());
        assertEquals(List.of("vip_admin"), r.accounts());
        assertEquals(List.of(), r.workloads());
        Map<String, Object> json = Governance.ruleJson(r);
        assertEquals(List.of("id", "priority", "resourceGroup", "accounts", "dataRoles", "depts", "workloads", "dataSources", "timeWindows"),
                List.copyOf(json.keySet()));
        assertEquals("[\"vip_admin\"]", Json.write(json.get("accounts")));
    }

    @Test
    void ruleRowsTheGatewayCannotReadAreDroppedNotWidened()
    {
        Map<String, Object> ok = new HashMap<>();
        ok.put("id", 1L);
        ok.put("priority", 10);
        ok.put("resource_group", "rg_vip");
        ok.put("accounts", "[\"vip_admin\", null, \" \"]");
        ok.put("workloads", "[\"etl\"]");
        ok.put("time_windows", "[\"09:00-18:00\"]");
        Rule rule = Governance.gatewayRule(ok).orElseThrow();
        assertEquals(List.of("vip_admin"), rule.accounts(), "null and blank elements are dropped");
        assertEquals(List.of("ETL"), rule.workloads(), "workloads are upper-cased as the gateway does");

        // Each of these makes the gateway skip the row; the preview must not treat it as "matches everyone".
        for (String[] bad : new String[][] {
                {"accounts", "[\"vip_admin\""},
                {"accounts", "{\"a\":1}"},
                {"depts", "[\"\", null]"},
                {"time_windows", "[\"9am-6pm\"]"},
                {"time_windows", "[\"09:00\"]"},
                {"resource_group", " "}}) {
            Map<String, Object> row = new HashMap<>(ok);
            row.put(bad[0], bad[1]);
            assertTrue(Governance.gatewayRule(row).isEmpty(), bad[0] + "=" + bad[1]);
        }
        Map<String, Object> empty = new HashMap<>(ok);
        empty.put("accounts", null);
        empty.put("depts", "  ");
        empty.put("data_roles", "[]");
        assertEquals(List.of(), Governance.gatewayRule(empty).orElseThrow().accounts(), "missing or empty lists match anything");
    }

    @Test
    void overrideRowsAreReadWithTheirExpiry()
    {
        Map<String, Object> row = new HashMap<>();
        row.put("id", 3L);
        row.put("resource_group", "rg_default");
        row.put("account", "  ");
        row.put("cpu_1d_sec", 7200L);
        row.put("expires_at", LocalDateTime.of(2026, 12, 1, 10, 0));
        row.put("created_at", LocalDateTime.of(2026, 12, 1, 9, 0));
        row.put("active", 1L);
        assertNull(Governance.override(row).account(), "blank account means the whole group");
        assertEquals(Instant.parse("2026-12-01T10:00:00Z"), Governance.override(row).expiresAt());
        Map<String, Object> json = QuotaOverrideHandler.json(row);
        assertEquals(true, json.get("active"));
        assertEquals(Instant.parse("2026-12-01T09:00:00Z"), json.get("createdAt"));
        assertEquals(7200L, json.get("cpu1dSec"));
    }

    @Test
    void auditMasksSecretsAtAnyDepth()
    {
        JsonNode in = Json.tryParse("""
                {"password":"p1","analyticSecret":{"jdbcUrl":"jdbc:x","password":"p2"},"token":"t","activeTokens":3,
                 "nested":{"dbPassword":"p3","list":[{"secret":"s"},{"user_name":"u"}]},"api_key":"k","note":"ok","empty":null,
                 "username":"u","jti":"j"}
                """);
        JsonNode out = AuditLog.mask(in);
        assertEquals("***", out.get("password").asText());
        assertEquals("***", out.get("analyticSecret").asText());
        assertEquals("***", out.get("token").asText());
        assertEquals(3, out.get("activeTokens").asInt());
        assertEquals("***", out.at("/nested/dbPassword").asText());
        assertEquals("***", out.at("/nested/list/0/secret").asText());
        assertEquals("u", out.at("/nested/list/1/user_name").asText());
        assertEquals("***", out.get("api_key").asText());
        assertEquals("ok", out.get("note").asText());
        assertTrue(out.get("empty").isNull());
        assertEquals("u", out.get("username").asText());
        assertEquals("j", out.get("jti").asText());
        assertFalse(Json.write(out).contains("p1") || Json.write(out).contains("p2") || Json.write(out).contains("p3"));
    }

    @Test
    void catalogsAreObjectsWithAPermissionName()
    {
        assertEquals("[{\"name\":\"tpch\",\"permissionName\":\"tpch\"},{\"name\":\"spark_default\",\"permissionName\":\"hive\"}]",
                DataSourceHandler.parseCatalogs("trino", Json.tryParse("[{\"name\":\" tpch \"},{\"name\":\"spark_default\",\"permissionName\":\"hive\"}]")));
        assertEquals("[]", DataSourceHandler.parseCatalogs("MYSQL", Json.tryParse("null")));
        for (String bad : List.of("\"tpch\"", "[\"tpch\"]", "[{\"permissionName\":\"x\"}]", "[{\"name\":\"a\"},{\"name\":\"A\"}]")) {
            ApiException e = assertThrows(ApiException.class, () -> DataSourceHandler.parseCatalogs("TRINO", Json.tryParse(bad)), bad);
            assertEquals("catalogs", e.field());
        }
    }

    @Test
    void externalCatalogAliasesShareOneCaseSensitivePermissionName()
    {
        for (String engine : List.of("MYSQL", "SPARK", "DORIS", "CLICKHOUSE")) {
            var shared = Json.tryParse("[{\"name\":\"lake\"},{\"name\":\"orders\",\"permissionName\":\"lake\"}]");
            assertEquals("lake", Json.tryParse(DataSourceHandler.parseCatalogs(engine, shared)).get(1).get("permissionName").asText());
            var conflicting = Json.tryParse("[{\"name\":\"lake\"},{\"name\":\"orders\",\"permissionName\":\"Lake\"}]");
            assertEquals("catalogs", assertThrows(ApiException.class, () -> DataSourceHandler.parseCatalogs(engine, conflicting)).field());
        }
    }

    @Test
    void trinoBackendExternalUrlFallsBackToProxyToLikeUpstream()
    {
        Map<String, Object> plain = TrinoBackendHandler.json(Json.tryParse(
                "{\"name\":\"t1\",\"proxyTo\":\"http://t1:8080\",\"routingGroup\":\"adhoc\",\"active\":true,\"tags\":[]}"));
        assertEquals(List.of("name", "proxyTo", "externalUrl", "routingGroup", "active"), List.copyOf(plain.keySet()));
        assertEquals("http://t1:8080", plain.get("externalUrl"));
        Map<String, Object> external = TrinoBackendHandler.json(Json.tryParse(
                "{\"name\":\"t1\",\"proxyTo\":\"http://t1:8080\",\"externalUrl\":\"https://trino.example\",\"routingGroup\":\"bi\",\"active\":false}"));
        assertEquals("https://trino.example", external.get("externalUrl"));
        assertEquals(false, external.get("active"));
    }

    @Test
    void sessionAnswerTellsTheUiWhenChangesTakeEffectAndTheDayOffset()
    {
        SessionService.Session session = new SessionService.Session("vip_admin", Instant.parse("2026-12-01T16:00:00Z"));
        ConsoleUser admin = new ConsoleUser("vip_admin", true, Set.of());
        List<Map<String, Object>> tenants = List.of(Map.of("id", "public", "name", "公共租户"));

        Map<String, Object> json = SessionHandler.sessionJson(session, admin, tenants, 30, ZoneOffset.ofHours(8));
        assertEquals(List.of("account", "expiresAt", "platformAdmin", "tenants", "reloadSeconds", "dayOffset"), List.copyOf(json.keySet()));
        assertEquals("vip_admin", json.get("account"));
        assertEquals(true, json.get("platformAdmin"));
        assertEquals(tenants, json.get("tenants"));
        assertEquals(30, json.get("reloadSeconds"));
        assertEquals("+08:00", json.get("dayOffset"));
        assertEquals("+00:00", SessionHandler.sessionJson(session, admin, tenants, 10, ZoneOffset.UTC).get("dayOffset"));
        ConsoleUser li = new ConsoleUser("li", false, Set.of("bi"));
        assertEquals(false, SessionHandler.sessionJson(session, li, List.of(), 10, ZoneOffset.UTC).get("platformAdmin"),
                "a tenant admin is told he is not a platform admin, so the pages hide the platform's items");
    }

    @Test
    void previewTimeAcceptsInstantsLocalTimesAndClockTimes()
    {
        ZoneOffset cst = ZoneOffset.ofHours(8);
        Clock clock = Clock.fixed(Instant.parse("2026-12-01T20:00:00Z"), ZoneOffset.UTC); // 04:00 on Dec 2 at +08:00
        assertEquals(clock.instant(), RuleHandler.parseAt(null, cst, clock));
        assertEquals(clock.instant(), RuleHandler.parseAt(Json.tryParse("\"\""), cst, clock));
        assertEquals(Instant.parse("2026-12-01T01:30:00Z"), RuleHandler.parseAt(Json.tryParse("\"2026-12-01T01:30:00Z\""), cst, clock));
        assertEquals(Instant.parse("2026-12-01T01:30:00Z"), RuleHandler.parseAt(Json.tryParse("\"2026-12-01T09:30:00+08:00\""), cst, clock));
        assertEquals(Instant.parse("2026-12-01T01:30:00Z"), RuleHandler.parseAt(Json.tryParse("\"2026-12-01T09:30\""), cst, clock));
        assertEquals(Instant.parse("2026-12-02T01:30:00Z"), RuleHandler.parseAt(Json.tryParse("\"09:30\""), cst, clock), "today in the day offset");
        ApiException e = assertThrows(ApiException.class, () -> RuleHandler.parseAt(Json.tryParse("\"tomorrow\""), cst, clock));
        assertEquals("at", e.field());
    }
}
