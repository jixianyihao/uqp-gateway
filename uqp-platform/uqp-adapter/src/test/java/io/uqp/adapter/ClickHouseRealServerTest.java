package io.uqp.adapter;

import io.uqp.adapter.QueryEngineDriver.ColumnDef;
import io.uqp.adapter.QueryEngineDriver.ExecutionRequest;
import io.uqp.adapter.QueryEngineDriver.ResultSink;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The JDBC driver with the official ClickHouse driver against a real server, e.g. a throwaway clickhouse-server
 * container: UQP_TEST_CLICKHOUSE=jdbc:clickhouse://host:8123/default (and UQP_TEST_CLICKHOUSE_USER / _PASSWORD).
 * Skipped when not set.
 */
@EnabledIfEnvironmentVariable(named = "UQP_TEST_CLICKHOUSE", matches = "jdbc:(clickhouse|ch):.+")
class ClickHouseRealServerTest
{
    private static final String URL = System.getenv("UQP_TEST_CLICKHOUSE");
    private static final String USER = System.getenv().getOrDefault("UQP_TEST_CLICKHOUSE_USER", "default");
    private static final String PASSWORD = System.getenv().getOrDefault("UQP_TEST_CLICKHOUSE_PASSWORD", "");
    private static JdbcQueryDriver driver;

    @BeforeAll
    static void createTables()
            throws Exception
    {
        try (Connection c = DriverManager.getConnection(URL, USER, PASSWORD); Statement s = c.createStatement()) {
            s.execute("CREATE DATABASE IF NOT EXISTS uqp_it");
            s.execute("DROP TABLE IF EXISTS uqp_it.typed");
            s.execute("CREATE TABLE uqp_it.typed (id UInt64, i8 Int8, f Float32, dec Decimal(12,2), s String, n Nullable(String), "
                    + "lc LowCardinality(String), d Date, ts DateTime64(3), arr Array(Int32), m Map(String, UInt8), u UUID, ip IPv4) ENGINE = Memory");
            s.execute("INSERT INTO uqp_it.typed VALUES (18446744073709551615, -5, 1.5, 98500.50, '东区', NULL, 'x', '2026-11-30', "
                    + "'2026-12-01 10:20:30.123', [1, 2], {'k': 7}, '6f1c2a9e-0b7d-4c3e-9a51-2d8f6e4b1c00', '10.0.0.1')");
            s.execute("DROP TABLE IF EXISTS uqp_it.writes");
            s.execute("CREATE TABLE uqp_it.writes (id UInt32) ENGINE = Memory");
        }
        driver = new JdbcQueryDriver(false, 2);
    }

    @AfterAll
    static void close()
    {
        if (driver != null) {
            driver.close();
        }
    }

    private static ConnectionCache.ConnectionSpec spec()
    {
        return new ConnectionCache.ConnectionSpec("60", "analytic", "CLICKHOUSE", URL, "", USER, PASSWORD, 1);
    }

    private static Sink run(String queryId, String sql, String schema, long maxRows)
    {
        Sink sink = new Sink();
        driver.execute(new ExecutionRequest(queryId, "60", "c60", schema, sql, List.of(), "alice", "ADHOC", true, 60, maxRows), spec(), sink);
        return sink;
    }

    private static final class Sink
            implements ResultSink
    {
        final List<List<Object>> rows = Collections.synchronizedList(new ArrayList<>());
        volatile List<ColumnDef> columns;
        volatile boolean stopped;
        volatile boolean completed;
        int completions;
        volatile String error;

        @Override
        public void onColumns(List<ColumnDef> columns)
        {
            this.columns = columns;
        }

        @Override
        public boolean onRow(List<Object> row)
        {
            rows.add(row);
            return !stopped;
        }

        @Override
        public void onCompleted(long cpuTimeMs)
        {
            completions++;
            completed = true;
        }

        @Override
        public void onFailed(String errorName, String message)
        {
            error = errorName + ": " + message;
        }

        @Override
        public boolean isCancelled()
        {
            return stopped;
        }
    }

    @Test
    void typesThroughTheOfficialDriverInTheSessionDatabase()
    {
        Sink sink = run("ch_typed", "SELECT * FROM typed", "uqp_it", 1_000);
        assertTrue(sink.completed, sink.error);
        assertEquals(List.of("decimal(20,0)", "integer", "double", "decimal(12,2)", "varchar", "varchar", "varchar", "date", "timestamp(3)",
                "varchar", "varchar", "varchar", "varchar"), sink.columns.stream().map(c -> c.type().displayName()).toList());
        List<Object> row = sink.rows.getFirst();
        assertEquals("18446744073709551615", row.get(0));
        assertEquals(-5, row.get(1));
        assertEquals(1.5d, row.get(2));
        assertEquals("98500.50", row.get(3));
        assertEquals("东区", row.get(4));
        assertEquals(null, row.get(5));
        assertEquals("x", row.get(6));
        assertEquals("2026-11-30", row.get(7));
        assertEquals("2026-12-01 10:20:30.123", row.get(8));
        assertEquals("[1,2]", row.get(9));
        assertEquals("{\"k\":7}", row.get(10));
        assertEquals("6f1c2a9e-0b7d-4c3e-9a51-2d8f6e4b1c00", row.get(11));
        assertEquals("10.0.0.1", row.get(12));
    }

    @Test
    void unknownDatabaseFailsTheQuery()
    {
        Sink sink = run("ch_nodb", "SELECT * FROM typed", "no_such_db", 1_000);
        assertFalse(sink.completed);
        assertNotNull(sink.error);
    }

    @Test
    void rowCapStopsAtOneRowOverTheLimit()
    {
        // the shell's guard needs maxRows + 1 rows to see an oversized result
        Sink sink = run("ch_cap", "SELECT number FROM numbers(100000)", null, 10);
        assertNotNull(sink.columns, sink.error);
        assertEquals(11, sink.rows.size(), sink.error);
    }

    @Test
    void cancelKillsTheQueryOnTheServer()
            throws Exception
    {
        Sink sink = new Sink();
        Thread running = Thread.ofVirtual().start(() -> driver.execute(new ExecutionRequest("ch_cancel", "60", "c60", null,
                "SELECT sleepEachRow(0.5), number FROM numbers(120) SETTINGS max_block_size = 1", List.of(), "alice", "ADHOC", true, 600, 0), spec(), sink));
        Thread.sleep(2_000);
        assertTrue(running.isAlive(), "the query should still be running");
        long start = System.nanoTime();
        sink.stopped = true;
        driver.cancel("ch_cancel");
        running.join(15_000);
        assertFalse(running.isAlive(), "execute returns once the server killed the query");
        assertTrue(System.nanoTime() - start < 15_000_000_000L);
    }

    @Test
    void writesRunAndTheConnectionIsNotReused()
    {
        Sink write = run("ch_write", "INSERT INTO uqp_it.writes VALUES (1), (2)", null, 1_000);
        assertEquals(1, write.completions, write.error);
        assertNull(write.error, "a committed INSERT must never be reported as failed during eviction");
        Sink count = run("ch_count", "SELECT count() FROM writes", "uqp_it", 1_000);
        assertTrue(count.completed, count.error);
        assertEquals("2", String.valueOf(count.rows.getFirst().getFirst()));
        Sink drop = run("ch_drop", "DROP TABLE uqp_it.writes", null, 1_000);
        assertEquals(1, drop.completions, drop.error);
        assertNull(drop.error, "a completed DROP must never be reported as failed during eviction");
        Sink exists = run("ch_exists", "EXISTS TABLE uqp_it.writes", null, 1_000);
        assertEquals("0", String.valueOf(exists.rows.getFirst().getFirst()));
    }
}
