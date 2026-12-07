package io.uqp.adapter;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.uqp.adapter.QueryEngineDriver.ColumnDef;
import io.uqp.adapter.QueryEngineDriver.ExecutionRequest;
import io.uqp.adapter.QueryEngineDriver.ResultSink;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** JDBC driver against H2, with optional Connector/J integration tests when UQP_TEST_MYSQL_URL is supplied. */
class JdbcQueryDriverTest
{
    private static final String URL = "jdbc:h2:mem:uqp_driver;DB_CLOSE_DELAY=-1";

    @BeforeAll
    static void createTables()
            throws Exception
    {
        try (Connection c = DriverManager.getConnection(URL, "sa", ""); Statement s = c.createStatement()) {
            s.execute("CREATE SCHEMA IF NOT EXISTS REPORTING");
            s.execute("CREATE TABLE PUBLIC.ORDERS(ID BIGINT, NOTE VARCHAR(20))");
            s.execute("CREATE TABLE REPORTING.ORDERS(ID BIGINT, NOTE VARCHAR(20))");
            s.execute("INSERT INTO PUBLIC.ORDERS VALUES (1, 'public')");
            s.execute("INSERT INTO REPORTING.ORDERS VALUES (2, 'reporting')");
            s.execute("CREATE TABLE PUBLIC.TYPED(AMOUNT DECIMAL(12,2), CREATED TIMESTAMP(3), DT DATE, NAME VARCHAR(10), N INTEGER)");
            s.execute("INSERT INTO PUBLIC.TYPED VALUES (12.30, TIMESTAMP '2026-12-01 10:20:30.123', DATE '2026-11-30', 'x', 7)");
            s.execute("CREATE TABLE PUBLIC.WRITES(ID BIGINT)");
        }
    }

    private static ConnectionCache.ConnectionSpec spec(int secretVersion)
    {
        return new ConnectionCache.ConnectionSpec("48", "analytic", "MYSQL", URL, "", "sa", "", secretVersion);
    }

    private static ExecutionRequest request(String queryId, String sql, String schema)
    {
        return request(queryId, sql, schema, List.of());
    }

    private static ExecutionRequest request(String queryId, String sql, String schema, List<Object> params)
    {
        return new ExecutionRequest(queryId, "48", "c48", schema, sql, params, "alice", "ADHOC", false, 30, 10_000);
    }

    /** Collects rows; can stop after N rows or block on the first row until released. */
    private static final class Sink
            implements ResultSink
    {
        final List<List<Object>> rows = new CopyOnWriteArrayList<>();
        final CountDownLatch firstRow = new CountDownLatch(1);
        volatile List<ColumnDef> columns;
        volatile CountDownLatch gate;
        volatile int stopAfter = Integer.MAX_VALUE;
        volatile boolean cancelled;
        volatile boolean completed;
        volatile String error;
        int terminalCalls;

        @Override
        public void onColumns(List<ColumnDef> columns)
        {
            this.columns = columns;
        }

        @Override
        public boolean onRow(List<Object> row)
        {
            rows.add(row);
            firstRow.countDown();
            CountDownLatch g = gate;
            if (g != null) {
                try {
                    g.await();
                }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return rows.size() < stopAfter;
        }

        @Override
        public void onCompleted(long cpuTimeMs)
        {
            terminalCalls++;
            completed = true;
        }

        @Override
        public void onFailed(String errorName, String message)
        {
            terminalCalls++;
            error = errorName + ": " + message;
        }

        @Override
        public boolean isCancelled()
        {
            return cancelled;
        }
    }

    @Test
    void sessionSchemaIsUsedAndThenRestored()
    {
        // Unqualified names resolve in X-Trino-Schema, and the pooled connection goes back unchanged
        JdbcQueryDriver driver = JdbcQueryDriver.forTesting(false, 1);
        try {
            Sink reporting = new Sink();
            driver.execute(request("q1", "SELECT NOTE FROM ORDERS", "REPORTING"), spec(1), reporting);
            assertNull(reporting.error);
            assertEquals(List.of(List.of("reporting")), reporting.rows);

            Sink fallback = new Sink();
            driver.execute(request("q2", "SELECT NOTE FROM ORDERS", null), spec(1), fallback);
            assertEquals(List.of(List.of("public")), fallback.rows);

            Sink unknown = new Sink();
            driver.execute(request("q3", "SELECT NOTE FROM ORDERS", "NO_SUCH_SCHEMA"), spec(1), unknown);
            assertNotNull(unknown.error);
            assertFalse(unknown.completed);
        }
        finally {
            driver.close();
        }
    }

    @Test
    void columnsAndValuesUseTrinoTypes()
    {
        JdbcQueryDriver driver = JdbcQueryDriver.forTesting(false, 1);
        try {
            Sink sink = new Sink();
            driver.execute(request("q1", "SELECT AMOUNT, CREATED, DT, NAME, N FROM TYPED", null), spec(1), sink);
            assertNull(sink.error);
            assertEquals(List.of("decimal(12,2)", "timestamp(3)", "date", "varchar", "integer"),
                    sink.columns.stream().map(c -> c.type().displayName()).toList());
            assertEquals(List.of(List.of("12.30", "2026-12-01 10:20:30.123", "2026-11-30", "x", 7)), sink.rows);
        }
        finally {
            driver.close();
        }
    }

    @Test
    void otherJdbcDriversKeepTheirTimeWithTimezoneConversion()
    {
        try (JdbcQueryDriver driver = JdbcQueryDriver.forTesting(false, 1)) {
            Sink sink = new Sink();
            driver.execute(request("other-time", "SELECT CAST('12:34:56.123456+02:00' AS TIME(6) WITH TIME ZONE)", null), spec(1), sink);
            assertTrue(sink.completed, sink.error);
            assertEquals("time(6)", sink.columns.getFirst().type().displayName());
            assertEquals(List.of(List.of("12:34:56.123456")), sink.rows);
        }
    }

    @ParameterizedTest(name = "Connector/J TIME with serverPrepared={0}")
    @ValueSource(booleans = {false, true})
    @EnabledIfEnvironmentVariable(named = "UQP_TEST_MYSQL_URL", matches = ".+")
    void mysqlTimePreservesPrecisionAndRejectsDurations(boolean serverPrepared)
    {
        String base = System.getenv("UQP_TEST_MYSQL_URL");
        String url = base + (base.contains("?") ? "&" : "?") + "useServerPrepStmts=" + serverPrepared;
        var mysql = new ConnectionCache.ConnectionSpec("48", "analytic", "MYSQL", url, "",
                System.getenv("UQP_TEST_MYSQL_USER"), System.getenv("UQP_TEST_MYSQL_PASSWORD"), 1);
        String filter = serverPrepared ? " WHERE ? = 1" : "";
        List<Object> params = serverPrepared ? List.of(1) : List.of();
        String sql = """
                SELECT CAST('12:34:56' AS TIME(0)), CAST('01:02:03.780' AS TIME(3)), CAST('23:59:59.123456' AS TIME(6)),
                       CAST('00:00:00' AS TIME(6)), CAST(NULL AS TIME(6)), CAST(CAST('-00:00:00.000001' AS TIME(6)) AS CHAR)
                """;
        try (JdbcQueryDriver driver = new JdbcQueryDriver(false, 1)) {
            long before = serverPreparedExecutions(driver, mysql);
            Sink valid = new Sink();
            driver.execute(request("mysql-times", sql + filter, null, params), mysql, valid);
            assertTrue(valid.completed, valid.error);
            assertEquals(List.of("time(0)", "time(3)", "time(6)", "time(6)", "time(6)", "varchar"),
                    valid.columns.stream().map(c -> c.type().displayName()).toList());
            assertEquals(List.of(Arrays.asList("12:34:56", "01:02:03.780", "23:59:59.123456", "00:00:00.000000", null, "-00:00:00.000001")), valid.rows);
            assertEquals(serverPrepared, serverPreparedExecutions(driver, mysql) > before, "check which protocol executed the SELECT");

            for (String duration : List.of("-00:00:00.000001", "24:00:00.000000")) {
                Sink invalid = new Sink();
                driver.execute(request("mysql-duration", "SELECT CAST('" + duration + "' AS TIME(6))" + filter, null, params), mysql, invalid);
                assertFalse(invalid.completed, duration);
                assertTrue(invalid.rows.isEmpty(), duration);
                assertNotNull(invalid.error, duration);
                assertTrue(invalid.error.startsWith("JDBC_EXECUTION_ERROR") && invalid.error.contains("CAST"), invalid.error);
            }
        }
    }

    private static long serverPreparedExecutions(JdbcQueryDriver driver, ConnectionCache.ConnectionSpec mysql)
    {
        Sink status = new Sink();
        driver.execute(request("mysql-status", "SHOW SESSION STATUS LIKE 'Com_stmt_execute'", null), mysql, status);
        assertTrue(status.completed, status.error);
        return Long.parseLong(status.rows.getFirst().get(1).toString());
    }

    @Test
    void rotationLetsRunningQueriesFinish()
            throws Exception
    {
        // A new secretVersion must not abort queries still using the old pool
        JdbcQueryDriver driver = JdbcQueryDriver.forTesting(false, 2);
        try {
            Sink slow = new Sink();
            slow.gate = new CountDownLatch(1);
            Thread running = Thread.ofVirtual().start(() -> driver.execute(request("q1", "SELECT X FROM SYSTEM_RANGE(1, 50)", null), spec(1), slow));
            assertTrue(slow.firstRow.await(10, TimeUnit.SECONDS));
            HikariDataSource oldPool = driver.currentPool("48");

            Sink other = new Sink();
            driver.execute(request("q2", "SELECT 1", null), spec(2), other);
            assertTrue(other.completed);
            assertNotSame(oldPool, driver.currentPool("48"));
            assertFalse(oldPool.isClosed(), "the old pool stays open while q1 runs");

            slow.gate.countDown();
            running.join(10_000);
            assertTrue(slow.completed, slow.error);
            assertEquals(50, slow.rows.size());
            assertTrue(oldPool.isClosed(), "the old pool closes after its last query");
        }
        finally {
            driver.close();
        }
    }

    @Test
    void changedConnectionGetsANewPoolEvenWithTheSameVersion()
    {
        // The pool follows the console's connection, not only its version number
        JdbcQueryDriver driver = JdbcQueryDriver.forTesting(false, 1);
        try {
            Sink first = new Sink();
            driver.execute(request("q1", "SELECT 1", null), spec(1), first);
            assertTrue(first.completed, first.error);
            HikariDataSource pool = driver.currentPool("48");

            Sink same = new Sink();
            driver.execute(request("q2", "SELECT 1", null), spec(1), same);
            assertTrue(same.completed, same.error);
            assertSame(pool, driver.currentPool("48"), "an unchanged connection keeps its pool");

            ConnectionCache.ConnectionSpec moved = new ConnectionCache.ConnectionSpec("48", "analytic", "MYSQL", URL + ";TRACE_LEVEL_SYSTEM_OUT=0", "", "sa", "", 1);
            Sink after = new Sink();
            driver.execute(request("q3", "SELECT 1", null), moved, after);
            assertTrue(after.completed, after.error);
            assertNotSame(pool, driver.currentPool("48"));
            assertTrue(pool.isClosed(), "the idle old pool is closed");
        }
        finally {
            driver.close();
        }
    }

    @Test
    void stoppingTheSinkEndsTheQueryEarly()
    {
        // When the shell refuses a row the driver stops reading and frees the connection
        JdbcQueryDriver driver = JdbcQueryDriver.forTesting(false, 1);
        try {
            Sink sink = new Sink();
            sink.stopAfter = 10;
            driver.execute(request("q1", "SELECT X FROM SYSTEM_RANGE(1, 1000000)", null), spec(1), sink);
            assertEquals(10, sink.rows.size());
            assertFalse(sink.completed);

            Sink next = new Sink();
            driver.execute(request("q2", "SELECT 1", null), spec(1), next);
            assertTrue(next.completed, "the only pooled connection was returned");
        }
        finally {
            driver.close();
        }
    }

    @Test
    void cancelBeforeTheStatementRunsExecutesNothing()
    {
        JdbcQueryDriver driver = JdbcQueryDriver.forTesting(false, 1);
        try {
            Object original = sessionId(driver);
            Sink sink = new Sink();
            sink.cancelled = true;
            driver.execute(request("q1", "SELECT 1", null), spec(1), sink);
            assertTrue(sink.rows.isEmpty());
            assertFalse(sink.completed);
            assertEquals(0, sink.terminalCalls);
            assertEquals(original, sessionId(driver), "an untouched connection returns to the pool");
        }
        finally {
            driver.close();
        }
    }

    @Test
    void connectionIsDiscardedAfterAnythingButAPlainRead()
    {
        // parser-cli o5: a SET, write or transaction statement must not leave its state on a pooled connection
        // A read-only flag different from the pool default exercises Hikari's state reset on ordinary returns.
        JdbcQueryDriver driver = JdbcQueryDriver.forTesting(true, 1);
        try {
            Object session = sessionId(driver);
            assertEquals(session, sessionId(driver), "a plain read keeps its pooled connection");

            Sink set = new Sink();
            driver.execute(request("q-set", "SET @UQP_LEAK = 42", null), spec(1), set);
            assertTrue(set.completed, set.error);
            assertEquals(1, set.terminalCalls, set.error);
            Sink read = new Sink();
            driver.execute(request("q-read", "SELECT @UQP_LEAK, SESSION_ID()", null), spec(1), read);
            assertNull(read.rows.getFirst().get(0), "the variable died with the discarded connection");
            assertNotEquals(session, read.rows.getFirst().get(1));

            Object before = sessionId(driver);
            Sink write = new Sink();
            driver.execute(request("q-write", "INSERT INTO PUBLIC.WRITES VALUES (9)", null), spec(1), write);
            assertTrue(write.completed, write.error);
            assertEquals(1, write.terminalCalls, write.error);
            assertEquals(List.of(List.of(1L)), write.rows);
            assertNotEquals(before, sessionId(driver), "a write is not followed by reuse either");

            Object beforeError = sessionId(driver);
            Sink failed = new Sink();
            driver.execute(request("q-bad", "SELECT * FROM NO_SUCH_TABLE", null), spec(1), failed);
            assertNotNull(failed.error);
            assertEquals(1, failed.terminalCalls);
            assertFalse(failed.completed);
            assertNotEquals(beforeError, sessionId(driver), "a failed statement may have left the connection half way");

            Object beforeStop = sessionId(driver);
            Sink stopped = new Sink();
            stopped.stopAfter = 1;
            driver.execute(request("q-stop", "SELECT X FROM SYSTEM_RANGE(1, 1000)", null), spec(1), stopped);
            assertFalse(stopped.completed);
            assertEquals(0, stopped.terminalCalls);
            assertNotEquals(beforeStop, sessionId(driver), "a cut-off read may leave its cancel in flight, so its connection is not reused");

            Sink transaction = new Sink();
            driver.execute(request("q-tx", "SET AUTOCOMMIT FALSE; INSERT INTO PUBLIC.WRITES VALUES (17)", null), spec(1), transaction);
            assertTrue(transaction.completed, transaction.error);
            assertEquals(1, transaction.terminalCalls, transaction.error);

            Sink visible = new Sink();
            driver.execute(request("q-visible", "SELECT ID FROM PUBLIC.WRITES ORDER BY ID", null), spec(1), visible);
            assertEquals(List.of(List.of(9L)), visible.rows, "the committed write survives and the open transaction rolls back");
        }
        finally {
            driver.close();
        }
    }

    private static Object sessionId(JdbcQueryDriver driver)
    {
        Sink sink = new Sink();
        driver.execute(request("q-session", "SELECT SESSION_ID()", null), spec(1), sink);
        assertTrue(sink.completed, sink.error);
        return sink.rows.getFirst().getFirst();
    }

    @Test
    void onlyPlainReadsKeepTheirConnection()
    {
        assertTrue(JdbcQueryDriver.isPlainRead("SELECT 1"));
        assertTrue(JdbcQueryDriver.isPlainRead("  -- note\n /* c */ (SELECT 1) UNION (SELECT 2)"));
        assertTrue(JdbcQueryDriver.isPlainRead("# MySQL comment\nwith t as (select 1) select * from t"));
        assertTrue(JdbcQueryDriver.isPlainRead("show tables"));
        assertTrue(JdbcQueryDriver.isPlainRead("DESC t"));
        assertTrue(JdbcQueryDriver.isPlainRead("explain select 1"));
        assertFalse(JdbcQueryDriver.isPlainRead("INSERT INTO t VALUES (1)"));
        assertFalse(JdbcQueryDriver.isPlainRead("SET @x = 1"));
        assertFalse(JdbcQueryDriver.isPlainRead("BEGIN"));
        assertFalse(JdbcQueryDriver.isPlainRead("start transaction"));
        assertFalse(JdbcQueryDriver.isPlainRead("/*!50000 DELETE FROM t */"));
        // MySQL runs the text of an executable comment: this is INSERT INTO t SELECT 1
        assertFalse(JdbcQueryDriver.isPlainRead("/*!50000 INSERT INTO t */ SELECT 1"));
        assertFalse(JdbcQueryDriver.isPlainRead("/*M!50000 INSERT INTO t */ SELECT 1"));
        assertFalse(JdbcQueryDriver.isPlainRead("-- line continuation \\\nSELECT 1"));
        assertFalse(JdbcQueryDriver.isPlainRead("-- line continuation \\\r\nSELECT 1"));
        assertFalse(JdbcQueryDriver.isPlainRead("// ClickHouse comment\nSELECT 1"));
        assertFalse(JdbcQueryDriver.isPlainRead("/* outer /* inner */ */ SELECT 1"));
        assertFalse(JdbcQueryDriver.isPlainRead("/* unclosed comment SELECT 1"));
        assertFalse(JdbcQueryDriver.isPlainRead("CALL p()"));
        assertFalse(JdbcQueryDriver.isPlainRead(""));
        assertFalse(JdbcQueryDriver.isPlainRead(null));
    }

    @Test
    void jdbcUrlValidatorEnforcesSchemeAllowlistAndRejectsDangerousParams()
    {
        assertDoesNotThrow(() -> JdbcQueryDriver.validateJdbcUrl("jdbc:mysql://db:3306/uqp_biz?useSSL=true&serverTimezone=UTC"));
        assertDoesNotThrow(() -> JdbcQueryDriver.validateJdbcUrl("jdbc:mariadb://db:3306/uqp_biz"));
        assertDoesNotThrow(() -> JdbcQueryDriver.validateJdbcUrl("jdbc:clickhouse://ch:8123/default?compress=1&sslrootcert=/etc/uqp/ca/ca.crt"));
        assertDoesNotThrow(() -> JdbcQueryDriver.validateJdbcUrl("jdbc:mysql://db:3306/uqp_biz?trustCertificateKeyStoreUrl=file:///etc/uqp/ca/truststore.jks"));
        assertDoesNotThrow(() -> JdbcQueryDriver.validateJdbcUrl("jdbc:ch://ch:8123/default"));

        for (String bad : List.of(
                "",
                "   ",
                "jdbc:h2:mem:test;INIT=RUNSCRIPT FROM '/tmp/x.sql'",
                "jdbc:postgresql://pg:5432/db",
                "jdbc:sqlite:/tmp/x.db",
                "jdbc:mysql://db:3306/uqp_biz?allowLoadLocalInfile=true",
                "jdbc:mysql://db:3306/uqp_biz?ALLOWURLINLOCALINFILE=true",
                "jdbc:mysql://db:3306/uqp_biz?allowLoadLocalInfileInPath=/etc",
                "jdbc:mysql://db:3306/uqp_biz?autoDeserialize=true",
                "jdbc:mysql://db:3306/uqp_biz?queryInterceptors=com.evil.Interceptor",
                "jdbc:mysql://db:3306/uqp_biz?statementInterceptors=com.evil.Interceptor",
                "jdbc:mysql://db:3306/uqp_biz?exceptionInterceptors=com.evil.Interceptor",
                "jdbc:mysql://db:3306/uqp_biz?detectCustomCollations=true",
                "jdbc:mysql://db:3306/uqp_biz?allowMultiQueries=true",
                "jdbc:mysql://db:3306/uqp_biz?socketFactory=com.evil.SocketFactory",
                "jdbc:clickhouse://ch:8123/default?localFile=/etc/passwd",
                "jdbc:clickhouse://ch:8123/default?custom_http_params=session_id=1",
                "jdbc:mysql://(host=db,port=3306,allowLoadLocalInfile=true)/uqp_biz",
                "jdbc:mysql://db:3306/uqp_biz?%61utoDeserialize=true",
                "jdbc:mysql://db:3306/uqp_biz\n?useSSL=false")) {
            assertThrows(IllegalArgumentException.class, () -> JdbcQueryDriver.validateJdbcUrl(bad), bad);
        }
        assertThrows(IllegalArgumentException.class, () -> JdbcQueryDriver.validateJdbcUrl(null));

        // Production driver must reject H2 URLs too
        try (JdbcQueryDriver prod = new JdbcQueryDriver(false, 1)) {
            Sink sink = new Sink();
            prod.execute(request("q-h2", "SELECT 1", null), spec(1), sink);
            assertFalse(sink.completed);
            assertNotNull(sink.error);
            assertTrue(sink.error.startsWith("JDBC_EXECUTION_ERROR"), sink.error);
        }
    }

    @Test
    void mysqlHikariConfigForciblyDisablesDangerousPropertiesAndSetsTimeouts()
    {
        try (JdbcQueryDriver driver = new JdbcQueryDriver(false, 2)) {
            var mysqlSpec = new ConnectionCache.ConnectionSpec("48", "analytic", "MYSQL",
                    "jdbc:mysql://db:3306/uqp_biz", "", "u", "p", 1);
            HikariConfig hc = driver.hikariConfig(mysqlSpec);
            Properties props = hc.getDataSourceProperties();
            assertEquals("false", props.getProperty("allowLoadLocalInfile"));
            assertEquals("false", props.getProperty("allowUrlInLocalInfile"));
            assertEquals("false", props.getProperty("autoDeserialize"));
            assertEquals("false", props.getProperty("allowMultiQueries"));
            assertEquals("false", props.getProperty("detectCustomCollations"));
            assertEquals("5000", props.getProperty("connectTimeout"));
            assertEquals("300000", props.getProperty("socketTimeout"));
        }
    }

    @Test
    void evictRetiresAndClosesPoolAndLetsInFlightQueryFinish()
            throws Exception
    {
        try (JdbcQueryDriver driver = JdbcQueryDriver.forTesting(false, 2)) {
            Sink slow = new Sink();
            slow.gate = new CountDownLatch(1);
            Thread running = Thread.ofVirtual().start(() -> driver.execute(request("q-evict", "SELECT X FROM SYSTEM_RANGE(1, 20)", null), spec(1), slow));
            assertTrue(slow.firstRow.await(10, TimeUnit.SECONDS));
            HikariDataSource pool = driver.currentPool("48");
            assertNotNull(pool);

            driver.evict("48");
            assertNull(driver.currentPool("48"), "evicted cid is removed from active pools immediately");
            assertFalse(pool.isClosed(), "in-flight query keeps pool open until it finishes");

            slow.gate.countDown();
            running.join(10_000);
            assertTrue(slow.completed, slow.error);
            assertTrue(pool.isClosed(), "retired pool closes once active query finishes");
        }
    }

    @Test
    void perCidLockingPreventsSlowDatasourceFromBlockingHealthyDatasource()
            throws Exception
    {
        // A hanging TCP socket on cid=99 must not block pool rotation/execution for healthy cid=48
        try (ServerSocket blackhole = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                JdbcQueryDriver driver = JdbcQueryDriver.forTesting(false, 2)) {
            ConnectionCache.ConnectionSpec stalledSpec = new ConnectionCache.ConnectionSpec(
                    "99", "analytic", "MYSQL",
                    "jdbc:mysql://127.0.0.1:" + blackhole.getLocalPort() + "/db", "", "u", "p", 1);
            Sink stalledSink = new Sink();
            Thread stalled = Thread.ofVirtual().start(() -> driver.execute(
                    new ExecutionRequest("q-stall", "99", "c99", null, "SELECT 1", List.of(), "alice", "ADHOC", true, 5, 10),
                    stalledSpec, stalledSink));
            // Give the stalled datasource a moment to enter rotate() and open its Hikari connection attempt
            Thread.sleep(200);

            long startNs = System.nanoTime();
            Sink healthy = new Sink();
            driver.execute(request("q-healthy", "SELECT 1", null), spec(1), healthy);
            long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
            assertTrue(healthy.completed, healthy.error);
            assertTrue(elapsedMs < 2_500, "healthy cid was blocked by unrelated cid: " + elapsedMs + " ms");

            stalled.join(15_000);
        }
    }

    @Test
    void dorisAndMysqlGoThroughTheMysqlDriverAndClickHouseThroughItsOfficialDriver()
            throws Exception
    {
        assertEquals(JdbcQueryDriver.Dialect.MYSQL, JdbcQueryDriver.Dialect.of("jdbc:mysql://doris-fe:9030/sales"));
        assertEquals(JdbcQueryDriver.Dialect.MYSQL, JdbcQueryDriver.Dialect.of("jdbc:mysql://db:3306/uqp_biz"));
        assertEquals(JdbcQueryDriver.Dialect.MYSQL, JdbcQueryDriver.Dialect.of("jdbc:mariadb://db/x"));
        assertEquals(JdbcQueryDriver.Dialect.CLICKHOUSE, JdbcQueryDriver.Dialect.of("jdbc:clickhouse://ch:8123/sales"));
        assertEquals(JdbcQueryDriver.Dialect.CLICKHOUSE, JdbcQueryDriver.Dialect.of("jdbc:ch://ch:8123/sales"));
        assertEquals(JdbcQueryDriver.Dialect.OTHER, JdbcQueryDriver.Dialect.of(URL));

        // the drivers are on the class path and registered for these URLs (no server needed to resolve them)
        assertEquals("com.mysql.cj.jdbc.Driver", DriverManager.getDriver("jdbc:mysql://doris-fe:9030/sales").getClass().getName());
        assertTrue(DriverManager.getDriver("jdbc:clickhouse://ch:8123/sales").getClass().getName().startsWith("com.clickhouse.jdbc."));
        assertTrue(DriverManager.getDriver("jdbc:ch://ch:8123/sales").getClass().getName().startsWith("com.clickhouse.jdbc."));
    }

    @Test
    void theDatabaseIsTheCatalogOnMysqlProtocolAndTheSchemaOnClickHouse()
            throws Exception
    {
        List<String> calls = new CopyOnWriteArrayList<>();
        Connection conn = (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Connection.class}, (proxy, method, args) -> {
            calls.add(method.getName() + (args == null ? "" : Arrays.toString(args)));
            return method.getName().startsWith("get") ? "current" : null;
        });
        JdbcQueryDriver.Dialect.MYSQL.useDatabase(conn, "sales");
        assertEquals("current", JdbcQueryDriver.Dialect.MYSQL.database(conn));
        JdbcQueryDriver.Dialect.CLICKHOUSE.useDatabase(conn, "sales");
        assertEquals("current", JdbcQueryDriver.Dialect.CLICKHOUSE.database(conn));
        assertEquals(List.of("setCatalog[sales]", "getCatalog", "setSchema[sales]", "getSchema"), calls);
        assertEquals(Integer.MIN_VALUE, JdbcQueryDriver.Dialect.MYSQL.fetchSize(), "Connector/J streams only with MIN_VALUE");
        assertEquals(1_000, JdbcQueryDriver.Dialect.CLICKHOUSE.fetchSize());
    }
}
