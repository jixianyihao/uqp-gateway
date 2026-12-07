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

import com.sun.net.httpserver.HttpServer;
import io.trino.gateway.ha.router.QueryHistoryManager;
import io.trino.gateway.uqp.UqpTestSupport.RecordingAuditPublisher;
import io.trino.gateway.uqp.UqpTestSupport.TestingKeys;
import io.trino.gateway.uqp.auth.UqpAuthService;
import io.trino.gateway.uqp.auth.UqpForwardJwtSigner;
import io.trino.gateway.uqp.config.UqpAnalyticConfigStore;
import io.trino.gateway.uqp.config.UqpConfig;
import io.trino.gateway.uqp.config.UqpModels.AnalyticSnapshot;
import io.trino.gateway.uqp.quota.RedisQuotaManager;
import io.trino.gateway.uqp.routing.HeadlessAdapterDiscovery;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static io.trino.gateway.uqp.UqpTestSupport.analyticSnapshot;
import static io.trino.gateway.uqp.UqpTestSupport.bearer;
import static io.trino.gateway.uqp.UqpTestSupport.createKeys;
import static io.trino.gateway.uqp.UqpTestSupport.request;
import static io.trino.gateway.uqp.UqpTestSupport.serviceAccount;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class TestUqpPlatformResource
{
    @TempDir
    static Path tempDir;
    private static TestingKeys keys;

    private RecordingAuditPublisher audit;
    private RedisQuotaManager quota;
    private UqpPlatformResource resource;

    @BeforeAll
    static void createKeyFiles()
            throws Exception
    {
        keys = createKeys(tempDir);
    }

    @BeforeEach
    void createResource()
    {
        UqpConfig config = UqpConfig.fromProperties(Map.of(
                "uqp.auth.service-token.key-dir", keys.consoleKeyDir().toString(),
                "uqp.forward-sign.key-dir", keys.signKeyDir().toString()));
        AnalyticSnapshot snapshot = analyticSnapshot(
                Map.of("svc_uqp_console", serviceAccount("svc_uqp_console", "CONSOLE", true), "svc_etl", serviceAccount("svc_etl", "ETL", true)),
                Set.of(),
                Map.of(),
                Map.of(),
                List.of("0.0.0.0/0"));
        UqpAnalyticConfigStore store = mock(UqpAnalyticConfigStore.class);
        when(store.getSnapshot()).thenReturn(snapshot);
        audit = new RecordingAuditPublisher();
        quota = mock(RedisQuotaManager.class);
        resource = new UqpPlatformResource(new UqpAuthService(config, store, null, null, audit), null, quota);
    }

    @Test
    void resetAcceptsOnlyKnownMetersAndWindows()
    {
        HttpServletRequest console = console("/uqp/v1/usage/reset");

        assertError(resource.resetUsage(console, Map.of("rg", "rg_default", "meter", "foo")), 400, "BAD_REQUEST");
        assertError(resource.resetUsage(console, Map.of("rg", "rg_default", "days", 3)), 400, "BAD_REQUEST");
        assertError(resource.resetUsage(console, Map.of("rg", "rg_default", "days", "7")), 400, "BAD_REQUEST");
        assertError(resource.resetUsage(console, Map.of("rg", "rg_default", "scope", "30d")), 400, "BAD_REQUEST");
        assertError(resource.resetUsage(console, Map.of("meter", "cpu")), 400, "BAD_REQUEST");
        verifyNoInteractions(quota);
    }

    @Test
    void resetClearsTheRequestedWindow()
    {
        HttpServletRequest console = console("/uqp/v1/usage/reset");
        when(quota.resetUsage("rg_default", "alice", "cpu", 1)).thenReturn(1234L);

        // The console forwards this body unchanged (verify-all-e2e.py, phase e2)
        Response cleared = resource.resetUsage(console, Map.of("rg", "rg_default", "account", "alice", "meter", "cpu", "scope", "1d", "reason", "e2e-reset"));
        assertThat(cleared.getStatus()).isEqualTo(200);
        assertThat(entity(cleared)).containsEntry("clearedMs", 1234L).containsEntry("days", 1);

        resource.resetUsage(console, Map.of("resourceGroup", "rg_vip", "meter", "spark", "days", 7));
        verify(quota).resetUsage("rg_vip", "", "spark", 7);
        resource.resetUsage(console, Map.of("rg", "rg_team", "scope", "7D"));
        verify(quota).resetUsage("rg_team", "", "cpu", 7);
    }

    @Test
    void resetDistinguishesFailedPreflightFromAnUnknownOutcome()
    {
        HttpServletRequest console = console("/uqp/v1/usage/reset");
        when(quota.resetUsage("rg_default", "", "cpu", 1)).thenThrow(new RedisQuotaManager.ResetDataException())
                .thenThrow(new RedisQuotaManager.ResetUnconfirmedException(new RuntimeException("private test connection detail")));
        assertError(resource.resetUsage(console, Map.of("rg", "rg_default")), 503, "RESET_INVALID_DATA");
        Response unknown = resource.resetUsage(console, Map.of("rg", "rg_default"));
        assertError(unknown, 503, "RESET_UNCONFIRMED");
        assertThat(entity(unknown).toString()).doesNotContain("private test connection detail");
    }

    @Test
    void redisFailuresAnswer503WithAMessage()
    {
        when(quota.resetUsage(anyString(), anyString(), anyString(), anyInt())).thenThrow(new IllegalStateException());
        when(quota.queryUsage(any(), any(), any(), any())).thenThrow(new RuntimeException((String) null));

        Response reset = resource.resetUsage(console("/uqp/v1/usage/reset"), Map.of("rg", "rg_default"));
        assertError(reset, 503, "USAGE_UNAVAILABLE");
        assertThat(entity(reset).get("message")).isNotNull();

        Response usage = resource.getUsage(console("/uqp/v1/usage"), "rg_default", null, "alice", null, null);
        assertError(usage, 503, "USAGE_UNAVAILABLE");
    }

    @Test
    void tenantUsageAnswersTheRunningQueriesPerEngine()
    {
        // LLD 2.8: GET /uqp/v1/usage?tenant=<id> -> {"tenant","trinoConcurrency","sparkConcurrency"}
        when(quota.tenantUsage("bi")).thenReturn(Map.of("tenant", "bi", "trinoConcurrency", 3L, "sparkConcurrency", 1L));
        when(quota.queryUsage(null, null, null, null)).thenReturn(Map.of());
        Response usage = resource.getUsage(console("/uqp/v1/usage"), null, null, null, null, "bi");
        assertThat(usage.getStatus()).isEqualTo(200);
        assertThat(entity(usage)).isEqualTo(Map.of("tenant", "bi", "trinoConcurrency", 3L, "sparkConcurrency", 1L));

        assertError(resource.getUsage(console("/uqp/v1/usage"), null, null, null, null, " "), 400, "BAD_REQUEST");
        when(quota.tenantUsage("ops")).thenThrow(new IllegalStateException("Redis down"));
        assertError(resource.getUsage(console("/uqp/v1/usage"), null, null, null, null, "ops"), 503, "USAGE_UNAVAILABLE");
        // Only the console's account may ask
        Response etl = resource.getUsage(request("GET", "/uqp/v1/usage", "10.244.1.5", bearer(keys.sign(keys.consoleToken("svc_etl")))), null, null, null, null, "bi");
        assertError(etl, 403, "ADMIN_ONLY");
    }

    @Test
    void releaseNeedsAQueryId()
    {
        HttpServletRequest console = console("/uqp/v1/slots/release");
        when(quota.isEnabled()).thenReturn(true);

        Response byAccount = resource.releaseSlot(console, Map.of("account", "alice"));
        assertError(byAccount, 400, "BAD_REQUEST");
        assertThat(String.valueOf(entity(byAccount).get("message"))).contains("queryId");

        Response released = resource.releaseSlot(console, Map.of("queryId", "20261201_101500_00042_abcde"));
        assertThat(released.getStatus()).isEqualTo(200);
        verify(quota).releaseSlot("20261201_101500_00042_abcde", false);
    }

    @Test
    void releaseSaysWhetherASlotWasFreed()
    {
        // "released" is what Redis did, never a constant true, and a Redis failure is a 503 with a message
        HttpServletRequest console = console("/uqp/v1/slots/release");
        when(quota.isEnabled()).thenReturn(true);
        when(quota.releaseSlot("20261201_101500_00042_abcde", false)).thenReturn(true);
        when(quota.releaseSlot("20261201_101500_00044_abcde", false)).thenThrow(new RuntimeException((String) null));

        Response freed = resource.releaseSlot(console, Map.of("queryId", "20261201_101500_00042_abcde"));
        assertThat(freed.getStatus()).isEqualTo(200);
        assertThat(entity(freed)).containsEntry("released", true).doesNotContainKey("message");

        Response nothingHeld = resource.releaseSlot(console, Map.of("queryId", "20261201_101500_00043_abcde"));
        assertThat(nothingHeld.getStatus()).isEqualTo(200);
        assertThat(entity(nothingHeld)).containsEntry("released", false).containsKey("message");

        Response redisDown = resource.releaseSlot(console, Map.of("queryId", "20261201_101500_00044_abcde"));
        assertError(redisDown, 503, "USAGE_UNAVAILABLE");
        assertThat(entity(redisDown).get("message")).isNotNull();

        // Without Redis no slot is ever held, so "nothing was released" would mislead
        when(quota.isEnabled()).thenReturn(false);
        assertError(resource.releaseSlot(console, Map.of("queryId", "20261201_101500_00042_abcde")), 503, "USAGE_UNAVAILABLE");
    }

    @Test
    void managementNeedsTheConsoleAccountAndRejectionsAreAudited()
    {
        Response anonymous = resource.getUsage(request("GET", "/uqp/v1/usage", "10.244.1.5", Map.of()), "rg_default", null, null, null, null);
        assertError(anonymous, 401, "MISSING_TOKEN");
        assertThat(anonymous.getHeaderString("WWW-Authenticate")).isEqualTo("Bearer");

        HttpServletRequest etl = request("POST", "/uqp/v1/usage/reset", "10.244.1.5", bearer(keys.sign(keys.consoleToken("svc_etl"))));
        assertError(resource.resetUsage(etl, Map.of("rg", "rg_default")), 403, "ADMIN_ONLY");

        assertThat(audit.records("REJECTED")).extracting(r -> r.get("reason")).containsExactly("MISSING_TOKEN", "ADMIN_ONLY");
        verifyNoInteractions(quota);
    }

    @Test
    void cancelQueryStopsAdapterOrTrinoBackendAndReleasesSlot()
            throws Exception
    {
        UqpConfig config = UqpConfig.fromProperties(Map.of(
                "uqp.auth.service-token.key-dir", keys.consoleKeyDir().toString(),
                "uqp.forward-sign.key-dir", keys.signKeyDir().toString()));
        AnalyticSnapshot snapshot = analyticSnapshot(
                Map.of("svc_uqp_console", serviceAccount("svc_uqp_console", "CONSOLE", true), "svc_etl", serviceAccount("svc_etl", "ETL", true)),
                Set.of(), Map.of(), Map.of(), List.of("0.0.0.0/0"));
        UqpAnalyticConfigStore store = mock(UqpAnalyticConfigStore.class);
        when(store.getSnapshot()).thenReturn(snapshot);
        HeadlessAdapterDiscovery discovery = mock(HeadlessAdapterDiscovery.class);
        QueryHistoryManager history = mock(QueryHistoryManager.class);
        UqpForwardJwtSigner signer = new UqpForwardJwtSigner(config);
        UqpPlatformResource full = new UqpPlatformResource(
                new UqpAuthService(config, store, null, null, audit),
                store, quota, discovery, history, signer);

        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        AtomicInteger trinoDeletes = new AtomicInteger();
        server.createContext("/internal/v1/queries/q_adapter/cancel", exchange -> {
            byte[] bytes = "{\"canceled\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.createContext("/v1/query/q_trino", exchange -> {
            if ("DELETE".equals(exchange.getRequestMethod())) {
                trinoDeletes.incrementAndGet();
            }
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            when(quota.isEnabled()).thenReturn(true);
            when(quota.releaseSlot("q_adapter", false)).thenReturn(true);
            when(discovery.resolveDirectPodUrlByQueryId("q_adapter")).thenReturn(Optional.of(baseUrl));

            Response adapterResp = full.cancelQuery(console("/uqp/v1/queries/cancel"), Map.of("queryId", "q_adapter"));
            assertThat(adapterResp.getStatus()).isEqualTo(200);
            assertThat(entity(adapterResp))
                    .containsEntry("target", "adapter")
                    .containsEntry("backendCanceled", true)
                    .containsEntry("slotReleased", true);

            when(discovery.resolveDirectPodUrlByQueryId("q_trino")).thenReturn(Optional.empty());
            when(history.getBackendForQueryId("q_trino")).thenReturn(baseUrl);
            when(quota.releaseSlot("q_trino", false)).thenReturn(false);

            Response trinoResp = full.cancelQuery(console("/uqp/v1/queries/cancel"), Map.of("queryId", "q_trino"));
            assertThat(trinoResp.getStatus()).isEqualTo(200);
            assertThat(entity(trinoResp))
                    .containsEntry("target", "trino")
                    .containsEntry("backendCanceled", true);
            assertThat(trinoDeletes.get()).isEqualTo(1);

            assertError(full.cancelQuery(console("/uqp/v1/queries/cancel"), Map.of("queryId", "p_pending")), 400, "BAD_REQUEST");
        }
        finally {
            server.stop(0);
        }
    }

    @Test
    void defaultCancelClientHandlesMissingOrInvalidCaBundleGracefully()
            throws Exception
    {
        assertThat(UqpPlatformResource.defaultCancelClient(tempDir.resolve("nonexistent-ca.crt"))).isNotNull();
        Path badPem = Files.writeString(tempDir.resolve("bad-ca.crt"), "not-a-valid-pem", StandardCharsets.UTF_8);
        assertThat(UqpPlatformResource.defaultCancelClient(badPem)).isNotNull();
    }

    private static HttpServletRequest console(String path)
    {
        return request("POST", path, "10.244.1.5", bearer(keys.consoleAdminToken()));
    }

    private static void assertError(Response response, int status, String code)
    {
        assertThat(response.getStatus()).as(String.valueOf(response.getEntity())).isEqualTo(status);
        assertThat(entity(response)).containsEntry("code", code);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> entity(Response response)
    {
        return (Map<String, Object>) response.getEntity();
    }
}
