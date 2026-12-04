package io.uqp.adapter;

import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** On an isolated Spark, stage default.fixture_scan USING parquet AS SELECT id FROM range(0,37).
 * Point UQP_TEST_SPARK_SCAN_KAFKA to the dedicated broker with the uqp-audit-adapter topic.
 */
@EnabledIfEnvironmentVariable(named = "UQP_TEST_SPARK_SCAN_KAFKA", matches = ".+")
@EnabledIfEnvironmentVariable(named = "UQP_TEST_SPARK_CONNECT", matches = "sc://.+")
class SparkScanKafkaTest
{
    @Test
    void adapterPublishesFileScanAndResultSeparately(@TempDir Path dir)
            throws Exception
    {
        String brokers = System.getenv("UQP_TEST_SPARK_SCAN_KAFKA");
        String topic = "uqp-audit-adapter";
        String ca = System.getenv().getOrDefault("UQP_SPARK_CA_FILE", "");
        var spark = new SparkConnectDriver(System.getenv("UQP_TEST_SPARK_CONNECT"), () -> System.getenv("UQP_TEST_SPARK_TOKEN"),
                128L << 20, ca.isBlank() ? null : Path.of(ca));
        var producer = new KafkaProducer<String, String>(AuditPublisher.producerConfig(brokers, ""));
        var tls = TestTls.create(dir, "adapter");
        try (var adapter = new TestAdapter(Files.createDirectories(dir.resolve("keys")), TestAdapter.settings("analytic", "SPARK", 4, 1000, 60000, 2000),
                producer, tls.serverContext(), spark);
                var consumer = new KafkaConsumer<>(Map.of("bootstrap.servers", brokers, "enable.auto.commit", "false"),
                        new StringDeserializer(), new StringDeserializer())) {
            var partitions = consumer.partitionsFor(topic).stream().map(p -> new TopicPartition(topic, p.partition())).toList();
            consumer.assign(partitions);
            consumer.seekToEnd(partitions);
            partitions.forEach(consumer::position);
            Properties auth = new Properties();
            auth.setProperty("user", "alice");
            auth.setProperty("SSL", "true");
            auth.setProperty("SSLVerification", "NONE");
            auth.setProperty("accessToken", adapter.keys.sign("alice"));
            auth.setProperty("clientTags", "uqp.rg=rg_it,uqp.pool=pool-a,uqp.tenant=scan-test");
            String queryId;
            try (var db = DriverManager.getConnection("jdbc:trino://localhost:" + adapter.port() + "/c30/default", auth);
                    var st = db.createStatement();
                    var rs = st.executeQuery("SELECT sum(id) FROM fixture_scan")) {
                queryId = rs.unwrap(io.trino.jdbc.TrinoResultSet.class).getQueryId();
                assertTrue(rs.next());
                assertEquals(666L, rs.getLong(1));
                assertFalse(rs.next());
            }
            long deadline = System.nanoTime() + Duration.ofSeconds(25).toNanos();
            while (System.nanoTime() < deadline) {
                for (var item : consumer.poll(Duration.ofSeconds(1))) {
                    if (queryId.equals(item.key())) {
                        Map<String, Object> event = TestAdapter.json(item.value());
                        assertEquals("FINISHED", event.get("state"));
                        assertEquals(1L, ((Number) event.get("rows")).longValue());
                        assertEquals(37L, ((Number) event.get("sparkScanOutputRows")).longValue());
                        assertTrue(((Number) event.get("sparkScanFileBytes")).longValue() > 0);
                        return;
                    }
                }
            }
            throw new AssertionError("No Kafka completion for " + queryId);
        }
    }
}
