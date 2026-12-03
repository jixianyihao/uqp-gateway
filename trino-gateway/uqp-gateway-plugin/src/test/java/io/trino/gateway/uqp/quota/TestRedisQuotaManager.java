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
import io.trino.gateway.uqp.config.UqpConfig;
import io.trino.gateway.uqp.config.UqpModels.ResourceGroupMeta;
import io.trino.gateway.uqp.quota.RedisQuotaManager.AcquireResult;
import io.trino.gateway.uqp.quota.RedisQuotaManager.SlotRef;
import io.trino.gateway.uqp.quota.RedisQuotaManager.TenantQuota;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.util.JedisClusterCRC16;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static io.trino.gateway.uqp.quota.RedisQuotaManager.TENANT_QUOTA_FULL;
import static io.trino.gateway.uqp.quota.RedisQuotaManager.accountSetKey;
import static io.trino.gateway.uqp.quota.RedisQuotaManager.accountUsageKey;
import static io.trino.gateway.uqp.quota.RedisQuotaManager.acquireKeys;
import static io.trino.gateway.uqp.quota.RedisQuotaManager.groupKeys;
import static io.trino.gateway.uqp.quota.RedisQuotaManager.poolSetKey;
import static io.trino.gateway.uqp.quota.RedisQuotaManager.rgSetKey;
import static io.trino.gateway.uqp.quota.RedisQuotaManager.rgUsageKey;
import static io.trino.gateway.uqp.quota.RedisQuotaManager.setKeys;
import static io.trino.gateway.uqp.quota.RedisQuotaManager.slotKey;
import static io.trino.gateway.uqp.quota.RedisQuotaManager.tenantSetKey;
import static io.trino.gateway.uqp.quota.RedisQuotaManager.tombstoneKey;
import static org.assertj.core.api.Assertions.assertThat;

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
        assertThat(accountSetKey("rg_default", "alice")).isEqualTo("uqp:conc:acct_z:{rg_default}:alice");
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
        // UQP-GW-21: Redis Cluster refuses a script whose keys span hash slots
        assertSameSlot(acquireKeys("rg_default", "alice", "cpu", DAY));
        assertSameSlot(acquireKeys("rg-vip.team", "svc_etl_orders", "spark", DAY));
        assertSameSlot(groupKeys("rg_default", "bob"));
        assertSameSlot(List.of(slotKey("20261202_101010_00001_abcde", false), tombstoneKey("20261202_101010_00001_abcde")));
        // A tenant's two sets share its {tenant} slot; every step of a slot touches one slot only
        assertSameSlot(List.of(tenantSetKey("bi", "trino"), tenantSetKey("bi", "spark")));
        for (List<String> sets : setKeys(new SlotRef("rg_default", "alice", "bi", "spark", "pool-a"))) {
            assertSameSlot(sets);
        }
        assertThat(setKeys(new SlotRef("rg_default", "alice", "bi", "spark", "pool-a")))
                .containsExactly(groupKeys("rg_default", "alice"), List.of("uqp:conc:tenant_z:{bi}:spark"), List.of("uqp:conc:pool_z:{pool-a}"));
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
    }

    @Test
    void slotLifecycle()
    {
        withRedis(redis -> {
            // A Spark query counts in its group, its tenant's Spark set and its pool
            assertThat(manager.acquireSlot("p1", group(10, 3, null), "alice", BI_SPARK, "pool-a", 5, "spark").admitted()).isTrue();
            assertThat(redis.zrange(rgSetKey("rg_default"), 0, -1)).containsExactly("p1");
            assertThat(redis.zrange("uqp:conc:tenant_z:{bi}:spark", 0, -1)).containsExactly("p1");
            assertThat(redis.zrange(poolSetKey("pool-a"), 0, -1)).containsExactly("p1");
            assertThat(redis.hgetAll(slotKey("p1", true))).containsExactlyInAnyOrderEntriesOf(Map.of(
                    "rg", "rg_default", "acct", "alice", "tenant", "bi", "engine", "spark", "pool", "pool-a"));

            manager.bindSlot("p1", "q1");
            for (String set : List.of(rgSetKey("rg_default"), accountSetKey("rg_default", "alice"), "uqp:conc:tenant_z:{bi}:spark", poolSetKey("pool-a"))) {
                assertThat(redis.zrange(set, 0, -1)).as(set).containsExactly("q1");
            }
            assertThat(redis.exists(slotKey("p1", true))).isFalse();
            assertThat(redis.hgetAll(slotKey("q1", false))).containsEntry("tenant", "bi").containsEntry("engine", "spark").containsEntry("pool", "pool-a");
            assertThat(redis.ttl(slotKey("q1", false))).isBetween(300L, 360L);

            // A renewal moves every set's score forward, the tenant's included
            redis.zadd("uqp:conc:tenant_z:{bi}:spark", 1, "q1");
            manager.renewSlotDebounced("q1");
            assertThat(redis.zscore("uqp:conc:tenant_z:{bi}:spark", "q1")).isGreaterThan((double) Instant.now().getEpochSecond());

            assertThat(manager.releaseSlot("q1", false)).isTrue();
            assertThat(manager.releaseSlot("q1", false)).isFalse();
            for (String set : List.of(rgSetKey("rg_default"), accountSetKey("rg_default", "alice"), "uqp:conc:tenant_z:{bi}:spark", poolSetKey("pool-a"))) {
                assertThat(redis.zcard(set)).as(set).isZero();
            }
        });
    }

    @Test
    void theRecordHoldsOnlyTheFieldsThatApply()
    {
        // LLD 3.2: rg and acct always; tenant and engine (lowercase, the key suffix) for Trino and Spark; pool for Spark
        withRedis(redis -> {
            manager.acquireSlot("p1", group(10, 3, null), "alice", BI_TRINO, null, 0, "cpu");
            assertThat(redis.hgetAll(slotKey("p1", true))).containsExactlyInAnyOrderEntriesOf(Map.of(
                    "rg", "rg_default", "acct", "alice", "tenant", "bi", "engine", "trino"));
            manager.bindSlot("p1", "q1");
            assertThat(redis.hgetAll(slotKey("q1", false))).containsExactlyInAnyOrderEntriesOf(Map.of(
                    "rg", "rg_default", "acct", "alice", "tenant", "bi", "engine", "trino"));

            // An extension database has no tenant quota and no pool
            manager.acquireSlot("p2", group(10, 3, null), "alice", null, null, 0, "none");
            assertThat(redis.hgetAll(slotKey("p2", true))).containsExactlyInAnyOrderEntriesOf(Map.of("rg", "rg_default", "acct", "alice"));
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
            assertThat(redis.zrange(rgSetKey("rg_default"), 0, -1)).containsExactlyInAnyOrder("p1", "p2");
            assertThat(redis.zcard(accountSetKey("rg_default", "carol"))).isZero();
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
            for (String set : List.of(rgSetKey("rg_default"), accountSetKey("rg_default", "alice"), tenantSetKey("bi", "spark"), poolSetKey("pool-a"))) {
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
            List<String> sets = List.of(rgSetKey("rg_default"), accountSetKey("rg_default", "alice"), tenantSetKey("bi", "spark"), poolSetKey("pool-a"));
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
            for (String set : List.of(rgSetKey("rg_default"), "uqp:conc:tenant_z:{bi}:spark", poolSetKey("pool-a"))) {
                assertThat(redis.zrange(set, 0, -1)).as(set).containsExactly("s1");
            }
            assertThat(redis.zcard(accountSetKey("rg_default", "bob"))).isZero();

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
            assertThat(redis.zrange(accountSetKey("rg_default", "dave"), 0, -1)).isEmpty();
            assertThat(redis.zrange(rgSetKey("rg_default"), 0, -1)).doesNotContain("s2");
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
            assertThat(redis.zcard(rgSetKey("rg_default"))).isZero();

            // Extension databases are not metered
            assertThat(manager.acquireSlot("p4", groupAccount1d(0L), "alice", null, null, 0, "none").admitted()).isTrue();
        });
    }

    @Test
    void aQueryTheMeterSawFinishBeforeTheBindHoldsNoSlot()
    {
        // UQP-GW-10: the meter leaves uqp:done:{queryId} when it finds no slot record yet
        withRedis(redis -> {
            manager.acquireSlot("p1", group(10, 3, null), "alice", BI_TRINO, null, 0, "cpu");
            redis.setex(tombstoneKey("q1"), 60, "1");
            manager.bindSlot("p1", "q1");
            assertThat(redis.zcard(rgSetKey("rg_default"))).isZero();
            assertThat(redis.zcard(accountSetKey("rg_default", "alice"))).isZero();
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
            assertThat(redis.hmget(slotKey("q1", false), "rg", "acct", "tenant", "engine")).containsExactly("rg_default", "alice", "bi", "trino");
            redis.del(slotKey("q1", false));
            redis.zrem(rgSetKey("rg_default"), "q1");
            redis.zrem(accountSetKey("rg_default", "alice"), "q1");
            redis.zrem(tenantSetKey("bi", "trino"), "q1");

            manager.renewSlotDebounced("q1");
            assertThat(redis.zcard(rgSetKey("rg_default"))).isZero();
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
        String address = System.getenv("UQP_TEST_REDIS");
        if (address != null && !address.isBlank()) {
            runAgainst(URI.create("redis://" + address + "/0"), test);
            return;
        }
        RedisServer server = RedisServer.newRedisServer();
        try {
            server.start();
            runAgainst(URI.create("redis://" + server.getHost() + ":" + server.getBindPort() + "/0"), test);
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
        try (Jedis redis = new Jedis(uri)) {
            redis.flushDB();
            manager = new RedisQuotaManager(UqpConfig.fromProperties(Map.of("uqp.redis.uri", uri.toString(), "uqp.redis.timeout", "2s")));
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
