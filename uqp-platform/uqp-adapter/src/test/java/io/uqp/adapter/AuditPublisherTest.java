package io.uqp.adapter;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.errors.TimeoutException;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AuditPublisherTest
{
    @Test
    @ResourceLock(Resources.SYSTEM_OUT)
    void terminalReceiptPrecedesKafkaAndSurvivesDisabledAndUnreachableBrokers()
            throws IOException
    {
        Map<String, Object> expected = Map.of(
                "recordType", "COMPLETED", "queryId", "q1", "tenant", "tenant-a", "engine", "SPARK",
                "account", "alice", "resourceGroup", "rg-a", "usage", "analytic", "usageMs", 45,
                "endTime", 1000, "state", "FINISHED");
        Map<String, Object> completion = new LinkedHashMap<>(expected);
        completion.put("sql", "SELECT private_data");
        completion.put("errorMessage", "sensitive error text\nUQP_USAGE_RECEIPT {}");
        completion.put("token", "private-token");

        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        PrintStream console = System.out;
        try (PrintStream captured = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
            System.setOut(captured);
            UsageReceiptPublisher logs = UsageReceiptPublisher.configure(true, "", "", "");
            AuditPublisher disabled = new AuditPublisher(null, "audit", logs);
            UsageReceiptPublisher.disabled().capture(completion);
            Map<String, Object> submission = new LinkedHashMap<>(completion);
            submission.put("recordType", "SUBMITTED");
            logs.capture(submission);
            CompletableFuture<Void> disabledHandoff = new CompletableFuture<>();
            disabled.publishAsync("q1", completion, task -> { throw new AssertionError("unexpected send"); }, disabledHandoff);
            assertTrue(disabledHandoff.isDone());

            AuditPublisher unreachable = new AuditPublisher(TestAdapter.unreachableKafka(250), "audit", logs);
            try {
                CompletableFuture<Void> handoff = new CompletableFuture<>();
                unreachable.publishAsync("q1", completion, task -> {
                    assertEquals(2, bytes.toString(StandardCharsets.UTF_8).lines().count());
                    task.run();
                }, handoff);
                assertTrue(handoff.isDone());
                assertEquals(1, unreachable.dropped());
            }
            finally {
                unreachable.close(1_000);
            }
        }
        finally {
            System.setOut(console);
        }
        List<String> receipts = bytes.toString(StandardCharsets.UTF_8).lines().toList();
        assertEquals(2, receipts.size());
        for (String line : receipts) {
            String marker = "UQP_USAGE_RECEIPT ";
            assertTrue(line.startsWith(marker));
            assertEquals(expected, TestAdapter.json(line.substring(marker.length())));
        }
    }

    @Test
    @ResourceLock(Resources.SYSTEM_OUT)
    void capturesQueryResourcesForAllAdapterEnginesWithoutExposingSql()
            throws IOException
    {
        List<String> engines = List.of("SPARK", "MYSQL", "DORIS", "CLICKHOUSE");
        List<Map<String, Object>> expected = new ArrayList<>();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        PrintStream console = System.out;
        try (PrintStream captured = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
            System.setOut(captured);
            UsageReceiptPublisher receipts = UsageReceiptPublisher.configure(true, "", "", "");
            for (String engine : engines) {
                Map<String, Object> resource = new LinkedHashMap<>(Map.of(
                        "recordType", "COMPLETED", "engine", engine, "usage", "serving", "queryId", "q-" + engine,
                        "rows", 0, "bytes", 512, "elapsedMs", 16, "queuedMs", 0));
                if ("SPARK".equals(engine)) {
                    resource.put("sparkScanOutputRows", 50);
                    resource.put("sparkScanFileBytes", 4800);
                    resource.put("sparkObservedStageInputBytes", 3600);
                }
                if ("CLICKHOUSE".equals(engine)) {
                    resource.put("backendQueryId", "native-query");
                }
                if ("DORIS".equals(engine) || "MYSQL".equals(engine)) {
                    resource.put("jdbcTraceId", "audit-correlation");
                }
                expected.add(resource);
                Map<String, Object> event = new LinkedHashMap<>(resource);
                event.put("sql", "SELECT sensitive");
                event.put("errorMessage", "sensitive");
                receipts.capture(event);
            }
        }
        finally {
            System.setOut(console);
        }
        List<String> lines = bytes.toString(StandardCharsets.UTF_8).lines().toList();
        assertEquals(expected, lines.stream()
                .map(line -> TestAdapter.json(line.substring(UsageReceiptPublisher.LOG_PREFIX.length())))
                .toList());
    }

    @Test
    void terminalAdapterQuerySurvivesKafkaRejectionThroughIndependentTls(@TempDir Path directory)
            throws Exception
    {
        TestTls tls = TestTls.create(directory, "landing");
        Path token = Files.writeString(directory.resolve("receipt-token"), "first-token");
        HttpsServer landing = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        landing.setHttpsConfigurator(new HttpsConfigurator(tls.serverContext()));
        List<String> tokens = new CopyOnWriteArrayList<>();
        List<String> bodies = new CopyOnWriteArrayList<>();
        landing.createContext("/v1/receipts/adapter", exchange -> {
            try (exchange) {
                if (!"POST".equals(exchange.getRequestMethod())
                        || !"application/json".equals(exchange.getRequestHeaders().getFirst("Content-Type"))) {
                    exchange.sendResponseHeaders(400, -1);
                    return;
                }
                tokens.add(exchange.getRequestHeaders().getFirst("Authorization"));
                bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                if (bodies.size() == 1) {
                    Files.writeString(token, "rotated-token");
                    exchange.sendResponseHeaders(503, -1);
                }
                else {
                    exchange.sendResponseHeaders(bodies.size() == 2 ? 204 : 401, -1);
                }
            }
        });
        landing.start();
        try {
            String url = "https://127.0.0.1:" + landing.getAddress().getPort() + "/v1/receipts/adapter";
            UsageReceiptPublisher receipts = UsageReceiptPublisher.configure(false, url, token.toString(), tls.certificatePem().toString());
            Map<String, String> headers = Map.of("X-Uqp-Data-Source", "30", "X-Trino-Client-Tags",
                    "uqp.rg=group-a,uqp.tenant=tenant-a,uqp.wl=ETL,uqp.pool=pool-a");
            try (TestAdapter adapter = new TestAdapter(Files.createDirectory(directory.resolve("keys")),
                    TestAdapter.settings("analytic", "SPARK", 2, 100, 60_000, 2_000),
                    TestAdapter.unreachableKafka(250), null, null, receipts)) {
                adapter.driver.on("private SQL", (req, sink) -> sink.onFailed("SPARK_ERROR", "private error text"));
                var response = adapter.submit("private SQL", headers);
                assertEquals(200, response.statusCode());
                String queryId = (String) TestAdapter.json(response.body()).get("id");
                TestAdapter.await(() -> bodies.size() == 2 && adapter.audit.dropped() == 1, "retry and Kafka refusal");
                assertEquals(List.of("Bearer first-token", "Bearer rotated-token"), tokens);
                assertEquals(bodies.getFirst(), bodies.getLast());
                Map<String, Object> actual = TestAdapter.json(bodies.getFirst());
                Map<String, Object> expected = new LinkedHashMap<>(Map.of(
                        "recordType", "COMPLETED", "queryId", queryId, "engine", "SPARK", "state", "FAILED",
                        "usage", "analytic", "workload", "ETL", "cid", "30", "tenant", "tenant-a",
                        "account", "alice", "resourceGroup", "group-a"));
                expected.put("sparkPool", "pool-a");
                expected.put("endTime", actual.get("endTime"));
                expected.put("usageMs", actual.get("usageMs"));
                expected.put("rows", 0);
                expected.put("bytes", 0);
                expected.put("elapsedMs", actual.get("usageMs"));
                expected.put("queuedMs", actual.get("queuedMs"));
                assertEquals(expected, actual);
                assertTrue(((Number) actual.get("endTime")).longValue() > 0);
                assertTrue(((Number) actual.get("usageMs")).longValue() >= 0);
                assertEquals(0, adapter.audit.receiptFailures());
                assertEquals(200, adapter.submit("select 1", headers).statusCode());
                TestAdapter.await(() -> adapter.audit.receiptFailures() == 1, "permanent HTTP rejection counted");
                assertEquals(3, bodies.size());
            }
        }
        finally {
            landing.stop(0);
        }
    }

    @Test
    void stalledReceiptServiceHasABoundedQueueAndShutdown(@TempDir Path directory)
            throws Exception
    {
        Path token = Files.writeString(directory.resolve("token"), "cluster-token");
        assertThrows(IllegalArgumentException.class, () -> UsageReceiptPublisher.configure(false, "http://localhost", token.toString(), ""));
        assertThrows(IllegalArgumentException.class, () -> UsageReceiptPublisher.configure(false, "https://localhost", "", ""));
        try (ServerSocket stalled = new ServerSocket()) {
            stalled.bind(new InetSocketAddress("127.0.0.1", 0));
            UsageReceiptPublisher receipts = UsageReceiptPublisher.configure(false,
                    "https://127.0.0.1:" + stalled.getLocalPort() + "/v1/receipts/adapter", token.toString(), "");
            Map<String, Object> receipt = Map.of("recordType", "COMPLETED", "engine", "SPARK",
                    "resourceGroup", "rg-a", "usage", "analytic", "usageMs", 7, "endTime", 100, "queryId", "q");
            try {
                for (int i = 0; i < 520; i++) {
                    receipts.capture(receipt);
                }
                assertEquals(4, receipts.failures(), "4 in flight, 512 queued, 4 rejected without blocking");
            }
            finally {
                receipts.close(0);
            }
            TestAdapter.await(() -> receipts.failures() == 520, "queued and interrupted receipts counted at shutdown");
        }
    }

    /** Run against Spark Connect and the deployed landing service, then look up the reported query ID in S3. */
    @Test
    @EnabledIfEnvironmentVariable(named = "UQP_TEST_USAGE_RECEIPT_URL", matches = "https://.+")
    @EnabledIfEnvironmentVariable(named = "UQP_TEST_SPARK_CONNECT", matches = "sc://.+")
    void rejectedKafkaQueryReachesExternalLanding(@TempDir Path directory)
            throws Exception
    {
        UsageReceiptPublisher receipts = UsageReceiptPublisher.configure(false, System.getenv("UQP_TEST_USAGE_RECEIPT_URL"),
                System.getenv("UQP_TEST_USAGE_RECEIPT_TOKEN_FILE"), System.getenv().getOrDefault("UQP_TEST_USAGE_RECEIPT_CA_FILE", ""));
        String sparkCa = System.getenv().getOrDefault("UQP_SPARK_CA_FILE", "");
        SparkConnectDriver engine = new SparkConnectDriver(System.getenv("UQP_TEST_SPARK_CONNECT"),
                () -> System.getenv("UQP_TEST_SPARK_TOKEN"), 128L << 20, sparkCa.isBlank() ? null : Path.of(sparkCa));
        String queryId;
        try (TestAdapter adapter = new TestAdapter(directory, TestAdapter.settings("analytic", "SPARK", 2, 100, 60_000, 2_000),
                TestAdapter.unreachableKafka(250), null, engine, receipts)) {
            var response = adapter.submit("SELECT 73", Map.of("X-Uqp-Data-Source", "30", "X-Trino-Client-Tags",
                    "uqp.tenant=receipt-e2e,uqp.rg=receipt-check,uqp.wl=ETL,uqp.pool=pool-a"));
            assertEquals(200, response.statusCode());
            Map<String, Object> firstPage = TestAdapter.json(response.body());
            queryId = (String) firstPage.get("id");
            var pages = adapter.follow(firstPage);
            assertEquals(List.of(List.of(73)), pages.stream().flatMap(page -> TestAdapter.rows(page).stream()).toList());
            TestAdapter.await(() -> adapter.audit.dropped() == 1, "Kafka refused the actual completion");
        }
        assertEquals(0, receipts.failures());
        System.out.println("Adapter receipt queryId=" + queryId);
    }

    @Test
    void handsEachRecordToTheProducer()
    {
        // no queue or sender thread of our own: the record is with Kafka's producer when publish returns
        MockProducer<String, String> kafka = new MockProducer<>(true, new StringSerializer(), new StringSerializer());
        AuditPublisher publisher = new AuditPublisher(kafka, "uqp-audit-adapter");
        publisher.publish("q1", Map.of("queryId", "q1", "rows", 3));
        publisher.publish("q2", Map.of("queryId", "q2"));

        assertEquals(List.of("q1", "q2"), kafka.history().stream().map(ProducerRecord::key).toList());
        assertTrue(kafka.history().stream().allMatch(r -> "uqp-audit-adapter".equals(r.topic())));
        assertEquals(Map.of("queryId", "q1", "rows", 3), TestAdapter.json(kafka.history().getFirst().value()));
        assertEquals(0, publisher.dropped());
        publisher.close(1_000);
        assertTrue(kafka.closed());
    }

    @Test
    void countsWhatKafkaDoesNotTake()
    {
        MockProducer<String, String> kafka = new MockProducer<>(false, new StringSerializer(), new StringSerializer());
        AuditPublisher publisher = new AuditPublisher(kafka, "uqp-audit-adapter");

        // refused later (delivery timeout, broker error): reported to the send callback
        publisher.publish("q1", Map.of("i", 1));
        publisher.publish("q2", Map.of("i", 2));
        assertTrue(kafka.errorNext(new TimeoutException("Kafka is unreachable")));
        assertTrue(kafka.completeNext());
        assertEquals(1, publisher.dropped());

        // not serializable
        publisher.publish("q3", Map.of("bad", new Object()));
        assertEquals(2, publisher.dropped());

        // the closed producer refuses later sends
        publisher.close(1_000);
        publisher.publish("q4", Map.of("i", 4));
        assertEquals(3, publisher.dropped());
        assertEquals(2, kafka.history().size());
    }

    @Test
    void workerShutdownDropsOnceAndCompletesTheHandoff()
    {
        MockProducer<String, String> kafka = new MockProducer<>(true, new StringSerializer(), new StringSerializer());
        AuditPublisher publisher = new AuditPublisher(kafka, "uqp-audit-adapter");
        CompletableFuture<Void> handedOff = new CompletableFuture<>();
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            workers.shutdown();
            publisher.publishAsync("q1", Map.of("queryId", "q1"), workers, handedOff);
        }
        assertTrue(handedOff.isDone());
        assertEquals(1, publisher.dropped());
        assertTrue(kafka.history().isEmpty());
        publisher.close(1_000);
    }

    @Test
    void unreachableKafkaHoldsASendForAtMostMaxBlockMs()
            throws Exception
    {
        // the accepted cost of having no queue of our own: the send waits up to max.block.ms, then the record is dropped
        AuditPublisher publisher = new AuditPublisher(TestAdapter.unreachableKafka(500), "uqp-audit-adapter");
        long start = System.nanoTime();
        publisher.publish("q1", Map.of("i", 1));
        long tookMs = (System.nanoTime() - start) / 1_000_000;
        assertTrue(tookMs < 5_000, "the send took " + tookMs + " ms");
        assertEquals(1, publisher.dropped());
        publisher.close(1_000);
    }

    @Test
    void loadsAuthenticationAndKeepsTheAuditProducerSettings(@TempDir Path directory)
            throws IOException
    {
        Path file = Files.writeString(directory.resolve("kafka.properties"), """
                security.protocol=SASL_PLAINTEXT
                sasl.mechanism=SCRAM-SHA-256
                bootstrap.servers=wrong:9092
                value.serializer=unused
                enable.idempotence=false
                acks=0
                """);
        Properties config = AuditPublisher.producerConfig("broker:9092", file.toString());
        assertEquals("SASL_PLAINTEXT", config.getProperty("security.protocol"));
        assertEquals("SCRAM-SHA-256", config.getProperty("sasl.mechanism"));
        assertEquals("broker:9092", config.getProperty("bootstrap.servers"));
        assertEquals(StringSerializer.class.getName(), config.getProperty("value.serializer"));
        assertEquals("true", config.getProperty("enable.idempotence"));
        assertEquals("all", config.getProperty("acks"));
        assertThrows(IOException.class, () -> AuditPublisher.kafka("broker:9092", "audit", directory.resolve("missing").toString()));
    }

    @Test
    void usageReceiptPublisherFallsBackToLastValidTokenOnReadGlitch(@TempDir Path directory)
            throws Exception
    {
        TestTls tls = TestTls.create(directory, "landing");
        Path token = Files.writeString(directory.resolve("receipt-token"), "initial-token");
        HttpsServer landing = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        landing.setHttpsConfigurator(new HttpsConfigurator(tls.serverContext()));
        List<String> tokens = new CopyOnWriteArrayList<>();
        landing.createContext("/v1/receipts/adapter", exchange -> {
            try (exchange) {
                tokens.add(exchange.getRequestHeaders().getFirst("Authorization"));
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(204, -1);
            }
        });
        landing.start();
        try {
            String url = "https://127.0.0.1:" + landing.getAddress().getPort() + "/v1/receipts/adapter";
            UsageReceiptPublisher receipts = UsageReceiptPublisher.configure(false, url, token.toString(), tls.certificatePem().toString());
            Map<String, Object> receipt = Map.of("recordType", "COMPLETED", "queryId", "q-tok", "engine", "SPARK",
                    "state", "FINISHED", "usage", "analytic", "endTime", 1000);
            try {
                // First delivery reads initial-token, then token rotates to rotated-token
                Files.writeString(token, "rotated-token");
                receipts.capture(receipt);
                TestAdapter.await(() -> tokens.size() == 1, "first receipt delivered with rotated token");
                assertEquals("Bearer rotated-token", tokens.getFirst());

                // Transient deletion while mounted secret is swapped: falls back to last valid token
                Files.delete(token);
                receipts.capture(receipt);
                TestAdapter.await(() -> tokens.size() == 2, "second receipt delivered using fallback token");
                assertEquals("Bearer rotated-token", tokens.get(1));

                // Transient empty file during non-atomic write: also falls back to last valid token
                Files.writeString(token, "   \n");
                receipts.capture(receipt);
                TestAdapter.await(() -> tokens.size() == 3, "third receipt delivered using fallback token");
                assertEquals("Bearer rotated-token", tokens.get(2));
                assertEquals(0, receipts.failures());
            }
            finally {
                receipts.close(5_000);
            }
        }
        finally {
            landing.stop(0);
        }
    }

    @Test
    void withoutKafkaRecordsAreDiscarded()
            throws IOException
    {
        AuditPublisher publisher = AuditPublisher.kafka("", "uqp-audit-adapter", "");
        publisher.publish("q1", Map.of("i", 1));
        assertEquals(0, publisher.dropped());
        publisher.close(1_000);
    }
}
