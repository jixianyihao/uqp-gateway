/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.trino.gateway.uqp.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.trino.gateway.ha.handler.schema.RoutingDestination;
import io.trino.gateway.ha.router.RoutingGroupSelector;
import io.trino.gateway.ha.router.schema.RoutingSelectorResponse;
import io.trino.gateway.proxyserver.MultiReadHttpServletRequest;
import io.trino.gateway.proxyserver.extension.ProxyRequestInterceptor.InterceptResult;
import io.trino.gateway.uqp.UqpTestSupport.RecordingAuditPublisher;
import io.trino.gateway.uqp.auth.UqpAuthService;
import io.trino.gateway.uqp.auth.UqpAuthService.AuthFailureException;
import io.trino.gateway.uqp.auth.UqpForwardJwtSigner;
import io.trino.gateway.uqp.config.UqpAnalyticConfigStore;
import io.trino.gateway.uqp.config.UqpConfig;
import io.trino.gateway.uqp.config.UqpModels.AccountType;
import io.trino.gateway.uqp.config.UqpModels.AdapterGroupMeta;
import io.trino.gateway.uqp.config.UqpModels.AnalyticSnapshot;
import io.trino.gateway.uqp.config.UqpModels.AuthenticatedIdentity;
import io.trino.gateway.uqp.config.UqpModels.AuthzDecision;
import io.trino.gateway.uqp.config.UqpModels.CatalogMeta;
import io.trino.gateway.uqp.config.UqpModels.ConcurrencyGrant;
import io.trino.gateway.uqp.config.UqpModels.DataSourceMeta;
import io.trino.gateway.uqp.config.UqpModels.EngineType;
import io.trino.gateway.uqp.config.UqpModels.EnterpriseIdentity;
import io.trino.gateway.uqp.config.UqpModels.GuardRuleMeta;
import io.trino.gateway.uqp.config.UqpModels.QueryCeiling;
import io.trino.gateway.uqp.config.UqpModels.ResourceGroupMeta;
import io.trino.gateway.uqp.config.UqpModels.SelectionStrategy;
import io.trino.gateway.uqp.config.UqpModels.ServiceAccountMeta;
import io.trino.gateway.uqp.config.UqpModels.TableAccess;
import io.trino.gateway.uqp.config.UqpModels.TableGrantResult;
import io.trino.gateway.uqp.config.UqpModels.TenantAccount;
import io.trino.gateway.uqp.config.UqpModels.TenantConcurrencyPolicy;
import io.trino.gateway.uqp.config.UqpModels.TenantEngine;
import io.trino.gateway.uqp.config.UqpModels.TenantGatewayMeta;
import io.trino.gateway.uqp.config.UqpModels.TenantMember;
import io.trino.gateway.uqp.config.UqpModels.TenantMemberKind;
import io.trino.gateway.uqp.config.UqpModels.TenantMeta;
import io.trino.gateway.uqp.config.UqpModels.TrinoRoutingPolicyMeta;
import io.trino.gateway.uqp.policy.ExternalSqlParserClient;
import io.trino.gateway.uqp.policy.ExternalSqlParserClient.ExternalParseResult;
import io.trino.gateway.uqp.policy.ExternalSqlParserClient.ParsedTable;
import io.trino.gateway.uqp.policy.TrinoSqlAnalyzer;
import io.trino.gateway.uqp.quota.RedisQuotaManager;
import io.trino.gateway.uqp.quota.RedisQuotaManager.AcquireResult;
import io.trino.gateway.uqp.quota.RedisQuotaManager.TenantQuota;
import io.trino.gateway.uqp.routing.HeadlessAdapterDiscovery;
import io.trino.gateway.uqp.routing.HeadlessAdapterDiscovery.AdapterInstance;
import io.trino.gateway.uqp.routing.TrinoRoutingPolicyAdapter;
import io.trino.gateway.uqp.spi.UqpSpis.AccessAuthorizer;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;

import static io.trino.gateway.uqp.config.UqpModels.TenantMeta.PUBLIC;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class TestUqpProxyInterceptor
{
    private static final DataSourceMeta TRINO_10 = new DataSourceMeta("10", "trino_lakehouse", EngineType.TRINO,
            List.of(new CatalogMeta("tpch", "tpch"), new CatalogMeta("memory", "lake_mem")), null, null, "trino-local-1", true);
    private static final DataSourceMeta MYSQL_48 = new DataSourceMeta("48", "mysql_biz_sales", EngineType.MYSQL,
            List.of(), "db-analytic-g1", "db-serving-g1", null, true);
    private static final DataSourceMeta SPARK_30 = new DataSourceMeta("30", "spark_analytics", EngineType.SPARK,
            List.of(new CatalogMeta("spark_default", "spark_default")), "spark-pool-a", null, null, true);
    private static final AdapterGroupMeta DB_GROUP = new AdapterGroupMeta("db-analytic-g1", "dbag1", "DB", "analytic", null,
            "uqp-db-adapter-analytic", "uqp-db-adapter-analytic.uqp.svc.cluster.local", 8080, SelectionStrategy.ROUND_ROBIN);
    private static final AdapterGroupMeta SPARK_GROUP = new AdapterGroupMeta("spark-pool-a", "spka", "SPARK", "analytic", "pool-a",
            "uqp-spark-adapter", "uqp-spark-adapter.uqp.svc.cluster.local", 8080, SelectionStrategy.ROUND_ROBIN);
    private static final ResourceGroupMeta RG_DEFAULT = resourceGroup("rg_default", true, "adhoc");
    private static final ResourceGroupMeta BI_DEFAULT = resourceGroup("bi_default", "bi", true, "bi_trino", 120, 180);
    // The console's first-start values: Trino one day, Spark 3 hours
    private static final QueryCeiling CEILING = new QueryCeiling(86_400, 10_800);

    private final RecordingAuditPublisher audit = new RecordingAuditPublisher();
    private UqpAuthService authService;
    private HeadlessAdapterDiscovery discovery;
    private UqpAnalyticConfigStore store;
    private AccessAuthorizer authorizer;
    private ExternalSqlParserClient parser;
    private RedisQuotaManager quota;
    private UqpProxyInterceptor interceptor;
    private AuthenticatedIdentity caller;

    @BeforeEach
    void setUp()
            throws Exception
    {
        caller = new AuthenticatedIdentity("alice", AccountType.PERSON, "ADHOC", "standard", null, "10.0.0.5");
        authService = mock(UqpAuthService.class);
        when(authService.authenticateRequest(any())).thenAnswer(_ -> caller);
        discovery = mock(HeadlessAdapterDiscovery.class);
        when(discovery.selectHealthyInstance(any())).thenAnswer(inv -> {
            AdapterGroupMeta group = inv.getArgument(0);
            return Optional.of(new AdapterInstance(group.name(), "10.1.1.1", 8080, "http://10.1.1.1:8080"));
        });
        store = mock(UqpAnalyticConfigStore.class);
        when(store.getSnapshot()).thenReturn(snapshot(Map.of("rg_default", RG_DEFAULT), List.of(), Map.of()));
        authorizer = mock(AccessAuthorizer.class);
        when(authorizer.resolveIdentity(anyString(), any(), any())).thenAnswer(inv -> new EnterpriseIdentity(
                inv.getArgument(0), inv.getArgument(1), "E1", List.of("D0"), null, null, "ADHOC", Set.of("r_analyst"), Map.of()));
        when(authorizer.authorizeTables(any(), anyList())).thenAnswer(inv -> allow(inv.getArgument(1)));
        parser = mock(ExternalSqlParserClient.class);
        when(parser.analyze(anyString(), anyString(), any(), any()))
                .thenAnswer(inv -> parser.analyze(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2)));
        quota = mock(RedisQuotaManager.class);
        when(quota.acquireSlot(anyString(), any(), anyString(), any(), any(), anyInt(), anyString()))
                .thenReturn(new AcquireResult(true, false, null, 0, 0, 0));
        interceptor = interceptor(UqpConfig.fromProperties(Map.of()));
    }

    private UqpProxyInterceptor interceptor(UqpConfig config)
    {
        return new UqpProxyInterceptor(config, authService, discovery, audit, store, authorizer, parser, quota, null);
    }

    @Test
    void refusesEveryRequestItDoesNotGovern()
            throws Exception
    {
        // A trailing slash or any other spelling must not skip governance and get a backend credential
        for (String[] request : List.of(
                new String[] {"POST", "/v1/statement/"},
                new String[] {"POST", "/v1/statement/x"},
                new String[] {"POST", "/v1/statement/."},
                new String[] {"PUT", "/v1/statement"},
                new String[] {"GET", "/v1/statement"},
                new String[] {"GET", "/v1/query/20261201_000000_00001_abcde"},
                new String[] {"POST", "/v1/query"},
                new String[] {"GET", "/ui/"},
                new String[] {"HEAD", "/v1/info"})) {
            HttpServletRequest r = request(request[0], request[1], "SELECT 1", Map.of());
            assertThatThrownBy(() -> interceptor.beforeRoute(r))
                    .as("%s %s", request[0], request[1])
                    .isInstanceOfSatisfying(WebApplicationException.class, e -> {
                        assertThat(e.getResponse().getStatus()).isEqualTo(403);
                        assertThat(body(e)).containsEntry("code", "PATH_DENIED");
                    });
            assertThat(r.getAttribute(UqpForwardJwtSigner.ATTR_VERIFIED_ACCOUNT)).isNull();
        }
        verifyNoInteractions(authService, quota);
    }

    @Test
    void versionProbeIsAnsweredOnBothEntriesWithoutABackend()
            throws Exception
    {
        // LLD 2.1: with routing set to _none and no fallback, a forwarded /v1/info would find no backend (503)
        for (String mode : List.of("analytic", "serving")) {
            UqpProxyInterceptor entry = interceptor(UqpConfig.fromProperties(Map.of("uqp.mode", mode)));
            Response info = local(entry, request("GET", "/v1/info", "", Map.of()));
            @SuppressWarnings("unchecked")
            Map<String, Object> body = (Map<String, Object>) info.getEntity();
            assertThat(body).containsEntry("nodeVersion", Map.of("version", UqpProxyInterceptor.TRINO_VERSION))
                    .containsEntry("environment", "uqp_" + mode)
                    .containsEntry("starting", false)
                    .containsKey("uptime");
        }
        verifyNoInteractions(authService, quota, discovery);
    }

    @Test
    void pagingPassesWithoutAuthentication()
            throws Exception
    {
        String adapterPage = "/v1/statement/executing/20261201_000000_00001_dbag1x0/abc123/1";
        when(discovery.resolveDirectPodUrlByQueryId("20261201_000000_00001_dbag1x0"))
                .thenReturn(Optional.of("http://uqp-db-adapter-analytic-0.svc:8080"));
        InterceptResult adapter = interceptor.beforeRoute(request("GET", adapterPage, "", Map.of()));
        assertThat(adapter.directDestination()).hasValueSatisfying(dest ->
                assertThat(dest.clusterUri()).isEqualTo(URI.create("http://uqp-db-adapter-analytic-0.svc:8080" + adapterPage)));

        // A Trino query is found through query_history; an unknown one is 404, never routed to a default group
        InterceptResult trino = interceptor.beforeRoute(request("DELETE", "/v1/statement/queued/20261201_000000_00002_trino/xyz/1", "", Map.of()));
        assertThat(trino.directDestination()).isEmpty();
        assertThat(trino.abortNotFoundOnMissingQueryId()).isTrue();
        assertThat(trino.headersToRemove()).contains("X-Trino-Routing-Group");
        verifyNoInteractions(authService);
    }

    @Test
    void acceptedTrinoQueryCarriesTheCallerAndIsAuditedWithItsTables()
            throws Exception
    {
        HttpServletRequest r = submit("SELECT * FROM tpch.tiny.nation", Map.of("X-Uqp-Data-Source", List.of("10")));
        InterceptResult result = interceptor.beforeRoute(r);

        assertThat(result.routingGroupOverride()).hasValue("adhoc");
        assertThat(result.headersToRemove()).contains("X-Trino-Routing-Group", "X-Forwarded-For", "X-Uqp-Read-Only");
        assertThat(r.getAttribute(UqpForwardJwtSigner.ATTR_VERIFIED_ACCOUNT)).isEqualTo("alice");
        verify(authorizer).authorizeTables(any(), eq(List.of(new TableAccess("tpch", "tiny", "nation", false))));

        interceptor.onQuerySubmitted(r, destination(), 200, Optional.of("20261201_101010_00001_abcde"), Optional.of(true));
        verify(quota).bindSlot(anyString(), eq("20261201_101010_00001_abcde"));
        Map<String, Object> submitted = audit.records("SUBMITTED").getFirst();
        assertThat(submitted)
                .containsEntry("queryId", "20261201_101010_00001_abcde")
                .containsEntry("account", "alice")
                .containsEntry("level", "standard")
                .containsEntry("cid", "10")
                .containsEntry("tenant", PUBLIC)
                .containsEntry("resourceGroup", "rg_default")
                .containsEntry("forwardGroup", "adhoc")
                .containsEntry("backend", "http://trino:8080")
                .containsKeys("limits", "sqlHash", "source", "method", "path");
        assertThat(submitted.get("tables")).isEqualTo(List.of(Map.of("name", "tpch.tiny.nation", "access", "READ", "grantedBy", List.of("r_analyst"))));
        assertThat(audit.records("TRUSTED_ACCESS")).isEmpty();
    }

    @Test
    void auditGrantsKeepTheExactTableAndOperation()
    {
        TableAccess first = new TableAccess("p", "A.B", "T\"", false);
        TableAccess second = new TableAccess("p", "A", "B.T\"", true);
        var decision = new AuthzDecision(true, List.of(
                new TableGrantResult("p.A.\"B.T\"\"\"", true, true, List.of("writer")),
                new TableGrantResult("p.\"A.B\".\"T\"\"\"", false, true, List.of("reader"))), List.of());
        assertThat(UqpProxyInterceptor.auditTables(List.of(first, second), decision)).containsExactly(
                Map.of("name", "p.\"A.B\".\"T\"\"\"", "access", "READ", "grantedBy", List.of("reader")),
                Map.of("name", "p.A.\"B.T\"\"\"", "access", "WRITE", "grantedBy", List.of("writer")));
    }

    @Test
    void externalMetadataExemptionRequiresAKnownSystemSchema()
    {
        assertThat(UqpProxyInterceptor.isExternalMetadataSchema(EngineType.MYSQL, "information_schema")).isTrue();
        assertThat(UqpProxyInterceptor.isExternalMetadataSchema(EngineType.CLICKHOUSE, "Information_Schema")).isFalse();
        assertThat(UqpProxyInterceptor.isExternalMetadataSchema(EngineType.SPARK, "information_schema")).isFalse();
    }

    @Test
    void everySessionHeaderIsCheckedAndOneMergedHeaderIsForwarded()
            throws Exception
    {
        // A forbidden property in a second header is still refused
        HttpServletRequest twoHeaders = submit("SELECT 1", Map.of("X-Trino-Session", List.of("", "resource_overcommit=true,query_max_run_time=7d")));
        assertThat(queryError(twoHeaders)).containsEntry("errorName", "NOT_SUPPORTED");
        assertThat(errorMessage(twoHeaders)).startsWith("[SESSION_PROPERTY_DENIED]");

        // The client keeps its properties and may lower a limit; it cannot raise one
        HttpServletRequest lower = submit("SELECT 1", Map.of("X-Trino-Session", List.of("query_max_cpu_time=30s", "join_distribution_type=BROADCAST,query_max_memory=10GB")));
        InterceptResult result = interceptor.beforeRoute(lower);
        assertThat(result.headerOverrides()).containsEntry("X-Trino-Session",
                "query_max_cpu_time=30s,join_distribution_type=BROADCAST,query_max_memory=536870912B,query_max_run_time=120s,query_max_scan_physical_bytes=1073741824B");
    }

    @Test
    void sessionHeaderIsRemovedWhenNothingIsLeftToSend()
            throws Exception
    {
        when(store.getSnapshot()).thenReturn(snapshot(Map.of("rg_open", resourceGroupWithoutLimits()), List.of(), Map.of(),
                Map.of(PUBLIC, new TenantMeta(PUBLIC, 10, 10)), Map.of(), Map.of(), QueryCeiling.NONE));
        InterceptResult result = interceptor.beforeRoute(submit("SELECT 1", Map.of("X-Trino-Session", List.of(" , "))));
        assertThat(result.headerOverrides()).doesNotContainKey("X-Trino-Session");
        assertThat(result.headersToRemove()).contains("X-Trino-Session");
    }

    @Test
    void clientTagsAreKeptAndOnlyTheGatewaySetsUqpTags()
            throws Exception
    {
        InterceptResult result = interceptor.beforeRoute(submit("SELECT 1", Map.of("X-Trino-Client-Tags", List.of("team=bi,uqp.rg=rg_vip", "nightly,UQP.TENANT=other"))));
        assertThat(result.headerOverrides()).containsEntry("X-Trino-Client-Tags", "team=bi,nightly,uqp.rg=rg_default,uqp.tenant=public,uqp.wl=ADHOC,uqp.ds=10");
    }

    @Test
    void useIsAnsweredLocallyWhateverItsSpelling()
            throws Exception
    {
        for (String sql : List.of("/* pick */ USE tpch.tiny", "USE\ttpch.tiny", "\n  use tpch.tiny")) {
            Response response = local(submit(sql, Map.of()));
            assertThat(((Map<?, ?>) response.getEntity()).get("updateType")).isEqualTo("USE");
            assertThat(response.getHeaderString("X-Trino-Set-Catalog")).isEqualTo("tpch");
            assertThat(response.getHeaderString("X-Trino-Set-Schema")).isEqualTo("tiny");
        }
        // C<cid> names a Spark or extension-DB datasource in USE too
        Response alias = local(submit("USE c48.uqp_biz", Map.of()));
        assertThat(alias.getHeaderString("X-Trino-Set-Catalog")).isEqualTo("c48");
        assertThat(errorMessage(submit("USE c10.tiny", Map.of()))).contains("tpch", "memory");
        verifyNoInteractions(quota, parser);
    }

    @Test
    void showCatalogsListsAliasesAndHonorsLike()
            throws Exception
    {
        assertThat(local(submit("SHOW CATALOGS", Map.of())).getEntity())
                .extracting(entity -> ((Map<?, ?>) entity).get("data"))
                .isEqualTo(List.of(List.of("c48", "MYSQL"), List.of("memory", "TRINO"), List.of("spark_default", "SPARK"), List.of("tpch", "TRINO")));
        assertThat(local(submit("SHOW CATALOGS LIKE 'c%'", Map.of())).getEntity())
                .extracting(entity -> ((Map<?, ?>) entity).get("data"))
                .isEqualTo(List.of(List.of("c48", "MYSQL")));
        assertThat(local(submit("SHOW CATALOGS LIKE 'absent%'", Map.of())).getEntity())
                .extracting(entity -> ((Map<?, ?>) entity).get("data"))
                .isEqualTo(List.of());
    }

    @Test
    void showCatalogsColumnsAreUnboundedVarchars()
            throws Exception
    {
        // trino-jdbc reads argument 0 of every varchar signature; TestTrinoJdbcCompatibility runs the real driver
        Map<?, ?> body = (Map<?, ?>) local(submit("SHOW CATALOGS", Map.of())).getEntity();
        Map<String, Object> varchar = Map.of(
                "rawType", "varchar",
                "arguments", List.of(Map.of("kind", "LONG", "value", Integer.MAX_VALUE)));
        assertThat(body.get("columns")).isEqualTo(List.of(
                Map.of("name", "Catalog", "type", "varchar", "typeSignature", varchar),
                Map.of("name", "Engine", "type", "varchar", "typeSignature", varchar)));
    }

    @Test
    void trinoJdbcReadsTheGatewaysOwnAnswers()
            throws Exception
    {
        // With the real driver: the version probe and SHOW CATALOGS as the gateway answers them
        ObjectMapper mapper = new ObjectMapper();
        AtomicInteger submissions = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            try {
                String method = exchange.getRequestMethod();
                String path = exchange.getRequestURI().getPath();
                if ("POST".equals(method)) {
                    submissions.incrementAndGet();
                }
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Response answer;
                try {
                    answer = local(request(method, path, body, exchange.getRequestHeaders()));
                }
                catch (AssertionError e) {
                    exchange.sendResponseHeaders(500, -1);
                    return;
                }
                byte[] json = mapper.writeValueAsBytes(answer.getEntity());
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(answer.getStatus(), json.length);
                exchange.getResponseBody().write(json);
            }
            finally {
                exchange.close();
            }
        });
        server.start();
        try {
            Properties properties = new Properties();
            properties.setProperty("user", "alice");
            String url = "jdbc:trino://127.0.0.1:" + server.getAddress().getPort();
            try (Connection connection = DriverManager.getConnection(url, properties)) {
                assertThat(connection.getMetaData().getDatabaseProductVersion()).isEqualTo(UqpProxyInterceptor.TRINO_VERSION);
                // The version came from /v1/info, not from a SELECT version() submission
                assertThat(submissions.get()).isZero();
                try (Statement statement = connection.createStatement();
                        ResultSet rows = statement.executeQuery("SHOW CATALOGS")) {
                    assertThat(rows.getMetaData().getColumnType(1)).isEqualTo(Types.VARCHAR);
                    assertThat(rows.getMetaData().getColumnType(2)).isEqualTo(Types.VARCHAR);
                    List<String> names = new ArrayList<>();
                    List<String> engines = new ArrayList<>();
                    while (rows.next()) {
                        names.add(rows.getString(1));
                        engines.add(rows.getString("Engine"));
                    }
                    assertThat(names).containsExactly("c48", "memory", "spark_default", "tpch");
                    assertThat(engines).containsExactly("MYSQL", "TRINO", "SPARK", "TRINO");
                }
            }
        }
        finally {
            server.stop(0);
        }
    }

    @Test
    void theMostSpecificGuardRuleWinsWhateverTheRowOrder()
    {
        // Round-2 item c: (cid, workload) > (cid, *) > (*, workload) > (*, *), never the first row read
        GuardRuleMeta exact = new GuardRuleMeta("48", "ADHOC", 1, 1L, 1L, 1);
        GuardRuleMeta anyWorkload = new GuardRuleMeta("48", "*", 2, 2L, 2L, 2);
        GuardRuleMeta anyCid = new GuardRuleMeta("*", "ADHOC", 3, 3L, 3L, 3);
        GuardRuleMeta fallback = new GuardRuleMeta("*", "*", 4, 4L, 4L, 4);
        List<GuardRuleMeta> rules = new ArrayList<>(List.of(fallback, anyCid, anyWorkload, exact));
        for (int i = 0; i < rules.size(); i++) {
            Collections.rotate(rules, 1);
            assertThat(UqpProxyInterceptor.guardRule(rules, "48", "adhoc")).isEqualTo(exact);
            assertThat(UqpProxyInterceptor.guardRule(rules, "48", "ETL")).isEqualTo(anyWorkload);
            assertThat(UqpProxyInterceptor.guardRule(rules, "49", "ADHOC")).isEqualTo(anyCid);
            assertThat(UqpProxyInterceptor.guardRule(rules, "49", "ETL")).isEqualTo(fallback);
        }
        // (cid, *) beats (*, workload) when both apply
        List<GuardRuleMeta> withoutExact = new ArrayList<>(List.of(fallback, anyCid, anyWorkload));
        for (int i = 0; i < withoutExact.size(); i++) {
            Collections.rotate(withoutExact, 1);
            assertThat(UqpProxyInterceptor.guardRule(withoutExact, "48", "ADHOC")).isEqualTo(anyWorkload);
        }
        assertThat(UqpProxyInterceptor.guardRule(List.of(anyCid), "49", "ETL").maxRunTimeSec()).isEqualTo(300);
    }

    @Test
    void resultCapsGoOnlyToDatabaseAdapters()
    {
        // Spark has only its run-time limit (HLD 5.2); Trino has its own per-query limits
        AnalyticSnapshot snap = snapshot(Map.of("rg_default", RG_DEFAULT), List.of(new GuardRuleMeta("*", "*", 60, 500L, 600L, 7)), Map.of());
        assertThat(UqpProxyInterceptor.gatewaySessionLimits(snap, MYSQL_48, RG_DEFAULT, DB_GROUP, "ADHOC"))
                .containsEntry("uqp_max_result_rows", "500")
                .containsEntry("uqp_max_result_bytes", "600");
        assertThat(UqpProxyInterceptor.gatewaySessionLimits(snap, SPARK_30, RG_DEFAULT, SPARK_GROUP, "ADHOC"))
                .containsOnlyKeys("query_max_run_time", "uqp_max_concurrency_per_instance");
        assertThat(UqpProxyInterceptor.gatewaySessionLimits(snap, TRINO_10, RG_DEFAULT, null, "ADHOC"))
                .doesNotContainKeys("uqp_max_result_rows", "uqp_max_result_bytes", "uqp_max_concurrency_per_instance");
    }

    @Test
    void trinoCatalogAliasIsRefusedAsASessionCatalog()
            throws Exception
    {
        assertThat(queryError(submit("SELECT 1", Map.of("X-Trino-Catalog", List.of("c10"))))).containsEntry("errorName", "CATALOG_NOT_FOUND");
    }

    @Test
    void nonTrinoTablesNeedASchema()
            throws Exception
    {
        // Without a schema the adapter would run in the connection's own database
        when(parser.analyze(eq("mysql"), anyString(), isNull())).thenReturn(parsed(true, "SELECT", new ParsedTable("", "daily_sales", false)));
        HttpServletRequest noSchema = submit("SELECT * FROM daily_sales", Map.of("X-Uqp-Data-Source", List.of("48")));
        assertThat(errorMessage(noSchema)).startsWith("[PARSE_INCOMPLETE]");
        assertThat(audit.records("REJECTED").getLast()).containsEntry("stage", "PARSE").containsEntry("reason", "PARSE_INCOMPLETE").containsEntry("cid", "48");

        when(parser.analyze(eq("mysql"), anyString(), eq("uqp_biz"))).thenReturn(parsed(true, "SELECT", new ParsedTable("uqp_biz", "daily_sales", false)));
        InterceptResult result = interceptor.beforeRoute(submit("SELECT * FROM daily_sales",
                Map.of("X-Uqp-Data-Source", List.of("48"), "X-Trino-Schema", List.of("uqp_biz"))));
        assertThat(result.directDestination()).isPresent();
        verify(authorizer).authorizeTables(any(), eq(List.of(new TableAccess("c48", "uqp_biz", "daily_sales", false))));
    }

    @Test
    void externalCatalogAliasesCannotSelectAnotherPermissionNamespace()
            throws Exception
    {
        String sql = "SELECT * FROM sales.orders";
        when(parser.analyze("mysql", sql, null)).thenReturn(parsed(true, "SELECT", new ParsedTable("sales", "orders", false)));
        useMysqlAliases("Lake", "lake");
        for (Map<String, List<String>> headers : List.of(
                Map.of("X-Uqp-Data-Source", List.of("48")),
                Map.of("X-Trino-Catalog", List.of("c48")),
                Map.of("X-Trino-Catalog", List.of("orders_a")),
                Map.of("X-Trino-Catalog", List.of("orders_b")),
                Map.of("X-Uqp-Data-Source", List.of("48"), "X-Trino-Catalog", List.of("orders_b")))) {
            assertThatThrownBy(() -> interceptor.beforeRoute(submit(sql, headers)))
                    .isInstanceOfSatisfying(WebApplicationException.class, e -> assertThat(e.getResponse().getStatus()).isEqualTo(503));
            assertThat(audit.records("REJECTED").getLast()).containsEntry("reason", "AMBIGUOUS_PERMISSION_NAME");
        }
        var byCid = Map.of("X-Uqp-Data-Source", List.of("48"));
        String metadata = "SELECT * FROM information_schema.tables";
        when(parser.analyze("mysql", metadata, null)).thenReturn(parsed(true, "SELECT", new ParsedTable("information_schema", "tables", false)));
        when(parser.analyze("mysql", "SELECT 1", null)).thenReturn(parsed(true, "SELECT"));
        assertThat(interceptor.beforeRoute(submit(metadata, byCid)).directDestination()).isPresent();
        assertThat(interceptor.beforeRoute(submit("SELECT 1", byCid)).directDestination()).isPresent();
        verify(authorizer, never()).authorizeTables(any(), anyList());

        useMysqlAliases("Lake", "Lake");
        assertThat(interceptor.beforeRoute(submit(sql, Map.of("X-Trino-Catalog", List.of("orders_b")))).directDestination()).isPresent();
        verify(authorizer).authorizeTables(any(), eq(List.of(new TableAccess("Lake", "sales", "orders", false))));
    }

    @Test
    void wrongDatabaseAdapterRouteIsRejectedBeforeDiscovery()
            throws Exception
    {
        when(parser.analyze("mysql", "SELECT 1", null)).thenReturn(parsed(true, "SELECT"));
        AnalyticSnapshot snap = spy(store.getSnapshot());
        AdapterGroupMeta website = new AdapterGroupMeta("web", "web", "DB", "serving", null, "web", "web", 8080, SelectionStrategy.ROUND_ROBIN);
        for (AdapterGroupMeta wrong : List.of(SPARK_GROUP, website)) {
            doReturn(Map.of(DB_GROUP.name(), wrong)).when(snap).adapterGroupsByName();
            when(store.getSnapshot()).thenReturn(snap);
            assertThat(errorMessage(submit("SELECT 1", Map.of("X-Uqp-Data-Source", List.of("48"))))).startsWith("[TARGET_NOT_CONFIGURED]");
        }
        verify(discovery, never()).selectHealthyInstance(any());
    }

    private void useMysqlAliases(String firstPermission, String secondPermission)
    {
        DataSourceMeta mysql = new DataSourceMeta("48", "orders", EngineType.MYSQL,
                List.of(new CatalogMeta("orders_a", firstPermission), new CatalogMeta("orders_b", secondPermission)),
                DB_GROUP.name(), null, null, true);
        AnalyticSnapshot snapshot = spy(snapshot(Map.of("rg_default", RG_DEFAULT), List.of(), Map.of()));
        doReturn(Map.of("48", mysql)).when(snapshot).dataSourcesByCid();
        doReturn(Map.of("orders_a", mysql, "orders_b", mysql)).when(snapshot).dataSourcesByCatalog();
        when(store.getSnapshot()).thenReturn(snapshot);
    }

    @Test
    void nonTrinoWritesNeedAWriteTargetAndSessionStatementsAreRefused()
            throws Exception
    {
        // A statement that is not read-only but writes no known table fails closed
        when(parser.analyze(eq("mysql"), eq("SET PASSWORD = 'x'"), any())).thenReturn(parsed(false, "SET", new ParsedTable[0]));
        when(parser.analyze(eq("mysql"), eq("LOAD DATA INPATH '/x' INTO TABLE t"), any())).thenReturn(parsed(false, "LOADDATA", new ParsedTable("s", "t", false)));
        Map<String, List<String>> cid48 = Map.of("X-Uqp-Data-Source", List.of("48"), "X-Trino-Schema", List.of("s"));
        assertThat(errorMessage(submit("SET PASSWORD = 'x'", cid48))).startsWith("[UNSUPPORTED_STATEMENT]");
        assertThat(errorMessage(submit("LOAD DATA INPATH '/x' INTO TABLE t", cid48))).startsWith("[PARSE_INCOMPLETE]");
        verify(quota, never()).acquireSlot(anyString(), any(), anyString(), any(), any(), anyInt(), anyString());
    }

    @Test
    void unregisteredAndForeignCatalogsAreRefused()
            throws Exception
    {
        // Only the session datasource's own catalogs are allowed
        assertThat(queryError(submit("SELECT * FROM hive_raw.hr.salaries", Map.of()))).containsEntry("errorName", "CATALOG_NOT_FOUND");
        assertThat(errorMessage(submit("SELECT * FROM spark_default.db.t", Map.of()))).startsWith("[CROSS_DATASOURCE]");
        assertThat(errorMessage(submit("SELECT * FROM c48.db.t", Map.of()))).startsWith("[CROSS_DATASOURCE]");
        verify(authorizer, never()).authorizeTables(any(), anyList());
    }

    @Test
    void schemaProbesNeedNoTablePermissionAndSystemProbesGoToTrino()
            throws Exception
    {
        InterceptResult info = interceptor.beforeRoute(submit("SELECT table_name FROM tpch.information_schema.tables", Map.of()));
        assertThat(info.routingGroupOverride()).hasValue("adhoc");

        // HLD 4.2: JDBC metadata calls from a session on cid 48 are answered by the default Trino datasource
        InterceptResult probe = interceptor.beforeRoute(submit("SELECT * FROM system.jdbc.tables",
                Map.of("X-Trino-Catalog", List.of("c48"), "X-Trino-Schema", List.of("uqp_biz"))));
        assertThat(probe.routingGroupOverride()).hasValue("adhoc");
        assertThat(probe.headerOverrides()).containsEntry("X-Uqp-Data-Source", "10");
        assertThat(probe.headersToRemove()).contains("X-Trino-Catalog", "X-Trino-Schema");
        verify(authorizer, never()).authorizeTables(any(), anyList());
        verify(quota, never()).acquireSlot(anyString(), any(), anyString(), any(), any(), anyInt(), anyString());
        verifyNoInteractions(parser);
    }

    @Test
    void sessionStatementsAreCheckedLikeHeaders()
            throws Exception
    {
        // SET SESSION of a forbidden property is refused up front; RESET SESSION passes through
        assertThat(errorMessage(submit("SET SESSION query_max_run_time = '2h'", Map.of()))).startsWith("[SESSION_PROPERTY_DENIED]");
        assertThat(interceptor.beforeRoute(submit("RESET SESSION query_max_run_time", Map.of())).routingGroupOverride()).hasValue("adhoc");
        // Inline WITH SESSION cannot lift the group's limits
        assertThat(errorMessage(submit("WITH SESSION query_max_memory = '1PB' SELECT 1", Map.of()))).startsWith("[SESSION_PROPERTY_DENIED]");
    }

    @Test
    void rejectionsAreAuditedWithTheirStage()
            throws Exception
    {
        when(authorizer.authorizeTables(any(), anyList())).thenReturn(new AuthzDecision(false, List.of(), List.of("tpch.tiny.secret(READ)")));
        assertThat(queryError(submit("SELECT * FROM tpch.tiny.secret", Map.of()))).containsEntry("errorName", "PERMISSION_DENIED");
        assertThat(audit.records("REJECTED").getLast())
                .containsEntry("stage", "PERMISSION")
                .containsEntry("reason", "TABLE_DENIED")
                .containsEntry("errorName", "PERMISSION_DENIED")
                .containsEntry("account", "alice")
                .containsEntry("sql", "SELECT * FROM tpch.tiny.secret");

        assertThat(errorMessage(submit("x".repeat(512 * 1024 + 1), Map.of()))).startsWith("[SQL_TOO_LONG]");
        assertThat(audit.records("REJECTED").getLast()).containsEntry("reason", "SQL_TOO_LONG");

        // Streaming body > 2 MiB fails before consuming arbitrary memory
        HttpServletRequest huge = submit("x".repeat(512 * 1024 * 4 + 1024), Map.of());
        when(huge.getContentLengthLong()).thenReturn(-1L);
        assertThat(errorMessage(huge)).startsWith("[SQL_TOO_LONG]");

        // Runtime owner_tenant check blocks another tenant from using a dedicated adapter pool
        AdapterGroupMeta dedicatedDb = new AdapterGroupMeta("db-bi-dedicated", "dbbi1", "DB", "analytic", null,
                "uqp-db-adapter-bi", "uqp-db-adapter-bi.uqp.svc.cluster.local", 8080, SelectionStrategy.ROUND_ROBIN, "bi");
        DataSourceMeta biMysql = new DataSourceMeta("49", "bi_mysql", EngineType.MYSQL,
                List.of(), "db-bi-dedicated", null, null, true);
        AnalyticSnapshot dedicatedSnap = new AnalyticSnapshot(
                Map.of("10", TRINO_10, "48", MYSQL_48, "49", biMysql),
                Map.of(),
                Map.of("db-analytic-g1", DB_GROUP, "db-bi-dedicated", dedicatedDb),
                Map.of(),
                Map.of("pool-a", SPARK_GROUP),
                Map.of(),
                Set.of(), Map.of(), Map.of(),
                Map.of("rg_default", RG_DEFAULT),
                List.of(), List.of(),
                Map.of("pool-a", 4), Map.of(), List.of(), List.of("0.0.0.0/0"),
                Map.of(), Map.of(), CEILING, TenantConcurrencyPolicy.EMPTY, TrinoRoutingPolicyMeta.DEFAULT,
                Map.of("public", Set.of("other_group")), Map.of());
        when(store.getSnapshot()).thenReturn(dedicatedSnap);
        when(parser.analyze(eq("mysql"), anyString(), any())).thenReturn(parsed(true, "SELECT", new ParsedTable("s", "t", false)));
        doAnswer(inv -> allow(inv.getArgument(1))).when(authorizer).authorizeTables(any(), anyList());
        assertThatThrownBy(() -> interceptor.beforeRoute(submit("SELECT * FROM t", Map.of("X-Uqp-Data-Source", List.of("49"), "X-Trino-Schema", List.of("s")))))
                .isInstanceOfSatisfying(WebApplicationException.class, e -> {
                    assertThat(e.getResponse().getStatus()).isEqualTo(403);
                    assertThat(body(e)).containsEntry("code", "ADAPTER_POOL_FORBIDDEN");
                });
        // Runtime uqp_tenant_allow check blocks Trino forwarding group not in allow-list
        assertThatThrownBy(() -> interceptor.beforeRoute(submit("SELECT * FROM tpch.tiny.nation", Map.of())))
                .isInstanceOfSatisfying(WebApplicationException.class, e -> {
                    assertThat(e.getResponse().getStatus()).isEqualTo(403);
                    assertThat(body(e)).containsEntry("code", "TENANT_GROUP_FORBIDDEN");
                });
        when(store.getSnapshot()).thenReturn(snapshot(Map.of("rg_default", RG_DEFAULT), List.of(), Map.of()));

        doAnswer(inv -> allow(inv.getArgument(1))).when(authorizer).authorizeTables(any(), anyList());
        doReturn(Optional.empty()).when(discovery).selectHealthyInstance(any());
        when(parser.analyze(eq("mysql"), anyString(), any())).thenReturn(parsed(true, "SELECT", new ParsedTable("s", "t", false)));
        assertThatThrownBy(() -> interceptor.beforeRoute(submit("SELECT * FROM t", Map.of("X-Uqp-Data-Source", List.of("48"), "X-Trino-Schema", List.of("s")))))
                .isInstanceOfSatisfying(WebApplicationException.class, e -> assertThat(e.getResponse().getStatus()).isEqualTo(503));
        assertThat(audit.records("REJECTED").getLast()).containsEntry("stage", "FORWARD").containsEntry("reason", "NO_HEALTHY_ADAPTER").containsEntry("httpStatus", 503);
        // The adapter is picked before a slot is taken, so a missing instance leaves nothing to release
        verify(quota, never()).acquireSlot(anyString(), any(), anyString(), any(), any(), anyInt(), anyString());
    }

    @Test
    void authenticationFailuresAreRecordedOnce()
            throws Exception
    {
        AuthFailureException failure = new AuthFailureException(401, "MISSING_TOKEN", "missing", "10.0.0.5");
        when(authService.authenticateRequest(any())).thenThrow(failure);
        HttpServletRequest r = submit("SELECT 1", Map.of());
        assertThatThrownBy(() -> interceptor.beforeRoute(r))
                .isInstanceOfSatisfying(WebApplicationException.class, e -> assertThat(e.getResponse().getStatus()).isEqualTo(401));
        verify(authService).publishRejected(r, failure);
        assertThat(audit.records()).isEmpty();
    }

    @Test
    void backendRefusalReleasesTheSlotAndIsAudited()
            throws Exception
    {
        HttpServletRequest r = submit("SELECT * FROM tpch.tiny.nation", Map.of());
        interceptor.beforeRoute(r);
        Object pendingId = r.getAttribute("uqp.pendingSlotId");
        assertThat(pendingId).isNotNull();

        interceptor.onQuerySubmitted(r, destination(), 503, Optional.empty(), Optional.empty());
        verify(quota).releaseSlot((String) pendingId, true);
        verify(quota, never()).bindSlot(anyString(), anyString());
        assertThat(audit.records("REJECTED").getLast())
                .containsEntry("stage", "FORWARD")
                .containsEntry("reason", "BACKEND_REJECTED")
                .containsEntry("httpStatus", 503)
                .containsEntry("account", "alice")
                .containsEntry("cid", "10");
    }

    @Test
    void aFinalFirstAnswerReleasesTheSlotInsteadOfBindingIt()
            throws Exception
    {
        // An adapter that returns the whole result in the POST answer leaves no page to release the slot
        HttpServletRequest r = submit("SELECT * FROM tpch.tiny.nation", Map.of());
        interceptor.beforeRoute(r);
        Object pendingId = r.getAttribute("uqp.pendingSlotId");

        interceptor.onQuerySubmitted(r, destination(), 200, Optional.of("20261201_101010_00002_dbag1x0"), Optional.of(false));
        verify(quota).releaseSlot((String) pendingId, true);
        verify(quota, never()).bindSlot(anyString(), anyString());
        assertThat(audit.records("SUBMITTED").getLast()).containsEntry("queryId", "20261201_101010_00002_dbag1x0");

        // An answer whose body could not be read keeps the slot, as one that goes on does
        HttpServletRequest unknown = submit("SELECT * FROM tpch.tiny.nation", Map.of());
        interceptor.beforeRoute(unknown);
        interceptor.onQuerySubmitted(unknown, destination(), 200, Optional.of("20261201_101010_00003_abcde"), Optional.empty());
        verify(quota).bindSlot((String) unknown.getAttribute("uqp.pendingSlotId"), "20261201_101010_00003_abcde");
    }

    @Test
    void aSubmissionThatReachedNoBackendReleasesItsSlotAndIsAudited()
            throws Exception
    {
        // No healthy Trino backend, a connection error or a timeout after beforeRoute
        HttpServletRequest r = submit("SELECT * FROM tpch.tiny.nation", Map.of());
        interceptor.beforeRoute(r);
        Object pendingId = r.getAttribute("uqp.pendingSlotId");

        interceptor.onQuerySubmitFailed(r, Optional.empty(), 503, new IllegalStateException("no healthy backend"));
        verify(quota).releaseSlot((String) pendingId, true);
        assertThat(audit.records("REJECTED").getLast())
                .containsEntry("stage", "FORWARD")
                .containsEntry("reason", "FORWARD_FAILED")
                .containsEntry("httpStatus", 503)
                .containsEntry("account", "alice")
                .containsEntry("tenant", PUBLIC)
                .containsEntry("resourceGroup", "rg_default");
        assertThat(audit.records("SUBMITTED")).isEmpty();

        // A request the interceptor never admitted holds nothing and records nothing
        interceptor.onQuerySubmitFailed(request("POST", "/v1/statement", "", Map.of()), Optional.of(destination()), 502, new IllegalStateException("x"));
        verify(quota).releaseSlot(anyString(), anyBoolean());
        assertThat(audit.records("REJECTED")).hasSize(1);
    }

    @Test
    void onlyAFinalPageReleasesTheSlot()
            throws Exception
    {
        // A 401, 429 or 5xx on a page says nothing about whether the query ended
        interceptor.onPaginationHeadPeek("q1", Optional.empty(), 500);
        interceptor.onPaginationHeadPeek("q1", Optional.empty(), 401);
        interceptor.onPaginationHeadPeek("q1", Optional.empty(), 200);
        // A 404 or 410 also answers a wrong slug or an old token while the query runs on
        interceptor.onPaginationHeadPeek("q3", Optional.empty(), 404);
        interceptor.onPaginationHeadPeek("q4", Optional.empty(), 410);
        verify(quota, never()).releaseSlot(anyString(), anyBoolean());
        verify(quota, never()).renewSlotDebounced(anyString());

        interceptor.onPaginationHeadPeek("q2", Optional.of(false), 200);
        verify(quota).releaseSlot("q2", false);

        interceptor.onPaginationHeadPeek("q5", Optional.of(true), 200);
        verify(quota).renewSlotDebounced("q5");
    }

    @Test
    void aHeartbeatRenewsTheSlotAndAConfirmedCancelReleasesIt()
            throws Exception
    {
        // A client that pauses fetching keeps its query alive with HEAD heartbeats
        interceptor.onQueryHeartbeat("q1");
        verify(quota).renewSlotDebounced("q1");

        // The core reports only whole-query cancels the backend confirmed
        interceptor.onQueryCanceled(request("DELETE", "/v1/statement/executing/q1/slug/1", "", Map.of()), "q1");
        verify(quota).releaseSlot("q1", false);

        // The serving entry holds no slots
        UqpProxyInterceptor serving = interceptor(UqpConfig.fromProperties(Map.of("uqp.mode", "serving")));
        serving.onQueryHeartbeat("q9");
        serving.onQueryCanceled(request("DELETE", "/v1/statement/executing/q9/slug/1", "", Map.of()), "q9");
        verify(quota, never()).renewSlotDebounced("q9");
        verify(quota, never()).releaseSlot("q9", false);
    }

    @Test
    void usageRefusalSaysWhenQuotaReturns()
            throws Exception
    {
        when(quota.acquireSlot(anyString(), any(), anyString(), any(), any(), anyInt(), anyString()))
                .thenReturn(new AcquireResult(false, false, "ACCOUNT_CPU_1D", 1_300_000, 1_200_000, 1));
        assertThatThrownBy(() -> interceptor.beforeRoute(submit("SELECT * FROM tpch.tiny.nation", Map.of())))
                .isInstanceOfSatisfying(WebApplicationException.class, e -> {
                    assertThat(e.getResponse().getStatus()).isEqualTo(429);
                    assertThat(e.getResponse().getHeaderString("Retry-After")).isNull();
                    ZoneOffset offset = ZoneOffset.of("+08:00");
                    assertThat(body(e)).containsEntry("code", "ACCOUNT_CPU_1D")
                            .containsEntry("resetAt", LocalDate.now(offset).plusDays(1).atStartOfDay().atOffset(offset).toString());
                });
        assertThat(audit.records("REJECTED").getLast())
                .containsEntry("stage", "LIMIT")
                .containsEntry("usage", Map.of("dimension", "ACCOUNT_CPU_1D", "current", 1_300_000L, "limit", 1_200_000L));

        when(quota.acquireSlot(anyString(), any(), anyString(), any(), any(), anyInt(), anyString()))
                .thenReturn(new AcquireResult(false, false, "CONCURRENCY_ACCOUNT", 3, 3, 0));
        assertThatThrownBy(() -> interceptor.beforeRoute(submit("SELECT * FROM tpch.tiny.nation", Map.of())))
                .isInstanceOfSatisfying(WebApplicationException.class, e -> {
                    assertThat(e.getResponse().getStatus()).isEqualTo(429);
                    assertThat(e.getResponse().getHeaderString("Retry-After")).isEqualTo("5");
                    assertThat(body(e)).doesNotContainKey("resetAt");
                    assertThat(String.valueOf(body(e).get("message"))).contains("Trino Engine");
                });

        when(quota.acquireSlot(anyString(), any(), anyString(), any(), any(), anyInt(), anyString()))
                .thenReturn(new AcquireResult(false, false, "CONCURRENCY_GROUP", 2, 2, 0));
        when(parser.analyze(eq("spark"), anyString(), any())).thenReturn(parsed(true, "SELECT", new ParsedTable("s", "t", false)));
        assertThatThrownBy(() -> interceptor.beforeRoute(submit("SELECT * FROM t", Map.of("X-Uqp-Data-Source", List.of("30"), "X-Trino-Schema", List.of("s")))))
                .isInstanceOfSatisfying(WebApplicationException.class, e -> {
                    assertThat(e.getResponse().getStatus()).isEqualTo(429);
                    assertThat(String.valueOf(body(e).get("message"))).contains("Spark Engine");
                });

        when(parser.analyze(eq("mysql"), anyString(), any())).thenReturn(parsed(true, "SELECT", new ParsedTable("s", "t", false)));
        assertThatThrownBy(() -> interceptor.beforeRoute(submit("SELECT * FROM t", Map.of("X-Uqp-Data-Source", List.of("48"), "X-Trino-Schema", List.of("s")))))
                .isInstanceOfSatisfying(WebApplicationException.class, e -> {
                    assertThat(e.getResponse().getStatus()).isEqualTo(429);
                    assertThat(String.valueOf(body(e).get("message"))).contains("DB Proxy");
                });
    }

    @Test
    void guardRuleAndPerInstanceCapsReachTheAdapter()
            throws Exception
    {
        // The most specific guard rule: (cid, workload) > (cid, *) > (*, workload) > (*, *)
        List<GuardRuleMeta> rules = List.of(
                new GuardRuleMeta("*", "*", 600, 1L, 1L, 99),
                new GuardRuleMeta("48", "*", 60, 50_000L, 1_000L, 8),
                new GuardRuleMeta("48", "ADHOC", 30, 10_000L, 2_000L, 4));
        when(parser.analyze(eq("mysql"), anyString(), any())).thenReturn(parsed(true, "SELECT", new ParsedTable("s", "t", false)));
        Map<String, List<String>> cid48 = Map.of("X-Uqp-Data-Source", List.of("48"), "X-Trino-Schema", List.of("s"));

        when(store.getSnapshot()).thenReturn(snapshot(Map.of("rg_default", RG_DEFAULT), rules, Map.of()));
        assertThat(interceptor.beforeRoute(submit("SELECT * FROM t", cid48)).headerOverrides()).containsEntry("X-Trino-Session",
                "query_max_run_time=30s,uqp_max_result_rows=10000,uqp_max_result_bytes=2000,uqp_max_concurrency_per_instance=4");

        when(store.getSnapshot()).thenReturn(snapshot(Map.of("rg_default", RG_DEFAULT), rules, Map.of("db-analytic-g1:48", 2, "spark-pool-a:*", 6)));
        assertThat(interceptor.beforeRoute(submit("SELECT * FROM t", cid48)).headerOverrides().get("X-Trino-Session"))
                .endsWith("uqp_max_concurrency_per_instance=2");
        when(parser.analyze(eq("spark"), anyString(), any())).thenReturn(parsed(true, "SELECT", new ParsedTable("s", "t", false)));
        assertThat(interceptor.beforeRoute(submit("SELECT * FROM t", Map.of("X-Uqp-Data-Source", List.of("30"), "X-Trino-Schema", List.of("s"))))
                .headerOverrides()).containsEntry("X-Trino-Session", "query_max_run_time=180s,uqp_max_concurrency_per_instance=6");
    }

    @Test
    void missingResourceGroupOrTargetFailsClosed()
            throws Exception
    {
        // No rule matched and no default group means no limits, so the query is refused
        // A table query, since only those take a slot: the refusal comes before any slot is taken
        when(store.getSnapshot()).thenReturn(snapshot(Map.of("rg_other", resourceGroup("rg_other", false, "adhoc")), List.of(), Map.of()));
        assertThatThrownBy(() -> interceptor.beforeRoute(submit("SELECT * FROM tpch.tiny.nation", Map.of())))
                .isInstanceOfSatisfying(WebApplicationException.class, e -> {
                    assertThat(e.getResponse().getStatus()).isEqualTo(503);
                    assertThat(body(e)).containsEntry("code", "RESOURCE_GROUP_NOT_CONFIGURED");
                });

        when(store.getSnapshot()).thenReturn(snapshot(Map.of("rg_default", resourceGroup("rg_default", true, null)), List.of(), Map.of()));
        assertThat(errorMessage(submit("SELECT * FROM tpch.tiny.nation", Map.of()))).startsWith("[TARGET_NOT_CONFIGURED]");
        verify(quota, never()).acquireSlot(anyString(), any(), anyString(), any(), any(), anyInt(), anyString());
    }

    @Test
    void readOnlyHeaderRejectsWritesAndIsForwardedOnlyWhenSet()
            throws Exception
    {
        assertThat(errorMessage(submit("INSERT INTO memory.s.t SELECT 1", Map.of("X-Uqp-Read-Only", List.of("true"))))).startsWith("[READ_ONLY_MODE]");
        assertThat(interceptor.beforeRoute(submit("SELECT 1", Map.of("X-Uqp-Read-Only", List.of("true")))).headerOverrides())
                .containsEntry("X-Uqp-Read-Only", "true");
    }

    // ---- tenancy (LLD 11.2, 3.3)

    @Test
    void theTenantPicksTheResourceGroupAndItsQuotaAndIsAudited()
            throws Exception
    {
        tenancy(Map.of(new TenantMember(TenantMemberKind.PERSON, "alice"), "bi"), Map.of());
        HttpServletRequest r = submit("SELECT * FROM tpch.tiny.nation", Map.of());
        InterceptResult result = interceptor.beforeRoute(r);

        // Only bi's groups are matched: its default group and that group's forwarding group
        assertThat(result.routingGroupOverride()).hasValue("bi_trino");
        verify(quota).acquireSlot(anyString(), eq(BI_DEFAULT), eq("alice"), eq(new TenantQuota("bi", "trino", 4)), isNull(), anyInt(), eq("cpu"));
        assertThat(result.headerOverrides()).containsEntry("X-Trino-Client-Tags", "uqp.rg=bi_default,uqp.tenant=bi,uqp.wl=ADHOC,uqp.ds=10");

        interceptor.onQuerySubmitted(r, destination(), 200, Optional.of("20261201_101010_00009_abcde"), Optional.of(true));
        assertThat(audit.records("SUBMITTED").getLast()).containsEntry("tenant", "bi").containsEntry("resourceGroup", "bi_default");
    }

    @Test
    void aPersonHrDoesNotKnowFollowsTheirPersonMappingElseThePublicTenant()
            throws Exception
    {
        // LLD 11.2: HR has no deptPath for the person, so their DEPT mapping cannot apply
        tenancy(Map.of(new TenantMember(TenantMemberKind.DEPT, "D0"), "bi", new TenantMember(TenantMemberKind.PERSON, "bob"), "ops"), Map.of());
        when(authorizer.resolveIdentity(anyString(), any(), any())).thenAnswer(inv -> new EnterpriseIdentity(
                inv.getArgument(0), inv.getArgument(1), null, List.of(), null, null, "ADHOC", Set.of(), Map.of()));

        assertThat(interceptor.beforeRoute(submit("SELECT * FROM tpch.tiny.nation", Map.of())).routingGroupOverride()).hasValue("adhoc");
        assertThat(audit.records()).isEmpty();
        caller = new AuthenticatedIdentity("bob", AccountType.PERSON, "ADHOC", "standard", null, "10.0.0.5");
        assertThat(interceptor.beforeRoute(submit("SELECT * FROM tpch.tiny.nation", Map.of())).routingGroupOverride()).hasValue("ops_trino");
    }

    @Test
    void aServiceAccountRunsInItsRegisteredTenant()
            throws Exception
    {
        tenancy(Map.of(), Map.of("svc_etl_orders", new ServiceAccountMeta("svc_etl_orders", "bi", "APP", "o", "D1", List.of("D0"), "ETL", true)));
        caller = new AuthenticatedIdentity("svc_etl_orders", AccountType.SERVICE, "ETL", "standard", "jti-1", "10.0.0.5");
        assertThat(interceptor.beforeRoute(submit("SELECT * FROM tpch.tiny.nation", Map.of())).routingGroupOverride()).hasValue("bi_trino");
    }

    @Test
    void aTenantWithoutADefaultGroupIsRefused()
            throws Exception
    {
        tenancy(Map.of(new TenantMember(TenantMemberKind.PERSON, "alice"), "ghost"), Map.of());
        assertThatThrownBy(() -> interceptor.beforeRoute(submit("SELECT * FROM tpch.tiny.nation", Map.of())))
                .isInstanceOfSatisfying(WebApplicationException.class, e -> {
                    assertThat(e.getResponse().getStatus()).isEqualTo(503);
                    assertThat(body(e)).containsEntry("code", "RESOURCE_GROUP_NOT_CONFIGURED");
                    assertThat((String) body(e).get("message")).contains("租户 ghost");
                });
        assertThat(audit.records("REJECTED").getLast()).containsEntry("tenant", "ghost").containsEntry("stage", "LIMIT");
    }

    @Test
    void aFullTenantQuotaIs429WithRetryAfterAndNamesTheTenantAndEngine()
            throws Exception
    {
        tenancy(Map.of(new TenantMember(TenantMemberKind.PERSON, "alice"), "bi"), Map.of());
        when(quota.acquireSlot(anyString(), any(), anyString(), any(), any(), anyInt(), anyString()))
                .thenReturn(new AcquireResult(false, false, "TENANT_QUOTA_FULL", 4, 4, 0));
        assertThatThrownBy(() -> interceptor.beforeRoute(submit("SELECT * FROM tpch.tiny.nation", Map.of())))
                .isInstanceOfSatisfying(WebApplicationException.class, e -> {
                    assertThat(e.getResponse().getStatus()).isEqualTo(429);
                    assertThat(e.getResponse().getHeaderString("Retry-After")).isEqualTo("5");
                    assertThat(body(e)).containsEntry("code", "TENANT_QUOTA_FULL")
                            .containsEntry("message", "租户 bi 的 Trino 配额已用满（同时在跑 4 个查询，上限 4 个），请稍后重试")
                            .doesNotContainKey("resetAt");
                });
        assertThat(audit.records("REJECTED").getLast())
                .containsEntry("stage", "LIMIT")
                .containsEntry("reason", "TENANT_QUOTA_FULL")
                .containsEntry("tenant", "bi")
                .containsEntry("usage", Map.of("dimension", "TENANT_QUOTA_FULL", "current", 4L, "limit", 4L));

        // A quota of 0 refuses every business-table query on that engine
        when(quota.acquireSlot(anyString(), any(), anyString(), any(), any(), anyInt(), anyString()))
                .thenReturn(new AcquireResult(false, false, "TENANT_QUOTA_FULL", 0, 0, 0));
        when(parser.analyze(eq("spark"), anyString(), any())).thenReturn(parsed(true, "SELECT", new ParsedTable("s", "t", false)));
        assertThatThrownBy(() -> interceptor.beforeRoute(submit("SELECT * FROM t", Map.of("X-Uqp-Data-Source", List.of("30"), "X-Trino-Schema", List.of("s")))))
                .isInstanceOfSatisfying(WebApplicationException.class, e -> {
                    assertThat(e.getResponse().getStatus()).isEqualTo(429);
                    assertThat(e.getResponse().getHeaderString("Retry-After")).isEqualTo("5");
                    assertThat(body(e)).containsEntry("message", "租户 bi 的 Spark 配额是 0，不能在 Spark 上查表，请联系平台管理员");
                });
        verify(quota).acquireSlot(anyString(), eq(BI_DEFAULT), eq("alice"), eq(new TenantQuota("bi", "spark", 0)), eq("pool-a"), eq(8), eq("spark"));
    }

    @Test
    void theTenantQuotaFollowsTheEngine()
    {
        AnalyticSnapshot snap = snapshot(Map.of(), List.of(), Map.of(), Map.of("bi", new TenantMeta("bi", 4, 2)), Map.of(), Map.of(), CEILING);
        Instant now = Instant.now();
        assertThat(UqpProxyInterceptor.tenantQuota(snap, "bi", EngineType.TRINO, "alice", now)).isEqualTo(new TenantQuota("bi", "trino", 4));
        assertThat(UqpProxyInterceptor.tenantQuota(snap, "bi", EngineType.SPARK, "alice", now)).isEqualTo(new TenantQuota("bi", "spark", 2));
        // Extension databases have no tenant quota; a tenant missing from uqp_tenant has 0
        assertThat(UqpProxyInterceptor.tenantQuota(snap, "bi", EngineType.MYSQL, "alice", now)).isNull();
        assertThat(UqpProxyInterceptor.tenantQuota(snap, "ghost", EngineType.TRINO, "alice", now)).isEqualTo(new TenantQuota("ghost", "trino", 0));
    }

    @Test
    void tenantGrantUsesTheAuthenticatedAccountAndExpiresEvenWithoutAnotherConfigReload()
            throws Exception
    {
        tenancy(Map.of(new TenantMember(TenantMemberKind.PERSON, "alice"), "bi"), Map.of());
        Instant expiry = Instant.now().plusSeconds(600);
        Instant sharedExpiry = expiry.minusSeconds(60);
        TenantEngine trino = new TenantEngine("bi", EngineType.TRINO);
        AnalyticSnapshot snap = store.getSnapshot().withTenantConcurrency(new TenantConcurrencyPolicy(
                Map.of(new TenantAccount(trino, "alice"), new ConcurrencyGrant(3, expiry)),
                Map.of(trino, new ConcurrencyGrant(2, sharedExpiry)), Set.of(trino), true));
        when(store.getSnapshot()).thenReturn(snap);
        interceptor.beforeRoute(submit("SELECT * FROM tpch.tiny.nation", Map.of("X-Trino-Client-Tags", List.of("uqp.tenant=ops,uqp.account=other"))));
        verify(quota).acquireSlot(anyString(), eq(BI_DEFAULT), eq("alice"),
                eq(new TenantQuota("bi", "trino", 4, 3, expiry.toEpochMilli(), true, 2, sharedExpiry.toEpochMilli())), isNull(), anyInt(), eq("cpu"));
        assertThat(UqpProxyInterceptor.tenantQuota(snap, "bi", EngineType.TRINO, "bob", sharedExpiry.minusSeconds(1)))
                .isEqualTo(new TenantQuota("bi", "trino", 4, 0, 0, true, 2, sharedExpiry.toEpochMilli()));
        assertThat(UqpProxyInterceptor.tenantQuota(snap, "bi", EngineType.TRINO, "alice", sharedExpiry))
                .isEqualTo(new TenantQuota("bi", "trino", 4, 3, expiry.toEpochMilli(), true));
        assertThat(UqpProxyInterceptor.tenantQuota(snap, "bi", EngineType.TRINO, "alice", expiry)).isEqualTo(new TenantQuota("bi", "trino", 4, 0, 0, true));
        assertThat(UqpProxyInterceptor.tenantQuota(snap, "bi", EngineType.TRINO, "bob", expiry.minusSeconds(1))).isEqualTo(new TenantQuota("bi", "trino", 4, 0, 0, true));
        assertThat(UqpProxyInterceptor.tenantQuota(snap, "bi", EngineType.SPARK, "alice", sharedExpiry.minusSeconds(1))).isEqualTo(new TenantQuota("bi", "spark", 0));
        assertThat(UqpProxyInterceptor.tenantQuota(snap, "ops", EngineType.TRINO, "alice", sharedExpiry.minusSeconds(1))).isEqualTo(new TenantQuota("ops", "trino", 5));

        when(quota.acquireSlot(anyString(), any(), eq("alice"), any(), isNull(), anyInt(), eq("cpu")))
                .thenReturn(new AcquireResult(false, false, RedisQuotaManager.TENANT_QUOTA_FULL, 9, 9, 0, 6L),
                        new AcquireResult(false, false, RedisQuotaManager.TENANT_QUOTA_FULL, 6, 4, 0, 4L));
        assertThatThrownBy(() -> interceptor.beforeRoute(submit("SELECT * FROM tpch.tiny.nation", Map.of())))
                .isInstanceOfSatisfying(WebApplicationException.class, e -> assertThat(body(e))
                        .containsEntry("sharedLimit", 6L).containsEntry("accountExtraLimit", 3L)
                        .containsEntry("message", "租户 bi 的 Trino 并发名额已用满（当前占用 9 个，共享上限 6 个，你的额外名额 3 个），请稍后重试"));
        assertThatThrownBy(() -> interceptor.beforeRoute(submit("SELECT * FROM tpch.tiny.nation", Map.of())))
                .isInstanceOfSatisfying(WebApplicationException.class, e -> assertThat(body(e))
                        .containsEntry("sharedLimit", 4L).containsEntry("accountExtraLimit", 0L)
                        .containsEntry("message", "租户 bi 的 Trino 并发名额已用满（当前占用 6 个，共享上限 4 个），请稍后重试"));

        AnalyticSnapshot unknown = snap.withTenantConcurrency(new TenantConcurrencyPolicy(
                snap.tenantConcurrency().grants(), snap.tenantConcurrency().sharedGrants(), Set.of(trino), false));
        assertThat(UqpProxyInterceptor.tenantQuota(unknown, "bi", EngineType.TRINO, "alice", sharedExpiry.minusSeconds(1)))
                .isEqualTo(new TenantQuota("bi", "trino", 4, 0, 0, true));
        assertThat(UqpProxyInterceptor.tenantQuota(unknown, "ops", EngineType.SPARK, "bob", expiry.minusSeconds(1)).requireSlot()).isTrue();
    }

    @Test
    void aProtectedQuotaThatCannotBeCheckedReturns503()
    {
        TenantEngine scope = new TenantEngine(PUBLIC, EngineType.TRINO);
        AnalyticSnapshot snap = store.getSnapshot().withTenantConcurrency(new TenantConcurrencyPolicy(Map.of(), Set.of(scope), true));
        when(store.getSnapshot()).thenReturn(snap);
        when(quota.acquireSlot(anyString(), any(), anyString(), any(), isNull(), anyInt(), eq("cpu")))
                .thenReturn(new AcquireResult(false, false, RedisQuotaManager.TENANT_QUOTA_UNAVAILABLE, 0, 0, 0));
        assertThatThrownBy(() -> interceptor.beforeRoute(submit("SELECT * FROM tpch.tiny.nation", Map.of())))
                .isInstanceOfSatisfying(WebApplicationException.class, e -> {
                    assertThat(e.getResponse().getStatus()).isEqualTo(503);
                    assertThat(body(e)).containsEntry("code", RedisQuotaManager.TENANT_QUOTA_UNAVAILABLE).doesNotContainKey("usage");
                });
    }

    @Test
    void unconfirmedExtensionDatabaseQuotaReturnsServiceUnavailable()
            throws Exception
    {
        when(parser.analyze(eq("mysql"), anyString(), any())).thenReturn(parsed(true, "SELECT", new ParsedTable("s", "t", false)));
        when(quota.acquireSlot(anyString(), eq(RG_DEFAULT), eq("alice"), isNull(), isNull(), anyInt(), eq("none")))
                .thenReturn(new AcquireResult(false, false, RedisQuotaManager.QUOTA_UNAVAILABLE, 0, 0, 0));
        HttpServletRequest request = submit("SELECT * FROM t", Map.of("X-Uqp-Data-Source", List.of("48"), "X-Trino-Schema", List.of("s")));
        assertThatThrownBy(() -> interceptor.beforeRoute(request))
                .isInstanceOfSatisfying(WebApplicationException.class, e -> {
                    assertThat(e.getResponse().getStatus()).isEqualTo(503);
                    assertThat(body(e)).containsEntry("code", RedisQuotaManager.QUOTA_UNAVAILABLE).doesNotContainKey("usage");
                });
        assertThat(request.getAttribute("uqp.pendingSlotId")).isNull();
    }

    @Test
    void anExtensionDatabaseQueryTakesNoTenantQuota()
            throws Exception
    {
        when(parser.analyze(eq("mysql"), anyString(), any())).thenReturn(parsed(true, "SELECT", new ParsedTable("s", "t", false)));
        interceptor.beforeRoute(submit("SELECT * FROM t", Map.of("X-Uqp-Data-Source", List.of("48"), "X-Trino-Schema", List.of("s"))));
        verify(quota).acquireSlot(anyString(), eq(RG_DEFAULT), eq("alice"), isNull(), isNull(), eq(0), eq("none"));
    }

    @Test
    void statementsThatReadNoBusinessTableTakeNoSlot()
            throws Exception
    {
        // LLD 3.3: SHOW, DESCRIBE, schema probes and statements that read no table run without a slot or a quota
        HttpServletRequest selectOne = submit("SELECT 1", Map.of());
        assertThat(interceptor.beforeRoute(selectOne).routingGroupOverride()).hasValue("adhoc");
        assertThat(selectOne.getAttribute("uqp.pendingSlotId")).isNull();
        interceptor.beforeRoute(submit("EXPLAIN SELECT 1", Map.of()));
        interceptor.beforeRoute(submit("SHOW TABLES FROM tpch.tiny", Map.of()));

        Map<String, List<String>> spark = Map.of("X-Uqp-Data-Source", List.of("30"), "X-Trino-Schema", List.of("s"));
        when(parser.analyze(eq("spark"), eq("SELECT 1"), any())).thenReturn(parsed(true, "SELECT"));
        when(parser.analyze(eq("spark"), eq("DESCRIBE s.t"), any())).thenReturn(parsed(true, "DESCRIBE", new ParsedTable("s", "t", false)));
        when(parser.analyze(eq("mysql"), eq("SHOW TABLES"), any())).thenReturn(parsed(true, "SHOW"));
        assertThat(interceptor.beforeRoute(submit("SELECT 1", spark)).directDestination()).isPresent();
        assertThat(interceptor.beforeRoute(submit("DESCRIBE s.t", spark)).directDestination()).isPresent();
        assertThat(interceptor.beforeRoute(submit("SHOW TABLES", Map.of("X-Uqp-Data-Source", List.of("48"), "X-Trino-Schema", List.of("s")))).directDestination()).isPresent();
        verify(quota, never()).acquireSlot(anyString(), any(), anyString(), any(), any(), anyInt(), anyString());

        // A business table does take one
        HttpServletRequest table = submit("SELECT * FROM tpch.tiny.nation", Map.of());
        interceptor.beforeRoute(table);
        assertThat(table.getAttribute("uqp.pendingSlotId")).isNotNull();
    }

    @Test
    void aSparkOnlyTenantsSchemaProbeGoesToItsForwardingGroupWithoutAQuota()
            throws Exception
    {
        // LLD 11.1: a Spark-only tenant still names a Trino forwarding group (Trino quota 0); JDBC metadata calls go there
        tenancy(Map.of(new TenantMember(TenantMemberKind.PERSON, "alice"), "lab"), Map.of());
        InterceptResult probe = interceptor.beforeRoute(submit("SELECT * FROM system.jdbc.tables",
                Map.of("X-Trino-Catalog", List.of("spark_default"), "X-Trino-Schema", List.of("s"))));
        assertThat(probe.routingGroupOverride()).hasValue("lab_trino");
        verify(quota, never()).acquireSlot(anyString(), any(), anyString(), any(), any(), anyInt(), anyString());
    }

    @Test
    void theRunTimeIsTheSmallerOfTheGroupsValueAndTheCeiling()
    {
        // LLD 2.5: min(group value, ceiling), or the ceiling when the group leaves it empty
        assertThat(UqpProxyInterceptor.runTime(120, 86_400)).isEqualTo(120);
        assertThat(UqpProxyInterceptor.runTime(100_000, 86_400)).isEqualTo(86_400);
        assertThat(UqpProxyInterceptor.runTime(null, 86_400)).isEqualTo(86_400);
        assertThat(UqpProxyInterceptor.runTime(120, null)).isEqualTo(120);
        assertThat(UqpProxyInterceptor.runTime(null, null)).isNull();

        ResourceGroupMeta withValues = resourceGroup("rg_default", PUBLIC, true, "adhoc", 7_200, 20_000);
        ResourceGroupMeta empty = resourceGroup("rg_default", PUBLIC, true, "adhoc", null, null);
        AnalyticSnapshot tight = snapshot(Map.of(), List.of(), Map.of(), Map.of(), Map.of(), Map.of(), new QueryCeiling(3_600, 10_800));
        assertThat(UqpProxyInterceptor.gatewaySessionLimits(tight, TRINO_10, withValues, null, "ADHOC")).containsEntry("query_max_run_time", "3600s");
        assertThat(UqpProxyInterceptor.gatewaySessionLimits(tight, TRINO_10, empty, null, "ADHOC")).containsEntry("query_max_run_time", "3600s");
        assertThat(UqpProxyInterceptor.gatewaySessionLimits(tight, SPARK_30, withValues, SPARK_GROUP, "ADHOC")).containsEntry("query_max_run_time", "10800s");
        assertThat(UqpProxyInterceptor.gatewaySessionLimits(tight, SPARK_30, empty, SPARK_GROUP, "ADHOC")).containsEntry("query_max_run_time", "10800s");
        AnalyticSnapshot loose = snapshot(Map.of(), List.of(), Map.of(), Map.of(), Map.of(), Map.of(), new QueryCeiling(86_400, 30_000));
        assertThat(UqpProxyInterceptor.gatewaySessionLimits(loose, TRINO_10, withValues, null, "ADHOC")).containsEntry("query_max_run_time", "7200s");
        assertThat(UqpProxyInterceptor.gatewaySessionLimits(loose, SPARK_30, withValues, SPARK_GROUP, "ADHOC")).containsEntry("query_max_run_time", "20000s");
        // Without a ceiling row: the group's value; Trino sends none, Spark keeps its 3-hour default
        AnalyticSnapshot none = snapshot(Map.of(), List.of(), Map.of(), Map.of(), Map.of(), Map.of(), QueryCeiling.NONE);
        assertThat(UqpProxyInterceptor.gatewaySessionLimits(none, TRINO_10, empty, null, "ADHOC")).doesNotContainKey("query_max_run_time");
        assertThat(UqpProxyInterceptor.gatewaySessionLimits(none, SPARK_30, empty, SPARK_GROUP, "ADHOC")).containsEntry("query_max_run_time", "10800s");
        // The guard rule, not the ceiling, sets an extension database's run time, even when the ceiling is shorter
        assertThat(UqpProxyInterceptor.gatewaySessionLimits(tight, MYSQL_48, withValues, DB_GROUP, "ADHOC")).containsEntry("query_max_run_time", "300s");
        AnalyticSnapshot oneMinute = snapshot(Map.of(), List.of(), Map.of(), Map.of(), Map.of(), Map.of(), new QueryCeiling(60, 60));
        assertThat(UqpProxyInterceptor.gatewaySessionLimits(oneMinute, MYSQL_48, withValues, DB_GROUP, "ADHOC")).containsEntry("query_max_run_time", "300s");

        // Tenant-level query ceiling overrides global ceiling (supports stricter or VIP-relaxed + partial inheritance)
        AnalyticSnapshot withTenantCeiling = new AnalyticSnapshot(
                Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Set.of(), Map.of(), Map.of(),
                Map.of(), List.of(), List.of(), Map.of(), Map.of(),
                List.of(
                        new GuardRuleMeta("*", "48", "ADHOC", 60, 10_000L, 1_000L, 4),
                        new GuardRuleMeta("bi", "*", "*", 180, 200_000L, 2_000L, 8)),
                List.of(), Map.of(), Map.of(),
                new QueryCeiling(3_600, 10_800),
                TenantConcurrencyPolicy.EMPTY,
                TrinoRoutingPolicyMeta.DEFAULT,
                Map.of(),
                Map.of(),
                Map.of("bi", new QueryCeiling(14_400, null)));
        ResourceGroupMeta biGroup = resourceGroup("bi_default", "bi", true, "adhoc", null, null);
        // BI gets tenant Trino override (14400s) and inherits global Spark ceiling (10800s)
        assertThat(UqpProxyInterceptor.gatewaySessionLimits(withTenantCeiling, TRINO_10, biGroup, null, "ADHOC")).containsEntry("query_max_run_time", "14400s");
        assertThat(UqpProxyInterceptor.gatewaySessionLimits(withTenantCeiling, SPARK_30, biGroup, SPARK_GROUP, "ADHOC")).containsEntry("query_max_run_time", "10800s");
        // BI guard rule (* wildcard under tenant bi) beats global (*, 48, ADHOC), whereas public falls back to global (*, 48, ADHOC)
        assertThat(UqpProxyInterceptor.gatewaySessionLimits(withTenantCeiling, MYSQL_48, biGroup, DB_GROUP, "ADHOC")).containsEntry("query_max_run_time", "180s");
        assertThat(UqpProxyInterceptor.gatewaySessionLimits(withTenantCeiling, MYSQL_48, empty, DB_GROUP, "ADHOC")).containsEntry("query_max_run_time", "60s");
    }

    @Test
    void trinoSubmitAppliesNativeRoutingSelectorWithGuardrails()
            throws Exception
    {
        Map<String, ResourceGroupMeta> groups = Map.of(
                "bi_default", BI_DEFAULT,
                "bi_heavy", resourceGroup("bi_heavy", "bi", false, "bi_trino_heavy", 300, 180),
                "risk_default", resourceGroup("risk_default", "risk", true, "risk_dedicated", 120, 180));
        Map<String, TenantMeta> tenants = Map.of(
                PUBLIC, new TenantMeta(PUBLIC, 10, 10),
                "bi", new TenantMeta("bi", 4, 0),
                "risk", new TenantMeta("risk", 4, 0));
        when(store.getSnapshot()).thenReturn(snapshot(
                groups,
                List.of(),
                Map.of(),
                tenants,
                Map.of(new TenantMember(TenantMemberKind.PERSON, "alice"), "bi"),
                Map.of(),
                CEILING));

        UqpConfig activeConfig = UqpConfig.fromProperties(Map.of("uqp.trino.routing-selector.mode", "active"));
        RoutingGroupSelector selector = req -> new RoutingSelectorResponse(
                "bi_trino_heavy",
                Map.of(
                        "X-Trino-Session", "query_max_run_time=60s",
                        "X-Trino-Client-Tags", "tier=heavy",
                        "X-Trino-User", "evil"));
        UqpProxyInterceptor governed = new UqpProxyInterceptor(
                activeConfig, authService, discovery, audit, store, authorizer, parser, quota, null,
                new TrinoRoutingPolicyAdapter(activeConfig, selector));

        HttpServletRequest okReq = submit("SELECT * FROM tpch.tiny.orders", Map.of(
                "Authorization", List.of("Bearer person-tok"),
                "X-Trino-Session", List.of("query_max_cpu_time=15s")));
        InterceptResult okResult = governed.beforeRoute(okReq);

        assertThat(okResult.routingGroupOverride()).contains("bi_trino_heavy");
        assertThat(okResult.headerOverrides().get("X-Trino-Session"))
                .contains("query_max_run_time=60s")
                .contains("query_max_cpu_time=15s");
        assertThat(okResult.headerOverrides().get("X-Trino-Client-Tags"))
                .contains("uqp.rg=bi_default")
                .contains("uqp.tenant=bi")
                .contains("tier=heavy");
        governed.onQuerySubmitted(okReq, destination(), 200, Optional.of("q_trino_sel_1"), Optional.of(false));
        Map<String, Object> submittedOk = audit.records("SUBMITTED").getLast();
        assertThat(submittedOk).containsEntry("queryId", "q_trino_sel_1").containsEntry("forwardGroup", "bi_trino_heavy");
        @SuppressWarnings("unchecked")
        Map<String, Object> rsOk = (Map<String, Object>) submittedOk.get("routingSelector");
        assertThat(rsOk).containsEntry("outcome", "APPLIED").containsEntry("selectedGroup", "bi_trino_heavy");

        // Cross-tenant routing group proposed by the selector must be blocked and fall back to static group
        UqpProxyInterceptor crossTenantBlocked = new UqpProxyInterceptor(
                activeConfig, authService, discovery, audit, store, authorizer, parser, quota, null,
                new TrinoRoutingPolicyAdapter(activeConfig, req -> new RoutingSelectorResponse("risk_dedicated")));
        HttpServletRequest blockedReq = submit("SELECT * FROM tpch.tiny.orders", Map.of());
        InterceptResult fallbackResult = crossTenantBlocked.beforeRoute(blockedReq);

        assertThat(fallbackResult.routingGroupOverride()).contains("bi_trino");
        crossTenantBlocked.onQuerySubmitted(blockedReq, destination(), 200, Optional.of("q_trino_sel_2"), Optional.of(false));
        Map<String, Object> submittedBlocked = audit.records("SUBMITTED").getLast();
        assertThat(submittedBlocked).containsEntry("queryId", "q_trino_sel_2").containsEntry("forwardGroup", "bi_trino");
        @SuppressWarnings("unchecked")
        Map<String, Object> rsBlocked = (Map<String, Object>) submittedBlocked.get("routingSelector");
        assertThat(rsBlocked).containsEntry("outcome", "GUARDRAIL_REJECTED").containsEntry("reason", "ROUTING_GROUP_NOT_ALLOWED");
    }

    @Test
    void sparkAndMysqlSubmitsNeverInvokeTrinoRoutingSelector()
            throws Exception
    {
        AtomicInteger selectorCalls = new AtomicInteger();
        UqpConfig activeConfig = UqpConfig.fromProperties(Map.of("uqp.trino.routing-selector.mode", "active"));
        UqpProxyInterceptor governed = new UqpProxyInterceptor(
                activeConfig, authService, discovery, audit, store, authorizer, parser, quota, null,
                new TrinoRoutingPolicyAdapter(activeConfig, req -> {
                    selectorCalls.incrementAndGet();
                    return new RoutingSelectorResponse("adhoc");
                }));

        when(parser.analyze(eq("mysql"), anyString(), any())).thenReturn(parsed(true, "SELECT", new ParsedTable("sales", "orders", false)));
        when(parser.analyze(eq("spark"), anyString(), any())).thenReturn(parsed(true, "SELECT", new ParsedTable("dw", "events", false)));

        InterceptResult mysqlResult = governed.beforeRoute(submit("SELECT 1 FROM sales.orders", Map.of("X-Trino-Catalog", List.of("c48"))));
        InterceptResult sparkResult = governed.beforeRoute(submit("SELECT 1 FROM dw.events", Map.of("X-Trino-Catalog", List.of("c30"))));

        assertThat(mysqlResult.directDestination()).isPresent();
        assertThat(sparkResult.directDestination()).isPresent();
        assertThat(selectorCalls.get()).isZero();
    }

    @Test
    void showAndDescribeBypassTableAuthzWhileExplicitDatasourceStillValidatesSessionCatalog()
            throws Exception
    {
        // SHOW / DESCRIBE metadata browsing does not invoke table authorization or take a slot
        when(authorizer.authorizeTables(any(), anyList())).thenReturn(new AuthzDecision(false, List.of(), List.of("tpch.tiny.nation(READ)")));
        assertThat(interceptor.beforeRoute(submit("DESCRIBE tpch.tiny.nation", Map.of())).routingGroupOverride()).hasValue("adhoc");
        assertThat(interceptor.beforeRoute(submit("SHOW CREATE TABLE tpch.tiny.nation", Map.of())).routingGroupOverride()).hasValue("adhoc");
        assertThat(interceptor.beforeRoute(submit("SHOW COLUMNS FROM tpch.tiny.nation", Map.of())).routingGroupOverride()).hasValue("adhoc");
        assertThat(interceptor.beforeRoute(submit("SHOW FUNCTIONS", Map.of())).routingGroupOverride()).hasValue("adhoc");
        verify(authorizer, never()).authorizeTables(any(), anyList());

        // Non-Trino DESCRIBE / SHOW also bypasses table authz
        when(parser.analyze(eq("mysql"), eq("DESCRIBE sales.orders"), any())).thenReturn(parsed(true, "DESCRIBE"));
        assertThat(interceptor.beforeRoute(submit("DESCRIBE sales.orders", Map.of("X-Uqp-Data-Source", List.of("48")))).directDestination()).isPresent();
        verify(authorizer, never()).authorizeTables(any(), anyList());

        // Explicit X-Uqp-Data-Source for Trino still validates X-Trino-Catalog ownership
        assertThat(errorMessage(submit("SELECT 1", Map.of("X-Uqp-Data-Source", List.of("10"), "X-Trino-Catalog", List.of("c48")))))
                .startsWith("[CROSS_DATASOURCE]");
        assertThat(queryError(submit("SELECT 1", Map.of("X-Uqp-Data-Source", List.of("10"), "X-Trino-Catalog", List.of("unregistered_cat")))))
                .containsEntry("errorName", "CATALOG_NOT_FOUND");
    }

    @Test
    void duplicateConflictingHeadersAreRejectedAndTenantGuardCapIsNeverLoosened()
            throws Exception
    {
        assertThat(errorMessage(submit("SELECT 1", Map.of("X-Trino-Catalog", List.of("tpch", "memory")))))
                .startsWith("[DUPLICATE_HEADER]");
        assertThat(errorMessage(submit("SELECT 1", Map.of("X-Trino-Schema", List.of("tiny", "sf1")))))
                .startsWith("[DUPLICATE_HEADER]");
        assertThat(errorMessage(submit("SELECT 1", Map.of("X-Uqp-Data-Source", List.of("10", "48")))))
                .startsWith("[DUPLICATE_HEADER]");

        // Identical duplicate headers are accepted and normalized to a single override value
        InterceptResult dup = interceptor.beforeRoute(submit("SELECT 1", Map.of("X-Trino-Catalog", List.of("tpch", "tpch"))));
        assertThat(dup.headerOverrides()).containsEntry("X-Trino-Catalog", "tpch");

        // Tenant-specific guard rule maxConcurrencyPerInstance (2) must not be loosened by a higher adapter cap (8)
        List<GuardRuleMeta> tenantRules = List.of(
                new GuardRuleMeta("*", "48", "ADHOC", 60, 10_000L, 1_000L, 10),
                new GuardRuleMeta("bi", "48", "ADHOC", 60, 10_000L, 1_000L, 2));
        AnalyticSnapshot snap = snapshot(Map.of("bi_default", BI_DEFAULT), tenantRules, Map.of("db-analytic-g1:48", 8));
        assertThat(UqpProxyInterceptor.gatewaySessionLimits(snap, MYSQL_48, BI_DEFAULT, DB_GROUP, "ADHOC"))
                .containsEntry("uqp_max_concurrency_per_instance", "2");
        // Lower adapter cap (1) still tightens the tenant rule (2)
        AnalyticSnapshot tighterCap = snapshot(Map.of("bi_default", BI_DEFAULT), tenantRules, Map.of("db-analytic-g1:48", 1));
        assertThat(UqpProxyInterceptor.gatewaySessionLimits(tighterCap, MYSQL_48, BI_DEFAULT, DB_GROUP, "ADHOC"))
                .containsEntry("uqp_max_concurrency_per_instance", "1");
    }

    @Test
    void expensiveTablelessQueriesAndZeroQuotaTenantsTakeSlots()
            throws Exception
    {
        for (String sql : List.of(
                "SELECT * FROM UNNEST(ARRAY[1, 2, 3])",
                "WITH RECURSIVE t(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM t WHERE n < 5) SELECT * FROM t",
                "SELECT repeat('a', 100)")) {
            HttpServletRequest req = submit(sql, Map.of());
            interceptor.beforeRoute(req);
            assertThat(req.getAttribute("uqp.pendingSlotId")).as(sql).isNotNull();
        }

        // Zero-quota tenant on Trino (lab: trinoQuota=0) cannot bypass quota with table-less SELECT 1
        tenancy(Map.of(new TenantMember(TenantMemberKind.PERSON, "alice"), "lab"), Map.of());
        when(quota.acquireSlot(anyString(), any(), anyString(), any(), any(), anyInt(), anyString()))
                .thenReturn(new AcquireResult(false, false, RedisQuotaManager.TENANT_QUOTA_FULL, 0, 0, 0));
        assertThatThrownBy(() -> interceptor.beforeRoute(submit("SELECT 1", Map.of())))
                .isInstanceOfSatisfying(WebApplicationException.class, e -> {
                    assertThat(e.getResponse().getStatus()).isEqualTo(429);
                    assertThat(body(e)).containsEntry("code", RedisQuotaManager.TENANT_QUOTA_FULL);
                });
    }

    @Test
    void dedicatedAnalyticGatewayAdmitsOwnerTenantAndRejectsOtherTenants()
            throws Exception
    {
        tenancy(Map.of(
                new TenantMember(TenantMemberKind.PERSON, "alice"), "bi",
                new TenantMember(TenantMemberKind.PERSON, "bob"), "ops"), Map.of());
        UqpProxyInterceptor dedicatedBi = interceptor(UqpConfig.fromProperties(Map.of("uqp.owner-tenant", "bi")));

        // Owner tenant (bi) is admitted for queries, SHOW CATALOGS and USE
        assertThat(dedicatedBi.beforeRoute(submit("SELECT * FROM tpch.tiny.nation", Map.of())).routingGroupOverride()).hasValue("bi_trino");
        assertThat(local(dedicatedBi, submit("SHOW CATALOGS", Map.of())).getStatus()).isEqualTo(200);
        assertThat(local(dedicatedBi, submit("USE tpch.tiny", Map.of())).getStatus()).isEqualTo(200);

        // Other tenant (ops) is rejected with 403 TENANT_GATEWAY_MISMATCH and audited
        caller = new AuthenticatedIdentity("bob", AccountType.PERSON, "ADHOC", "standard", null, "10.0.0.5");
        assertThatThrownBy(() -> dedicatedBi.beforeRoute(submit("SELECT * FROM tpch.tiny.nation", Map.of())))
                .isInstanceOfSatisfying(WebApplicationException.class, e -> {
                    assertThat(e.getResponse().getStatus()).isEqualTo(403);
                    assertThat(body(e))
                            .containsEntry("code", "TENANT_GATEWAY_MISMATCH")
                            .containsEntry("ownerTenant", "bi")
                            .containsEntry("tenant", "ops");
                });
        assertThat(audit.records("REJECTED").getLast())
                .containsEntry("stage", "AUTH")
                .containsEntry("reason", "TENANT_GATEWAY_MISMATCH")
                .containsEntry("httpStatus", 403)
                .containsEntry("tenant", "ops");

        // SHOW CATALOGS and USE also enforce dedicated gateway isolation for non-owner tenants
        caller = new AuthenticatedIdentity("carol", AccountType.PERSON, "ADHOC", "standard", null, "10.0.0.5");
        assertThatThrownBy(() -> dedicatedBi.beforeRoute(submit("SHOW CATALOGS", Map.of())))
                .isInstanceOfSatisfying(WebApplicationException.class, e -> {
                    assertThat(e.getResponse().getStatus()).isEqualTo(403);
                    assertThat(body(e))
                            .containsEntry("code", "TENANT_GATEWAY_MISMATCH")
                            .containsEntry("ownerTenant", "bi")
                            .containsEntry("tenant", PUBLIC);
                });
        assertThat(audit.records("REJECTED").getLast())
                .containsEntry("stage", "AUTH")
                .containsEntry("reason", "TENANT_GATEWAY_MISMATCH")
                .containsEntry("tenant", PUBLIC);
        assertThatThrownBy(() -> dedicatedBi.beforeRoute(submit("USE tpch.tiny", Map.of())))
                .isInstanceOfSatisfying(WebApplicationException.class, e -> {
                    assertThat(e.getResponse().getStatus()).isEqualTo(403);
                    assertThat(body(e)).containsEntry("code", "TENANT_GATEWAY_MISMATCH");
                });
    }

    @Test
    void sharedAnalyticGatewayRedirectsTenantsWithDedicatedGatewayAndAdmitsOthers()
            throws Exception
    {
        Map<String, ResourceGroupMeta> groups = Map.of(
                "rg_default", RG_DEFAULT,
                "bi_default", BI_DEFAULT,
                "ops_default", resourceGroup("ops_default", "ops", true, "ops_trino", 120, 180));
        Map<String, TenantMeta> tenants = Map.of(
                PUBLIC, new TenantMeta(PUBLIC, 10, 10),
                "bi", new TenantMeta("bi", 4, 0),
                "ops", new TenantMeta("ops", 5, 5));
        Map<TenantMember, String> members = Map.of(
                new TenantMember(TenantMemberKind.PERSON, "alice"), "bi",
                new TenantMember(TenantMemberKind.PERSON, "bob"), "ops");
        String biEndpoint = "https://trino-bi.uqp.local:8443";
        AnalyticSnapshot base = snapshot(groups, List.of(), Map.of(), tenants, members, Map.of(), CEILING);
        AnalyticSnapshot withDedicated = new AnalyticSnapshot(
                base.dataSourcesByCid(), base.dataSourcesByCatalog(), base.adapterGroupsByName(), base.adapterGroupsBySlug(),
                base.adapterGroupsBySparkPool(), base.serviceAccounts(), base.revokedJtis(), base.tokenLevelsByJti(),
                base.personRevokedBefore(), base.resourceGroups(), base.rgRules(), base.quotaOverrides(),
                base.sparkPoolMaxConcurrency(), base.adapterCaps(), base.guardRules(), base.allowedNetworksAnalytic(),
                base.tenants(), base.tenantMembers(), base.queryCeiling(), base.tenantConcurrency(),
                base.trinoRoutingPolicy(), base.tenantAllowedTrinoGroups(), base.tenantAllowedSparkPools(),
                base.tenantQueryCeilings(), base.tenantAllowLoaded(),
                Map.of("bi", new TenantGatewayMeta("bi", "analytic", "uqp-gateway-analytic-bi", biEndpoint)));
        when(store.getSnapshot()).thenReturn(withDedicated);

        // Tenant bi has a dedicated analytic gateway: shared gateway rejects with 403 USE_DEDICATED_GATEWAY + dedicatedUrl and audits
        assertThatThrownBy(() -> interceptor.beforeRoute(submit("SELECT * FROM tpch.tiny.nation", Map.of())))
                .isInstanceOfSatisfying(WebApplicationException.class, e -> {
                    assertThat(e.getResponse().getStatus()).isEqualTo(403);
                    assertThat(body(e))
                            .containsEntry("code", "USE_DEDICATED_GATEWAY")
                            .containsEntry("dedicatedUrl", biEndpoint)
                            .containsEntry("tenant", "bi");
                    assertThat(String.valueOf(body(e).get("message"))).contains(biEndpoint);
                });
        assertThat(audit.records("REJECTED").getLast())
                .containsEntry("stage", "AUTH")
                .containsEntry("reason", "USE_DEDICATED_GATEWAY")
                .containsEntry("httpStatus", 403)
                .containsEntry("tenant", "bi");

        // SHOW CATALOGS is also rejected on the shared gateway for tenant bi
        assertThatThrownBy(() -> interceptor.beforeRoute(submit("SHOW CATALOGS", Map.of())))
                .isInstanceOfSatisfying(WebApplicationException.class, e -> {
                    assertThat(e.getResponse().getStatus()).isEqualTo(403);
                    assertThat(body(e))
                            .containsEntry("code", "USE_DEDICATED_GATEWAY")
                            .containsEntry("dedicatedUrl", biEndpoint)
                            .containsEntry("tenant", "bi");
                });

        // Other tenants (ops and public) continue to use the shared analytic gateway normally
        caller = new AuthenticatedIdentity("bob", AccountType.PERSON, "ADHOC", "standard", null, "10.0.0.5");
        assertThat(interceptor.beforeRoute(submit("SELECT * FROM tpch.tiny.nation", Map.of())).routingGroupOverride()).hasValue("ops_trino");
        assertThat(local(submit("SHOW CATALOGS", Map.of())).getStatus()).isEqualTo(200);

        caller = new AuthenticatedIdentity("carol", AccountType.PERSON, "ADHOC", "standard", null, "10.0.0.5");
        assertThat(interceptor.beforeRoute(submit("SELECT * FROM tpch.tiny.nation", Map.of())).routingGroupOverride()).hasValue("adhoc");
    }

    @Test
    void nonTrinoQueriesSkipTrinoParserAndReuseMultiReadBody()
            throws Exception
    {
        TrinoSqlAnalyzer.clearCacheForTesting();
        String mysqlSql = "SELECT `id` FROM `sales`.`orders` WHERE `dt` = '2026-12-01'";
        when(parser.analyze("mysql", mysqlSql, null)).thenReturn(parsed(true, "SELECT", new ParsedTable("sales", "orders", false)));

        long parsesBefore = TrinoSqlAnalyzer.parseInvocationCountForTesting();
        HttpServletRequest baseReq = mock(HttpServletRequest.class);
        when(baseReq.getMethod()).thenReturn("POST");
        when(baseReq.getRequestURI()).thenReturn("/v1/statement");
        when(baseReq.getRemoteAddr()).thenReturn("10.0.0.5");
        when(baseReq.getHeaders("X-Uqp-Data-Source")).thenAnswer(_ -> Collections.enumeration(List.of("48")));
        when(baseReq.getHeaders(anyString())).thenAnswer(inv -> "X-Uqp-Data-Source".equalsIgnoreCase(inv.getArgument(0))
                ? Collections.enumeration(List.of("48"))
                : Collections.emptyEnumeration());
        Map<String, Object> attrs = new HashMap<>();
        when(baseReq.getAttribute(anyString())).thenAnswer(inv -> attrs.get(inv.<String>getArgument(0)));
        doAnswer(inv -> attrs.put(inv.getArgument(0), inv.getArgument(1))).when(baseReq).setAttribute(anyString(), any());
        // MultiReadHttpServletRequest supplies body directly without touching getInputStream()
        HttpServletRequest wrapped = new MultiReadHttpServletRequest(baseReq, mysqlSql);

        InterceptResult res = interceptor.beforeRoute(wrapped);
        assertThat(res.directDestination()).isPresent();
        assertThat(TrinoSqlAnalyzer.parseInvocationCountForTesting()).isEqualTo(parsesBefore);
        verify(baseReq, never()).getInputStream();

        // Comment-prefixed USE / SHOW CATALOGS and JDBC system.jdbc probes still work identically
        Response useResp = local(submit("/* comment */ USE tpch.tiny", Map.of()));
        assertThat(useResp.getStatus()).isEqualTo(200);
        assertThat(useResp.getHeaderString("X-Trino-Set-Catalog")).isEqualTo("tpch");

        Response showResp = local(submit("-- lead\nSHOW CATALOGS", Map.of()));
        assertThat(showResp.getStatus()).isEqualTo(200);

        InterceptResult probe = interceptor.beforeRoute(submit("SELECT * FROM system.jdbc.tables", Map.of("X-Uqp-Data-Source", List.of("48"))));
        assertThat(probe.routingGroupOverride()).hasValue("adhoc");
        assertThat(probe.headersToRemove()).contains("X-Trino-Catalog", "X-Trino-Schema");
    }

    // Tenants (Trino/Spark quota, default group on its forwarding group): public (10/10, rg_default on adhoc),
    // bi (4/0, bi_default on bi_trino), ops (5/5, ops_default on ops_trino) and the Spark-only lab (0/3, lab_default on
    // lab_trino); with the given members and service accounts
    private void tenancy(Map<TenantMember, String> members, Map<String, ServiceAccountMeta> serviceAccounts)
    {
        Map<String, ResourceGroupMeta> groups = Map.of(
                "rg_default", RG_DEFAULT,
                "bi_default", BI_DEFAULT,
                "ops_default", resourceGroup("ops_default", "ops", true, "ops_trino", 120, 180),
                "lab_default", resourceGroup("lab_default", "lab", true, "lab_trino", 120, 180));
        Map<String, TenantMeta> tenants = Map.of(
                PUBLIC, new TenantMeta(PUBLIC, 10, 10),
                "bi", new TenantMeta("bi", 4, 0),
                "ops", new TenantMeta("ops", 5, 5),
                "lab", new TenantMeta("lab", 0, 3));
        when(store.getSnapshot()).thenReturn(snapshot(groups, List.of(), Map.of(), tenants, members, serviceAccounts, CEILING));
    }

    // ---- fixtures

    private static AnalyticSnapshot snapshot(Map<String, ResourceGroupMeta> groups, List<GuardRuleMeta> guardRules, Map<String, Integer> caps)
    {
        return snapshot(groups, guardRules, caps, Map.of(PUBLIC, new TenantMeta(PUBLIC, 10, 10)), Map.of(), Map.of(), CEILING);
    }

    private static AnalyticSnapshot snapshot(
            Map<String, ResourceGroupMeta> groups,
            List<GuardRuleMeta> guardRules,
            Map<String, Integer> caps,
            Map<String, TenantMeta> tenants,
            Map<TenantMember, String> members,
            Map<String, ServiceAccountMeta> serviceAccounts,
            QueryCeiling ceiling)
    {
        Map<String, DataSourceMeta> byCid = new LinkedHashMap<>();
        byCid.put("10", TRINO_10);
        byCid.put("48", MYSQL_48);
        byCid.put("30", SPARK_30);
        return new AnalyticSnapshot(
                byCid,
                Map.of("tpch", TRINO_10, "memory", TRINO_10, "spark_default", SPARK_30),
                Map.of(DB_GROUP.name(), DB_GROUP, SPARK_GROUP.name(), SPARK_GROUP),
                Map.of(DB_GROUP.groupSlug(), DB_GROUP, SPARK_GROUP.groupSlug(), SPARK_GROUP),
                Map.of("pool-a", SPARK_GROUP),
                serviceAccounts,
                Set.of(),
                Map.of(),
                Map.of(),
                groups,
                List.of(),
                List.of(),
                Map.of("pool-a", 8),
                caps,
                guardRules,
                List.of("0.0.0.0/0"),
                tenants,
                members,
                ceiling);
    }

    private static ResourceGroupMeta resourceGroup(String name, boolean isDefault, String trinoGroup)
    {
        return resourceGroup(name, PUBLIC, isDefault, trinoGroup, 120, 180);
    }

    private static ResourceGroupMeta resourceGroup(String name, String tenant, boolean isDefault, String trinoGroup, Integer trinoRunTimeSec, Integer sparkRunTimeSec)
    {
        return new ResourceGroupMeta(name, tenant, isDefault, 10, 3,
                3_600_000L, 14_400_000L, 1_200_000L, 4_800_000L,
                3_600_000L, 14_400_000L, 1_200_000L, 4_800_000L,
                trinoRunTimeSec, 60, 1_073_741_824L, 536_870_912L, sparkRunTimeSec, trinoGroup, "pool-a");
    }

    private static ResourceGroupMeta resourceGroupWithoutLimits()
    {
        return new ResourceGroupMeta("rg_open", PUBLIC, true, 0, 0, null, null, null, null, null, null, null, null,
                null, null, null, null, null, "adhoc", null);
    }

    private static AuthzDecision allow(List<TableAccess> tables)
    {
        List<TableGrantResult> results = new ArrayList<>();
        for (TableAccess t : tables) {
            results.add(new TableGrantResult(t.tableId().fullName(), t.write(), true, List.of("r_analyst")));
        }
        return new AuthzDecision(true, results, List.of());
    }

    private static ExternalParseResult parsed(boolean readOnly, String statementType, ParsedTable... tables)
    {
        return new ExternalParseResult(true, null, null, statementType, readOnly, List.of(tables));
    }

    private static RoutingDestination destination()
    {
        return new RoutingDestination("adhoc", "http://trino:8080", URI.create("http://trino:8080/v1/statement"), "http://trino:8080");
    }

    private HttpServletRequest submit(String sql, Map<String, List<String>> headers)
    {
        return request("POST", "/v1/statement", sql, headers);
    }

    static HttpServletRequest request(String method, String path, String body, Map<String, List<String>> headers)
    {
        Map<String, List<String>> byName = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        byName.putAll(headers);
        Map<String, Object> attributes = new HashMap<>();
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getMethod()).thenReturn(method);
        when(request.getRequestURI()).thenReturn(path);
        when(request.getRemoteAddr()).thenReturn("10.0.0.5");
        when(request.getHeader(anyString())).thenAnswer(inv -> {
            List<String> values = byName.get(inv.<String>getArgument(0));
            return values == null || values.isEmpty() ? null : values.getFirst();
        });
        when(request.getHeaders(anyString())).thenAnswer(inv -> Collections.enumeration(byName.getOrDefault(inv.<String>getArgument(0), List.of())));
        when(request.getAttribute(anyString())).thenAnswer(inv -> attributes.get(inv.<String>getArgument(0)));
        doAnswer(inv -> attributes.put(inv.getArgument(0), inv.getArgument(1))).when(request).setAttribute(anyString(), any());
        try {
            ByteArrayInputStream in = new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8));
            when(request.getInputStream()).thenReturn(new ServletInputStream()
            {
                @Override
                public boolean isFinished()
                {
                    return in.available() == 0;
                }

                @Override
                public boolean isReady()
                {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener listener) {}

                @Override
                public int read()
                {
                    return in.read();
                }

                @Override
                public int read(byte[] buffer, int offset, int length)
                {
                    return in.read(buffer, offset, length);
                }
            });
        }
        catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return request;
    }

    // A statement answered by the gateway itself (USE, SHOW CATALOGS)
    private Response local(HttpServletRequest request)
    {
        return local(interceptor, request);
    }

    private static Response local(UqpProxyInterceptor interceptor, HttpServletRequest request)
    {
        try {
            interceptor.beforeRoute(request);
        }
        catch (WebApplicationException e) {
            assertThat(e.getResponse().getStatus()).isEqualTo(200);
            assertThat(((Map<?, ?>) e.getResponse().getEntity()).get("error")).isNull();
            return e.getResponse();
        }
        throw new AssertionError("expected a direct answer");
    }

    // A Trino QueryError (HTTP 200 with an error object)
    @SuppressWarnings("unchecked")
    private Map<String, Object> queryError(HttpServletRequest request)
    {
        try {
            interceptor.beforeRoute(request);
        }
        catch (WebApplicationException e) {
            assertThat(e.getResponse().getStatus()).isEqualTo(200);
            return (Map<String, Object>) ((Map<String, Object>) e.getResponse().getEntity()).get("error");
        }
        throw new AssertionError("expected a Trino error");
    }

    private String errorMessage(HttpServletRequest request)
    {
        return (String) queryError(request).get("message");
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> body(WebApplicationException e)
    {
        return (Map<String, Object>) e.getResponse().getEntity();
    }
}
