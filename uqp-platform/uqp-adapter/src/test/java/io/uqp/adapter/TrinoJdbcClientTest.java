package io.uqp.adapter;

import io.trino.jdbc.TrinoResultSet;
import io.uqp.adapter.QueryEngineDriver.ColumnDef;
import io.uqp.adapter.QueryEngineDriver.ExecutionRequest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

import static io.uqp.adapter.TestAdapter.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Reads adapter results with the official Trino JDBC driver, which follows nextUri exactly as
 * returned and parses column type signatures (R02, R06, R07, R08, R27).
 */
class TrinoJdbcClientTest
{
    private static final List<ColumnDef> COLUMNS = List.of(
            new ColumnDef("id", TrinoType.BIGINT),
            new ColumnDef("name", TrinoType.VARCHAR),
            new ColumnDef("amount", TrinoType.decimal(12, 2)),
            new ColumnDef("created", TrinoType.timestamp(3)),
            new ColumnDef("day", TrinoType.DATE),
            new ColumnDef("ratio", TrinoType.DOUBLE),
            new ColumnDef("ok", TrinoType.BOOLEAN));

    private static Path dir;
    private static TestAdapter t;

    @BeforeAll
    static void start()
            throws Exception
    {
        dir = Files.createTempDirectory("uqp-adapter-jdbc");
        SSLContext tls = selfSignedTls(dir);
        Path keys = Files.createDirectories(dir.resolve("keys"));
        t = new TestAdapter(keys, TestAdapter.defaults(), null, tls);
        t.driver.on("SELECT typed", (request, sink) -> {
            sink.onColumns(COLUMNS);
            for (long i = 0; i < 2_500; i++) {
                List<Object> row = List.of(
                        TrinoType.BIGINT.encode(i),
                        TrinoType.VARCHAR.encode("name-" + i),
                        TrinoType.decimal(12, 2).encode(new BigDecimal("12.34")),
                        TrinoType.timestamp(3).encode(LocalDateTime.of(2026, 12, 1, 10, 20, 30, 123_000_000)),
                        TrinoType.DATE.encode(LocalDate.of(2026, 11, 30)),
                        TrinoType.DOUBLE.encode(0.5d),
                        TrinoType.BOOLEAN.encode(true));
                if (!sink.onRow(row)) {
                    return;
                }
                // about 1.2 s in all: longer than the submit window and a page long-poll, so the client
                // pages through nextUri while rows are still being produced
                if (i % 100 == 0) {
                    Thread.sleep(50);
                }
            }
            sink.onCompleted(3);
        });
        // the JDBC driver hands rows to next() in batches of 100, so emit a batch before running on
        t.driver.on("SELECT endless", FakeDriver.rowsThenUntilCancelled(150, 0));
    }

    @AfterAll
    static void stop()
    {
        if (t != null) {
            t.close();
        }
    }

    /** A self-signed server certificate made with the JDK's keytool. */
    private static SSLContext selfSignedTls(Path dir)
            throws Exception
    {
        Path keytool = Path.of(System.getProperty("java.home"), "bin", System.getProperty("os.name").startsWith("Windows") ? "keytool.exe" : "keytool");
        assumeTrue(Files.isExecutable(keytool), "keytool is needed to create a test certificate");
        Path store = dir.resolve("server.p12");
        Process process = new ProcessBuilder(keytool.toString(), "-genkeypair", "-alias", "adapter", "-keyalg", "RSA", "-keysize", "2048",
                "-dname", "CN=localhost", "-validity", "2", "-storetype", "PKCS12", "-keystore", store.toString(),
                "-storepass", "changeit", "-keypass", "changeit", "-ext", "SAN=dns:localhost,ip:127.0.0.1")
                .redirectErrorStream(true)
                .start();
        process.getInputStream().readAllBytes();
        assertTrue(process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0, "keytool failed");
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(store)) {
            keyStore.load(in, "changeit".toCharArray());
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(keyStore, "changeit".toCharArray());
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(kmf.getKeyManagers(), null, null);
        return context;
    }

    private static Connection connect()
            throws Exception
    {
        Properties p = new Properties();
        p.setProperty("user", "alice");
        p.setProperty("SSL", "true");
        p.setProperty("SSLVerification", "NONE");
        p.setProperty("accessToken", t.keys.sign("alice"));
        return DriverManager.getConnection("jdbc:trino://localhost:" + t.port() + "/c48/uqp_biz", p);
    }

    @Test
    void officialJdbcDriverReadsEveryRowAndType()
            throws Exception
    {
        String queryId;
        try (Connection c = connect(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT typed")) {
            queryId = rs.unwrap(TrinoResultSet.class).getQueryId();
            ResultSetMetaData md = rs.getMetaData();
            assertEquals("bigint", md.getColumnTypeName(1));
            assertEquals("varchar", md.getColumnTypeName(2));
            assertEquals("decimal(12,2)", md.getColumnTypeName(3));
            assertEquals(12, md.getPrecision(3));
            assertEquals(2, md.getScale(3));
            assertEquals("timestamp(3)", md.getColumnTypeName(4));
            long n = 0;
            while (rs.next()) {
                assertEquals(n, rs.getLong(1));
                assertEquals("name-" + n, rs.getString(2));
                assertEquals(new BigDecimal("12.34"), rs.getBigDecimal(3));
                assertEquals(Timestamp.valueOf("2026-12-01 10:20:30.123"), rs.getTimestamp(4));
                assertEquals(java.sql.Date.valueOf("2026-11-30"), rs.getDate(5));
                assertEquals(0.5d, rs.getDouble(6));
                assertTrue(rs.getBoolean(7));
                n++;
            }
            assertEquals(2_500, n);
        }
        // a result returned whole in the submit response is dropped at once; this one was paged, so it is kept for retries
        assertNotNull(t.adapter.session(queryId), "the client should have paged through nextUri");
        ExecutionRequest request = t.driver.requests.stream().filter(r -> r.sql().equals("SELECT typed")).findFirst().orElseThrow();
        assertEquals("48", request.cid());
        assertEquals("uqp_biz", request.schema());
    }

    @Test
    void closingAnUnfinishedResultCancelsTheQuery()
            throws Exception
    {
        try (Connection c = connect(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT endless")) {
            assertTrue(rs.next());
        }
        await(() -> !t.driver.cancels.isEmpty(), "the client's DELETE canceled the engine work");
    }
}
