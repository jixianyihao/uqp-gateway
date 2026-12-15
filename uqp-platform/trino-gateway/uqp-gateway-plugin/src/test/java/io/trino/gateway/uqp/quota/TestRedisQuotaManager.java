/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.trino.gateway.uqp.quota;

import com.github.fppt.jedismock.RedisServer;
import com.github.fppt.jedismock.datastructures.Slice;
import com.github.fppt.jedismock.operations.server.MockExecutor;
import com.github.fppt.jedismock.server.Response;
import com.github.fppt.jedismock.server.ServiceOptions;
import com.github.fppt.jedismock.storage.OperationExecutorState;
import io.trino.gateway.uqp.config.UqpConfig;
import io.trino.gateway.uqp.config.UqpModels.ResourceGroupMeta;
import io.trino.gateway.uqp.quota.RedisQuotaManager.AcquireResult;
import io.trino.gateway.uqp.quota.RedisQuotaManager.SlotRef;
import io.trino.gateway.uqp.quota.RedisQuotaManager.TenantQuota;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.exceptions.JedisConnectionException;
import redis.clients.jedis.util.JedisClusterCRC16;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

import static io.trino.gateway.uqp.quota.RedisQuotaManager.QUOTA_UNAVAILABLE;
import static io.trino.gateway.uqp.quota.RedisQuotaManager.TENANT_QUOTA_FULL;
import static io.trino.gateway.uqp.quota.RedisQuotaManager.TENANT_QUOTA_UNAVAILABLE;
import static io.trino.gateway.uqp.quota.RedisQuotaManager.accountSetKey;
import static io.trino.gateway.uqp.quota.RedisQuotaManager.accountUsageKey;
import static io.trino.gateway.uqp.quota.RedisQuotaManager.acquireKeys;
import static io.trino.gateway.uqp.quota.RedisQuotaManager.groupKeys;
import static io.trino.gateway.uqp.quota.RedisQuotaManager.poolSetKey;
import static io.trino.gateway.uqp.quota.RedisQuotaManager.rgSetKey;
import static io.trino.gateway.uqp.quota.RedisQuotaManager.rgUsageKey;
import static io.trino.gateway.uqp.quota.RedisQuotaManager.setKeys;
import static io.trino.gateway.uqp.quota.RedisQuotaManager.slotKey;
import static io.trino.gateway.uqp.quota.RedisQuotaManager.tenantExtraAccountKey;
import static io.trino.gateway.uqp.quota.RedisQuotaManager.tenantExtraSetKey;
import static io.trino.gateway.uqp.quota.RedisQuotaManager.tenantSetKey;
import static io.trino.gateway.uqp.quota.RedisQuotaManager.tombstoneKey;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;

/**
 * The script checks run against an in-process Redis (jedis-mock), or against a real one when
 * UQP_TEST_REDIS=host:port is set (any Redis 7; a one-node cluster also proves no script crosses slots).
 */
class TestRedisQuotaManager
{
    private static final ZoneOffset CST = ZoneOffset.ofHours(8);
    private static final LocalDate DAY = LocalDate.of(2026, 12, 2);
    private static final TenantQuota BI_TRINO = new TenantQuota("bi", "trino", 10);
    private static final TenantQuota BI_SPARK = new TenantQuota("bi", "spark", 10);

    private RedisQuotaManager manager;
    private final AtomicLong tickerNanos = new AtomicLong();

    @AfterEach
    void tearDown()
    {
        if (manager != null) {
            manager.stop();
        }
    }

    @Test
    void keyLayoutIsTheOneTheMeterUses()
    {
        // uqp-usage-meter UsageStore writes and releases exactly these keys (LLD 3.2)
        assertThat(slotKey("q1", false)).isEqualTo("uqp:slot:q:{q1}");
        assertThat(slotKey("p1", true)).isEqualTo("uqp:slot:p:{p1}");
        assertThat(tombstoneKey("q1")).isEqualTo("uqp:done:{q1}");
        assertThat(rgSetKey("rg_default")).isEqualTo("uqp:conc:rg_z:{rg_default}");
        assertThat(rgSetKey("rg_default", "trino")).isEqualTo("uqp:conc:rg_z:{rg_default}:trino");
        assertThat(rgSetKey("rg_default", "spark")).isEqualTo("uqp:conc:rg_z:{rg_default}:spark");
        assertThat(rgSetKey("rg_default", "db")).isEqualTo("uqp:conc:rg_z:{rg_default}:db");
        assertThat(accountSetKey("rg_default", "alice")).isEqualTo("uqp:conc:acct_z:{rg_default}:alice");
        assertThat(accountSetKey("rg_default", "trino", "alice")).isEqualTo("uqp:conc:acct_z:{rg_default}:trino:alice");
        assertThat(accountSetKey("rg_default", "spark", "alice")).isEqualTo("uqp:conc:acct_z:{rg_default}:spark:alice");
        assertThat(accountSetKey("rg_default", "db", "alice")).isEqualTo("uqp:conc:acct_z:{rg_default}:db:alice");
        assertThat(poolSetKey("pool-a")).isEqualTo("uqp:conc:pool_z:{pool-a}");
        assertThat(rgUsageKey("rg_default", "cpu", DAY)).isEqualTo("uqp:usage:rg:{rg_default}:cpu:20261202");
        assertThat(accountUsageKey("rg_default", "spark", DAY)).isEqualTo("uqp:usage:acct:{rg_default}:spark:20261202");
        // io.uqp.meter.UsageStore.tenantSetKey, byte for byte
        assertThat(tenantSetKey("bi", "trino")).isEqualTo("uqp:conc:tenant_z:{bi}:trino");
        assertThat(tenantSetKey("bi", "spark")).isEqualTo("uqp:conc:tenant_z:{bi}:spark");
    }

    @Test
    void everyScriptCallStaysInOneClusterSlot()
    {
        // Redis Cluster refuses a script whose keys span hash slots
        assertSameSlot(acquireKeys("rg_default", "alice", "cpu", DAY));
        assertSameSlot(acquireKeys("rg-vip.team", "svc_etl_orders", "spark", DAY));
        assertSameSlot(acquireKeys("rg_default", "alice", "none", DAY));
        assertSameSlot(groupKeys("rg_default", "bob"));
        assertSameSlot(groupKeys("rg_default", "bob", "trino"));
        assertSameSlot(groupKeys("rg_default", "bob", "spark"));
        assertSameSlot(groupKeys("rg_default", "bob", "db"));
        assertSameSlot(List.of(slotKey("20261202_101010_00001_abcde", false), tombstoneKey("20261202_101010_00001_abcde")));
        // A tenant's two sets share its {tenant} slot; every step of a slot touches one slot only
        assertSameSlot(List.of(tenantSetKey("bi", "trino"), tenantSetKey("bi", "spark")));
        for (List<String> sets : setKeys(new SlotRef("rg_default", "alice", "bi", "spark", "pool-a"))) {
            assertSameSlot(sets);
        }
        assertThat(setKeys(new SlotRef("rg_default", "alice", "bi", "spark", "pool-a")))
                .containsExactly(groupKeys("rg_default", "alice"), List.of("uqp:conc:tenant_z:{bi}:spark"), List.of("uqp:conc:pool_z:{pool-a}"));
        assertThat(setKeys(new SlotRef("rg_default", "alice", "bi", "spark", "pool-a", false, "spark")))
                .containsExactly(groupKeys("rg_default", "alice", "spark"), List.of("uqp:conc:tenant_z:{bi}:spark"), List.of("uqp:conc:pool_z:{pool-a}"));
    }

    @Test
    void redisFailureAdmitsAndIsCounted()
    {
        // LLD 2.5: fail open, and the bypass is exported as uqp_slot_bypassed_total
        manager = new RedisQuotaManager(UqpConfig.fromProperties(Map.of("uqp.redis.uri", "redis://127.0.0.1:1/0", "uqp.redis.timeout", "200ms")));
        manager.start();
        AcquireResult result = manager.acquireSlot("p1", group(10, 3, null), "alice", BI_TRINO, null, 0, "cpu");
        assertThat(result.admitted()).isTrue();
        assertThat(result.bypassed()).isTrue();
        assertThat(manager.getSlotBypassed()).isEqualTo(1);
        TenantQuota strict = new TenantQuota("bi", "trino", 1, 0, 0, true);
        assertThat(manager.acquireSlot("p2", group(0, 0, null), "bob", strict, null, 0, "none").reason()).isEqualTo(TENANT_QUOTA_UNAVAILABLE);
        assertThat(manager.getSlotBypassed()).isEqualTo(1);
        RedisQuotaManager disabled = new RedisQuotaManager(UqpConfig.fromProperties(Map.of()));
        assertThat(disabled.acquireSlot("p3", group(0, 0, null), "bob", strict, null, 0, "none").reason()).isEqualTo(TENANT_QUOTA_UNAVAILABLE);
        for (RedisQuotaManager target : List.of(manager, disabled)) {
            AcquireResult zero = target.acquireSlot("p_zero", group(0, 0, null), "alice", new TenantQuota("bi", "trino", 0), null, 0, "cpu");
            assertThat(zero.admitted()).isFalse();
            assertThat(zero.bypassed()).isFalse();
            assertThat(zero.reason()).isEqualTo(TENANT_QUOTA_UNAVAILABLE);
        }
        assertThat(manager.getSlotBypassed()).isEqualTo(1);
        RedisQuotaManager requireAck = new RedisQuotaManager(UqpConfig.fromProperties(Map.of("uqp.redis.require-replica-ack", "true")));
        assertThat(requireAck.acquireSlot("p4", group(1, 0, null), "bob", null, null, 0, "none").reason()).isEqualTo(QUOTA_UNAVAILABLE);
    }

    @Test
    void pendingSlotRequiresAnAcknowledgmentOnItsWritingConnection()
            throws IOException
    {
        record PendingWrite(String key, OperationExecutorState connection) {}
        record ReplicaWait(PendingWrite write, OperationExecutorState connection, List<Slice> arguments) {}

        AtomicReference<PendingWrite> writer = new AtomicReference<>();
        AtomicReference<Slice> waitReply = new AtomicReference<>(Response.integer(0));
        var waits = new ConcurrentLinkedQueue<ReplicaWait>();
        // A failure before WAIT returns the same rejection as a negative acknowledgement.
        // Check each request on the test thread, including the two expected rejections.
        Consumer<String> assertWait = pendingId -> {
            assertThat(waits).as("WAIT for pending slot %s", pendingId).hasSize(1);
            ReplicaWait call = waits.remove();
            assertThat(call.write()).as("pending write for %s", pendingId).isNotNull();
            assertThat(call.write().key()).isEqualTo(slotKey(pendingId, true));
            assertThat(call.connection()).as("WAIT connection for %s", pendingId).isSameAs(call.write().connection());
            assertThat(call.arguments()).containsExactly(Slice.create("1"), Slice.create("750"));
        };
        RedisServer server = RedisServer.newRedisServer().setOptions(ServiceOptions.withInterceptor((connection, command, arguments) -> {
            if ((command.equalsIgnoreCase("EVAL") || command.equalsIgnoreCase("EVALSHA")) && arguments.get(2).toString().startsWith("uqp:slot:p:")) {
                writer.set(new PendingWrite(arguments.get(2).toString(), connection));
            }
            if (command.equalsIgnoreCase("WAIT")) {
                waits.add(new ReplicaWait(writer.getAndSet(null), connection, List.copyOf(arguments)));
                return waitReply.get();
            }
            return MockExecutor.proceed(connection, command, arguments);
        }));
        server.start();
        try (Jedis redis = new Jedis("127.0.0.1", server.getBindPort())) {
            manager = new RedisQuotaManager(UqpConfig.fromProperties(Map.of(
                    "uqp.redis.uri", "redis://127.0.0.1:" + server.getBindPort(),
                    // Allow for the mock's first Lua evaluation while exercising the uncapped half-timeout.
                    "uqp.redis.timeout", "1500ms",
                    "uqp.redis.require-replica-ack", "true")));
            manager.start();
            var group = group(1, 1, null);
            assertThat(manager.acquireSlot("unconfirmed", group, "alice", null, null, 0, "none").reason()).isEqualTo(QUOTA_UNAVAILABLE);
            assertWait.accept("unconfirmed");
            assertThat(redis.exists(slotKey("unconfirmed", true))).isFalse();
            assertThat(redis.zcard(rgSetKey(group.name(), "db"))).isZero();
            assertThat(redis.zcard(accountSetKey(group.name(), "db", "alice"))).isZero();

            waitReply.set(Response.error("NOPERM WAIT is not authorized"));
            var tenant = new TenantQuota("bi", "trino", 1, 0, 0, true);
            assertThat(manager.acquireSlot("unavailable", group, "bob", tenant, null, 0, "cpu").reason()).isEqualTo(TENANT_QUOTA_UNAVAILABLE);
            assertWait.accept("unavailable");
            assertThat(redis.zcard(tenantSetKey("bi", "trino"))).isZero();
            assertThat(manager.getSlotBypassed()).isZero();

            waitReply.set(Response.integer(1));
            assertThat(manager.acquireSlot("confirmed", group, "alice", null, null, 0, "none").admitted()).isTrue();
            assertWait.accept("confirmed");
            assertThat(manager.acquireSlot("overflow", group, "alice", null, null, 0, "none").reason()).isEqualTo("CONCURRENCY_GROUP");
            assertThat(waits).as("no WAIT for an over-limit request").isEmpty();
        }
        finally {
            server.stop();
        }
    }

    @Test
    void dedicatedSlotsFollowSharedCapacityAndAreScopedToAccountAndEngine()
    {
        withRedis(redis -> {
            var group = group(0, 0, null);
            var grant = new TenantQuota("bi", "spark", 1, 1, Long.MAX_VALUE, true);
            var ordinary = new TenantQuota("bi", "spark", 1, 0, 0, true);
            long boundary = redisMillis(redis);
            var expired = new TenantQuota("bi", "spark", 1, 1, boundary, true);
            var zero = new TenantQuota("bi", "spark", 0, 1, Long.MAX_VALUE, true);
            String shared = tenantSetKey("bi", "spark");
            String total = tenantExtraSetKey("bi", "spark");
            String alice = tenantExtraAccountKey("bi", "spark", "alice");
            assertSameSlot(List.of(shared, total, alice));
            assertThat(manager.acquireSlot("p1", group, "alice", grant, null, 0, "none").admitted()).isTrue();
            assertThat(redis.exists(alice)).isFalse();
            assertThat(manager.acquireSlot("p2", group, "alice", grant, null, 0, "none").admitted()).isTrue();
            assertThat(manager.acquireSlot("p3", group, "bob", ordinary, null, 0, "none").reason()).isEqualTo(TENANT_QUOTA_FULL);
            assertThat(manager.acquireSlot("p4", group, "bob", expired, null, 0, "none").reason()).isEqualTo(TENANT_QUOTA_FULL);
            assertThat(manager.acquireSlot("p5", group, "bob", zero, null, 0, "none").reason()).isEqualTo(TENANT_QUOTA_FULL);
            assertThat(manager.acquireSlot("p6", group, "alice", grant, null, 0, "none").reason()).isEqualTo(TENANT_QUOTA_FULL);
            assertThat(manager.acquireSlot("p7", group, "bob", grant, null, 0, "none").admitted()).isTrue();
            assertThat(manager.tenantUsage("bi")).containsEntry("sparkConcurrency", 3L).containsEntry("trinoConcurrency", 0L);

            manager.bindSlot("p2", "q2");
            assertThat(redis.hget(slotKey("q2", false), "tenantExtra")).isEqualTo("1");
            assertThat(redis.zrange(alice, 0, -1)).containsExactly("q2");
            assertThat(redis.zrange(total, 0, -1)).containsExactlyInAnyOrder("q2", "p7");
            assertThat(redis.zrange(shared, 0, -1)).containsExactly("p1");
            for (String key : List.of(alice, total)) {
                redis.zadd(key, 1, "q2");
            }
            manager.renewSlotDebounced("q2");
            for (String key : List.of(alice, total)) {
                assertThat(redis.zscore(key, "q2")).isGreaterThan((double) Instant.now().getEpochSecond());
                assertThat(redis.ttl(key)).isPositive();
            }
            assertThat(manager.releaseSlot("p1", true)).isTrue();
            assertThat(manager.acquireSlot("p8", group, "carol", ordinary, null, 0, "none").admitted()).isTrue();
            assertThat(manager.releaseSlot("q2", false)).isTrue();
            assertThat(manager.releaseSlot("q2", false)).isFalse();
            assertThat(redis.exists(alice)).isFalse();
            assertThat(redis.zrange(total, 0, -1)).containsExactly("p7");
            assertThat(manager.tenantUsage("bi")).containsEntry("sparkConcurrency", 2L);
            assertThat(manager.acquireSlot("p9", group, "alice", grant, null, 0, "none").admitted()).isTrue();
            redis.setex(tombstoneKey("done-before-bind"), 60, "1");
            manager.bindSlot("p9", "done-before-bind");
            assertThat(redis.exists(alice)).isFalse();
            assertThat(redis.zrange(total, 0, -1)).containsExactly("p7");
        });
    }

    @Test
    void temporarySharedCapacityExpiresWithoutEvictingRunningQueries()
    {
        withRedis(Clock.systemUTC(), redis -> {
            var group = group(0, 0, null);
            var base = new TenantQuota("bi", "spark", 1);
            assertThat(manager.acquireSlot("base", group, "bob", base, null, 0, "none").admitted()).isTrue();
            long expires = redisMillis(redis) + 4_000;
            var shared = new TenantQuota("bi", "spark", 1, 0, 0, true, 1, expires);
            var both = new TenantQuota("bi", "spark", 1, 1, Long.MAX_VALUE, true, 1, expires);
            assertThat(manager.acquireSlot("extra-shared", group, "alice", both, null, 0, "none").admitted()).isTrue();
            assertThat(redis.zrange(tenantSetKey("bi", "spark"), 0, -1)).containsExactlyInAnyOrder("base", "extra-shared");
            manager.bindSlot("extra-shared", "running");
            assertThat(redis.hexists(slotKey("running", false), "tenantExtra")).isFalse();
            assertThat(manager.acquireSlot("personal", group, "alice", both, null, 0, "none").admitted()).isTrue();
            AcquireResult allBusy = manager.acquireSlot("busy", group, "alice", both, null, 0, "none");
            assertThat(allBusy.reason()).isEqualTo(TENANT_QUOTA_FULL);
            assertThat(allBusy.limit()).isEqualTo(3);
            assertThat(allBusy.sharedLimit()).isEqualTo(2L);
            AcquireResult ordinary = manager.acquireSlot("no-personal", group, "carol", shared, null, 0, "none");
            assertThat(ordinary.limit()).isEqualTo(2);
            assertThat(ordinary.sharedLimit()).isEqualTo(2L);
            var personalExpired = new TenantQuota("bi", "spark", 1, 1, 1, true, 1, expires);
            AcquireResult sharedOnly = manager.acquireSlot("personal-expired", group, "alice", personalExpired, null, 0, "none");
            assertThat(sharedOnly.limit()).isEqualTo(2);
            assertThat(sharedOnly.sharedLimit()).isEqualTo(2L);

            // Reuse the identical cached grant. Redis passes its deadline while this bound query is still running.
            try {
                Thread.sleep(Math.max(1, expires - redisMillis(redis) + 5));
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
            assertThat(redisMillis(redis)).isGreaterThanOrEqualTo(expires);
            AcquireResult expired = manager.acquireSlot("past", group, "carol", shared, null, 0, "none");
            assertThat(expired.reason()).isEqualTo(TENANT_QUOTA_FULL);
            assertThat(expired.current()).isEqualTo(2);
            assertThat(expired.sharedLimit()).isEqualTo(1L);
            assertThat(expired.limit()).isEqualTo(1L);
            AcquireResult personalStillActive = manager.acquireSlot("both-busy", group, "alice", both, null, 0, "none");
            assertThat(personalStillActive.limit()).isEqualTo(2);
            assertThat(personalStillActive.sharedLimit()).isEqualTo(1L);
            manager.renewSlotDebounced("running");
            assertThat(redis.zscore(tenantSetKey("bi", "spark"), "running")).isGreaterThan((double) Instant.now().getEpochSecond());
            assertThat(manager.releaseSlot("base", true)).isTrue();
            assertThat(manager.acquireSlot("at-base", group, "carol", shared, null, 0, "none").admitted()).isFalse();
            assertThat(manager.releaseSlot("running", false)).isTrue();
            assertThat(manager.releaseSlot("running", false)).isFalse();
            assertThat(manager.acquireSlot("below-base", group, "carol", shared, null, 0, "none").admitted()).isTrue();
            assertThat(manager.tenantUsage("bi")).containsEntry("sparkConcurrency", 2L);
        });
    }

    @Test
    void sharedCapacitySupportsLargePositiveGrantsAndKeepsZeroBaseClosed()
    {
        withRedis(redis -> {
            var group = group(0, 0, null);
            var zero = new TenantQuota("bi", "trino", 0, 1, Long.MAX_VALUE, true, Integer.MAX_VALUE, Long.MAX_VALUE);
            AcquireResult denied = manager.acquireSlot("zero", group, "alice", zero, null, 0, "none");
            assertThat(denied.reason()).isEqualTo(TENANT_QUOTA_FULL);
            assertThat(denied.sharedLimit()).isEqualTo(0L);
            var shared = new TenantQuota("bi", "trino", 1, 0, 0, true, Integer.MAX_VALUE, Long.MAX_VALUE);
            assertThat(manager.acquireSlot("first", group, "alice", shared, null, 0, "none").admitted()).isTrue();
            assertThat(manager.acquireSlot("second", group, "bob", shared, null, 0, "none").admitted()).isTrue();
            assertThat(redis.zrange(tenantSetKey("bi", "trino"), 0, -1)).containsExactlyInAnyOrder("first", "second");
            assertThat(redis.exists(tenantExtraSetKey("bi", "trino"))).isFalse();
        });
    }

    private static long redisMillis(Jedis redis)
    {
        List<String> time = redis.time();
        return Long.parseLong(time.get(0)) * 1000 + Long.parseLong(time.get(1)) / 1000;
    }

    @Test
    void overflowAndEarlierDimensionsRollBackOnPoolDenialOrRedisFailure()
    {
        withRedis(redis -> {
            var group = group(0, 0, null);
            var grant = new TenantQuota("bi", "spark", 1, 1, Long.MAX_VALUE, true);
            assertThat(manager.acquireSlot("shared", group, "bob", grant, "pool", 1, "none").admitted()).isTrue();
            assertThat(manager.acquireSlot("denied", group, "alice", grant, "pool", 1, "none").reason()).isEqualTo(RedisQuotaManager.POOL_FULL);
            redis.set(poolSetKey("broken"), "wrong-type");
            assertThat(manager.acquireSlot("failed", group, "alice", grant, "broken", 1, "none").reason()).isEqualTo(TENANT_QUOTA_UNAVAILABLE);
            assertThat(redis.zrange(rgSetKey(group.name(), "db"), 0, -1)).containsExactly("shared");
            assertThat(redis.zrange(tenantSetKey("bi", "spark"), 0, -1)).containsExactly("shared");
            assertThat(redis.exists(tenantExtraSetKey("bi", "spark"))).isFalse();
            assertThat(redis.exists(tenantExtraAccountKey("bi", "spark", "alice"))).isFalse();
            assertThat(redis.exists(slotKey("failed", true))).isFalse();
            assertThat(manager.getSlotBypassed()).isZero();
        });
    }

    @Test
    void concurrentSubmitsShareOneAccountCeiling()
    {
        withRedis(redis -> {
            var group = group(0, 0, null);
            var grant = new TenantQuota("bi", "trino", 1, 2, Long.MAX_VALUE, true);
            assertThat(manager.acquireSlot("base", group, "bob", grant, null, 0, "none").admitted()).isTrue();
            try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
                var start = new CompletableFuture<Void>();
                var permits = new ArrayList<CompletableFuture<AcquireResult>>();
                for (int i = 0; i < 8; i++) {
                    String id = "p" + i;
                    permits.add(start.thenApplyAsync(ignored -> manager.acquireSlot(id, group, "alice", grant, null, 0, "none"), workers));
                }
                start.complete(null);
                List<AcquireResult> results = permits.stream().map(CompletableFuture::join).toList();
                assertThat(results.stream().filter(AcquireResult::admitted).count()).isEqualTo(2);
                assertThat(results.stream().filter(result -> TENANT_QUOTA_FULL.equals(result.reason())).count()).isEqualTo(6);
            }
            assertThat(redis.zcard(tenantExtraAccountKey("bi", "trino", "alice"))).isEqualTo(2);
            assertThat(manager.tenantUsage("bi")).containsEntry("trinoConcurrency", 3L);
        });
    }

    @Test
    void slotLifecycle()
    {
        withRedis(redis -> {
            // A Spark query counts in its group, its tenant's Spark set and its pool
            assertThat(manager.acquireSlot("p1", group(10, 3, null), "alice", BI_SPARK, "pool-a", 5, "spark").admitted()).isTrue();
            assertThat(redis.zrange(rgSetKey("rg_default", "spark"), 0, -1)).containsExactly("p1");
            assertThat(redis.zrange("uqp:conc:tenant_z:{bi}:spark", 0, -1)).containsExactly("p1");
            assertThat(redis.zrange(poolSetKey("pool-a"), 0, -1)).containsExactly("p1");
            assertThat(redis.hgetAll(slotKey("p1", true))).containsExactlyInAnyOrderEntriesOf(Map.of(
                    "rg", "rg_default", "acct", "alice", "rgEngine", "spark", "tenant", "bi", "engine", "spark", "pool", "pool-a"));

            manager.bindSlot("p1", "q1");
            for (String set : List.of(rgSetKey("rg_default", "spark"), accountSetKey("rg_default", "spark", "alice"), "uqp:conc:tenant_z:{bi}:spark", poolSetKey("pool-a"))) {
                assertThat(redis.zrange(set, 0, -1)).as(set).containsExactly("q1");
            }
            assertThat(redis.exists(slotKey("p1", true))).isFalse();
            assertThat(redis.hgetAll(slotKey("q1", false))).containsEntry("rgEngine", "spark").containsEntry("tenant", "bi").containsEntry("engine", "spark").containsEntry("pool", "pool-a");
            assertThat(redis.ttl(slotKey("q1", false))).isBetween(300L, 360L);

            // A renewal moves every set's score forward, the tenant's included
            redis.zadd("uqp:conc:tenant_z:{bi}:spark", 1, "q1");
            manager.renewSlotDebounced("q1");
            assertThat(redis.zscore("uqp:conc:tenant_z:{bi}:spark", "q1")).isGreaterThan((double) Instant.now().getEpochSecond());

            assertThat(manager.releaseSlot("q1", false)).isTrue();
            assertThat(manager.releaseSlot("q1", false)).isFalse();
            for (String set : List.of(rgSetKey("rg_default", "spark"), accountSetKey("rg_default", "spark", "alice"), "uqp:conc:tenant_z:{bi}:spark", poolSetKey("pool-a"))) {
                assertThat(redis.zcard(set)).as(set).isZero();
            }
        });
    }

    @Test
    void releaseCanRetryAfterLosingTheMarkOrASetRemovalReply()
    {
        withRedis(redis -> {
            String rg = "rg_default";
            String account = "alice";
            for (String query : List.of("lost_mark", "partial_cleanup")) {
                String record = slotKey(query, false);
                assertThat(manager.acquireSlot("p_" + query, group(1, 1, null), account, BI_SPARK, "pool-a", 1, "spark"))
                        .isEqualTo(AcquireResult.admittedResult());
                manager.bindSlot("p_" + query, query);
                List<String> interruptedKeys = query.equals("lost_mark") ? List.of(record, tombstoneKey(query)) : groupKeys(rg, account, "spark");
                Jedis interrupted = afterReply(redis, interruptedKeys, () -> { throw new JedisConnectionException("reply lost"); });
                assertThatThrownBy(() -> RedisQuotaManager.releaseSlot(interrupted, query, false)).isInstanceOf(JedisConnectionException.class);
                assertThat(redis.hgetAll(record)).containsEntry("releasing", "1").containsEntry("tenant", "bi").containsEntry("pool", "pool-a");
                assertThat(redis.ttl(record)).isBetween(1L, 360L);
                assertThat(redis.zscore(poolSetKey("pool-a"), query)).isNotNull();
                assertThat(redis.zscore(rgSetKey(rg, "spark"), query) == null).isEqualTo(query.equals("partial_cleanup"));

                assertThat(manager.releaseSlot(query, false)).isTrue();
                assertThat(manager.releaseSlot(query, false)).isFalse();
                for (String key : List.of(rgSetKey(rg, "spark"), accountSetKey(rg, "spark", account), tenantSetKey("bi", "spark"), poolSetKey("pool-a"))) {
                    assertThat(redis.zscore(key, query)).as(key).isNull();
                }
                assertThat(redis.exists(record)).isFalse();
                assertThat(redis.ttl(tombstoneKey(query))).isBetween(1L, 60L);
            }
        });
    }

    @Test
    void twoReleasersCanFinishInEitherOrderAndOnlyOneReportsSuccess()
    {
        withRedis(redis -> {
            assertThat(manager.acquireSlot("p", group(3, 3, null), "alice", BI_SPARK, "pool-a", 3, "spark").admitted()).isTrue();
            manager.bindSlot("p", "q");
            // The first caller already holds the original dimensions when the second one removes the same slot.
            Jedis paused = afterReply(redis, List.of(slotKey("q", false), tombstoneKey("q")), () -> {
                assertThat(manager.releaseSlot("q", false)).isTrue();
                assertThat(manager.acquireSlot("p_late", group(3, 3, null), "alice", BI_SPARK, "pool-a", 3, "spark").admitted()).isTrue();
                manager.bindSlot("p_late", "q");
                assertThat(redis.exists(slotKey("q", false))).isFalse();
            });
            assertThat(RedisQuotaManager.releaseSlot(paused, "q", false)).isFalse();
            assertThat(redis.zcard(tenantSetKey("bi", "spark"))).isZero();
            assertThat(redis.zcard(poolSetKey("pool-a"))).isZero();
        });
    }

    @Test
    void markedPendingCannotBindAndMarkedQueryCannotRenewOrRebind()
    {
        withRedis(redis -> {
            var rg = group(3, 3, null);
            assertThat(manager.acquireSlot("p_stop", rg, "alice", BI_SPARK, "pool-a", 3, "spark").admitted()).isTrue();
            redis.hset(slotKey("p_stop", true), "releasing", "1");
            manager.bindSlot("p_stop", "q_unused");
            assertThat(redis.exists(slotKey("q_unused", false))).isFalse();
            assertThat(redis.zscore(tenantSetKey("bi", "spark"), "p_stop")).isNotNull();
            assertThat(manager.releaseSlot("p_stop", true)).isTrue();
            assertThat(redis.exists(tombstoneKey("p_stop"))).isFalse();

            assertThat(manager.acquireSlot("p1", rg, "alice", BI_SPARK, "pool-a", 3, "spark").admitted()).isTrue();
            manager.bindSlot("p1", "q1");
            String record = slotKey("q1", false);
            redis.hset(record, "releasing", "1");
            redis.expire(record, 30);
            double score = Instant.now().getEpochSecond() + 30;
            redis.zadd(poolSetKey("pool-a"), score, "q1");
            manager.renewSlotDebounced("q1");
            assertThat(redis.ttl(record)).isBetween(1L, 30L);
            assertThat(redis.zscore(poolSetKey("pool-a"), "q1")).isEqualTo(score);
            assertThat(manager.acquireSlot("p2", rg, "bob", BI_SPARK, "pool-b", 3, "spark").admitted()).isTrue();
            manager.bindSlot("p2", "q1");
            assertThat(redis.hgetAll(record)).containsEntry("acct", "alice").containsEntry("pool", "pool-a").containsEntry("releasing", "1");
            assertThat(redis.zscore(poolSetKey("pool-b"), "q1")).isNull();
            assertThat(manager.releaseSlot("q1", false)).isTrue();
        });
    }

    @Test
    void bindSlotWritesQueryRecordBeforeUpdatingSetsSoMidBindFailureIsReleasable()
    {
        withRedis(redis -> {
            var rg = group(3, 3, null);
            assertThat(manager.acquireSlot("p_mid", rg, "alice", BI_SPARK, "pool-a", 3, "spark").admitted()).isTrue();
            Jedis interrupted = afterReply(redis, groupKeys("rg_default", "alice", "spark"), () -> {
                throw new JedisConnectionException("mid-bind disconnect");
            });
            assertThatThrownBy(() -> RedisQuotaManager.bindSlot(interrupted, "p_mid", "q_mid"))
                    .isInstanceOf(JedisConnectionException.class);
            // uqp:slot:q:{q_mid} was written BEFORE ZSET replacement, so releaseSlot can clean up q_mid cleanly
            assertThat(redis.exists(slotKey("q_mid", false))).isTrue();
            assertThat(redis.zscore(rgSetKey("rg_default", "spark"), "q_mid")).isNotNull();
            assertThat(redis.exists(slotKey("p_mid", true))).isTrue();
            assertThat(manager.releaseSlot("q_mid", false)).isTrue();
            assertThat(manager.releaseSlot("p_mid", true)).isTrue();
            for (String key : List.of(rgSetKey("rg_default", "spark"), accountSetKey("rg_default", "spark", "alice"), tenantSetKey("bi", "spark"), poolSetKey("pool-a"))) {
                assertThat(redis.zcard(key)).as(key).isZero();
            }
        });
    }

    @Test
    void interruptedBindCompletesAfterRedisRecoversWithoutAnotherCaller()
    {
        withRedis(redis -> {
            var rg = group(1, 1, null);
            String tenant = tenantSetKey("bi", "spark");
            String pool = poolSetKey("pool-a");
            assertThat(manager.acquireSlot("p", rg, "alice", BI_SPARK, "pool-a", 1, "spark")).isEqualTo(AcquireResult.admittedResult());
            long afterPendingLease = redis.zscore(tenant, "p").longValue() + 1;
            assertThat(redis.zcount(tenant, Long.toString(Instant.now().getEpochSecond()), "+inf")).as("active tenant slots at admission").isEqualTo(1);
            // Keep the tenant's original ZSET so the repaired ledger has exactly the state before the failed write.
            redis.rename(tenant, tenant + ":saved");
            redis.set(tenant, "wrong type");
            manager.bindSlot("p", "q");
            assertThat(redis.zrange(rgSetKey(rg.name(), "spark"), 0, -1)).containsExactly("q");
            assertThat(redis.zrange(pool, 0, -1)).containsExactly("p");
            redis.rename(tenant + ":saved", tenant);

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            while (redis.exists(slotKey("p", true)) && System.nanoTime() < deadline) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
            }
            List<String> sets = List.of(rgSetKey(rg.name(), "spark"), accountSetKey(rg.name(), "spark", "alice"), tenant, pool);
            for (String key : sets) {
                assertThat(redis.zcount(key, Long.toString(afterPendingLease), "+inf"))
                        .as("%s active slots one second after the pending lease expires", key).isEqualTo(1);
                assertThat(redis.zrange(key, 0, -1)).as(key).containsExactly("q");
            }
            assertThat(redis.exists(slotKey("p", true))).as("pending record after Redis recovery").isFalse();
            assertThat(manager.releaseSlot("q", false)).isTrue();
            for (String key : sets) {
                assertThat(redis.zcard(key)).as(key).isZero();
            }
        });
    }

    @Test
    void queryReleasedBeforeBindNeverTakesPendingSlots()
    {
        withRedis(redis -> {
            var rg = group(1, 1, null);
            assertThat(manager.acquireSlot("p", rg, "alice", BI_SPARK, "pool-a", 1, "spark")).isEqualTo(AcquireResult.admittedResult());
            assertThat(manager.releaseSlot("q", false)).isFalse();
            manager.bindSlot("p", "q");

            assertThat(redis.exists(slotKey("p", true))).isFalse();
            assertThat(redis.exists(slotKey("q", false))).isFalse();
            for (String key : List.of(rgSetKey(rg.name(), "spark"), accountSetKey(rg.name(), "spark", "alice"), tenantSetKey("bi", "spark"), poolSetKey("pool-a"))) {
                assertThat(redis.zcard(key)).as(key).isZero();
            }
        });
    }

    @Test
    void concurrentReleaseBetweenBindRecordAndSetReplacementLeavesNoMember()
    {
        withRedis(redis -> {
            var rg = group(3, 3, null);
            assertThat(manager.acquireSlot("p_race", rg, "alice", BI_SPARK, "pool-a", 3, "spark").admitted()).isTrue();
            Jedis interleaved = afterReply(redis, List.of(slotKey("q_race", false), tombstoneKey("q_race")), () ->
                    assertThat(manager.releaseSlot("q_race", false)).isTrue());
            RedisQuotaManager.bindSlot(interleaved, "p_race", "q_race");
            for (String key : List.of(rgSetKey("rg_default", "spark"), accountSetKey("rg_default", "spark", "alice"), tenantSetKey("bi", "spark"), poolSetKey("pool-a"))) {
                assertThat(redis.zcard(key)).as(key).isZero();
            }
            assertThat(redis.exists(slotKey("q_race", false))).isFalse();
            assertThat(redis.exists(slotKey("p_race", true))).isFalse();
        });
    }

    @Test
    void rollbackFailureCannotTurnAQuotaRejectionIntoAdmission()
            throws IOException
    {
        AtomicBoolean failRollback = new AtomicBoolean();
        RedisServer server = RedisServer.newRedisServer().setOptions(ServiceOptions.withInterceptor((connection, command, arguments) -> {
            // REMOVE_MEMBER takes just the group and account keys and a pending id.
            if ((command.equalsIgnoreCase("EVAL") || command.equalsIgnoreCase("EVALSHA"))
                    && arguments.size() == 5 && arguments.get(2).toString().startsWith("uqp:conc:rg_z:")
                    && failRollback.compareAndSet(true, false)) {
                return Response.error("ERR simulated rollback failure");
            }
            return MockExecutor.proceed(connection, command, arguments);
        }));
        server.start();
        try {
            runAgainst(URI.create("redis://127.0.0.1:" + server.getBindPort() + "/0"), redis -> {
                var rg = group(10, 5, null);
                var tenant = new TenantQuota("bi", "trino", 1);
                assertThat(manager.acquireSlot("t1", rg, "alice", tenant, null, 0, "cpu").admitted()).isTrue();
                failRollback.set(true);
                AcquireResult tenantFull = manager.acquireSlot("t2", rg, "bob", tenant, null, 0, "cpu");
                assertThat(failRollback.get()).isFalse();
                assertThat(tenantFull).isEqualTo(new AcquireResult(false, false, TENANT_QUOTA_FULL, 1, 1, 0, 1L));

                assertThat(manager.acquireSlot("s1", rg, "alice", BI_SPARK, "pool-a", 1, "spark").admitted()).isTrue();
                failRollback.set(true);
                AcquireResult poolFull = manager.acquireSlot("s2", rg, "bob", BI_SPARK, "pool-a", 1, "spark");
                assertThat(failRollback.get()).isFalse();
                assertThat(poolFull).isEqualTo(new AcquireResult(false, false, "POOL_FULL", 1, 1, 0));

                assertThat(manager.getSlotBypassed()).isZero();
                for (String engine : List.of("trino", "spark")) {
                    String active = engine.equals("trino") ? "t1" : "s1";
                    assertThat(redis.zrange(rgSetKey(rg.name(), engine), 0, -1)).containsExactly(active);
                    assertThat(redis.zrange(tenantSetKey("bi", engine), 0, -1)).containsExactly(active);
                    assertThat(redis.zcard(accountSetKey(rg.name(), engine, "bob"))).isZero();
                }
                assertThat(redis.zrange(poolSetKey("pool-a"), 0, -1)).containsExactly("s1");
            });
        }
        finally {
            server.stop();
        }
    }

    @Test
    void failOpenPartialAcquireFailureCleansUpEarlierDimensions()
    {
        withRedis(redis -> {
            var rg = group(10, 5, null);
            redis.set(poolSetKey("broken_failopen"), "wrong-type");
            AcquireResult result = manager.acquireSlot("p_fo", rg, "alice", BI_SPARK, "broken_failopen", 5, "spark");
            assertThat(result.admitted()).isTrue();
            assertThat(result.bypassed()).isTrue();
            assertThat(manager.getSlotBypassed()).isEqualTo(1);
            // Best-effort cleanup removed earlier dimensions so the bypassed request does not leak slots
            assertThat(redis.zcard(rgSetKey("rg_default", "spark"))).isZero();
            assertThat(redis.zcard(accountSetKey("rg_default", "spark", "alice"))).isZero();
            assertThat(redis.zcard(tenantSetKey("bi", "spark"))).isZero();
            assertThat(redis.exists(slotKey("p_fo", true))).isFalse();
        });
    }

    // Run the script on the server first; interrupt only its reply or interleave another caller before returning it.
    private static Jedis afterReply(Jedis redis, List<String> keys, Runnable action)
    {
        AtomicBoolean first = new AtomicBoolean(true);
        Answer<Object> delegate = delegatesTo(redis);
        return mock(Jedis.class, call -> {
            Object reply = delegate.answer(call);
            if (call.getMethod().getName().startsWith("eval") && keys.equals(call.getArgument(1)) && first.getAndSet(false)) {
                action.run();
            }
            return reply;
        });
    }

    @Test
    void failedPartialRenewalRetriesImmediatelyAndOnlySuccessStartsThe55SecondWindow()
    {
        withRedis(redis -> {
            assertThat(manager.acquireSlot("p", group(1, 1, null), "alice", BI_SPARK, "pool-a", 1, "spark")).isEqualTo(AcquireResult.admittedResult());
            manager.bindSlot("p", "q");
            List<String> firstSets = groupKeys("rg_default", "alice", "spark");
            List<String> sets = List.of(firstSets.get(0), firstSets.get(1), tenantSetKey("bi", "spark"), poolSetKey("pool-a"));
            long now = Instant.now().getEpochSecond();
            for (String set : sets) {
                redis.zadd(set, now + 30, "q");
            }
            Jedis interrupted = afterReply(redis, firstSets, () -> { throw new JedisConnectionException("reply lost"); });
            // The test owns the underlying client; keep it for inspecting Redis after the simulated disconnect.
            doNothing().when(interrupted).close();
            manager.renewSlotDebounced("q", () -> interrupted);
            assertThat(redis.zscore(firstSets.getFirst(), "q")).isGreaterThan(now + 300.0);
            assertThat(redis.zscore(poolSetKey("pool-a"), "q")).isEqualTo(now + 30.0);

            tickerNanos.addAndGet(TimeUnit.SECONDS.toNanos(4));
            manager.renewSlotDebounced("q");
            for (String set : sets) {
                assertThat(redis.zscore(set, "q")).as(set).isGreaterThan(now + 300.0);
            }
            redis.zadd(poolSetKey("pool-a"), now + 30, "q");
            tickerNanos.addAndGet(TimeUnit.SECONDS.toNanos(54));
            manager.renewSlotDebounced("q");
            assertThat(redis.zscore(poolSetKey("pool-a"), "q")).isEqualTo(now + 30.0);
            tickerNanos.addAndGet(TimeUnit.SECONDS.toNanos(1));
            manager.renewSlotDebounced("q");
            assertThat(redis.zscore(poolSetKey("pool-a"), "q")).isGreaterThan(now + 300.0);
        });
    }

    @Test
    void overlappingHeartbeatsDoNotWaitForOrDuplicateTheRedisOperation()
    {
        withRedis(redis -> {
            assertThat(manager.acquireSlot("p", group(1, 1, null), "alice", BI_TRINO, null, 0, "cpu")).isEqualTo(AcquireResult.admittedResult());
            manager.bindSlot("p", "q");
            Jedis borrowed = mock(Jedis.class, delegatesTo(redis));
            doNothing().when(borrowed).close();
            CompletableFuture<Void> entered = new CompletableFuture<>();
            CompletableFuture<Void> resume = new CompletableFuture<>();
            try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
                var leader = CompletableFuture.runAsync(() -> manager.renewSlotDebounced("q", () -> {
                    entered.complete(null);
                    resume.join();
                    return borrowed;
                }), callers);
                try {
                    entered.orTimeout(5, TimeUnit.SECONDS).join();
                    CompletableFuture.runAsync(() -> manager.renewSlotDebounced("q", () -> {
                        throw new AssertionError("a concurrent heartbeat borrowed a second Redis connection");
                    }), callers).orTimeout(5, TimeUnit.SECONDS).join();
                }
                finally {
                    resume.complete(null);
                }
                leader.orTimeout(5, TimeUnit.SECONDS).join();
            }
        });
    }

    @Test
    void theRecordHoldsOnlyTheFieldsThatApply()
    {
        // LLD 3.2: rg and acct always; tenant and engine (lowercase, the key suffix) for Trino and Spark; pool for Spark
        withRedis(redis -> {
            assertThat(manager.acquireSlot("p1", group(10, 3, null), "alice", BI_TRINO, null, 0, "cpu").admitted()).isTrue();
            assertThat(redis.hgetAll(slotKey("p1", true))).containsExactlyInAnyOrderEntriesOf(Map.of(
                    "rg", "rg_default", "acct", "alice", "rgEngine", "trino", "tenant", "bi", "engine", "trino"));
            manager.bindSlot("p1", "q1");
            assertThat(redis.hgetAll(slotKey("q1", false))).containsExactlyInAnyOrderEntriesOf(Map.of(
                    "rg", "rg_default", "acct", "alice", "rgEngine", "trino", "tenant", "bi", "engine", "trino"));

            // An extension database has no tenant quota and no pool
            assertThat(manager.acquireSlot("p2", group(10, 3, null), "alice", null, null, 0, "none").admitted()).isTrue();
            assertThat(redis.hgetAll(slotKey("p2", true))).containsExactlyInAnyOrderEntriesOf(Map.of("rg", "rg_default", "acct", "alice", "rgEngine", "db"));
            manager.bindSlot("p2", "q2");
            assertThat(manager.releaseSlot("q2", false)).isTrue();
            assertThat(redis.keys("uqp:conc:tenant_z:*")).containsExactly("uqp:conc:tenant_z:{bi}:trino");
            assertThat(redis.zrange(tenantSetKey("bi", "trino"), 0, -1)).containsExactly("q1");
        });
    }

    @Test
    void theTenantQuotaIsPerTenantAndPerEngine()
    {
        // E7: a tenant at its Trino quota is refused with TENANT_QUOTA_FULL; its Spark queries and other tenants run on
        withRedis(redis -> {
            TenantQuota biTwo = new TenantQuota("bi", "trino", 2);
            assertThat(manager.acquireSlot("p1", group(10, 5, null), "alice", biTwo, null, 0, "cpu").admitted()).isTrue();
            assertThat(manager.acquireSlot("p2", group(10, 5, null), "bob", biTwo, null, 0, "cpu").admitted()).isTrue();
            AcquireResult full = manager.acquireSlot("p3", group(10, 5, null), "carol", biTwo, null, 0, "cpu");
            assertThat(full.admitted()).isFalse();
            assertThat(full.reason()).isEqualTo(TENANT_QUOTA_FULL);
            assertThat(full.current()).isEqualTo(2);
            assertThat(full.limit()).isEqualTo(2);
            // The refused query left nothing counted: the {rg} step it passed was taken back
            assertThat(redis.zrange(rgSetKey("rg_default", "trino"), 0, -1)).containsExactlyInAnyOrder("p1", "p2");
            assertThat(redis.zcard(accountSetKey("rg_default", "trino", "carol"))).isZero();
            assertThat(redis.exists(slotKey("p3", true))).isFalse();

            assertThat(manager.acquireSlot("s1", group(10, 5, null), "carol", new TenantQuota("bi", "spark", 1), "pool-a", 0, "spark").admitted()).isTrue();
            assertThat(manager.acquireSlot("p4", group(10, 5, null), "carol", new TenantQuota("ops", "trino", 1), null, 0, "cpu").admitted()).isTrue();
            assertThat(manager.tenantUsage("bi")).isEqualTo(Map.of("tenant", "bi", "trinoConcurrency", 2L, "sparkConcurrency", 1L));

            // Released, the quota admits again
            manager.bindSlot("p1", "q1");
            assertThat(manager.releaseSlot("q1", false)).isTrue();
            assertThat(manager.acquireSlot("p5", group(10, 5, null), "carol", biTwo, null, 0, "cpu").admitted()).isTrue();
        });
    }

    @Test
    void aQuotaOfZeroRefusesEveryQuery()
    {
        // LLD 3.3: 0 never means "no limit" for a tenant quota (only for resource-group concurrency)
        withRedis(redis -> {
            AcquireResult refused = manager.acquireSlot("p1", group(0, 0, null), "alice", new TenantQuota("bi", "spark", 0), "pool-a", 0, "spark");
            assertThat(refused.admitted()).isFalse();
            assertThat(refused.reason()).isEqualTo(TENANT_QUOTA_FULL);
            assertThat(refused.current()).isZero();
            assertThat(refused.limit()).isZero();
            for (String set : List.of(rgSetKey("rg_default", "spark"), accountSetKey("rg_default", "spark", "alice"), tenantSetKey("bi", "spark"), poolSetKey("pool-a"))) {
                assertThat(redis.zcard(set)).as(set).isZero();
            }
            assertThat(redis.exists(slotKey("p1", true))).isFalse();
        });
    }

    @Test
    void aMemberWhoseExpiryPassedHoldsNoPlace()
    {
        // LLD 3.2: a member left by a gateway that died is dropped before counting, in every step, so a tenant at its
        // quota is not locked out by queries that no longer run
        withRedis(redis -> {
            List<String> sets = List.of(rgSetKey("rg_default", "spark"), accountSetKey("rg_default", "spark", "alice"), tenantSetKey("bi", "spark"), poolSetKey("pool-a"));
            double expired = (double) (Instant.now().getEpochSecond() - 1);
            for (String set : sets) {
                redis.zadd(set, expired, "lost");
            }
            AcquireResult result = manager.acquireSlot("p1", group(1, 1, null), "alice", new TenantQuota("bi", "spark", 1), "pool-a", 1, "spark");
            assertThat(result.admitted()).isTrue();
            assertThat(result.bypassed()).isFalse();
            for (String set : sets) {
                assertThat(redis.zrange(set, 0, -1)).as(set).containsExactly("p1");
            }
        });
    }

    @Test
    void aFullPoolTakesBackTheGroupAndTenantSteps()
    {
        // LLD 3.3: {rg} -> {tenant} -> {pool}; a later step that refuses undoes the earlier ones
        withRedis(redis -> {
            assertThat(manager.acquireSlot("s1", group(10, 5, null), "alice", BI_SPARK, "pool-a", 1, "spark").admitted()).isTrue();
            AcquireResult full = manager.acquireSlot("s2", group(10, 5, null), "bob", BI_SPARK, "pool-a", 1, "spark");
            assertThat(full.reason()).isEqualTo("POOL_FULL");
            for (String set : List.of(rgSetKey("rg_default", "spark"), "uqp:conc:tenant_z:{bi}:spark", poolSetKey("pool-a"))) {
                assertThat(redis.zrange(set, 0, -1)).as(set).containsExactly("s1");
            }
            assertThat(redis.zcard(accountSetKey("rg_default", "spark", "bob"))).isZero();

            // A refused {rg} step never reaches the tenant's set
            AcquireResult groupFull = manager.acquireSlot("s3", group(1, 5, null), "carol", BI_SPARK, "pool-b", 5, "spark");
            assertThat(groupFull.reason()).isEqualTo("CONCURRENCY_GROUP");
            assertThat(redis.zrange("uqp:conc:tenant_z:{bi}:spark", 0, -1)).containsExactly("s1");
        });
    }

    @Test
    void concurrencyAndPoolLimits()
    {
        withRedis(redis -> {
            ResourceGroupMeta rg = group(10, 2, null);
            assertThat(manager.acquireSlot("p1", rg, "alice", BI_TRINO, null, 0, "cpu").admitted()).isTrue();
            assertThat(manager.acquireSlot("p2", rg, "alice", BI_TRINO, null, 0, "cpu").admitted()).isTrue();
            AcquireResult third = manager.acquireSlot("p3", rg, "alice", BI_TRINO, null, 0, "cpu");
            assertThat(third.admitted()).isFalse();
            assertThat(third.reason()).isEqualTo("CONCURRENCY_ACCOUNT");
            assertThat(third.current()).isEqualTo(2);
            assertThat(third.limit()).isEqualTo(2);
            // Refused at {rg}: the tenant's set holds only the two admitted queries
            assertThat(redis.zrange(tenantSetKey("bi", "trino"), 0, -1)).containsExactlyInAnyOrder("p1", "p2");
            // 0 means no cap for resource-group concurrency (the console stores "no limit" as 0)
            assertThat(manager.acquireSlot("p4", group(0, 0, null), "bob", BI_TRINO, null, 0, "cpu").admitted()).isTrue();

            assertThat(manager.acquireSlot("s1", rg, "carol", BI_SPARK, "pool-a", 1, "spark").admitted()).isTrue();
            AcquireResult full = manager.acquireSlot("s2", rg, "dave", BI_SPARK, "pool-a", 1, "spark");
            assertThat(full.reason()).isEqualTo("POOL_FULL");
            // A pool refusal leaves no pending member counted in the group
            assertThat(redis.zrange(accountSetKey("rg_default", "spark", "dave"), 0, -1)).isEmpty();
            assertThat(redis.zrange(rgSetKey("rg_default", "spark"), 0, -1)).doesNotContain("s2");
        });
    }

    @Test
    void usageRefusalsSayWhenQuotaFreesUp()
    {
        withRedis(redis -> {
            LocalDate today = Instant.now().atOffset(CST).toLocalDate();
            redis.set(rgUsageKey("rg_default", "cpu", today), "1000");
            AcquireResult oneDay = manager.acquireSlot("p1", group(10, 3, 1000L), "alice", BI_TRINO, null, 0, "cpu");
            assertThat(oneDay.reason()).isEqualTo("CPU_1D");
            assertThat(oneDay.daysUntilFree()).isEqualTo(1);
            assertThat(redis.exists(tenantSetKey("bi", "trino"))).isFalse();

            // 7-day window: the oldest day leaving the window tomorrow frees enough
            redis.set(rgUsageKey("rg_default", "cpu", today), "100");
            redis.set(rgUsageKey("rg_default", "cpu", today.minusDays(6)), "900");
            AcquireResult sevenDays = manager.acquireSlot("p2", group7d(1000L), "alice", BI_TRINO, null, 0, "cpu");
            assertThat(sevenDays.reason()).isEqualTo("CPU_7D");
            assertThat(sevenDays.current()).isEqualTo(1000);
            assertThat(sevenDays.daysUntilFree()).isEqualTo(1);

            // A zero limit allows nothing and waiting does not help
            redis.hset(accountUsageKey("rg_default", "cpu", today), "alice", "5");
            AcquireResult zero = manager.acquireSlot("p3", groupAccount1d(0L), "alice", BI_TRINO, null, 0, "cpu");
            assertThat(zero.reason()).isEqualTo("ACCOUNT_CPU_1D");
            assertThat(zero.daysUntilFree()).isZero();
            assertThat(redis.zcard(rgSetKey("rg_default", "trino"))).isZero();

            // Extension databases are not metered
            assertThat(manager.acquireSlot("p4", groupAccount1d(0L), "alice", null, null, 0, "none").admitted()).isTrue();
        });
    }

    @Test
    void aQueryTheMeterSawFinishBeforeTheBindHoldsNoSlot()
    {
        // The meter leaves uqp:done:{queryId} when it finds no slot record yet
        withRedis(redis -> {
            manager.acquireSlot("p1", group(10, 3, null), "alice", BI_TRINO, null, 0, "cpu");
            redis.setex(tombstoneKey("q1"), 60, "1");
            manager.bindSlot("p1", "q1");
            assertThat(redis.zcard(rgSetKey("rg_default", "trino"))).isZero();
            assertThat(redis.zcard(accountSetKey("rg_default", "trino", "alice"))).isZero();
            assertThat(redis.zcard(tenantSetKey("bi", "trino"))).isZero();
            assertThat(redis.exists(slotKey("q1", false))).isFalse();
        });
    }

    @Test
    void theMetersReleaseIsSeenAndARenewalDoesNotUndoIt()
    {
        withRedis(redis -> {
            manager.acquireSlot("p1", group(10, 3, null), "alice", BI_TRINO, null, 0, "cpu");
            manager.bindSlot("p1", "q1");
            // What the meter does on the COMPLETED record: take the slot record, then remove the member from what it names
            assertThat(redis.hmget(slotKey("q1", false), "rg", "acct", "tenant", "engine", "rgEngine"))
                    .containsExactly("rg_default", "alice", "bi", "trino", "trino");
            redis.del(slotKey("q1", false));
            redis.zrem(rgSetKey("rg_default", "trino"), "q1");
            redis.zrem(accountSetKey("rg_default", "trino", "alice"), "q1");
            redis.zrem(tenantSetKey("bi", "trino"), "q1");

            manager.renewSlotDebounced("q1");
            assertThat(redis.zcard(rgSetKey("rg_default", "trino"))).isZero();
            assertThat(redis.zcard(tenantSetKey("bi", "trino"))).isZero();
            assertThat(manager.releaseSlot("q1", false)).isFalse();
        });
    }

    @Test
    void recordsWrittenBeforeTenancyKeepWorking()
    {
        // A pending slot taken by a gateway without tenancy: rg, acct and pool ('' for Trino), no tenant or engine.
        // One HGET per field reads the missing ones as '' (jedis-mock misreads missing HMGET fields).
        withRedis(redis -> {
            double expiry = (double) (Instant.now().getEpochSecond() + 60);
            redis.hset(slotKey("p1", true), Map.of("rg", "rg_default", "acct", "alice", "pool", ""));
            redis.zadd(rgSetKey("rg_default"), expiry, "p1");
            redis.zadd(accountSetKey("rg_default", "alice"), expiry, "p1");
            redis.hset(slotKey("p2", true), Map.of("rg", "rg_default", "acct", "bob", "pool", "pool-a"));
            redis.zadd(rgSetKey("rg_default"), expiry, "p2");
            redis.zadd(accountSetKey("rg_default", "bob"), expiry, "p2");
            redis.zadd(poolSetKey("pool-a"), expiry, "p2");

            manager.bindSlot("p1", "q1");
            manager.bindSlot("p2", "q2");
            assertThat(redis.hgetAll(slotKey("q1", false))).containsExactlyInAnyOrderEntriesOf(Map.of("rg", "rg_default", "acct", "alice"));
            assertThat(redis.hgetAll(slotKey("q2", false))).containsExactlyInAnyOrderEntriesOf(Map.of("rg", "rg_default", "acct", "bob", "pool", "pool-a"));
            assertThat(redis.zrange(rgSetKey("rg_default"), 0, -1)).containsExactlyInAnyOrder("q1", "q2");
            assertThat(redis.zrange(poolSetKey("pool-a"), 0, -1)).containsExactly("q2");
            manager.renewSlotDebounced("q2");
            assertThat(manager.releaseSlot("q1", false)).isTrue();
            assertThat(manager.releaseSlot("q2", false)).isTrue();
            assertThat(redis.zcard(rgSetKey("rg_default"))).isZero();
            assertThat(redis.zcard(poolSetKey("pool-a"))).isZero();
            assertThat(redis.keys("uqp:conc:tenant_z:*")).isEmpty();
        });
    }

    @Test
    void everyRecordFieldIsReadOnItsOwn()
    {
        // One HGET per field, as uqp-usage-meter does: an empty or missing field never moves the fields after it
        withRedis(redis -> {
            double expiry = (double) (Instant.now().getEpochSecond() + 60);
            redis.hset(slotKey("p1", true), Map.of("rg", "rg_default", "acct", "alice", "pool", "", "tenant", "", "engine", "trino"));
            redis.zadd(rgSetKey("rg_default"), expiry, "p1");
            redis.zadd(accountSetKey("rg_default", "alice"), expiry, "p1");
            redis.hset(slotKey("p2", true), Map.of("rg", "rg_default", "acct", "bob", "engine", "spark", "pool", "pool-a"));
            redis.zadd(poolSetKey("pool-a"), expiry, "p2");

            manager.bindSlot("p1", "q1");
            manager.bindSlot("p2", "q2");
            // A tenant without an engine, or an engine without a tenant, names no tenant set
            assertThat(redis.hgetAll(slotKey("q1", false))).containsExactlyInAnyOrderEntriesOf(Map.of("rg", "rg_default", "acct", "alice"));
            assertThat(redis.hgetAll(slotKey("q2", false))).containsExactlyInAnyOrderEntriesOf(Map.of("rg", "rg_default", "acct", "bob", "pool", "pool-a"));
            assertThat(redis.keys("uqp:conc:tenant_z:*")).isEmpty();
            assertThat(redis.zrange(poolSetKey("pool-a"), 0, -1)).containsExactly("q2");
            assertThat(manager.releaseSlot("q1", false)).isTrue();
            assertThat(manager.releaseSlot("q2", false)).isTrue();
            assertThat(redis.zcard(rgSetKey("rg_default"))).isZero();
            assertThat(redis.zcard(poolSetKey("pool-a"))).isZero();
        });
    }

    @Test
    void tenantUsageCountsOnlyQueriesStillRunning()
    {
        // GET /uqp/v1/usage?tenant=: a member whose expiry has passed (a gateway that died) does not count
        withRedis(redis -> {
            double now = (double) Instant.now().getEpochSecond();
            redis.zadd(tenantSetKey("bi", "trino"), now + 300, "q1");
            redis.zadd(tenantSetKey("bi", "trino"), now + 30, "p1");
            redis.zadd(tenantSetKey("bi", "trino"), now - 1, "lost");
            redis.zadd(tenantSetKey("bi", "spark"), now + 300, "q2");
            redis.zadd(tenantSetKey("ops", "spark"), now + 300, "q3");
            assertThat(manager.tenantUsage("bi")).isEqualTo(Map.of("tenant", "bi", "trinoConcurrency", 2L, "sparkConcurrency", 1L));
            assertThat(manager.tenantUsage("nobody")).isEqualTo(Map.of("tenant", "nobody", "trinoConcurrency", 0L, "sparkConcurrency", 0L));
            // A read: nothing is removed
            assertThat(redis.zcard(tenantSetKey("bi", "trino"))).isEqualTo(3);
        });
    }

    @Test
    void resetDoesNotChangeTheNextReleaseOrOneDayQuotaReply()
    {
        withRedis(redis -> {
            LocalDate today = Instant.now().atOffset(CST).toLocalDate();
            String day = rgUsageKey("rg_default", "cpu", today);
            redis.set(day, "100");
            assertThat(manager.resetUsage("rg_default", "", "cpu", 1)).isEqualTo(100);

            assertThat(manager.acquireSlot("p1", group(10, 3, null), "alice", BI_TRINO, null, 0, "cpu").admitted()).isTrue();
            manager.bindSlot("p1", "q1");
            assertThat(manager.releaseSlot("q1", false)).isTrue();
            assertThat(redis.exists(slotKey("q1", false))).isFalse();

            redis.set(day, "100");
            AcquireResult denied = manager.acquireSlot("p2", group(10, 3, 100L), "alice", BI_TRINO, null, 0, "cpu");
            assertThat(denied.reason()).isEqualTo("CPU_1D");
            assertThat(denied.daysUntilFree()).isEqualTo(1);
        });
    }

    @Test
    void resetReturnsExactSignedLongsAndChecksOnlyTheFinalSum()
    {
        withRedis(redis -> {
            List<String> keys = List.of("d1:{reset}", "d2:{reset}", "d3:{reset}", "h1:{reset}", "h2:{reset}", "h3:{reset}");
            for (long amount : List.of(Long.MIN_VALUE, Long.MAX_VALUE, 9_007_199_254_740_993L, -9_007_199_254_740_993L, 0L)) {
                redis.set(keys.getFirst(), Long.toString(amount));
                assertThat(RedisQuotaManager.resetUsage(redis, keys, "", 3)).isEqualTo(amount);
                assertThat(redis.exists(keys.getFirst())).isFalse();
            }
            // The first two buckets overflow a long; the third cancels the excess before the result is returned.
            for (long bound : List.of(Long.MIN_VALUE, Long.MAX_VALUE)) {
                redis.hset(keys.get(3), Map.of("alice", Long.toString(bound), "bob", "3"));
                redis.hset(keys.get(4), "alice", Long.toString(Long.signum(bound)));
                redis.hset(keys.get(5), "alice", Long.toString(-Long.signum(bound)));
                assertThat(RedisQuotaManager.resetUsage(redis, keys.subList(3, 6), "alice", 0)).isEqualTo(bound);
                assertThat(redis.hgetAll(keys.get(3))).containsExactlyEntriesOf(Map.of("bob", "3"));
            }
        });
    }

    @Test
    void resetDataErrorsPreserveEveryEarlierKeyAndField()
    {
        withRedis(redis -> {
            List<String> keys = List.of("d1:{reset}", "d2:{reset}", "h1:{reset}", "h2:{reset}");
            redis.set(keys.getFirst(), "9");
            redis.hset(keys.get(2), Map.of("alice", "7", "bob", "2"));
            for (String bad : List.of("1e3", "+1", "01", "-0", "9223372036854775808", "-9223372036854775809", Long.toString(Long.MAX_VALUE))) {
                redis.set(keys.get(1), bad);
                assertThatThrownBy(() -> RedisQuotaManager.resetUsage(redis, keys, "", 2)).isInstanceOf(RedisQuotaManager.ResetDataException.class);
                assertThat(redis.get(keys.getFirst())).isEqualTo("9");
                assertThat(redis.get(keys.get(1))).isEqualTo(bad);
                assertThat(redis.hgetAll(keys.get(2))).containsExactlyInAnyOrderEntriesOf(Map.of("alice", "7", "bob", "2"));
            }
            redis.set(keys.getFirst(), "-1");
            redis.set(keys.get(1), Long.toString(Long.MIN_VALUE));
            assertThatThrownBy(() -> RedisQuotaManager.resetUsage(redis, keys, "", 2)).isInstanceOf(RedisQuotaManager.ResetDataException.class);
            assertThat(redis.get(keys.getFirst())).isEqualTo("-1");
            redis.set(keys.get(1), "0");
            redis.set(keys.get(3), "wrong hash type");
            assertThatThrownBy(() -> RedisQuotaManager.resetUsage(redis, keys, "", 2)).isInstanceOf(RedisQuotaManager.ResetDataException.class);
            assertThat(redis.get(keys.getFirst())).isEqualTo("-1");
            assertThat(redis.get(keys.get(3))).isEqualTo("wrong hash type");
            assertThatThrownBy(() -> RedisQuotaManager.resetUsage(redis, keys.subList(2, 4), "alice", 0))
                    .isInstanceOf(RedisQuotaManager.ResetDataException.class);
            assertThat(redis.hget(keys.get(2), "alice")).isEqualTo("7");
            redis.del(keys.get(3));
            redis.hset(keys.get(3), "alice", "bad");
            assertThatThrownBy(() -> RedisQuotaManager.resetUsage(redis, keys.subList(2, 4), "alice", 0))
                    .isInstanceOf(RedisQuotaManager.ResetDataException.class);
            assertThat(redis.hgetAll(keys.get(2))).containsExactlyInAnyOrderEntriesOf(Map.of("alice", "7", "bob", "2"));
        });
    }

    @Test
    void lostResetReplyDoesNotReplayTheMutation()
    {
        withRedis(redis -> {
            List<String> keys = List.of("day:{reset}", "accounts:{reset}");
            redis.set(keys.getFirst(), "100");
            Jedis lost = afterReply(redis, keys, () -> {
                assertThat(redis.exists(keys.getFirst())).isFalse();
                redis.incrBy(keys.getFirst(), 3);
                throw new JedisConnectionException("reply lost");
            });
            assertThatThrownBy(() -> RedisQuotaManager.resetUsage(lost, keys, "", 1)).isInstanceOf(RedisQuotaManager.ResetUnconfirmedException.class);
            assertThat(redis.get(keys.getFirst())).isEqualTo("3");
        });
    }

    @Test
    void perEngineResourceGroupConcurrencyIsIsolatedAndReportedInQueryUsage()
    {
        withRedis(redis -> {
            ResourceGroupMeta rg = new ResourceGroupMeta(
                    "rg_default",
                    "bi",
                    true,
                    10,
                    4,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    "adhoc",
                    "pool-a",
                    1,
                    1,
                    2,
                    1,
                    3,
                    2);

            // Trino hits its RG concurrency cap of 1
            assertThat(manager.acquireSlot("pt1", rg, "alice", BI_TRINO, null, 0, "cpu").admitted()).isTrue();
            AcquireResult trinoFull = manager.acquireSlot("pt2", rg, "bob", BI_TRINO, null, 0, "cpu");
            assertThat(trinoFull.admitted()).isFalse();
            assertThat(trinoFull.reason()).isEqualTo("CONCURRENCY_GROUP");
            assertThat(trinoFull.current()).isEqualTo(1);
            assertThat(trinoFull.limit()).isEqualTo(1);

            // Spark is NOT blocked by Trino being full, and enforces its own per-account (1) and group (2) caps
            assertThat(manager.acquireSlot("ps1", rg, "alice", BI_SPARK, "pool-a", 10, "spark").admitted()).isTrue();
            AcquireResult sparkAcctFull = manager.acquireSlot("ps2", rg, "alice", BI_SPARK, "pool-a", 10, "spark");
            assertThat(sparkAcctFull.admitted()).isFalse();
            assertThat(sparkAcctFull.reason()).isEqualTo("CONCURRENCY_ACCOUNT");
            assertThat(sparkAcctFull.current()).isEqualTo(1);
            assertThat(sparkAcctFull.limit()).isEqualTo(1);
            assertThat(manager.acquireSlot("ps3", rg, "bob", BI_SPARK, "pool-a", 10, "spark").admitted()).isTrue();
            AcquireResult sparkGroupFull = manager.acquireSlot("ps4", rg, "carol", BI_SPARK, "pool-a", 10, "spark");
            assertThat(sparkGroupFull.admitted()).isFalse();
            assertThat(sparkGroupFull.reason()).isEqualTo("CONCURRENCY_GROUP");
            assertThat(sparkGroupFull.current()).isEqualTo(2);
            assertThat(sparkGroupFull.limit()).isEqualTo(2);

            // DB proxy is NOT blocked by Trino or Spark being full, and enforces its own caps (3 group, 2 per-account)
            assertThat(manager.acquireSlot("pd1", rg, "alice", null, null, 0, "none").admitted()).isTrue();
            assertThat(manager.acquireSlot("pd2", rg, "alice", null, null, 0, "none").admitted()).isTrue();
            AcquireResult dbAcctFull = manager.acquireSlot("pd3", rg, "alice", null, null, 0, "none");
            assertThat(dbAcctFull.admitted()).isFalse();
            assertThat(dbAcctFull.reason()).isEqualTo("CONCURRENCY_ACCOUNT");
            assertThat(dbAcctFull.current()).isEqualTo(2);
            assertThat(dbAcctFull.limit()).isEqualTo(2);

            // Simulate a rolling-upgrade pre-existing legacy slot and an expired legacy entry
            long now = Instant.now().getEpochSecond();
            redis.zadd(rgSetKey("rg_default"), (double) (now + 300), "q_legacy");
            redis.zadd(rgSetKey("rg_default"), (double) (now - 10), "q_expired");
            redis.zadd(accountSetKey("rg_default", "alice"), (double) (now + 300), "q_legacy");
            redis.zadd(accountSetKey("rg_default", "alice"), (double) (now - 10), "q_expired");

            Map<String, Object> usage = manager.queryUsage("rg_default", "alice", null, rg);
            assertThat(usage)
                    .containsEntry("trinoGroupConcurrency", 1L)
                    .containsEntry("sparkGroupConcurrency", 2L)
                    .containsEntry("dbGroupConcurrency", 2L)
                    .containsEntry("groupConcurrency", 6L)
                    .containsEntry("trinoGroupConcurrencyLimit", 1)
                    .containsEntry("sparkGroupConcurrencyLimit", 2)
                    .containsEntry("dbGroupConcurrencyLimit", 3)
                    .containsEntry("groupConcurrencyLimit", 10)
                    .containsEntry("trinoAccountConcurrency", 1L)
                    .containsEntry("sparkAccountConcurrency", 1L)
                    .containsEntry("dbAccountConcurrency", 2L)
                    .containsEntry("accountConcurrency", 5L)
                    .containsEntry("trinoAccountConcurrencyLimit", 1)
                    .containsEntry("sparkAccountConcurrencyLimit", 1)
                    .containsEntry("dbAccountConcurrencyLimit", 2);
            @SuppressWarnings("unchecked")
            List<String> activeIds = (List<String>) usage.get("activeQueryIds");
            assertThat(activeIds).containsExactlyInAnyOrder("pt1", "ps1", "ps3", "pd1", "pd2", "q_legacy");

            // Bind and release the Trino slot: Trino opens again while Spark and DB stay active
            manager.bindSlot("pt1", "qt1");
            assertThat(manager.releaseSlot("qt1", false)).isTrue();
            assertThat(manager.acquireSlot("pt3", rg, "bob", BI_TRINO, null, 0, "cpu").admitted()).isTrue();
            assertThat(redis.zcard(rgSetKey("rg_default", "spark"))).isEqualTo(2);
            assertThat(redis.zcard(rgSetKey("rg_default", "db"))).isEqualTo(2);
        });
    }

    @Test
    void resetAndUsageRead()
    {
        withRedis(redis -> {
            LocalDate today = Instant.now().atOffset(CST).toLocalDate();
            redis.set(rgUsageKey("rg_default", "cpu", today), "700");
            redis.hset(accountUsageKey("rg_default", "cpu", today), Map.of("alice", "300", "bob", "400"));
            redis.hset(accountUsageKey("rg_default", "cpu", today.minusDays(1)), "alice", "50");

            Map<String, Object> usage = manager.queryUsage("rg_default", "alice", null, null);
            assertThat(usage).containsEntry("cpu1dMs", 700L).containsEntry("account_cpu1dMs", 300L).containsEntry("account_cpu7dMs", 350L);

            assertThat(manager.resetUsage("rg_default", "alice", "cpu", 7)).isEqualTo(350);
            assertThat(redis.hget(accountUsageKey("rg_default", "cpu", today), "bob")).isEqualTo("400");
            assertThat(redis.get(rgUsageKey("rg_default", "cpu", today))).isEqualTo("700");

            assertThat(manager.resetUsage("rg_default", "", "cpu", 1)).isEqualTo(700);
            assertThat(redis.exists(rgUsageKey("rg_default", "cpu", today))).isFalse();
            assertThat(redis.exists(accountUsageKey("rg_default", "cpu", today))).isFalse();
        });
    }

    // A real Redis when UQP_TEST_REDIS is set, else an in-process one, so the scripts are checked in every build
    private void withRedis(Consumer<Jedis> test)
    {
        withRedis(Clock.fixed(Instant.now(), ZoneOffset.UTC), test);
    }

    private void withRedis(Clock clock, Consumer<Jedis> test)
    {
        String address = System.getenv("UQP_TEST_REDIS");
        if (address != null && !address.isBlank()) {
            runAgainst(URI.create("redis://" + address + "/0"), test);
            return;
        }
        RedisServer server = RedisServer.newRedisServer().setClock(clock);
        try {
            server.start();
            runAgainst(URI.create("redis://127.0.0.1:" + server.getBindPort() + "/0"), test);
        }
        catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        finally {
            try {
                server.stop();
            }
            catch (IOException _) {
                // The server is per test; a failed stop only leaks a listener until the JVM exits
            }
        }
    }

    private void runAgainst(URI uri, Consumer<Jedis> test)
    {
        try (Jedis redis = new Jedis(uri.getHost(), uri.getPort(), 15_000)) {
            redis.flushDB();
            // Pre-warm jedis-mock's Lua engine outside the test command timeout to eliminate cold-start flakes
            redis.eval("return 1", 0);
            manager = new RedisQuotaManager(UqpConfig.fromProperties(Map.of("uqp.redis.uri", uri.toString(), "uqp.redis.timeout", "10s")), tickerNanos::get);
            manager.start();
            test.accept(redis);
        }
    }

    private static void assertSameSlot(List<String> keys)
    {
        int slot = JedisClusterCRC16.getSlot(keys.getFirst());
        assertThat(keys).allSatisfy(key -> assertThat(JedisClusterCRC16.getSlot(key)).as(key).isEqualTo(slot));
    }

    private static ResourceGroupMeta group(int maxConcurrency, int maxPerAccount, Long cpu1dMs)
    {
        return new ResourceGroupMeta(
                "rg_default",
                "bi",
                true,
                maxConcurrency,
                maxPerAccount,
                cpu1dMs,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                "adhoc",
                "pool-a");
    }

    private static ResourceGroupMeta group7d(Long cpu7dMs)
    {
        return new ResourceGroupMeta(
                "rg_default",
                "bi",
                true,
                10,
                3,
                null,
                cpu7dMs,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                "adhoc",
                "pool-a");
    }

    private static ResourceGroupMeta groupAccount1d(Long accountCpu1dMs)
    {
        return new ResourceGroupMeta(
                "rg_default",
                "bi",
                true,
                10,
                3,
                null,
                null,
                accountCpu1dMs,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                "adhoc",
                "pool-a");
    }
}
