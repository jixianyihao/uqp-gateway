package io.uqp.meter;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.prometheus.metrics.exporter.httpserver.MetricsHandler;
import org.apache.commons.pool2.impl.GenericObjectPoolConfig;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.utils.Utils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redis.clients.jedis.Connection;
import redis.clients.jedis.DefaultJedisClientConfig;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.JedisClientConfig;
import redis.clients.jedis.UnifiedJedis;
import redis.clients.jedis.providers.ConnectionProvider;
import redis.clients.jedis.providers.PooledConnectionProvider;
import redis.clients.jedis.providers.SentineledConnectionProvider;
import redis.clients.jedis.util.JedisURIHelper;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Kafka consumer of {@code uqp-audit-trino} and {@code uqp-audit-adapter} completion records (LLD §3.4):
 * adds Trino CPU and Spark occupancy to the Redis day buckets once per query and releases any
 * concurrency slot the gateway still holds. Serves {@code /livez}, {@code /readyz} and {@code /metrics}.
 */
public final class UsageMeterApp
{
    private static final Logger log = LoggerFactory.getLogger(UsageMeterApp.class);
    static final Duration CONSUMER_CLOSE_TIMEOUT = Duration.ofSeconds(5);

    private UsageMeterApp() {}

    public static void main(String[] args)
            throws IOException
    {
        String bootstrap = env("UQP_KAFKA_BOOTSTRAP_SERVERS", "uqp-kafka.uqp.svc.cluster.local:9092");
        String groupId = env("UQP_KAFKA_GROUP_ID", "uqp-usage-meter");
        Properties kafkaConfig = consumerProperties(bootstrap, groupId, env("UQP_KAFKA_CLIENT_CONFIG_FILE", ""));
        List<String> topics = Arrays.stream(env("UQP_KAFKA_TOPICS", "uqp-audit-trino,uqp-audit-adapter").split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
        String redisUri = env("UQP_REDIS_URI", "redis://uqp-redis.uqp.svc.cluster.local:6379/0");
        ZoneOffset dayOffset = ZoneOffset.of(env("UQP_USAGE_DAY_OFFSET", "+08:00"));
        int port = Integer.parseInt(env("UQP_HEALTH_PORT", "8081"));

        Clock clock = Clock.systemUTC();
        GenericObjectPoolConfig<Connection> poolConfig = new GenericObjectPoolConfig<>();
        poolConfig.setMaxTotal(4);
        boolean requireAck = switch (env("UQP_REDIS_REQUIRE_REPLICA_ACK", "false")) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException("UQP_REDIS_REQUIRE_REPLICA_ACK must be true or false");
        };
        ConnectionProvider connections = openRedisProvider(redisUri, poolConfig, 2_000, System.getenv());
        UnifiedJedis redis = new UnifiedJedis(connections);
        KafkaConsumer<String, String> consumer = new KafkaConsumer<>(kafkaConfig);
        MeterMetrics metrics = new MeterMetrics(clock);
        MeterLoop loop = new MeterLoop(consumer, new UsageStore(redis, requireAck ? connections : null), metrics, dayOffset, clock);
        HttpServer http = startHttp(port, loop, metrics);

        CountDownLatch closed = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            loop.stop();
            try {
                closed.await(20, TimeUnit.SECONDS);
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            http.stop(0);
        }, "uqp-usage-meter-shutdown"));

        log.info("uqp-usage-meter started; topics={} port={}", topics, port);
        boolean died = false;
        try {
            loop.run(topics);
        }
        catch (Throwable t) {
            died = true;
            loop.markDead();
            log.error("Consumer loop died; exiting so that Kubernetes restarts the meter", t);
        }
        finally {
            closeConsumer(consumer);
            closeQuietly(redis);
            closed.countDown();
        }
        if (died) {
            System.exit(1);
        }
    }

    static Properties consumerProperties(String bootstrap, String groupId, String clientConfigFile)
            throws IOException
    {
        Properties p = clientConfigFile.isBlank() ? new Properties() : Utils.loadProps(clientConfigFile);
        p.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
        p.put(ConsumerConfig.GROUP_ID_CONFIG, groupId);
        p.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        p.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        p.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
        // A new group may start from the oldest record: records count in the day they ended, are skipped
        // once that day leaves the 7-day window, and are deduplicated while their day bucket exists.
        // Replaying therefore only fills in what is missing.
        p.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        p.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, "100");
        return p;
    }

    static HttpServer startHttp(int port, MeterLoop loop, MeterMetrics metrics)
            throws IOException
    {
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/livez", ex -> livez(ex, loop, metrics));
        server.createContext("/readyz", ex -> {
            MeterLoop.Readiness state = loop.readiness();
            sendHealth(ex, state.ready(), "{\"ready\":" + state.ready() + ",\"kafkaReady\":" + state.kafkaReady()
                    + ",\"redisReady\":" + state.redisReady() + "}");
        });
        // The Prometheus client's own handler: text format by default, OpenMetrics when the scraper asks.
        server.createContext("/metrics", new MetricsHandler(metrics.registry));
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        return server;
    }

    private static void livez(HttpExchange ex, MeterLoop loop, MeterMetrics metrics)
            throws IOException
    {
        boolean live = loop.live();
        String body = "{\"status\":\"" + (live ? "ok" : "down") + "\",\"lastPollAgeSeconds\":" + loop.lastPollAgeMs() / 1000.0
                + ",\"lagSeconds\":" + metrics.lagSeconds() + "}";
        sendHealth(ex, live, body);
    }

    private static void sendHealth(HttpExchange ex, boolean healthy, String body)
            throws IOException
    {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(healthy ? 200 : 503, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    static void closeConsumer(Consumer<?, ?> consumer)
    {
        try {
            consumer.close(CONSUMER_CLOSE_TIMEOUT);
        }
        catch (WakeupException e) {
            // stop() may arm wakeup while the loop is paused or exiting; the first WakeupException clears it so a retry completes LeaveGroup.
            try {
                consumer.close(CONSUMER_CLOSE_TIMEOUT);
            }
            catch (Exception retryFailure) {
                log.warn("Consumer close retry failed: {}", retryFailure.toString());
            }
        }
        catch (Exception e) {
            log.warn("Consumer close failed: {}", e.toString());
        }
    }

    private static void closeQuietly(AutoCloseable c)
    {
        try {
            c.close();
        }
        catch (Exception e) {
            log.warn("Close failed: {}", e.toString());
        }
    }

    static ConnectionProvider openRedisProvider(String redisUri, GenericObjectPoolConfig<Connection> pool, int timeoutMs, Map<String, String> env)
    {
        URI uri;
        String password;
        JedisClientConfig data;
        try {
            uri = URI.create(redisUri);
            int db = JedisURIHelper.getDBIndex(uri);
            if (!"redis".equals(uri.getScheme()) || uri.getHost() == null || uri.getPort() == 0 || uri.getPort() > 65535 || db < 0) {
                throw new IllegalArgumentException();
            }
            password = JedisURIHelper.getPassword(uri);
            data = DefaultJedisClientConfig.builder().timeoutMillis(timeoutMs)
                    .user(JedisURIHelper.getUser(uri)).password(password).database(db)
                    .protocol(JedisURIHelper.getRedisProtocol(uri)).build();
        }
        catch (RuntimeException e) {
            throw new IllegalArgumentException("Invalid UQP_REDIS_URI");
        }
        String rawNodes = env.getOrDefault("UQP_REDIS_SENTINEL_NODES", "").trim();
        if (rawNodes.isEmpty()) {
            return new PooledConnectionProvider(new HostAndPort(uri.getHost(), uri.getPort() == -1 ? 6379 : uri.getPort()), data, pool);
        }
        Set<HostAndPort> nodes = new LinkedHashSet<>();
        for (String item : rawNodes.split(",", -1)) {
            URI n = URI.create("redis://" + item.trim());
            if (n.getHost() == null || n.getPort() < 1 || n.getPort() > 65535 || n.getRawUserInfo() != null || !n.getRawPath().isEmpty()) {
                throw new IllegalArgumentException("UQP_REDIS_SENTINEL_NODES requires comma-separated host:port endpoints");
            }
            nodes.add(new HostAndPort(n.getHost(), n.getPort()));
        }
        String master = env.getOrDefault("UQP_REDIS_SENTINEL_MASTER", "mymaster").trim();
        String sentinelPass = env.containsKey("UQP_REDIS_SENTINEL_PASSWORD")
                ? (env.get("UQP_REDIS_SENTINEL_PASSWORD") == null || env.get("UQP_REDIS_SENTINEL_PASSWORD").isEmpty() ? null : env.get("UQP_REDIS_SENTINEL_PASSWORD"))
                : (password == null || password.isEmpty() ? null : password);
        JedisClientConfig sentinel = DefaultJedisClientConfig.builder().timeoutMillis(timeoutMs).password(sentinelPass).build();
        return new SentineledConnectionProvider(master.isEmpty() ? "mymaster" : master, data, pool, nodes, sentinel);
    }

    private static String env(String key, String def)
    {
        String v = System.getenv(key);
        return (v == null || v.isBlank()) ? def : v.trim();
    }
}
