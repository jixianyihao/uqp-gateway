package io.uqp.adapter;

import io.trino.jdbc.TrinoResultSet;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Copied by real_stage_cpu_e2e.py into an isolated build of the adapter's integration fixtures. */
class StageCpuJdbcIT
{
    @Test
    void queryThroughAdapter(@TempDir Path dir) throws Exception
    {
        String scenario = System.getenv("STAGE_CASE");
        boolean shuffle = scenario.equals("shuffle");
        String sql = shuffle
                ? "SELECT sum(s) FROM (SELECT id % 23 AS k, sum(id) AS s FROM range(0, 200000, 1, 8) GROUP BY id % 23)"
                : "SELECT sum(id) FROM range(0, 100000, 1, 6)";
        var engine = new SparkConnectDriver("sc://spark:15002", () -> System.getenv("SPARK_TEST_TOKEN"), 128L << 20, null);
        var producer = new KafkaProducer<String, String>(AuditPublisher.producerConfig("broker:9092", ""));
        var tls = TestTls.create(dir, "adapter");
        String redis = System.getenv("UQP_REDIS_URI");
        try (var adapter = new TestAdapter(Files.createDirectories(dir.resolve("keys")),
                TestAdapter.settings("analytic", "SPARK", 4, 1000, 60000, 2000), producer, tls.serverContext(), engine,
                UsageReceiptPublisher.disabled(), null, redis == null ? null : new QueryOwnerStore(redis))) {
            Properties auth = new Properties();
            auth.setProperty("user", "alice");
            auth.setProperty("SSL", "true");
            auth.setProperty("SSLVerification", "NONE");
            auth.setProperty("accessToken", adapter.keys.sign("alice"));
            auth.setProperty("clientTags", "uqp.rg=rg_it,uqp.pool=pool-a,uqp.tenant=scan-test");
            try (var db = DriverManager.getConnection("jdbc:trino://localhost:" + adapter.port() + "/c30/default", auth);
                    var stmt = db.createStatement(); var rs = stmt.executeQuery(sql)) {
                String queryId = rs.unwrap(TrinoResultSet.class).getQueryId();
                assertTrue(rs.next());
                assertEquals(shuffle ? 19_999_900_000L : 4_999_950_000L, rs.getLong(1));
                assertFalse(rs.next());
                Files.writeString(Path.of("/tmp/uqp-" + scenario + ".id"), queryId);
                if (redis != null) {
                    var request = HttpRequest.newBuilder(URI.create(adapter.base + "/livez")).GET().build();
                    var live = ConnectionCache.httpClient(adapter.base, tls.certificatePem())
                            .send(request, HttpResponse.BodyHandlers.ofString());
                    assertEquals(200, live.statusCode());
                    Files.writeString(Path.of("/tmp/uqp-" + scenario + ".live.json"), live.body());
                }
            }
        }
    }
}
