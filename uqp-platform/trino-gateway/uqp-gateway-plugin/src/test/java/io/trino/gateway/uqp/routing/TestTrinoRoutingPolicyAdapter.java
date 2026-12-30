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
package io.trino.gateway.uqp.routing;

import com.sun.net.httpserver.HttpServer;
import io.airlift.http.client.HttpClientConfig;
import io.airlift.http.client.jetty.JettyHttpClient;
import io.airlift.units.Duration;
import io.trino.gateway.ha.config.RequestAnalyzerConfig;
import io.trino.gateway.ha.config.RulesExternalConfiguration;
import io.trino.gateway.ha.router.RoutingGroupSelector;
import io.trino.gateway.ha.router.TrinoQueryProperties;
import io.trino.gateway.ha.router.TrinoRequestUser;
import io.trino.gateway.ha.router.schema.RoutingSelectorResponse;
import io.trino.gateway.uqp.config.UqpConfig;
import io.trino.gateway.uqp.config.UqpConfig.TrinoRoutingSelectorMode;
import io.trino.gateway.uqp.config.UqpModels.AnalyticSnapshot;
import io.trino.gateway.uqp.config.UqpModels.QueryCeiling;
import io.trino.gateway.uqp.config.UqpModels.ResourceGroupMeta;
import io.trino.gateway.uqp.config.UqpModels.TenantConcurrencyPolicy;
import io.trino.gateway.uqp.config.UqpModels.TrinoRoutingPolicyMeta;
import io.trino.gateway.uqp.routing.TrinoRoutingPolicyAdapter.Context;
import io.trino.gateway.uqp.routing.TrinoRoutingPolicyAdapter.Selection;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static io.trino.gateway.ha.handler.HttpUtils.TRINO_QUERY_PROPERTIES;
import static io.trino.gateway.ha.handler.HttpUtils.TRINO_REQUEST_USER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

class TestTrinoRoutingPolicyAdapter
{
    @Test
    void offModeNeverInvokesSelector()
    {
        AtomicInteger calls = new AtomicInteger();
        RoutingGroupSelector selector = req -> {
            calls.incrementAndGet();
            return new RoutingSelectorResponse("bi_heavy");
        };
        TrinoRoutingPolicyAdapter adapter = new TrinoRoutingPolicyAdapter(UqpConfig.fromProperties(Map.of()), selector);

        Selection result = adapter.select(context(mockRequest(Map.of(), Map.of())));

        assertThat(calls.get()).isZero();
        assertThat(result.trinoGroup()).isEqualTo("bi_fast");
        assertThat(result.outcome()).isEqualTo("OFF");
        assertThat(result.applied()).isFalse();
        assertThat(result.auditInfo()).isNull();
        assertThat(adapter.invocations()).isZero();
    }

    @Test
    void shadowModeEvaluatesAsynchronouslyWithoutChangingRouting()
            throws Exception
    {
        CountDownLatch called = new CountDownLatch(1);
        AtomicReference<String> seenThread = new AtomicReference<>();
        AtomicReference<String> seenTenant = new AtomicReference<>();
        RoutingGroupSelector selector = req -> {
            seenThread.set(Thread.currentThread().getName());
            seenTenant.set(req.getHeader("X-Uqp-Tenant"));
            called.countDown();
            return new RoutingSelectorResponse("bi_heavy");
        };
        UqpConfig config = UqpConfig.fromProperties(Map.of("uqp.trino.routing-selector.mode", "shadow"));
        TrinoRoutingPolicyAdapter adapter = new TrinoRoutingPolicyAdapter(config, selector);
        try {
            Selection result = adapter.select(context(mockRequest(Map.of(), Map.of())));

            assertThat(result.trinoGroup()).isEqualTo("bi_fast");
            assertThat(result.outcome()).isEqualTo("SHADOW");
            assertThat(result.applied()).isFalse();
            assertThat(result.auditInfo()).containsEntry("mode", "SHADOW").containsEntry("outcome", "SHADOW");
            assertThat(called.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(seenThread.get()).startsWith("uqp-routing-shadow-");
            assertThat(seenTenant.get()).isEqualTo("bi");
            assertThat(adapter.shadowed()).isEqualTo(1);
            assertThat(adapter.applied()).isZero();
        }
        finally {
            adapter.shutdown();
        }
    }

    @Test
    void canaryModeRespectsPercentage()
    {
        AtomicInteger calls = new AtomicInteger();
        RoutingGroupSelector selector = req -> {
            calls.incrementAndGet();
            return new RoutingSelectorResponse("bi_heavy");
        };

        UqpConfig zero = UqpConfig.fromProperties(Map.of(
                "uqp.trino.routing-selector.mode", "canary",
                "uqp.trino.routing-selector.canary-percent", "0"));
        assertThat(new TrinoRoutingPolicyAdapter(zero, selector, () -> 0).select(context(mockRequest(Map.of(), Map.of()))).outcome())
                .isEqualTo("CANARY_SKIP");
        assertThat(calls.get()).isZero();

        UqpConfig half = UqpConfig.fromProperties(Map.of(
                "uqp.trino.routing-selector.mode", "canary",
                "uqp.trino.routing-selector.canary-percent", "50"));
        assertThat(new TrinoRoutingPolicyAdapter(half, selector, () -> 50).select(context(mockRequest(Map.of(), Map.of()))).outcome())
                .isEqualTo("CANARY_SKIP");
        assertThat(calls.get()).isZero();

        Selection sampled = new TrinoRoutingPolicyAdapter(half, selector, () -> 49).select(context(mockRequest(Map.of(), Map.of())));
        assertThat(sampled.outcome()).isEqualTo("APPLIED");
        assertThat(sampled.trinoGroup()).isEqualTo("bi_heavy");
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    void sanitizesSensitiveHeadersAndInjectsVerifiedUqpContext()
    {
        TrinoQueryProperties queryProps = new TrinoQueryProperties();
        HttpServletRequest raw = mockRequest(
                Map.of(
                        "Authorization", List.of("Bearer secret-token"),
                        "Cookie", List.of("session=secret"),
                        "Proxy-Authorization", List.of("Basic secret"),
                        "X-Forwarded-For", List.of("1.2.3.4"),
                        "X-Trino-User", List.of("spoofed-user"),
                        "X-Trino-Routing-Group", List.of("risk_dedicated"),
                        "X-Trino-Client-Tags", List.of("uqp.tenant=risk,spoof=1"),
                        "X-Uqp-Tenant", List.of("risk"),
                        "X-Trino-Source", List.of("bd-cli")),
                Map.of(
                        TRINO_QUERY_PROPERTIES, queryProps,
                        TRINO_REQUEST_USER, new TrinoRequestUser(Optional.of("spoofed-user"), null),
                        "uqp.pendingSlotId", "p_secret"));

        AtomicReference<HttpServletRequest> captured = new AtomicReference<>();
        RoutingGroupSelector selector = req -> {
            captured.set(req);
            return new RoutingSelectorResponse("bi_fast");
        };
        UqpConfig config = UqpConfig.fromProperties(Map.of("uqp.trino.routing-selector.mode", "active"));
        new TrinoRoutingPolicyAdapter(config, selector).select(context(raw));

        HttpServletRequest seen = captured.get();
        assertThat(seen).isNotNull();
        assertThat(seen.getHeader("Authorization")).isNull();
        assertThat(seen.getHeader("Cookie")).isNull();
        assertThat(seen.getHeader("Proxy-Authorization")).isNull();
        assertThat(seen.getHeader("X-Forwarded-For")).isNull();
        assertThat(seen.getHeader("X-Trino-Source")).isEqualTo("bd-cli");
        assertThat(seen.getHeader("X-Trino-User")).isEqualTo("alice");
        assertThat(seen.getHeader("X-Trino-Routing-Group")).isEqualTo("bi_fast");
        assertThat(seen.getHeader("X-Trino-Client-Tags")).isEqualTo("app=dash,uqp.rg=bi_default,uqp.tenant=bi,uqp.wl=ADHOC,uqp.ds=10");
        assertThat(seen.getHeader("X-Uqp-Tenant")).isEqualTo("bi");
        assertThat(seen.getHeader("X-Uqp-Resource-Group")).isEqualTo("bi_default");
        assertThat(seen.getHeader("X-Uqp-Workload")).isEqualTo("ADHOC");
        assertThat(seen.getHeader("X-Uqp-Data-Source")).isEqualTo("10");
        assertThat(seen.getHeader("X-Uqp-Allowed-Routing-Groups")).isEqualTo("bi_fast,bi_heavy");
        assertThat(seen.getRemoteUser()).isEqualTo("alice");
        assertThat(seen.getSession(false)).isNull();
        assertThat(seen.getAttribute(TRINO_QUERY_PROPERTIES)).isSameAs(queryProps);
        assertThat(((TrinoRequestUser) seen.getAttribute(TRINO_REQUEST_USER)).getUser()).contains("alice");
        assertThat(seen.getAttribute("uqp.pendingSlotId")).isNull();
    }

    @Test
    void activeModeAppliesAllowedGroupTighterLimitsAndSafeTags()
    {
        RoutingGroupSelector selector = req -> new RoutingSelectorResponse(
                "bi_heavy",
                Map.of(
                        "X-Trino-Session", "query_max_run_time=60s,query_max_cpu_time=30s,query_max_scan_physical_bytes=500MB,query_max_memory=256MB",
                        "X-Trino-Client-Tags", "tier=heavy,routed_by=agent",
                        "X-Trino-User", "evil",
                        "Authorization", "Bearer injected"));
        UqpConfig config = UqpConfig.fromProperties(Map.of("uqp.trino.routing-selector.mode", "active"));
        TrinoRoutingPolicyAdapter adapter = new TrinoRoutingPolicyAdapter(config, selector);

        Selection result = adapter.select(context(mockRequest(Map.of(), Map.of())));

        assertThat(result.applied()).isTrue();
        assertThat(result.outcome()).isEqualTo("APPLIED");
        assertThat(result.trinoGroup()).isEqualTo("bi_heavy");
        assertThat(result.tighterLimits()).containsExactlyInAnyOrderEntriesOf(Map.of(
                "query_max_run_time", "60s",
                "query_max_cpu_time", "30s",
                "query_max_scan_physical_bytes", "500MB",
                "query_max_memory", "256MB"));
        assertThat(result.extraClientTags()).containsExactly("tier=heavy", "routed_by=agent");
        assertThat(result.auditInfo()).containsEntry("outcome", "APPLIED")
                .containsEntry("selectedGroup", "bi_heavy")
                .containsEntry("proposedGroup", "bi_heavy");
        @SuppressWarnings("unchecked")
        List<String> ignored = (List<String>) result.auditInfo().get("ignoredHeaders");
        assertThat(ignored).containsExactlyInAnyOrder("X-Trino-User", "Authorization");
        assertThat(adapter.applied()).isEqualTo(1);
    }

    @Test
    void guardrailRejectsCrossTenantOrUnknownRoutingGroup()
    {
        RoutingGroupSelector selector = req -> new RoutingSelectorResponse("risk_dedicated");
        UqpConfig config = UqpConfig.fromProperties(Map.of("uqp.trino.routing-selector.mode", "active"));
        TrinoRoutingPolicyAdapter adapter = new TrinoRoutingPolicyAdapter(config, selector);

        Selection result = adapter.select(context(mockRequest(Map.of(), Map.of())));

        assertThat(result.applied()).isFalse();
        assertThat(result.outcome()).isEqualTo("GUARDRAIL_REJECTED");
        assertThat(result.trinoGroup()).isEqualTo("bi_fast");
        assertThat(result.auditInfo()).containsEntry("reason", "ROUTING_GROUP_NOT_ALLOWED")
                .containsEntry("proposedGroup", "risk_dedicated");
        assertThat(adapter.guardrailRejections()).isEqualTo(1);
    }

    @Test
    void guardrailRejectsLoosenedOrForbiddenSessionLimitsAndReservedTags()
    {
        UqpConfig config = UqpConfig.fromProperties(Map.of("uqp.trino.routing-selector.mode", "active"));

        for (Map.Entry<String, Map<String, String>> badCase : List.of(
                Map.entry("LIMIT_LOOSENED", Map.of("X-Trino-Session", "query_max_run_time=300s")),
                Map.entry("LIMIT_LOOSENED", Map.of("X-Trino-Session", "query_max_memory=1GB")),
                Map.entry("INVALID_LIMIT_VALUE", Map.of("X-Trino-Session", "query_max_cpu_time=0s")),
                Map.entry("INVALID_LIMIT_VALUE", Map.of("X-Trino-Session", "query_max_memory=not_a_size")),
                Map.entry("SESSION_PROPERTY_NOT_ALLOWED", Map.of("X-Trino-Session", "resource_overcommit=true")),
                Map.entry("SESSION_PROPERTY_NOT_ALLOWED", Map.of("X-Trino-Session", "uqp_secret=1")),
                Map.entry("INVALID_SESSION_HEADER", Map.of("X-Trino-Session", "broken_item")),
                Map.entry("RESERVED_TAG_NOT_ALLOWED", Map.of("X-Trino-Client-Tags", "ok=1,uqp.rg=other")))) {
            TrinoRoutingPolicyAdapter adapter = new TrinoRoutingPolicyAdapter(
                    config,
                    req -> new RoutingSelectorResponse("bi_heavy", badCase.getValue()));

            Selection result = adapter.select(context(mockRequest(Map.of(), Map.of())));

            assertThat(result.applied()).as("case %s", badCase.getValue()).isFalse();
            assertThat(result.outcome()).isEqualTo("GUARDRAIL_REJECTED");
            assertThat(result.trinoGroup()).isEqualTo("bi_fast");
            assertThat(result.tighterLimits()).isEmpty();
            assertThat(result.extraClientTags()).isEmpty();
            assertThat(result.auditInfo()).containsEntry("reason", badCase.getKey());
            assertThat(adapter.guardrailRejections()).isEqualTo(1);
        }
    }

    @Test
    void selectorExceptionFallsBackSafelyToStaticGroup()
    {
        RoutingGroupSelector failing = req -> {
            throw new WebApplicationException(Response.status(400).entity("bad").build());
        };
        UqpConfig config = UqpConfig.fromProperties(Map.of("uqp.trino.routing-selector.mode", "active"));
        TrinoRoutingPolicyAdapter adapter = new TrinoRoutingPolicyAdapter(config, failing);

        Selection result = adapter.select(context(mockRequest(Map.of(), Map.of())));

        assertThat(result.applied()).isFalse();
        assertThat(result.outcome()).isEqualTo("FALLBACK_ERROR");
        assertThat(result.trinoGroup()).isEqualTo("bi_fast");
        assertThat(result.auditInfo()).containsEntry("reason", "WebApplicationException");
        assertThat(adapter.fallbacks()).isEqualTo(1);
    }

    @Test
    void reusesNativeTrinoGatewayFileBasedRoutingGroupSelector(@TempDir Path dir)
            throws Exception
    {
        Path rulesFile = dir.resolve("routing_rules.yml");
        Files.writeString(rulesFile, """
                ---
                name: "bi-etl-to-heavy"
                description: "Route BI ETL queries to BI heavy cluster"
                priority: 1
                condition: 'request.getHeader("X-Uqp-Tenant") == "bi" && request.getHeader("X-Uqp-Workload") == "ETL"'
                actions:
                  - 'result.put("routingGroup", "bi_heavy")'
                """, StandardCharsets.UTF_8);

        RoutingGroupSelector nativeFileSelector = RoutingGroupSelector.byRoutingRulesEngine(
                rulesFile.toString(),
                new Duration(1, TimeUnit.MINUTES),
                new RequestAnalyzerConfig());
        UqpConfig config = UqpConfig.fromProperties(Map.of("uqp.trino.routing-selector.mode", "active"));
        TrinoRoutingPolicyAdapter adapter = new TrinoRoutingPolicyAdapter(config, nativeFileSelector);

        Context etlCtx = new Context(
                mockRequest(Map.of("Authorization", List.of("Bearer secret")), Map.of()),
                "svc_etl",
                "bi",
                "ETL",
                "10",
                "bi_default",
                "bi_fast",
                Set.of("bi_fast", "bi_heavy"),
                List.of("uqp.rg=bi_default", "uqp.tenant=bi", "uqp.wl=ETL", "uqp.ds=10"),
                Map.of("query_max_run_time", "120s"));

        Selection result = adapter.select(etlCtx);

        assertThat(result.applied()).isTrue();
        assertThat(result.trinoGroup()).isEqualTo("bi_heavy");
        assertThat(result.outcome()).isEqualTo("APPLIED");
    }

    @Test
    void reusesNativeTrinoGatewayExternalRoutingGroupSelector()
            throws Exception
    {
        AtomicReference<String> seenAuthHeader = new AtomicReference<>();
        AtomicReference<String> seenTenantHeader = new AtomicReference<>();
        AtomicReference<String> seenAllowedGroupsHeader = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/route", exchange -> {
            seenAuthHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            seenTenantHeader.set(exchange.getRequestHeaders().getFirst("X-Uqp-Tenant"));
            seenAllowedGroupsHeader.set(exchange.getRequestHeaders().getFirst("X-Uqp-Allowed-Routing-Groups"));
            byte[] resp = """
                    {
                      "routingGroup": "bi_heavy",
                      "errors": [],
                      "externalHeaders": {
                        "x-trino-session": "query_max_run_time=60s",
                        "x-trino-client-tags": "agent_routed",
                        "x-trino-user": "evil"
                      }
                    }
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.start();
        try (JettyHttpClient httpClient = new JettyHttpClient(new HttpClientConfig())) {
            RulesExternalConfiguration externalCfg = new RulesExternalConfiguration();
            externalCfg.setUrlPath("http://127.0.0.1:" + server.getAddress().getPort() + "/route");
            externalCfg.setExcludeHeaders(List.of());
            externalCfg.setPropagateErrors(false);

            RoutingGroupSelector nativeExternalSelector = RoutingGroupSelector.byRoutingExternal(
                    httpClient,
                    externalCfg,
                    new RequestAnalyzerConfig());
            UqpConfig config = UqpConfig.fromProperties(Map.of("uqp.trino.routing-selector.mode", "active"));
            TrinoRoutingPolicyAdapter adapter = new TrinoRoutingPolicyAdapter(config, nativeExternalSelector);

            HttpServletRequest raw = mockRequest(
                    Map.of("Authorization", List.of("Bearer top-secret"), "X-Trino-Source", List.of("bd-cli")),
                    Map.of());
            Selection result = adapter.select(context(raw));

            assertThat(seenAuthHeader.get()).isNull();
            assertThat(seenTenantHeader.get()).isEqualTo("bi");
            assertThat(seenAllowedGroupsHeader.get()).isEqualTo("bi_fast,bi_heavy");
            assertThat(result.applied()).isTrue();
            assertThat(result.trinoGroup()).isEqualTo("bi_heavy");
            assertThat(result.tighterLimits()).containsEntry("query_max_run_time", "60s");
            assertThat(result.extraClientTags()).containsExactly("agent_routed");
            @SuppressWarnings("unchecked")
            List<String> ignored = (List<String>) result.auditInfo().get("ignoredHeaders");
            assertThat(ignored).containsExactly("x-trino-user");
        }
        finally {
            server.stop(0);
        }
    }

    @Test
    void allowedTrinoGroupsOnlyIncludesCurrentTenantGroups()
    {
        AnalyticSnapshot snap = new AnalyticSnapshot(
                Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(),
                Set.of(), Map.of(), Map.of(),
                Map.of(
                        "bi_default", rg("bi_default", "bi", "bi_fast"),
                        "bi_batch", rg("bi_batch", "bi", "bi_heavy"),
                        "risk_default", rg("risk_default", "risk", "risk_dedicated"),
                        "pub_default", rg("pub_default", "public", "adhoc")),
                List.of(), List.of(), Map.of(), Map.of(), List.of(), List.of(),
                Map.of(), Map.of(), QueryCeiling.NONE,
                TenantConcurrencyPolicy.EMPTY, TrinoRoutingPolicyMeta.DEFAULT,
                Map.of("bi", Set.of("bi_fast", "bi_heavy", "bi_vip_pool")),
                Map.of());

        assertThat(TrinoRoutingPolicyAdapter.allowedTrinoGroups(snap, "bi", "bi_fast"))
                .containsExactlyInAnyOrder("bi_fast", "bi_heavy", "bi_vip_pool");
        assertThat(TrinoRoutingPolicyAdapter.allowedTrinoGroups(snap, "risk", "risk_dedicated"))
                .containsExactly("risk_dedicated");
    }

    @Test
    void hotReloadedDynamicPolicyOverridesStaticOffAndPropagatesVipTier()
            throws Exception
    {
        AtomicReference<String> seenVip = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/dynamic", exchange -> {
            seenVip.set(exchange.getRequestHeaders().getFirst("X-Uqp-Vip-Tier"));
            byte[] resp = "{\"routingGroup\":\"bi_heavy\",\"errors\":[],\"externalHeaders\":{}}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.start();
        TrinoRoutingPolicyAdapter adapter = new TrinoRoutingPolicyAdapter(UqpConfig.fromProperties(Map.of()), null);
        try {
            TrinoRoutingPolicyMeta dynamicPolicy = new TrinoRoutingPolicyMeta(
                    TrinoRoutingSelectorMode.ACTIVE,
                    100,
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/dynamic",
                    1000);
            Context ctx = new Context(
                    mockRequest(Map.of(), Map.of()),
                    "alice", "bi", "ADHOC", "10", "bi_default", "bi_fast",
                    Set.of("bi_fast", "bi_heavy"),
                    List.of("uqp.rg=bi_default", "uqp.tenant=bi", "uqp.vip=P0"),
                    Map.of("query_max_run_time", "120s"),
                    dynamicPolicy,
                    "P0");

            Selection result = adapter.select(ctx);

            assertThat(result.applied()).isTrue();
            assertThat(result.trinoGroup()).isEqualTo("bi_heavy");
            assertThat(seenVip.get()).isEqualTo("P0");
        }
        finally {
            adapter.shutdown();
            server.stop(0);
        }
    }

    @Test
    void offModeWithInvalidExternalUrlNeverInitializesSelector()
    {
        TrinoRoutingPolicyAdapter adapter = new TrinoRoutingPolicyAdapter(UqpConfig.fromProperties(Map.of()), null);
        try {
            TrinoRoutingPolicyMeta offPolicy = new TrinoRoutingPolicyMeta(
                    TrinoRoutingSelectorMode.OFF,
                    0,
                    "://not-a-valid-uri",
                    1000);
            Context ctx = new Context(
                    mockRequest(Map.of(), Map.of()),
                    "alice", "bi", "ADHOC", "10", "bi_default", "bi_fast",
                    Set.of("bi_fast", "bi_heavy"),
                    List.of("uqp.rg=bi_default"),
                    Map.of("query_max_run_time", "120s"),
                    offPolicy,
                    null);

            Selection result = adapter.select(ctx);

            assertThat(result.outcome()).isEqualTo("OFF");
            assertThat(result.applied()).isFalse();
            assertThat(result.trinoGroup()).isEqualTo("bi_fast");
            assertThat(adapter.fallbacks()).isZero();
        }
        finally {
            adapter.shutdown();
        }
    }

    @Test
    void operatorConfiguredDbOffOverridesStaticActiveMode()
    {
        UqpConfig config = UqpConfig.fromProperties(Map.of("uqp.trino.routing-selector.mode", "active"));
        RoutingGroupSelector selector = req -> new RoutingSelectorResponse("bi_heavy");
        TrinoRoutingPolicyAdapter adapter = new TrinoRoutingPolicyAdapter(config, selector);
        try {
            // System seed OFF row keeps static ACTIVE enabled
            assertThat(adapter.isEnabled(TrinoRoutingPolicyMeta.DEFAULT)).isTrue();
            // Explicit operator OFF kill-switch overrides static ACTIVE
            TrinoRoutingPolicyMeta operatorOff = new TrinoRoutingPolicyMeta(TrinoRoutingSelectorMode.OFF, 0, "", 150, true);
            assertThat(adapter.isEnabled(operatorOff)).isFalse();
            Context ctx = new Context(
                    mockRequest(Map.of(), Map.of()),
                    "alice", "bi", "ADHOC", "10", "bi_default", "bi_fast",
                    Set.of("bi_fast", "bi_heavy"),
                    List.of("uqp.rg=bi_default"),
                    Map.of("query_max_run_time", "120s"),
                    operatorOff,
                    null);
            Selection res = adapter.select(ctx);
            assertThat(res.outcome()).isEqualTo("OFF");
            assertThat(res.trinoGroup()).isEqualTo("bi_fast");
        }
        finally {
            adapter.shutdown();
        }
    }

    @Test
    void invalidDynamicExternalUrlFallsBackSafelyWithoutCrashing()
    {
        TrinoRoutingPolicyAdapter adapter = new TrinoRoutingPolicyAdapter(UqpConfig.fromProperties(Map.of()), null);
        try {
            TrinoRoutingPolicyMeta badPolicy = new TrinoRoutingPolicyMeta(
                    TrinoRoutingSelectorMode.ACTIVE,
                    100,
                    "http://[::1/bad url",
                    1000);
            Context ctx = new Context(
                    mockRequest(Map.of(), Map.of()),
                    "alice", "bi", "ADHOC", "10", "bi_default", "bi_fast",
                    Set.of("bi_fast", "bi_heavy"),
                    List.of("uqp.rg=bi_default"),
                    Map.of("query_max_run_time", "120s"),
                    badPolicy,
                    null);

            Selection result = adapter.select(ctx);

            assertThat(result.outcome()).isEqualTo("FALLBACK_ERROR");
            assertThat(result.applied()).isFalse();
            assertThat(result.trinoGroup()).isEqualTo("bi_fast");
            assertThat(adapter.fallbacks()).isEqualTo(1);
        }
        finally {
            adapter.shutdown();
        }
    }

    @Test
    void sanitizedRequestSnapshotsMetadataAndBlocksCookiesAndBodyAfterReset()
            throws Exception
    {
        String rfc1123 = "Wed, 21 Oct 2015 07:28:00 GMT";
        HttpServletRequest raw = mockRequest(
                Map.of(
                        "Authorization", List.of("Bearer secret"),
                        "Cookie", List.of("sid=secret"),
                        "X-Custom-Int", List.of("42"),
                        "If-Modified-Since", List.of(rfc1123)),
                Map.of());
        when(raw.getCookies()).thenReturn(new Cookie[] {new Cookie("sid", "secret")});
        when(raw.getScheme()).thenReturn("https");
        when(raw.getServerName()).thenReturn("gw.internal");
        when(raw.getServerPort()).thenReturn(8443);
        when(raw.getRequestURL()).thenReturn(new StringBuffer("https://gw.internal:8443/v1/statement"));
        when(raw.isSecure()).thenReturn(true);

        CountDownLatch proceed = new CountDownLatch(1);
        CountDownLatch inspected = new CountDownLatch(1);
        AtomicReference<Throwable> error = new AtomicReference<>();
        AtomicReference<HttpServletRequest> captured = new AtomicReference<>();

        RoutingGroupSelector selector = req -> {
            try {
                if (!proceed.await(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("timed out waiting for servlet reset");
                }
                captured.set(req);
                assertThat(req.getCookies()).isNull();
                assertThat(req.getScheme()).isEqualTo("https");
                assertThat(req.getServerName()).isEqualTo("gw.internal");
                assertThat(req.getServerPort()).isEqualTo(8443);
                assertThat(req.isSecure()).isTrue();
                assertThat(req.getRequestURL().toString()).isEqualTo("https://gw.internal:8443/v1/statement");
                assertThat(req.getIntHeader("X-Custom-Int")).isEqualTo(42);
                assertThat(req.getIntHeader("Authorization")).isEqualTo(-1);
                assertThat(req.getDateHeader("If-Modified-Since"))
                        .isEqualTo(ZonedDateTime.parse(rfc1123, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli());
                assertThat(req.getDateHeader("Cookie")).isEqualTo(-1L);
                assertThat(req.getInputStream().read()).isEqualTo(-1);
                assertThat(req.getReader().readLine()).isNull();
            }
            catch (Throwable t) {
                error.set(t);
            }
            finally {
                inspected.countDown();
            }
            return new RoutingSelectorResponse("bi_heavy");
        };

        UqpConfig config = UqpConfig.fromProperties(Map.of("uqp.trino.routing-selector.mode", "shadow"));
        TrinoRoutingPolicyAdapter adapter = new TrinoRoutingPolicyAdapter(config, selector);
        try {
            Selection result = adapter.select(context(raw));
            assertThat(result.outcome()).isEqualTo("SHADOW");

            // Simulate Jetty recycling the servlet request before the async shadow thread runs
            reset(raw);
            when(raw.getScheme()).thenThrow(new IllegalStateException("recycled"));
            when(raw.getServerName()).thenThrow(new IllegalStateException("recycled"));
            when(raw.getServerPort()).thenThrow(new IllegalStateException("recycled"));
            when(raw.getCookies()).thenThrow(new IllegalStateException("recycled"));
            when(raw.getHeader(anyString())).thenThrow(new IllegalStateException("recycled"));
            when(raw.getInputStream()).thenThrow(new IllegalStateException("recycled"));
            when(raw.getReader()).thenThrow(new IllegalStateException("recycled"));

            proceed.countDown();
            assertThat(inspected.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(error.get()).isNull();
            assertThat(captured.get()).isNotNull();
        }
        finally {
            adapter.shutdown();
        }
    }

    private static Context context(HttpServletRequest request)
    {
        return new Context(
                request,
                "alice",
                "bi",
                "ADHOC",
                "10",
                "bi_default",
                "bi_fast",
                Set.of("bi_fast", "bi_heavy"),
                List.of("app=dash", "uqp.rg=bi_default", "uqp.tenant=bi", "uqp.wl=ADHOC", "uqp.ds=10"),
                Map.of(
                        "query_max_run_time", "120s",
                        "query_max_cpu_time", "60s",
                        "query_max_scan_physical_bytes", "1073741824B",
                        "query_max_memory", "536870912B"));
    }

    private static ResourceGroupMeta rg(String name, String tenant, String trinoGroup)
    {
        return new ResourceGroupMeta(name, tenant, false, 10, 3,
                null, null, null, null, null, null, null, null,
                120, 60, 1_073_741_824L, 536_870_912L, 180, trinoGroup, null);
    }

    private static HttpServletRequest mockRequest(Map<String, List<String>> headers, Map<String, Object> attributes)
    {
        Map<String, List<String>> byName = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        byName.putAll(headers);
        Map<String, Object> attrs = new LinkedHashMap<>(attributes);
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getMethod()).thenReturn("POST");
        when(request.getRequestURI()).thenReturn("/v1/statement");
        when(request.getRemoteAddr()).thenReturn("10.0.0.5");
        when(request.getRemoteHost()).thenReturn("10.0.0.5");
        when(request.getParameterMap()).thenReturn(Map.of());
        when(request.getHeaderNames()).thenAnswer(_ -> Collections.enumeration(byName.keySet()));
        when(request.getHeader(anyString())).thenAnswer(inv -> {
            List<String> values = byName.get(inv.<String>getArgument(0));
            return values == null || values.isEmpty() ? null : values.getFirst();
        });
        when(request.getHeaders(anyString())).thenAnswer(inv -> Collections.enumeration(byName.getOrDefault(inv.<String>getArgument(0), List.of())));
        when(request.getAttributeNames()).thenAnswer(_ -> Collections.enumeration(attrs.keySet()));
        when(request.getAttribute(anyString())).thenAnswer(inv -> attrs.get(inv.<String>getArgument(0)));
        return request;
    }
}
