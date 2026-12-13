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
    void trinoProtocolPaths()
    {
        assertAccess("POST", "/v1/statement", OPEN);
        assertAccess("POST", "/v1/statement/", DENIED);
        assertAccess("POST", "/v1/statement/x", DENIED);
        assertAccess("POST", EXECUTING, DENIED);
        assertAccess("GET", "/v1/statement/queued/" + QUERY_ID + "/y0f3a9c/1", OPEN);
        assertAccess("GET", EXECUTING, OPEN);
        assertAccess("HEAD", EXECUTING, OPEN);
        assertAccess("DELETE", EXECUTING, OPEN);
        assertAccess("DELETE", "/v1/statement/executing/partialCancel/" + QUERY_ID + "/3/y0f3a9c/2", OPEN);
        assertAccess("PUT", EXECUTING, DENIED);
        assertAccess("GET", "/v1/statement", DENIED);
        assertAccess("GET", "/v1/info", OPEN);
        assertAccess("GET", "/uqp/readyz", OPEN);
        assertAccess("GET", "/trino-gateway/livez", OPEN);
        assertAccess("GET", "/trino-gateway/readyz", OPEN);
        for (String path : List.of("/v1/query", "/v1/query/" + QUERY_ID, "/v1/node", "/ui", "/ui/api/stats", "/oauth2/token")) {
            assertAccess("GET", path, DENIED);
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
    void closesUpstreamUiAndServingApis()
    {
        List<String> upstream = List.of(
                "/", "/index.html", "/trino-gateway", "/trino-gateway/api/queryHistory",
                "/webapp/getAllBackends", "/entity", "/api/public/backends",
                "/sso", "/login", "/metrics", "/gateway", "/gateway/", "/gateway/backend",
                "/uqp/v1/query/sync", "/uqp/v1/query/async");
        for (String path : upstream) {
            assertAccess("GET", path, DENIED);
            assertAccess("POST", path, DENIED);
        }
    }

    @Test
    void backendManagementAndPlatformEndpoints()
    {
        for (String path : List.of("/gateway/backend/all", "/gateway/backend/active")) {
            assertAccess("GET", path, CONSOLE_ADMIN);
        }
        for (String path : List.of("/gateway/backend/activate/trino-local-1", "/gateway/backend/modify/add")) {
            assertAccess("POST", path, CONSOLE_ADMIN);
        }
        assertAccess("POST", "/uqp/v1/token", OPEN);
        assertAccess("GET", "/uqp/v1/token", DENIED);
        assertAccess("POST", "/uqp/v1/authorize", OPEN);
        assertAccess("GET", "/uqp/v1/authorize", DENIED);
        assertAccess("POST", "/uqp/v1/authorize/", DENIED);
        assertAccess("GET", "/uqp/v1/catalogs", OPEN);
        assertAccess("GET", "/uqp/v1/usage", OPEN);
        assertAccess("POST", "/uqp/v1/usage/reset", OPEN);
        assertAccess("POST", "/uqp/v1/slots/release", OPEN);
        assertAccess("POST", "/uqp/v1/queries/cancel", OPEN);
    }

    @Test
    void filterAuthenticatesBackendManagementWithTheConsoleToken()
    {
        RecordingAuditPublisher audit = new RecordingAuditPublisher();
        UqpPathGuardFilter guard = analyticGuard(audit);

        Optional<Response> missing = run(guard, "GET", "/gateway/backend/all", Map.of());
        assertThat(missing).isPresent();
        assertThat(missing.get().getStatus()).isEqualTo(401);
        assertThat(missing.get().getHeaderString("WWW-Authenticate")).isEqualTo("Bearer");
        assertThat(audit.records("REJECTED")).hasSize(1);

        String etl = keys.sign(keys.consoleToken("svc_etl"));
        Optional<Response> wrongAccount = run(guard, "POST", "/gateway/backend/modify/add", bearer(etl));
        assertThat(wrongAccount).isPresent();
        assertThat(wrongAccount.get().getStatus()).isEqualTo(403);
        assertThat(code(wrongAccount.get())).isEqualTo("ADMIN_ONLY");

        assertThat(run(guard, "POST", "/gateway/backend/modify/add", bearer(keys.consoleAdminToken()))).isEmpty();
        assertThat(run(guard, "GET", "/gateway/backend/all", bearer(keys.consoleAdminToken()))).isEmpty();

        Optional<Response> history = run(guard, "GET", "/trino-gateway/api/queryHistory", bearer(keys.consoleAdminToken()));
        assertThat(history).isPresent();
        assertThat(history.get().getStatus()).isEqualTo(403);
        assertThat(code(history.get())).isEqualTo("PATH_DENIED");
        assertThat(run(guard, "POST", "/v1/statement/", Map.of()).map(Response::getStatus)).contains(403);
        assertThat(run(guard, "POST", "/v1/statement", Map.of())).isEmpty();
    }

    private static void assertAccess(String method, String path, Access expected)
    {
        assertThat(access(method, path)).as("%s %s", method, path).isEqualTo(expected);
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
        return new UqpPathGuardFilter(config, new UqpAuthService(config, store, null, audit));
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
