package io.uqp.adapter;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** Opt-in, read-only statements on three real JDBC engines, through the Adapter HTTP and Kafka entry points. */
@EnabledIfEnvironmentVariable(named = "UQP_TEST_USAGE_KAFKA", matches = ".+")
class JdbcUsageRealServerTest
{
    @TempDir Path keys;

    @Test
    void auditAccountsForReturnedRowsAndEstimatedBytes() throws Exception
    {
        String broker = System.getenv("UQP_TEST_USAGE_KAFKA");
        Map<String, String> engines = Map.of("48", "MYSQL", "50", "DORIS", "60", "CLICKHOUSE");
        Map<String, Expected> expected = new HashMap<>();
        Map<String, Map<String, Object>> verified = new LinkedHashMap<>();
        Properties consumerConfig = new Properties();
        consumerConfig.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, broker);
        consumerConfig.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        consumerConfig.put(ConsumerConfig.GROUP_ID_CONFIG, "uqp-resource-test-" + UUID.randomUUID());
        try (var consumer = new KafkaConsumer<>(consumerConfig, new StringDeserializer(), new StringDeserializer());
                var adapter = new TestAdapter(keys, TestAdapter.defaults(),
                        new KafkaProducer<>(AuditPublisher.producerConfig(broker, "")), null, new JdbcQueryDriver(false, 1),
                        UsageReceiptPublisher.disabled(), cid -> spec(cid, engines.get(cid)))) {
            consumer.subscribe(List.of("uqp-audit-adapter"));
            for (var pair : engines.entrySet()) {
                String sql = pair.getValue().equals("CLICKHOUSE")
                        ? "SELECT toInt32(if(sipHash64(number) % 2 = 0, 7, 103)) AS n "
                            + "FROM numbers(1000000) GROUP BY n ORDER BY n"
                        : "SELECT 7 AS n UNION ALL SELECT 103 AS n ORDER BY n";
                submit(adapter, pair, sql, "two", expected);
                submit(adapter, pair, "SELECT 7 AS n WHERE 0=1", "empty", expected);
            }
            long deadline = System.nanoTime() + Duration.ofSeconds(45).toNanos();
            while (verified.size() < expected.size() && System.nanoTime() < deadline) {
                for (var record : consumer.poll(Duration.ofMillis(500))) {
                    var event = TestAdapter.json(record.value());
                    var want = expected.get(record.key());
                    if (want == null) {
                        continue;
                    }
                    assertEquals(want.engine(), event.get("engine"));
                    assertEquals("COMPLETED", event.get("recordType"));
                    assertEquals("FINISHED", event.get("state"));
                    assertNull(event.get("usageMs"));
                    assertEquals(want.rows(), ((Number) event.get("rows")).intValue());
                    assertEquals(want.bytes(), ((Number) event.get("bytes")).intValue());
                    if (want.engine().equals("CLICKHOUSE")) {
                        assertTrue(event.get("backendQueryId") instanceof String id && !id.isBlank());
                    }
                    Map<String, Object> fields = new LinkedHashMap<>();
                    for (String name : List.of("queryId", "recordType", "engine", "state", "usage", "account",
                            "tenant", "resourceGroup", "cid", "endTime", "elapsedMs", "queuedMs", "rows", "bytes", "backendQueryId")) {
                        if (event.get(name) != null) {
                            fields.put(name, event.get(name));
                        }
                    }
                    assertNull(verified.put(want.engine() + "/" + want.kind(), fields));
                }
            }
        }
        assertEquals(6, verified.size(), "serialized completion events read back from Kafka");
        String evidence = System.getenv("UQP_TEST_JDBC_USAGE_EVIDENCE");
        if (evidence != null) {
            new ObjectMapper().writerWithDefaultPrettyPrinter().writeValue(Path.of(evidence).toFile(), verified);
        }
    }

    private static ConnectionCache.ConnectionSpec spec(String cid, String engine)
    {
        String prefix = "UQP_TEST_" + engine;
        String url = System.getenv(prefix + "_URL");
        assertNotNull(url, prefix + "_URL must be supplied");
        return new ConnectionCache.ConnectionSpec(cid, "analytic", engine, url, "",
                System.getenv().getOrDefault(prefix + "_USER", ""),
                System.getenv().getOrDefault(prefix + "_PASSWORD", ""), 1);
    }

    private static void submit(TestAdapter adapter, Map.Entry<String, String> engine,
            String sql, String kind, Map<String, Expected> expected) throws Exception
    {
        var response = adapter.submit(sql, Map.of("X-Uqp-Data-Source", engine.getKey(),
                "X-Trino-Client-Tags", "uqp.tenant=test-tenant,uqp.rg=rg_e2e,uqp.wl=ADHOC"));
        assertEquals(200, response.statusCode());
        var first = TestAdapter.json(response.body());
        List<Long> output = new ArrayList<>();
        for (var page : adapter.follow(first)) {
            assertNull(page.get("error"), () -> String.valueOf(page.get("error")));
            if (page.get("data") instanceof List<?> data) {
                for (Object row : data) {
                    output.add(Long.parseLong(((List<?>) row).getFirst().toString()));
                }
            }
        }
        boolean empty = kind.equals("empty");
        assertEquals(empty ? List.of() : List.of(7L, 103L), output);
        // JSON rows [7] and [103], plus one byte per accepted row for the page separator.
        expected.put((String) first.get("id"), new Expected(engine.getValue(), kind, output.size(), empty ? 0 : 10));
    }

    private record Expected(String engine, String kind, int rows, int bytes) {}
}
