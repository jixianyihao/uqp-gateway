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
import io.trino.gateway.proxyserver.extension.ProxyRequestInterceptor.InterceptResult;
import io.trino.gateway.uqp.UqpTestSupport.RecordingAuditPublisher;
import io.trino.gateway.uqp.auth.UqpAuthService;
import io.trino.gateway.uqp.auth.UqpForwardJwtSigner;
import io.trino.gateway.uqp.config.UqpAnalyticConfigStore;
import io.trino.gateway.uqp.config.UqpConfig;
import io.trino.gateway.uqp.config.UqpModels.AccountType;
import io.trino.gateway.uqp.config.UqpModels.AnalyticSnapshot;
import io.trino.gateway.uqp.config.UqpModels.AuthenticatedIdentity;
import io.trino.gateway.uqp.config.UqpModels.AuthzDecision;
import io.trino.gateway.uqp.config.UqpModels.CatalogMeta;
import io.trino.gateway.uqp.config.UqpModels.DataSourceMeta;
import io.trino.gateway.uqp.config.UqpModels.EngineType;
import io.trino.gateway.uqp.config.UqpModels.EnterpriseIdentity;
import io.trino.gateway.uqp.config.UqpModels.QueryCeiling;
import io.trino.gateway.uqp.config.UqpModels.ResourceGroupMeta;
import io.trino.gateway.uqp.config.UqpModels.ServiceAccountMeta;
import io.trino.gateway.uqp.config.UqpModels.TableAccess;
import io.trino.gateway.uqp.config.UqpModels.TableGrantResult;
import io.trino.gateway.uqp.config.UqpModels.TenantGatewayMeta;
import io.trino.gateway.uqp.config.UqpModels.TenantMember;
import io.trino.gateway.uqp.config.UqpModels.TenantMemberKind;
import io.trino.gateway.uqp.config.UqpModels.TenantMeta;
import io.trino.gateway.uqp.quota.RedisQuotaManager;
import io.trino.gateway.uqp.quota.RedisQuotaManager.AcquireResult;
import io.trino.gateway.uqp.spi.UqpSpis.AccessAuthorizer;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Types;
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
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class TestUqpProxyInterceptor
{
    private static final DataSourceMeta TRINO_10 = new DataSourceMeta("10", "trino_lakehouse", EngineType.TRINO,
            List.of(new CatalogMeta("tpch", "tpch"), new CatalogMeta("memory", "lake_mem"), new CatalogMeta("mysql", "mysql")),
            null, null, "trino-local-1", true);
    private static final DataSourceMeta LEGACY_MYSQL = new DataSourceMeta("48", "mysql_legacy", EngineType.MYSQL,
            List.of(), null, null, null, true);
    private static final ResourceGroupMeta RG_DEFAULT = resourceGroup("rg_default", true, "adhoc");
    private static final ResourceGroupMeta BI_DEFAULT = resourceGroup("bi_default", "bi", true, "bi_trino", 120);
    private static final QueryCeiling CEILING = new QueryCeiling(86_400, 10_800);

    private final RecordingAuditPublisher audit = new RecordingAuditPublisher();
    private UqpAuthService authService;
    private UqpAnalyticConfigStore store;
    private AccessAuthorizer authorizer;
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
        store = mock(UqpAnalyticConfigStore.class);
        when(store.getSnapshot()).thenReturn(snapshot(Map.of("rg_default", RG_DEFAULT)));
        authorizer = mock(AccessAuthorizer.class);
        when(authorizer.resolveIdentity(anyString(), any(), any())).thenAnswer(inv -> new EnterpriseIdentity(
                inv.getArgument(0), inv.getArgument(1), "E1", List.of("D0"), null, null, "ADHOC", Set.of("r_analyst"), Map.of()));
        when(authorizer.authorizeTables(any(), anyList())).thenAnswer(inv -> allow(inv.getArgument(1)));
        quota = mock(RedisQuotaManager.class);
        when(quota.acquireSlot(anyString(), any(), anyString(), any(), any(), anyInt(), anyString()))
                .thenReturn(new AcquireResult(true, false, null, 0, 0, 0));
        interceptor = interceptor(UqpConfig.fromProperties(Map.of()));
    }

    private UqpProxyInterceptor interceptor(UqpConfig config)
    {
        return new UqpProxyInterceptor(config, authService, audit, store, authorizer, quota, null);
    }

    @Test
    void refusesEveryRequestItDoesNotGovern()
    {
        for (String[] req : List.of(
                new String[] {"POST", "/v1/statement/"},
                new String[] {"POST", "/v1/statement/x"},
                new String[] {"POST", "/uqp/v1/authorize"},
                new String[] {"PUT", "/v1/statement"},
                new String[] {"GET", "/v1/statement"},
                new String[] {"GET", "/v1/query/20261201_000000_00001_abcde"},
                new String[] {"GET", "/ui/"},
                new String[] {"HEAD", "/v1/info"})) {
            HttpServletRequest r = request(req[0], req[1], "SELECT 1", Map.of());
            assertThatThrownBy(() -> interceptor.beforeRoute(r))
                    .isInstanceOfSatisfying(WebApplicationException.class, e -> {
                        assertThat(e.getResponse().getStatus()).isEqualTo(403);
                        assertThat(body(e)).containsEntry("code", "PATH_DENIED");
                    });
        }
        verifyNoInteractions(authService, quota);
    }

    @Test
    void versionProbeIsAnsweredWithoutBackend()
    {
        Response info = local(interceptor, request("GET", "/v1/info", "", Map.of()));
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) info.getEntity();
        assertThat(body).containsEntry("nodeVersion", Map.of("version", UqpProxyInterceptor.TRINO_VERSION))
                .containsEntry("environment", "uqp_analytic")
                .containsEntry("starting", false);
        verifyNoInteractions(authService, quota);
    }

    @Test
    void pagingPassesWithoutAuthentication()
    {
        InterceptResult trino = interceptor.beforeRoute(request("DELETE", "/v1/statement/queued/20261201_000000_00002_trino/xyz/1", "", Map.of()));
        assertThat(trino.directDestination()).isEmpty();
        assertThat(trino.abortNotFoundOnMissingQueryId()).isTrue();
        assertThat(trino.headersToRemove()).contains("X-Trino-Routing-Group");
        verifyNoInteractions(authService);
    }

    @Test
    void acceptedTrinoQueryAndFederatedJoinAreAuthorizedAndAudited()
            throws Exception
    {
        HttpServletRequest r = submit(
                "SELECT n.name, s.amount FROM tpch.tiny.nation n JOIN mysql.uqp_biz.daily_sales s ON n.nationkey = 1",
                Map.of("X-Uqp-Data-Source", List.of("10")));
        InterceptResult result = interceptor.beforeRoute(r);

        assertThat(result.routingGroupOverride()).hasValue("adhoc");
        assertThat(r.getAttribute(UqpForwardJwtSigner.ATTR_VERIFIED_ACCOUNT)).isEqualTo("alice");
        verify(authorizer).authorizeTables(any(), eq(List.of(
                new TableAccess("tpch", "tiny", "nation", false),
                new TableAccess("mysql", "uqp_biz", "daily_sales", false))));

        interceptor.onQuerySubmitted(r, destination(), 200, Optional.of("20261201_101010_00001_abcde"), Optional.of(true));
        verify(quota).bindSlot(anyString(), eq("20261201_101010_00001_abcde"));
        assertThat(audit.records("SUBMITTED").getFirst())
                .containsEntry("queryId", "20261201_101010_00001_abcde")
                .containsEntry("forwardGroup", "adhoc");
    }

    @Test
    void missingOrUnavailableAuthorizerRejectsBeforeQuotaAndIsAudited()
            throws Exception
    {
        UqpProxyInterceptor unconfigured = new UqpProxyInterceptor(UqpConfig.fromProperties(Map.of()), authService, audit, store, null, quota, null);
        when(authorizer.authorizeTables(any(), anyList())).thenThrow(new IOException("internal permission endpoint"));
        for (UqpProxyInterceptor gateway : List.of(unconfigured, interceptor)) {
            assertThatThrownBy(() -> gateway.beforeRoute(submit("SELECT * FROM tpch.tiny.nation", Map.of())))
                    .isInstanceOfSatisfying(WebApplicationException.class, e -> {
                        assertThat(e.getResponse().getStatus()).isEqualTo(503);
                        assertThat(body(e)).containsEntry("code", "AUTHZ_UNAVAILABLE");
                        assertThat(body(e).toString()).doesNotContain("internal permission endpoint");
                    });
        }
        assertThat(audit.records("REJECTED")).hasSize(2).allSatisfy(record -> assertThat(record)
                .containsEntry("stage", "PERMISSION")
                .containsEntry("reason", "AUTHZ_UNAVAILABLE"));
        verifyNoInteractions(quota);
    }

    @Test
    void tableStatisticsRequireTheSameReadGrantAsQueries()
            throws Exception
    {
        when(authorizer.authorizeTables(any(), anyList())).thenReturn(new AuthzDecision(false, List.of(), List.of("lake_mem.main.report(READ)")));
        assertThat(errorMessage(submit("SHOW STATS FOR memory.main.report", Map.of()))).startsWith("[TABLE_DENIED]");
        verify(authorizer).authorizeTables(any(), eq(List.of(new TableAccess("lake_mem", "main", "report", false))));
        verifyNoInteractions(quota);
    }

    @Test
    void deniedWriteIsAuditedBeforeQuota()
            throws Exception
    {
        when(authorizer.authorizeTables(any(), anyList())).thenReturn(new AuthzDecision(false, List.of(), List.of("lake_mem.main.report(WRITE)")));
        assertThat(errorMessage(submit("CREATE TABLE memory.main.report AS SELECT * FROM tpch.tiny.nation", Map.of())))
                .startsWith("[TABLE_DENIED]").contains("lake_mem.main.report(WRITE)");
        verify(authorizer).authorizeTables(any(), eq(List.of(
                new TableAccess("lake_mem", "main", "report", true),
                new TableAccess("tpch", "tiny", "nation", false))));
        assertThat(audit.records("REJECTED").getFirst()).containsEntry("stage", "PERMISSION").containsEntry("reason", "TABLE_DENIED");
        verifyNoInteractions(quota);
    }

    @Test
    void recheckUsesTheRealCatalogPermissionsWithoutSubmittingOrExposingThem()
            throws Exception
    {
        String sql = "SELECT * FROM memory.sales.orders";
        Map<String, List<String>> headers = Map.of("X-Uqp-Data-Source", List.of("10"), "X-Uqp-Read-Only", List.of("true"));
        HttpServletRequest request = request("POST", "/uqp/v1/authorize", "", headers);
        Response response = new UqpAuthorizationResource(interceptor).authorize(request, Map.of("sql", sql));
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getHeaderString("Cache-Control")).isEqualTo("no-store");
        @SuppressWarnings("unchecked")
        Map<String, Object> result = (Map<String, Object>) response.getEntity();
        assertThat(result).containsOnlyKeys("account", "tenant", "allowed", "fingerprint")
                .containsEntry("account", "alice").containsEntry("tenant", PUBLIC).containsEntry("allowed", true);
        String fingerprint = (String) result.get("fingerprint");
        assertThat(fingerprint).matches("[0-9a-f]{64}");
        verify(authorizer).authorizeTables(any(), eq(List.of(new TableAccess("lake_mem", "sales", "orders", false))));
        assertThat(request.getAttribute(UqpForwardJwtSigner.ATTR_VERIFIED_ACCOUNT)).isNull();
        assertThat(audit.records()).isEmpty();
        assertThat(fingerprint(sql, headers)).isEqualTo(fingerprint);
        assertThat(fingerprint(sql + " ", headers)).isNotEqualTo(fingerprint);
        assertThat(fingerprint(sql, Map.of("X-Uqp-Read-Only", List.of("true"), "X-Trino-Schema", List.of("different")))).isNotEqualTo(fingerprint);
        caller = new AuthenticatedIdentity("bob", AccountType.PERSON, "ADHOC", "standard", null, "10.0.0.5");
        assertThat(fingerprint(sql, headers)).isNotEqualTo(fingerprint);
        verifyNoInteractions(quota);
    }

    @Test
    void expectedFingerprintBindsTheActualSubmissionAndNeverReachesTrino()
    {
        String sql = "SELECT * FROM memory.sales.orders";
        String key = fingerprint(sql, Map.of());
        String header = "X-Uqp-Expected-Fingerprint";
        Map<String, List<String>> headers = Map.of(header, List.of(key));
        assertThatThrownBy(() -> interceptor.beforeRoute(submit(sql + " ", headers)))
                .isInstanceOfSatisfying(WebApplicationException.class, e -> {
                    assertThat(e.getResponse().getStatus()).isEqualTo(403);
                    assertThat(body(e)).containsEntry("code", "AUTHORIZATION_CHANGED");
                });
        verifyNoInteractions(quota);
        InterceptResult result = interceptor.beforeRoute(submit(sql, headers));
        assertThat(result.headersToRemove()).contains(header);
        assertThat(result.routingGroupOverride()).hasValue("adhoc");
        assertThat(result.headerOverrides()).doesNotContainKey(header);
    }

    @Test
    void recheckFingerprintChangesOnPermissionRemappingAndTenantChange()
    {
        String sql = "SELECT * FROM memory.sales.orders";
        String original = fingerprint(sql, Map.of());
        AnalyticSnapshot base = snapshot(Map.of("rg_default", RG_DEFAULT));
        DataSourceMeta remapped = new DataSourceMeta("10", "trino_lakehouse", EngineType.TRINO,
                List.of(new CatalogMeta("memory", "other_permission")), null, null, "trino-local-1", true);
        when(store.getSnapshot()).thenReturn(new AnalyticSnapshot(
                Map.of("10", remapped), Map.of("memory", remapped), Map.of(), Map.of(), Map.of(), Map.of(),
                Set.of(), Map.of(), Map.of(), base.resourceGroups(), List.of(), List.of(), Map.of(), Map.of(),
                List.of(), List.of("0.0.0.0/0"), base.tenants(), base.tenantMembers(), base.queryCeiling()));
        assertThat(fingerprint(sql, Map.of())).isNotEqualTo(original);
        tenancy(Map.of(new TenantMember(TenantMemberKind.PERSON, "alice"), "bi"));
        assertThat(fingerprint(sql, Map.of())).isNotEqualTo(original);
        verifyNoInteractions(quota);
    }

    @Test
    void recheckCannotReturnLocalMetadataOrOverrideCallerIdentity()
    {
        for (String sql : List.of("SHOW CATALOGS", "USE tpch.tiny", "SELECT 1")) {
            assertThat(fingerprint(sql, Map.of())).matches("[0-9a-f]{64}");
        }
        HttpServletRequest request = request("POST", "/uqp/v1/authorize", "", Map.of());
        UqpAuthorizationResource resource = new UqpAuthorizationResource(interceptor);
        assertThat(resource.authorize(request, Map.of("sql", "SELECT 1", "account", "someone_else")).getStatus()).isEqualTo(400);
        assertThat(resource.authorize(request, Map.of("sql", "  ")).getStatus()).isEqualTo(400);
        assertThat(resource.authorize(request, Map.of("sql", false)).getStatus()).isEqualTo(400);
        assertThat(resource.authorize(request, null).getStatus()).isEqualTo(400);
        verifyNoInteractions(quota);
    }

    @Test
    void recheckDeniesWithoutLeakingDetailsOrTakingSlots()
            throws Exception
    {
        UqpAuthorizationResource resource = new UqpAuthorizationResource(interceptor);
        HttpServletRequest request = request("POST", "/uqp/v1/authorize", "", Map.of("X-Uqp-Read-Only", List.of("true")));
        assertThat(resource.authorize(request, Map.of("sql", "DELETE FROM memory.s.t")).getStatus()).isEqualTo(403);
        assertThat(resource.authorize(request, Map.of("sql", "SELECT * FROM unknown.s.t")).getStatus()).isEqualTo(403);
        Map<String, Object> query = Map.of("sql", "SELECT * FROM memory.s.t");
        when(authorizer.authorizeTables(any(), anyList()))
                .thenReturn(new AuthzDecision(false, List.of(), List.of("lake_mem.s.t(READ)")))
                .thenThrow(new IOException("internal endpoint"));
        Response denied = resource.authorize(request, query);
        assertThat(denied.getStatus()).isEqualTo(403);
        assertThat(denied.getEntity().toString()).contains("TABLE_DENIED").doesNotContain("lake_mem", "fingerprint");
        Response unavailable = resource.authorize(request, query);
        assertThat(unavailable.getStatus()).isEqualTo(503);
        assertThat(unavailable.getEntity().toString()).contains("AUTHZ_UNAVAILABLE").doesNotContain("internal endpoint", "fingerprint");
        when(authService.authenticateRequest(any())).thenThrow(new UqpAuthService.AuthFailureException(401, "BAD_TOKEN", "auth detail", "10.0.0.5"));
        Response anonymous = resource.authorize(request, query);
        assertThat(anonymous.getStatus()).isEqualTo(401);
        assertThat(anonymous.getHeaderString("WWW-Authenticate")).isEqualTo("Bearer");
        assertThat(anonymous.getEntity().toString()).doesNotContain("auth detail", "fingerprint");
        assertThat(audit.records("REJECTED")).isNotEmpty().allSatisfy(record -> assertThat(record).doesNotContainKey("sql"));
        verifyNoInteractions(quota);
    }

    private String fingerprint(String sql, Map<String, List<String>> headers)
    {
        Response response = new UqpAuthorizationResource(interceptor).authorize(
                request("POST", "/uqp/v1/authorize", "", headers), Map.of("sql", sql));
        assertThat(response.getStatus()).isEqualTo(200);
        return (String) ((Map<?, ?>) response.getEntity()).get("fingerprint");
    }

    @Test
    void nonTrinoDatasourceIsRejectedWithTrinoOnly()
    {
        assertThat(errorMessage(submit("SELECT 1", Map.of("X-Uqp-Data-Source", List.of("48")))))
                .startsWith("[TRINO_ONLY]");
    }

    @Test
    void sessionHeaderMergingAndClientTags()
    {
        HttpServletRequest bad = submit("SELECT 1", Map.of("X-Trino-Session", List.of("resource_overcommit=true")));
        assertThat(errorMessage(bad)).startsWith("[SESSION_PROPERTY_DENIED]");

        HttpServletRequest lower = submit("SELECT 1", Map.of("X-Trino-Session", List.of("query_max_cpu_time=30s", "query_max_memory=10GB")));
        InterceptResult result = interceptor.beforeRoute(lower);
        assertThat(result.headerOverrides()).containsEntry("X-Trino-Session",
                "query_max_cpu_time=30s,query_max_memory=536870912B,query_max_run_time=120s,query_max_scan_physical_bytes=1073741824B");

        InterceptResult tags = interceptor.beforeRoute(submit("SELECT 1", Map.of("X-Trino-Client-Tags", List.of("team=bi,uqp.rg=rg_vip"))));
        assertThat(tags.headerOverrides()).containsEntry("X-Trino-Client-Tags", "team=bi,uqp.rg=rg_default,uqp.tenant=public,uqp.wl=ADHOC,uqp.ds=10");
    }

    @Test
    void useAndShowCatalogsOnlyExposeTrinoCatalogs()
            throws Exception
    {
        Response use = local(submit("USE tpch.tiny", Map.of()));
        assertThat(use.getHeaderString("X-Trino-Set-Catalog")).isEqualTo("tpch");
        assertThat(use.getHeaderString("X-Trino-Set-Schema")).isEqualTo("tiny");
        assertThat(errorMessage(submit("USE c48.uqp_biz", Map.of()))).contains("catalog");

        assertThat(local(submit("SHOW CATALOGS", Map.of())).getEntity())
                .extracting(entity -> ((Map<?, ?>) entity).get("data"))
                .isEqualTo(List.of(List.of("memory", "TRINO"), List.of("mysql", "TRINO"), List.of("tpch", "TRINO")));
        verifyNoInteractions(quota);
    }

    @Test
    void trinoJdbcReadsGatewaysOwnAnswers()
            throws Exception
    {
        ObjectMapper mapper = new ObjectMapper();
        AtomicInteger submissions = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            try {
                if ("POST".equals(exchange.getRequestMethod())) {
                    submissions.incrementAndGet();
                }
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Response answer = local(request(exchange.getRequestMethod(), exchange.getRequestURI().getPath(), body, exchange.getRequestHeaders()));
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
            try (Connection conn = DriverManager.getConnection("jdbc:trino://127.0.0.1:" + server.getAddress().getPort(), properties)) {
                assertThat(conn.getMetaData().getDatabaseProductVersion()).isEqualTo(UqpProxyInterceptor.TRINO_VERSION);
                assertThat(submissions.get()).isZero();
                try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery("SHOW CATALOGS")) {
                    assertThat(rs.getMetaData().getColumnType(1)).isEqualTo(Types.VARCHAR);
                    List<String> names = new ArrayList<>();
                    while (rs.next()) {
                        names.add(rs.getString(1));
                    }
                    assertThat(names).containsExactly("memory", "mysql", "tpch");
                }
            }
        }
        finally {
            server.stop(0);
        }
    }

    @Test
    void showAndDescribeBypassTableAuthz()
            throws Exception
    {
        when(authorizer.authorizeTables(any(), anyList())).thenReturn(new AuthzDecision(false, List.of(), List.of("tpch.tiny.nation(READ)")));
        assertThat(interceptor.beforeRoute(submit("DESCRIBE tpch.tiny.nation", Map.of())).routingGroupOverride()).hasValue("adhoc");
        assertThat(interceptor.beforeRoute(submit("SHOW COLUMNS FROM tpch.tiny.nation", Map.of())).routingGroupOverride()).hasValue("adhoc");
        verify(authorizer, never()).authorizeTables(any(), anyList());
    }

    @Test
    void dedicatedAnalyticGatewayEnforcesTenantIsolation()
    {
        tenancy(Map.of(
                new TenantMember(TenantMemberKind.PERSON, "alice"), "bi",
                new TenantMember(TenantMemberKind.PERSON, "bob"), "ops"));
        UqpProxyInterceptor dedicatedBi = interceptor(UqpConfig.fromProperties(Map.of("uqp.owner-tenant", "bi")));

        assertThat(dedicatedBi.beforeRoute(submit("SELECT * FROM tpch.tiny.nation", Map.of())).routingGroupOverride()).hasValue("bi_trino");

        caller = new AuthenticatedIdentity("bob", AccountType.PERSON, "ADHOC", "standard", null, "10.0.0.5");
        assertThatThrownBy(() -> dedicatedBi.beforeRoute(submit("SELECT * FROM tpch.tiny.nation", Map.of())))
                .isInstanceOfSatisfying(WebApplicationException.class, e -> {
                    assertThat(e.getResponse().getStatus()).isEqualTo(403);
                    assertThat(body(e)).containsEntry("code", "TENANT_GATEWAY_MISMATCH");
                });
    }

    @Test
    void sharedAnalyticGatewayRedirectsTenantsWithDedicatedGateway()
    {
        Map<String, ResourceGroupMeta> groups = Map.of("rg_default", RG_DEFAULT, "bi_default", BI_DEFAULT);
        Map<String, TenantMeta> tenants = Map.of(PUBLIC, new TenantMeta(PUBLIC, 10, 10), "bi", new TenantMeta("bi", 4, 0));
        Map<TenantMember, String> members = Map.of(new TenantMember(TenantMemberKind.PERSON, "alice"), "bi");
        String biEndpoint = "https://trino-bi.uqp.local:8443";
        AnalyticSnapshot base = snapshot(groups, tenants, members, CEILING);
        AnalyticSnapshot withDedicated = new AnalyticSnapshot(
                base.dataSourcesByCid(), base.dataSourcesByCatalog(), Map.of(), Map.of(), Map.of(),
                Map.of(), Set.of(), Map.of(), Map.of(), base.resourceGroups(), List.of(), List.of(),
                Map.of(), Map.of(), List.of(), List.of("0.0.0.0/0"), base.tenants(), base.tenantMembers(),
                base.queryCeiling(), base.tenantConcurrency(), base.trinoRoutingPolicy(),
                Map.of(), Map.of(), Map.of(), false,
                Map.of("bi", new TenantGatewayMeta("bi", "analytic", "uqp-gateway-analytic-bi", biEndpoint)));
        when(store.getSnapshot()).thenReturn(withDedicated);

        Response redirected = new UqpAuthorizationResource(interceptor).authorize(
                request("POST", "/uqp/v1/authorize", "", Map.of()), Map.of("sql", "SELECT * FROM tpch.tiny.nation"));
        assertThat(redirected.getStatus()).isEqualTo(403);
        assertThat(redirected.getEntity()).isEqualTo(Map.of("code", "USE_DEDICATED_GATEWAY", "dedicatedUrl", biEndpoint));
        assertThatThrownBy(() -> interceptor.beforeRoute(submit("SELECT * FROM tpch.tiny.nation", Map.of())))
                .isInstanceOfSatisfying(WebApplicationException.class, e -> {
                    assertThat(e.getResponse().getStatus()).isEqualTo(403);
                    assertThat(body(e)).containsEntry("code", "USE_DEDICATED_GATEWAY").containsEntry("dedicatedUrl", biEndpoint);
                });
    }

    private void tenancy(Map<TenantMember, String> members)
    {
        Map<String, ResourceGroupMeta> groups = Map.of(
                "rg_default", RG_DEFAULT,
                "bi_default", BI_DEFAULT,
                "ops_default", resourceGroup("ops_default", "ops", true, "ops_trino", 120));
        Map<String, TenantMeta> tenants = Map.of(
                PUBLIC, new TenantMeta(PUBLIC, 10, 10),
                "bi", new TenantMeta("bi", 4, 0),
                "ops", new TenantMeta("ops", 5, 5));
        when(store.getSnapshot()).thenReturn(snapshot(groups, tenants, members, CEILING));
    }

    private static AnalyticSnapshot snapshot(Map<String, ResourceGroupMeta> groups)
    {
        return snapshot(groups, Map.of(PUBLIC, new TenantMeta(PUBLIC, 10, 10)), Map.of(), CEILING);
    }

    private static AnalyticSnapshot snapshot(
            Map<String, ResourceGroupMeta> groups,
            Map<String, TenantMeta> tenants,
            Map<TenantMember, String> members,
            QueryCeiling ceiling)
    {
        Map<String, DataSourceMeta> byCid = new LinkedHashMap<>();
        byCid.put("10", TRINO_10);
        byCid.put("48", LEGACY_MYSQL);
        return new AnalyticSnapshot(
                byCid,
                Map.of("tpch", TRINO_10, "memory", TRINO_10, "mysql", TRINO_10),
                Map.of(), Map.of(), Map.of(),
                Map.<String, ServiceAccountMeta>of(),
                Set.of(), Map.of(), Map.of(),
                groups, List.of(), List.of(),
                Map.of(), Map.of(), List.of(),
                List.of("0.0.0.0/0"), tenants, members, ceiling);
    }

    private static ResourceGroupMeta resourceGroup(String name, boolean isDefault, String trinoGroup)
    {
        return resourceGroup(name, PUBLIC, isDefault, trinoGroup, 120);
    }

    private static ResourceGroupMeta resourceGroup(String name, String tenant, boolean isDefault, String trinoGroup, Integer trinoRunTimeSec)
    {
        return new ResourceGroupMeta(name, tenant, isDefault, 10, 3,
                3_600_000L, 14_400_000L, 1_200_000L, 4_800_000L,
                3_600_000L, 14_400_000L, 1_200_000L, 4_800_000L,
                trinoRunTimeSec, 60, 1_073_741_824L, 536_870_912L, 180, trinoGroup, null);
    }

    private static AuthzDecision allow(List<TableAccess> tables)
    {
        List<TableGrantResult> results = new ArrayList<>();
        for (TableAccess t : tables) {
            results.add(new TableGrantResult(t.tableId().fullName(), t.write(), true, List.of("r_analyst")));
        }
        return new AuthzDecision(true, results, List.of());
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
