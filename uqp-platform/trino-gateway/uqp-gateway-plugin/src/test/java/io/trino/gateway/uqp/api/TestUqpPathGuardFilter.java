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

import io.trino.gateway.uqp.UqpTestSupport.RecordingAuditPublisher;
import io.trino.gateway.uqp.UqpTestSupport.TestingKeys;
import io.trino.gateway.uqp.api.UqpPathGuardFilter.Access;
import io.trino.gateway.uqp.auth.UqpAuthService;
import io.trino.gateway.uqp.config.UqpAnalyticConfigStore;
import io.trino.gateway.uqp.config.UqpConfig;
import io.trino.gateway.uqp.config.UqpConfig.Mode;
import io.trino.gateway.uqp.config.UqpModels.AnalyticSnapshot;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static io.trino.gateway.uqp.UqpTestSupport.analyticSnapshot;
import static io.trino.gateway.uqp.UqpTestSupport.bearer;
import static io.trino.gateway.uqp.UqpTestSupport.createKeys;
import static io.trino.gateway.uqp.UqpTestSupport.request;
import static io.trino.gateway.uqp.UqpTestSupport.serviceAccount;
import static io.trino.gateway.uqp.api.UqpPathGuardFilter.Access.CONSOLE_ADMIN;
import static io.trino.gateway.uqp.api.UqpPathGuardFilter.Access.DENIED;
import static io.trino.gateway.uqp.api.UqpPathGuardFilter.Access.OPEN;
import static io.trino.gateway.uqp.api.UqpPathGuardFilter.access;
import static io.trino.gateway.uqp.api.UqpPathGuardFilter.isWellFormed;
import static io.trino.gateway.uqp.config.UqpConfig.Mode.ANALYTIC;
import static io.trino.gateway.uqp.config.UqpConfig.Mode.SERVING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TestUqpPathGuardFilter
{
    private static final String QUERY_ID = "20261201_101500_00042_abcde";
    private static final String EXECUTING = "/v1/statement/executing/" + QUERY_ID + "/y0f3a9c/2";

    @TempDir
    static Path tempDir;
    private static TestingKeys keys;

    @BeforeAll
    static void createKeyFiles()
            throws Exception
    {
        keys = createKeys(tempDir);
    }

    @Test
    void trinoProtocolPathsOnBothEntries()
    {
        for (Mode mode : Mode.values()) {
            // Submission only on the exact path: the trailing-slash and sub-path spellings used to skip governance
            assertAccess(mode, "POST", "/v1/statement", OPEN);
            assertAccess(mode, "POST", "/v1/statement/", DENIED);
            assertAccess(mode, "POST", "/v1/statement/x", DENIED);
            assertAccess(mode, "POST", EXECUTING, DENIED);
            // Paging, cancel and heartbeat only on Trino's URI shapes
            assertAccess(mode, "GET", "/v1/statement/queued/" + QUERY_ID + "/y0f3a9c/1", OPEN);
            assertAccess(mode, "GET", EXECUTING, OPEN);
            assertAccess(mode, "GET", "/v1/statement/executing/20261201_101500_00042_dbsg1x0/xa1b2c3d4e5f6/0", OPEN);
            assertAccess(mode, "HEAD", EXECUTING, OPEN);
            assertAccess(mode, "DELETE", EXECUTING, OPEN);
            assertAccess(mode, "DELETE", "/v1/statement/executing/partialCancel/" + QUERY_ID + "/3/y0f3a9c/2", OPEN);
            assertAccess(mode, "PUT", EXECUTING, DENIED);
            assertAccess(mode, "GET", "/v1/statement", DENIED);
            assertAccess(mode, "GET", "/v1/statement/", DENIED);
            assertAccess(mode, "GET", "/v1/statement/executing", DENIED);
            assertAccess(mode, "GET", "/v1/statement/executing/", DENIED);
            assertAccess(mode, "GET", "/v1/statement/other/" + QUERY_ID + "/y0f3a9c/2", DENIED);
            assertAccess(mode, "GET", "/v1/statement/executing/q.1/y0f3a9c/2", DENIED);
            assertAccess(mode, "GET", "/v1/statement/executing/foo", DENIED);
            assertAccess(mode, "GET", "/v1/statement/executing/" + QUERY_ID, DENIED);
            assertAccess(mode, "GET", "/v1/statement/executing/" + QUERY_ID + "/y0f3a9c/abc", DENIED);
            assertAccess(mode, "DELETE", "/v1/statement/executing/partialCancel/" + QUERY_ID + "/y0f3a9c/2", DENIED);
            // Probes and the version endpoint
            assertAccess(mode, "GET", "/v1/info", OPEN);
            assertAccess(mode, "GET", "/uqp/readyz", OPEN);
            assertAccess(mode, "GET", "/trino-gateway/livez", OPEN);
            assertAccess(mode, "GET", "/trino-gateway/readyz", OPEN);
            // Trino's other endpoints stay closed
            for (String path : List.of("/v1/query", "/v1/query/" + QUERY_ID, "/v1/node", "/ui", "/ui/api/stats", "/v1/spooled/download/x", "/oauth2/token")) {
                assertAccess(mode, "GET", path, DENIED);
            }
        }
    }

    @Test
    void rejectsAmbiguousSpellings()
    {
        assertThat(isWellFormed("/v1/statement")).isTrue();
        assertThat(isWellFormed(EXECUTING)).isTrue();
        for (String path : List.of("/v1/statement/.", "/v1/statement/./x", "/v1/statement/..", "/v1//statement", "/v1/statement%2F", "/v1/statement;x=1", "v1/statement")) {
            assertThat(isWellFormed(path)).as(path).isFalse();
        }
        assertThat(isWellFormed(null)).isFalse();
    }

    @Test
    void analyticClosesUpstreamUiAndApis()
    {
        List<String> upstream = List.of(
                "/", "/index.html", "/favicon.ico", "/static/x.js", "/assets/x.js",
                "/trino-gateway", "/trino-gateway/logo.svg", "/trino-gateway/assets/index.js",
                "/trino-gateway/api/queryHistory", "/trino-gateway/api/activeBackends", "/trino-gateway/api/queryHistoryDistribution",
                "/webapp/getAllBackends", "/webapp/saveBackend", "/webapp/findQueryHistory",
                "/entity", "/entity/GATEWAY_BACKEND", "/api/public/backends",
                "/sso", "/oidc/callback", "/oauth2", "/login", "/logout", "/userinfo", "/loginType", "/token",
                "/metrics", "/gateway", "/gateway/", "/gateway/backend");
        for (String path : upstream) {
            assertAccess(ANALYTIC, "GET", path, DENIED);
            assertAccess(ANALYTIC, "POST", path, DENIED);
        }
    }

    @Test
    void backendManagementIsForTheConsoleOnAnalyticAndClosedOnServing()
    {
        for (String path : List.of("/gateway/backend/all", "/gateway/backend/active")) {
            assertAccess(ANALYTIC, "GET", path, CONSOLE_ADMIN);
            assertAccess(SERVING, "GET", path, DENIED);
        }
        for (String path : List.of("/gateway/backend/activate/trino-local-1", "/gateway/backend/deactivate/trino-local-1",
                "/gateway/backend/modify/add", "/gateway/backend/modify/update", "/gateway/backend/modify/delete")) {
            assertAccess(ANALYTIC, "POST", path, CONSOLE_ADMIN);
            assertAccess(SERVING, "POST", path, DENIED);
        }
    }

    @Test
    void platformEndpointsPerEntry()
    {
        assertAccess(ANALYTIC, "POST", "/uqp/v1/token", OPEN);
        assertAccess(ANALYTIC, "GET", "/uqp/v1/token", DENIED);
        assertAccess(ANALYTIC, "GET", "/uqp/v1/catalogs", OPEN);
        assertAccess(ANALYTIC, "GET", "/uqp/v1/usage", OPEN);
        assertAccess(ANALYTIC, "POST", "/uqp/v1/usage/reset", OPEN);
        assertAccess(ANALYTIC, "POST", "/uqp/v1/slots/release", OPEN);
        assertAccess(ANALYTIC, "POST", "/uqp/v1/query/sync", DENIED);

        assertAccess(SERVING, "POST", "/uqp/v1/token", DENIED);
        assertAccess(SERVING, "GET", "/uqp/v1/catalogs", DENIED);
        assertAccess(SERVING, "GET", "/uqp/v1/usage", DENIED);
        assertAccess(SERVING, "POST", "/uqp/v1/usage/reset", DENIED);
        assertAccess(SERVING, "POST", "/uqp/v1/queries/cancel", DENIED);
        assertAccess(ANALYTIC, "POST", "/uqp/v1/queries/cancel", OPEN);
    }

    @Test
    void theWebsitesOwnJsonApiIsClosedUnlessEnabled()
    {
        // The website uses the Trino protocol; /uqp/v1/query/** answers 403 PATH_DENIED by default
        for (boolean enabled : List.of(false, true)) {
            Access expected = enabled ? OPEN : DENIED;
            assertThat(access(SERVING, enabled, "POST", "/uqp/v1/query/sync")).isEqualTo(expected);
            assertThat(access(SERVING, enabled, "POST", "/uqp/v1/query/async")).isEqualTo(expected);
            assertThat(access(SERVING, enabled, "GET", "/uqp/v1/query/async/abc")).isEqualTo(expected);
            assertThat(access(SERVING, enabled, "DELETE", "/uqp/v1/query/async/abc")).isEqualTo(expected);
            assertThat(access(SERVING, enabled, "PUT", "/uqp/v1/query/sync")).isEqualTo(DENIED);
            // The flag opens nothing on the analytic entry, and the Trino protocol stays open either way
            assertThat(access(ANALYTIC, enabled, "POST", "/uqp/v1/query/sync")).isEqualTo(DENIED);
            assertThat(access(SERVING, enabled, "POST", "/v1/statement")).isEqualTo(OPEN);
        }
    }

    @Test
    void theServingFilterAnswersPathDeniedForTheJsonApi()
    {
        UqpConfig config = UqpConfig.fromProperties(Map.of(
                "uqp.mode", "serving",
                "uqp.auth.service-token.key-dir", keys.consoleKeyDir().toString(),
                "uqp.forward-sign.key-dir", keys.signKeyDir().toString()));
        UqpPathGuardFilter guard = new UqpPathGuardFilter(config, new UqpAuthService(config, null, null, null, new RecordingAuditPublisher()));
        Optional<Response> sync = run(guard, "POST", "/uqp/v1/query/sync", Map.of());
        assertThat(sync).isPresent();
        assertThat(sync.get().getStatus()).isEqualTo(403);
        assertThat(code(sync.get())).isEqualTo("PATH_DENIED");
        assertThat(run(guard, "POST", "/v1/statement", Map.of())).isEmpty();
    }

    @Test
    void filterAuthenticatesBackendManagementWithTheConsoleToken()
    {
        RecordingAuditPublisher audit = new RecordingAuditPublisher();
        UqpPathGuardFilter guard = analyticGuard(audit);

        // No token: 401, and the rejection is audited
        Optional<Response> missing = run(guard, "GET", "/gateway/backend/all", Map.of());
        assertThat(missing).isPresent();
        assertThat(missing.get().getStatus()).isEqualTo(401);
        assertThat(missing.get().getHeaderString("WWW-Authenticate")).isEqualTo("Bearer");
        assertThat(audit.records("REJECTED")).hasSize(1);

        // Another service account: 403
        String etl = keys.sign(keys.consoleToken("svc_etl"));
        Optional<Response> wrongAccount = run(guard, "POST", "/gateway/backend/modify/add", bearer(etl));
        assertThat(wrongAccount).isPresent();
        assertThat(wrongAccount.get().getStatus()).isEqualTo(403);
        assertThat(code(wrongAccount.get())).isEqualTo("ADMIN_ONLY");

        // The console's own admin token passes through to upstream
        assertThat(run(guard, "POST", "/gateway/backend/modify/add", bearer(keys.consoleAdminToken()))).isEmpty();
        assertThat(run(guard, "GET", "/gateway/backend/all", bearer(keys.consoleAdminToken()))).isEmpty();

        // Closed and malformed paths are refused whatever the token
        Optional<Response> history = run(guard, "GET", "/trino-gateway/api/queryHistory", bearer(keys.consoleAdminToken()));
        assertThat(history).isPresent();
        assertThat(history.get().getStatus()).isEqualTo(403);
        assertThat(code(history.get())).isEqualTo("PATH_DENIED");
        assertThat(run(guard, "POST", "/v1/statement/", Map.of()).map(Response::getStatus)).contains(403);
        assertThat(run(guard, "POST", "/v1/statement/.", Map.of()).map(Response::getStatus)).contains(403);
        assertThat(run(guard, "POST", "/v1/statement", Map.of())).isEmpty();
    }

    private static void assertAccess(Mode mode, String method, String path, Access expected)
    {
        assertThat(access(mode, false, method, path)).as("%s %s %s", mode, method, path).isEqualTo(expected);
    }

    private static UqpPathGuardFilter analyticGuard(RecordingAuditPublisher audit)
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
        return new UqpPathGuardFilter(config, new UqpAuthService(config, store, null, null, audit));
    }

    private static Optional<Response> run(UqpPathGuardFilter guard, String method, String path, Map<String, String> headers)
    {
        ContainerRequestContext ctx = mock(ContainerRequestContext.class);
        UriInfo uriInfo = mock(UriInfo.class);
        when(uriInfo.getRequestUri()).thenReturn(URI.create("https://uqp-gateway.uqp.svc.cluster.local:8443" + path));
        when(ctx.getUriInfo()).thenReturn(uriInfo);
        when(ctx.getMethod()).thenReturn(method);
        AtomicReference<Response> aborted = new AtomicReference<>();
        doAnswer(invocation -> {
            aborted.set(invocation.getArgument(0));
            return null;
        }).when(ctx).abortWith(any());
        HttpServletRequest request = request(method, path, "10.244.1.5", headers);

        guard.filter(ctx, request);

        return Optional.ofNullable(aborted.get());
    }

    @SuppressWarnings("unchecked")
    private static String code(Response response)
    {
        return String.valueOf(((Map<String, Object>) response.getEntity()).get("code"));
    }
}
