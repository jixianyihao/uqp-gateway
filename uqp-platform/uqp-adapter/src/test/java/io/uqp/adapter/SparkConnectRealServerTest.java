package io.uqp.adapter;

import io.uqp.adapter.QueryEngineDriver.ColumnDef;
import io.uqp.adapter.QueryEngineDriver.ExecutionRequest;
import io.uqp.adapter.QueryEngineDriver.ResultSink;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static io.uqp.adapter.TestAdapter.await;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Spark driver against a real Spark Connect server, e.g. the local one of infra/07-spark-connect.yaml run in Docker:
 * UQP_TEST_SPARK_CONNECT=sc://host:15002 and UQP_TEST_SPARK_TOKEN=token. For TLS, set use_ssl=true
 * on the URL and optionally UQP_SPARK_CA_FILE to a PEM bundle. Skipped when the URL is not set.
 */
@EnabledIfEnvironmentVariable(named = "UQP_TEST_SPARK_CONNECT", matches = "sc://.+")
class SparkConnectRealServerTest
{
    private static final String URL = System.getenv("UQP_TEST_SPARK_CONNECT");
    private static final String TOKEN = System.getenv().getOrDefault("UQP_TEST_SPARK_TOKEN", "");
    private static SparkConnectDriver driver;
    private static TestAdapter t;
    private static Path dir;

    @BeforeAll
    static void start()
            throws Exception
    {
        driver = client(TOKEN, 128L << 20);
        dir = Files.createTempDirectory("uqp-spark-it");
        TestTls tls = TestTls.create(dir, "adapter");
        t = new TestAdapter(Files.createDirectories(dir.resolve("keys")), TestAdapter.settings("analytic", "SPARK", 4, 1_000, 60_000, 2_000),
                null, tls.serverContext(), driver);
    }

    @AfterAll
    static void stop()
    {
        if (t != null) {
            t.close();
        }
    }

    private static ExecutionRequest request(String queryId, String sql, String schema, List<Object> params)
    {
        return new ExecutionRequest(queryId, "30", "c30", schema, sql, params, "alice", "ADHOC", false, 600, 0);
    }

    private static SparkConnectDriver client(String token, long memoryBytes)
    {
        String caFile = System.getenv().getOrDefault("UQP_SPARK_CA_FILE", "");
        return new SparkConnectDriver(URL, () -> token, memoryBytes, caFile.isBlank() ? null : Path.of(caFile));
    }

    private static Sink run(String sql, String schema, List<Object> params)
    {
        Sink sink = new Sink();
        driver.execute(request("it_" + System.nanoTime(), sql, schema, params), null, sink);
        return sink;
    }

    private static final class Sink
            implements ResultSink
    {
        // not copy-on-write: a 200,000-row result would be copied on every row
        final List<List<Object>> rows = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        volatile List<ColumnDef> columns;
        volatile boolean stopped;
        volatile boolean completed;
        volatile String errorName;
        volatile String error;
        volatile int pauseEvery;

        @Override
        public void onColumns(List<ColumnDef> columns)
        {
            this.columns = columns;
        }

        @Override
        public boolean onRow(List<Object> row)
        {
            rows.add(row);
            if (pauseEvery > 0 && rows.size() % pauseEvery == 0) {
                // a slow client: the driver must wait, not buffer the whole result
                try {
                    Thread.sleep(300);
                }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return !stopped;
        }

        @Override
        public void onCompleted(long cpuTimeMs)
        {
            completed = true;
        }

        @Override
        public void onFailed(String errorName, String message)
        {
            this.errorName = errorName;
            this.error = message;
        }

        @Override
        public boolean isCancelled()
        {
            return stopped;
        }

        List<String> types()
        {
            return columns.stream().map(c -> c.type().displayName()).toList();
        }
    }

    @Test
    void officialTrinoClientReadsSparkTypesThroughTheAdapter()
            throws Exception
    {
        Properties p = new Properties();
        p.setProperty("user", "alice");
        p.setProperty("SSL", "true");
        p.setProperty("SSLVerification", "NONE");
        p.setProperty("accessToken", t.keys.sign("alice"));
        p.setProperty("clientTags", "uqp.rg=rg_it,uqp.pool=pool-a");
        String sql = "SELECT CAST(-5 AS TINYINT) b, CAST(300 AS SMALLINT) s, 70000 i, 5000000000L l, CAST(1.5 AS FLOAT) f, 2.25D d, "
                + "CAST(98500.50 AS DECIMAL(12,2)) dec, '东区' str, X'0102' bin, true ok, DATE'2026-11-30' dt, "
                + "TIMESTAMP_NTZ'2026-12-01 10:20:30.123456' ntz, TIMESTAMP'2026-12-01 10:20:30.123456' ts, "
                + "array(1, 2) arr, map('k', 1) m, named_struct('a', 1, 'b', 'x') st, CAST(NULL AS STRING) n";
        String queryId;
        try (Connection c = DriverManager.getConnection("jdbc:trino://localhost:" + t.port() + "/c30/default", p);
                Statement st = c.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            queryId = rs.unwrap(io.trino.jdbc.TrinoResultSet.class).getQueryId();
            ResultSetMetaData md = rs.getMetaData();
            List<String> types = new java.util.ArrayList<>();
            for (int i = 1; i <= md.getColumnCount(); i++) {
                types.add(md.getColumnTypeName(i));
            }
            assertEquals(List.of("tinyint", "smallint", "integer", "bigint", "real", "double", "decimal(12,2)", "varchar", "varbinary",
                    "boolean", "date", "timestamp(6)", "timestamp(6) with time zone", "varchar", "varchar", "varchar", "varchar"), types);
            assertTrue(rs.next());
            assertEquals(-5, rs.getByte(1));
            assertEquals(300, rs.getShort(2));
            assertEquals(70_000, rs.getInt(3));
            assertEquals(5_000_000_000L, rs.getLong(4));
            assertEquals(1.5f, rs.getFloat(5));
            assertEquals(2.25d, rs.getDouble(6));
            assertEquals(new BigDecimal("98500.50"), rs.getBigDecimal(7));
            assertEquals("东区", rs.getString(8));
            assertArrayEquals(new byte[] {1, 2}, rs.getBytes(9));
            assertTrue(rs.getBoolean(10));
            assertEquals(java.sql.Date.valueOf("2026-11-30"), rs.getDate(11));
            assertEquals(Timestamp.valueOf("2026-12-01 10:20:30.123456"), rs.getTimestamp(12));
            // the server's session time zone (UTC in the container): the same instant Spark stored
            assertEquals(ZonedDateTime.parse("2026-12-01T10:20:30.123456Z").toInstant(), rs.getObject(13, ZonedDateTime.class).toInstant());
            assertEquals("[1,2]", rs.getString(14));
            assertEquals("{\"k\":1}", rs.getString(15));
            assertEquals("{\"a\":1,\"b\":\"x\"}", rs.getString(16));
            assertNull(rs.getString(17));
            assertFalse(rs.next());
        }
        await(() -> t.audits().stream().anyMatch(a -> queryId.equals(a.get("queryId"))), "the COMPLETED record");
        Map<String, Object> record = t.audits().stream().filter(a -> queryId.equals(a.get("queryId"))).findFirst().orElseThrow();
        assertEquals("SPARK", record.get("engine"));
        assertEquals("rg_it", record.get("resourceGroup"));
        assertEquals("pool-a", record.get("sparkPool"));
        assertEquals("default", record.get("schema"));
        long usage = ((Number) record.get("usageMs")).longValue();
        assertEquals(((Number) record.get("endTime")).longValue() - ((Number) record.get("createTime")).longValue(), usage);
        assertTrue(usage > 0);
    }

    @Test
    void demoTablesAnswerTheE2eQuery()
    {
        // the local server seeds default.spark_sales; the e2e runs this with X-Trino-Schema: default
        Sink sink = run("SELECT region, SUM(revenue) AS rev FROM spark_sales GROUP BY region ORDER BY region", "default", List.of());
        assertTrue(sink.completed, sink.error);
        assertEquals(List.of("varchar", "decimal(22,2)"), sink.types());
        assertEquals(List.of(List.of("EAST", "255801.55"), List.of("NORTH", "42150.00"), List.of("SOUTH", "122400.00")), sink.rows);
    }

    @Test
    void unqualifiedNamesResolveInTheSessionSchema()
    {
        assertTrue(run("CREATE DATABASE IF NOT EXISTS uqp_it", null, List.of()).completed);
        assertTrue(run("DROP TABLE IF EXISTS uqp_it.t", null, List.of()).completed);
        Sink create = run("CREATE TABLE uqp_it.t USING parquet AS SELECT 7 AS id", null, List.of());
        assertTrue(create.completed, create.error);

        Sink inSchema = run("SELECT id FROM t", "uqp_it", List.of());
        assertTrue(inSchema.completed, inSchema.error);
        assertEquals(List.of(List.of(7)), inSchema.rows);

        Sink otherSchema = run("SELECT id FROM t", "default", List.of());
        assertEquals("TABLE_NOT_FOUND", otherSchema.errorName, otherSchema.error);
        Sink unknownSchema = run("SELECT 1", "no_such_db", List.of());
        assertEquals("SCHEMA_NOT_FOUND", unknownSchema.errorName, unknownSchema.error);
        Sink syntax = run("SELEC 1", null, List.of());
        assertEquals("SYNTAX_ERROR", syntax.errorName, syntax.error);
    }

    @Test
    void cancelStopsTheSparkJob()
            throws Exception
    {
        Sink sink = new Sink();
        // minutes of work on local[2]; a sum of products would overflow long and end the query by itself within seconds
        Thread running = Thread.ofVirtual().start(() -> driver.execute(
                request("it_cancel", "SELECT sum(a.id + b.id) FROM range(0, 300000) a CROSS JOIN range(0, 300000) b", null, List.of()), null, sink));
        Thread.sleep(3_000);
        assertTrue(running.isAlive(), "the query should still be running");
        long start = System.nanoTime();
        sink.stopped = true;
        driver.cancel("it_cancel");
        running.join(10_000);
        assertFalse(running.isAlive(), "execute returns once canceled");
        assertTrue(System.nanoTime() - start < 10_000_000_000L);
        assertNull(sink.error, "the query ended by the cancel, not by an error of its own");
        // both local cores are free again only if the job was really stopped
        long next = System.nanoTime();
        Sink after = run("SELECT count(*) FROM range(0, 1000)", null, List.of());
        assertTrue(after.completed, after.error);
        assertTrue(System.nanoTime() - next < 15_000_000_000L, "a follow-up query waited for the canceled job");
    }

    @Test
    void largeResultStreamsToASlowClient()
    {
        Sink sink = new Sink();
        sink.pauseEvery = 50_000;
        driver.execute(request("it_large", "SELECT id, repeat('x', 200) AS pad FROM range(0, 200000)", null, List.of()), null, sink);
        assertTrue(sink.completed, sink.error);
        assertEquals(200_000, sink.rows.size());
        for (int i = 0; i < sink.rows.size(); i += 9_973) {
            assertEquals((long) i, sink.rows.get(i).getFirst());
        }
    }

    @Test
    void parametersAreBoundAsLiterals()
    {
        Sink sink = run("SELECT ? + 1 AS a, ? AS b, ? IS NULL AS c", null, java.util.Arrays.asList(41, "x", null));
        assertTrue(sink.completed, sink.error);
        assertEquals(List.of(List.of(42, "x", true)), sink.rows);
    }

    @Test
    void wrongTokenIsRefused()
    {
        org.junit.jupiter.api.Assumptions.assumeFalse(TOKEN.isEmpty(), "the server runs without a token");
        SparkConnectDriver stranger = client("not-the-token", 16L << 20);
        try {
            Sink sink = new Sink();
            stranger.execute(request("it_auth", "SELECT 1", null, List.of()), null, sink);
            assertEquals("SPARK_UNAVAILABLE", sink.errorName, sink.error);
            assertTrue(sink.error.contains("不认这个连接凭证"), sink.error);
        }
        finally {
            stranger.close();
        }
    }
}
