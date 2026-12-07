package io.uqp.meter;

import com.github.fppt.jedismock.RedisServer;
import com.github.fppt.jedismock.datastructures.Slice;
import com.github.fppt.jedismock.operations.server.MockExecutor;
import com.github.fppt.jedismock.server.RedisCommandInterceptor;
import com.github.fppt.jedismock.server.Response;
import com.github.fppt.jedismock.server.ServiceOptions;
import com.github.fppt.jedismock.storage.OperationExecutorState;
import com.sun.net.httpserver.HttpServer;
import org.apache.kafka.clients.consumer.CommitFailedException;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerGroupMetadata;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.MockConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.consumer.OffsetResetStrategy;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.TimeoutException;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.record.TimestampType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.JedisPooled;
import redis.clients.jedis.providers.PooledConnectionProvider;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import static io.uqp.meter.Fixtures.WEBSITE_TAGS;
import static io.uqp.meter.Fixtures.adapter;
import static io.uqp.meter.Fixtures.trino;
import static io.uqp.meter.UsageStore.accountSetKey;
import static io.uqp.meter.UsageStore.poolSetKey;
import static io.uqp.meter.UsageStore.rgSetKey;
import static io.uqp.meter.UsageStore.rgUsageKey;
import static io.uqp.meter.UsageStore.slotKey;
import static io.uqp.meter.UsageStore.tenantSetKey;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TestMeterLoop
{
    private static final String TOPIC = "uqp-audit-adapter";
    private static final TopicPartition TP = new TopicPartition(TOPIC, 0);
    private static final Instant NOW = Instant.parse("2026-12-02T01:00:00Z");
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 2);
    private static final String END = "2026-12-02T00:59:55Z";

    private final Fixtures.MutableClock clock = new Fixtures.MutableClock(NOW);
    /** Redis drops the connection on any command whose text matches. */
    private final AtomicReference<Predicate<String>> outage = new AtomicReference<>(command -> false);
    private final AtomicReference<RedisCommandInterceptor> commandHandler = new AtomicReference<>(MockExecutor::proceed);

    private RedisServer server;
    private JedisPooled redis;
    private MeterMetrics metrics;

    @BeforeEach
    void start()
            throws IOException
    {
        server = RedisServer.newRedisServer()
                .setClock(clock)
                .setOptions(ServiceOptions.withInterceptor((state, command, params) -> {
                    String text = command + " " + params.stream().map(Slice::toString).collect(Collectors.joining(" "));
                    return outage.get().test(text) ? MockExecutor.breakConnection(state) : commandHandler.get().execCommand(state, command, params);
                }))
                .start();
        redis = new JedisPooled(server.getHost(), server.getBindPort());
        metrics = new MeterMetrics(clock);
    }

    @AfterEach
    void stop()
            throws IOException
    {
        redis.close();
        server.stop();
    }

    private MeterLoop loop(MockConsumer<String, String> consumer)
    {
        return loop(consumer, new UsageStore(redis));
    }

    private MeterLoop loop(MockConsumer<String, String> consumer, UsageStore store)
    {
        consumer.subscribe(List.of(TOPIC));
        consumer.rebalance(List.of(TP));
        consumer.updateBeginningOffsets(Map.of(TP, 0L));
        return new MeterLoop(consumer, store, metrics, ZoneOffset.ofHours(8), clock);
    }

    private static void add(MockConsumer<String, String> consumer, long offset, String json)
    {
        long produced = NOW.minusSeconds(5).toEpochMilli();
        consumer.addRecord(new ConsumerRecord<>(TOPIC, 0, offset, produced, TimestampType.CREATE_TIME,
                0, json.length(), "k", json, new RecordHeaders(), Optional.empty()));
    }

    private static long committed(MockConsumer<String, String> consumer)
    {
        OffsetAndMetadata o = consumer.committed(Set.of(TP)).get(TP);
        return o == null ? -1 : o.offset();
    }

    private long processed(String meter, String result)
    {
        return metrics.processed.labelValues(meter, result).getLongValue();
    }

    @Test
    void appliesAndCommitsEveryRecord()
    {
        MockConsumer<String, String> consumer = new MockConsumer<>(OffsetResetStrategy.EARLIEST);
        MeterLoop loop = loop(consumer);
        add(consumer, 0, trino("q1", "1.500000000", END));
        add(consumer, 1, adapter("q2", "MYSQL", "FINISHED", 0, 4, END));
        add(consumer, 2, adapter("q3", "SPARK", "FAILED", 0, 2_000, END));

        assertTrue(loop.pollOnce());

        assertEquals(3, committed(consumer));
        assertEquals("1500", redis.get(rgUsageKey("rg_default", "cpu", TODAY)));
        assertEquals("2000", redis.get(rgUsageKey("rg_default", "spark", TODAY)));
        assertEquals(1, processed(MeterEvent.CPU, MeterMetrics.OK));
        assertEquals(1, processed(MeterEvent.SPARK, MeterMetrics.OK));
        assertEquals(1, processed(MeterEvent.NONE, MeterMetrics.SKIPPED));
    }

    @Test
    void releasesPerEngineSlotsAcrossTrinoSparkAndDbEvents()
    {
        MockConsumer<String, String> consumer = new MockConsumer<>(OffsetResetStrategy.EARLIEST);
        MeterLoop loop = loop(consumer);
        long expiry = NOW.getEpochSecond() + 360;
        redis.hset(slotKey("q1"), Map.of("rg", "rg_default", "acct", "alice", "rgEngine", "trino", "tenant", "public", "engine", "trino"));
        redis.zadd(rgSetKey("rg_default", "trino"), expiry, "q1");
        redis.zadd(accountSetKey("rg_default", "trino", "alice"), expiry, "q1");
        redis.zadd(rgSetKey("rg_default", "trino"), expiry, "q1-stay");

        redis.hset(slotKey("q2"), Map.of("rg", "rg_default", "acct", "alice", "rgEngine", "db"));
        redis.zadd(rgSetKey("rg_default", "db"), expiry, "q2");
        redis.zadd(accountSetKey("rg_default", "db", "alice"), expiry, "q2");

        redis.hset(slotKey("q3"), Map.of("rg", "rg_default", "acct", "alice", "rgEngine", "spark", "pool", "pool-a", "tenant", "public", "engine", "spark"));
        redis.zadd(rgSetKey("rg_default", "spark"), expiry, "q3");
        redis.zadd(accountSetKey("rg_default", "spark", "alice"), expiry, "q3");
        redis.zadd(poolSetKey("pool-a"), expiry, "q3");

        add(consumer, 0, trino("q1", "1.500000000", END));
        add(consumer, 1, adapter("q2", "MYSQL", "FINISHED", 0, 4, END));
        add(consumer, 2, adapter("q3", "SPARK", "FINISHED", 0, 2_000, END));

        assertTrue(loop.pollOnce());

        assertEquals(3, committed(consumer));
        assertNull(redis.zscore(rgSetKey("rg_default", "trino"), "q1"));
        assertNull(redis.zscore(accountSetKey("rg_default", "trino", "alice"), "q1"));
        assertEquals((double) expiry, redis.zscore(rgSetKey("rg_default", "trino"), "q1-stay"));
        assertNull(redis.zscore(rgSetKey("rg_default", "db"), "q2"));
        assertNull(redis.zscore(accountSetKey("rg_default", "db", "alice"), "q2"));
        assertNull(redis.zscore(rgSetKey("rg_default", "spark"), "q3"));
        assertNull(redis.zscore(accountSetKey("rg_default", "spark", "alice"), "q3"));
        assertNull(redis.zscore(poolSetKey("pool-a"), "q3"));
        assertEquals(3L, metrics.slotsReleased.labelValues(MeterMetrics.METER_FALLBACK).getLongValue());
    }

    @Test
    void offsetsWaitForReplicationOfTheCurrentAttemptEvenOnReplay()
    {
        String query = "q-ack";
        String tombstone = UsageStore.tombstoneKey(query);
        AtomicReference<OperationExecutorState> claimConnection = new AtomicReference<>();
        AtomicReference<Slice> ack = new AtomicReference<>(Response.integer(0));
        commandHandler.set((state, command, params) -> {
            if ((command.equalsIgnoreCase("EVAL") || command.equalsIgnoreCase("EVALSHA")) && params.contains(Slice.create(tombstone))) {
                claimConnection.set(state);
            }
            if (command.equalsIgnoreCase("WAIT")) {
                if (!claimConnection.compareAndSet(state, null) || !params.equals(List.of(Slice.create("1"), Slice.create("1000")))) {
                    return Response.error("ERR expected WAIT on this attempt's tombstone-writing connection");
                }
                return ack.get();
            }
            return MockExecutor.proceed(state, command, params);
        });
        try (var provider = new PooledConnectionProvider(new HostAndPort(server.getHost(), server.getBindPort()))) {
            var consumer = new MockConsumer<String, String>(OffsetResetStrategy.EARLIEST);
            MeterLoop loop = loop(consumer, new UsageStore(redis, provider));
            String event = trino(query, "1.500000000", END);
            for (Slice unavailable : List.of(Response.integer(0), Response.error("NOPERM WAIT denied"))) {
                ack.set(unavailable);
                add(consumer, 0, event);
                assertFalse(loop.pollOnce());
                assertEquals(-1, committed(consumer));
                assertEquals(0, consumer.position(TP));
                // Drop just the tombstone so the next attempt must write it again even though the usage mark exists.
                assertEquals(1L, redis.del(tombstone));
                assertEquals("1500", redis.get(rgUsageKey("rg_default", "cpu", TODAY)));
            }
            ack.set(Response.integer(1));
            add(consumer, 0, event);
            assertTrue(loop.pollOnce());
            assertEquals(1, committed(consumer));
            assertTrue(redis.exists(tombstone));
            assertEquals("1500", redis.hget(UsageStore.accountUsageKey("rg_default", "cpu", TODAY), "alice"));
            assertEquals("1500", redis.get(rgUsageKey("rg_default", "cpu", TODAY)));
            assertEquals(2, metrics.redisRetries.getLongValue());
            assertEquals(1, processed(MeterEvent.CPU, MeterMetrics.DUPLICATE));
        }
    }

    // Nothing after a Redis failure is committed; the retry charges every query exactly once.
    @Test
    void redisOutageRewindsAndLosesNothing()
    {
        MockConsumer<String, String> consumer = new MockConsumer<>(OffsetResetStrategy.EARLIEST);
        MeterLoop loop = loop(consumer);
        String q2 = """
                {"recordType":"COMPLETED","queryId":"q2","account":"alice","resourceGroup":"rg_default","sparkPool":"pool-a",\
                "engine":"SPARK","state":"FINISHED","usageMs":2000,"endTime":"%s"}""".formatted(END);
        redis.zadd(poolSetKey("pool-a"), NOW.getEpochSecond() + 360, "q2");
        add(consumer, 0, trino("q1", "1.000000000", END));
        add(consumer, 1, q2);
        add(consumer, 2, trino("q3", "3.000000000", END));

        // Redis drops the connection after q2's usage was added, while its pool is being freed.
        outage.set(command -> command.startsWith("zrem uqp:conc:pool_z:"));
        assertFalse(loop.pollOnce());

        assertEquals(1, committed(consumer));
        assertEquals(1, consumer.position(TP));
        assertEquals(1, metrics.redisRetries.getLongValue());
        assertEquals(5.0, metrics.lagSeconds());
        assertEquals("1000", redis.get(rgUsageKey("rg_default", "cpu", TODAY)));

        // Redis is back; Kafka delivers the rewound records again.
        outage.set(command -> false);
        add(consumer, 1, q2);
        add(consumer, 2, trino("q3", "3.000000000", END));
        assertTrue(loop.pollOnce());

        assertEquals(3, committed(consumer));
        assertEquals("4000", redis.get(rgUsageKey("rg_default", "cpu", TODAY)));
        assertEquals("2000", redis.get(rgUsageKey("rg_default", "spark", TODAY)));
        assertEquals(1, processed(MeterEvent.SPARK, MeterMetrics.DUPLICATE));
        assertNull(redis.zscore(poolSetKey("pool-a"), "q2"));

        assertTrue(loop.pollOnce());
        assertEquals(0.0, metrics.lagSeconds());
    }

    // The record keeps its identity until both the cross-slot cleanup and the usage script succeed.
    @Test
    void aMeteringFailureRetainsTheSlotUntilKafkaRetries()
    {
        MockConsumer<String, String> consumer = new MockConsumer<>(OffsetResetStrategy.EARLIEST);
        MeterLoop loop = loop(consumer);
        String q2 = """
                {"recordType":"COMPLETED","queryId":"q2","account":"alice","resourceGroup":"rg_default","sparkPool":"pool-a",\
                "engine":"SPARK","state":"FINISHED","usageMs":2000,"endTime":"%s"}""".formatted(END);
        long expiry = NOW.getEpochSecond() + 360;
        redis.hset(slotKey("q2"), Map.of("rg", "rg_default", "acct", "alice", "pool", "pool-a", "tenant", "bi", "engine", "spark"));
        redis.zadd(poolSetKey("pool-a"), expiry, "q2");
        redis.zadd(tenantSetKey("bi", "spark"), expiry, "q2");
        add(consumer, 0, q2);

        // Redis drops the connection when the usage is about to be added.
        outage.set(command -> command.contains("uqp:metered:"));
        assertFalse(loop.pollOnce());

        assertEquals(-1, committed(consumer));
        assertEquals("1", redis.hget(slotKey("q2"), "releasing"));
        assertNull(redis.zscore(tenantSetKey("bi", "spark"), "q2"));
        assertNull(redis.zscore(poolSetKey("pool-a"), "q2"));
        assertFalse(redis.exists(rgUsageKey("rg_default", "spark", TODAY)));

        outage.set(command -> false);
        add(consumer, 0, q2);
        assertTrue(loop.pollOnce());

        assertEquals(1, committed(consumer));
        assertFalse(redis.exists(slotKey("q2")));
        assertEquals("2000", redis.get(rgUsageKey("rg_default", "spark", TODAY)));
        assertEquals(1, processed(MeterEvent.SPARK, MeterMetrics.OK));
    }

    @Test
    void badRecordsAreCountedAndDoNotBlockTheRest()
    {
        MockConsumer<String, String> consumer = new MockConsumer<>(OffsetResetStrategy.EARLIEST);
        MeterLoop loop = loop(consumer);
        redis.hset(rgUsageKey("rg_broken", "cpu", TODAY), "oops", "1");
        add(consumer, 0, "not json");
        add(consumer, 1, trino("q1", "1.0", "[\"uqp.rg=rg_broken\",\"uqp.wl=ADHOC\"]", "FINISHED", END));
        add(consumer, 2, trino("q2", "2.0", END));

        assertTrue(loop.pollOnce());

        assertEquals(3, committed(consumer));
        assertEquals(1, processed(MeterEvent.NONE, MeterMetrics.PARSE_ERROR));
        assertEquals(1, processed(MeterEvent.CPU, MeterMetrics.REDIS_ERROR));
        assertEquals(1, processed(MeterEvent.CPU, MeterMetrics.OK));
        assertEquals(0, metrics.redisRetries.getLongValue());
    }

    // Website records are skipped before any Redis call.
    @Test
    void websiteRecordsNeverReachRedis()
    {
        MockConsumer<String, String> consumer = new MockConsumer<>(OffsetResetStrategy.EARLIEST);
        MeterLoop loop = loop(consumer);
        add(consumer, 0, trino("q1", "120.000000000", WEBSITE_TAGS, "FINISHED", END));
        add(consumer, 1, adapter("q2", "SPARK", "FINISHED", 0, 60_000, END).replace("\"usage\":\"analytic\"", "\"usage\":\"serving\""));

        assertTrue(loop.pollOnce());

        assertEquals(2, committed(consumer));
        assertEquals(1, processed(MeterEvent.CPU, MeterMetrics.SKIPPED));
        assertEquals(1, processed(MeterEvent.SPARK, MeterMetrics.SKIPPED));
        assertTrue(redis.keys("*").isEmpty());
    }

    // Records whose day has left the quota window are skipped, not charged to today.
    @Test
    void recordsOlderThanTheWindowAreSkipped()
    {
        MockConsumer<String, String> consumer = new MockConsumer<>(OffsetResetStrategy.EARLIEST);
        MeterLoop loop = loop(consumer);
        add(consumer, 0, trino("q1", "50.0", "2026-11-22T00:00:00Z"));

        assertTrue(loop.pollOnce());

        assertEquals(1, processed(MeterEvent.CPU, MeterMetrics.STALE));
        assertTrue(redis.keys("*").isEmpty());
    }

    @Test
    void readinessNeedsAFreshCoordinatorReplyAndRedisEvenOnStandby()
            throws Exception
    {
        AtomicBoolean joined = new AtomicBoolean();
        AtomicReference<KafkaException> offsetFailure = new AtomicReference<>();
        var consumer = new MockConsumer<String, String>(OffsetResetStrategy.EARLIEST)
        {
            @Override
            public ConsumerGroupMetadata groupMetadata()
            {
                return joined.get() ? new ConsumerGroupMetadata("group", 1, "member", Optional.empty()) : new ConsumerGroupMetadata("group");
            }

            @Override
            public Map<TopicPartition, OffsetAndMetadata> committed(Set<TopicPartition> partitions, Duration timeout)
            {
                assertEquals(Set.of(TP), partitions);
                assertEquals(Duration.ofSeconds(2), timeout);
                if (offsetFailure.get() != null) {
                    throw offsetFailure.get();
                }
                return java.util.Collections.singletonMap(TP, null);
            }
        };
        consumer.subscribe(List.of(TOPIC));
        MeterLoop loop = new MeterLoop(consumer, new UsageStore(redis), metrics, ZoneOffset.UTC, clock);
        HttpServer http = UsageMeterApp.startHttp(0, loop, metrics);
        try {
            assertEquals(503, get(http, "/readyz").statusCode());
            loop.checkReadiness(Set.of(TP));
            assertFalse(loop.readiness().kafkaReady());
            assertTrue(loop.readiness().redisReady());
            assertTrue(consumer.assignment().isEmpty());
            joined.set(true);
            loop.checkReadiness(Set.of(TP));
            assertFalse(loop.readiness().ready(), "rate-limited until the next check");
            clock.advance(Duration.ofMillis(MeterLoop.READINESS_INTERVAL_MS));
            loop.checkReadiness(Set.of(TP));
            assertEquals(200, get(http, "/readyz").statusCode());

            clock.advance(Duration.ofMillis(MeterLoop.READINESS_INTERVAL_MS));
            offsetFailure.set(new TimeoutException("probe details must stay private"));
            loop.checkReadiness(Set.of(TP));
            HttpResponse<String> failure = get(http, "/readyz");
            assertEquals(503, failure.statusCode());
            assertEquals("{\"ready\":false,\"kafkaReady\":false,\"redisReady\":true}", failure.body());
            assertEquals(200, get(http, "/livez").statusCode());

            clock.advance(Duration.ofMillis(MeterLoop.READINESS_INTERVAL_MS));
            offsetFailure.set(null);
            outage.set(command -> command.startsWith("ping"));
            loop.checkReadiness(Set.of(TP));
            assertTrue(loop.readiness().kafkaReady());
            assertFalse(loop.readiness().redisReady());
            outage.set(command -> false);
            clock.advance(Duration.ofMillis(MeterLoop.READINESS_INTERVAL_MS));
            loop.checkReadiness(Set.of(TP));
            assertTrue(loop.readiness().ready());

            clock.advance(Duration.ofMillis(MeterLoop.READINESS_MAX_AGE_MS + 1));
            assertTrue(loop.pollOnce());
            assertTrue(loop.live());
            assertFalse(loop.readiness().ready(), "HTTP cannot serve an expired positive result");
            offsetFailure.set(new WakeupException());
            assertThrows(WakeupException.class, () -> loop.checkReadiness(Set.of(TP)));
        }
        finally {
            loop.stop();
            http.stop(0);
            consumer.close();
        }
    }

    // /livez turns red when polling stops or the loop has died.
    @Test
    void livenessFollowsPolling()
            throws Exception
    {
        MockConsumer<String, String> consumer = new MockConsumer<>(OffsetResetStrategy.EARLIEST);
        MeterLoop loop = loop(consumer);
        HttpServer http = UsageMeterApp.startHttp(0, loop, metrics);
        try {
            assertTrue(loop.pollOnce());
            HttpResponse<String> up = get(http, "/livez");
            assertEquals(200, up.statusCode());
            assertEquals("application/json", up.headers().firstValue("Content-Type").orElseThrow());
            assertEquals("{\"status\":\"ok\",\"lastPollAgeSeconds\":0.0,\"lagSeconds\":0.0}", up.body());

            clock.advance(Duration.ofMillis(MeterLoop.MAX_POLL_GAP_MS + 1));
            assertFalse(loop.live());
            HttpResponse<String> down = get(http, "/livez");
            assertEquals(503, down.statusCode());
            assertEquals("{\"status\":\"down\",\"lastPollAgeSeconds\":120.001,\"lagSeconds\":0.0}", down.body());

            assertTrue(loop.pollOnce());
            assertTrue(loop.live());
            loop.markDead();
            assertEquals(503, get(http, "/livez").statusCode());
        }
        finally {
            http.stop(0);
        }
    }

    // /metrics keeps every name, label, type and help text, so the scrape configuration stays as it is.
    @Test
    void metricsAreScrapedFromTheCounters()
            throws Exception
    {
        MockConsumer<String, String> consumer = new MockConsumer<>(OffsetResetStrategy.EARLIEST);
        MeterLoop loop = loop(consumer);
        HttpServer http = UsageMeterApp.startHttp(0, loop, metrics);
        try {
            HttpResponse<String> first = get(http, "/metrics");
            assertEquals(200, first.statusCode());
            assertEquals("text/plain; version=0.0.4; charset=utf-8", first.headers().firstValue("Content-Type").orElseThrow());
            for (String line : List.of(
                    "# HELP uqp_usage_meter_processed_total Completion records handled, by meter and result.",
                    "# TYPE uqp_usage_meter_processed_total counter",
                    "# HELP uqp_usage_meter_redis_retries_total Times a batch was rewound because Redis was unavailable.",
                    "# TYPE uqp_usage_meter_redis_retries_total counter",
                    "# HELP uqp_usage_meter_lag_seconds Age in seconds of the last completion record observed by this consumer. Zero before the first record or after an empty poll.",
                    "# TYPE uqp_usage_meter_lag_seconds gauge",
                    "# HELP uqp_slot_released_total Concurrency slots released, by trigger.",
                    "# TYPE uqp_slot_released_total counter")) {
                assertTrue(first.body().lines().anyMatch(line::equals), line);
            }
            // Every series is there from the start, at 0.
            Map<String, Double> start = samples(first.body());
            for (String meter : List.of(MeterEvent.CPU, MeterEvent.SPARK, MeterEvent.NONE)) {
                for (String result : List.of(MeterMetrics.OK, MeterMetrics.DUPLICATE, MeterMetrics.SKIPPED, MeterMetrics.STALE,
                        MeterMetrics.PARSE_ERROR, MeterMetrics.REDIS_ERROR)) {
                    assertEquals(0.0, start.get(processedSeries(meter, result)), meter + "/" + result);
                }
            }
            assertEquals(0.0, start.get("uqp_slot_released_total{trigger=\"meter_fallback\"}"));
            assertEquals(0.0, start.get("uqp_usage_meter_redis_retries_total"));
            assertEquals(0.0, start.get("uqp_usage_meter_lag_seconds"));
            assertEquals(21, start.size(), first.body());
            assertTrue(first.body().lines().anyMatch(line -> line.startsWith("jvm_memory_used_bytes{")), first.body());

            // q1 is charged, q2 also frees the slot the gateway still held, one record is bad, and Redis drops q3.
            redis.hset(slotKey("q2"), Map.of("rg", "rg_default", "acct", "alice", "pool", "", "tenant", "public", "engine", "trino"));
            add(consumer, 0, trino("q1", "1.0", END));
            add(consumer, 1, trino("q2", "2.0", END));
            add(consumer, 2, "not json");
            add(consumer, 3, trino("q3", "3.0", END));
            outage.set(command -> command.contains("{q3}"));
            assertFalse(loop.pollOnce());

            Map<String, Double> after = samples(get(http, "/metrics").body());
            assertEquals(2.0, after.get(processedSeries(MeterEvent.CPU, MeterMetrics.OK)));
            assertEquals(1.0, after.get(processedSeries(MeterEvent.NONE, MeterMetrics.PARSE_ERROR)));
            assertEquals(1.0, after.get("uqp_slot_released_total{trigger=\"meter_fallback\"}"));
            assertEquals(1.0, after.get("uqp_usage_meter_redis_retries_total"));
            // Read at scrape time: q3 has waited 5 s since it was produced.
            assertEquals(5.0, after.get("uqp_usage_meter_lag_seconds"));

            // A Prometheus server that asks for OpenMetrics gets the same series names.
            HttpResponse<String> open = get(http, "/metrics", "Accept", "application/openmetrics-text;version=1.0.0,text/plain;version=0.0.4;q=0.5");
            assertTrue(open.headers().firstValue("Content-Type").orElseThrow().startsWith("application/openmetrics-text"));
            assertEquals(after, samples(open.body()));
        }
        finally {
            http.stop(0);
        }
    }

    private static String processedSeries(String meter, String result)
    {
        return "uqp_usage_meter_processed_total{meter=\"" + meter + "\",result=\"" + result + "\"}";
    }

    // The meter's own samples, series -> value.
    private static Map<String, Double> samples(String body)
    {
        return body.lines()
                .filter(line -> line.startsWith("uqp_"))
                .collect(Collectors.toMap(
                        line -> line.substring(0, line.lastIndexOf(' ')),
                        line -> Double.parseDouble(line.substring(line.lastIndexOf(' ') + 1))));
    }

    private static HttpResponse<String> get(HttpServer http, String path, String... headers)
            throws Exception
    {
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + http.getAddress().getPort() + path));
            if (headers.length > 0) {
                request.headers(headers);
            }
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    // Offsets move only through the loop's commit of applied records, never by auto-commit.
    @Test
    void offsetsAreNeverAutoCommitted()
            throws IOException
    {
        Properties p = UsageMeterApp.consumerProperties("uqp-kafka:9092", "uqp-usage-meter", "");
        assertEquals("false", p.get(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG));
        assertEquals("earliest", p.get(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG));
        assertEquals("uqp-usage-meter", p.get(ConsumerConfig.GROUP_ID_CONFIG));
    }

    @Test
    void loadsAuthenticationAndKeepsTheMeterGroupAndOffsets(@TempDir Path directory)
            throws IOException
    {
        Path file = Files.writeString(directory.resolve("kafka.properties"), """
                security.protocol=SASL_PLAINTEXT
                sasl.mechanism=SCRAM-SHA-512
                group.id=other
                enable.auto.commit=true
                value.deserializer=unused
                """);
        Properties config = UsageMeterApp.consumerProperties("broker:9092", "meter", file.toString());
        assertEquals("SASL_PLAINTEXT", config.getProperty("security.protocol"));
        assertEquals("SCRAM-SHA-512", config.getProperty("sasl.mechanism"));
        assertEquals("meter", config.getProperty("group.id"));
        assertEquals("false", config.getProperty("enable.auto.commit"));
        assertEquals("org.apache.kafka.common.serialization.StringDeserializer", config.getProperty("value.deserializer"));
        assertThrows(IOException.class, () -> UsageMeterApp.consumerProperties("broker:9092", "meter", directory.resolve("missing").toString()));
    }

    @Test
    void aFailedCommitIsNotFatal()
    {
        AtomicBoolean failNext = new AtomicBoolean(true);
        List<Duration> timeouts = new ArrayList<>();
        MockConsumer<String, String> consumer = new MockConsumer<>(OffsetResetStrategy.EARLIEST)
        {
            @Override
            public synchronized void commitSync(Map<TopicPartition, OffsetAndMetadata> offsets, Duration timeout)
            {
                timeouts.add(timeout);
                if (failNext.getAndSet(false)) {
                    throw new CommitFailedException();
                }
                super.commitSync(offsets, timeout);
            }
        };
        MeterLoop loop = loop(consumer);
        add(consumer, 0, trino("q1", "1.0", END));

        assertTrue(loop.pollOnce());
        assertEquals(List.of(Duration.ofSeconds(10)), timeouts);
        assertEquals(-1, committed(consumer));
        assertEquals("1000", redis.get(rgUsageKey("rg_default", "cpu", TODAY)));
    }

    @Test
    void stopMidBatchRewindsUnappliedAndRetriesCommitAfterWakeup()
    {
        List<Duration> commitTimeouts = new ArrayList<>();
        AtomicBoolean firstCommitThrowsWakeup = new AtomicBoolean(true);
        MockConsumer<String, String> consumer = new MockConsumer<>(OffsetResetStrategy.EARLIEST)
        {
            @Override
            public synchronized void commitSync(Map<TopicPartition, OffsetAndMetadata> offsets, Duration timeout)
            {
                commitTimeouts.add(timeout);
                if (firstCommitThrowsWakeup.getAndSet(false)) {
                    throw new WakeupException();
                }
                super.commitSync(offsets, timeout);
            }
        };
        MeterLoop loop = loop(consumer);
        add(consumer, 0, trino("q1", "1.0", END));
        add(consumer, 1, trino("q2", "2.0", END));

        commandHandler.set((state, command, params) -> {
            Slice result = MockExecutor.proceed(state, command, params);
            if ((command.equalsIgnoreCase("EVAL") || command.equalsIgnoreCase("EVALSHA"))
                    && params.stream().anyMatch(slice -> slice.toString().contains("{q1}"))) {
                loop.stop();
            }
            return result;
        });

        assertTrue(loop.pollOnce());
        assertEquals(1, committed(consumer));
        assertEquals(1, consumer.position(TP));
        assertEquals("1000", redis.get(rgUsageKey("rg_default", "cpu", TODAY)));
        assertEquals(List.of(Duration.ofSeconds(10), Duration.ofSeconds(5)), commitTimeouts);
    }

    @Test
    void unexpectedWakeupDuringCommitWhileRunningPropagates()
    {
        MockConsumer<String, String> consumer = new MockConsumer<>(OffsetResetStrategy.EARLIEST)
        {
            @Override
            public synchronized void commitSync(Map<TopicPartition, OffsetAndMetadata> offsets, Duration timeout)
            {
                throw new WakeupException();
            }
        };
        MeterLoop loop = loop(consumer);
        add(consumer, 0, trino("q1", "1.0", END));

        assertThrows(WakeupException.class, loop::pollOnce);
    }

    @Test
    void closeConsumerRetriesOnceAfterWakeupException()
    {
        List<Duration> closeTimeouts = new ArrayList<>();
        AtomicInteger closeAttempts = new AtomicInteger();
        MockConsumer<String, String> consumer = new MockConsumer<>(OffsetResetStrategy.EARLIEST)
        {
            @Override
            public synchronized void close(Duration timeout)
            {
                closeTimeouts.add(timeout);
                if (closeAttempts.incrementAndGet() == 1) {
                    throw new WakeupException();
                }
                super.close(timeout);
            }
        };

        UsageMeterApp.closeConsumer(consumer);

        assertEquals(2, closeAttempts.get());
        assertEquals(List.of(Duration.ofSeconds(5), Duration.ofSeconds(5)), closeTimeouts);
        assertTrue(consumer.closed());
    }

    @Test
    void emptyPollWithoutAssignmentDoesNotMaskLag()
    {
        MockConsumer<String, String> consumer = new MockConsumer<>(OffsetResetStrategy.EARLIEST);
        MeterLoop loop = loop(consumer);
        add(consumer, 0, trino("q1", "1.0", END));
        outage.set(command -> command.contains("{q1}"));

        assertFalse(loop.pollOnce());
        assertEquals(5.0, metrics.lagSeconds());

        // Partition revoked / unassigned: an empty poll must not clear observed lag to 0.
        outage.set(command -> false);
        consumer.rebalance(List.of());
        assertTrue(consumer.assignment().isEmpty());
        assertTrue(loop.pollOnce());
        assertEquals(5.0, metrics.lagSeconds());

        // Once reassigned and caught up, an empty poll clears the lag gauge.
        consumer.rebalance(List.of(TP));
        consumer.updateBeginningOffsets(Map.of(TP, 0L));
        assertTrue(loop.pollOnce());
        assertEquals(0.0, metrics.lagSeconds());
    }

    @Test
    void stopEndsTheLoopAndOtherErrorsEscape()
            throws Exception
    {
        MockConsumer<String, String> consumer = new MockConsumer<>(OffsetResetStrategy.EARLIEST);
        MeterLoop loop = loop(consumer);
        Thread t = Thread.ofVirtual().start(() -> loop.run(List.of(TOPIC)));
        loop.stop();
        t.join(5_000);
        assertFalse(t.isAlive());

        MockConsumer<String, String> broken = new MockConsumer<>(OffsetResetStrategy.EARLIEST);
        MeterLoop dying = loop(broken);
        broken.setPollException(new KafkaException("fatal"));
        assertThrows(KafkaException.class, () -> dying.run(List.of(TOPIC)));
    }
}
