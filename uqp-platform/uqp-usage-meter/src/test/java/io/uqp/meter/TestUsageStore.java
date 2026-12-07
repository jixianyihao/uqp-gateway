package io.uqp.meter;

import com.github.fppt.jedismock.RedisServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import redis.clients.jedis.JedisPooled;
import redis.clients.jedis.Protocol;
import redis.clients.jedis.exceptions.JedisBusyException;
import redis.clients.jedis.exceptions.JedisConnectionException;
import redis.clients.jedis.exceptions.JedisDataException;
import redis.clients.jedis.exceptions.JedisException;
import redis.clients.jedis.util.JedisClusterCRC16;

import java.io.IOException;
import java.net.URI;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.UUID;

import static io.uqp.meter.UsageStore.accountSetKey;
import static io.uqp.meter.UsageStore.accountUsageKey;
import static io.uqp.meter.UsageStore.expireAt;
import static io.uqp.meter.UsageStore.meteredKey;
import static io.uqp.meter.UsageStore.poolSetKey;
import static io.uqp.meter.UsageStore.releaseSets;
import static io.uqp.meter.UsageStore.rgSetKey;
import static io.uqp.meter.UsageStore.rgUsageKey;
import static io.uqp.meter.UsageStore.slotKey;
import static io.uqp.meter.UsageStore.tenantSetKey;
import static io.uqp.meter.UsageStore.tombstoneKey;
import static io.uqp.meter.UsageStore.usageDay;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TestUsageStore
{
    private static final ZoneOffset CST = ZoneOffset.ofHours(8);
    /** 09:00 on 2026-12-02 in +08:00. */
    private static final Instant NOW = Instant.parse("2026-12-02T01:00:00Z");
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 2);
    private static final long SLOT_EXPIRY = NOW.getEpochSecond() + 360;

    private RedisServer server;
    private JedisPooled redis;
    private UsageStore store;

    @BeforeEach
    void start()
            throws IOException
    {
        server = RedisServer.newRedisServer().setClock(new Fixtures.MutableClock(NOW)).start();
        redis = new JedisPooled(server.getHost(), server.getBindPort());
        store = new UsageStore(redis);
    }

    @AfterEach
    void stop()
            throws IOException
    {
        redis.close();
        server.stop();
    }

    private UsageStore.Result apply(MeterEvent e)
    {
        LocalDate day = usageDay(e.endTime(), NOW, CST);
        return store.apply(e, day, expireAt(day, CST));
    }

    private static MeterEvent cpu(String queryId, long ms, Instant end)
    {
        return new MeterEvent(queryId, MeterEvent.CPU, "rg_default", "alice", "", ms, end);
    }

    // Seeds what the gateway's bind leaves behind for a running query, as written before per-engine keys.
    private void bindLikeTheGateway(String queryId, String rg, String account, String pool)
    {
        redis.hset(slotKey(queryId), Map.of("rg", rg, "acct", account, "pool", pool));
        redis.zadd(rgSetKey(rg), SLOT_EXPIRY, queryId);
        redis.zadd(accountSetKey(rg, account), SLOT_EXPIRY, queryId);
        if (!pool.isEmpty()) {
            redis.zadd(poolSetKey(pool), SLOT_EXPIRY, queryId);
        }
    }

    // Seeds what the per-engine gateway bind writes for a running query.
    private void bindPerEngine(String queryId, String rg, String rgEngine, String account, String pool)
    {
        redis.hset(slotKey(queryId), Map.of("rg", rg, "acct", account, "pool", pool, "rgEngine", rgEngine));
        redis.zadd(rgSetKey(rg, rgEngine), SLOT_EXPIRY, queryId);
        redis.zadd(accountSetKey(rg, rgEngine, account), SLOT_EXPIRY, queryId);
        if (!pool.isEmpty()) {
            redis.zadd(poolSetKey(pool), SLOT_EXPIRY, queryId);
        }
    }

    // Same, with the tenant and the engine whose quota the query counts against (trino or spark).
    private void bindPerEngine(String queryId, String rg, String rgEngine, String account, String tenant, String engine, String pool)
    {
        bindPerEngine(queryId, rg, rgEngine, account, pool);
        redis.hset(slotKey(queryId), Map.of("tenant", tenant, "engine", engine));
        redis.zadd(tenantSetKey(tenant, engine), SLOT_EXPIRY, queryId);
    }

    // a query that ended at 23:59:59 yesterday (+08:00) counts yesterday, though it is processed today.
    @Test
    void cpuIsChargedToTheDayTheQueryEnded()
    {
        MeterEvent e = cpu("q1", 1732, Instant.parse("2026-12-01T15:59:59Z"));
        assertEquals(UsageStore.Status.METERED, apply(e).status());

        LocalDate yesterday = TODAY.minusDays(1);
        assertEquals("1732", redis.get(rgUsageKey("rg_default", "cpu", yesterday)));
        assertEquals("1732", redis.hget(accountUsageKey("rg_default", "cpu", yesterday), "alice"));
        assertFalse(redis.exists(rgUsageKey("rg_default", "cpu", TODAY)));

        // Day bucket and dedupe mark both live until the start of 2026-12-10 (+08:00).
        long ttl = Instant.parse("2026-12-09T16:00:00Z").getEpochSecond() - NOW.getEpochSecond();
        assertEquals(ttl, redis.ttl(rgUsageKey("rg_default", "cpu", yesterday)));
        assertEquals(ttl, redis.ttl(accountUsageKey("rg_default", "cpu", yesterday)));
        assertEquals(ttl, redis.ttl(meteredKey("rg_default", "q1")));
    }

    @Test
    void completionReleasesOnlyItsDedicatedSlotAndCanBeReplayed()
    {
        verifyDedicatedRelease(redis, NOW);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "UQP_TEST_METER_REDIS_URI", matches = ".+")
    void dedicatedReleaseOnRealRedis()
    {
        try (JedisPooled real = new JedisPooled(URI.create(System.getenv("UQP_TEST_METER_REDIS_URI")))) {
            verifyDedicatedRelease(real, Instant.now());
        }
    }

    private static void verifyDedicatedRelease(JedisPooled client, Instant now)
    {
        String tenant = "quota-proof-" + UUID.randomUUID();
        String qid = tenant + "-query";
        String shared = tenantSetKey(tenant, "spark");
        String extra = UsageStore.tenantExtraSetKey(tenant, "spark");
        String account = UsageStore.tenantExtraAccountKey(tenant, "spark", "alice");
        long lease = now.getEpochSecond() + 360;
        LocalDate day = LocalDate.ofInstant(now, CST);
        long expiry = expireAt(day, CST);
        MeterEvent event = new MeterEvent(qid, MeterEvent.SPARK, tenant, "alice", "", 7, now);
        UsageStore store = new UsageStore(client);
        client.hset(slotKey(qid), Map.of("rg", tenant, "acct", "alice", "tenant", tenant, "engine", "spark", "tenantExtra", "1"));
        client.zadd(shared, lease, "ordinary");
        client.zadd(extra, lease, qid);
        client.zadd(extra, lease, "another");
        client.zadd(account, lease, qid);
        try {
            assertEquals(new UsageStore.Result(UsageStore.Status.METERED, true), store.apply(event, day, expiry));
            assertEquals(new UsageStore.Result(UsageStore.Status.DUPLICATE, false), store.apply(event, day, expiry));
            assertEquals(List.of("ordinary"), client.zrange(shared, 0, -1));
            assertEquals(List.of("another"), client.zrange(extra, 0, -1));
            assertFalse(client.exists(account));
            assertEquals("7", client.get(rgUsageKey(tenant, "spark", day)));
        }
        finally {
            for (String key : List.of(shared, extra, account, slotKey(qid), tombstoneKey(qid),
                    meteredKey(tenant, qid), rgUsageKey(tenant, "spark", day), accountUsageKey(tenant, "spark", day))) {
                client.del(key);
            }
        }
    }

    @Test
    void aReplayedRecordIsChargedOnce()
    {
        MeterEvent e = cpu("q1", 1732, NOW);
        assertEquals(UsageStore.Status.METERED, apply(e).status());
        assertEquals(UsageStore.Status.DUPLICATE, apply(e).status());
        assertEquals(UsageStore.Status.METERED, apply(cpu("q2", 268, NOW)).status());
        assertEquals("2000", redis.get(rgUsageKey("rg_default", "cpu", TODAY)));
        assertEquals("2000", redis.hget(accountUsageKey("rg_default", "cpu", TODAY), "alice"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"001", "-0", "-9223372036854775809", "9223372036854775807", "9223372036854775808"})
    void invalidOrOverflowingAccountLeavesBothTotalsAndDedupeUntouched(String badTotal)
    {
        MeterEvent event = cpu("q1", 1, NOW);
        String group = rgUsageKey("rg_default", "cpu", TODAY);
        String accounts = accountUsageKey("rg_default", "cpu", TODAY);
        redis.set(group, "9007199254740993");
        redis.hset(accounts, "alice", badTotal);

        assertFalse(UsageStore.isRetryable(assertThrows(JedisDataException.class, () -> apply(event))));
        assertEquals("9007199254740993", redis.get(group));
        assertEquals(badTotal, redis.hget(accounts, "alice"));
        assertFalse(redis.exists(meteredKey("rg_default", "q1")));

        redis.hset(accounts, "alice", "9223372036854775806");
        assertEquals(UsageStore.Status.METERED, apply(event).status());
        assertEquals(UsageStore.Status.DUPLICATE, apply(event).status());
        assertEquals("9007199254740994", redis.get(group));
        assertEquals("9223372036854775807", redis.hget(accounts, "alice"));
    }

    @Test
    void wrongAccountTypeOrGroupOverflowDoesNotCreateTheOtherBucket()
    {
        MeterEvent event = cpu("q1", 1, NOW);
        String group = rgUsageKey("rg_default", "cpu", TODAY);
        String accounts = accountUsageKey("rg_default", "cpu", TODAY);
        String mark = meteredKey("rg_default", "q1");
        redis.set(accounts, "wrong type");
        assertFalse(UsageStore.isRetryable(assertThrows(JedisDataException.class, () -> apply(event))));
        assertFalse(redis.exists(group));
        assertFalse(redis.exists(mark));

        redis.del(accounts);
        redis.set(group, Long.toString(Long.MAX_VALUE));
        assertFalse(UsageStore.isRetryable(assertThrows(JedisDataException.class, () -> apply(event))));
        assertFalse(redis.exists(accounts));
        assertFalse(redis.exists(mark));
        assertEquals(Long.toString(Long.MAX_VALUE), redis.get(group));
    }

    // release exactly what the gateway holds: slot record, group, account and the real Spark pool.
    @Test
    void releasesTheSlotTheGatewayHolds()
    {
        bindPerEngine("q2", "rg_default", "spark", "alice", "pool-b");
        bindPerEngine("q-other", "rg_default", "spark", "alice", "pool-b");
        redis.zadd(poolSetKey("pool-a"), SLOT_EXPIRY, "q2-not-here");

        MeterEvent spark = new MeterEvent("q2", MeterEvent.SPARK, "rg_default", "alice", "", 7_200_000, NOW);
        UsageStore.Result r = apply(spark);

        assertEquals(UsageStore.Status.METERED, r.status());
        assertTrue(r.slotReleased());
        for (String set : List.of(rgSetKey("rg_default", "spark"), accountSetKey("rg_default", "spark", "alice"), poolSetKey("pool-b"))) {
            assertNull(redis.zscore(set, "q2"), set);
            assertNotNull(redis.zscore(set, "q-other"), set);
        }
        assertNotNull(redis.zscore(poolSetKey("pool-a"), "q2-not-here"));
        assertFalse(redis.exists(slotKey("q2")));
        assertEquals("1", redis.get(tombstoneKey("q2")));
        assertEquals("7200000", redis.get(rgUsageKey("rg_default", "spark", TODAY)));
    }

    // completion before the gateway's bind leaves a tombstone, so the bind releases at once.
    @Test
    void completionBeforeBindLeavesATombstone()
    {
        UsageStore.Result r = apply(new MeterEvent("q3", MeterEvent.NONE, "rg_default", "alice", "", 0, NOW));

        assertFalse(r.slotReleased());
        assertEquals(UsageStore.Status.NOT_METERED, r.status());
        assertEquals("1", redis.get(tombstoneKey("q3")));
        long ttl = redis.ttl(tombstoneKey("q3"));
        assertTrue(ttl > 0 && ttl <= UsageStore.TOMBSTONE_TTL_SEC, "ttl " + ttl);
    }

    @Test
    void dbAdapterRecordsReleaseWithoutUsage()
    {
        bindPerEngine("q4", "rg_default", "db", "alice", "");
        UsageStore.Result r = apply(new MeterEvent("q4", MeterEvent.NONE, "rg_default", "alice", "", 0, NOW));

        assertTrue(r.slotReleased());
        assertNull(redis.zscore(rgSetKey("rg_default", "db"), "q4"));
        assertNull(redis.zscore(accountSetKey("rg_default", "db", "alice"), "q4"));
        assertTrue(redis.keys("uqp:usage:*").isEmpty());
        assertTrue(redis.keys("uqp:metered:*").isEmpty());
    }

    @Test
    void zeroUsageLeavesNoDedupeMark()
    {
        assertEquals(UsageStore.Status.NOT_METERED, apply(cpu("q5", 0, NOW)).status());
        assertTrue(redis.keys("uqp:metered:*").isEmpty());
        assertTrue(redis.keys("uqp:usage:*").isEmpty());
    }

    // The event can still free the sets it names when the gateway has already released the record.
    @Test
    void completionWithoutTheSlotRecordReleasesTheEventSets()
    {
        MeterEvent spark = new MeterEvent("q6", MeterEvent.SPARK, "rg_default", "alice", "pool-c", 1_000, NOW);
        bindPerEngine("q6", "rg_default", "spark", "alice", "pool-c");
        redis.del(slotKey("q6"));

        assertEquals(UsageStore.Status.METERED, apply(spark).status());
        assertNull(redis.zscore(rgSetKey("rg_default", "spark"), "q6"));
        assertNull(redis.zscore(accountSetKey("rg_default", "spark", "alice"), "q6"));
        assertNull(redis.zscore(poolSetKey("pool-c"), "q6"));

        assertEquals(UsageStore.Status.DUPLICATE, apply(spark).status());
        assertEquals("1000", redis.get(rgUsageKey("rg_default", "spark", TODAY)));
    }

    @ParameterizedTest
    @ValueSource(longs = {0, 10})
    void retryAfterLostReplyReleasesTheOriginalAndEventSets(long usageMs)
    {
        String qid = "q-retry";
        MeterEvent event = cpu(qid, usageMs, NOW);
        bindPerEngine(qid, "rg_vip", "spark", "bob", "bi", "spark", "pool-b");
        redis.expire(slotKey(qid), 360);
        String tenantSet = tenantSetKey("bi", "spark");
        String eventGroup = rgSetKey(event.resourceGroup(), "trino");
        String eventAccount = accountSetKey(event.resourceGroup(), "trino", event.account());
        redis.zadd(eventGroup, SLOT_EXPIRY, qid);
        redis.zadd(eventAccount, SLOT_EXPIRY, qid);

        try (JedisPooled interrupted = new JedisPooled(server.getHost(), server.getBindPort()) {
            @Override
            public long zrem(String key, String... members)
            {
                long removed = super.zrem(key, members);
                if (key.equals(tenantSet)) {
                    throw new JedisConnectionException("lost ZREM reply");
                }
                return removed;
            }
        }) {
            UsageStore firstAttempt = new UsageStore(interrupted);
            assertThrows(JedisConnectionException.class, () -> firstAttempt.apply(event, TODAY, expireAt(TODAY, CST)));
        }
        assertEquals(Map.of("rg", "rg_vip", "acct", "bob", "pool", "pool-b", "tenant", "bi", "engine", "spark", "rgEngine", "spark", "releasing", "1"),
                redis.hgetAll(slotKey(qid)));
        assertEquals(360, redis.ttl(slotKey(qid)));
        assertEquals("1", redis.get(tombstoneKey(qid)));
        assertNull(redis.zscore(tenantSet, qid));
        assertNotNull(redis.zscore(poolSetKey("pool-b"), qid));

        UsageStore.Status status = usageMs == 0 ? UsageStore.Status.NOT_METERED : UsageStore.Status.METERED;
        assertEquals(new UsageStore.Result(status, true), apply(event));
        for (String set : List.of(tenantSet, poolSetKey("pool-b"), rgSetKey("rg_vip", "spark"), accountSetKey("rg_vip", "spark", "bob"), eventGroup, eventAccount)) {
            assertNull(redis.zscore(set, qid), set);
        }
        assertFalse(redis.exists(slotKey(qid)));
        assertEquals(new UsageStore.Result(usageMs == 0 ? UsageStore.Status.NOT_METERED : UsageStore.Status.DUPLICATE, false), apply(event));
        assertEquals(usageMs == 0 ? null : "10", redis.get(rgUsageKey(event.resourceGroup(), "cpu", TODAY)));
    }

    @Test
    void onlyTheCallerThatFinishesDeletingTheRecordCountsTheRelease()
    {
        String qid = "q-race";
        MeterEvent event = new MeterEvent(qid, MeterEvent.SPARK, "rg_default", "alice", "pool-c", 42, NOW);
        bindPerEngine(qid, "rg_default", "spark", "alice", "");
        redis.zadd(poolSetKey("pool-c"), SLOT_EXPIRY, qid);
        // The old hash names no tenant or pool. Both finishers must clean the pool from the event.
        try (JedisPooled interleaved = new JedisPooled(server.getHost(), server.getBindPort()) {
            @Override
            public long zrem(String key, String... members)
            {
                assertEquals(poolSetKey("pool-c"), key);
                assertNotNull(redis.zscore(key, qid));
                assertEquals("1", redis.hget(slotKey(qid), "releasing"));
                assertEquals(new UsageStore.Result(UsageStore.Status.DUPLICATE, true), apply(event));
                return super.zrem(key, members);
            }
        }) {
            UsageStore first = new UsageStore(interleaved);
            assertEquals(new UsageStore.Result(UsageStore.Status.METERED, false), first.apply(event, TODAY, expireAt(TODAY, CST)));
        }
        assertNull(redis.zscore(poolSetKey("pool-c"), qid));
        assertFalse(redis.exists(slotKey(qid)));
        assertEquals("42", redis.hget(accountUsageKey("rg_default", "spark", TODAY), "alice"));
    }

    @Test
    void finishingASlowReleaseRefreshesTheTombstoneForLateBinds()
    {
        String qid = "q-slow";
        bindPerEngine(qid, "rg_default", "trino", "alice", "pool-c");
        try (JedisPooled delayed = new JedisPooled(server.getHost(), server.getBindPort()) {
            @Override
            public long zrem(String key, String... members)
            {
                assertEquals(poolSetKey("pool-c"), key);
                redis.del(tombstoneKey(qid)); // Simulate the 60s tombstone expiring during cross-slot cleanup.
                return super.zrem(key, members);
            }
        }) {
            assertTrue(new UsageStore(delayed).apply(cpu(qid, 0, NOW), TODAY, expireAt(TODAY, CST)).slotReleased());
        }
        assertEquals("1", redis.get(tombstoneKey(qid)));
        assertEquals((long) UsageStore.TOMBSTONE_TTL_SEC, redis.ttl(tombstoneKey(qid)));
    }

    @Test
    void theSlotRecordWinsWhenItDiffersFromTheEvent()
    {
        bindLikeTheGateway("q7", "rg_vip", "bob", "pool-x");
        UsageStore.Result r = apply(cpu("q7", 10, NOW));

        assertTrue(r.slotReleased());
        assertNull(redis.zscore(rgSetKey("rg_vip"), "q7"));
        assertNull(redis.zscore(accountSetKey("rg_vip", "bob"), "q7"));
        assertNull(redis.zscore(poolSetKey("pool-x"), "q7"));
    }

    // A Trino query leaves its tenant's Trino set and its RG's Trino set; Spark and other tenants are untouched.
    @Test
    void releasesTheTenantQuotaOfATrinoQuery()
    {
        bindPerEngine("q10", "rg_default", "trino", "alice", "bi", "trino", "");
        bindPerEngine("q10-other", "rg_default", "trino", "alice", "bi", "trino", "");
        bindPerEngine("q10-spark", "rg_default", "spark", "alice", "bi", "spark", "pool-b");
        bindPerEngine("q10-db", "rg_default", "db", "alice", "");
        bindPerEngine("q10-ops", "rg_ops", "trino", "carol", "ops", "trino", "");

        UsageStore.Result r = apply(cpu("q10", 10, NOW));

        assertTrue(r.slotReleased());
        assertNull(redis.zscore(tenantSetKey("bi", "trino"), "q10"));
        assertNotNull(redis.zscore(tenantSetKey("bi", "trino"), "q10-other"));
        assertNotNull(redis.zscore(tenantSetKey("bi", "spark"), "q10-spark"));
        assertNotNull(redis.zscore(tenantSetKey("ops", "trino"), "q10-ops"));
        assertNull(redis.zscore(rgSetKey("rg_default", "trino"), "q10"));
        assertNull(redis.zscore(accountSetKey("rg_default", "trino", "alice"), "q10"));
        assertNotNull(redis.zscore(rgSetKey("rg_default", "trino"), "q10-other"));
        assertNotNull(redis.zscore(rgSetKey("rg_default", "spark"), "q10-spark"));
        assertNotNull(redis.zscore(rgSetKey("rg_default", "db"), "q10-db"));
        assertNotNull(redis.zscore(poolSetKey("pool-b"), "q10-spark"));
        assertFalse(redis.exists(slotKey("q10")));
    }

    // A Spark query leaves its tenant's Spark set, its RG's Spark set, and the pool total.
    @Test
    void releasesTheTenantQuotaOfASparkQuery()
    {
        bindPerEngine("q11", "rg_default", "spark", "alice", "bi", "spark", "pool-b");
        bindPerEngine("q11-other", "rg_default", "spark", "alice", "bi", "spark", "pool-b");
        bindPerEngine("q11-trino", "rg_default", "trino", "alice", "bi", "trino", "");

        UsageStore.Result r = apply(new MeterEvent("q11", MeterEvent.SPARK, "rg_default", "alice", "pool-b", 3_000, NOW));

        assertTrue(r.slotReleased());
        assertEquals(UsageStore.Status.METERED, r.status());
        for (String set : List.of(tenantSetKey("bi", "spark"), poolSetKey("pool-b"), rgSetKey("rg_default", "spark"), accountSetKey("rg_default", "spark", "alice"))) {
            assertNull(redis.zscore(set, "q11"), set);
            assertNotNull(redis.zscore(set, "q11-other"), set);
        }
        assertNotNull(redis.zscore(tenantSetKey("bi", "trino"), "q11-trino"));
        assertNotNull(redis.zscore(rgSetKey("rg_default", "trino"), "q11-trino"));
    }

    // Records written before tenants, with '' for what does not apply, or naming only one of tenant and
    // engine, release everything else as before and touch no tenant set.
    @Test
    void slotRecordsWithoutTenantFieldsStillRelease()
    {
        redis.hset(slotKey("q12"), Map.of("rg", "rg_default", "acct", "alice", "pool", "", "tenant", "", "engine", ""));
        redis.hset(slotKey("q13"), Map.of("rg", "rg_default", "acct", "alice", "pool", "", "tenant", "bi"));
        redis.hset(slotKey("q14"), Map.of("rg", "rg_default", "acct", "alice", "engine", "trino"));
        redis.hset(slotKey("q15"), Map.of("rg", "rg_default", "acct", "alice", "pool", "pool-e", "tenant", "bi", "grp", "trino-etl"));
        bindLikeTheGateway("q16", "rg_vip", "bob", "pool-d");
        for (String qid : List.of("q12", "q13", "q14", "q15")) {
            redis.zadd(rgSetKey("rg_default"), SLOT_EXPIRY, qid);
        }
        redis.zadd(poolSetKey("pool-e"), SLOT_EXPIRY, "q15");
        redis.zadd(tenantSetKey("bi", "trino"), SLOT_EXPIRY, "q-running");

        for (String qid : List.of("q12", "q13", "q14", "q15", "q16")) {
            UsageStore.Result r = apply(cpu(qid, 0, NOW));
            assertTrue(r.slotReleased(), qid);
            assertFalse(redis.exists(slotKey(qid)), qid);
        }
        assertTrue(redis.keys("uqp:conc:rg_z:*").isEmpty());
        assertTrue(redis.keys("uqp:conc:acct_z:*").isEmpty());
        assertTrue(redis.keys("uqp:conc:pool_z:*").isEmpty());
        assertEquals(List.of("q-running"), redis.zrange(tenantSetKey("bi", "trino"), 0, -1));
        assertEquals(Set.of(tenantSetKey("bi", "trino")), redis.keys("uqp:conc:tenant_z:*"));
    }

    // LLD §3.3: without the record the event names no tenant; that member waits out its expiry score.
    @Test
    void withoutTheSlotRecordTheTenantQuotaIsLeftToExpire()
    {
        bindPerEngine("q17", "rg_default", "spark", "alice", "bi", "spark", "pool-c");
        redis.del(slotKey("q17"));

        apply(new MeterEvent("q17", MeterEvent.SPARK, "rg_default", "alice", "pool-c", 1_000, NOW));

        assertNull(redis.zscore(poolSetKey("pool-c"), "q17"));
        assertNull(redis.zscore(rgSetKey("rg_default", "spark"), "q17"));
        assertNull(redis.zscore(accountSetKey("rg_default", "spark", "alice"), "q17"));
        assertEquals((double) SLOT_EXPIRY, redis.zscore(tenantSetKey("bi", "spark"), "q17"));
    }

    @Test
    void perEngineSlotReleaseCleansMismatchingEngineAndLegacySlots()
    {
        // Mismatched rgEngine between slot record and event: slot's recorded engine set is still freed
        bindPerEngine("q-mismatch", "rg_default", "db", "alice", "");
        assertTrue(apply(cpu("q-mismatch", 500, NOW)).slotReleased());
        assertNull(redis.zscore(rgSetKey("rg_default", "db"), "q-mismatch"));
        assertNull(redis.zscore(accountSetKey("rg_default", "db", "alice"), "q-mismatch"));

        // Legacy pre-upgrade slot without rgEngine: still freed from legacy rg/acct sets
        bindLikeTheGateway("q-legacy", "rg_default", "alice", "");
        assertTrue(apply(cpu("q-legacy", 500, NOW)).slotReleased());
        assertNull(redis.zscore(rgSetKey("rg_default"), "q-legacy"));
        assertNull(redis.zscore(accountSetKey("rg_default", "alice"), "q-legacy"));
    }

    @Test
    void scriptsAreReloadedAfterTheScriptCacheIsFlushed()
    {
        apply(cpu("q8", 5, NOW));
        redis.sendCommand(Protocol.Command.SCRIPT, "FLUSH");
        assertEquals(UsageStore.Status.METERED, apply(cpu("q9", 5, NOW)).status());
        assertEquals("10", redis.get(rgUsageKey("rg_default", "cpu", TODAY)));
    }

    // the layout the gateway reads, and every call confined to one Redis Cluster slot.
    @Test
    void keyLayoutMatchesTheGatewayAndEachCallStaysInOneClusterSlot()
    {
        assertEquals("uqp:slot:q:{q1}", slotKey("q1"));
        assertEquals("uqp:done:{q1}", tombstoneKey("q1"));
        assertEquals("uqp:conc:rg_z:{rg_default}", rgSetKey("rg_default"));
        assertEquals("uqp:conc:rg_z:{rg_default}:trino", rgSetKey("rg_default", "trino"));
        assertEquals("uqp:conc:rg_z:{rg_default}:spark", rgSetKey("rg_default", "spark"));
        assertEquals("uqp:conc:rg_z:{rg_default}:db", rgSetKey("rg_default", "db"));
        assertEquals("uqp:conc:acct_z:{rg_default}:alice", accountSetKey("rg_default", "alice"));
        assertEquals("uqp:conc:acct_z:{rg_default}:trino:alice", accountSetKey("rg_default", "trino", "alice"));
        assertEquals("uqp:conc:acct_z:{rg_default}:spark:alice", accountSetKey("rg_default", "spark", "alice"));
        assertEquals("uqp:conc:acct_z:{rg_default}:db:alice", accountSetKey("rg_default", "db", "alice"));
        assertEquals("uqp:conc:pool_z:{pool-a}", poolSetKey("pool-a"));
        assertEquals("uqp:conc:tenant_z:{bi}:trino", tenantSetKey("bi", "trino"));
        assertEquals("uqp:conc:tenant_z:{bi}:spark", tenantSetKey("bi", "spark"));
        assertEquals("uqp:usage:rg:{rg_default}:cpu:20261202", rgUsageKey("rg_default", "cpu", TODAY));
        assertEquals("uqp:usage:acct:{rg_default}:spark:20261202", accountUsageKey("rg_default", "spark", TODAY));
        assertEquals("uqp:metered:{rg_default}:q1", meteredKey("rg_default", "q1"));

        assertOneSlot(UsageStore.claimKeys("20261202_010000_00001_abcde"));
        MeterEvent e = new MeterEvent("20261202_010000_00001_abcde", MeterEvent.SPARK, "rg_default", "alice", "pool-a", 5, NOW);
        List<String> meteredUsageKeys = UsageStore.usageKeys(e, TODAY, true);
        assertOneSlot(meteredUsageKeys);
        assertEquals(5, meteredUsageKeys.size());
        assertEquals("uqp:conc:rg_z:{rg_default}:spark", meteredUsageKeys.get(0));
        assertEquals("uqp:conc:acct_z:{rg_default}:spark:alice", meteredUsageKeys.get(1));
        assertEquals(2, UsageStore.usageKeys(e, TODAY, false).size());

        // A tenant's sets for both engines sit in the {tenant} slot.
        assertOneSlot(List.of(tenantSetKey("bi", "trino"), tenantSetKey("bi", "spark"), "{bi}"));

        // Sets freed from the slot record, one ZREM each: the tenant's set first, then the pool, then a differing or legacy group.
        UsageStore.Slot legacyTrino = new UsageStore.Slot("rg_vip", "bob", "", "bi", "trino");
        UsageStore.Slot legacySpark = new UsageStore.Slot("rg_vip", "bob", "pool-a", "bi", "spark");
        assertEquals(List.of("uqp:conc:tenant_z:{bi}:trino", "uqp:conc:rg_z:{rg_vip}", "uqp:conc:acct_z:{rg_vip}:bob"),
                releaseSets(legacyTrino, e));
        assertEquals(List.of("uqp:conc:tenant_z:{bi}:spark", "uqp:conc:pool_z:{pool-a}", "uqp:conc:rg_z:{rg_vip}", "uqp:conc:acct_z:{rg_vip}:bob"),
                releaseSets(legacySpark, e));
        // Legacy slot with matching rg/account still frees legacy keys during rolling upgrades
        assertEquals(List.of("uqp:conc:pool_z:{pool-a}", "uqp:conc:rg_z:{rg_default}", "uqp:conc:acct_z:{rg_default}:alice"),
                releaseSets(new UsageStore.Slot("rg_default", "alice", "pool-a", "", ""), e));
        // Per-engine slot matching rg/account/engine lets RECORD_USAGE free the {rg} keys without extra ZREMs
        assertEquals(List.of("uqp:conc:pool_z:{pool-a}"),
                releaseSets(new UsageStore.Slot("rg_default", "alice", "pool-a", "", "", false, "spark"), e));
        assertEquals(List.of(),
                releaseSets(new UsageStore.Slot("rg_default", "alice", "", "bi", "", false, "spark"), e));
        assertEquals(List.of(),
                releaseSets(new UsageStore.Slot("rg_default", "alice", "", "", "trino", false, "spark"), e));
        // Per-engine slot with differing rgEngine frees the recorded engine keys explicitly
        assertEquals(List.of("uqp:conc:rg_z:{rg_default}:trino", "uqp:conc:acct_z:{rg_default}:trino:alice"),
                releaseSets(new UsageStore.Slot("rg_default", "alice", "", "", "", false, "trino"), e));
        assertEquals(List.of("uqp:conc:tenant_z:{bi}:trino", "uqp:conc:rg_z:{rg_vip}:trino", "uqp:conc:acct_z:{rg_vip}:trino:bob"),
                releaseSets(new UsageStore.Slot("rg_vip", "bob", "", "bi", "trino", false, "trino"), e));
    }

    private static void assertOneSlot(List<String> keys)
    {
        int slot = JedisClusterCRC16.getSlot(keys.getFirst());
        for (String key : keys) {
            assertEquals(slot, JedisClusterCRC16.getSlot(key), key);
        }
    }

    @Test
    void outagesAreRetriedAndRecordDataErrorsAreNot()
    {
        for (JedisException e : List.of(
                new JedisConnectionException("Unexpected end of stream."),
                new JedisException("Could not get a resource from the pool", new NoSuchElementException()),
                new JedisDataException("OOM command not allowed when used memory > 'maxmemory'."),
                new JedisDataException("READONLY You can't write against a read only replica."),
                new JedisDataException("LOADING Redis is loading the dataset in memory"),
                new JedisBusyException("BUSY Redis is busy running a script."),
                new JedisDataException("CLUSTERDOWN The cluster is down"),
                new JedisDataException("NOAUTH Authentication required."),
                new JedisDataException("ERR DB index is out of range"),
                new JedisDataException("MASTERDOWN Link with MASTER is down and replica-serve-stale-data is set to 'no'."),
                // Real Redis 7.4 replies, as seen through EVALSHA
                new JedisDataException("OOM command not allowed when used memory > 'maxmemory'. script: 759ccb62, on @user_script:6."),
                new JedisDataException("READONLY You can't write against a read only replica. script: 759ccb62, on @user_script:3."),
                new JedisDataException("ERR Error running script (call to f_x): @user_script:5: -OOM command not allowed"))) {
            assertTrue(UsageStore.isRetryable(e), e.getMessage());
        }
        for (JedisException e : List.of(
                new JedisDataException("WRONGTYPE Operation against a key holding the wrong kind of value"),
                new JedisDataException("WRONGTYPE Operation against a key holding the wrong kind of value script: 41fd4c7d, on @user_script:6."),
                new JedisDataException("ERR value is not an integer or out of range"),
                new JedisDataException("ERR hash value is not an integer"),
                new JedisDataException("ERR increment or decrement would overflow"),
                new JedisDataException("ERR Error running script: @user_script:6: WRONGTYPE Operation against a key"))) {
            assertFalse(UsageStore.isRetryable(e), e.getMessage());
        }
    }

    @Test
    void usageDayFollowsTheEndTimeAndTheSevenDayWindow()
    {
        assertEquals(TODAY, usageDay(Instant.parse("2026-12-01T16:00:00Z"), NOW, CST));
        assertEquals(TODAY.minusDays(1), usageDay(Instant.parse("2026-12-01T15:59:59.999Z"), NOW, CST));
        assertEquals(TODAY.minusDays(6), usageDay(Instant.parse("2026-11-25T16:00:00Z"), NOW, CST));
        assertNull(usageDay(Instant.parse("2026-11-25T15:59:59Z"), NOW, CST));
        // A producer clock running ahead counts today.
        assertEquals(TODAY, usageDay(Instant.parse("2026-12-03T00:00:00Z"), NOW, CST));
        assertEquals(Instant.parse("2026-12-09T16:00:00Z").getEpochSecond(), expireAt(TODAY.minusDays(1), CST));
    }
}
