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

import io.trino.gateway.ha.handler.schema.RoutingDestination;
import io.trino.gateway.proxyserver.extension.ProxyRequestInterceptor.InterceptResult;
import io.trino.gateway.uqp.UqpTestSupport.RecordingAuditPublisher;
import io.trino.gateway.uqp.auth.UqpAuthService;
import io.trino.gateway.uqp.auth.UqpAuthService.AuthFailureException;
import io.trino.gateway.uqp.auth.UqpForwardJwtSigner;
import io.trino.gateway.uqp.config.UqpConfig;
import io.trino.gateway.uqp.config.UqpModels.AccountType;
import io.trino.gateway.uqp.config.UqpModels.AdapterGroupMeta;
import io.trino.gateway.uqp.config.UqpModels.AuthenticatedIdentity;
import io.trino.gateway.uqp.config.UqpModels.EngineType;
import io.trino.gateway.uqp.config.UqpModels.SelectionStrategy;
import io.trino.gateway.uqp.config.UqpModels.ServingAccount;
import io.trino.gateway.uqp.config.UqpModels.ServingDataSource;
import io.trino.gateway.uqp.config.UqpModels.ServingGuardRule;
import io.trino.gateway.uqp.config.UqpModels.ServingSnapshot;
import io.trino.gateway.uqp.config.UqpServingSnapshotStore;
import io.trino.gateway.uqp.quota.RedisQuotaManager;
import io.trino.gateway.uqp.routing.HeadlessAdapterDiscovery;
import io.trino.gateway.uqp.routing.HeadlessAdapterDiscovery.AdapterInstance;
import io.trino.gateway.uqp.routing.HeadlessAdapterDiscovery.OwnerRouteException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.WebApplicationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static io.trino.gateway.uqp.api.TestUqpProxyInterceptor.body;
import static io.trino.gateway.uqp.api.TestUqpProxyInterceptor.request;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The website entry speaks the Trino protocol. A SERVING account may query the data sources
 * it was granted, with read-only SQL and the guard rule's limits, from the serving snapshot alone (no config database,
 * no Redis, no SQL parsing service). Every refusal leaves a REJECTED record.
 */
class TestUqpProxyInterceptorServing
{
    private static final AdapterGroupMeta DB_GROUP = new AdapterGroupMeta("db-serving-g1", "dbsg1", "DB", "serving", null,
            "uqp-db-adapter-serving", "uqp-db-adapter-serving.uqp.svc.cluster.local", 8080, SelectionStrategy.ROUND_ROBIN);
    private static final AdapterGroupMeta SPARK_GROUP = new AdapterGroupMeta("spark-serving-g1", "spsg1", "SPARK", "serving", "pool-web",
            "uqp-spark-adapter-web", "uqp-spark-adapter-web.uqp.svc.cluster.local", 8080, SelectionStrategy.ROUND_ROBIN);
    private static final String TRINO_URL = "http://uqp-trino.uqp.svc.cluster.local:8080";

    private final RecordingAuditPublisher audit = new RecordingAuditPublisher();
    private UqpAuthService authService;
    private HeadlessAdapterDiscovery discovery;
    private UqpServingSnapshotStore store;
    private UqpProxyInterceptor interceptor;

    @BeforeEach
    void setUp()
    {
        authService = mock(UqpAuthService.class);
        when(authService.authenticateRequest(any())).thenReturn(new AuthenticatedIdentity("svc_web_portal", AccountType.SERVICE, "SERVING", "standard", "jti-1", "10.0.0.5"));
        discovery = mock(HeadlessAdapterDiscovery.class);
        when(discovery.selectHealthyInstance(any())).thenAnswer(inv -> {
            AdapterGroupMeta group = inv.getArgument(0);
            return Optional.of(new AdapterInstance(group.name(), "10.1.1.1", 8080, "http://10.1.1.1:8080"));
        });
        when(discovery.resolveDirectPodUrlByQueryId(any())).thenReturn(Optional.empty());
        store = mock(UqpServingSnapshotStore.class);
        when(store.getSnapshot()).thenReturn(snapshot(Map.of("trino-local-1", TRINO_URL)));
        // The website entry has no config database, Redis, parser or permission center
        interceptor = new UqpProxyInterceptor(UqpConfig.fromProperties(Map.of("uqp.mode", "serving")), authService, discovery, audit, null, null, null, null, store);
    }

    @Test
    void aDatabaseQueryGoesStraightToAnAdapterWithTheGuardRule()
            throws Exception
    {
        HttpServletRequest r = submit("SELECT dt, gmv FROM uqp_biz.daily_sales", Map.of(
                "X-Uqp-Data-Source", List.of("48"),
                "X-Trino-Session", List.of("join_distribution_type=BROADCAST"),
                "X-Trino-Client-Tags", List.of("team=web,uqp.rg=rg_vip,uqp.tenant=other"),
                "X-Forwarded-For", List.of("1.2.3.4")));
        InterceptResult result = interceptor.beforeRoute(r);

        RoutingDestination dest = result.directDestination().orElseThrow();
        assertThat(dest.clusterUri()).isEqualTo(URI.create("http://10.1.1.1:8080/v1/statement"));
        assertThat(dest.routingGroup()).isEqualTo("uqp-adapter:db-serving-g1");
        assertThat(interceptor.shouldRecordQueryHistory(dest)).isFalse();
        assertThat(result.headerOverrides())
                .containsEntry("X-Trino-Session", "join_distribution_type=BROADCAST,query_max_run_time=15s,uqp_max_result_rows=10000,uqp_max_result_bytes=20971520,uqp_max_concurrency_per_instance=16")
                // A client's uqp.* tag is dropped; the website's queries carry no resource group for the meter
                .containsEntry("X-Trino-Client-Tags", "team=web,uqp.wl=SERVING,uqp.ds=48")
                .containsEntry("X-Uqp-Data-Source", "48")
                .containsEntry("X-Uqp-Read-Only", "true");
        assertThat(result.headersToRemove()).contains("X-Forwarded-For", "X-Trino-Routing-Group");
        assertThat(result.abortNotFoundOnMissingQueryId()).isTrue();
        assertThat(r.getAttribute(UqpForwardJwtSigner.ATTR_VERIFIED_ACCOUNT)).isEqualTo("svc_web_portal");

        interceptor.onQuerySubmitted(r, dest, 200, Optional.of("20261201_101010_00001_dbsg1x0"), Optional.of(true));
        assertThat(audit.records("SUBMITTED")).singleElement().satisfies(submitted -> assertThat(submitted)
                .containsEntry("entry", "serving")
                .containsEntry("queryId", "20261201_101010_00001_dbsg1x0")
                .containsEntry("account", "svc_web_portal")
                .containsEntry("workload", "SERVING")
                .containsEntry("cid", "48")
                .containsEntry("engine", "MYSQL")
                .containsEntry("forwardGroup", "db-serving-g1")
                .containsEntry("backend", "http://10.1.1.1:8080")
                .containsEntry("tables", List.of())
                .containsEntry("sql", "SELECT dt, gmv FROM uqp_biz.daily_sales")
                .containsKeys("limits", "sqlHash", "clientIp", "jti"));
    }

    @Test
    void aTrinoQueryGetsOnlyItsRunTimeLimitAndMustParseAsReadOnly()
            throws Exception
    {
        // Trino refuses unknown session properties, so no uqp_* property reaches it
        InterceptResult result = interceptor.beforeRoute(submit("SELECT * FROM nation",
                Map.of("X-Uqp-Data-Source", List.of("10"), "X-Trino-Catalog", List.of("tpch"), "X-Trino-Schema", List.of("tiny"))));
        RoutingDestination dest = result.directDestination().orElseThrow();
        assertThat(dest.clusterUri()).isEqualTo(URI.create(TRINO_URL + "/v1/statement"));
        assertThat(interceptor.shouldRecordQueryHistory(dest)).isTrue();
        assertThat(result.headerOverrides()).containsEntry("X-Trino-Session", "query_max_run_time=5s");
        assertThat(result.headersToRemove()).doesNotContain("X-Trino-Catalog");

        // c<cid> names the data source; Trino never sees that catalog
        InterceptResult alias = interceptor.beforeRoute(submit("SELECT * FROM tpch.tiny.nation", Map.of("X-Trino-Catalog", List.of("c10"))));
        assertThat(alias.headerOverrides()).containsEntry("X-Uqp-Data-Source", "10");
        assertThat(alias.headersToRemove()).contains("X-Trino-Catalog");

        // Trino has no read-only account behind it: a table function or a system table is refused although it starts with SELECT
        assertThat(errorMessage(submit("SELECT * FROM TABLE(mysql.system.query(query => 'DELETE FROM t'))", Map.of("X-Uqp-Data-Source", List.of("10")))))
                .startsWith("[UNSUPPORTED_STATEMENT]");
        assertThat(errorMessage(submit("SELECT * FROM system.runtime.queries", Map.of("X-Uqp-Data-Source", List.of("10")))))
                .startsWith("[SYSTEM_TABLE_DENIED]");
        assertThat(queryError(submit("SELECT * FROM", Map.of("X-Uqp-Data-Source", List.of("10"))))).containsEntry("errorName", "SYNTAX_ERROR");
        // The lexical check lets EXPLAIN of a write through; the Trino parser does not
        assertThat(errorMessage(submit("EXPLAIN INSERT INTO memory.s.t VALUES (1)", Map.of("X-Uqp-Data-Source", List.of("10")))))
                .startsWith("[READ_ONLY_MODE]");
    }

    @Test
    void sparkGetsNoRowOrByteCaps()
            throws Exception
    {
        // The * rule's caps reach a database data source, never Spark
        assertThat(interceptor.beforeRoute(submit("SELECT 1", Map.of("X-Uqp-Data-Source", List.of("30")))).headerOverrides())
                .containsEntry("X-Trino-Session", "query_max_run_time=5s,uqp_max_concurrency_per_instance=4");
        assertThat(interceptor.beforeRoute(submit("SELECT 1", Map.of("X-Uqp-Data-Source", List.of("49")))).headerOverrides())
                .containsEntry("X-Trino-Session", "query_max_run_time=5s,uqp_max_result_rows=1000,uqp_max_result_bytes=1048576,uqp_max_concurrency_per_instance=4");
    }

    @Test
    void everyRefusalIsAnsweredTheTrinoWayAndAudited()
            throws Exception
    {
        assertRefused(submit("SELECT 1", Map.of()), "CATALOG_NOT_FOUND", "INVALID_CID", "PARSE");
        assertRefused(submit("SELECT 1", Map.of("X-Uqp-Data-Source", List.of("99"))), "CATALOG_NOT_FOUND", "INVALID_CID", "PARSE");
        // Only the data sources the console granted to this account
        assertRefused(submit("SELECT 1", Map.of("X-Uqp-Data-Source", List.of("50"))), "PERMISSION_DENIED", "DATASOURCE_DENIED", "PERMISSION");
        // Read-only: writes, several statements, EXPLAIN ANALYZE and WITH ... DELETE
        for (String sql : List.of("DELETE FROM uqp_biz.daily_sales", "SELECT 1; DROP TABLE t", "EXPLAIN ANALYZE SELECT 1", "WITH x AS (SELECT 1) DELETE FROM t")) {
            assertRefused(submit(sql, Map.of("X-Uqp-Data-Source", List.of("48"))), "NOT_SUPPORTED", "READ_ONLY_MODE", "PARSE");
        }
        // Clients cannot lift the guard rule's run-time limit
        assertRefused(submit("SELECT 1", Map.of("X-Uqp-Data-Source", List.of("48"), "X-Trino-Session", List.of("query_max_run_time=1h"))),
                "NOT_SUPPORTED", "SESSION_PROPERTY_DENIED", "PARSE");

        Map<String, Object> rejected = audit.records("REJECTED").getLast();
        assertThat(rejected).containsEntry("entry", "serving").containsEntry("account", "svc_web_portal").containsEntry("cid", "48");
        assertThat(audit.records("REJECTED")).hasSize(8);
        assertThat(audit.records("SUBMITTED")).isEmpty();
    }

    @Test
    void anAdapterGroupWithoutAHealthyInstanceAnswers503AtOnce()
            throws Exception
    {
        doReturn(Optional.empty()).when(discovery).selectHealthyInstance(any());
        HttpServletRequest r = submit("SELECT 1", Map.of("X-Uqp-Data-Source", List.of("48")));
        assertThatThrownBy(() -> interceptor.beforeRoute(r))
                .isInstanceOfSatisfying(WebApplicationException.class, e -> {
                    assertThat(e.getResponse().getStatus()).isEqualTo(503);
                    assertThat(body(e)).containsEntry("code", "NO_HEALTHY_ADAPTER");
                });
        assertThat(audit.records("REJECTED").getLast()).containsEntry("stage", "FORWARD").containsEntry("reason", "NO_HEALTHY_ADAPTER");
        assertThat(r.getAttribute(UqpForwardJwtSigner.ATTR_VERIFIED_ACCOUNT)).isNull();
    }

    @Test
    void authenticationFailuresAreRecordedOnce()
    {
        AuthFailureException failure = new AuthFailureException(401, "REVOKED", "disabled", "10.0.0.5");
        when(authService.authenticateRequest(any())).thenThrow(failure);
        HttpServletRequest r = submit("SELECT 1", Map.of("X-Uqp-Data-Source", List.of("48")));
        assertThatThrownBy(() -> interceptor.beforeRoute(r))
                .isInstanceOfSatisfying(WebApplicationException.class, e -> assertThat(e.getResponse().getStatus()).isEqualTo(401));
        verify(authService).publishRejected(r, failure);
        assertThat(audit.records()).isEmpty();
    }

    @Test
    void aBackendRefusalOrAMissingAnswerIsAudited()
            throws Exception
    {
        HttpServletRequest busy = submit("SELECT 1", Map.of("X-Uqp-Data-Source", List.of("48")));
        RoutingDestination dest = interceptor.beforeRoute(busy).directDestination().orElseThrow();
        interceptor.onQuerySubmitted(busy, dest, 429, Optional.empty(), Optional.empty());
        assertThat(audit.records("REJECTED").getLast())
                .containsEntry("stage", "FORWARD").containsEntry("reason", "BACKEND_REJECTED").containsEntry("httpStatus", 429).containsEntry("entry", "serving");

        HttpServletRequest lost = submit("SELECT 1", Map.of("X-Uqp-Data-Source", List.of("48")));
        interceptor.beforeRoute(lost);
        interceptor.onQuerySubmitFailed(lost, Optional.of(dest), 502, new IllegalStateException("connection refused"));
        assertThat(audit.records("REJECTED").getLast()).containsEntry("reason", "FORWARD_FAILED").containsEntry("httpStatus", 502);
        assertThat(audit.records("SUBMITTED")).isEmpty();
    }

    @Test
    void theWebsiteEntryNeverTakesOrFreesASlot()
            throws Exception
    {
        // HLD 5.5 / 7: website queries hold no slot and no tenant quota. Even with a slot manager at hand, the website
        // entry never asks for one, and its answers, pages, heartbeats and cancels never touch one
        RedisQuotaManager quota = mock(RedisQuotaManager.class);
        UqpProxyInterceptor withQuota = new UqpProxyInterceptor(UqpConfig.fromProperties(Map.of("uqp.mode", "serving")), authService, discovery, audit, null, null, null, quota, store);
        String queryId = "20261201_101010_00001_dbsg1x0";
        HttpServletRequest r = submit("SELECT dt, gmv FROM uqp_biz.daily_sales", Map.of("X-Uqp-Data-Source", List.of("48")));
        RoutingDestination dest = withQuota.beforeRoute(r).directDestination().orElseThrow();
        withQuota.onQuerySubmitted(r, dest, 200, Optional.of(queryId), Optional.of(true));
        withQuota.onPaginationHeadPeek(queryId, Optional.of(true), 200);
        withQuota.onQueryHeartbeat(queryId);
        withQuota.onPaginationHeadPeek(queryId, Optional.of(false), 200);
        withQuota.onQueryCanceled(r, queryId);
        HttpServletRequest lost = submit("SELECT 1", Map.of("X-Uqp-Data-Source", List.of("10")));
        withQuota.beforeRoute(lost);
        withQuota.onQuerySubmitFailed(lost, Optional.of(dest), 502, new IllegalStateException("connection refused"));
        verifyNoInteractions(quota);
        assertThat(audit.records("SUBMITTED")).hasSize(1);
    }

    @Test
    void theSingleCoordinatorPolicyRejectsOnlyNewTrinoSubmissionsToMultipleUrls()
            throws Exception
    {
        interceptor = new UqpProxyInterceptor(UqpConfig.fromProperties(Map.of(
                "uqp.mode", "serving", "uqp.serving.trino-protocol.require-single-coordinator", "true")),
                authService, discovery, audit, null, null, null, null, store);
        when(store.getSnapshot()).thenReturn(snapshot(Map.of("trino-local-1", TRINO_URL, "trino-local-2", "http://other-trino:8080")));
        assertRefused(submit("SELECT 1", Map.of("X-Uqp-Data-Source", List.of("10"))),
                "NOT_SUPPORTED", "MULTIPLE_SERVING_TRINO_COORDINATORS", "FORWARD");
        assertThat(audit.records("REJECTED")).hasSize(1);
        assertThat(audit.records("SUBMITTED")).isEmpty();
        assertThat(interceptor.beforeRoute(submit("SELECT 1", Map.of("X-Uqp-Data-Source", List.of("48")))).directDestination())
                .hasValueSatisfying(d -> assertThat(d.clusterHost()).isEqualTo("http://10.1.1.1:8080"));
        String page = "/v1/statement/executing/20261201_000000_00002_k3x9q/y0f3a9c/2";
        assertThat(interceptor.beforeRoute(request("GET", page, "", Map.of())).abortNotFoundOnMissingQueryId()).isTrue();

        when(store.getSnapshot()).thenReturn(snapshot(Map.of("trino-local-1", TRINO_URL, "trino-local-2", TRINO_URL, "unused", "http://unused:8080")));
        assertThat(interceptor.beforeRoute(submit("SELECT 1", Map.of("X-Uqp-Data-Source", List.of("10")))).directDestination())
                .hasValueSatisfying(d -> assertThat(d.clusterHost()).isEqualTo(TRINO_URL));
        assertThat(interceptor.beforeRoute(request("GET", page, "", Map.of())).directDestination())
                .hasValueSatisfying(d -> assertThat(d.clusterHost()).isEqualTo(TRINO_URL));
    }

    @Test
    void ownerMissCannotFallThroughToTheWebsiteTrinoCluster()
            throws Exception
    {
        String id = "20261201_000000_00001_uqpa" + "ab".repeat(32) + "zdbsg1z";
        String path = "/v1/statement/executing/" + id + "/abc/1";
        for (boolean gone : List.of(false, true)) {
            OwnerRouteException failure = new OwnerRouteException(gone);
            org.mockito.Mockito.doThrow(failure).when(discovery).resolveDirectPodUrlByQueryId(id);
            for (String method : List.of("GET", "HEAD", "DELETE")) {
                assertThatThrownBy(() -> interceptor.beforeRoute(request(method, path, "", Map.of())))
                        .isInstanceOfSatisfying(WebApplicationException.class, e -> assertThat(e.getResponse().getStatus()).isEqualTo(failure.status()));
            }
        }
        assertThatThrownBy(() -> interceptor.beforeRoute(request("GET", path.replace("zdbsg1z", "_invalid"), "", Map.of())))
                .isInstanceOfSatisfying(WebApplicationException.class, e -> assertThat(e.getResponse().getStatus()).isEqualTo(410));
    }

    @Test
    void pagingFindsTheBackendWithoutQueryHistory()
            throws Exception
    {
        // An adapter query id names its pod
        String adapterPage = "/v1/statement/executing/20261201_000000_00001_dbsg1x0/abc123/1";
        when(discovery.resolveDirectPodUrlByQueryId("20261201_000000_00001_dbsg1x0")).thenReturn(Optional.of("http://uqp-db-adapter-serving-0.svc:8080"));
        assertThat(interceptor.beforeRoute(request("GET", adapterPage, "", Map.of())).directDestination())
                .hasValueSatisfying(d -> assertThat(d.clusterUri()).isEqualTo(URI.create("http://uqp-db-adapter-serving-0.svc:8080" + adapterPage)));

        // With one Trino cluster for the website, any pod can page a Trino query (there is no query_history here)
        String trinoPage = "/v1/statement/executing/20261201_000000_00002_k3x9q/y0f3a9c/2";
        HttpServletRequest page = request("HEAD", trinoPage, "", Map.of());
        // The query comes from the path, not from a query string naming another query
        when(page.getQueryString()).thenReturn("query_id=20261201_000000_00009_dbsg1x0");
        assertThat(interceptor.beforeRoute(page).directDestination())
                .hasValueSatisfying(d -> assertThat(d.clusterUri()).isEqualTo(URI.create(TRINO_URL + trinoPage + "?query_id=20261201_000000_00009_dbsg1x0")));

        // With two clusters, only the pod that took the query knows it (upstream's memory), else 404
        when(store.getSnapshot()).thenReturn(snapshot(Map.of("trino-local-1", TRINO_URL, "trino-local-2", "http://other-trino:8080")));
        InterceptResult unknown = interceptor.beforeRoute(request("GET", trinoPage, "", Map.of()));
        assertThat(unknown.directDestination()).isEmpty();
        assertThat(unknown.abortNotFoundOnMissingQueryId()).isTrue();
        assertThat(unknown.headersToRemove()).contains("X-Trino-Routing-Group");
    }

    @Test
    void rejectsConflictingDuplicateHeadersOnServingEntry()
            throws Exception
    {
        assertRefused(submit("SELECT 1", Map.of("X-Uqp-Data-Source", List.of("10", "48"))), "NOT_SUPPORTED", "DUPLICATE_HEADER", "PARSE");
        assertRefused(submit("SELECT 1", Map.of("X-Uqp-Data-Source", List.of("10"), "X-Trino-Catalog", List.of("tpch", "memory"))),
                "NOT_SUPPORTED", "DUPLICATE_HEADER", "PARSE");
        // Forbidden session property is still blocked while normal client memory hint is allowed when unset on RG
        assertRefused(submit("SELECT 1", Map.of("X-Uqp-Data-Source", List.of("10"), "X-Trino-Session", List.of("query_max_run_time=10h"))),
                "NOT_SUPPORTED", "SESSION_PROPERTY_DENIED", "PARSE");
        InterceptResult allowed = interceptor.beforeRoute(submit("SELECT 1", Map.of("X-Uqp-Data-Source", List.of("10"), "X-Trino-Session", List.of("query_max_memory=2GB"))));
        assertThat(allowed.headerOverrides().get("X-Trino-Session")).contains("query_max_memory=2GB").contains("query_max_run_time=5s");
    }

    // svc_web_portal may use 10 (Trino), 48 and 49 (MySQL) and 30 (Spark); 50 exists but is not granted
    private static ServingSnapshot snapshot(Map<String, String> trinoBackends)
    {
        Map<String, ServingDataSource> datasources = new HashMap<>(Map.of(
                "10", new ServingDataSource(EngineType.TRINO, null, "trino-local-1", Set.of("tpch", "memory")),
                "30", new ServingDataSource(EngineType.SPARK, "spark-serving-g1", null),
                "48", new ServingDataSource(EngineType.MYSQL, "db-serving-g1", null),
                "49", new ServingDataSource(EngineType.MYSQL, "db-serving-g1", null),
                "50", new ServingDataSource(EngineType.MYSQL, "db-serving-g1", null)));
        if (trinoBackends.containsKey("trino-local-2")) {
            datasources.put("11", new ServingDataSource(EngineType.TRINO, null, "trino-local-2", Set.of("tpch")));
        }
        return new ServingSnapshot(
                "live-1",
                List.of("0.0.0.0/0"),
                Map.of("svc_web_portal", new ServingAccount("ACTIVE", "SERVING")),
                Set.of(),
                Map.of(DB_GROUP.name(), DB_GROUP, SPARK_GROUP.name(), SPARK_GROUP),
                trinoBackends,
                datasources,
                Map.of("svc_web_portal", Set.of("10", "30", "48", "49")),
                Map.of(
                        "48", new ServingGuardRule(15, 10_000L, 20_971_520L, 16),
                        "*", new ServingGuardRule(5, 1_000L, 1_048_576L, 4)));
    }

    private static HttpServletRequest submit(String sql, Map<String, List<String>> headers)
    {
        return request("POST", "/v1/statement", sql, headers);
    }

    private void assertRefused(HttpServletRequest request, String errorName, String reason, String stage)
    {
        Map<String, Object> error = queryError(request);
        assertThat(error).containsEntry("errorName", errorName);
        assertThat(String.valueOf(error.get("message"))).startsWith("[" + reason + "]");
        assertThat(audit.records("REJECTED").getLast()).containsEntry("stage", stage).containsEntry("reason", reason).containsEntry("errorName", errorName);
        assertThat(request.getAttribute(UqpForwardJwtSigner.ATTR_VERIFIED_ACCOUNT)).isNull();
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
}
