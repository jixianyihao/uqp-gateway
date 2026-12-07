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
package io.trino.gateway.uqp.serving;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.trino.gateway.uqp.UqpTestSupport.RecordingAuditPublisher;
import io.trino.gateway.uqp.auth.UqpAuthService;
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
import io.trino.gateway.uqp.routing.HeadlessAdapterDiscovery;
import io.trino.gateway.uqp.routing.HeadlessAdapterDiscovery.AdapterInstance;
import io.trino.gateway.uqp.routing.HeadlessAdapterDiscovery.OwnerRouteException;
import io.trino.gateway.uqp.serving.UqpServingQueryResource.ServingQueryRequest;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The website's own JSON API, kept behind uqp.serving.http-api.enabled, with the fixes that still apply to it:
 * query limits, rejection records, status mapping, guard rule as a cap, and a cancel that is really sent.
 */
class TestUqpServingQueryResource
{
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path dir;

    private HttpServer backend;
    private ExecutorService backendThreads;
    private final List<Map<String, String>> received = new CopyOnWriteArrayList<>();
    private final AtomicReference<Integer> submitStatus = new AtomicReference<>(200);
    private final AtomicReference<String> submitBody = new AtomicReference<>();
    private final AtomicReference<Integer> cancelStatus = new AtomicReference<>(204);
    private final AtomicReference<Long> pageDelayMs = new AtomicReference<>(0L);
    private final AtomicBoolean chunkedResponse = new AtomicBoolean(false);
    private final AtomicReference<CountDownLatch> submitStarted = new AtomicReference<>();
    private final AtomicReference<CountDownLatch> submitRelease = new AtomicReference<>();
    private final RecordingAuditPublisher audit = new RecordingAuditPublisher();
    private UqpServingSnapshotStore store;
    private HeadlessAdapterDiscovery discovery;
    private UqpAuthService authService;
    private UqpForwardJwtSigner signer;

    @BeforeEach
    void setUp()
            throws Exception
    {
        backend = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        backend.createContext("/v1/statement", exchange -> {
            try {
                Map<String, String> request = new HashMap<>();
                request.put("method", exchange.getRequestMethod());
                request.put("path", exchange.getRequestURI().getPath());
                exchange.getRequestHeaders().forEach((name, values) -> request.put(name.toLowerCase(Locale.ENGLISH), String.join(",", values)));
                received.add(request);
                if ("DELETE".equals(exchange.getRequestMethod())) {
                    exchange.sendResponseHeaders(cancelStatus.get(), -1);
                    return;
                }
                if ("GET".equals(exchange.getRequestMethod()) && pageDelayMs.get() > 0) {
                    // A backend that is slow to answer a page
                    Thread.sleep(pageDelayMs.get());
                }
                if ("POST".equals(exchange.getRequestMethod())) {
                    CountDownLatch started = submitStarted.get();
                    if (started != null) {
                        started.countDown();
                    }
                    CountDownLatch release = submitRelease.get();
                    if (release != null) {
                        release.await(5, TimeUnit.SECONDS);
                    }
                }
                String body = submitBody.get() != null ? submitBody.get()
                        : "{\"id\":\"20261201_000000_00001_dbsg1x0\",\"columns\":[{\"name\":\"n\",\"type\":\"bigint\"}],\"data\":[[1]],\"stats\":{\"state\":\"FINISHED\"}}";
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(submitStatus.get(), chunkedResponse.get() ? 0 : bytes.length);
                exchange.getResponseBody().write(bytes);
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            finally {
                exchange.close();
            }
        });
        // Several requests at once: a cancel must not wait behind a slow page
        backendThreads = Executors.newCachedThreadPool();
        backend.setExecutor(backendThreads);
        backend.start();
        String backendUrl = "http://127.0.0.1:" + backend.getAddress().getPort();

        AdapterGroupMeta group = new AdapterGroupMeta("db-serving-g1", "dbsg1", "DB", "serving", null, "uqp-db-adapter-serving", "svc", 8080, SelectionStrategy.ROUND_ROBIN);
        store = mock(UqpServingSnapshotStore.class);
        when(store.getSnapshot()).thenReturn(new ServingSnapshot("v1", List.of("0.0.0.0/0"),
                Map.of("svc_web", new ServingAccount("ACTIVE", "SERVING"), "svc_reports", new ServingAccount("ACTIVE", "SERVING")), Set.of(),
                Map.of(group.name(), group), Map.of("trino-test", backendUrl, "trino-other", "http://127.0.0.1:1"),
                Map.of("48", new ServingDataSource(EngineType.MYSQL, group.name(), null), "10", new ServingDataSource(EngineType.TRINO, null, "trino-test"),
                        "11", new ServingDataSource(EngineType.TRINO, null, "trino-other"),
                        "49", new ServingDataSource(EngineType.MYSQL, group.name(), null)),
                Map.of("svc_web", Set.of("48", "10"), "svc_reports", Set.of("48", "10")),
                Map.of("48", new ServingGuardRule(15, 10_000L, 20_971_520L, 16), "*", new ServingGuardRule(30, null, null, 4))));
        discovery = mock(HeadlessAdapterDiscovery.class);
        when(discovery.selectHealthyInstance(any())).thenReturn(Optional.of(new AdapterInstance(group.name(), "127.0.0.1", 8080, backendUrl)));
        when(discovery.resolveDirectPodUrlByQueryId(anyString())).thenReturn(Optional.of(backendUrl));
        authService = mock(UqpAuthService.class);
        when(authService.authenticateRequest(any())).thenReturn(new AuthenticatedIdentity("svc_web", AccountType.SERVICE, "SERVING", "standard", "j1", "10.0.0.5"));
        signer = mock(UqpForwardJwtSigner.class);
        when(signer.signForSubject(anyString())).thenAnswer(inv -> "jwt-for-" + inv.getArgument(0));
    }

    @AfterEach
    void tearDown()
    {
        backend.stop(0);
        backendThreads.shutdownNow();
    }

    @Test
    void theQueryIdKeyComesOnlyFromItsSecretFile()
            throws Exception
    {
        // Round-2 item i: no key built into the code, whatever the profile
        assertThat(UqpServingQueryResource.loadHmacKey(dir.resolve("missing").toString())).isEmpty();

        Path key = Files.writeString(dir.resolve("key"), " secret-from-the-mounted-file \n", StandardCharsets.UTF_8);
        assertThat(new String(UqpServingQueryResource.loadHmacKey(key.toString()), StandardCharsets.UTF_8)).isEqualTo("secret-from-the-mounted-file");
    }

    @Test
    void theApiIsClosedUnlessEnabled()
    {
        // The website uses the Trino protocol; nothing is authenticated, checked or sent while the API is off
        UqpServingQueryResource off = resource(false);
        HttpServletRequest request = request("POST", "/uqp/v1/query/sync");
        for (Response response : List.of(
                off.executeSync(request, query("48", "SELECT 1", null)),
                off.submitAsync(request, query("48", "SELECT 1", null)),
                off.pollAsync(request, "x", "y"),
                off.cancelAsync(request, "x", "y"))) {
            assertThat(response.getStatus()).isEqualTo(403);
            assertThat(code(response)).isEqualTo("PATH_DENIED");
        }
        assertThat(received).isEmpty();
        assertThat(audit.records()).isEmpty();
    }

    @Test
    void limitsFollowTheEngineAndTheGuardRuleIsACap()
    {
        UqpServingQueryResource api = resource(true);
        // Asking for 120 s gets the guard rule's 15 s
        assertThat(api.executeSync(request("POST", "/uqp/v1/query/sync"), query("48", "SELECT 1", 120)).getStatus()).isEqualTo(200);
        assertThat(received.getLast().get("x-trino-session"))
                .isEqualTo("query_max_run_time=15s,uqp_max_result_rows=10000,uqp_max_result_bytes=20971520,uqp_max_concurrency_per_instance=16,uqp_sync_wait_ms=200");
        assertThat(received.getLast()).containsEntry("x-uqp-data-source", "48").containsEntry("x-uqp-read-only", "true").containsEntry("x-trino-catalog", "c48");

        // Trino would refuse any uqp_* property (the old code sent five, so every Trino query failed)
        submitBody.set("{\"id\":\"20261201_000000_00002_k3x9q\",\"columns\":[{\"name\":\"n\",\"type\":\"bigint\"}],\"data\":[[1]],\"stats\":{\"state\":\"FINISHED\"}}");
        assertThat(api.executeSync(request("POST", "/uqp/v1/query/sync"), query("10", "SELECT 1", 5)).getStatus()).isEqualTo(200);
        assertThat(received.getLast().get("x-trino-session")).isEqualTo("query_max_run_time=5s");
        assertThat(received.getLast()).doesNotContainKey("x-trino-catalog");
        assertThat(audit.records("SUBMITTED")).hasSize(2);
    }

    @Test
    void refusalsAreRecordedAndBackendTroubleIsNotPassedThrough()
    {
        UqpServingQueryResource api = resource(true);
        // A refused website query leaves a REJECTED record
        Response denied = api.executeSync(request("POST", "/uqp/v1/query/sync"), query("49", "SELECT 1", null));
        assertThat(denied.getStatus()).isEqualTo(403);
        assertThat(code(denied)).isEqualTo("DATASOURCE_DENIED");
        assertThat(audit.records("REJECTED").getLast()).containsEntry("stage", "PERMISSION").containsEntry("entry", "serving").containsEntry("cid", "49");
        assertThat(api.executeSync(request("POST", "/uqp/v1/query/sync"), query("48", "DROP TABLE t", null)).getStatus()).isEqualTo(400);

        // A busy adapter is 429 with Retry-After: 1
        submitStatus.set(429);
        Response busy = api.executeSync(request("POST", "/uqp/v1/query/sync"), query("48", "SELECT 1", null));
        assertThat(busy.getStatus()).isEqualTo(429);
        assertThat(busy.getHeaderString("Retry-After")).isEqualTo("1");
        assertThat(code(busy)).isEqualTo("ADAPTER_FULL");

        // Another backend status is the backend's trouble: 503 with a plain message, never its raw body
        submitStatus.set(401);
        submitBody.set("{\"message\":\"internal stack trace from adapter-0\"}");
        Response broken = api.executeSync(request("POST", "/uqp/v1/query/sync"), query("48", "SELECT 1", null));
        assertThat(broken.getStatus()).isEqualTo(503);
        assertThat(code(broken)).isEqualTo("BACKEND_UNAVAILABLE");
        assertThat(String.valueOf(((Map<?, ?>) broken.getEntity()).get("message"))).doesNotContain("stack trace");
        assertThat(audit.records("REJECTED").getLast()).containsEntry("stage", "FORWARD").containsEntry("httpStatus", 503);
    }

    @Test
    void aSyncQueryStopsAtItsDeadlineAndIsCancelledOnTheBackend()
    {
        // One slow poll could hold the caller 30 s past its deadline, and the cancel went to the https nextUri,
        // which names the gateway, so nothing was cancelled
        UqpServingQueryResource api = resource(true);
        String page = "/v1/statement/executing/20261201_000000_00004_dbsg1x0/s1/1";
        submitBody.set("{\"id\":\"20261201_000000_00004_dbsg1x0\",\"nextUri\":\"https://uqp-gateway-serving.invalid:8443" + page + "\",\"stats\":{\"state\":\"RUNNING\"}}");
        pageDelayMs.set(6_000L);
        long start = System.nanoTime();
        Response timedOut = api.executeSync(request("POST", "/uqp/v1/query/sync"), query("48", "SELECT SLEEP(10)", 1));
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(4));
        assertThat(timedOut.getStatus()).isEqualTo(504);
        assertThat(code(timedOut)).isEqualTo("QUERY_TIMEOUT");
        assertThat(received).anySatisfy(r -> assertThat(r).containsEntry("method", "DELETE").containsEntry("path", page));
    }

    @Test
    void anAsyncCancelIsSentToTheQuerysNextUriAndReportsWhatHappened()
            throws Exception
    {
        Files.writeString(dir.resolve("hmac"), "test-hmac-key-0123456789abcdef", StandardCharsets.UTF_8);
        UqpServingQueryResource api = resource(true);
        submitBody.set("{\"id\":\"20261201_000000_00003_dbsg1x0\",\"nextUri\":\"https://gw:8443/v1/statement/executing/20261201_000000_00003_dbsg1x0/s1/1\",\"stats\":{\"state\":\"RUNNING\"}}");
        Response submitted = api.submitAsync(request("POST", "/uqp/v1/query/async"), query("48", "SELECT 1", null));
        assertThat(submitted.getStatus()).isEqualTo(200);
        Map<?, ?> body = (Map<?, ?>) submitted.getEntity();
        String queryId = (String) body.get("queryId");
        String cursor = (String) body.get("nextCursor");
        assertThat(cursor).isNotBlank();

        // Without the cursor there is no real nextUri to cancel; a made-up one was refused by the adapter while the caller heard CANCELED
        Response noCursor = api.cancelAsync(request("DELETE", "/uqp/v1/query/async/x"), queryId, null);
        assertThat(noCursor.getStatus()).isEqualTo(400);
        assertThat(code(noCursor)).isEqualTo("INVALID_CURSOR");

        // Another pod accepts the same service account after its JWT and source address change.
        UqpServingQueryResource otherPod = resource(true);
        when(authService.authenticateRequest(any())).thenReturn(new AuthenticatedIdentity("svc_web", AccountType.SERVICE, "SERVING", "standard", "j2", "10.0.0.6"));
        submitBody.set(submitBody.get().replace("/s1/1", "/s1/2"));
        Response polled = otherPod.pollAsync(request("GET", "/uqp/v1/query/async/x"), queryId, cursor);
        assertThat(polled.getStatus()).isEqualTo(200);
        assertThat(received.getLast()).containsEntry("method", "GET").containsEntry("path", "/v1/statement/executing/20261201_000000_00003_dbsg1x0/s1/1");
        String nextCursor = (String) ((Map<?, ?>) polled.getEntity()).get("nextCursor");
        assertThat(nextCursor).isNotBlank().isNotEqualTo(cursor);
        Response canceled = api.cancelAsync(request("DELETE", "/uqp/v1/query/async/x"), queryId, nextCursor);
        assertThat(canceled.getStatus()).isEqualTo(200);
        assertThat(received.getLast()).containsEntry("method", "DELETE").containsEntry("path", "/v1/statement/executing/20261201_000000_00003_dbsg1x0/s1/2");
        cancelStatus.set(404);
        assertThat(api.cancelAsync(request("DELETE", "/uqp/v1/query/async/x"), queryId, cursor).getStatus()).isEqualTo(404);
        for (boolean gone : List.of(false, true)) {
            OwnerRouteException failure = new OwnerRouteException(gone);
            org.mockito.Mockito.doThrow(failure).when(discovery).resolveDirectPodUrlByQueryId("20261201_000000_00003_dbsg1x0");
            for (Response response : List.of(api.pollAsync(request("GET", "/uqp/v1/query/async/x"), queryId, cursor),
                    api.cancelAsync(request("DELETE", "/uqp/v1/query/async/x"), queryId, cursor))) {
                assertThat(response.getStatus()).isEqualTo(failure.status());
                assertThat(code(response)).isEqualTo(failure.code());
            }
        }

        // A tampered query id is refused
        assertThat(api.pollAsync(request("GET", "/uqp/v1/query/async/x"), queryId.substring(0, queryId.length() - 2) + "AA", cursor).getStatus()).isEqualTo(400);
    }

    @Test
    void asyncSubmissionReturnsTheFirstRowsAlongsideItsCursor()
            throws Exception
    {
        Files.writeString(dir.resolve("hmac"), "test-hmac-key-0123456789abcdef", StandardCharsets.UTF_8);
        UqpServingQueryResource api = resource(true);
        String id = "20261201_000000_00003_dbsg1x0";
        List<Map<String, String>> columns = List.of(Map.of("name", "n", "type", "bigint"));
        submitBody.set(MAPPER.writeValueAsString(Map.of("id", id, "columns", columns, "data", List.of(List.of(1)),
                "nextUri", "https://gw/v1/statement/executing/" + id + "/s1/1")));
        Response submitted = api.submitAsync(request("POST", "/uqp/v1/query/async"), query("48", "SELECT n FROM t", null));
        assertThat(submitted.getStatus()).isEqualTo(200);
        Map<?, ?> first = (Map<?, ?>) submitted.getEntity();
        assertThat(first.get("state")).isEqualTo("RUNNING");
        assertThat(first.get("columns")).isEqualTo(columns);
        assertThat(first.get("rowCount")).isEqualTo(1);
        String cursor = (String) first.get("nextCursor");
        assertThat(cursor).isNotBlank();

        submitBody.set(MAPPER.writeValueAsString(Map.of("id", id, "columns", columns, "data", List.of(List.of(2)))));
        Response polled = api.pollAsync(request("GET", "/uqp/v1/query/async/x"), (String) first.get("queryId"), cursor);
        assertThat(polled.getStatus()).isEqualTo(200);
        Map<?, ?> second = (Map<?, ?>) polled.getEntity();
        assertThat(second.get("state")).isEqualTo("FINISHED");
        assertThat(second.get("rowCount")).isEqualTo(1);
        assertThat(second.get("nextCursor")).isNull();
        List<Object> rows = new ArrayList<>((List<?>) first.get("rows"));
        rows.addAll((List<?>) second.get("rows"));
        assertThat(rows).containsExactly(List.of(1), List.of(2));
    }

    @Test
    void continuationsBelongToTheSubmittingAccountBackendAndQuery()
            throws Exception
    {
        Files.writeString(dir.resolve("hmac"), "test-hmac-key-0123456789abcdef", StandardCharsets.UTF_8);
        UqpServingQueryResource api = resource(true);
        String nativeId = "20261201_000000_00003_dbsg1x0";
        String page = "{\"id\":\"" + nativeId + "\",\"nextUri\":\"https://gw/v1/statement/executing/" + nativeId + "/s1/1\"}";
        HttpServletRequest post = request("POST", "/uqp/v1/query/async");
        HttpServletRequest get = request("GET", "/uqp/v1/query/async/x");
        HttpServletRequest delete = request("DELETE", "/uqp/v1/query/async/x");
        submitBody.set(page);
        Map<?, ?> first = (Map<?, ?>) api.submitAsync(post, query("48", "SELECT 1", null)).getEntity();
        Map<?, ?> otherBackend = (Map<?, ?>) api.submitAsync(post, query("10", "SELECT 1", null)).getEntity();
        submitBody.set(page.replace("00003_dbsg1x0", "00004_dbsg1x0"));
        Map<?, ?> otherQuery = (Map<?, ?>) api.submitAsync(post, query("48", "SELECT 2", null)).getEntity();
        String queryId = (String) first.get("queryId");
        String cursor = (String) first.get("nextCursor");
        for (Map<?, ?> other : List.of(otherQuery, otherBackend)) {
            String otherCursor = (String) other.get("nextCursor");
            assertThat(code(api.pollAsync(get, queryId, otherCursor))).isEqualTo("INVALID_CURSOR");
            assertThat(code(api.cancelAsync(delete, queryId, otherCursor))).isEqualTo("INVALID_CURSOR");
        }

        when(authService.authenticateRequest(any())).thenReturn(new AuthenticatedIdentity("svc_reports", AccountType.SERVICE, "SERVING", "standard", "reports-jti", "10.0.0.5"));
        assertThat(code(api.pollAsync(get, queryId, cursor))).isEqualTo("INVALID_QUERY_ID");
        assertThat(code(api.cancelAsync(delete, queryId, cursor))).isEqualTo("INVALID_QUERY_ID");
        assertThat(received).hasSize(3).allSatisfy(call -> assertThat(call).containsEntry("method", "POST"));
    }

    @Test
    void rejectsSqlExceedingMaxChars()
    {
        UqpServingQueryResource api = resource(true);
        String hugeSql = "SELECT '" + "a".repeat(UqpServingQueryResource.MAX_SQL_CHARS) + "'";
        Response resp = api.executeSync(request("POST", "/uqp/v1/query/sync"), query("48", hugeSql, null));
        assertThat(resp.getStatus()).isEqualTo(400);
        assertThat(code(resp)).isEqualTo("SQL_TOO_LONG");
        assertThat(received).isEmpty();
        assertThat(audit.records("REJECTED").getLast()).containsEntry("reason", "SQL_TOO_LONG");
    }

    @Test
    void rejectsOversizedBackendPageWithContentLengthOrChunked()
    {
        UqpServingQueryResource api = customResource(64, 2048, 100, 1024 * 1024);
        String big = "{\"id\":\"20261201_000000_00009_dbsg1x0\",\"columns\":[{\"name\":\"v\",\"type\":\"varchar\"}],\"data\":[[\""
                + "x".repeat(3000) + "\"]],\"stats\":{\"state\":\"FINISHED\"}}";
        submitBody.set(big);

        chunkedResponse.set(false);
        Response withLength = api.executeSync(request("POST", "/uqp/v1/query/sync"), query("48", "SELECT 1", null));
        assertThat(withLength.getStatus()).isEqualTo(502);
        assertThat(code(withLength)).isEqualTo("BACKEND_RESPONSE_TOO_LARGE");

        chunkedResponse.set(true);
        Response chunked = api.executeSync(request("POST", "/uqp/v1/query/sync"), query("48", "SELECT 1", null));
        assertThat(chunked.getStatus()).isEqualTo(502);
        assertThat(code(chunked)).isEqualTo("BACKEND_RESPONSE_TOO_LARGE");
    }

    @Test
    void syncQueryEnforcesDefaultRowAndByteCapsAndCancelsBackend()
    {
        String nextPage = "/v1/statement/executing/20261201_000000_00010_k3x9q/s1/1";
        // Trino guard rule '*' has null maxRows/maxBytes, so defaultSyncMaxRows=2 applies
        UqpServingQueryResource rowCapped = customResource(64, 4 * 1024 * 1024, 2, 1024 * 1024);
        submitBody.set("{\"id\":\"20261201_000000_00010_k3x9q\",\"nextUri\":\"https://gw" + nextPage + "\","
                + "\"columns\":[{\"name\":\"n\",\"type\":\"bigint\"}],\"data\":[[1],[2],[3]],\"stats\":{\"state\":\"RUNNING\"}}");
        Response tooManyRows = rowCapped.executeSync(request("POST", "/uqp/v1/query/sync"), query("10", "SELECT 1", null));
        assertThat(tooManyRows.getStatus()).isEqualTo(422);
        assertThat(code(tooManyRows)).isEqualTo("EXCEEDED_RESULT_LIMIT");
        assertThat(received).anySatisfy(r -> assertThat(r).containsEntry("method", "DELETE").containsEntry("path", nextPage));

        received.clear();
        UqpServingQueryResource byteCapped = customResource(64, 4 * 1024 * 1024, 1000, 1024);
        submitBody.set("{\"id\":\"20261201_000000_00011_k3x9q\",\"nextUri\":\"https://gw" + nextPage + "\","
                + "\"columns\":[{\"name\":\"v\",\"type\":\"varchar\"}],\"data\":[[\"" + "y".repeat(1500) + "\"]],\"stats\":{\"state\":\"RUNNING\"}}");
        Response tooManyBytes = byteCapped.executeSync(request("POST", "/uqp/v1/query/sync"), query("10", "SELECT 1", null));
        assertThat(tooManyBytes.getStatus()).isEqualTo(422);
        assertThat(code(tooManyBytes)).isEqualTo("EXCEEDED_RESULT_LIMIT");
        assertThat(received).anySatisfy(r -> assertThat(r).containsEntry("method", "DELETE").containsEntry("path", nextPage));
    }

    @Test
    void syncQuerySemaphoreLimitsConcurrencyAndReleasesPermit()
            throws Exception
    {
        UqpServingQueryResource api = customResource(1, 4 * 1024 * 1024, 100, 1024 * 1024);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        submitStarted.set(started);
        submitRelease.set(release);

        CompletableFuture<Response> first = CompletableFuture.supplyAsync(
                () -> api.executeSync(request("POST", "/uqp/v1/query/sync"), query("48", "SELECT 1", null)));
        try {
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            Response saturated = api.executeSync(request("POST", "/uqp/v1/query/sync"), query("48", "SELECT 1", null));
            assertThat(saturated.getStatus()).isEqualTo(429);
            assertThat(saturated.getHeaderString("Retry-After")).isEqualTo("1");
            assertThat(code(saturated)).isEqualTo("SYNC_CONCURRENCY_FULL");
        }
        finally {
            release.countDown();
            submitStarted.set(null);
            submitRelease.set(null);
        }

        assertThat(first.get(5, TimeUnit.SECONDS).getStatus()).isEqualTo(200);
        // Permit was released cleanly
        assertThat(api.executeSync(request("POST", "/uqp/v1/query/sync"), query("48", "SELECT 1", null)).getStatus()).isEqualTo(200);
    }

    private UqpServingQueryResource customResource(int maxConcurrentSync, int maxBackendPageBytes, long defaultSyncMaxRows, long defaultSyncMaxBytes)
    {
        UqpConfig config = UqpConfig.fromProperties(Map.of(
                "uqp.mode", "serving",
                "uqp.serving.http-api.enabled", "true",
                "uqp.serving.trino-protocol.require-single-coordinator", "true",
                "uqp.serving.query-id-hmac-key-file", dir.resolve("hmac").toString()));
        return new UqpServingQueryResource(
                config,
                authService,
                signer,
                store,
                discovery,
                audit,
                dir.resolve("missing-ca.crt"),
                maxConcurrentSync,
                maxBackendPageBytes,
                defaultSyncMaxRows,
                defaultSyncMaxBytes);
    }

    private UqpServingQueryResource resource(boolean enabled)
    {
        UqpConfig config = UqpConfig.fromProperties(Map.of(
                "uqp.mode", "serving",
                "uqp.serving.http-api.enabled", String.valueOf(enabled),
                "uqp.serving.trino-protocol.require-single-coordinator", "true",
                "uqp.serving.query-id-hmac-key-file", dir.resolve("hmac").toString()));
        return new UqpServingQueryResource(config, authService, signer, store, discovery, audit);
    }

    private static ServingQueryRequest query(String cid, String sql, Integer timeoutSec)
    {
        return new ServingQueryRequest(cid, sql, null, timeoutSec);
    }

    private static HttpServletRequest request(String method, String path)
    {
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getMethod()).thenReturn(method);
        when(request.getRequestURI()).thenReturn(path);
        return request;
    }

    private static String code(Response response)
    {
        return String.valueOf(MAPPER.convertValue(response.getEntity(), Map.class).get("code"));
    }
}
