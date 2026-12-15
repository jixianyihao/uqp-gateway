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
package io.trino.gateway.proxyserver.extension;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.TypeLiteral;
import io.airlift.bootstrap.LifeCycleManager;
import io.airlift.http.client.HttpClientConfig;
import io.airlift.http.client.jetty.JettyHttpClient;
import io.airlift.http.server.HttpServer;
import io.airlift.http.server.HttpServerInfo;
import io.airlift.units.DataSize;
import io.trino.gateway.ha.HaGatewayLauncher;
import io.trino.gateway.ha.config.GatewayCookieConfiguration;
import io.trino.gateway.ha.config.GatewayCookieConfigurationPropertiesProvider;
import io.trino.gateway.ha.config.HaGatewayConfiguration;
import io.trino.gateway.ha.config.ProxyBackendConfiguration;
import io.trino.gateway.ha.config.ProxyResponseConfiguration;
import io.trino.gateway.ha.config.RoutingConfiguration;
import io.trino.gateway.ha.handler.HeaderOverrideRequestWrapper;
import io.trino.gateway.ha.handler.ProxyHandlerStats;
import io.trino.gateway.ha.handler.RoutingTargetHandler;
import io.trino.gateway.ha.handler.schema.RoutingDestination;
import io.trino.gateway.ha.handler.schema.RoutingTargetResponse;
import io.trino.gateway.ha.router.GatewayBackendManager;
import io.trino.gateway.ha.router.OAuth2RoutingStore;
import io.trino.gateway.ha.router.QueryHistoryManager;
import io.trino.gateway.ha.router.RoutingGroupSelector;
import io.trino.gateway.ha.router.RoutingManager;
import io.trino.gateway.ha.router.StochasticRoutingManager;
import io.trino.gateway.ha.security.NoopProxyRequestAuthenticator;
import io.trino.gateway.ha.security.ProxyRequestAuthenticator;
import io.trino.gateway.proxyserver.MultiReadHttpServletRequest;
import io.trino.gateway.proxyserver.ProxyRequestHandler;
import io.trino.gateway.proxyserver.RouteToBackendResource;
import io.trino.gateway.proxyserver.extension.NoopDataStoreComponents.NoopGatewayBackendManager;
import io.trino.gateway.proxyserver.extension.NoopDataStoreComponents.NoopOAuth2RoutingStore;
import io.trino.gateway.proxyserver.extension.NoopDataStoreComponents.NoopQueryHistoryManager;
import io.trino.gateway.proxyserver.extension.ProxyRequestInterceptor.InterceptResult;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.container.AsyncResponse;
import jakarta.ws.rs.container.CompletionCallback;
import jakarta.ws.rs.container.TimeoutHandler;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okio.Buffer;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static io.airlift.units.DataSize.Unit.MEGABYTE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The extension-point contract of LLD 9.2 (F1 to F4), run against the real handlers, routing manager and HTTP client.
 * Run it on every upstream rebase.
 */
final class TestProxyExtensionContract
{
    private static final String PAGE_PREFIX = "{\"id\":\"20261201_000000_00001_abcde\",\"infoUri\":\"https://gw/ui/q\",";

    private MockWebServer backend;
    private JettyHttpClient httpClient;
    private final List<ProxyRequestHandler> handlers = new ArrayList<>();

    @BeforeEach
    void setUp()
            throws IOException
    {
        GatewayCookieConfiguration cookies = new GatewayCookieConfiguration();
        cookies.setEnabled(false);
        GatewayCookieConfigurationPropertiesProvider.getInstance().initialize(cookies);
        backend = new MockWebServer();
        backend.start();
        httpClient = new JettyHttpClient(new HttpClientConfig());
    }

    @AfterEach
    void tearDown()
            throws IOException
    {
        handlers.forEach(ProxyRequestHandler::shutdown);
        httpClient.close();
        backend.shutdown();
    }

    // ---- F1: no database

    @Test
    void testF1GatewayStartsWithoutDataStore()
            throws Exception
    {
        HaGatewayConfiguration config = new ObjectMapper(new YAMLFactory()).readValue("""
                serverConfig:
                  node.environment: test
                  http-server.http.port: 0
                  http-server.log.enabled: false
                clusterStatsConfiguration:
                  monitorType: NOOP
                """, HaGatewayConfiguration.class);
        config.validate();
        Injector injector = HaGatewayLauncher.bootstrap(List.of(), config).doNotInitializeLogging().initialize();
        try {
            assertThat(injector.getInstance(GatewayBackendManager.class)).isInstanceOf(NoopGatewayBackendManager.class);
            assertThat(injector.getInstance(QueryHistoryManager.class)).isInstanceOf(NoopQueryHistoryManager.class);
            assertThat(injector.getInstance(OAuth2RoutingStore.class)).isInstanceOf(NoopOAuth2RoutingStore.class);
            assertThat(injector.getInstance(Key.get(new TypeLiteral<Optional<Jdbi>>() {}))).isEmpty();
            // Without a module of its own the proxy forwards unchanged, and plain clients are never asked for a certificate
            assertThat(injector.getInstance(ProxyRequestAuthenticator.class)).isInstanceOf(NoopProxyRequestAuthenticator.class);
            assertThat(injector.getInstance(HttpServer.ClientCertificate.class)).isEqualTo(HttpServer.ClientCertificate.NONE);

            URI base = injector.getInstance(HttpServerInfo.class).getHttpUri();
            HttpResponse<String> livez = java.net.http.HttpClient.newHttpClient()
                    .send(HttpRequest.newBuilder(base.resolve("/trino-gateway/livez")).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(livez.statusCode()).isEqualTo(200);
        }
        finally {
            injector.getInstance(LifeCycleManager.class).stop();
        }
    }

    // ---- F3: routing hooks

    @Test
    void testF3DirectDestinationAndHeaderChanges()
    {
        URI directUri = URI.create("http://uqp-db-adapter-0.uqp-db-adapter.uqp.svc.cluster.local:8080/v1/statement");
        RoutingDestination directDest = new RoutingDestination("db-serving", "http://uqp-db-adapter-0:8080", directUri, "http://uqp-db-adapter-0:8080");
        RecordingInterceptor interceptor = new RecordingInterceptor(new InterceptResult(
                Optional.of(directDest),
                Optional.empty(),
                Map.of("X-Trino-Client-Tags", "uqp.wl=SERVING,uqp.ds=48"),
                Set.of("X-Forwarded-Proto", "Authorization"),
                true));
        RoutingTargetHandler handler = routingHandler(mock(RoutingManager.class), interceptor, new RoutingConfiguration());

        HttpServletRequest req = request("POST", "/v1/statement", null, Map.of());
        when(req.getHeaderNames()).thenAnswer(_ -> Collections.enumeration(List.of("Authorization", "X-Forwarded-Proto", "X-Trino-User")));
        when(req.getHeader("X-Forwarded-Proto")).thenReturn("http");
        when(req.getHeader("Authorization")).thenReturn("Bearer user-tok");
        when(req.getHeader("X-Trino-User")).thenReturn("alice");

        RoutingTargetResponse resolved = handler.resolveRouting(req);
        assertThat(resolved.routingDestination().clusterUri()).isEqualTo(directUri);
        assertThat(resolved.modifiedRequest()).isInstanceOf(HeaderOverrideRequestWrapper.class);
        assertThat(resolved.modifiedRequest().getHeader("X-Trino-Client-Tags")).isEqualTo("uqp.wl=SERVING,uqp.ds=48");
        assertThat(resolved.modifiedRequest().getHeader("X-Forwarded-Proto")).isNull();
        assertThat(resolved.modifiedRequest().getHeader("Authorization")).isNull();
        assertThat(resolved.modifiedRequest().getHeader("X-Trino-User")).isEqualTo("alice");
    }

    @Test
    void testF3UnknownQueryIs404AndAFailedLookupIs503()
    {
        // R15, with the real routing manager: upstream's default-group fallback must not answer for an unknown query
        GatewayBackendManager backends = mock(GatewayBackendManager.class);
        when(backends.getActiveBackends("adhoc")).thenReturn(List.of(backend("adhoc-1", "http://trino-adhoc:8080", "adhoc")));
        QueryHistoryManager history = mock(QueryHistoryManager.class);
        StochasticRoutingManager routingManager = new StochasticRoutingManager(backends, history, new RoutingConfiguration());
        RoutingTargetHandler handler = routingHandler(routingManager, new RecordingInterceptor(pagingResult()), new RoutingConfiguration());

        String unknown = "20261201_000000_00001_aaaaa";
        assertStatus(() -> handler.resolveRouting(page("GET", unknown)), 404);

        String broken = "20261201_000000_00002_bbbbb";
        when(history.getBackendForQueryId(broken)).thenThrow(new IllegalStateException("database unavailable"));
        assertStatus(() -> handler.resolveRouting(page("GET", broken)), 503);

        String recorded = "20261201_000000_00003_ccccc";
        when(history.getBackendForQueryId(recorded)).thenReturn("http://trino-bi:8080");
        assertThat(handler.resolveRouting(page("GET", recorded)).routingDestination().clusterUri())
                .isEqualTo(URI.create("http://trino-bi:8080/v1/statement/executing/" + recorded + "/slug/1"));
        assertThat(handler.resolveRouting(page("HEAD", recorded)).routingDestination().clusterHost()).isEqualTo("http://trino-bi:8080");
        verify(history, times(1)).getBackendForQueryId(recorded);

        // A query this gateway submitted is found in its cache without a database lookup
        String submitted = "20261201_000000_00004_ddddd";
        routingManager.setBackendForQueryId(submitted, "http://trino-adhoc:8080");
        assertThat(handler.resolveRouting(page("DELETE", submitted)).routingDestination().clusterHost()).isEqualTo("http://trino-adhoc:8080");
        verify(history, never()).getBackendForQueryId(submitted);
    }

    @Test
    void testF3SubmissionThatFindsNoHealthyBackendIsReported()
    {
        // UQP-GW-11: beforeRoute admitted the query (it may hold a slot), then no backend of its group is healthy
        RoutingConfiguration routing = new RoutingConfiguration();
        routing.setDefaultRoutingGroup("_none");
        routing.setUnmatchedRequestFallbackEnabled(false);
        routing.setUnavailableGroupFallbackEnabled(false);
        StochasticRoutingManager routingManager = new StochasticRoutingManager(mock(GatewayBackendManager.class), mock(QueryHistoryManager.class), routing);
        RecordingInterceptor interceptor = new RecordingInterceptor(new InterceptResult(Optional.empty(), Optional.of("bi"), Map.of(), Set.of(), true));
        RoutingTargetHandler handler = routingHandler(routingManager, interceptor, routing);

        HttpServletRequest submission = new MultiReadHttpServletRequest(request("POST", "/v1/statement", null, Map.of("pending", "p1")), "SELECT 1");
        assertStatus(() -> handler.resolveRouting(submission), 503);
        assertThat(interceptor.events).containsExactly("submit-failed 503 p1 -");

        // Paging is not a submission
        assertStatus(() -> handler.resolveRouting(page("GET", "20261201_000000_00001_aaaaa")), 404);
        assertThat(interceptor.events).containsExactly("submit-failed 503 p1 -");
    }

    @Test
    void testF3SubmissionThatCannotBeSignedIsReported()
    {
        // UQP-GW-11: the forward signer fails (for example, its key is missing) after routing
        RecordingInterceptor interceptor = new RecordingInterceptor(InterceptResult.PASS);
        ProxyRequestHandler proxyHandler = proxyHandler(interceptor, new HaGatewayConfiguration());
        RoutingDestination destination = destination("adhoc", URI.create("http://trino:8080/v1/statement"));
        RoutingTargetHandler routingHandler = new RoutingTargetHandler(mock(RoutingManager.class), mock(OAuth2RoutingStore.class), mock(RoutingGroupSelector.class), new HaGatewayConfiguration())
        {
            @Override
            public RoutingTargetResponse resolveRouting(HttpServletRequest request)
            {
                return new RoutingTargetResponse(destination, request);
            }
        };
        ProxyRequestAuthenticator failingSigner = _ -> {
            throw new IllegalStateException("Forward signing private key is not loaded");
        };
        RouteToBackendResource resource = new RouteToBackendResource(new ProxyHandlerStats(), proxyHandler, routingHandler, failingSigner);

        HttpServletRequest submission = request("POST", "/v1/statement", null, Map.of("pending", "p2"));
        assertThatThrownBy(() -> resource.postHandler("SELECT 1", submission, new CapturingAsyncResponse(true)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(interceptor.events).containsExactly("submit-failed 500 p2 http://trino:8080");
    }

    @Test
    void testF3QueryHistoryIsWrittenOnlyWhenTheInterceptorAsks()
            throws Exception
    {
        QueryHistoryManager history = mock(QueryHistoryManager.class);
        for (boolean record : List.of(false, true)) {
            RecordingInterceptor interceptor = new RecordingInterceptor(InterceptResult.PASS);
            interceptor.recordHistory = record;
            ProxyRequestHandler handler = proxyHandler(interceptor, history, new HaGatewayConfiguration());
            backend.enqueue(json(200, PAGE_PREFIX + "\"nextUri\":\"http://x/v1/statement/queued/q/s/1\",\"stats\":{}}"));
            CapturingAsyncResponse response = new CapturingAsyncResponse(true);
            handler.postRequest("SELECT 1", request("POST", "/v1/statement", null, Map.of()), response, destination("uqp-adapter:db", backendUri("/v1/statement")));
            assertThat(response.status()).isEqualTo(200);
        }
        verify(history, times(1)).submitQueryDetail(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void testF3QueryRoutingKeepsTheBackendBasePathExactlyOnce()
            throws Exception
    {
        String queryId = "20261201_000000_00001_abcde";
        String base = backendHost() + "/tenant-a/trino";
        String nextPath = "/v1/statement/executing/" + queryId + "/slug/1";
        QueryHistoryManager history = mock(QueryHistoryManager.class);
        HaGatewayConfiguration config = new HaGatewayConfiguration();
        config.getRouting().setForwardedHeadersEnabled(false);
        RoutingManager manager = new StochasticRoutingManager(mock(GatewayBackendManager.class), history, config.getRouting());
        RecordingInterceptor interceptor = new RecordingInterceptor(pagingResult());
        ProxyRequestHandler proxy = new ProxyRequestHandler(httpClient, manager, history, new NoopOAuth2RoutingStore(), config, interceptor);
        handlers.add(proxy);

        backend.enqueue(json(200, PAGE_PREFIX + "\"nextUri\":\"https://gw" + nextPath + "\",\"stats\":{}}"));
        CapturingAsyncResponse response = new CapturingAsyncResponse(true);
        RoutingDestination destination = new RoutingDestination("adhoc", base, URI.create(base + "/v1/statement"), "https://public.example");
        proxy.postRequest("SELECT 1", request("POST", "/v1/statement", null, Map.of()), response, destination);
        assertThat(response.status()).isEqualTo(200);
        verify(history).submitQueryDetail(argThat(detail -> queryId.equals(detail.getQueryId()) && base.equals(detail.getBackendUrl())));

        RoutingTargetHandler router = routingHandler(manager, interceptor, config.getRouting());
        for (String method : List.of("GET", "HEAD", "DELETE")) {
            assertThat(router.resolveRouting(page(method, queryId)).routingDestination().clusterUri()).isEqualTo(URI.create(base + nextPath));
        }
        verify(history, never()).getBackendForQueryId(queryId);
    }

    // ---- F4: streamed paging and the 4KB peek

    @Test
    void testF4PeekerDetectsNextUriAndTerminalWithoutFullBody()
    {
        String nonTerminal = PAGE_PREFIX + "\"nextUri\":\"https://gw/v1/statement/executing/20261201_000000_00001_abcde/tok/2\","
                + "\"columns\":[{\"name\":\"a\",\"type\":\"bigint\"}],\"data\":[[1],[2]]}";
        byte[] nonTerminalBytes = nonTerminal.getBytes(StandardCharsets.UTF_8);
        assertThat(TrinoPaginationHeadPeeker.peekHasNextUri(nonTerminalBytes, nonTerminalBytes.length)).contains(true);

        String terminal = PAGE_PREFIX + "\"columns\":[{\"name\":\"a\",\"type\":\"bigint\"}],\"data\":[[1]],\"stats\":{\"state\":\"FINISHED\"}}";
        byte[] terminalBytes = terminal.getBytes(StandardCharsets.UTF_8);
        assertThat(TrinoPaginationHeadPeeker.peekHasNextUri(terminalBytes, terminalBytes.length)).contains(false);

        // A truncated head with nextUri first
        String hugeTruncated = "{\"id\":\"20261201_000000_00001_abc\",\"nextUri\":\"https://gw/v1/statement/executing/id/t/3\",\"data\":[[\"xxxx";
        byte[] hugeBytes = hugeTruncated.getBytes(StandardCharsets.UTF_8);
        assertThat(TrinoPaginationHeadPeeker.peekHasNextUri(hugeBytes, hugeBytes.length)).contains(true);

        // Truncated before nextUri or columns/data/stats appears: unknown
        String ambiguous = "{\"id\":\"20261201_000000_00001_abc\",\"infoUri\":\"https://very-long-url";
        byte[] ambBytes = ambiguous.getBytes(StandardCharsets.UTF_8);
        assertThat(TrinoPaginationHeadPeeker.peekHasNextUri(ambBytes, ambBytes.length)).isEmpty();
    }

    @Test
    void testF4PageIsStreamedAndItsEndIsDetected()
            throws Exception
    {
        RecordingInterceptor interceptor = new RecordingInterceptor(InterceptResult.PASS);
        ProxyRequestHandler handler = proxyHandler(interceptor, new HaGatewayConfiguration());
        String queryId = "20261201_000000_00001_abcde";
        String path = "/v1/statement/executing/" + queryId + "/slug/1";

        // A 640 KB page sent in 64 KB steps: the client must get its first bytes long before the backend has sent the last
        byte[] slowPage = page(true, 640 * 1024);
        backend.enqueue(json(200, slowPage).throttleBody(64 * 1024, 100, TimeUnit.MILLISECONDS));
        CapturingAsyncResponse slow = new CapturingAsyncResponse(true);
        handler.getRequest(request("GET", path, null, Map.of()), slow, destination("adhoc", backendUri(path)));
        assertThat(slow.status()).isEqualTo(200);
        assertThat(slow.body()).isEqualTo(slowPage);
        assertThat(slow.sink.lastWriteNanos - slow.sink.firstWriteNanos).isGreaterThan(TimeUnit.MILLISECONDS.toNanos(500));

        // A 16 MB final page passes through unchanged
        byte[] bigPage = page(false, 16 * 1024 * 1024);
        backend.enqueue(json(200, bigPage));
        CapturingAsyncResponse big = new CapturingAsyncResponse(true);
        handler.getRequest(request("GET", path, null, Map.of()), big, destination("adhoc", backendUri(path)));
        assertThat(big.status()).isEqualTo(200);
        assertThat(big.body()).isEqualTo(bigPage);

        assertThat(interceptor.events).containsExactly("page " + queryId + " 200 true", "page " + queryId + " 200 false");
    }

    @Test
    void testF4AnErrorPageSaysNothingAboutTheQuery()
            throws Exception
    {
        // R13: a busy, unauthorized or wrong-slug answer is not a final page
        RecordingInterceptor interceptor = new RecordingInterceptor(InterceptResult.PASS);
        ProxyRequestHandler handler = proxyHandler(interceptor, new HaGatewayConfiguration());
        String queryId = "20261201_000000_00002_abcde";
        String path = "/v1/statement/executing/" + queryId + "/wrongslug/1";
        for (int status : List.of(503, 404, 410)) {
            // A JSON error body has no nextUri either, so it would read as a final page if error pages were peeked
            backend.enqueue(new MockResponse().setResponseCode(status).setBody("{\"error\":{\"message\":\"Query not found\"}}"));
            CapturingAsyncResponse response = new CapturingAsyncResponse(true);
            handler.getRequest(request("GET", path, null, Map.of()), response, destination("adhoc", backendUri(path)));
            assertThat(response.status()).isEqualTo(status);
        }
        assertThat(interceptor.events).containsExactly(
                "page " + queryId + " 503 ?",
                "page " + queryId + " 404 ?",
                "page " + queryId + " 410 ?");
    }

    @Test
    void testF4OversizedPageIsRefusedBeforeAnythingIsSent()
            throws Exception
    {
        // R14: with a declared length over the limit, the client gets a clean 502 instead of a cut-off 200
        HaGatewayConfiguration config = new HaGatewayConfiguration();
        ProxyResponseConfiguration responseConfig = new ProxyResponseConfiguration();
        responseConfig.setResponseSize(DataSize.of(1, MEGABYTE));
        config.setProxyResponseConfiguration(responseConfig);
        RecordingInterceptor interceptor = new RecordingInterceptor(InterceptResult.PASS);
        ProxyRequestHandler handler = proxyHandler(interceptor, config);
        String path = "/v1/statement/executing/20261201_000000_00003_abcde/slug/1";

        backend.enqueue(json(200, page(true, 2 * 1024 * 1024)));
        CapturingAsyncResponse response = new CapturingAsyncResponse(true);
        handler.getRequest(request("GET", path, null, Map.of()), response, destination("adhoc", backendUri(path)));
        assertThat(response.status()).isEqualTo(502);
        assertThat(interceptor.events).isEmpty();
    }

    @Test
    void testF4PageForAClientThatIsGoneFreesTheBackendConnection()
            throws Exception
    {
        // R14: when the client was already answered (timeout), the page must not hold its connection for another asyncTimeout
        try (JettyHttpClient oneConnection = new JettyHttpClient(new HttpClientConfig().setMaxConnectionsPerServer(1))) {
            ProxyRequestHandler handler = new ProxyRequestHandler(oneConnection, mock(RoutingManager.class), mock(QueryHistoryManager.class),
                    mock(OAuth2RoutingStore.class), new HaGatewayConfiguration(), new RecordingInterceptor(InterceptResult.PASS));
            handlers.add(handler);
            String path = "/v1/statement/executing/20261201_000000_00004_abcde/slug/1";

            backend.enqueue(json(200, page(true, 1024 * 1024)).throttleBody(16 * 1024, 200, TimeUnit.MILLISECONDS));
            CapturingAsyncResponse gone = new CapturingAsyncResponse(false);
            handler.getRequest(request("GET", path, null, Map.of()), gone, destination("adhoc", backendUri(path)));
            await(() -> gone.resumeCalls.get() > 0);

            backend.enqueue(json(200, page(false, 100)));
            CapturingAsyncResponse next = new CapturingAsyncResponse(true);
            handler.getRequest(request("GET", path, null, Map.of()), next, destination("adhoc", backendUri(path)));
            assertThat(next.result().get(5, TimeUnit.SECONDS).getStatus()).isEqualTo(200);
        }
    }

    // ---- Submission, cancel and heartbeat callbacks

    @Test
    void testSubmissionAnswerSaysWhetherItIsFinal()
            throws Exception
    {
        // UQP-GW-10: a whole result in the POST answer has no nextUri, so no page will ever end the query's slot
        RecordingInterceptor interceptor = new RecordingInterceptor(InterceptResult.PASS);
        ProxyRequestHandler handler = proxyHandler(interceptor, new HaGatewayConfiguration());
        RoutingDestination adapter = destination("uqp-adapter:db", backendUri("/v1/statement"));

        backend.enqueue(json(200, PAGE_PREFIX + "\"nextUri\":\"http://x/v1/statement/queued/q/s/1\",\"stats\":{}}"));
        CapturingAsyncResponse goesOn = new CapturingAsyncResponse(true);
        handler.postRequest("SELECT 1", request("POST", "/v1/statement", null, Map.of("pending", "p1")), goesOn, adapter);
        assertThat(goesOn.status()).isEqualTo(200);

        backend.enqueue(json(200, PAGE_PREFIX + "\"columns\":[],\"data\":[[1]],\"stats\":{\"state\":\"FINISHED\"}}"));
        CapturingAsyncResponse finished = new CapturingAsyncResponse(true);
        handler.postRequest("SELECT 1", request("POST", "/v1/statement", null, Map.of("pending", "p2")), finished, adapter);
        assertThat(finished.status()).isEqualTo(200);

        backend.enqueue(new MockResponse().setResponseCode(503).setBody("busy"));
        CapturingAsyncResponse refused = new CapturingAsyncResponse(true);
        handler.postRequest("SELECT 1", request("POST", "/v1/statement", null, Map.of("pending", "p3")), refused, adapter);
        assertThat(refused.status()).isEqualTo(503);

        assertThat(interceptor.events).containsExactly(
                "submitted 200 20261201_000000_00001_abcde true p1",
                "submitted 200 20261201_000000_00001_abcde false p2",
                "submitted 503 - ? p3");
    }

    @Test
    void testSubmissionThatGetsNoAnswerIsReportedOnce()
            throws Exception
    {
        // UQP-GW-11: a connection failure and a client timeout both end the submission without a backend answer
        RecordingInterceptor interceptor = new RecordingInterceptor(InterceptResult.PASS);
        ProxyRequestHandler handler = proxyHandler(interceptor, new HaGatewayConfiguration());

        URI closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = URI.create("http://127.0.0.1:" + socket.getLocalPort() + "/v1/statement");
        }
        CapturingAsyncResponse refused = new CapturingAsyncResponse(true);
        handler.postRequest("SELECT 1", request("POST", "/v1/statement", null, Map.of("pending", "p1")), refused, destination("adhoc", closedPort));
        assertThat(refused.status()).isEqualTo(502);
        await(() -> interceptor.events.size() == 1);
        assertThat(interceptor.events).containsExactly("submit-failed 502 p1 http://127.0.0.1:" + closedPort.getPort());

        backend.enqueue(json(200, PAGE_PREFIX + "\"nextUri\":\"http://x/v1/statement/queued/q/s/1\",\"stats\":{}}").setHeadersDelay(1, TimeUnit.SECONDS));
        CapturingAsyncResponse timedOut = new CapturingAsyncResponse(true);
        handler.postRequest("SELECT 1", request("POST", "/v1/statement", null, Map.of("pending", "p2")), timedOut, destination("adhoc", backendUri("/v1/statement")));
        timedOut.fireTimeout();
        assertThat(timedOut.status()).isEqualTo(502);
        await(() -> interceptor.events.size() == 2);
        // The backend's late answer is not reported as well
        Thread.sleep(1500);
        assertThat(interceptor.events).containsExactly(
                "submit-failed 502 p1 http://127.0.0.1:" + closedPort.getPort(),
                "submit-failed 502 p2 " + backendHost());
    }

    @Test
    void testPreSendSetupFailureReportsSubmitFailureOnce()
    {
        RecordingInterceptor interceptor = new RecordingInterceptor(InterceptResult.PASS);
        ProxyRequestHandler handler = proxyHandler(interceptor, new HaGatewayConfiguration());
        HttpServletRequest brokenRequest = request("POST", "/v1/statement", null, Map.of("pending", "p_presend"));
        when(brokenRequest.getHeaderNames()).thenThrow(new IllegalStateException("broken servlet headers"));

        CapturingAsyncResponse response = new CapturingAsyncResponse(true);
        assertThatThrownBy(() -> handler.postRequest("SELECT 1", brokenRequest, response, destination("adhoc", backendUri("/v1/statement"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("broken servlet headers");
        assertThat(interceptor.events).containsExactly("submit-failed 500 p_presend " + backendHost());
    }

    @Test
    void testCancelIsReportedOnlyWhenTheBackendConfirmsIt()
            throws Exception
    {
        // R13: a refused cancel (wrong slug, unknown query) or a partial cancel leaves the query running
        RecordingInterceptor interceptor = new RecordingInterceptor(InterceptResult.PASS);
        ProxyRequestHandler handler = proxyHandler(interceptor, new HaGatewayConfiguration());
        String queryId = "20261201_000000_00005_abcde";
        String other = "20261201_000000_00006_abcde";
        String path = "/v1/statement/executing/" + queryId + "/slug/1";

        backend.enqueue(new MockResponse().setResponseCode(404).setBody("Query not found"));
        delete(handler, path, null);
        backend.enqueue(new MockResponse().setResponseCode(204));
        delete(handler, "/v1/statement/executing/partialCancel/" + queryId + "/1/slug/1", null);
        assertThat(interceptor.events).isEmpty();

        // The query is the one in the path, which the backend acted on, whatever the query string says
        backend.enqueue(new MockResponse().setResponseCode(204));
        delete(handler, path, "query_id=" + other);
        assertThat(interceptor.events).containsExactly("canceled " + queryId);
    }

    @Test
    void testHeartbeatIsReported()
            throws Exception
    {
        // R19: a HEAD on nextUri keeps the query alive
        RecordingInterceptor interceptor = new RecordingInterceptor(InterceptResult.PASS);
        ProxyRequestHandler handler = proxyHandler(interceptor, new HaGatewayConfiguration());
        String queryId = "20261201_000000_00007_abcde";
        String path = "/v1/statement/executing/" + queryId + "/slug/1";
        for (int status : List.of(200, 404)) {
            backend.enqueue(new MockResponse().setResponseCode(status));
            CapturingAsyncResponse response = new CapturingAsyncResponse(true);
            handler.headRequest(request("HEAD", path, null, Map.of()), response, destination("adhoc", backendUri(path)));
            assertThat(response.status()).isEqualTo(status);
        }
        assertThat(interceptor.events).containsExactly("heartbeat " + queryId);
    }

    @ParameterizedTest
    @ValueSource(strings = {"queued", "executing"})
    void testStatementPageThroughRouter(String phase)
            throws Exception
    {
        String queryId = "20261201_000000_00001_abcde";
        String path = "/v1/statement/" + phase + "/" + queryId + "/slug/1";
        boolean queued = phase.equals("queued");
        String body = PAGE_PREFIX + (queued
                ? "\"nextUri\":\"https://gw/v1/statement/executing/" + queryId + "/slug/2\",\"stats\":{\"state\":\"QUEUED\"}}"
                : "\"data\":[[42]],\"stats\":{\"state\":\"FINISHED\"}}");
        RecordingInterceptor interceptor = new RecordingInterceptor(pagingResult());
        RouteToBackendResource resource = pagingResource(queryId, interceptor);
        backend.enqueue(json(200, body));
        CapturingAsyncResponse response = new CapturingAsyncResponse(true);
        resource.getHandler(request("GET", path, null, Map.of()), response);
        assertThat(response.status()).isEqualTo(200);
        assertThat(response.body()).isEqualTo(body.getBytes(StandardCharsets.UTF_8));
        assertForwarded("GET", path);
        assertThat(interceptor.events).containsExactly("page " + queryId + " 200 " + queued);
    }

    @ParameterizedTest
    @ValueSource(strings = {"queued", "executing"})
    void testStatementHeartbeatThroughRouter(String phase)
            throws Exception
    {
        String queryId = "20261201_000000_00001_abcde";
        String path = "/v1/statement/" + phase + "/" + queryId + "/slug/1";
        RecordingInterceptor interceptor = new RecordingInterceptor(pagingResult());
        RouteToBackendResource resource = pagingResource(queryId, interceptor);
        backend.enqueue(new MockResponse().setResponseCode(200));
        CapturingAsyncResponse response = new CapturingAsyncResponse(true);
        resource.headHandler(request("HEAD", path, null, Map.of()), response);
        assertThat(response.status()).isEqualTo(200);
        assertThat(response.body()).isEmpty();
        assertForwarded("HEAD", path);
        assertThat(interceptor.events).containsExactly("heartbeat " + queryId);
    }

    @Test
    void testPartialCancelThroughRouterKeepsTheQueryRunning()
            throws Exception
    {
        String queryId = "20261201_000000_00001_abcde";
        String stage = "/v1/statement/executing/partialCancel/" + queryId + "/3/slug/1";
        String query = "/v1/statement/executing/" + queryId + "/slug/1";
        RecordingInterceptor interceptor = new RecordingInterceptor(pagingResult());
        RouteToBackendResource resource = pagingResource(queryId, interceptor);
        for (String path : List.of(stage, query)) {
            backend.enqueue(new MockResponse().setResponseCode(204));
            CapturingAsyncResponse response = new CapturingAsyncResponse(true);
            resource.deleteHandler(request("DELETE", path, null, Map.of()), response);
            assertThat(response.status()).isEqualTo(204);
            assertForwarded("DELETE", path);
            if (path.equals(stage)) {
                assertThat(interceptor.events).isEmpty();
            }
        }
        assertThat(interceptor.events).containsExactly("canceled " + queryId);
    }

    // ---- fixtures

    private RouteToBackendResource pagingResource(String queryId, RecordingInterceptor interceptor)
    {
        HaGatewayConfiguration config = new HaGatewayConfiguration();
        config.getRouting().setForwardedHeadersEnabled(false);
        QueryHistoryManager history = mock(QueryHistoryManager.class);
        RoutingManager manager = new StochasticRoutingManager(mock(GatewayBackendManager.class), history, config.getRouting());
        manager.setBackendForQueryId(queryId, backendHost() + "/tenant-a/trino");
        ProxyRequestHandler proxy = new ProxyRequestHandler(httpClient, manager, history, new NoopOAuth2RoutingStore(), config, interceptor);
        handlers.add(proxy);
        RoutingTargetHandler router = routingHandler(manager, interceptor, config.getRouting());
        return new RouteToBackendResource(new ProxyHandlerStats(), proxy, router, new NoopProxyRequestAuthenticator());
    }

    private void assertForwarded(String method, String path)
            throws InterruptedException
    {
        RecordedRequest forwarded = backend.takeRequest(5, TimeUnit.SECONDS);
        assertThat(forwarded).isNotNull();
        assertThat(forwarded.getMethod()).isEqualTo(method);
        assertThat(forwarded.getPath()).isEqualTo("/tenant-a/trino" + path);
    }

    private void delete(ProxyRequestHandler handler, String path, String queryString)
            throws Exception
    {
        CapturingAsyncResponse response = new CapturingAsyncResponse(true);
        URI target = backendUri(path + (queryString == null ? "" : "?" + queryString));
        handler.deleteRequest(request("DELETE", path, queryString, Map.of()), response, destination("adhoc", target));
        response.status();
    }

    private ProxyRequestHandler proxyHandler(ProxyRequestInterceptor interceptor, HaGatewayConfiguration config)
    {
        return proxyHandler(interceptor, mock(QueryHistoryManager.class), config);
    }

    private ProxyRequestHandler proxyHandler(ProxyRequestInterceptor interceptor, QueryHistoryManager history, HaGatewayConfiguration config)
    {
        config.getRouting().setForwardedHeadersEnabled(false);
        ProxyRequestHandler handler = new ProxyRequestHandler(httpClient, mock(RoutingManager.class), history, mock(OAuth2RoutingStore.class), config, interceptor);
        handlers.add(handler);
        return handler;
    }

    private static RoutingTargetHandler routingHandler(RoutingManager routingManager, ProxyRequestInterceptor interceptor, RoutingConfiguration routing)
    {
        HaGatewayConfiguration config = new HaGatewayConfiguration();
        config.setRouting(routing);
        return new RoutingTargetHandler(routingManager, new NoopOAuth2RoutingStore(), RoutingGroupSelector.byRoutingGroupHeader(), config, interceptor);
    }

    // What the module returns for paging: route by query id, 404 when it is unknown
    private static InterceptResult pagingResult()
    {
        return new InterceptResult(Optional.empty(), Optional.empty(), Map.of(), Set.of(), true);
    }

    private URI backendUri(String pathAndQuery)
    {
        return URI.create(backendHost() + pathAndQuery);
    }

    private String backendHost()
    {
        return "http://" + backend.getHostName() + ":" + backend.getPort();
    }

    private RoutingDestination destination(String group, URI uri)
    {
        String host = uri.getScheme() + "://" + uri.getAuthority();
        return new RoutingDestination(group, host, uri, host);
    }

    private static ProxyBackendConfiguration backend(String name, String proxyTo, String group)
    {
        ProxyBackendConfiguration backend = new ProxyBackendConfiguration();
        backend.setName(name);
        backend.setProxyTo(proxyTo);
        backend.setExternalUrl(proxyTo);
        backend.setRoutingGroup(group);
        backend.setActive(true);
        return backend;
    }

    private static HttpServletRequest page(String method, String queryId)
    {
        return request(method, "/v1/statement/executing/" + queryId + "/slug/1", null, Map.of());
    }

    private static HttpServletRequest request(String method, String path, String queryString, Map<String, Object> attributes)
    {
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getMethod()).thenReturn(method);
        when(request.getRequestURI()).thenReturn(path);
        when(request.getQueryString()).thenReturn(queryString);
        when(request.getProtocol()).thenReturn("HTTP/1.1");
        when(request.getHeaderNames()).thenAnswer(_ -> Collections.emptyEnumeration());
        when(request.getHeaders(anyString())).thenAnswer(_ -> Collections.emptyEnumeration());
        Map<String, Object> values = new ConcurrentHashMap<>(attributes);
        when(request.getAttribute(anyString())).thenAnswer(invocation -> values.get(invocation.<String>getArgument(0)));
        when(request.getAttributeNames()).thenAnswer(_ -> Collections.enumeration(List.copyOf(values.keySet())));
        return request;
    }

    private static MockResponse json(int status, String body)
    {
        return json(status, body.getBytes(StandardCharsets.UTF_8));
    }

    private static MockResponse json(int status, byte[] body)
    {
        return new MockResponse().setResponseCode(status).setHeader("Content-Type", "application/json").setBody(new Buffer().write(body));
    }

    // A Trino page of at most `size` bytes (and close to it), with or without nextUri in its first fields
    private static byte[] page(boolean hasNext, int size)
    {
        StringBuilder page = new StringBuilder(PAGE_PREFIX);
        if (hasNext) {
            page.append("\"nextUri\":\"http://gw/v1/statement/executing/20261201_000000_00001_abcde/slug/2\",");
        }
        page.append("\"columns\":[{\"name\":\"v\",\"type\":\"varchar\"}],\"data\":[");
        String row = "[\"" + "x".repeat(1000) + "\"]";
        String suffix = "],\"stats\":{\"state\":\"RUNNING\"}}";
        page.append(row);
        while (page.length() + 1 + row.length() + suffix.length() <= size) {
            page.append(',').append(row);
        }
        page.append(suffix);
        return page.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static void assertStatus(Runnable call, int status)
    {
        assertThatThrownBy(call::run)
                .isInstanceOfSatisfying(WebApplicationException.class, e -> assertThat(e.getResponse().getStatus()).isEqualTo(status));
    }

    private static void await(BooleanSupplier condition)
            throws InterruptedException
    {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("condition not met within 10 seconds");
            }
            Thread.sleep(20);
        }
    }

    /**
     * Records the callbacks; a submission's pending-slot attribute ("pending") shows the request copy kept it.
     */
    private static final class RecordingInterceptor
            implements ProxyRequestInterceptor
    {
        private final InterceptResult result;
        private final List<String> events = new CopyOnWriteArrayList<>();
        private volatile boolean recordHistory = true;

        private RecordingInterceptor(InterceptResult result)
        {
            this.result = result;
        }

        @Override
        public InterceptResult beforeRoute(HttpServletRequest request)
        {
            return result;
        }

        @Override
        public boolean shouldRecordQueryHistory(RoutingDestination routingDestination)
        {
            return recordHistory;
        }

        @Override
        public void onQuerySubmitted(HttpServletRequest servletRequest, RoutingDestination routingDestination, int statusCode, Optional<String> queryId, Optional<Boolean> hasNextUri)
        {
            events.add("submitted " + statusCode + " " + queryId.orElse("-") + " " + hasNextUri.map(String::valueOf).orElse("?") + " " + servletRequest.getAttribute("pending"));
        }

        @Override
        public void onQuerySubmitFailed(HttpServletRequest servletRequest, Optional<RoutingDestination> routingDestination, int statusCode, Throwable failure)
        {
            events.add("submit-failed " + statusCode + " " + servletRequest.getAttribute("pending") + " " + routingDestination.map(RoutingDestination::clusterHost).orElse("-"));
        }

        @Override
        public void onPaginationHeadPeek(String queryId, Optional<Boolean> hasNextUri, int statusCode)
        {
            events.add("page " + queryId + " " + statusCode + " " + hasNextUri.map(String::valueOf).orElse("?"));
        }

        @Override
        public void onQueryHeartbeat(String queryId)
        {
            events.add("heartbeat " + queryId);
        }

        @Override
        public void onQueryCanceled(HttpServletRequest servletRequest, String queryId)
        {
            events.add("canceled " + queryId);
        }
    }

    /**
     * Records the response the way Jersey produces it: a streamed entity is written on the thread that resumes.
     */
    private static final class CapturingAsyncResponse
            implements AsyncResponse
    {
        private final boolean accept;
        private final CompletableFuture<Response> result = new CompletableFuture<>();
        private final TimingSink sink = new TimingSink();
        private final List<CompletionCallback> callbacks = new CopyOnWriteArrayList<>();
        private volatile TimeoutHandler timeoutHandler;
        private final AtomicInteger resumeCalls = new AtomicInteger();

        private CapturingAsyncResponse(boolean accept)
        {
            this.accept = accept;
        }

        CompletableFuture<Response> result()
        {
            return result;
        }

        int status()
                throws Exception
        {
            return result.get(10, TimeUnit.SECONDS).getStatus();
        }

        byte[] body()
                throws Exception
        {
            result.get(10, TimeUnit.SECONDS);
            return sink.bytes.toByteArray();
        }

        void fireTimeout()
        {
            timeoutHandler.handleTimeout(this);
        }

        @Override
        public synchronized boolean resume(Object response)
        {
            resumeCalls.incrementAndGet();
            if (!accept || result.isDone()) {
                return false;
            }
            Response r = (Response) response;
            try {
                if (r.getEntity() instanceof StreamingOutput streaming) {
                    streaming.write(sink);
                }
                else if (r.getEntity() instanceof byte[] bytes) {
                    sink.write(bytes);
                }
                callbacks.forEach(callback -> callback.onComplete(null));
                result.complete(r);
            }
            catch (IOException | RuntimeException e) {
                callbacks.forEach(callback -> callback.onComplete(e));
                result.completeExceptionally(e);
            }
            return true;
        }

        @Override
        public boolean resume(Throwable response)
        {
            if (response instanceof WebApplicationException e) {
                return resume(e.getResponse());
            }
            resumeCalls.incrementAndGet();
            return result.completeExceptionally(response);
        }

        @Override
        public boolean cancel()
        {
            return false;
        }

        @Override
        public boolean cancel(int retryAfter)
        {
            return false;
        }

        @Override
        public boolean cancel(Date retryAfter)
        {
            return false;
        }

        @Override
        public boolean isSuspended()
        {
            return !result.isDone();
        }

        @Override
        public boolean isCancelled()
        {
            return false;
        }

        @Override
        public boolean isDone()
        {
            return result.isDone();
        }

        @Override
        public boolean setTimeout(long time, TimeUnit unit)
        {
            return true;
        }

        @Override
        public void setTimeoutHandler(TimeoutHandler handler)
        {
            timeoutHandler = handler;
        }

        @Override
        public Collection<Class<?>> register(Class<?> callback)
        {
            throw new UnsupportedOperationException();
        }

        @Override
        public Map<Class<?>, Collection<Class<?>>> register(Class<?> callback, Class<?>... callbacks)
        {
            throw new UnsupportedOperationException();
        }

        @Override
        public Collection<Class<?>> register(Object callback)
        {
            if (callback instanceof CompletionCallback completion) {
                callbacks.add(completion);
                return List.of(CompletionCallback.class);
            }
            return List.of();
        }

        @Override
        public Map<Class<?>, Collection<Class<?>>> register(Object callback, Object... callbacks)
        {
            throw new UnsupportedOperationException();
        }
    }

    // The client side of a streamed response: its bytes and when the first and last of them arrived
    private static final class TimingSink
            extends OutputStream
    {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private volatile long firstWriteNanos;
        private volatile long lastWriteNanos;

        @Override
        public synchronized void write(int b)
        {
            touch();
            bytes.write(b);
        }

        @Override
        public synchronized void write(byte[] b, int off, int len)
        {
            touch();
            bytes.write(b, off, len);
        }

        private void touch()
        {
            long now = System.nanoTime();
            if (firstWriteNanos == 0) {
                firstWriteNanos = now;
            }
            lastWriteNanos = now;
        }
    }
}
