package io.uqp.adapter;

import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.common.errors.TimeoutException;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static io.uqp.adapter.TestAdapter.await;
import static io.uqp.adapter.TestAdapter.json;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AdapterMetricsTest
{
    private static double value(String scrape, String series)
    {
        String line = scrape.lines().filter(s -> s.startsWith(series + " ")).findFirst().orElseThrow(() -> new AssertionError(series + " missing"));
        return Double.parseDouble(line.substring(series.length() + 1));
    }

    private static HttpResponse<String> get(HttpClient client, String url)
            throws IOException, InterruptedException
    {
        return client.send(HttpRequest.newBuilder(URI.create(url)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void scrapeTracksQueriesCacheRefusalsAndAuditFailuresOnItsOwnPort(@TempDir Path keys)
            throws Exception
    {
        MockProducer<String, String> kafka = new MockProducer<>(false, new StringSerializer(), new StringSerializer());
        var settings = TestAdapter.settings("analytic", "DB", 1, 0, 60_000, 0, 1);
        String dropped = "uqp_audit_dropped_total{source=\"adapter\"}";
        String concurrency = "uqp_adapter_rejected_total{reason=\"concurrency\"}";
        String cache = "uqp_adapter_rejected_total{reason=\"result_cache\"}";
        try (HttpClient client = HttpClient.newHttpClient()) {
            String endpoint;
            try (TestAdapter t = new TestAdapter(keys, settings, kafka, null)) {
                String base = "http://127.0.0.1:" + t.adapter.startMetrics(0);
                endpoint = base + "/metrics";
                HttpResponse<String> healthy = get(client, endpoint);
                assertEquals(200, healthy.statusCode());
                assertTrue(healthy.headers().firstValue("Content-Type").orElseThrow().startsWith("text/plain; version=0.0.4"));
                assertTrue(healthy.body().contains("jvm_memory_used_bytes"));
                for (String series : List.of("uqp_adapter_running_queries", "uqp_adapter_draining", "uqp_adapter_cached_result_bytes", dropped, concurrency, cache)) {
                    assertEquals(0, value(healthy.body(), series));
                }
                assertEquals(1, value(healthy.body(), "uqp_adapter_result_cache_max_bytes"));
                assertEquals(404, get(client, base + "/readyz").statusCode());
                assertEquals(404, get(client, base + "/v1/statement").statusCode());
                assertEquals(404, t.call("GET", "/metrics").statusCode());

                CountDownLatch emitRow = new CountDownLatch(1);
                t.driver.on("delayed", (req, sink) -> {
                    if (!emitRow.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("timed out waiting to emit row");
                    }
                    sink.onColumns(FakeDriver.COLUMNS);
                    sink.onRow(List.of(1L, "cached"));
                    sink.onCompleted(1);
                });
                var first = json(t.submit("delayed", Map.of("X-Trino-Session", "uqp_sync_wait_ms=0")).body());
                try {
                    await(() -> t.driver.active.get() == 1, "engine entered execute");
                    assertEquals(1, value(get(client, endpoint).body(), "uqp_adapter_running_queries"));
                    assertEquals(429, t.submit("another").statusCode());
                }
                finally {
                    emitRow.countDown();
                }
                await(() -> t.adapter.inFlight() == 0, "driver exited and audit record reached the producer");
                assertTrue(kafka.errorNext(new TimeoutException("delivery failed")));
                // Unread buffered rows occupy the cache and reject new submits with result_cache 429
                assertEquals(429, t.submit("another", Map.of("X-Uqp-Data-Source", "unregistered_label")).statusCode());
                assertEquals(200, t.call("GET", (String) first.get("nextUri")).statusCode());

                t.adapter.drain();
                var ready = t.call("GET", "/readyz");
                assertEquals(503, ready.statusCode());
                var state = json(ready.body());
                String failed = get(client, endpoint).body();
                assertEquals(0, value(failed, "uqp_adapter_running_queries"));
                assertEquals(1, value(failed, "uqp_adapter_draining"));
                assertEquals(1, value(failed, dropped));
                assertEquals(1, ((Number) state.get("droppedAuditRecords")).longValue());
                assertEquals(1, value(failed, concurrency));
                assertEquals(1, value(failed, cache));
                long bytes = ((Number) state.get("cachedResultBytes")).longValue();
                assertTrue(bytes > 0, "retryable last page still owns its bytes");
                assertEquals(bytes, value(failed, "uqp_adapter_cached_result_bytes"));
                assertFalse(failed.contains("unregistered_label"));
                t.adapter.reap(System.currentTimeMillis() + 120_000);
                assertEquals(0, value(get(client, endpoint).body(), "uqp_adapter_cached_result_bytes"));
            }
            assertThrows(IOException.class, () -> get(client, endpoint));
        }
    }
}
