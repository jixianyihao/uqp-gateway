package io.uqp.console.api;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.console.auth.ConsoleUser;
import io.uqp.console.http.ApiException;
import io.uqp.console.http.Json;
import io.uqp.console.validation.Validation;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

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

    @Test
    void tenantQueryCeilingRequiresNamedTenantAndAtLeastOnePositiveField()
    {
        var okBoth = ProtectionHandler.checkTenantCeilingInput(json("{\"tenant\":\"bi\",\"trinoMaxRunTimeSec\":14400,\"sparkMaxRunTimeSec\":7200}"));
        assertEquals("bi", okBoth.tenant());
        assertEquals(14400, okBoth.trinoMaxRunTimeSec());
        assertEquals(7200, okBoth.sparkMaxRunTimeSec());

        var okTrinoOnly = ProtectionHandler.checkTenantCeilingInput(json("{\"tenant\":\"bi\",\"trinoMaxRunTimeSec\":3600}"));
        assertEquals(3600, okTrinoOnly.trinoMaxRunTimeSec());
        assertEquals(null, okTrinoOnly.sparkMaxRunTimeSec());

        for (String reserved : List.of("*", "public", " ", "")) {
            ApiException e = assertThrows(ApiException.class,
                    () -> ProtectionHandler.checkTenantCeilingInput(json("{\"tenant\":\"" + reserved + "\",\"trinoMaxRunTimeSec\":3600}")), reserved);
            assertEquals("tenant", e.field());
        }
        ApiException emptyLimits = assertThrows(ApiException.class,
                () -> ProtectionHandler.checkTenantCeilingInput(json("{\"tenant\":\"bi\"}")));
        assertEquals("trinoMaxRunTimeSec", emptyLimits.field());
        assertEquals("trinoMaxRunTimeSec", assertThrows(ApiException.class,
                () -> ProtectionHandler.checkTenantCeilingInput(json("{\"tenant\":\"bi\",\"trinoMaxRunTimeSec\":0}"))).field());
        assertEquals("sparkMaxRunTimeSec", assertThrows(ApiException.class,
                () -> ProtectionHandler.checkTenantCeilingInput(json("{\"tenant\":\"bi\",\"sparkMaxRunTimeSec\":0}"))).field());
    }

    @Test
    void guardRuleTenantNormalizesBlankToGlobalAndRejectsSlashes()
    {
        assertEquals("*", ProtectionHandler.normalizeGuardTenant(null));
        assertEquals("*", ProtectionHandler.normalizeGuardTenant("  "));
        assertEquals("*", ProtectionHandler.normalizeGuardTenant(" * "));
        assertEquals("bi", ProtectionHandler.normalizeGuardTenant(" bi "));
        assertEquals("tenant", assertThrows(ApiException.class, () -> ProtectionHandler.normalizeGuardTenant("bi/1")).field());
    }

    @Test
    void tenantSubgroupCannotExceedTenantQuotaOrDefaultGroupLimits()
    {
        Map<String, Object> defaultRow = new HashMap<>();
        defaultRow.put("cpu_1d_sec", 3600L);
        defaultRow.put("trino_max_memory_bytes", 1_073_741_824L);

        Map<String, Object> validSub = new HashMap<>();
        validSub.put("max_concurrency", 8);
        validSub.put("max_concurrency_per_account", 4);
        validSub.put("cpu_1d_sec", 1800L);
        validSub.put("trino_max_memory_bytes", 536_870_912L);
        ResourceGroupHandler.checkSubgroupCeiling(10, defaultRow, validSub);

        Map<String, Object> overConc = new HashMap<>(validSub);
        overConc.put("max_concurrency", 12);
        assertEquals("maxConcurrency", assertThrows(ApiException.class,
                () -> ResourceGroupHandler.checkSubgroupCeiling(10, defaultRow, overConc)).field());

        Map<String, Object> overCpu = new HashMap<>(validSub);
        overCpu.put("cpu_1d_sec", 7200L);
        assertEquals("cpu1dSec", assertThrows(ApiException.class,
                () -> ResourceGroupHandler.checkSubgroupCeiling(10, defaultRow, overCpu)).field());

        Map<String, Object> clearedMem = new HashMap<>(validSub);
        clearedMem.put("trino_max_memory_bytes", null);
        assertEquals("trinoMaxMemoryBytes", assertThrows(ApiException.class,
                () -> ResourceGroupHandler.checkSubgroupCeiling(10, defaultRow, clearedMem)).field());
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

    @Test
    void jdbcUrlValidationAllowsKnownDriversAndBlocksDangerousParameters()
    {
        for (String okUrl : List.of(
                "jdbc:mysql://uqp-biz-mysql.uqp.svc.cluster.local:3306/uqp_biz?useSSL=false&allowPublicKeyRetrieval=true&characterEncoding=utf8",
                "jdbc:mariadb://db.internal:3306/sales?connectTimeout=5000",
                "jdbc:clickhouse://ch.internal:8123/analytics?compress=1",
                "jdbc:ch://ch.internal:8123/analytics")) {
            DataSourceHandler.validateJdbcUrl("jdbcUrl", okUrl);
        }
        DataSourceHandler.validateSecret("analyticSecret", "SPARK", json("{\"jdbcUrl\":\"sc://spark-connect.uqp.svc.cluster.local:15002\"}"));

        for (String badScheme : List.of(
                "jdbc:postgresql://pg:5432/db",
                "jdbc:h2:mem:test;INIT=RUNSCRIPT FROM 'http://evil'",
                "http://mysql:3306/db",
                "jdbc:mysql://(host=evil,port=3306,autoDeserialize=true)/db")) {
            ApiException e = assertThrows(ApiException.class, () -> DataSourceHandler.validateJdbcUrl("jdbcUrl", badScheme), badScheme);
            assertEquals("jdbcUrl", e.field());
        }

        for (String dangerousParam : List.of(
                "allowLoadLocalInfile=true",
                "autoDeserialize=true",
                "queryInterceptors=com.evil.Interceptor",
                "statementInterceptors=com.evil.Interceptor",
                "exceptionInterceptors=com.evil.Interceptor",
                "allowMultiQueries=true",
                "socketFactory=com.evil.Factory",
                "localFile=true",
                "custom_http_params=foo=bar",
                "detectCustomCollations=true",
                "allowUrlInLocalInfile=true",
                "AUTODESERIALIZE=true",
                "%61utoDeserialize=true",
                "allow_load_local_infile=true")) {
            String url = "jdbc:mysql://db.internal:3306/app?useSSL=false&" + dangerousParam;
            ApiException e = assertThrows(ApiException.class, () -> DataSourceHandler.validateJdbcUrl("analyticSecret", url), dangerousParam);
            assertEquals("analyticSecret", e.field());
        }
        // Semicolon-delimited params in path/query are also blocked.
        assertEquals("jdbcUrl", assertThrows(ApiException.class,
                () -> DataSourceHandler.validateJdbcUrl("jdbcUrl", "jdbc:mysql://db.internal:3306/app;autoDeserialize=true")).field());
    }

    @Test
    void quotaOverrideEnforcesDefaultRgProtectionZeroConcurrencyAndAccountCeilings()
    {
        Map<String, Object> defaultRg = new HashMap<>();
        defaultRg.put("name", "rg_bi");
        defaultRg.put("is_default", 1);
        defaultRg.put("max_concurrency", 8);
        defaultRg.put("max_concurrency_per_account", 3);
        defaultRg.put("cpu_1d_sec", 3600L);
        defaultRg.put("cpu_7d_sec", 14400L);
        defaultRg.put("account_cpu_1d_sec", 600L);
        defaultRg.put("account_cpu_7d_sec", null);
        defaultRg.put("spark_1d_sec", 0L); // platform-frozen 0 ceiling!
        defaultRg.put("account_spark_1d_sec", 0L);

        Map<String, Object> subRg = new HashMap<>();
        subRg.put("name", "rg_bi_sub");
        subRg.put("is_default", 0);
        subRg.put("max_concurrency", 4);
        subRg.put("max_concurrency_per_account", 2);

        // Tenant admin forbidden from overriding default RG.
        ApiException defProtected = assertThrows(ApiException.class, () -> QuotaOverrideHandler.checkIntraTenantOverride(
                10, defaultRg, defaultRg, null, 5, null, null, null, null, null));
        assertEquals(403, defProtected.status());
        assertEquals("DEFAULT_RG_PROTECTED", defProtected.code());

        // Reject 0 concurrency (unlimited) when tenant/default cap > 0.
        assertEquals("maxConcurrency", assertThrows(ApiException.class, () -> QuotaOverrideHandler.checkIntraTenantOverride(
                10, subRg, defaultRg, null, 0, null, null, null, null, null)).field());
        assertEquals("maxConcurrencyPerAccount", assertThrows(ApiException.class, () -> QuotaOverrideHandler.checkIntraTenantOverride(
                10, subRg, defaultRg, null, null, 0, null, null, null, null)).field());

        // Reject > 0 concurrency when tenantCap == 0.
        assertEquals("maxConcurrency", assertThrows(ApiException.class, () -> QuotaOverrideHandler.checkIntraTenantOverride(
                0, subRg, defaultRg, null, 1, null, null, null, null, null)).field());
        assertEquals("maxConcurrencyPerAccount", assertThrows(ApiException.class, () -> QuotaOverrideHandler.checkIntraTenantOverride(
                0, subRg, defaultRg, null, null, 1, null, null, null, null)).field());

        // Platform-frozen 0 usage ceiling cannot be raised by tenant admin override.
        assertEquals("spark1dSec", assertThrows(ApiException.class, () -> QuotaOverrideHandler.checkIntraTenantOverride(
                10, subRg, defaultRg, null, null, null, null, null, 100L, null)).field());
        QuotaOverrideHandler.checkIntraTenantOverride(10, subRg, defaultRg, null, null, null, null, null, 0L, null);

        // Account-scoped override validated against account_cpu_1d_sec (600s), falling back to group cpu_7d_sec (14400s).
        assertEquals("cpu1dSec", assertThrows(ApiException.class, () -> QuotaOverrideHandler.checkIntraTenantOverride(
                10, subRg, defaultRg, "alice", null, null, 1000L, null, null, null)).field());
        QuotaOverrideHandler.checkIntraTenantOverride(10, subRg, defaultRg, "alice", null, null, 600L, 14400L, null, null);
        assertEquals("cpu7dSec", assertThrows(ApiException.class, () -> QuotaOverrideHandler.checkIntraTenantOverride(
                10, subRg, defaultRg, "alice", null, null, null, 15000L, null, null)).field());

        // maxConcurrencyPerAccount <= effectiveMaxConcurrency (uses subRg's current max_concurrency=4 when override maxConcurrency is null).
        assertEquals("maxConcurrencyPerAccount", assertThrows(ApiException.class, () -> QuotaOverrideHandler.checkIntraTenantOverride(
                10, subRg, defaultRg, null, null, 5, null, null, null, null)).field());
        QuotaOverrideHandler.checkIntraTenantOverride(10, subRg, defaultRg, null, null, 4, null, null, null, null);
        QuotaOverrideHandler.checkIntraTenantOverride(10, subRg, defaultRg, null, 6, 5, null, null, null, null);
    }

    @Test
    void resourceGroupSubgroupBlocksZeroConcurrencyAndUsageSumMultiplication()
    {
        Map<String, Object> defaultRow = new HashMap<>();
        defaultRow.put("max_concurrency", 8);
        defaultRow.put("max_concurrency_per_account", 4);
        defaultRow.put("cpu_1d_sec", 3600L);
        defaultRow.put("spark_1d_sec", 1800L);

        // Zero concurrency on non-default RG rejected when tenant/default cap > 0.
        Map<String, Object> zeroConc = new HashMap<>(Map.of("max_concurrency", 0, "max_concurrency_per_account", 2, "cpu_1d_sec", 1000L, "spark_1d_sec", 500L));
        assertEquals("maxConcurrency", assertThrows(ApiException.class,
                () -> ResourceGroupHandler.checkSubgroupCeiling(10, defaultRow, zeroConc)).field());
        Map<String, Object> zeroAcct = new HashMap<>(Map.of("max_concurrency", 4, "max_concurrency_per_account", 0, "cpu_1d_sec", 1000L, "spark_1d_sec", 500L));
        assertEquals("maxConcurrencyPerAccount", assertThrows(ApiException.class,
                () -> ResourceGroupHandler.checkSubgroupCeiling(10, defaultRow, zeroAcct)).field());
        // Positive concurrency rejected when tenantCap == 0.
        Map<String, Object> posWhenZero = new HashMap<>(Map.of("max_concurrency", 1, "max_concurrency_per_account", 1, "cpu_1d_sec", 100L, "spark_1d_sec", 100L));
        assertEquals("maxConcurrency", assertThrows(ApiException.class,
                () -> ResourceGroupHandler.checkSubgroupCeiling(0, defaultRow, posWhenZero)).field());

        // Sum of non-default sub-groups' cpu_1d_sec / spark_1d_sec cannot exceed default RG cap.
        List<Map<String, Object>> others = List.of(
                Map.of("name", "rg_sub_1", "cpu_1d_sec", 2000L, "spark_1d_sec", 1000L),
                Map.of("name", "rg_sub_2", "cpu_1d_sec", 1000L, "spark_1d_sec", 500L));
        ResourceGroupHandler.checkSubgroupUsageSum(defaultRow, others, Map.of("cpu_1d_sec", 600L, "spark_1d_sec", 300L), true);
        assertEquals("cpu1dSec", assertThrows(ApiException.class,
                () -> ResourceGroupHandler.checkSubgroupUsageSum(defaultRow, others, Map.of("cpu_1d_sec", 700L, "spark_1d_sec", 300L), true)).field());
        assertEquals("spark1dSec", assertThrows(ApiException.class,
                () -> ResourceGroupHandler.checkSubgroupUsageSum(defaultRow, others, Map.of("cpu_1d_sec", 600L, "spark_1d_sec", 400L), true)).field());
        // Overflow-safe addition.
        assertEquals("cpu1dSec", assertThrows(ApiException.class,
                () -> ResourceGroupHandler.checkSubgroupUsageSum(defaultRow, List.of(Map.of("cpu_1d_sec", Long.MAX_VALUE)), Map.of("cpu_1d_sec", 100L), true)).field());

        // Max sub-group count enforced on create.
        List<Map<String, Object>> tooMany = new ArrayList<>();
        for (int i = 0; i < ResourceGroupHandler.MAX_SUBGROUPS_PER_TENANT; i++) {
            tooMany.add(Map.of("name", "rg_s_" + i));
        }
        assertEquals("name", assertThrows(ApiException.class,
                () -> ResourceGroupHandler.checkSubgroupUsageSum(null, tooMany, Map.of("name", "rg_extra"), true)).field());
    }

    @Test
    void approvalResourceScaleChecksSparkAllowListAndPositiveConcurrency()
    {
        // Reject maxConcurrency <= 0.
        assertEquals("payload.maxConcurrency", assertThrows(ApiException.class, () -> ApprovalHandler.validatePayload("RESOURCE_SCALE",
                json("{\"engine\":\"SPARK\",\"targetName\":\"pool-a\",\"desiredSpec\":\"replicas=2\",\"maxConcurrency\":0}"))).field());
        assertEquals("payload.maxConcurrency", assertThrows(ApiException.class, () -> ApprovalHandler.validatePayload("RESOURCE_SCALE",
                json("{\"engine\":\"SPARK\",\"targetName\":\"pool-a\",\"desiredSpec\":\"replicas=2\",\"maxConcurrency\":-1}"))).field());
        ApprovalHandler.validatePayload("RESOURCE_SCALE",
                json("{\"engine\":\"SPARK\",\"targetName\":\"pool-a\",\"desiredSpec\":\"replicas=2\",\"maxConcurrency\":16}"));

        // Non-platform admin cannot target Spark pool outside tenant's allow-list.
        ApiException denied = assertThrows(ApiException.class,
                () -> ApprovalHandler.validateResourceScaleTarget("bi", "SPARK", "pool-other", false, Set.of("pool-a")));
        assertEquals(403, denied.status());
        assertEquals("SPARK_POOL_NOT_ALLOWED", denied.code());
        ApprovalHandler.validateResourceScaleTarget("bi", "SPARK", "pool-a", false, Set.of("pool-a"));
        ApprovalHandler.validateResourceScaleTarget("bi", "SPARK", "pool-other", true, Set.of());
    }

    @Test
    void safeAccountCheckRejectsTraversalAndOverviewCacheKeyIncludesSortedTenants()
    {
        for (String bad : List.of(".", "..", "a/b", "a\\b", "../admin", "")) {
            assertEquals("account", assertThrows(ApiException.class, () -> Validation.requireSafeAccount("account", bad), bad).field());
        }
        Validation.requireSafeAccount("account", "alice.zhang");
        Validation.requireSafeAccount("account", "svc_bi_etl");

        ConsoleUser u1 = new ConsoleUser("li", false, Set.of("bi", "ads"));
        ConsoleUser u2 = new ConsoleUser("li", false, Set.of("ads", "bi"));
        ConsoleUser u3 = new ConsoleUser("li", false, Set.of("ads"));
        assertEquals(OverviewHandler.cacheKey(u1, null), OverviewHandler.cacheKey(u2, null), "order-independent sorted tenant key");
        assertFalse(OverviewHandler.cacheKey(u1, null).equals(OverviewHandler.cacheKey(u3, null)), "removed tenant must bust cache");
    }

    @Test
    void perEngineSubgroupCeilingEnforcesTrinoSparkAndDbIndependently()
    {
        Map<String, Object> defaultRow = new HashMap<>();
        defaultRow.put("trino_max_concurrency", 40);
        defaultRow.put("trino_max_concurrency_per_account", 10);
        defaultRow.put("spark_max_concurrency", 4);
        defaultRow.put("spark_max_concurrency_per_account", 2);
        defaultRow.put("db_max_concurrency", 20);
        defaultRow.put("db_max_concurrency_per_account", 6);
        defaultRow.put("max_concurrency", 40);
        defaultRow.put("max_concurrency_per_account", 10);

        Map<String, Object> valid = new HashMap<>();
        valid.put("spark_pool", "pool-a");
        valid.put("trino_max_concurrency", 30);
        valid.put("trino_max_concurrency_per_account", 10);
        valid.put("spark_max_concurrency", 4);
        valid.put("spark_max_concurrency_per_account", 2);
        valid.put("db_max_concurrency", 15);
        valid.put("db_max_concurrency_per_account", 5);
        // trinoQuota=40, sparkQuota=4 -> allows Trino=30 with Spark=4 and DB=15.
        ResourceGroupHandler.checkSubgroupCeiling(40, 4, defaultRow, valid);

        // Spark exceeding sparkQuota=4 is rejected even though trinoQuota=40.
        Map<String, Object> overSpark = new HashMap<>(valid);
        overSpark.put("spark_max_concurrency", 10);
        assertEquals("sparkMaxConcurrency", assertThrows(ApiException.class,
                () -> ResourceGroupHandler.checkSubgroupCeiling(40, 4, defaultRow, overSpark)).field());

        // Trino exceeding trinoQuota=40 is rejected.
        Map<String, Object> overTrino = new HashMap<>(valid);
        overTrino.put("trino_max_concurrency", 41);
        assertEquals("trinoMaxConcurrency", assertThrows(ApiException.class,
                () -> ResourceGroupHandler.checkSubgroupCeiling(40, 4, defaultRow, overTrino)).field());

        // DB exceeding defaultDbCap=20 or set to 0 (unlimited) is rejected.
        Map<String, Object> overDb = new HashMap<>(valid);
        overDb.put("db_max_concurrency", 25);
        assertEquals("dbMaxConcurrency", assertThrows(ApiException.class,
                () -> ResourceGroupHandler.checkSubgroupCeiling(40, 4, defaultRow, overDb)).field());
        Map<String, Object> zeroDb = new HashMap<>(valid);
        zeroDb.put("db_max_concurrency", 0);
        assertEquals("dbMaxConcurrency", assertThrows(ApiException.class,
                () -> ResourceGroupHandler.checkSubgroupCeiling(40, 4, defaultRow, zeroDb)).field());

        // Per-account caps cannot exceed their respective engine group caps.
        Map<String, Object> badTrinoAcct = new HashMap<>(valid);
        badTrinoAcct.put("trino_max_concurrency_per_account", 31);
        assertEquals("trinoMaxConcurrencyPerAccount", assertThrows(ApiException.class,
                () -> ResourceGroupHandler.checkSubgroupCeiling(40, 4, defaultRow, badTrinoAcct)).field());
        Map<String, Object> badSparkAcct = new HashMap<>(valid);
        badSparkAcct.put("spark_max_concurrency_per_account", 5);
        assertEquals("sparkMaxConcurrencyPerAccount", assertThrows(ApiException.class,
                () -> ResourceGroupHandler.checkSubgroupCeiling(40, 4, defaultRow, badSparkAcct)).field());
        Map<String, Object> badDbAcct = new HashMap<>(valid);
        badDbAcct.put("db_max_concurrency_per_account", 16);
        assertEquals("dbMaxConcurrencyPerAccount", assertThrows(ApiException.class,
                () -> ResourceGroupHandler.checkSubgroupCeiling(40, 4, defaultRow, badDbAcct)).field());

        // When spark_pool is null, Spark concurrency 0/null is allowed even with sparkQuota=0.
        Map<String, Object> noSpark = new HashMap<>(valid);
        noSpark.put("spark_pool", null);
        noSpark.put("spark_max_concurrency", 0);
        noSpark.put("spark_max_concurrency_per_account", 0);
        defaultRow.put("spark_max_run_time_sec", 60);
        ResourceGroupHandler.checkSubgroupCeiling(40, 0, defaultRow, noSpark);

        Map<String, Object> withSpark = new HashMap<>(valid);
        assertEquals("sparkMaxRunTimeSec", assertThrows(ApiException.class,
                () -> ResourceGroupHandler.checkSubgroupCeiling(40, 4, defaultRow, withSpark)).field());
        withSpark.put("spark_max_run_time_sec", 61);
        assertEquals("sparkMaxRunTimeSec", assertThrows(ApiException.class,
                () -> ResourceGroupHandler.checkSubgroupCeiling(40, 4, defaultRow, withSpark)).field());
        withSpark.put("spark_max_run_time_sec", 60);
        ResourceGroupHandler.checkSubgroupCeiling(40, 4, defaultRow, withSpark);

        // When spark_pool is set and sparkQuota=0, positive Spark concurrency is rejected.
        Map<String, Object> sparkWhenZero = new HashMap<>(valid);
        sparkWhenZero.put("spark_max_concurrency", 1);
        sparkWhenZero.put("spark_max_concurrency_per_account", 1);
        assertEquals("sparkMaxConcurrency", assertThrows(ApiException.class,
                () -> ResourceGroupHandler.checkSubgroupCeiling(40, 0, defaultRow, sparkWhenZero)).field());
    }

    @Test
    void normalizeConcurrencyBodyPropagatesLegacyFieldsWithoutClobberingPerEngineFields()
    {
        var legacy = ResourceGroupHandler.normalizeConcurrencyBody(json("{\"maxConcurrency\":12,\"maxConcurrencyPerAccount\":4}"));
        assertEquals(12, legacy.get("trinoMaxConcurrency").asInt());
        assertEquals(12, legacy.get("sparkMaxConcurrency").asInt());
        assertEquals(12, legacy.get("dbMaxConcurrency").asInt());
        assertEquals(4, legacy.get("trinoMaxConcurrencyPerAccount").asInt());
        assertEquals(4, legacy.get("sparkMaxConcurrencyPerAccount").asInt());
        assertEquals(4, legacy.get("dbMaxConcurrencyPerAccount").asInt());

        var modern = ResourceGroupHandler.normalizeConcurrencyBody(json(
                "{\"maxConcurrency\":12,\"trinoMaxConcurrency\":30,\"sparkMaxConcurrency\":4,\"dbMaxConcurrency\":20}"));
        assertEquals(30, modern.get("trinoMaxConcurrency").asInt());
        assertEquals(4, modern.get("sparkMaxConcurrency").asInt());
        assertEquals(20, modern.get("dbMaxConcurrency").asInt());
    }

    @Test
    void perEngineQuotaOverrideEnforcesTrinoSparkAndDbCeilings()
    {
        Map<String, Object> defaultRg = new HashMap<>();
        defaultRg.put("name", "rg_bi");
        defaultRg.put("is_default", 1);
        defaultRg.put("trino_max_concurrency", 40);
        defaultRg.put("trino_max_concurrency_per_account", 10);
        defaultRg.put("spark_max_concurrency", 4);
        defaultRg.put("spark_max_concurrency_per_account", 2);
        defaultRg.put("db_max_concurrency", 20);
        defaultRg.put("db_max_concurrency_per_account", 6);

        Map<String, Object> subRg = new HashMap<>();
        subRg.put("name", "rg_bi_sub");
        subRg.put("is_default", 0);
        subRg.put("spark_pool", "pool-a");
        subRg.put("trino_max_concurrency", 20);
        subRg.put("spark_max_concurrency", 2);
        subRg.put("db_max_concurrency", 10);

        // Valid per-engine override within trinoQuota=40, sparkQuota=4, defaultDbCap=20.
        QuotaOverrideHandler.checkIntraTenantOverride(40, 4, subRg, defaultRg, null,
                null, null, 35, 10, 4, 2, 20, 6, null, null, null, null);

        // Spark override above sparkQuota=4 rejected even though trinoQuota=40.
        assertEquals("sparkMaxConcurrency", assertThrows(ApiException.class, () -> QuotaOverrideHandler.checkIntraTenantOverride(
                40, 4, subRg, defaultRg, null,
                null, null, 35, null, 10, null, null, null, null, null, null, null)).field());

        // DB override above defaultDbCap=20 or set to 0 rejected.
        assertEquals("dbMaxConcurrency", assertThrows(ApiException.class, () -> QuotaOverrideHandler.checkIntraTenantOverride(
                40, 4, subRg, defaultRg, null,
                null, null, null, null, null, null, 25, null, null, null, null, null)).field());
        assertEquals("dbMaxConcurrency", assertThrows(ApiException.class, () -> QuotaOverrideHandler.checkIntraTenantOverride(
                40, 4, subRg, defaultRg, null,
                null, null, null, null, null, null, 0, null, null, null, null, null)).field());

        // Legacy maxConcurrency=10 rejected against sparkQuota=4 when spark_pool is enabled.
        assertEquals("maxConcurrency", assertThrows(ApiException.class, () -> QuotaOverrideHandler.checkIntraTenantOverride(
                40, 4, subRg, defaultRg, null,
                10, null, null, null, null, null, null, null, null, null, null, null)).field());

        // Legacy maxConcurrency=10 allowed when spark_pool is null (Spark disabled) even if sparkQuota=0.
        Map<String, Object> noSparkSub = new HashMap<>(subRg);
        noSparkSub.put("spark_pool", null);
        QuotaOverrideHandler.checkIntraTenantOverride(40, 0, noSparkSub, defaultRg, null,
                10, null, null, null, null, null, null, null, null, null, null, null);
    }
}
