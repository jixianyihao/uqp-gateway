package io.uqp.adapter;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.trino.client.Column;
import io.trino.client.QueryResults;
import io.trino.client.TrinoJsonCodec;
import io.uqp.adapter.QueryEngineDriver.ColumnDef;
import io.uqp.adapter.QueryEngineDriver.ExecutionRequest;
import org.apache.kafka.clients.producer.Callback;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.LongStream;

import static io.uqp.adapter.TestAdapter.await;
import static io.uqp.adapter.TestAdapter.error;
import static io.uqp.adapter.TestAdapter.json;
import static io.uqp.adapter.TestAdapter.rows;
import static io.uqp.adapter.TestAdapter.stats;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AdapterServerTest
{
    private static final String SLUG = "/x[0-9a-f]{32}/";

    @TempDir
    Path keyDir;

    private TestAdapter t;

    @AfterEach
    void tearDown()
    {
        if (t != null) {
            t.close();
        }
    }

    private TestAdapter start(AdapterServer.Settings settings)
            throws Exception
    {
        t = new TestAdapter(keyDir, settings);
        return t;
    }

    private static String path(Map<String, Object> page)
    {
        return URI.create((String) page.get("nextUri")).getPath();
    }

    private static long token(String path)
    {
        return Long.parseLong(path.substring(path.lastIndexOf('/') + 1));
    }

    private static String withToken(String path, long token)
    {
        return path.substring(0, path.lastIndexOf('/') + 1) + token;
    }

    @Test
    void smallResultComesBackInTheSubmitResponse()
            throws Exception
    {
        start(TestAdapter.defaults());
        t.driver.on("select 5", FakeDriver.rows(5));
        Map<String, Object> first = json(t.submit("select 5").body());

        assertNull(first.get("nextUri"));
        assertEquals(5, rows(first).size());
        assertEquals("FINISHED", stats(first).get("state"));
        assertNull(t.adapter.session((String) first.get("id")));
    }

    @Test
    void pagesReturnEveryRowWhileTheEngineIsStillProducing()
            throws Exception
    {
        // The submit response and polls land in the middle of the producer's loop
        start(TestAdapter.defaults());
        t.driver.on("slow", FakeDriver.slowRows(1_200, 25, 2));
        Map<String, Object> first = json(t.submit("slow", Map.of("X-Trino-Session", "uqp_sync_wait_ms=20")).body());

        List<Map<String, Object>> pages = t.follow(first);
        List<Long> ids = pages.stream()
                .flatMap(p -> rows(p).stream())
                .map(row -> ((Number) row.get(0)).longValue())
                .toList();
        assertEquals(LongStream.range(0, 1_200).boxed().toList(), ids);
        assertTrue(pages.size() >= 2, "the submit response should have been partial");
        assertEquals("FINISHED", stats(pages.getLast()).get("state"));
    }

    @Test
    void slugIsCheckedOnEveryPagingCall()
            throws Exception
    {
        // The query id alone opens nothing
        start(TestAdapter.defaults());
        t.driver.on("hold", FakeDriver.untilCancelled(0));
        Map<String, Object> first = json(t.submit("hold").body());
        String qid = (String) first.get("id");
        String path = path(first);
        String wrongSlug = path.replaceAll(SLUG, "/x" + "0".repeat(32) + "/");
        String slug = path.split("/")[5];

        assertEquals(404, t.call("GET", wrongSlug).statusCode());
        assertEquals(404, t.call("HEAD", wrongSlug).statusCode());
        assertEquals(404, t.call("DELETE", wrongSlug).statusCode());
        assertEquals(404, t.call("GET", "/v1/statement/executing/" + qid + "/x/0").statusCode());
        assertEquals(404, t.call("DELETE", "/v1/statement/executing/partialCancel/" + qid + "/0/" + slug + "/1").statusCode());
        assertEquals(404, t.call("GET", withToken(path, 1).replaceAll("/1$", "/-1")).statusCode());
        assertEquals(404, t.call("GET", path.substring(0, path.lastIndexOf('/') + 1) + "abc").statusCode());
        assertTrue(t.driver.cancels.isEmpty());
        assertEquals(QuerySession.State.RUNNING, t.adapter.session(qid).state());

        assertEquals(200, t.call("HEAD", path).statusCode());
        assertEquals(200, t.call("GET", path).statusCode());
        assertEquals(204, t.call("DELETE", path).statusCode());
        await(() -> t.driver.cancels.contains(qid), "the engine work is canceled");
    }

    @Test
    void requestsWithoutAValidForwardJwtAreRejected()
            throws Exception
    {
        start(TestAdapter.defaults());
        HttpClient http = HttpClient.newHttpClient();
        HttpResponse<String> anonymous = http.send(
                HttpRequest.newBuilder(URI.create(t.base + "/v1/statement")).POST(HttpRequest.BodyPublishers.ofString("select 1")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(401, anonymous.statusCode());
        assertEquals("UNAUTHORIZED", json(anonymous.body()).get("code"));

        TestKeys stranger = new TestKeys("k1");
        HttpResponse<String> forged = http.send(
                HttpRequest.newBuilder(URI.create(t.base + "/v1/statement"))
                        .header("Authorization", "Bearer " + stranger.sign("alice"))
                        .header("X-Uqp-Data-Source", "48")
                        .POST(HttpRequest.BodyPublishers.ofString("select 1")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(401, forged.statusCode());
        assertTrue(t.driver.requests.isEmpty());

        // an unknown path is not revealed without the JWT; the probes answer without it
        assertEquals(401, http.send(HttpRequest.newBuilder(URI.create(t.base + "/v1/nope")).build(), HttpResponse.BodyHandlers.ofString()).statusCode());
        for (String probe : List.of("/livez", "/readyz", "/v1/info")) {
            HttpResponse<String> open = http.send(HttpRequest.newBuilder(URI.create(t.base + probe)).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, open.statusCode(), probe);
        }
        assertEquals("uqp_analytic", json(http.send(HttpRequest.newBuilder(URI.create(t.base + "/v1/info")).build(), HttpResponse.BodyHandlers.ofString()).body()).get("environment"));
    }

    @Test
    void unknownPathsAndMethodsKeepTheirErrorCodes()
            throws Exception
    {
        start(TestAdapter.defaults());
        HttpResponse<String> unknown = t.call("GET", "/v1/nope");
        assertEquals(404, unknown.statusCode());
        assertEquals("NOT_FOUND", json(unknown.body()).get("code"));
        // a nextUri with too few or too many parts is an unknown query
        for (String malformed : List.of("/v1/statement/executing/q1/x0", "/v1/statement/executing/q1/x0/1/2")) {
            HttpResponse<String> response = t.call("GET", malformed);
            assertEquals(404, response.statusCode(), malformed);
            assertEquals("QUERY_NOT_FOUND", json(response.body()).get("code"), malformed);
        }
        HttpResponse<String> wrongMethod = t.call("PUT", "/v1/statement");
        assertEquals(405, wrongMethod.statusCode());
        assertEquals("METHOD_NOT_ALLOWED", json(wrongMethod.body()).get("code"));
        assertEquals("不支持该请求方法", json(wrongMethod.body()).get("message"));
    }

    @Test
    void responsesAreTrinosOwnQueryResultsWithNextUriAhead()
            throws Exception
    {
        // the gateway looks for nextUri in the first 4 KB of the body; QueryResults writes it before columns and data
        start(TestAdapter.defaults());
        t.driver.on("hold", FakeDriver.untilCancelled(0));
        HttpResponse<String> response = t.submit("hold");
        String body = response.body();
        int nextUri = body.indexOf("\"nextUri\"");
        assertTrue(nextUri > 0 && nextUri < 4_096, body);
        assertTrue(nextUri < body.indexOf("\"columns\"") && body.indexOf("\"columns\"") < body.indexOf("\"data\""), body);
        Map<String, Object> first = json(body);
        assertEquals(List.of("id", "infoUri", "nextUri", "columns", "data", "stats", "warnings"), List.copyOf(first.keySet()));
        assertEquals(Map.of("name", "id", "type", "bigint", "typeSignature", Map.of("rawType", "bigint", "arguments", List.of())),
                ((List<?>) first.get("columns")).getFirst());
        assertEquals(List.of(List.of(0, "row-0")), rows(first));
        assertEquals("RUNNING", stats(first).get("state"));
        // the declared length lets the gateway refuse an oversized page up front
        assertEquals(body.getBytes(StandardCharsets.UTF_8).length, response.headers().firstValueAsLong("Content-Length").orElse(-1));
        assertTrue(response.headers().firstValue("Content-Type").orElse("").startsWith("application/json"));

        // the official client parses it
        QueryResults parsed = TrinoJsonCodec.jsonCodec(QueryResults.class).fromJson(body);
        assertEquals(first.get("id"), parsed.getId());
        assertEquals(URI.create((String) first.get("nextUri")), parsed.getNextUri());
        assertEquals(List.of("id", "name"), parsed.getColumns().stream().map(Column::getName).toList());

        // the heartbeat has no body
        HttpResponse<String> heartbeat = t.call("HEAD", path(first));
        assertEquals(200, heartbeat.statusCode());
        assertEquals(0, heartbeat.headers().firstValueAsLong("Content-Length").orElse(0));

        // a failed page carries Trino's error object
        assertEquals(204, t.call("DELETE", path(first)).statusCode());
        Map<String, Object> failed = json(t.call("GET", path(first)).body());
        assertEquals(List.of("id", "infoUri", "columns", "stats", "error", "warnings"), List.copyOf(failed.keySet()));
        assertEquals(Map.of("message", "查询已被取消", "errorCode", 3, "errorName", "USER_CANCELED", "errorType", "USER_ERROR"), error(failed));
        assertEquals("FAILED", stats(failed).get("state"));
    }

    @Test
    void nextUriKeepsTheGatewayHostAndPort()
            throws Exception
    {
        // The gateway sends the port separately from the host
        start(TestAdapter.defaults());
        t.driver.on("hold", FakeDriver.untilCancelled(0));
        Map<String, Object> first = json(t.submit("hold", Map.of(
                "X-Forwarded-Proto", "https",
                "X-Forwarded-Host", "uqp-gateway.uqp.svc.cluster.local",
                "X-Forwarded-Port", "8443")).body());

        assertTrue(((String) first.get("nextUri")).startsWith("https://uqp-gateway.uqp.svc.cluster.local:8443/v1/statement/executing/"),
                (String) first.get("nextUri"));
        assertTrue(((String) first.get("infoUri")).startsWith("https://uqp-gateway.uqp.svc.cluster.local:8443/"));
    }

    @Test
    void forwardedHeadersAsJettyReadsThem()
            throws Exception
    {
        // The first value counts, a default port is left out, the host's own port wins over X-Forwarded-Port,
        // and without forwarded headers the address the client used is kept
        start(TestAdapter.defaults());
        assertEquals("https://gw.example/ui/query.html", infoUri(Map.of("X-Forwarded-Proto", "https", "X-Forwarded-Host", "gw.example", "X-Forwarded-Port", "443")));
        assertEquals("https://gw.example:8443/ui/query.html", infoUri(Map.of("X-Forwarded-Proto", "https", "X-Forwarded-Host", "gw.example", "X-Forwarded-Port", "8443")));
        assertEquals("https://gw.example:9443/ui/query.html", infoUri(Map.of("X-Forwarded-Proto", "https", "X-Forwarded-Host", "gw.example:9443", "X-Forwarded-Port", "8443")));
        assertEquals("https://a.example:8443/ui/query.html", infoUri(Map.of("X-Forwarded-Proto", "https, http", "X-Forwarded-Host", "a.example, b.example", "X-Forwarded-Port", "8443, 80")));
        assertEquals("http://127.0.0.1:" + t.port() + "/ui/query.html", infoUri(Map.of()));
        int started = t.driver.requests.size();

        // a malformed forwarded host is refused before any query starts, so it never reaches a nextUri
        assertEquals(400, t.submit("select 1", Map.of("X-Forwarded-Host", "evil.example/path?x=1")).statusCode());
        assertEquals(started, t.driver.requests.size());
    }

    /** The infoUri of a query answered in its submit response, without the query id. */
    private String infoUri(Map<String, String> headers)
            throws Exception
    {
        String infoUri = (String) json(t.submit("select 1", headers).body()).get("infoUri");
        return infoUri.substring(0, infoUri.indexOf('?'));
    }

    @Test
    void runTimeIsReadAsTrinoReadsDurations()
    {
        assertEquals(300, AdapterServer.parseDurationSec("300s", 7));
        assertEquals(300, AdapterServer.parseDurationSec("5m", 7));
        assertEquals(300, AdapterServer.parseDurationSec(" 5 m ", 7));
        assertEquals(5_400, AdapterServer.parseDurationSec("1.5h", 7));
        assertEquals(172_800, AdapterServer.parseDurationSec("2d", 7));
        assertEquals(1, AdapterServer.parseDurationSec("500ms", 7), "rounded up to whole seconds");
        assertEquals(1, AdapterServer.parseDurationSec("0s", 7), "at least one second");
        assertEquals(90, AdapterServer.parseDurationSec("90", 7), "a number without a unit is seconds");
        assertEquals(2, AdapterServer.parseDurationSec("1.5", 7));
        assertEquals(Integer.MAX_VALUE, AdapterServer.parseDurationSec("99999999999d", 7));
        // what Trino refuses keeps the default; its units are lower case
        for (String refused : List.of("5M", "5 minutes", "-5m", "m", "abc", "", " ")) {
            assertEquals(7, AdapterServer.parseDurationSec(refused, 7), refused);
        }
        assertEquals(7, AdapterServer.parseDurationSec(null, 7));
    }

    @Test
    void malformedParamsDoNotLeakConcurrencySlots()
            throws Exception
    {
        start(TestAdapter.settings("analytic", "DB", 2, 100, 60_000, 2_000));
        // not Base64; Base64 of {}; Base64 of the broken JSON "[1,"
        for (String params : List.of("%%%not-base64", "e30=", "WzEs")) {
            HttpResponse<String> response = t.submit("select 1", Map.of("X-Uqp-Params", params));
            assertEquals(400, response.statusCode(), response.body());
            assertEquals("INVALID_PARAMS", json(response.body()).get("code"));
        }
        assertEquals(0, t.adapter.inFlight());

        t.driver.on("hold", FakeDriver.untilCancelled(0));
        assertEquals(200, t.submit("hold").statusCode());
        assertEquals(200, t.submit("hold").statusCode());
    }

    @Test
    void largeParameterHeadersAreAccepted()
            throws Exception
    {
        // X-Uqp-Params carries a query's parameters (website entry); far beyond Jetty's default 8 KiB of headers
        start(TestAdapter.defaults());
        List<Object> params = Collections.nCopies(10_000, "parameter-value");
        String header = Base64.getEncoder().encodeToString(new ObjectMapper().writeValueAsBytes(params));
        assertTrue(header.length() > 200 << 10, "header of " + header.length() + " bytes");
        HttpResponse<String> response = t.submit("select 1", Map.of("X-Uqp-Params", header));
        assertEquals(200, response.statusCode(), response.body());
        assertEquals(params, t.driver.requests.getLast().params());
    }

    @Test
    void unknownDatasourceDoesNotTakeASlot()
            throws Exception
    {
        start(TestAdapter.defaults());
        HttpResponse<String> response = t.submit("select 1", Map.of("X-Uqp-Data-Source", "404"));
        assertEquals(503, response.statusCode());
        assertEquals(0, t.adapter.inFlight());
    }

    @Test
    void concurrencyCapIsPerDatasourceAndWaitsBeforeAnswering429()
            throws Exception
    {
        // One database's cap does not block another; the 429 comes after a short wait, with Retry-After
        start(TestAdapter.settings("analytic", "DB", 8, 150, 60_000, 2_000));
        t.driver.on("hold", FakeDriver.untilCancelled(0));
        Map<String, String> cid48 = Map.of("X-Uqp-Data-Source", "48", "X-Trino-Session", "uqp_max_concurrency_per_instance=1");
        Map<String, String> cid49 = Map.of("X-Uqp-Data-Source", "49", "X-Trino-Session", "uqp_max_concurrency_per_instance=1");

        assertEquals(200, t.submit("hold", cid48).statusCode());
        long start = System.nanoTime();
        HttpResponse<String> full = t.submit("hold", cid48);
        assertEquals(429, full.statusCode());
        assertEquals("ADAPTER_FULL", json(full.body()).get("code"));
        assertEquals("5", full.headers().firstValue("Retry-After").orElse(null));
        assertTrue(System.nanoTime() - start >= 140_000_000L, "should wait for a free slot first");
        assertEquals(200, t.submit("hold", cid49).statusCode());
    }

    @Test
    void cacheAtTheInstanceLimitRefusesNewQueriesAndKeepsExistingOnesAccessible()
            throws Exception
    {
        long rowBytes = TrinoType.jsonBytes(List.of(0L, "row-0")) + 1;
        long limit = 2 * rowBytes;
        start(TestAdapter.settings("analytic", "DB", 4, 100, 60_000, 2_000, limit));
        t.driver.on("hold", FakeDriver.untilCancelled(0));
        Map<String, Object> first = json(t.submit("hold").body());
        Map<String, Object> second = json(t.submit("hold", Map.of("X-Uqp-Data-Source", "49")).body());
        await(() -> t.adapter.session((String) first.get("id")).rowCount() == 1 &&
                t.adapter.session((String) second.get("id")).rowCount() == 1, "both queries produced a row");

        assertCacheBytes(limit, limit);
        assertCacheFull(t.submit("select 1", Map.of("X-Uqp-Data-Source", "50")), "5");
        assertEquals(2, t.driver.requests.size());
        String next = path(first);
        assertEquals(200, t.call("HEAD", next).statusCode());
        assertEquals(200, t.call("GET", withToken(next, 0)).statusCode());
        assertEquals(204, t.call("DELETE", next).statusCode());
        assertEquals("USER_CANCELED", error(json(t.call("GET", next).body())).get("errorName"));
        assertCacheBytes(rowBytes, limit);
        assertEquals(200, t.submit("select 1").statusCode());
        assertEquals(204, t.call("DELETE", path(second)).statusCode());
    }

    @Test
    void finalPageIsRetryableUntilCachePressureOrRetentionExpires()
            throws Exception
    {
        AdapterServer.Settings settings = TestAdapter.settings("serving", "DB", 2, 100, 60_000, 2_000, 1);
        start(settings);
        CompletableFuture<Void> finish = new CompletableFuture<>();
        t.driver.on("delayed", (request, sink) -> {
            finish.get(10, TimeUnit.SECONDS);
            FakeDriver.rows(1).run(request, sink);
        });
        Map<String, Object> first = json(t.submit("delayed", Map.of("X-Trino-Session", "uqp_sync_wait_ms=0")).body());
        String next = path(first);
        finish.complete(null);
        await(() -> t.adapter.inFlight() == 0, "the engine has finished");
        // Unread buffer rows are protected and cannot be evicted before the client reads them.
        assertCacheFull(t.submit("select 1"), "1");

        Map<String, Object> last = json(t.call("GET", next).body());
        assertNull(last.get("nextUri"));
        assertEquals(List.of(List.of(0, "row-0")), rows(last));
        long expiry = t.adapter.session((String) first.get("id")).closedAtMs() + settings.retentionMs();
        t.adapter.reap(expiry - 1);
        // Without cache pressure, the final page remains retryable within the retention window.
        assertEquals(rows(last), rows(json(t.call("GET", next).body())));
        assertCacheBytes(TrinoType.jsonBytes(List.of(0L, "row-0")) + 1, 1);

        // Under cache pressure, AdapterServer evicts closed sessions' lastPage payloads to admit new queries.
        HttpResponse<String> admitted = t.submit("select 1");
        assertEquals(200, admitted.statusCode(), admitted.body());
        assertNull(json(admitted.body()).get("nextUri"));
        assertCacheBytes(0, 1);
        assertEquals(410, t.call("GET", next).statusCode());

        t.adapter.reap(expiry + 1);
        assertEquals(404, t.call("GET", next).statusCode());
        assertCacheBytes(0, 1);
    }

    @Test
    void waitingSubmitRechecksTheCacheBeforeStartingTheDriver()
            throws Exception
    {
        start(TestAdapter.settings("analytic", "DB", 1, 10_000, 60_000, 2_000, 1));
        CompletableFuture<Void> finish = new CompletableFuture<>();
        t.driver.on("delayed", (request, sink) -> {
            finish.get(10, TimeUnit.SECONDS);
            FakeDriver.rows(1).run(request, sink);
        });
        Map<String, Object> first = json(t.submit("delayed", Map.of("X-Trino-Session", "uqp_sync_wait_ms=0")).body());
        int lookups = t.specLookups.get();
        CompletableFuture<HttpResponse<String>> waiting = CompletableFuture.supplyAsync(() -> {
            try {
                return t.submit("select 1");
            }
            catch (Exception e) {
                throw new CompletionException(e);
            }
        });
        await(() -> t.specLookups.get() > lookups, "the second submit passed its initial cache check");
        finish.complete(null);
        assertCacheFull(waiting.get(10, TimeUnit.SECONDS), "5");
        assertEquals(1, t.driver.requests.size());
        assertEquals(0, t.adapter.inFlight(), "the refused submit returned its slot");
        assertEquals(200, t.call("GET", path(first)).statusCode());
    }

    private void assertCacheBytes(long used, long limit)
            throws Exception
    {
        HttpResponse<String> response = t.call("GET", "/readyz");
        assertEquals(200, response.statusCode());
        Map<String, Object> ready = json(response.body());
        assertEquals(used, ((Number) ready.get("cachedResultBytes")).longValue());
        assertEquals(limit, ((Number) ready.get("resultCacheMaxBytes")).longValue());
    }

    private static void assertCacheFull(HttpResponse<String> response, String retryAfter)
    {
        assertEquals(429, response.statusCode(), response.body());
        assertEquals("ADAPTER_FULL", json(response.body()).get("code"));
        assertEquals(retryAfter, response.headers().firstValue("Retry-After").orElse(null));
        assertTrue(((String) json(response.body()).get("message")).contains("结果缓存"), response.body());
    }

    @Test
    void waitingSubmitGetsTheSlotWhenItFrees()
            throws Exception
    {
        start(TestAdapter.settings("analytic", "DB", 1, 5_000, 60_000, 2_000));
        t.driver.on("hold", FakeDriver.untilCancelled(0));
        Map<String, Object> first = json(t.submit("hold").body());
        Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(200);
                t.call("DELETE", path(first));
            }
            catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        assertEquals(200, t.submit("select 1").statusCode());
    }

    @Test
    void servingEntryAnswersRetryAfterOne()
            throws Exception
    {
        start(TestAdapter.settings("serving", "DB", 1, 50, 60_000, 2_000));
        t.driver.on("hold", FakeDriver.untilCancelled(0));
        assertEquals(200, t.submit("hold").statusCode());
        HttpResponse<String> full = t.submit("hold");
        assertEquals(429, full.statusCode());
        assertEquals("1", full.headers().firstValue("Retry-After").orElse(null));
    }

    @Test
    void slotIsHeldUntilTheEngineWorkReturns()
            throws Exception
    {
        // Cancel answers at once but the slot frees only when the driver returns
        start(TestAdapter.settings("analytic", "DB", 1, 100, 60_000, 2_000));
        t.driver.on("slow-cancel", FakeDriver.untilCancelled(700));
        Map<String, Object> first = json(t.submit("slow-cancel").body());

        assertEquals(204, t.call("DELETE", path(first)).statusCode());
        assertEquals(429, t.submit("select 1").statusCode());
        await(() -> t.adapter.inFlight() == 0, "the driver returned");
        assertEquals(200, t.submit("select 1").statusCode());
    }

    @Test
    void heartbeatKeepsTheQueryAliveAndAnIdleQueryIsCanceled()
            throws Exception
    {
        // HEAD counts as activity; without paging or heartbeat the query is canceled in the engine
        start(TestAdapter.settings("analytic", "DB", 4, 100, 400, 2_000));
        t.driver.on("hold", FakeDriver.untilCancelled(0));
        Map<String, Object> first = json(t.submit("hold").body());
        String qid = (String) first.get("id");
        String path = path(first);

        Thread.sleep(250);
        assertEquals(200, t.call("HEAD", path).statusCode());
        Thread.sleep(250);
        t.adapter.reap(System.currentTimeMillis());
        assertEquals(QuerySession.State.RUNNING, t.adapter.session(qid).state());
        assertTrue(t.driver.cancels.isEmpty());

        t.adapter.reap(System.currentTimeMillis() + 1_000);
        await(() -> t.driver.cancels.contains(qid), "the abandoned query is canceled in the engine");
        Map<String, Object> page = json(t.call("GET", path).body());
        assertEquals("ABANDONED_QUERY", error(page).get("errorName"));
        await(() -> t.adapter.inFlight() == 0, "the slot is free");
        await(() -> t.audits().stream().anyMatch(a -> qid.equals(a.get("queryId")) && "ABANDONED_QUERY".equals(a.get("errorName"))),
                "the COMPLETED record says why");
    }

    @Test
    void cancelIsSentAgainWhileTheEngineKeepsRunning()
            throws Exception
    {
        // A JDBC cancel that lands just before the statement starts is lost, so the reaper sends it again,
        // and the session is kept past its retention while the engine work runs
        start(TestAdapter.defaults());
        t.driver.on("deaf", t.driver.untilCancelledTimes(3));
        Map<String, Object> first = json(t.submit("deaf").body());
        String qid = (String) first.get("id");
        assertEquals(204, t.call("DELETE", path(first)).statusCode());
        await(() -> t.driver.cancelCount(qid) == 1, "the first cancel reached the driver");
        assertEquals(1, t.adapter.inFlight(), "the slot is held while the engine runs");

        long now = System.currentTimeMillis();
        t.adapter.reap(now + 1_000);
        Thread.sleep(100);
        assertEquals(1, t.driver.cancelCount(qid), "the first cancel is still fresh");

        t.adapter.reap(now + 10_000);
        await(() -> t.driver.cancelCount(qid) == 2, "the cancel is sent again after 5 s");
        // past the 60 s retention, but the engine still runs: the session stays so the cancel can be retried
        t.adapter.reap(now + 65_000);
        Thread.sleep(100);
        assertNotNull(t.adapter.session(qid));
        assertEquals(2, t.driver.cancelCount(qid), "later retries come once a minute");

        t.adapter.reap(now + 75_000);
        await(() -> t.driver.cancelCount(qid) == 3, "the cancel is sent a third time");
        await(() -> t.adapter.inFlight() == 0, "the engine stopped and the slot is free");
        t.adapter.reap(now + 200_000);
        assertNull(t.adapter.session(qid), "removed once the engine work has returned");
    }

    @Test
    void runTimeLimitCancelsTheEngineWork()
            throws Exception
    {
        start(TestAdapter.defaults());
        t.driver.on("hold", FakeDriver.untilCancelled(0));
        Map<String, Object> first = json(t.submit("hold", Map.of("X-Trino-Session", "query_max_run_time=1s")).body());
        String qid = (String) first.get("id");

        t.adapter.reap(System.currentTimeMillis() + 1_500);
        await(() -> t.driver.cancels.contains(qid), "the engine work is canceled");
        Map<String, Object> page = json(t.call("GET", path(first)).body());
        assertEquals("EXCEEDED_TIME_LIMIT", error(page).get("errorName"));
    }

    @Test
    void sessionSchemaAndCatalogReachTheDriver()
            throws Exception
    {
        start(TestAdapter.defaults());
        assertEquals(200, t.submit("select 1", Map.of("X-Trino-Catalog", "c48", "X-Trino-Schema", "reporting")).statusCode());
        ExecutionRequest request = t.driver.requests.getFirst();
        assertEquals("48", request.cid());
        assertEquals("c48", request.catalog());
        assertEquals("reporting", request.schema());
    }

    @Test
    void lastPageCanBeFetchedAgainButOlderPagesAreGone()
            throws Exception
    {
        start(TestAdapter.defaults());
        t.driver.on("slow", FakeDriver.slowRows(300, 10, 5));
        Map<String, Object> page = json(t.submit("slow", Map.of("X-Trino-Session", "uqp_sync_wait_ms=10")).body());
        String lastPath = null;
        while (page.get("nextUri") != null) {
            lastPath = path(page);
            page = json(t.call("GET", lastPath).body());
        }
        assertNotNull(lastPath);
        HttpResponse<String> again = t.call("GET", lastPath);
        assertEquals(200, again.statusCode());
        assertEquals(page.get("data"), json(again.body()).get("data"));
        assertEquals("FINISHED", stats(json(again.body())).get("state"));
        assertEquals(404, t.call("GET", withToken(lastPath, token(lastPath) + 1)).statusCode());
        assertEquals(410, t.call("GET", withToken(lastPath, token(lastPath) - 1)).statusCode());
    }

    @Test
    void pagesStayWithinOneMegabyte()
            throws Exception
    {
        // Wide rows are split over pages by size, not by a fixed row count
        start(TestAdapter.defaults());
        String wide = "x".repeat(100_000);
        t.driver.on("wide", (request, sink) -> {
            sink.onColumns(List.of(new ColumnDef("payload", TrinoType.VARCHAR)));
            for (int i = 0; i < 40; i++) {
                if (!sink.onRow(List.of(wide))) {
                    return;
                }
            }
            sink.onCompleted(1);
        });
        HttpResponse<String> response = t.submit("wide", Map.of("X-Trino-Session", "uqp_sync_wait_ms=2000"));
        Map<String, Object> page = json(response.body());
        int pages = 1;
        int total = rows(page).size();
        assertTrue(response.body().length() <= AdapterServer.PAGE_MAX_BYTES + 4_096, "page of " + response.body().length() + " bytes");
        while (page.get("nextUri") instanceof String next) {
            HttpResponse<String> r = t.call("GET", next);
            assertTrue(r.body().length() <= AdapterServer.PAGE_MAX_BYTES + 4_096, "page of " + r.body().length() + " bytes");
            page = json(r.body());
            total += rows(page).size();
            pages++;
        }
        assertEquals(40, total);
        assertTrue(pages >= 4);
    }

    @Test
    void pagesGoOutUncompressedWithTheirLength()
            throws Exception
    {
        // the gateway reads nextUri in the first 4 KB of the body as sent, and refuses an oversized page by its declared length
        start(TestAdapter.defaults());
        String wide = "x".repeat(100_000);
        t.driver.on("wide", (request, sink) -> {
            sink.onColumns(List.of(new ColumnDef("payload", TrinoType.VARCHAR)));
            for (int i = 0; i < 20; i++) {
                if (!sink.onRow(List.of(wide))) {
                    return;
                }
            }
            sink.onCompleted(1);
        });
        Map<String, String> acceptCompressed = Map.of("Accept-Encoding", "gzip, deflate, br");
        HttpResponse<String> response = t.submit("wide", acceptCompressed);
        int largePages = 0;
        while (true) {
            assertEquals(200, response.statusCode());
            assertTrue(response.headers().firstValue("Content-Encoding").isEmpty(), "a compressed page");
            long bytes = response.body().getBytes(StandardCharsets.UTF_8).length;
            assertEquals(bytes, response.headers().firstValueAsLong("Content-Length").orElse(-1), "the declared length");
            if (bytes > 64 << 10) {
                largePages++;
            }
            if (!(json(response.body()).get("nextUri") instanceof String next)) {
                break;
            }
            response = t.call("GET", next, acceptCompressed);
        }
        assertTrue(largePages >= 2, "large pages: " + largePages);
    }

    @Test
    void pagesOfNarrowRowsStayWithinOneMegabyte()
            throws Exception
    {
        // The comma between rows counts too; with short rows it adds about 8% to a page
        start(TestAdapter.defaults());
        t.driver.on("narrow", FakeDriver.rows(150_000));
        HttpResponse<String> response = t.submit("narrow", Map.of("X-Trino-Session", "uqp_max_result_rows=200000"));
        assertTrue(response.body().length() <= AdapterServer.PAGE_MAX_BYTES + 2_048, "page of " + response.body().length() + " bytes");
        Map<String, Object> page = json(response.body());
        long total = rows(page).size();
        int pages = 1;
        while (page.get("nextUri") instanceof String next) {
            HttpResponse<String> r = t.call("GET", next);
            assertTrue(r.body().length() <= AdapterServer.PAGE_MAX_BYTES + 2_048, "page of " + r.body().length() + " bytes");
            page = json(r.body());
            total += rows(page).size();
            pages++;
        }
        assertNull(page.get("error"));
        assertEquals(150_000, total);
        assertTrue(pages >= 3, "pages: " + pages);
    }

    @Test
    void submitWaitsAtMost200Milliseconds()
            throws Exception
    {
        // LLD §5.3: the submit response waits min(uqp_sync_wait_ms, 200 ms)
        start(TestAdapter.defaults());
        t.driver.on("late", (request, sink) -> {
            sink.onColumns(FakeDriver.COLUMNS);
            Thread.sleep(3_000);
            sink.onRow(List.of(1L, "late"));
            sink.onCompleted(1);
        });
        long start = System.nanoTime();
        Map<String, Object> first = json(t.submit("late", Map.of("X-Trino-Session", "uqp_sync_wait_ms=5000")).body());
        assertTrue(System.nanoTime() - start < 2_000_000_000L, "the submit waited too long");
        assertNotNull(first.get("nextUri"));
        assertEquals(204, t.call("DELETE", path(first)).statusCode());
    }

    @Test
    void queryStartsWithTheConnectionSpecCurrentAfterTheAdmissionWait()
            throws Exception
    {
        // A credential refresh during the admission wait must not hand the driver the old credentials
        start(TestAdapter.settings("analytic", "DB", 1, 5_000, 60_000, 2_000));
        t.driver.on("hold", FakeDriver.untilCancelled(0));
        Map<String, Object> first = json(t.submit("hold").body());
        CompletableFuture<HttpResponse<String>> waiting = CompletableFuture.supplyAsync(() -> {
            try {
                return t.submit("select 1");
            }
            catch (Exception e) {
                throw new CompletionException(e);
            }
        });
        // the second submit has looked up version 1 and waits for the slot
        Thread.sleep(300);
        t.secretVersion.set(2);
        assertEquals(204, t.call("DELETE", path(first)).statusCode());
        assertEquals(200, waiting.get(10, TimeUnit.SECONDS).statusCode());
        assertEquals("select 1", t.driver.requests.getLast().sql());
        assertEquals(2, t.driver.connections.getLast().secretVersion());
    }

    @Test
    void errorMessageInTheCompletedRecordIsAtMost2KB()
            throws Exception
    {
        // LLD §4.3: 2 KB of UTF-8, not 2048 characters (a Chinese character is 3 bytes)
        start(TestAdapter.defaults());
        String longMessage = "表不存在".repeat(1_000);
        t.driver.on("bad", (request, sink) -> sink.onFailed("JDBC_EXECUTION_ERROR", longMessage));
        String qid = (String) json(t.submit("bad").body()).get("id");
        await(() -> t.audits().stream().anyMatch(a -> qid.equals(a.get("queryId"))), "the COMPLETED record");
        String message = (String) t.audits().stream().filter(a -> qid.equals(a.get("queryId"))).findFirst().orElseThrow().get("errorMessage");
        int bytes = message.getBytes(StandardCharsets.UTF_8).length;
        assertTrue(bytes <= 2_048 && bytes > 2_040, "errorMessage of " + bytes + " bytes");
        assertTrue(longMessage.startsWith(message));

        assertEquals("ab", AdapterServer.truncateUtf8("abc", 2));
        assertEquals("a", AdapterServer.truncateUtf8("a表", 3), "never half a character");
        assertEquals("a😀", AdapterServer.truncateUtf8("a😀b", 5));
        assertEquals("a", AdapterServer.truncateUtf8("a😀b", 4), "never half a surrogate pair");
        assertNull(AdapterServer.truncateUtf8(null, 10));
    }

    @Test
    void completedRecordCarriesTheLldFields()
            throws Exception
    {
        start(TestAdapter.settings("analytic", "SPARK", 4, 100, 60_000, 2_000));
        t.driver.on("select region", FakeDriver.rows(3));
        t.driver.on("bad", (request, sink) -> sink.onFailed("SPARK_EXECUTION_ERROR", "Table not found: nope"));
        Map<String, String> headers = new HashMap<>();
        headers.put("X-Uqp-Data-Source", "30");
        headers.put("X-Trino-Client-Tags", "uqp.rg=rg_etl,uqp.tenant=finance,uqp.wl=ETL,uqp.ds=30,uqp.pool=pool-b");
        headers.put("X-Trino-Schema", "sales");
        String qid = (String) json(t.submit("select region", headers).body()).get("id");
        String badQid = (String) json(t.submit("bad", headers).body()).get("id");

        await(() -> t.audits().size() == 2, "two COMPLETED records");
        Map<String, Object> ok = t.audits().stream().filter(a -> qid.equals(a.get("queryId"))).findFirst().orElseThrow();
        assertEquals("COMPLETED", ok.get("recordType"));
        assertNotNull(ok.get("recordId"));
        assertNotNull(ok.get("recordTime"));
        assertEquals("db-analytic-g1", ok.get("adapterGroup"));
        assertEquals("uqp-db-adapter-analytic-0", ok.get("adapterInstance"));
        assertEquals("analytic", ok.get("usage"));
        assertEquals("alice", ok.get("account"));
        assertEquals("finance", ok.get("tenant"));
        assertEquals("rg_etl", ok.get("resourceGroup"));
        assertEquals("pool-b", ok.get("sparkPool"));
        assertEquals("ETL", ok.get("workload"));
        assertEquals("30", ok.get("cid"));
        assertEquals("SPARK", ok.get("engine"));
        assertEquals("sales", ok.get("schema"));
        assertEquals("select region", ok.get("sql"));
        assertEquals("FINISHED", ok.get("state"));
        assertNull(ok.get("errorName"));
        long createTime = ((Number) ok.get("createTime")).longValue();
        long endTime = ((Number) ok.get("endTime")).longValue();
        assertTrue(createTime <= endTime);
        assertNotNull(ok.get("elapsedMs"));
        assertNotNull(ok.get("queuedMs"));
        // meter contract: Spark usage is submit to terminal state
        assertEquals(endTime - createTime, ((Number) ok.get("usageMs")).longValue());
        assertEquals(3, ((Number) ok.get("rows")).intValue());
        // the meter reads account and usageMs; the old duplicates are gone
        assertFalse(ok.containsKey("user"));
        assertFalse(ok.containsKey("sparkExecTimeMs"));
        assertFalse(ok.containsKey("wallTimeMs"));

        Map<String, Object> failed = t.audits().stream().filter(a -> badQid.equals(a.get("queryId"))).findFirst().orElseThrow();
        assertEquals("FAILED", failed.get("state"));
        assertEquals("finance", failed.get("tenant"));
        assertEquals("SPARK_EXECUTION_ERROR", failed.get("errorName"));
        assertEquals("Table not found: nope", failed.get("errorMessage"));
    }

    @Test
    void resourceGroupComesOnlyFromTheGatewayTag()
            throws Exception
    {
        // A query without uqp.rg (website entry, or a direct call) must not be charged to an invented group
        start(TestAdapter.defaults());
        String tagged = (String) json(t.submit("select 1", Map.of("X-Trino-Client-Tags", "uqp.rg=rg_vip,uqp.wl=ADHOC")).body()).get("id");
        String untagged = (String) json(t.submit("select 1").body()).get("id");
        await(() -> t.audits().size() == 2, "two COMPLETED records");
        assertEquals("rg_vip", record(tagged).get("resourceGroup"));
        assertNull(record(tagged).get("tenant"));
        assertNull(record(untagged).get("resourceGroup"));
        // database queries are not metered by time
        assertNull(record(untagged).get("usageMs"));
        assertEquals("MYSQL", record(untagged).get("engine"));
    }

    @Test
    void everySparkQueryGetsExactlyOneCompletedRecordWithItsOccupancy()
            throws Exception
    {
        // Finished, failed, canceled, abandoned and drained queries are all charged, once, submit to end
        start(TestAdapter.settings("analytic", "SPARK", 8, 100, 60_000, 300));
        t.driver.on("ok", (request, sink) -> {
            sink.onColumns(FakeDriver.COLUMNS);
            Thread.sleep(30);
            sink.onRow(List.of(1L, "a"));
            sink.onCompleted(1);
        });
        t.driver.on("bad", (request, sink) -> {
            Thread.sleep(30);
            sink.onFailed("SPARK_EXECUTION_ERROR", "boom");
        });
        t.driver.on("hold", FakeDriver.untilCancelled(0));
        Map<String, String> headers = Map.of("X-Uqp-Data-Source", "30", "X-Trino-Client-Tags", "uqp.rg=rg_etl,uqp.pool=pool-a");
        String finished = (String) json(t.submit("ok", headers).body()).get("id");
        String failed = (String) json(t.submit("bad", headers).body()).get("id");
        Map<String, Object> canceledFirst = json(t.submit("hold", headers).body());
        String canceled = (String) canceledFirst.get("id");
        String abandoned = (String) json(t.submit("hold", headers).body()).get("id");

        Thread.sleep(30);
        assertEquals(204, t.call("DELETE", path(canceledFirst)).statusCode());
        // only the abandoned query is still open: the others ended in their submit response or were canceled
        t.adapter.reap(System.currentTimeMillis() + 120_000);
        await(() -> t.audits().stream().anyMatch(a -> abandoned.equals(a.get("queryId"))), "the abandoned query's record");
        String drained = (String) json(t.submit("hold", headers).body()).get("id");
        Thread.sleep(30);
        t.adapter.drain();
        await(() -> t.adapter.inFlight() == 0, "every engine call returned");
        // a late cancel or failure of an ended query must not add a second record
        t.adapter.reap(System.currentTimeMillis() + 240_000);
        Thread.sleep(200);

        Map<String, String> expected = Map.of(
                finished, "FINISHED",
                failed, "SPARK_EXECUTION_ERROR",
                canceled, "USER_CANCELED",
                abandoned, "ABANDONED_QUERY",
                drained, "INSTANCE_STOPPING");
        assertEquals(5, t.audits().size(), "one record per query: " + t.audits());
        for (Map.Entry<String, String> e : expected.entrySet()) {
            Map<String, Object> r = record(e.getKey());
            assertEquals(e.getValue(), "FINISHED".equals(e.getValue()) ? r.get("state") : r.get("errorName"));
            long usage = ((Number) r.get("usageMs")).longValue();
            assertEquals(((Number) r.get("endTime")).longValue() - ((Number) r.get("createTime")).longValue(), usage);
            assertTrue(usage > 0, e.getValue() + " usageMs " + usage);
            assertEquals("rg_etl", r.get("resourceGroup"));
            assertEquals("pool-a", r.get("sparkPool"));
            assertEquals("SPARK", r.get("engine"));
        }
    }

    @Test
    void sparkGetsNoResultCapsUnlessTheRequestCarriesThem()
            throws Exception
    {
        // C5 / HLD §5.2: Spark has no row or byte guard by default, only the 3 h run-time limit
        start(TestAdapter.settings("analytic", "SPARK", 4, 100, 60_000, 2_000));
        t.driver.on("many", FakeDriver.rows(60_000));
        Map<String, Object> last = t.follow(json(t.submit("many", Map.of("X-Uqp-Data-Source", "30")).body())).getLast();
        assertNull(last.get("error"));
        assertEquals("FINISHED", stats(last).get("state"));
        ExecutionRequest request = t.driver.requests.getFirst();
        assertEquals(0, request.maxRows());
        assertEquals(AdapterServer.DEFAULT_SPARK_RUN_TIME_SEC, request.maxRunTimeSec());

        Map<String, Object> capped = t.follow(json(t.submit("many", Map.of(
                "X-Uqp-Data-Source", "30", "X-Trino-Session", "uqp_max_result_rows=1000,query_max_run_time=600s")).body())).getLast();
        assertEquals("EXCEEDED_RESULT_LIMIT", error(capped).get("errorName"));
        assertEquals(600, t.driver.requests.getLast().maxRunTimeSec());

        // nor the 50 MiB byte guard: 52 rows of 1 MiB finish, unless the request carries a byte cap
        t.driver.on("wide", wideRows(52));
        Map<String, Object> page = json(t.submit("wide", Map.of("X-Uqp-Data-Source", "30")).body());
        int count = rows(page).size();
        while (page.get("nextUri") instanceof String next) {
            page = json(t.call("GET", next).body());
            count += rows(page).size();
        }
        assertNull(page.get("error"));
        assertEquals(52, count);
        Map<String, Object> bytesCapped = t.follow(json(t.submit("wide", Map.of(
                "X-Uqp-Data-Source", "30", "X-Trino-Session", "uqp_max_result_bytes=" + (10L << 20))).body())).getLast();
        assertEquals("EXCEEDED_RESULT_LIMIT", error(bytesCapped).get("errorName"));
    }

    /** Rows of about 1 MiB of JSON each. */
    private static FakeDriver.Behavior wideRows(int count)
    {
        String wide = "x".repeat(1 << 20);
        return (request, sink) -> {
            sink.onColumns(FakeDriver.COLUMNS);
            for (long i = 0; i < count; i++) {
                if (!sink.onRow(List.of(i, wide))) {
                    return;
                }
            }
            sink.onCompleted(1);
        };
    }

    @Test
    void databaseQueriesKeepTheSafetyCaps()
            throws Exception
    {
        start(TestAdapter.defaults());
        t.driver.on("many", FakeDriver.rows(60_000));
        Map<String, Object> last = t.follow(json(t.submit("many").body())).getLast();
        assertEquals("EXCEEDED_RESULT_LIMIT", error(last).get("errorName"));
        ExecutionRequest request = t.driver.requests.getFirst();
        assertEquals(AdapterServer.DEFAULT_DB_MAX_ROWS, request.maxRows());
        assertEquals(AdapterServer.DEFAULT_DB_RUN_TIME_SEC, request.maxRunTimeSec());
        assertEquals(AdapterServer.DEFAULT_DB_MAX_ROWS, AdapterServer.resultCap("0", AdapterServer.DEFAULT_DB_MAX_ROWS));
        assertEquals(7, AdapterServer.resultCap("7", AdapterServer.DEFAULT_DB_MAX_ROWS));
        assertEquals(0, AdapterServer.resultCap(null, 0));

        // the 50 MiB byte guard as well
        t.driver.on("wide", wideRows(52));
        assertEquals("EXCEEDED_RESULT_LIMIT", error(t.follow(json(t.submit("wide").body())).getLast()).get("errorName"));
    }

    @Test
    void finishedQueryStoppedBeforeItsLastPageKeepsItsOneRecord()
            throws Exception
    {
        // Engine work that finished is charged once, even when the client cancels or abandons the query
        // before reading its last page, or a drain stops it
        start(TestAdapter.settings("analytic", "SPARK", 8, 100, 60_000, 300));
        // about 1.2 MB: the first page takes 1 MiB, the engine finishes, the rest waits for the client
        t.driver.on("finished", FakeDriver.rows(60_000));
        Map<String, String> headers = Map.of("X-Uqp-Data-Source", "30", "X-Trino-Client-Tags", "uqp.rg=rg_etl,uqp.pool=pool-a");
        Map<String, Object> canceledFirst = json(t.submit("finished", headers).body());
        String canceled = (String) canceledFirst.get("id");
        String abandoned = (String) json(t.submit("finished", headers).body()).get("id");
        await(() -> t.audits().size() == 2, "the FINISHED records");
        for (String id : List.of(canceled, abandoned)) {
            assertEquals(QuerySession.State.FINISHED, t.adapter.session(id).state());
            assertEquals(0, t.adapter.session(id).closedAtMs(), "the last page is not read yet");
        }
        assertEquals(204, t.call("DELETE", path(canceledFirst)).statusCode());
        t.adapter.reap(System.currentTimeMillis() + 120_000);

        String drained = (String) json(t.submit("finished", headers).body()).get("id");
        await(() -> t.audits().size() == 3, "the third FINISHED record");
        assertEquals(0, t.adapter.session(drained).closedAtMs(), "the last page is not read yet");
        t.adapter.drain();
        Thread.sleep(200);

        assertEquals(3, t.audits().size(), "one record per query: " + t.audits());
        assertTrue(t.audits().stream().allMatch(a -> "FINISHED".equals(a.get("state")) && a.get("errorName") == null), t.audits().toString());
        assertTrue(t.audits().stream().map(a -> a.get("queryId")).toList().containsAll(List.of(canceled, abandoned, drained)));
    }

    private Map<String, Object> record(String queryId)
    {
        return t.audits().stream().filter(a -> queryId.equals(a.get("queryId"))).findFirst().orElseThrow();
    }

    @Test
    void unreachableKafkaCountsTheCanceledQueryAsDropped()
            throws Exception
    {
        t = new TestAdapter(keyDir, TestAdapter.defaults(), TestAdapter.unreachableKafka(500), null);
        assertEquals(0, json(t.call("GET", "/readyz").body()).get("droppedAuditRecords"));
        t.driver.on("hold", FakeDriver.untilCancelled(0));
        Map<String, Object> first = json(t.submit("hold").body());
        assertEquals(204, t.call("DELETE", path(first)).statusCode());
        await(() -> t.audit.dropped() == 1, "the producer reports the failed handoff");
        assertEquals(1, json(t.call("GET", "/readyz").body()).get("droppedAuditRecords"));
        await(() -> t.driver.cancels.contains((String) first.get("id")), "the engine work is canceled");
    }

    @ParameterizedTest
    @ValueSource(strings = {"USER_CANCELED", "ABANDONED_QUERY", "INSTANCE_STOPPING"})
    void stoppedQueriesReachTheEngineWhileKafkaIsBlocked(String reason)
            throws Exception
    {
        CountDownLatch sending = new CountDownLatch(2);
        CountDownLatch resume = new CountDownLatch(1);
        AtomicInteger attempts = new AtomicInteger();
        MockProducer<String, String> kafka = new MockProducer<>(true, new StringSerializer(), new StringSerializer()) {
            @Override
            public Future<RecordMetadata> send(ProducerRecord<String, String> record, Callback callback)
            {
                int attempt = attempts.incrementAndGet();
                sending.countDown();
                try {
                    resume.await();
                }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
                if (attempt == 1) {
                    throw new org.apache.kafka.common.errors.TimeoutException("Kafka buffer unavailable");
                }
                return super.send(record, callback);
            }
        };
        t = new TestAdapter(keyDir, TestAdapter.settings("analytic", "DB", 2, 0, 60_000, 0), kafka, null);
        t.driver.on("hold", t.driver.untilCancelledTimes(1));
        Map<String, String> headers = Map.of("X-Trino-Session", "query_max_run_time=600s,uqp_sync_wait_ms=0");
        Map<String, Object> first = json(t.submit("hold", headers).body());
        Map<String, Object> second = json(t.submit("hold", headers).body());
        List<String> ids = List.of((String) first.get("id"), (String) second.get("id"));
        await(() -> t.driver.active.get() == 2, "both engine queries started");
        try (var controls = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                if ("USER_CANCELED".equals(reason)) {
                    var a = controls.submit(() -> t.call("DELETE", path(first)));
                    var b = controls.submit(() -> t.call("DELETE", path(second)));
                    assertEquals(204, a.get(5, TimeUnit.SECONDS).statusCode());
                    assertEquals(204, b.get(5, TimeUnit.SECONDS).statusCode());
                }
                else {
                    Runnable stop = "ABANDONED_QUERY".equals(reason)
                            ? () -> t.adapter.reap(System.currentTimeMillis() + 120_000)
                            : t.adapter::drain;
                    controls.submit(stop).get(5, TimeUnit.SECONDS);
                }
                assertTrue(sending.await(5, TimeUnit.SECONDS), "both sends may block concurrently");
                await(() -> t.driver.cancels.containsAll(ids) && t.driver.active.get() == 0, "both engine cancels finished");
                assertEquals(2, t.adapter.inFlight(), "blocked sends still own their original permits");
                if (!"INSTANCE_STOPPING".equals(reason)) {
                    assertEquals(429, t.submit("select 1").statusCode());
                }
            }
            finally {
                resume.countDown();
            }
        }
        await(() -> t.adapter.inFlight() == 0, "permits released after both send attempts returned");
        assertEquals(2, attempts.get());
        assertEquals(1, t.audit.dropped());
        assertEquals(1, kafka.history().size());
        var sent = kafka.history().getFirst();
        assertTrue(ids.contains(sent.key()));
        assertEquals(reason, json(sent.value()).get("errorName"));
        if (!"INSTANCE_STOPPING".equals(reason)) {
            assertEquals(200, t.submit("select 1").statusCode());
        }
    }

    @Test
    void drainCancelsLeftoverQueriesWithInstanceStopping()
            throws Exception
    {
        start(TestAdapter.settings("analytic", "DB", 4, 100, 60_000, 300));
        t.driver.on("hold", FakeDriver.untilCancelled(0));
        String qid = (String) json(t.submit("hold").body()).get("id");

        long start = System.nanoTime();
        Thread drainer = Thread.ofVirtual().start(t.adapter::drain);
        await(() -> {
            try {
                return t.call("GET", "/readyz").statusCode() == 503;
            }
            catch (Exception e) {
                return false;
            }
        }, "readyz answers 503");
        HttpResponse<String> refused = t.submit("hold");
        assertEquals(503, refused.statusCode());
        assertEquals("ADAPTER_DRAINING", json(refused.body()).get("code"));
        drainer.join(5_000);
        assertFalse(drainer.isAlive());
        assertTrue(System.nanoTime() - start >= 250_000_000L, "waits for the running query first");
        assertEquals("INSTANCE_STOPPING", t.adapter.session(qid).errorName());
        await(() -> t.driver.cancels.contains(qid), "the engine work is canceled");
        await(() -> t.adapter.inFlight() == 0, "the engine work returned");
        await(() -> t.audits().stream().anyMatch(a -> qid.equals(a.get("queryId")) && "INSTANCE_STOPPING".equals(a.get("errorName"))),
                "the COMPLETED record says why");
    }

    @Test
    void drainEndsAsSoonAsNoQueryIsRunning()
            throws Exception
    {
        start(TestAdapter.settings("analytic", "DB", 4, 100, 60_000, 10_000));
        assertEquals(200, t.submit("select 1").statusCode());
        long start = System.nanoTime();
        t.adapter.drain();
        assertTrue(System.nanoTime() - start < 2_000_000_000L);
    }

    @Test
    void adminCancelStopsRunningQueryAndRequiresGatewaySubject()
            throws Exception
    {
        start(TestAdapter.defaults());
        t.driver.on("hold", FakeDriver.untilCancelled(0));
        String qid = (String) json(t.submit("hold").body()).get("id");

        HttpResponse<String> nonGateway = t.call("POST", "/internal/v1/queries/" + qid + "/cancel",
                Map.of("Authorization", "Bearer " + t.keys.sign("alice")));
        assertEquals(403, nonGateway.statusCode());
        assertEquals("FORBIDDEN", json(nonGateway.body()).get("code"));

        HttpResponse<String> canceled = t.call("POST", "/internal/v1/queries/" + qid + "/cancel");
        assertEquals(200, canceled.statusCode());
        assertEquals(Boolean.TRUE, json(canceled.body()).get("canceled"));
        await(() -> t.driver.cancels.contains(qid), "engine work is canceled by adminCancel");
        await(() -> t.adapter.inFlight() == 0, "in-flight slot is released");

        HttpResponse<String> missing = t.call("POST", "/internal/v1/queries/unknown_query_id/cancel");
        assertEquals(200, missing.statusCode());
        assertEquals(Boolean.FALSE, json(missing.body()).get("canceled"));
    }

    @Test
    void exceededResultLimitDuringSubmitKeepsSessionForRecancelUntilDriverExits()
            throws Exception
    {
        assertEquals(15_000L, AdapterServer.DEFAULT_RETENTION_MS);
        start(TestAdapter.defaults());
        CountDownLatch tripped = new CountDownLatch(1);
        t.driver.on("stuck-after-limit", (request, sink) -> {
            sink.onColumns(FakeDriver.COLUMNS);
            assertTrue(sink.onRow(List.of(1L, "r1")));
            assertFalse(sink.onRow(List.of(2L, "r2")));
            tripped.countDown();
            // Simulate a driver whose inline cancel failed and stays running until reap() retries cancel()
            while (t.driver.cancelCount(request.queryId()) < 1) {
                Thread.sleep(5);
            }
        });

        Map<String, Object> first = json(t.submit("stuck-after-limit",
                Map.of("X-Trino-Session", "uqp_max_result_rows=1,uqp_sync_wait_ms=200")).body());
        String qid = (String) first.get("id");
        assertTrue(tripped.await(5, TimeUnit.SECONDS));
        assertNull(first.get("nextUri"));
        assertEquals("EXCEEDED_RESULT_LIMIT", error(first).get("errorName"));
        // Session must remain registered while driver is still running so reap() can retry cancellation
        assertNotNull(t.adapter.session(qid));
        assertEquals(1, t.adapter.session(qid).cancelsSent());
        assertCacheBytes(0, TestAdapter.defaults().resultCacheMaxBytes());

        t.adapter.reap(System.currentTimeMillis() + AdapterServer.FIRST_RECANCEL_MS + 1_000L);
        await(() -> t.driver.cancelCount(qid) >= 1, "reap retried cancel after EXCEEDED_RESULT_LIMIT");
        await(() -> t.adapter.inFlight() == 0, "driver exited and permit released");
        await(() -> t.adapter.session(qid) == null, "session removed once driver finished");
    }

    @Test
    void kafkaSendErrorStillReleasesConcurrencyPermit()
            throws Exception
    {
        MockProducer<String, String> brokenKafka = new MockProducer<>(true, new StringSerializer(), new StringSerializer()) {
            @Override
            public Future<RecordMetadata> send(ProducerRecord<String, String> record, Callback callback)
            {
                throw new AssertionError("unexpected fatal error in Kafka send");
            }
        };
        t = new TestAdapter(keyDir, TestAdapter.settings("analytic", "DB", 1, 100, 60_000, 2_000), brokenKafka, null);
        assertEquals(200, t.submit("select 1").statusCode());
        await(() -> t.adapter.inFlight() == 0, "permit released even when audit publish throws an Error");
        assertEquals(200, t.submit("select 1").statusCode());
    }
}
