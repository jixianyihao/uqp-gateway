package io.uqp.adapter;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.Javalin;
import io.javalin.config.JavalinConfig;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringSerializer;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.SecureRequestCustomizer;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.server.SslConnectionFactory;
import org.eclipse.jetty.util.ssl.SslContextFactory;

import javax.net.ssl.SSLContext;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.fail;

/** An adapter shell on a local port with a {@link FakeDriver}, signing keys and captured audit records. */
final class TestAdapter
        implements AutoCloseable
{
    private static final ObjectMapper MAPPER = new ObjectMapper();

    final TestKeys keys;
    final FakeDriver driver = new FakeDriver();
    /** The audit topic, unless another producer was given. */
    final MockProducer<String, String> kafka = new MockProducer<>(true, new StringSerializer(), new StringSerializer());
    final AuditPublisher audit;
    /** secretVersion of the connection specs the console hands out from now on. */
    final AtomicInteger secretVersion = new AtomicInteger(1);
    final AtomicInteger specLookups = new AtomicInteger();
    final AdapterServer adapter;
    final String base;
    private final Javalin server;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    TestAdapter(Path keyDir, AdapterServer.Settings settings)
            throws Exception
    {
        this(keyDir, settings, null, null);
    }

    TestAdapter(Path keyDir, AdapterServer.Settings settings, Producer<String, String> producer, SSLContext tls)
            throws Exception
    {
        this(keyDir, settings, producer, tls, null);
    }

    /**
     * @param producer the Kafka producer for audit records; null for {@link #kafka}
     * @param engine the engine driver to run queries with; null for the scripted {@link FakeDriver}
     */
    TestAdapter(Path keyDir, AdapterServer.Settings settings, Producer<String, String> producer, SSLContext tls, QueryEngineDriver engine)
            throws Exception
    {
        this(keyDir, settings, producer, tls, engine, UsageReceiptPublisher.disabled());
    }

    TestAdapter(Path keyDir, AdapterServer.Settings settings, Producer<String, String> producer, SSLContext tls, QueryEngineDriver engine,
            UsageReceiptPublisher receipts) throws Exception
    {
        this(keyDir, settings, producer, tls, engine, receipts, null);
    }

    TestAdapter(Path keyDir, AdapterServer.Settings settings, Producer<String, String> producer, SSLContext tls, QueryEngineDriver engine,
            UsageReceiptPublisher receipts, Function<String, ConnectionCache.ConnectionSpec> connections) throws Exception
    {
        this(keyDir, settings, producer, tls, engine, receipts, connections, null);
    }

    TestAdapter(Path keyDir, AdapterServer.Settings settings, Producer<String, String> producer, SSLContext tls, QueryEngineDriver engine,
            UsageReceiptPublisher receipts, Function<String, ConnectionCache.ConnectionSpec> connections, QueryOwnerStore owners) throws Exception
    {
        keys = new TestKeys("k1");
        keys.writePublicKey(keyDir);
        GatewayKeyStore keyStore = new GatewayKeyStore(keyDir);
        keyStore.reload();
        audit = new AuditPublisher(producer != null ? producer : kafka, "uqp-audit-adapter", receipts);
        adapter = new AdapterServer(settings, engine != null ? engine : driver, connections == null ? this::spec : connections, keyStore, audit, owners);
        server = adapter.httpServer(config -> {
            if (tls != null) {
                httpsOnly(config, tls);
            }
        }).start("127.0.0.1", 0);
        base = (tls == null ? "http" : "https") + "://127.0.0.1:" + port();
    }

    /** Serves HTTPS instead of HTTP: the official JDBC driver sends an access token only over TLS. */
    private static void httpsOnly(JavalinConfig config, SSLContext tls)
    {
        config.jetty.addConnector((server, http) -> {
            HttpConfiguration https = new HttpConfiguration(http);
            https.addCustomizer(new SecureRequestCustomizer(false));
            SslContextFactory.Server ssl = new SslContextFactory.Server();
            ssl.setSslContext(tls);
            ServerConnector connector = new ServerConnector(server, new SslConnectionFactory(ssl, "http/1.1"), new HttpConnectionFactory(https));
            connector.setHost("127.0.0.1");
            return connector;
        });
    }

    static AdapterServer.Settings settings(String usage, String kind, int maxConcurrency, long admissionWaitMs, long idleTimeoutMs, long drainTimeoutMs)
    {
        return settings(usage, kind, maxConcurrency, admissionWaitMs, idleTimeoutMs, drainTimeoutMs, 64L << 20);
    }

    static AdapterServer.Settings settings(String usage, String kind, int maxConcurrency, long admissionWaitMs, long idleTimeoutMs, long drainTimeoutMs, long resultCacheMaxBytes)
    {
        return new AdapterServer.Settings("dbag1", 0, "db-analytic-g1", "uqp-db-adapter-analytic-0", usage, kind,
                maxConcurrency, admissionWaitMs, idleTimeoutMs, drainTimeoutMs, 60_000, resultCacheMaxBytes);
    }

    static AdapterServer.Settings defaults()
    {
        return settings("analytic", "DB", 4, 200, 60_000, 2_000);
    }

    private ConnectionCache.ConnectionSpec spec(String cid)
    {
        specLookups.incrementAndGet();
        if ("404".equals(cid)) {
            throw new IllegalStateException("No connection available for cid=404 usage=analytic");
        }
        return new ConnectionCache.ConnectionSpec(cid, "analytic", "30".equals(cid) ? "SPARK" : "MYSQL", "jdbc:fake", "", "u", "p", secretVersion.get());
    }

    int port()
    {
        return server.port();
    }

    /** The COMPLETED records sent to {@link #kafka} so far, in order. */
    List<Map<String, Object>> audits()
    {
        return kafka.history().stream().map(r -> json(r.value())).toList();
    }

    /** A real Kafka producer with the adapter's settings whose broker refuses connections. */
    static Producer<String, String> unreachableKafka(long maxBlockMs)
            throws IOException
    {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            closedPort = socket.getLocalPort();
        }
        Properties config = AuditPublisher.producerConfig("127.0.0.1:" + closedPort, "");
        config.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, String.valueOf(maxBlockMs));
        return new KafkaProducer<>(config);
    }

    HttpResponse<String> submit(String sql)
            throws Exception
    {
        return submit(sql, Map.of());
    }

    /** POST /v1/statement for cid 48 (unless the headers say otherwise) with a valid forward JWT. */
    HttpResponse<String> submit(String sql, Map<String, String> headers)
            throws Exception
    {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + "/v1/statement"))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", "Bearer " + keys.sign("alice"))
                .POST(HttpRequest.BodyPublishers.ofString(sql));
        if (!headers.containsKey("X-Trino-Catalog") && !headers.containsKey("X-Uqp-Data-Source")) {
            builder.header("X-Uqp-Data-Source", "48");
        }
        headers.forEach(builder::header);
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** A call with a valid forward JWT; uri is a path or an absolute URI. */
    HttpResponse<String> call(String method, String uri)
            throws Exception
    {
        return call(method, uri, Map.of());
    }

    HttpResponse<String> call(String method, String uri, Map<String, String> headers)
            throws Exception
    {
        URI target = uri.startsWith("http") ? URI.create(uri) : URI.create(base + uri);
        HttpRequest.Builder builder = HttpRequest.newBuilder(target)
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", "Bearer " + keys.sign("uqp-gateway"))
                .method(method, HttpRequest.BodyPublishers.noBody());
        headers.forEach(builder::header);
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** Follows nextUri exactly as returned until the last page; returns every page including the first. */
    List<Map<String, Object>> follow(Map<String, Object> first)
            throws Exception
    {
        List<Map<String, Object>> pages = new ArrayList<>();
        pages.add(first);
        Map<String, Object> page = first;
        while (page.get("nextUri") instanceof String next) {
            HttpResponse<String> response = call("GET", next);
            if (response.statusCode() != 200) {
                fail("GET " + next + " answered " + response.statusCode() + ": " + response.body());
            }
            page = json(response.body());
            pages.add(page);
        }
        return pages;
    }

    static Map<String, Object> json(String body)
    {
        try {
            return MAPPER.readValue(body, new TypeReference<>() {});
        }
        catch (Exception e) {
            throw new AssertionError("Not JSON: " + body, e);
        }
    }

    @SuppressWarnings("unchecked")
    static List<List<Object>> rows(Map<String, Object> page)
    {
        Object data = page.get("data");
        return data == null ? List.of() : (List<List<Object>>) data;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> stats(Map<String, Object> page)
    {
        return (Map<String, Object>) page.get("stats");
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> error(Map<String, Object> page)
    {
        return (Map<String, Object>) page.get("error");
    }

    static void await(BooleanSupplier condition, String what)
            throws InterruptedException
    {
        long deadline = System.currentTimeMillis() + 10_000;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) {
                fail("Timed out waiting until " + what);
            }
            Thread.sleep(10);
        }
    }

    @Override
    public void close()
    {
        server.stop();
        adapter.close();
    }
}
