package io.uqp.adapter;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** Real MySQL/Doris SELECT + parameterized SELECT, then exact account-scoped native audit exports. */
@EnabledIfEnvironmentVariable(named = "UQP_TEST_JDBC_TRACE_DIR", matches = ".+")
class JdbcTraceProfileRealTest
{
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ACCOUNT = "uqp_trace_agent";
    @TempDir Path keys;

    @Test
    void measuredProfilesBelongToTheSameAdapterQuery() throws Exception
    {
        Path out = Path.of(System.getenv("UQP_TEST_JDBC_TRACE_DIR"));
        Path exports = Path.of(System.getenv("UQP_TEST_RESOURCE_SQL_DIR"));
        String broker = System.getenv("UQP_TEST_USAGE_KAFKA");
        Map<String, String> engines = Map.of("48", "MYSQL", "50", "DORIS");
        Map<String, String> urls = Map.of("48", System.getenv("UQP_TEST_MYSQL_URL"), "50", System.getenv("UQP_TEST_DORIS_URL"));
        Properties properties = new Properties();
        properties.put("bootstrap.servers", broker);
        properties.put("group.id", "uqp-trace-test-" + UUID.randomUUID());
        properties.put("auto.offset.reset", "earliest");
        List<String> completions = new ArrayList<>();
        try (var consumer = new KafkaConsumer<>(properties, new StringDeserializer(), new StringDeserializer());
                var adapter = new TestAdapter(keys, TestAdapter.defaults(),
                        new KafkaProducer<>(AuditPublisher.producerConfig(broker, "")), null, new JdbcQueryDriver(false, 1, true),
                        UsageReceiptPublisher.disabled(), cid -> new ConnectionCache.ConnectionSpec(cid, "analytic",
                                engines.get(cid), urls.get(cid), "", ACCOUNT, "", 1))) {
            consumer.subscribe(List.of("uqp-audit-adapter"));
            Map<String, String> expected = new LinkedHashMap<>();
            for (String cid : List.of("48", "50")) {
                for (boolean prepared : List.of(false, true)) {
                    Map<String, String> headers = new HashMap<>(Map.of("X-Uqp-Data-Source", cid,
                            "X-Trino-Client-Tags", "uqp.tenant=test-tenant,uqp.rg=rg_e2e,uqp.wl=ADHOC"));
                    if (prepared) {
                        headers.put("X-Uqp-Params", "WzExXQ=="); // [11]
                    }
                    String sql = "SELECT SUM(n % " + (prepared ? "?" : "7") + ") FROM uqp_trace.numbers";
                    var submitted = adapter.submit(sql, headers);
                    assertEquals(200, submitted.statusCode());
                    var first = TestAdapter.json(submitted.body());
                    List<Object> rows = new ArrayList<>();
                    for (var page : adapter.follow(first)) {
                        assertNull(page.get("error"), () -> String.valueOf(page.get("error")));
                        if (page.get("data") instanceof List<?> data) {
                            rows.addAll(data);
                        }
                    }
                    assertEquals(1, rows.size());
                    assertTrue(Long.parseLong(((List<?>) rows.getFirst()).getFirst().toString()) > 0);
                    expected.put((String) first.get("id"), cid);
                }
            }
            long deadline = System.nanoTime() + Duration.ofSeconds(45).toNanos();
            while (completions.size() < expected.size() && System.nanoTime() < deadline) {
                for (var rec : consumer.poll(Duration.ofMillis(250))) {
                    if (!expected.containsKey(rec.key())) {
                        continue;
                    }
                    var event = TestAdapter.json(rec.value());
                    assertEquals(rec.key(), event.get("jdbcTraceId"));
                    assertEquals("FINISHED", event.get("state"));
                    Map<String, Object> safe = new LinkedHashMap<>();
                    for (String field : List.of("queryId","recordType","engine","state","usage","account","tenant",
                            "resourceGroup","cid","endTime","elapsedMs","queuedMs","rows","bytes","jdbcTraceId")) {
                        safe.put(field, event.get(field));
                    }
                    completions.add(JSON.writeValueAsString(safe));
                }
            }
            assertEquals(4, completions.size());
            Files.write(out.resolve("traced-jdbc-completions.jsonl"), completions);
            for (String cid : List.of("48", "50")) {
                String engine = engines.get(cid);
                String query = Files.readString(exports.resolve(engine.toLowerCase(java.util.Locale.ROOT) + "-profile.sql"));
                List<String> ids = expected.keySet().stream().filter(id -> expected.get(id).equals(cid)).toList();
                try (var collector = DriverManager.getConnection(urls.get(cid), "root", ""); var st = collector.createStatement()) {
                    st.execute("SET @source_id='resource-test'");
                    st.execute("SET @cid='" + cid + "'");
                    st.execute("SET @resource_account='" + ACCOUNT + "'");
                    if (engine.equals("DORIS")) {
                        st.execute("SET @since = DATE_SUB(NOW(), INTERVAL 15 MINUTE)");
                        st.execute("SET @until = DATE_ADD(NOW(), INTERVAL 15 MINUTE)");
                    }
                    // A direct connection using another account cannot claim an Adapter's marker.
                    st.execute("/*uqp:" + ids.getFirst() + "*/ SELECT 123");
                    Map<String,String> profiles = new LinkedHashMap<>();
                    long until = System.nanoTime() + Duration.ofSeconds(150).toNanos();
                    while (profiles.size() < 2 && System.nanoTime() < until) {
                        profiles.clear();
                        try (var rs = st.executeQuery(query)) {
                            while (rs.next()) {
                                String json = rs.getString(1);
                                var row = TestAdapter.json(json);
                                String id = (String) row.get("query_id");
                                if (ids.contains(id)) {
                                    assertNull(profiles.put(id, json), "ambiguous native measurements");
                                    assertEquals(1L, ((Number)row.get("output_rows")).longValue());
                                    assertTrue(((Number)row.get("cpu_ms")).longValue() >= 0);
                                    String input = engine.equals("DORIS") ? "doris_scan_rows" : "mysql_rows_examined";
                                    assertTrue(((Number)row.get(input)).longValue() >= (engine.equals("DORIS") ? 1000000 : 100000), json);
                                    if (engine.equals("DORIS")) {
                                        assertTrue(((Number)row.get("doris_scan_bytes")).longValue() > 0);
                                    }
                                }
                            }
                        }
                        if (profiles.size() < 2) {
                            Thread.sleep(1000);
                        }
                    }
                    assertEquals(2, profiles.size(), engine + " profiles for " + ids);
                    Files.write(out.resolve("traced-" + engine.toLowerCase(java.util.Locale.ROOT) + "-profiles.jsonl"), profiles.values());
                }
            }
        }
    }
}
