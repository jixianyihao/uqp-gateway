package io.uqp.meter;

import redis.clients.jedis.Connection;
import redis.clients.jedis.UnifiedJedis;
import redis.clients.jedis.exceptions.JedisDataException;
import redis.clients.jedis.exceptions.JedisException;
import redis.clients.jedis.exceptions.JedisNoScriptException;
import redis.clients.jedis.providers.ConnectionProvider;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;

import static java.util.Objects.requireNonNull;

/**
 * Redis side of metering: LLD §3.3 record_usage, split so that every call stays inside one Redis
 * Cluster slot (the query's {@code {queryId}}, its group's {@code {rg}}, its Spark pool's {@code {pool}},
 * its tenant's {@code {tenant}}). Each step is idempotent, so a record can be applied again after any failure.
 */
final class UsageStore
{
    /** Days in a quota window, today included (LLD §3.1). */
    static final int WINDOW_DAYS = 7;
    /** Everything written for day D expires at the start of D + KEEP_DAYS (LLD §3.2: 9 days). */
    static final int KEEP_DAYS = 9;
    static final int TOMBSTONE_TTL_SEC = 60;

    private static final DateTimeFormatter DAY = DateTimeFormatter.BASIC_ISO_DATE;

    // KEYS: slot record, tombstone. Mark the record so renewals stop but retries can still read its sets.
    // The tombstone prevents a bind racing with the final deletion from recreating the slot.
    // Returns rg, acct, pool, tenant, engine, tenantExtra, rgEngine; missing legacy fields are empty.
    // One HGET per field: jedis-mock, used by the tests, misreads an HMGET reply after an empty value.
    private static final Script CLAIM_SLOT = new Script("""
            local v = {}
            if redis.call('EXISTS', KEYS[1]) == 1 then
              for i, f in ipairs({'rg', 'acct', 'pool', 'tenant', 'engine', 'tenantExtra', 'rgEngine'}) do
                v[i] = redis.call('HGET', KEYS[1], f) or ''
              end
              redis.call('HSET', KEYS[1], 'releasing', '1')
            end
            redis.call('SET', KEYS[2], '1', 'EX', ARGV[1])
            return v
            """);

    // Renew the tombstone on removal in case a cross-slot cleanup took longer than its original TTL.
    private static final Script FINISH_RELEASE = new Script("""
            if redis.call('HGET', KEYS[1], 'releasing') ~= '1' then return 0 end
            redis.call('SET', KEYS[2], '1', 'EX', ARGV[1])
            return redis.call('DEL', KEYS[1])
            """);

    // KEYS (all in {rg}): group set, account set [, dedupe mark, group day total, account day totals].
    // ARGV: queryId, account, usageMs, expireAt (unix seconds), largest total to which usageMs can be added.
    private static final Script RECORD_USAGE = new Script("""
            redis.call('ZREM', KEYS[1], ARGV[1])
            redis.call('ZREM', KEYS[2], ARGV[1])
            if ARGV[3] == '0' then return {'NOT_METERED'} end
            if redis.call('EXISTS', KEYS[3]) == 1 then return {'DUPLICATE'} end

            -- Redis does not roll back a script on error. Check both buckets before changing either.
            -- Lua numbers cannot distinguish adjacent integers above 2^53.
            local function exceeds(digits, limit)
              return #digits > #limit or (#digits == #limit and digits > limit)
            end
            local function checkTotal(value)
              if not value or value == '0' then return end
              local negative = value:sub(1, 1) == '-'
              local digits = negative and value:sub(2) or value
              local maxDigits = negative and '9223372036854775808' or '9223372036854775807'
              if not digits:match('^[1-9][0-9]*$') or exceeds(digits, maxDigits) then
                error('not an integer or out of range')
              end
              if not negative and exceeds(digits, ARGV[5]) then error('increment would overflow') end
            end
            checkTotal(redis.call('GET', KEYS[4]))
            checkTotal(redis.call('HGET', KEYS[5], ARGV[2]))
            redis.call('INCRBY', KEYS[4], ARGV[3])
            redis.call('EXPIREAT', KEYS[4], ARGV[4])
            redis.call('HINCRBY', KEYS[5], ARGV[2], ARGV[3])
            redis.call('EXPIREAT', KEYS[5], ARGV[4])
            redis.call('SET', KEYS[3], '1', 'EXAT', ARGV[4])
            return {'METERED'}
            """);

    // Replies caused by the data in one record's keys (wrong type, non-integer or overflowing total);
    // every other failure is retried. "out of range" alone is not matched: "ERR DB index is out of range"
    // is a configuration error, and dropping records for it would lose usage.
    private static final Pattern RECORD_DATA_ERROR = Pattern.compile("WRONGTYPE|not an integer|would overflow");

    enum Status { METERED, DUPLICATE, NOT_METERED }

    record Result(Status status, boolean slotReleased) {}

    /** The gateway's slot record (LLD §3.2): {@code engine} is {@code trino} or {@code spark}; {@code rgEngine} is {@code trino}, {@code spark}, or {@code db} ('' when absent on legacy records). */
    record Slot(String rg, String account, String pool, String tenant, String engine, boolean tenantExtra, String rgEngine)
    {
        Slot
        {
            rgEngine = rgEngine == null ? "" : rgEngine;
        }

        Slot(String rg, String account, String pool, String tenant, String engine)
        {
            this(rg, account, pool, tenant, engine, false, "");
        }

        Slot(String rg, String account, String pool, String tenant, String engine, boolean tenantExtra)
        {
            this(rg, account, pool, tenant, engine, tenantExtra, "");
        }

        // null for CLAIM_SLOT's empty reply: there was no record.
        static Slot of(List<?> reply)
        {
            if (reply == null || reply.isEmpty()) {
                return null;
            }
            return new Slot(
                    field(reply, 0),
                    field(reply, 1),
                    field(reply, 2),
                    field(reply, 3),
                    field(reply, 4),
                    "1".equals(field(reply, 5)),
                    field(reply, 6));
        }

        private static String field(List<?> reply, int i)
        {
            return i < reply.size() ? str(reply.get(i)) : "";
        }
    }

    private final UnifiedJedis redis;
    private final ConnectionProvider confirmedWrites;

    UsageStore(UnifiedJedis redis)
    {
        this(redis, null);
    }

    UsageStore(UnifiedJedis redis, ConnectionProvider confirmedWrites)
    {
        this.redis = requireNonNull(redis, "redis is null");
        this.confirmedWrites = confirmedWrites;
    }

    boolean reachable()
    {
        try {
            return "PONG".equals(redis.ping());
        }
        catch (JedisException ignored) {
            return false;
        }
    }

    /**
     * Releases the query's concurrency slot the way the gateway does (slot record, group, account,
     * Spark pool and tenant sets) and adds its usage to the bucket of {@code day}, at most once per query.
     */
    Result apply(MeterEvent e, LocalDate day, long expireAtEpochSec)
    {
        if (confirmedWrites == null) {
            return apply(redis, e, day, expireAtEpochSec);
        }
        try (Connection connection = confirmedWrites.getConnection()) {
            UnifiedJedis session = new UnifiedJedis(connection);
            Result result = apply(session, e, day, expireAtEpochSec);
            // CLAIM_SLOT writes the tombstone even on duplicates. WAIT therefore covers a write
            // on this physical connection on every retry, before Kafka can commit the offset.
            if (session.waitReplicas(tombstoneKey(e.queryId()), 1, 1_000) < 1) {
                throw new JedisException("No Redis replica acknowledged the metering event");
            }
            return result;
        }
    }

    private static Result apply(UnifiedJedis redis, MeterEvent e, LocalDate day, long expireAtEpochSec)
    {
        String qid = e.queryId();
        List<String> slotKeys = claimKeys(qid);
        List<String> ttl = List.of(Integer.toString(TOMBSTONE_TTL_SEC));
        Slot slot = Slot.of((List<?>) eval(redis, CLAIM_SLOT, slotKeys, ttl));
        if (slot != null) {
            for (String set : releaseSets(slot, e)) {
                redis.zrem(set, qid);
            }
        }
        long usageMs = MeterEvent.NONE.equals(e.meter()) ? 0 : Math.max(0, e.usageMs());
        List<?> reply = (List<?>) eval(redis, RECORD_USAGE, usageKeys(e, day, usageMs > 0),
                List.of(qid, e.account(), Long.toString(usageMs), Long.toString(expireAtEpochSec), Long.toString(Long.MAX_VALUE - usageMs)));
        // Older records and completions arriving before bind can name a pool only in the event.
        if ((slot == null || slot.pool().isEmpty()) && !e.sparkPool().isEmpty()) {
            redis.zrem(poolSetKey(e.sparkPool()), qid);
        }
        // RECORD_USAGE also releases the event's group and account on duplicate and zero-usage events.
        // Only the final removal counts, even when another meter or gateway is releasing the same query.
        boolean released = slot != null && Long.valueOf(1).equals(eval(redis, FINISH_RELEASE, slotKeys, ttl));
        return new Result(Status.valueOf(str(reply.get(0))), released);
    }

    /**
     * The sets a slot record names, each freed with one ZREM: the tenant's shared or extra sets, then the Spark pool, then
     * the record's group and account when they differ from the event's (record_usage frees the event's).
     * A record without {@code tenant} or {@code engine} frees no tenant set.
     */
    static List<String> releaseSets(Slot slot, MeterEvent e)
    {
        List<String> sets = new ArrayList<>(4);
        if (!slot.tenant().isEmpty() && !slot.engine().isEmpty()) {
            if (slot.tenantExtra()) {
                sets.add(tenantExtraSetKey(slot.tenant(), slot.engine()));
                sets.add(tenantExtraAccountKey(slot.tenant(), slot.engine(), slot.account()));
            }
            else {
                sets.add(tenantSetKey(slot.tenant(), slot.engine()));
            }
        }
        if (!slot.pool().isEmpty()) {
            sets.add(poolSetKey(slot.pool()));
        }
        if (!slot.rg().isEmpty()) {
            if (slot.rgEngine().isEmpty()) {
                sets.add(rgSetKey(slot.rg()));
                sets.add(accountSetKey(slot.rg(), slot.account()));
            }
            else if (!slot.rg().equals(e.resourceGroup())
                    || !slot.account().equals(e.account())
                    || !slot.rgEngine().equals(engineOfMeter(e.meter()))) {
                sets.add(rgSetKey(slot.rg(), slot.rgEngine()));
                sets.add(accountSetKey(slot.rg(), slot.rgEngine(), slot.account()));
            }
        }
        return sets;
    }

    /** True when trying again later can succeed: Redis down, slow, full, failing over or misconfigured. */
    static boolean isRetryable(JedisException e)
    {
        String message = e.getMessage();
        return !(e instanceof JedisDataException) || message == null || !RECORD_DATA_ERROR.matcher(message).find();
    }

    /** The day an event counts in, or null once that day has left the quota window. */
    static LocalDate usageDay(Instant end, Instant now, ZoneOffset offset)
    {
        LocalDate today = LocalDate.ofInstant(now, offset);
        LocalDate day = LocalDate.ofInstant(end, offset);
        if (day.isAfter(today)) {
            return today;
        }
        return day.isBefore(today.minusDays(WINDOW_DAYS - 1)) ? null : day;
    }

    /** A day's totals and dedupe marks expire together, after the day has left the window. */
    static long expireAt(LocalDate day, ZoneOffset offset)
    {
        return day.plusDays(KEEP_DAYS).atStartOfDay().toEpochSecond(offset);
    }

    // Key layout shared with the gateway (LLD §3.2). The braces are Redis Cluster hash tags.
    static String slotKey(String queryId)
    {
        return "uqp:slot:q:{" + queryId + "}";
    }

    static String tombstoneKey(String queryId)
    {
        return "uqp:done:{" + queryId + "}";
    }

    static String engineOfMeter(String meter)
    {
        if (MeterEvent.CPU.equals(meter)) {
            return "trino";
        }
        if (MeterEvent.SPARK.equals(meter)) {
            return "spark";
        }
        return "db";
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

    // The tenant's running queries on one engine (trino or spark), counted against its quota.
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

    static String rgUsageKey(String rg, String meter, LocalDate day)
    {
        return "uqp:usage:rg:{" + rg + "}:" + meter + ":" + day.format(DAY);
    }

    static String accountUsageKey(String rg, String meter, LocalDate day)
    {
        return "uqp:usage:acct:{" + rg + "}:" + meter + ":" + day.format(DAY);
    }

    // Read only by the meter. It sits in the {rg} slot so that marking and adding stay one atomic script.
    static String meteredKey(String rg, String queryId)
    {
        return "uqp:metered:{" + rg + "}:" + queryId;
    }

    static List<String> claimKeys(String queryId)
    {
        return List.of(slotKey(queryId), tombstoneKey(queryId));
    }

    static List<String> usageKeys(MeterEvent e, LocalDate day, boolean meter)
    {
        String rg = e.resourceGroup();
        String engine = engineOfMeter(e.meter());
        List<String> keys = new ArrayList<>(List.of(rgSetKey(rg, engine), accountSetKey(rg, engine, e.account())));
        if (meter) {
            keys.add(meteredKey(rg, e.queryId()));
            keys.add(rgUsageKey(rg, e.meter(), day));
            keys.add(accountUsageKey(rg, e.meter(), day));
        }
        return keys;
    }

    private static Object eval(UnifiedJedis redis, Script script, List<String> keys, List<String> args)
    {
        try {
            return redis.evalsha(script.sha(), keys, args);
        }
        catch (JedisNoScriptException e) {
            return redis.eval(script.body(), keys, args);
        }
    }

    private static String str(Object o)
    {
        if (o == null) {
            return "";
        }
        return o instanceof byte[] b ? new String(b, StandardCharsets.UTF_8) : o.toString();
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
