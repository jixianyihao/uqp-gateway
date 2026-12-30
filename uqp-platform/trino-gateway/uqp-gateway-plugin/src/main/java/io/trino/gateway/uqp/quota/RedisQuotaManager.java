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

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import io.airlift.log.Logger;
import io.trino.gateway.uqp.config.RedisPools;
import io.trino.gateway.uqp.config.UqpConfig;
import io.trino.gateway.uqp.config.UqpModels.ResourceGroupMeta;
import jakarta.annotation.Nullable;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.weakref.jmx.MBeanExport;
import org.weakref.jmx.MBeanExporter;
import org.weakref.jmx.Managed;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPoolConfig;
import redis.clients.jedis.exceptions.JedisDataException;
import redis.clients.jedis.exceptions.JedisNoScriptException;
import redis.clients.jedis.util.Pool;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import static io.airlift.concurrent.Threads.daemonThreadsNamed;
import static java.util.Objects.requireNonNull;
import static java.util.concurrent.Executors.newSingleThreadScheduledExecutor;
import static java.util.concurrent.TimeUnit.SECONDS;

/**
 * Redis ZSET concurrency slot manager and O(1) usage reader/resetter for analytic mode.
 * Pagination never writes usage here; usage is asynchronously incremented by uqp-usage-meter from Kafka.
 * <p>
 * Key layout (LLD 3.2, shared with uqp-usage-meter): the braces are Redis Cluster hash tags. Every script call touches
 * only the keys it is given, and they share one hash slot: the query's or pending slot's id, the resource group, the
 * tenant or the Spark pool. Steps that span slots run one after another, in the order {rg}, {tenant}, {pool}
 * (LLD 3.3); a refused step takes back the earlier ones, and each step is idempotent.
 */
public class RedisQuotaManager
{
    private static final Logger log = Logger.get(RedisQuotaManager.class);
    private static final DateTimeFormatter DAY_FMT = DateTimeFormatter.BASIC_ISO_DATE;
    static final int PENDING_TTL_SECONDS = 60;
    static final int QUERY_TTL_SECONDS = 360;
    private static final String EXTRA_SET_TTL = String.valueOf(QUERY_TTL_SECONDS + PENDING_TTL_SECONDS);
    private static final int TOMBSTONE_TTL_SECONDS = 60;
    private static final long WARN_INTERVAL_MS = 30_000;
    public static final String TENANT_QUOTA_FULL = "TENANT_QUOTA_FULL";
    public static final String TENANT_QUOTA_UNAVAILABLE = "TENANT_QUOTA_UNAVAILABLE";
    public static final String QUOTA_UNAVAILABLE = "QUOTA_UNAVAILABLE";
    public static final String POOL_FULL = "POOL_FULL";

    // {rg} KEYS: group set, account set, 7 group day totals (today first), 7 account day totals.
    // ARGV: now, member, account, maxConc, maxAcctConc, meter (cpu|spark|none), rg1d, rg7d, acct1d, acct7d, ttl.
    // Concurrency 0 means no cap. A usage limit below 0 means no limit and 0 allows nothing (the console's meaning).
    // A rejection returns {REJECT, reason, current, limit, days until usage frees enough (0: never)}.
    private static final Script ACQUIRE = new Script("""
            local now = tonumber(ARGV[1])
            redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now)
            redis.call('ZREMRANGEBYSCORE', KEYS[2], '-inf', now)
            local maxConc = tonumber(ARGV[4])
            local conc = redis.call('ZCARD', KEYS[1])
            if maxConc > 0 and conc >= maxConc then
              return {'REJECT', 'CONCURRENCY_GROUP', tostring(conc), tostring(maxConc), '0'}
            end
            local maxAcct = tonumber(ARGV[5])
            local acctConc = redis.call('ZCARD', KEYS[2])
            if maxAcct > 0 and acctConc >= maxAcct then
              return {'REJECT', 'CONCURRENCY_ACCOUNT', tostring(acctConc), tostring(maxAcct), '0'}
            end
            local meter = ARGV[6]
            if meter ~= 'none' then
              local rgDays = {}
              local acctDays = {}
              for i = 1, 7 do
                rgDays[i] = tonumber(redis.call('GET', KEYS[2 + i]) or '0')
                acctDays[i] = tonumber(redis.call('HGET', KEYS[9 + i], ARGV[3]) or '0')
              end
              local prefix = (meter == 'cpu') and 'CPU' or 'SPARK'
              local checks = {
                {prefix .. '_1D', rgDays, 1, tonumber(ARGV[7])},
                {prefix .. '_7D', rgDays, 7, tonumber(ARGV[8])},
                {'ACCOUNT_' .. prefix .. '_1D', acctDays, 1, tonumber(ARGV[9])},
                {'ACCOUNT_' .. prefix .. '_7D', acctDays, 7, tonumber(ARGV[10])}}
              for _, c in ipairs(checks) do
                local days, window, limit = c[2], c[3], c[4]
                if limit >= 0 then
                  local used = 0
                  for i = 1, window do used = used + days[i] end
                  if used >= limit then
                    local wait = 0
                    if limit > 0 then
                      for k = 1, window do
                        local left = 0
                        for i = 1, window - k do left = left + days[i] end
                        if left < limit then
                          wait = k
                          break
                        end
                      end
                    end
                    return {'REJECT', c[1], tostring(used), tostring(limit), tostring(wait)}
                  end
                end
              end
            end
            local exp = now + tonumber(ARGV[11])
            local zttl = math.max(tonumber(ARGV[11]) + 60, 420)
            redis.call('ZADD', KEYS[1], exp, ARGV[2])
            redis.call('EXPIRE', KEYS[1], zttl)
            redis.call('ZADD', KEYS[2], exp, ARGV[2])
            redis.call('EXPIRE', KEYS[2], zttl)
            return {'OK'}
            """);

    // {tenant} KEYS: shared set [, extra total, this account's extra set]. ARGV: now, member, quota, lease,
    // account extra slots, account grant expiry (epoch ms), orphan cleanup TTL, shared extra slots, shared expiry (epoch ms).
    private static final Script ACQUIRE_TENANT = new Script("""
            local now = tonumber(ARGV[1])
            redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now)
            local quota = tonumber(ARGV[3])
            local n = redis.call('ZCARD', KEYS[1])
            if quota <= 0 then
              return {'REJECT', 'TENANT_QUOTA_FULL', tostring(n), tostring(quota), '0', tostring(quota)}
            end
            local sharedExtra = tonumber(ARGV[8])
            local nowMs
            if n >= quota and (sharedExtra > 0 or KEYS[2]) then
              local t = redis.call('TIME')
              nowMs = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
              if sharedExtra > 0 and nowMs < tonumber(ARGV[9]) then
                quota = quota + sharedExtra
              end
            end
            local score = now + tonumber(ARGV[4])
            if n < quota then
              redis.call('ZADD', KEYS[1], score, ARGV[2])
              redis.call('EXPIRE', KEYS[1], math.max(tonumber(ARGV[4]) + 60, 420))
              return {'OK'}
            end
            if KEYS[2] and nowMs < tonumber(ARGV[6]) then
              redis.call('ZREMRANGEBYSCORE', KEYS[2], '-inf', now)
              redis.call('ZREMRANGEBYSCORE', KEYS[3], '-inf', now)
              local used = redis.call('ZCARD', KEYS[3])
              local extra = tonumber(ARGV[5])
              if used < extra then
                for i = 2, 3 do
                  redis.call('ZADD', KEYS[i], score, ARGV[2])
                  redis.call('EXPIRE', KEYS[i], ARGV[7])
                end
                return {'EXTRA'}
              end
              return {'REJECT', 'TENANT_QUOTA_FULL', tostring(n + used), tostring(quota + extra), '0', tostring(quota)}
            end
            return {'REJECT', 'TENANT_QUOTA_FULL', tostring(n), tostring(quota), '0', tostring(quota)}
            """);

    // {pool} KEYS: pool set. ARGV: now, member, maxPoolConc, ttl.
    private static final Script ACQUIRE_POOL = new Script("""
            local now = tonumber(ARGV[1])
            redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now)
            local max = tonumber(ARGV[3])
            local n = redis.call('ZCARD', KEYS[1])
            if max > 0 and n >= max then
              return {'REJECT', 'POOL_FULL', tostring(n), tostring(max), '0'}
            end
            redis.call('ZADD', KEYS[1], now + tonumber(ARGV[4]), ARGV[2])
            redis.call('EXPIRE', KEYS[1], math.max(tonumber(ARGV[4]) + 60, 420))
            return {'OK'}
            """);

    // All four keys share {tenant}; totals are read together across both engine quota types.
    private static final Script TENANT_USAGE = new Script("""
            local function active(key) return redis.call('ZCOUNT', key, ARGV[1], '+inf') end
            return {active(KEYS[1]) + active(KEYS[2]), active(KEYS[3]) + active(KEYS[4])}
            """);

    // {id} KEYS: slot record. ARGV: field, value pairs, then ttl. Only the fields that apply are written (LLD 3.2).
    private static final Script PUT_RECORD = new Script("""
            for i = 1, #ARGV - 1, 2 do redis.call('HSET', KEYS[1], ARGV[i], ARGV[i + 1]) end
            redis.call('EXPIRE', KEYS[1], ARGV[#ARGV])
            return 'OK'
            """);

    // {queryId} KEYS: slot record, tombstone. ARGV as PUT_RECORD. The meter leaves the tombstone when the query
    // finished before this bind.
    private static final Script BIND_RECORD = new Script("""
            if redis.call('EXISTS', KEYS[2]) == 1 or redis.call('HGET', KEYS[1], 'releasing') == '1' then return 'ALREADY_DONE' end
            for i = 1, #ARGV - 1, 2 do redis.call('HSET', KEYS[1], ARGV[i], ARGV[i + 1]) end
            redis.call('EXPIRE', KEYS[1], ARGV[#ARGV])
            return 'OK'
            """);

    // Missing fields in pre-tenancy or pre-engine-split records are empty strings. Read each field separately, as the meter does.
    private static final String READ_FIELDS = """
            if redis.call('EXISTS', KEYS[1]) == 0 then return {} end
            local v = {}
            for i, f in ipairs({'rg', 'acct', 'tenant', 'engine', 'pool', 'tenantExtra', 'rgEngine'}) do v[i] = redis.call('HGET', KEYS[1], f) or '' end
            """;

    // Reads the pending record without deleting it, unless a releaser already owns its cleanup.
    private static final Script READ_PENDING = new Script(READ_FIELDS + """
            if redis.call('HGET', KEYS[1], 'releasing') == '1' then return {} end
            return v
            """);

    // Verifies the bound query record is still active (not released/tombstoned) after ZSET replacement.
    private static final Script CHECK_BOUND = new Script("""
            if redis.call('EXISTS', KEYS[2]) == 1 or redis.call('EXISTS', KEYS[1]) == 0 or redis.call('HGET', KEYS[1], 'releasing') == '1' then
              return 'RELEASED'
            end
            return 'OK'
            """);

    // Deletes the pending record once bound or aborted, unless a releaser already owns it.
    private static final Script DELETE_PENDING = new Script("""
            if redis.call('HGET', KEYS[1], 'releasing') == '1' then return 0 end
            return redis.call('DEL', KEYS[1])
            """);

    private static final Script TOUCH_RECORD = new Script(READ_FIELDS + """
            if redis.call('HGET', KEYS[1], 'releasing') == '1' then return {} end
            redis.call('EXPIRE', KEYS[1], ARGV[1])
            return v
            """);

    // Fence a late bind even when the query record does not exist yet. HSET preserves the original lease TTL.
    private static final Script BEGIN_RELEASE = new Script("""
            if KEYS[2] then redis.call('SET', KEYS[2], '1', 'EX', ARGV[1]) end
            """ + READ_FIELDS + """
            redis.call('HSET', KEYS[1], 'releasing', '1')
            return v
            """);

    // Only the caller that removes the marked record reports a release. Fence late binds on the same query slot.
    private static final Script FINISH_RELEASE = new Script("""
            if redis.call('HGET', KEYS[1], 'releasing') ~= '1' then return 0 end
            if KEYS[2] then redis.call('SET', KEYS[2], '1', 'EX', ARGV[1]) end
            return redis.call('DEL', KEYS[1])
            """);

    // KEYS: sets of one slot. ARGV: old member, new member, new score.
    private static final Script REPLACE_MEMBER = new Script("""
            for i = 1, #KEYS do
              redis.call('ZREM', KEYS[i], ARGV[1])
              redis.call('ZADD', KEYS[i], ARGV[3], ARGV[2])
              if ARGV[4] then redis.call('EXPIRE', KEYS[i], ARGV[4]) end
            end
            return 'OK'
            """);

    // KEYS: sets of one slot. ARGV: member.
    private static final Script REMOVE_MEMBER = new Script("""
            for i = 1, #KEYS do redis.call('ZREM', KEYS[i], ARGV[1]) end
            return 'OK'
            """);

    // KEYS: sets of one slot. ARGV: new score, member. XX: a slot released meanwhile is not brought back.
    private static final Script RENEW_MEMBER = new Script("""
            for i = 1, #KEYS do
              redis.call('ZADD', KEYS[i], 'XX', ARGV[1], ARGV[2])
              if ARGV[3] then redis.call('EXPIRE', KEYS[i], ARGV[3]) end
            end
            return 'OK'
            """);

    // {rg} KEYS: ARGV[2] group day totals, then account day totals. ARGV: account ('' clears the whole group), count.
    private static final Script RESET = new Script("""
            local groupKeys = tonumber(ARGV[2])
            local base = 1000000000
            local high, low = 0, 0
            local function fits(upper, lower, negative)
              return upper < 9223372036 or (upper == 9223372036 and lower <= (negative and 854775808 or 854775807))
            end
            -- Read canonical int64 bytes into two exact numbers, with nine decimal digits in the lower part.
            local function add(value)
              if not value then return true end
              local negative = string.byte(value, 1) == 45
              local first = negative and 2 or 1
              local count = #value - first + 1
              if count < 1 or count > 19 then return false end
              if string.byte(value, first) == 48 then return count == 1 and not negative end
              local upper, lower = 0, 0
              for i = first, #value do
                local digit = string.byte(value, i) - 48
                if digit < 0 or digit > 9 then return false end
                if i <= #value - 9 then upper = upper * 10 + digit
                else lower = lower * 10 + digit end
              end
              if not fits(upper, lower, negative) then return false end
              local sign = negative and -1 or 1
              high, low = high + sign * upper, low + sign * lower
              return true
            end
            -- Preflight the whole window. Whole-group totals already include all accounts; check the account hash type.
            for i, key in ipairs(KEYS) do
              local kind = redis.call('TYPE', key)
              if type(kind) == 'table' then kind = kind.ok end
              local expected = i <= groupKeys and 'string' or 'hash'
              if kind ~= 'none' and kind ~= expected then return {'INVALID_DATA'} end
              local value
              if i <= groupKeys then value = redis.call('GET', key)
              elseif ARGV[1] ~= '' then value = redis.call('HGET', key, ARGV[1]) end
              if not add(value) then return {'INVALID_DATA'} end
            end
            local carry = math.floor(low / base)
            high, low = high + carry, low - carry * base
            local negative = high < 0
            if negative then
              high = -high
              if low > 0 then high, low = high - 1, base - low end
            end
            if not fits(high, low, negative) then return {'INVALID_DATA'} end
            local digits = high == 0 and tostring(low) or tostring(high) .. string.format('%09d', low)
            local cleared = negative and '-' .. digits or digits
            if ARGV[1] == '' then
              redis.call('DEL', unpack(KEYS))
            else
              for _, key in ipairs(KEYS) do redis.call('HDEL', key, ARGV[1]) end
            end
            return {'OK', cleared}
            """);

    /**
     * {@code daysUntilFree}: for a usage rejection, the days until usage still counted falls below the limit
     * (1 is tomorrow), assuming no new usage; 0 when waiting does not help.
     * A tenant rejection also carries the shared limit at the instant Redis decided; the remainder of
     * {@code limit} is the caller's active account-specific capacity.
     */
    public record AcquireResult(boolean admitted, boolean bypassed, String reason, long current, long limit, int daysUntilFree, @Nullable Long sharedLimit)
    {
        public AcquireResult(boolean admitted, boolean bypassed, String reason, long current, long limit, int daysUntilFree)
        {
            this(admitted, bypassed, reason, current, limit, daysUntilFree, null);
        }

        static AcquireResult admittedResult()
        {
            return new AcquireResult(true, false, null, 0, 0, 0);
        }

        static AcquireResult bypassedResult()
        {
            return new AcquireResult(true, true, null, 0, 0, 0);
        }
    }

    /**
     * A tenant's quota on the engine of a query (LLD 3.3): {@code engine} is {@code trino} or {@code spark}, the suffix
     * of the tenant's set and the slot record's {@code engine} field.
     * Account and shared grants expire independently. Only new admissions check their expiry.
     */
    public record TenantQuota(
            String tenant, String engine, int quota, int extraSlots, long extraExpiresAtEpochMillis, boolean requireSlot,
            int sharedExtraSlots, long sharedExtraExpiresAtEpochMillis)
    {
        public TenantQuota(String tenant, String engine, int quota)
        {
            this(tenant, engine, quota, 0, 0, false);
        }

        public TenantQuota(String tenant, String engine, int quota, int extraSlots, long extraExpiresAtEpochMillis, boolean requireSlot)
        {
            this(tenant, engine, quota, extraSlots, extraExpiresAtEpochMillis, requireSlot, 0, 0);
        }

        public TenantQuota
        {
            requireNonNull(tenant, "tenant is null");
            requireNonNull(engine, "engine is null");
            // Zero disables the tenant engine. Losing Redis must never enable it.
            requireSlot = requireSlot || quota <= 0;
        }
    }

    // What a slot is counted in: its resource group (scoped by rgEngine, '' for legacy) and account, its tenant on an engine and its Spark pool ('' for none)
    record SlotRef(String rg, String account, String tenant, String engine, String pool, boolean tenantExtra, String rgEngine)
    {
        SlotRef
        {
            rgEngine = rgEngine == null ? "" : rgEngine;
        }

        SlotRef(String rg, String account, String tenant, String engine, String pool)
        {
            this(rg, account, tenant, engine, pool, false, "");
        }

        boolean hasTenant()
        {
            return !tenant.isEmpty() && !engine.isEmpty();
        }

        // Field, value pairs of the slot record: rg and acct always, rgEngine for per-engine RG concurrency,
        // tenant and engine for Trino and Spark, pool for Spark
        List<String> fields()
        {
            List<String> fields = new ArrayList<>(List.of("rg", rg, "acct", account));
            if (!rgEngine.isEmpty()) {
                fields.addAll(List.of("rgEngine", rgEngine));
            }
            if (hasTenant()) {
                fields.addAll(List.of("tenant", tenant, "engine", engine));
                if (tenantExtra) {
                    fields.addAll(List.of("tenantExtra", "1"));
                }
            }
            if (!pool.isEmpty()) {
                fields.addAll(List.of("pool", pool));
            }
            return fields;
        }
    }

    private final UqpConfig config;
    private final int redisTimeoutMillis;
    private volatile Pool<Jedis> jedisPool;
    private final Cache<String, Boolean> recentRenewals;
    private final Cache<String, String> failedBinds;
    private final ScheduledExecutorService bindRetrier = newSingleThreadScheduledExecutor(daemonThreadsNamed("uqp-bind-retry-%s"));
    private final Set<String> renewalsInFlight = ConcurrentHashMap.newKeySet();
    private final AtomicLong bypassedCounter = new AtomicLong();
    private final AtomicLong lastWarnMs = new AtomicLong();
    private volatile MBeanExport mbeanExport;

    public RedisQuotaManager(UqpConfig config)
    {
        this(config, Ticker.systemTicker());
    }

    RedisQuotaManager(UqpConfig config, Ticker ticker)
    {
        this.config = requireNonNull(config, "config is null");
        redisTimeoutMillis = (int) Math.clamp(config.redisTimeout().toMillis(), 100L, Integer.MAX_VALUE);
        failedBinds = Caffeine.newBuilder()
                .maximumSize(100_000)
                .expireAfterWrite(Duration.ofSeconds(PENDING_TTL_SECONDS))
                .ticker(ticker)
                .build();
        recentRenewals = Caffeine.newBuilder()
                .maximumSize(100_000)
                .expireAfterWrite(Duration.ofSeconds(55))
                .ticker(ticker)
                .build();
    }

    @PostConstruct
    public void start()
    {
        if (config.redisUri().isBlank()) {
            log.info("Redis URI not configured; concurrency/usage limits disabled");
            return;
        }
        JedisPoolConfig poolCfg = new JedisPoolConfig();
        poolCfg.setMaxTotal(64);
        poolCfg.setMaxIdle(16);
        poolCfg.setMinIdle(4);
        poolCfg.setBlockWhenExhausted(true);
        poolCfg.setMaxWait(config.redisTimeout());
        jedisPool = RedisPools.create(config.redisUri(), poolCfg, redisTimeoutMillis);
        bindRetrier.scheduleWithFixedDelay(() -> failedBinds.asMap().entrySet().removeIf(
                entry -> tryBindSlot(entry.getKey(), entry.getValue())), 1, 1, SECONDS);
        try {
            // LLD 9.1: uqp_slot_bypassed_total, scraped through JMX
            mbeanExport = MBeanExporter.withPlatformMBeanServer().exportWithGeneratedName(this);
        }
        catch (RuntimeException e) {
            log.warn(e, "Could not export UQP slot metrics");
        }
    }

    @PreDestroy
    public void stop()
    {
        bindRetrier.shutdownNow();
        MBeanExport export = mbeanExport;
        if (export != null) {
            export.unexport();
        }
        Pool<Jedis> pool = jedisPool;
        if (pool != null) {
            pool.close();
        }
    }

    /**
     * Whether Redis is configured; without it no slot is ever held or released.
     */
    public boolean isEnabled()
    {
        return jedisPool != null;
    }

    /**
     * Takes a pending slot (LLD 3.3 step 1): {rg} (group and account concurrency, 1-day / 7-day usage), then
     * {tenant} for a Trino or Spark query (the tenant's quota on that engine), then {pool} for a Spark query (the pool's
     * total). A quota rejection takes back the preceding steps. When replica confirmation is required,
     * unconfirmed submissions are refused; a pending slot that cannot be cleaned up expires with its lease.
     *
     * @param tenantQuota the tenant's quota on the query's engine; null for an extension database, which has none
     * @param sparkPool the Spark pool of a Spark query, else null
     */
    public AcquireResult acquireSlot(
            String pendingId,
            ResourceGroupMeta rg,
            String account,
            @Nullable TenantQuota tenantQuota,
            @Nullable String sparkPool,
            int maxPoolConc,
            String meter)
    {
        Pool<Jedis> pool = jedisPool;
        boolean protectedTenant = tenantQuota != null && tenantQuota.requireSlot();
        boolean failClosed = protectedTenant || config.redisRequireReplicaAck();
        if (pool == null) {
            return failClosed ? unavailable(protectedTenant) : AcquireResult.bypassedResult();
        }
        long rg1d = "cpu".equals(meter) ? nullToNeg(rg.cpu1dMs()) : ("spark".equals(meter) ? nullToNeg(rg.spark1dMs()) : -1L);
        long rg7d = "cpu".equals(meter) ? nullToNeg(rg.cpu7dMs()) : ("spark".equals(meter) ? nullToNeg(rg.spark7dMs()) : -1L);
        long acct1d = "cpu".equals(meter) ? nullToNeg(rg.accountCpu1dMs()) : ("spark".equals(meter) ? nullToNeg(rg.accountSpark1dMs()) : -1L);
        long acct7d = "cpu".equals(meter) ? nullToNeg(rg.accountCpu7dMs()) : ("spark".equals(meter) ? nullToNeg(rg.accountSpark7dMs()) : -1L);
        String rgEngine = engineOfMeter(meter);
        SlotRef slot = new SlotRef(
                rg.name(),
                account,
                tenantQuota == null ? "" : tenantQuota.tenant(),
                tenantQuota == null ? "" : tenantQuota.engine(),
                sparkPool == null ? "" : sparkPool,
                false,
                rgEngine);
        String now = String.valueOf(Instant.now().getEpochSecond());
        String ttl = String.valueOf(PENDING_TTL_SECONDS);
        boolean attempted = false;
        // Once Redis has refused admission, a rollback or connection close failure cannot change that decision.
        AcquireResult refused = null;
        try (Jedis jedis = pool.getResource()) {
            attempted = true;
            List<?> reply = (List<?>) eval(jedis, ACQUIRE, acquireKeys(rg.name(), account, meter, rgEngine, today()), List.of(
                    now,
                    pendingId,
                    account,
                    String.valueOf(rg.maxConcurrencyFor(rgEngine)),
                    String.valueOf(rg.maxConcurrencyPerAccountFor(rgEngine)),
                    meter,
                    String.valueOf(rg1d),
                    String.valueOf(rg7d),
                    String.valueOf(acct1d),
                    String.valueOf(acct7d),
                    ttl));
            if (isRejection(reply)) {
                refused = rejection(reply);
                return refused;
            }
            if (tenantQuota != null) {
                List<String> keys = new ArrayList<>(List.of(tenantSetKey(slot.tenant(), slot.engine())));
                if (tenantQuota.extraSlots() > 0) {
                    keys.addAll(extraKeys(slot));
                }
                List<?> tenantReply = (List<?>) eval(jedis, ACQUIRE_TENANT, keys,
                        List.of(now, pendingId, String.valueOf(tenantQuota.quota()), ttl, String.valueOf(tenantQuota.extraSlots()),
                                String.valueOf(tenantQuota.extraExpiresAtEpochMillis()), EXTRA_SET_TTL,
                                String.valueOf(tenantQuota.sharedExtraSlots()), String.valueOf(tenantQuota.sharedExtraExpiresAtEpochMillis())));
                if (isRejection(tenantReply)) {
                    refused = rejection(tenantReply);
                    eval(jedis, REMOVE_MEMBER, groupKeys(rg.name(), account, rgEngine), List.of(pendingId));
                    return refused;
                }
                if ("EXTRA".equals(tenantReply.getFirst())) {
                    slot = new SlotRef(slot.rg(), slot.account(), slot.tenant(), slot.engine(), slot.pool(), true, slot.rgEngine());
                }
            }
            if (!slot.pool().isEmpty()) {
                List<?> poolReply = (List<?>) eval(jedis, ACQUIRE_POOL, List.of(poolSetKey(slot.pool())),
                        List.of(now, pendingId, String.valueOf(maxPoolConc), ttl));
                if (isRejection(poolReply)) {
                    refused = rejection(poolReply);
                    // Takes back {rg} and {tenant}
                    removeMembers(jedis, new SlotRef(slot.rg(), slot.account(), slot.tenant(), slot.engine(), "", slot.tenantExtra(), slot.rgEngine()), pendingId);
                    return refused;
                }
            }
            eval(jedis, PUT_RECORD, List.of(slotKey(pendingId, true)), recordArgs(slot, PENDING_TTL_SECONDS));
            // WAIT covers all preceding writes on this physical connection, including every quota dimension.
            if (!config.redisRequireReplicaAck() || jedis.waitReplicas(1, Math.min(redisTimeoutMillis / 2, 1_000)) >= 1) {
                return AcquireResult.admittedResult();
            }
            warnRateLimited("No Redis replica acknowledged the pending quota slot; refusing admission");
        }
        catch (RuntimeException e) {
            if (refused != null) {
                warnRateLimited("Redis cleanup failed after " + refused.reason() + "; retrying pending slot cleanup");
            }
            else if (failClosed) {
                warnRateLimited("Redis could not confirm the pending quota slot (" + e.getClass().getSimpleName() + "); refusing admission");
            }
            else {
                if (attempted) {
                    cleanupUnconfirmed(pool, slot, pendingId, tenantQuota != null && tenantQuota.extraSlots() > 0);
                }
                bypassedCounter.incrementAndGet();
                warnRateLimited("Redis acquire_slot failed (" + e.getMessage() + "); admitting without a slot");
                return AcquireResult.bypassedResult();
            }
        }
        if (attempted) {
            cleanupUnconfirmed(pool, slot, pendingId, tenantQuota != null && tenantQuota.extraSlots() > 0);
        }
        return refused != null ? refused : unavailable(protectedTenant);
    }

    private static AcquireResult unavailable(boolean protectedTenant)
    {
        return new AcquireResult(false, false, protectedTenant ? TENANT_QUOTA_UNAVAILABLE : QUOTA_UNAVAILABLE, 0, 0, 0);
    }

    private static void cleanupUnconfirmed(Pool<Jedis> pool, SlotRef slot, String pendingId, boolean extraPossible)
    {
        // A lost write reply can mean either bucket was selected. The pending id is unique to this submit and
        // has never been forwarded. Attempt each dimension independently; unreachable writes expire with the lease.
        try (Jedis jedis = pool.getResource()) {
            List<List<String>> dimensions = new ArrayList<>();
            dimensions.add(groupKeys(slot.rg(), slot.account(), slot.rgEngine()));
            if (slot.hasTenant()) {
                dimensions.add(List.of(tenantSetKey(slot.tenant(), slot.engine())));
                if (extraPossible) {
                    dimensions.add(extraKeys(slot));
                }
            }
            if (!slot.pool().isEmpty()) {
                dimensions.add(List.of(poolSetKey(slot.pool())));
            }
            for (List<String> keys : dimensions) {
                try {
                    eval(jedis, REMOVE_MEMBER, keys, List.of(pendingId));
                }
                catch (JedisDataException ignored) {
                    // For example, one malformed pool key must not hide successful cleanup of the other dimensions.
                }
            }
            jedis.del(slotKey(pendingId, true));
        }
        catch (RuntimeException ignored) {
            // With Redis unreachable, the pending record and scores are bounded by PENDING_TTL_SECONDS.
        }
    }

    /**
     * A failed bind can be replayed while its pending lease exists, independently of which gateway serves later pages.
     */
    public void bindSlot(String pendingId, String queryId)
    {
        if (jedisPool != null && !tryBindSlot(pendingId, queryId)) {
            failedBinds.put(pendingId, queryId);
        }
    }

    private boolean tryBindSlot(String pendingId, String queryId)
    {
        try (Jedis jedis = jedisPool.getResource()) {
            bindSlot(jedis, pendingId, queryId);
            return true;
        }
        catch (RuntimeException e) {
            warnRateLimited("Redis bind_slot failed for " + queryId + ": " + e.getMessage());
            return false;
        }
    }

    static void bindSlot(Jedis jedis, String pendingId, String queryId)
    {
        String pendingKey = slotKey(pendingId, true);
        SlotRef slot = slotRef(eval(jedis, READ_PENDING, List.of(pendingKey), List.of()));
        if (slot == null) {
            // The pending slot expired or was released meanwhile; nothing is counted for this query
            return;
        }
        // Write uqp:slot:q:{queryId} BEFORE updating ZSETs or removing uqp:slot:p:{pendingId}, so a mid-bind
        // failure can never leave a 6-minute zombie queryId in ZSETs without a releasable slot record.
        List<String> queryKeys = List.of(slotKey(queryId, false), tombstoneKey(queryId));
        Object bound = eval(jedis, BIND_RECORD, queryKeys, recordArgs(slot, QUERY_TTL_SECONDS));
        if ("ALREADY_DONE".equals(String.valueOf(bound))) {
            removeMembers(jedis, slot, pendingId);
            removeMembers(jedis, slot, queryId);
            eval(jedis, DELETE_PENDING, List.of(pendingKey), List.of());
            return;
        }
        String score = String.valueOf(Instant.now().getEpochSecond() + QUERY_TTL_SECONDS);
        for (List<String> sets : setKeys(slot)) {
            eval(jedis, REPLACE_MEMBER, sets, leaseArgs(List.of(pendingId, queryId, score)));
        }
        // If a concurrent releaseSlot(queryId) ran after BIND_RECORD and before REPLACE_MEMBER, clean up queryId
        if ("RELEASED".equals(String.valueOf(eval(jedis, CHECK_BOUND, queryKeys, List.of())))) {
            removeMembers(jedis, slot, queryId);
        }
        eval(jedis, DELETE_PENDING, List.of(pendingKey), List.of());
    }

    public void renewSlotDebounced(String queryId)
    {
        Pool<Jedis> pool = jedisPool;
        if (pool != null) {
            renewSlotDebounced(queryId, pool::getResource);
        }
    }

    void renewSlotDebounced(String queryId, Supplier<Jedis> connection)
    {
        if (recentRenewals.getIfPresent(queryId) != null || !renewalsInFlight.add(queryId)) {
            return;
        }
        try {
            // A preceding renewal may have finished between the cache check and our claim.
            if (recentRenewals.getIfPresent(queryId) != null) {
                return;
            }
            try (Jedis jedis = connection.get()) {
                SlotRef slot = slotRef(eval(jedis, TOUCH_RECORD, List.of(slotKey(queryId, false)), List.of(String.valueOf(QUERY_TTL_SECONDS))));
                if (slot != null) {
                    String score = String.valueOf(Instant.now().getEpochSecond() + QUERY_TTL_SECONDS);
                    for (List<String> sets : setKeys(slot)) {
                        eval(jedis, RENEW_MEMBER, sets, leaseArgs(List.of(score, queryId)));
                    }
                }
            }
            // Redis completed every step (or confirmed that this query has no renewable slot).
            recentRenewals.put(queryId, true);
        }
        catch (RuntimeException e) {
            warnRateLimited("Redis renew_slot failed for " + queryId + ": " + e.getMessage());
        }
        finally {
            renewalsInFlight.remove(queryId);
        }
    }

    /**
     * Releases a query's slot (or a pending slot) at once. Returns whether a slot was held; a Redis failure is thrown.
     */
    public boolean releaseSlot(String id, boolean isPending)
    {
        recentRenewals.invalidate(id);
        Pool<Jedis> pool = jedisPool;
        if (pool == null) {
            return false;
        }
        try (Jedis jedis = pool.getResource()) {
            return releaseSlot(jedis, id, isPending);
        }
    }

    static boolean releaseSlot(Jedis jedis, String id, boolean isPending)
    {
        String record = slotKey(id, isPending);
        List<String> keys = isPending ? List.of(record) : List.of(record, tombstoneKey(id));
        List<String> ttl = List.of(String.valueOf(TOMBSTONE_TTL_SECONDS));
        SlotRef slot = slotRef(eval(jedis, BEGIN_RELEASE, keys, ttl));
        if (slot == null) {
            return false;
        }
        removeMembers(jedis, slot, id);
        return Long.valueOf(1).equals(eval(jedis, FINISH_RELEASE, keys, ttl));
    }

    public Map<String, Object> queryUsage(String rgName, String account, String sparkPool, ResourceGroupMeta rgMeta)
    {
        Pool<Jedis> pool = jedisPool;
        if (pool == null) {
            throw new IllegalStateException("Redis is not configured");
        }
        long now = Instant.now().getEpochSecond();
        LocalDate today = today();
        try (Jedis jedis = pool.getResource()) {
            Map<String, Object> out = new LinkedHashMap<>();
            if (rgName != null && !rgName.isBlank()) {
                long trinoConc = cleanAndCount(jedis, rgSetKey(rgName, "trino"), now);
                long sparkConc = cleanAndCount(jedis, rgSetKey(rgName, "spark"), now);
                long dbConc = cleanAndCount(jedis, rgSetKey(rgName, "db"), now);
                long legacyConc = cleanAndCount(jedis, rgSetKey(rgName), now);
                Set<String> activeIdSet = new LinkedHashSet<>();
                for (String key : List.of(
                        rgSetKey(rgName, "trino"),
                        rgSetKey(rgName, "spark"),
                        rgSetKey(rgName, "db"),
                        rgSetKey(rgName))) {
                    if (activeIdSet.size() >= 100) {
                        break;
                    }
                    for (String id : jedis.zrange(key, 0, 99)) {
                        activeIdSet.add(id);
                        if (activeIdSet.size() >= 100) {
                            break;
                        }
                    }
                }
                out.put("resourceGroup", rgName);
                out.put("trinoGroupConcurrency", trinoConc);
                out.put("sparkGroupConcurrency", sparkConc);
                out.put("dbGroupConcurrency", dbConc);
                out.put("groupConcurrency", trinoConc + sparkConc + dbConc + legacyConc);
                out.put("activeQueryIds", new ArrayList<>(activeIdSet));
                if (rgMeta != null) {
                    out.put("trinoGroupConcurrencyLimit", rgMeta.maxConcurrencyFor("trino"));
                    out.put("sparkGroupConcurrencyLimit", rgMeta.maxConcurrencyFor("spark"));
                    out.put("dbGroupConcurrencyLimit", rgMeta.maxConcurrencyFor("db"));
                    out.put("groupConcurrencyLimit", rgMeta.maxConcurrency());
                }
                for (String meter : List.of("cpu", "spark")) {
                    List<String> rgDays = new ArrayList<>(7);
                    for (int i = 0; i < 7; i++) {
                        rgDays.add(rgUsageKey(rgName, meter, today.minusDays(i)));
                    }
                    List<String> rgVals = jedis.mget(rgDays.toArray(String[]::new));
                    out.put(meter + "1dMs", parseLong(rgVals.getFirst()));
                    out.put(meter + "7dMs", rgVals.stream().mapToLong(RedisQuotaManager::parseLong).sum());
                    if (account != null && !account.isBlank()) {
                        long a1 = parseLong(jedis.hget(accountUsageKey(rgName, meter, today), account));
                        long a7 = 0;
                        for (int i = 0; i < 7; i++) {
                            a7 += parseLong(jedis.hget(accountUsageKey(rgName, meter, today.minusDays(i)), account));
                        }
                        out.put("account_" + meter + "1dMs", a1);
                        out.put("account_" + meter + "7dMs", a7);
                    }
                }
                if (account != null && !account.isBlank()) {
                    long trinoAcctConc = cleanAndCount(jedis, accountSetKey(rgName, "trino", account), now);
                    long sparkAcctConc = cleanAndCount(jedis, accountSetKey(rgName, "spark", account), now);
                    long dbAcctConc = cleanAndCount(jedis, accountSetKey(rgName, "db", account), now);
                    long legacyAcctConc = cleanAndCount(jedis, accountSetKey(rgName, account), now);
                    out.put("account", account);
                    out.put("trinoAccountConcurrency", trinoAcctConc);
                    out.put("sparkAccountConcurrency", sparkAcctConc);
                    out.put("dbAccountConcurrency", dbAcctConc);
                    out.put("accountConcurrency", trinoAcctConc + sparkAcctConc + dbAcctConc + legacyAcctConc);
                    if (rgMeta != null) {
                        out.put("trinoAccountConcurrencyLimit", rgMeta.maxConcurrencyPerAccountFor("trino"));
                        out.put("sparkAccountConcurrencyLimit", rgMeta.maxConcurrencyPerAccountFor("spark"));
                        out.put("dbAccountConcurrencyLimit", rgMeta.maxConcurrencyPerAccountFor("db"));
                    }
                }
            }
            if (sparkPool != null && !sparkPool.isBlank()) {
                String poolZ = poolSetKey(sparkPool);
                jedis.zremrangeByScore(poolZ, Double.NEGATIVE_INFINITY, (double) now);
                out.put("sparkPool", sparkPool);
                out.put("sparkPoolConcurrency", jedis.zcard(poolZ));
            }
            return out;
        }
    }

    /**
     * The tenant's active shared and account-specific queries on each engine, excluding expired leases.
     */
    public Map<String, Object> tenantUsage(String tenant)
    {
        Pool<Jedis> pool = jedisPool;
        if (pool == null) {
            throw new IllegalStateException("Redis is not configured");
        }
        String notExpired = "(" + Instant.now().getEpochSecond();
        try (Jedis jedis = pool.getResource()) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("tenant", tenant);
            List<?> totals = (List<?>) eval(jedis, TENANT_USAGE,
                    List.of(tenantSetKey(tenant, "trino"), tenantExtraSetKey(tenant, "trino"),
                            tenantSetKey(tenant, "spark"), tenantExtraSetKey(tenant, "spark")), List.of(notExpired));
            out.put("trinoConcurrency", totals.get(0));
            out.put("sparkConcurrency", totals.get(1));
            return out;
        }
    }

    public long resetUsage(String rgName, String account, String meter, int days)
    {
        Pool<Jedis> pool = jedisPool;
        if (pool == null) {
            throw new IllegalStateException("Redis is not configured");
        }
        int window = (days <= 1) ? 1 : 7;
        LocalDate today = today();
        boolean wholeGroup = account == null || account.isBlank();
        List<String> keys = new ArrayList<>();
        if (wholeGroup) {
            for (int i = 0; i < window; i++) {
                keys.add(rgUsageKey(rgName, meter, today.minusDays(i)));
            }
        }
        int groupKeys = keys.size();
        for (int i = 0; i < window; i++) {
            keys.add(accountUsageKey(rgName, meter, today.minusDays(i)));
        }
        // A failure to borrow a connection is known to precede the destructive command.
        Jedis jedis = pool.getResource();
        try {
            return resetUsage(jedis, keys, wholeGroup ? "" : account, groupKeys);
        }
        finally {
            try {
                jedis.close();
            }
            catch (RuntimeException e) {
                // Returning the client to its pool cannot change the script outcome or its reply.
                log.warn("Could not return the Redis connection after a usage reset");
            }
        }
    }

    static long resetUsage(Jedis jedis, List<String> keys, String account, int groupKeys)
    {
        try {
            Object result = eval(jedis, RESET, keys, List.of(account, String.valueOf(groupKeys)));
            if (result instanceof List<?> reply) {
                if (reply.equals(List.of("INVALID_DATA"))) {
                    throw new ResetDataException();
                }
                if (reply.size() == 2 && "OK".equals(reply.getFirst()) && reply.get(1) instanceof String amount) {
                    return Long.parseLong(amount);
                }
            }
            throw new IllegalStateException("Unexpected Redis reset reply");
        }
        catch (ResetDataException e) {
            throw e;
        }
        catch (RuntimeException e) {
            throw new ResetUnconfirmedException(e);
        }
    }

    public static final class ResetDataException
            extends RuntimeException {}

    public static final class ResetUnconfirmedException
            extends RuntimeException
    {
        public ResetUnconfirmedException(Throwable cause)
        {
            super(cause);
        }
    }

    /**
     * Submissions admitted without a slot because Redis failed (LLD 9.1 uqp_slot_bypassed_total).
     */
    @Managed
    public long getSlotBypassed()
    {
        return bypassedCounter.get();
    }

    private static void removeMembers(Jedis jedis, SlotRef slot, String member)
    {
        for (List<String> sets : setKeys(slot)) {
            eval(jedis, REMOVE_MEMBER, sets, List.of(member));
        }
    }

    // The record's field, value pairs and then the ttl, as PUT_RECORD and BIND_RECORD take them
    private static List<String> recordArgs(SlotRef slot, int ttlSeconds)
    {
        List<String> args = new ArrayList<>(slot.fields());
        args.add(String.valueOf(ttlSeconds));
        return args;
    }

    private LocalDate today()
    {
        return Instant.now().atOffset(config.dayOffset()).toLocalDate();
    }

    // Redis trouble hits every request; one warning per interval is enough
    private void warnRateLimited(String message)
    {
        long now = System.currentTimeMillis();
        long last = lastWarnMs.get();
        if (now - last >= WARN_INTERVAL_MS && lastWarnMs.compareAndSet(last, now)) {
            log.warn("%s", message);
        }
    }

    // Key layout shared with uqp-usage-meter (LLD 3.2); the braces are Redis Cluster hash tags

    static String slotKey(String id, boolean pending)
    {
        return (pending ? "uqp:slot:p:{" : "uqp:slot:q:{") + id + "}";
    }

    static String tombstoneKey(String queryId)
    {
        return "uqp:done:{" + queryId + "}";
    }

    public static String engineOfMeter(String meter)
    {
        if ("cpu".equals(meter)) {
            return "trino";
        }
        if ("spark".equals(meter)) {
            return "spark";
        }
        return "db";
    }

    private static long cleanAndCount(Jedis jedis, String key, long now)
    {
        jedis.zremrangeByScore(key, Double.NEGATIVE_INFINITY, (double) now);
        return jedis.zcard(key);
    }

    static String rgSetKey(String rg)
    {
        return "uqp:conc:rg_z:{" + rg + "}";
    }

    static String rgSetKey(String rg, String engine)
    {
        return "uqp:conc:rg_z:{" + rg + "}:" + engine;
    }

    static String accountSetKey(String rg, String account)
    {
        return "uqp:conc:acct_z:{" + rg + "}:" + account;
    }

    static String accountSetKey(String rg, String engine, String account)
    {
        return "uqp:conc:acct_z:{" + rg + "}:" + engine + ":" + account;
    }

    static String poolSetKey(String pool)
    {
        return "uqp:conc:pool_z:{" + pool + "}";
    }

    // Byte for byte io.uqp.meter.UsageStore.tenantSetKey; engine is trino or spark
    static String tenantSetKey(String tenant, String engine)
    {
        return "uqp:conc:tenant_z:{" + tenant + "}:" + engine;
    }

    static String tenantExtraSetKey(String tenant, String engine)
    {
        return "uqp:conc:tenant_extra_z:{" + tenant + "}:" + engine;
    }

    static String tenantExtraAccountKey(String tenant, String engine, String account)
    {
        return "uqp:conc:tenant_extra_acct_z:{" + tenant + "}:" + engine + ":" + account;
    }

    private static List<String> extraKeys(SlotRef slot)
    {
        return List.of(tenantExtraSetKey(slot.tenant(), slot.engine()), tenantExtraAccountKey(slot.tenant(), slot.engine(), slot.account()));
    }

    private static List<String> leaseArgs(List<String> args)
    {
        List<String> result = new ArrayList<>(args);
        result.add(EXTRA_SET_TTL);
        return result;
    }

    // The sets a slot counts in, one list per Cluster slot, in step order: {rg}, {tenant}, {pool}
    static List<List<String>> setKeys(SlotRef slot)
    {
        List<List<String>> sets = new ArrayList<>(3);
        sets.add(groupKeys(slot.rg(), slot.account(), slot.rgEngine()));
        if (slot.hasTenant()) {
            sets.add(slot.tenantExtra() ? extraKeys(slot) : List.of(tenantSetKey(slot.tenant(), slot.engine())));
        }
        if (!slot.pool().isEmpty()) {
            sets.add(List.of(poolSetKey(slot.pool())));
        }
        return sets;
    }

    static String rgUsageKey(String rg, String meter, LocalDate day)
    {
        return "uqp:usage:rg:{" + rg + "}:" + meter + ":" + day.format(DAY_FMT);
    }

    static String accountUsageKey(String rg, String meter, LocalDate day)
    {
        return "uqp:usage:acct:{" + rg + "}:" + meter + ":" + day.format(DAY_FMT);
    }

    static List<String> groupKeys(String rg, String account)
    {
        return List.of(rgSetKey(rg), accountSetKey(rg, account));
    }

    static List<String> groupKeys(String rg, String account, String rgEngine)
    {
        if (rgEngine != null && !rgEngine.isEmpty()) {
            return List.of(rgSetKey(rg, rgEngine), accountSetKey(rg, rgEngine, account));
        }
        return groupKeys(rg, account);
    }

    static List<String> acquireKeys(String rg, String account, String meter, LocalDate today)
    {
        return acquireKeys(rg, account, meter, engineOfMeter(meter), today);
    }

    static List<String> acquireKeys(String rg, String account, String meter, String rgEngine, LocalDate today)
    {
        List<String> keys = new ArrayList<>(groupKeys(rg, account, rgEngine));
        for (int i = 0; i < 7; i++) {
            keys.add(rgUsageKey(rg, meter, today.minusDays(i)));
        }
        for (int i = 0; i < 7; i++) {
            keys.add(accountUsageKey(rg, meter, today.minusDays(i)));
        }
        return keys;
    }

    private static Object eval(Jedis jedis, Script script, List<String> keys, List<String> args)
    {
        try {
            return jedis.evalsha(script.sha(), keys, args);
        }
        catch (JedisNoScriptException e) {
            try {
                return jedis.eval(script.body(), keys, args);
            }
            catch (JedisDataException dataEx) {
                markBrokenIfReadOnly(jedis, dataEx);
                throw dataEx;
            }
        }
        catch (JedisDataException dataEx) {
            markBrokenIfReadOnly(jedis, dataEx);
            throw dataEx;
        }
    }

    private static void markBrokenIfReadOnly(Jedis jedis, JedisDataException ex)
    {
        String msg = ex.getMessage();
        if (msg != null && msg.startsWith("READONLY")) {
            try {
                jedis.getConnection().setBroken();
            }
            catch (RuntimeException ignored) {
                // Best-effort pool eviction for demoted replica sockets.
            }
        }
    }

    private static boolean isRejection(List<?> reply)
    {
        return reply != null && !reply.isEmpty() && "REJECT".equals(String.valueOf(reply.getFirst()));
    }

    private static AcquireResult rejection(List<?> reply)
    {
        return new AcquireResult(
                false,
                false,
                String.valueOf(reply.get(1)),
                parseLong(String.valueOf(reply.get(2))),
                parseLong(String.valueOf(reply.get(3))),
                (int) parseLong(String.valueOf(reply.get(4))),
                reply.size() > 5 ? parseLong(String.valueOf(reply.get(5))) : null);
    }

    // Legacy records have no tenantExtra or rgEngine marker and continue to name the legacy/shared sets.
    private static SlotRef slotRef(Object reply)
    {
        if (!(reply instanceof List<?> values) || values.size() < 5) {
            return null;
        }
        return new SlotRef(
                text(values.get(0)),
                text(values.get(1)),
                text(values.get(2)),
                text(values.get(3)),
                text(values.get(4)),
                values.size() > 5 && "1".equals(text(values.get(5))),
                values.size() > 6 ? text(values.get(6)) : "");
    }

    private static String text(Object value)
    {
        return value == null ? "" : value.toString();
    }

    private static long nullToNeg(Long v)
    {
        return v == null ? -1L : v;
    }

    // Lua numbers come back as text and may use exponent notation for large values
    private static long parseLong(String s)
    {
        if (s == null || s.isBlank()) {
            return 0L;
        }
        try {
            return Long.parseLong(s);
        }
        catch (NumberFormatException e) {
            return (long) Double.parseDouble(s);
        }
    }

    private record Script(String body, String sha)
    {
        Script(String body)
        {
            this(body, sha1(body));
        }

        private static String sha1(String body)
        {
            try {
                return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(body.getBytes(StandardCharsets.UTF_8)));
            }
            catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
