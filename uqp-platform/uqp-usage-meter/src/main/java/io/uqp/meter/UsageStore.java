package io.uqp.meter;

import redis.clients.jedis.UnifiedJedis;
import redis.clients.jedis.exceptions.JedisDataException;
import redis.clients.jedis.exceptions.JedisException;
import redis.clients.jedis.exceptions.JedisNoScriptException;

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

    // KEYS: slot record, tombstone. Takes the gateway's slot record of a finished query; if the gateway
    // has not bound it yet, leaves a tombstone so that its bind releases the slot at once.
    // Returns rg, acct, pool, tenant, engine; '' for a field the record lacks (records from before tenants).
    // One HGET per field: jedis-mock, used by the tests, misreads an HMGET reply after an empty value.
    private static final Script CLAIM_SLOT = new Script("""
            if redis.call('EXISTS', KEYS[1]) == 1 then
              local v = {}
              for i, f in ipairs({'rg', 'acct', 'pool', 'tenant', 'engine'}) do
                v[i] = redis.call('HGET', KEYS[1], f) or ''
              end
              redis.call('DEL', KEYS[1])
              return v
            end
            redis.call('SET', KEYS[2], '1', 'EX', ARGV[1])
            return {}
            """);

    // KEYS (all in {rg}): group set, account set [, dedupe mark, group day total, account day totals].
    // ARGV: queryId, account, usageMs, expireAt (unix seconds).
    private static final Script RECORD_USAGE = new Script("""
            redis.call('ZREM', KEYS[1], ARGV[1])
            redis.call('ZREM', KEYS[2], ARGV[1])
            if tonumber(ARGV[3]) <= 0 then return {'NOT_METERED'} end
            if not redis.call('SET', KEYS[3], '1', 'NX') then return {'DUPLICATE'} end
            redis.call('EXPIREAT', KEYS[3], ARGV[4])
            redis.call('INCRBY', KEYS[4], ARGV[3])
            redis.call('EXPIREAT', KEYS[4], ARGV[4])
            redis.call('HINCRBY', KEYS[5], ARGV[2], ARGV[3])
            redis.call('EXPIREAT', KEYS[5], ARGV[4])
            return {'METERED'}
            """);

    // Replies caused by the data in one record's keys (wrong type, non-integer or overflowing total);
    // every other failure is retried. "out of range" alone is not matched: "ERR DB index is out of range"
    // is a configuration error, and dropping records for it would lose usage.
    private static final Pattern RECORD_DATA_ERROR = Pattern.compile("WRONGTYPE|not an integer|would overflow");

    enum Status { METERED, DUPLICATE, NOT_METERED }

    record Result(Status status, boolean slotReleased) {}

    /** The gateway's slot record (LLD §3.2): {@code engine} is {@code trino} or {@code spark}; '' when absent. */
    record Slot(String rg, String account, String pool, String tenant, String engine)
    {
        // null for CLAIM_SLOT's empty reply: there was no record.
        static Slot of(List<?> reply)
        {
            if (reply == null || reply.isEmpty()) {
                return null;
            }
            return new Slot(field(reply, 0), field(reply, 1), field(reply, 2), field(reply, 3), field(reply, 4));
        }

        private static String field(List<?> reply, int i)
        {
            return i < reply.size() ? str(reply.get(i)) : "";
        }
    }

    private final UnifiedJedis redis;

    UsageStore(UnifiedJedis redis)
    {
        this.redis = requireNonNull(redis, "redis is null");
    }

    /**
     * Releases the query's concurrency slot the way the gateway does (slot record, group, account,
     * Spark pool and tenant sets) and adds its usage to the bucket of {@code day}, at most once per query.
     */
    Result apply(MeterEvent e, LocalDate day, long expireAtEpochSec)
    {
        String qid = e.queryId();
        // Take the slot record first: a renewal racing with this release then finds nothing to renew.
        Slot slot = Slot.of((List<?>) eval(CLAIM_SLOT, claimKeys(qid), List.of(Integer.toString(TOMBSTONE_TTL_SEC))));
        // Free what the record names before anything else can fail: a retry finds no record, and the event
        // does not name the tenant's set (LLD §3.3: that member would wait out its expiry).
        if (slot != null) {
            for (String set : releaseSets(slot, e)) {
                redis.zrem(set, qid);
            }
        }
        boolean meter = e.usageMs() > 0 && !MeterEvent.NONE.equals(e.meter());
        List<?> reply = (List<?>) eval(RECORD_USAGE, usageKeys(e, day, meter),
                List.of(qid, e.account(), Long.toString(meter ? e.usageMs() : 0), Long.toString(expireAtEpochSec)));
        // Without a slot record (released by the gateway, or taken by an earlier attempt) the event's
        // own pool is used, so a retry still frees it.
        if ((slot == null || slot.pool().isEmpty()) && !e.sparkPool().isEmpty()) {
            redis.zrem(poolSetKey(e.sparkPool()), qid);
        }
        return new Result(Status.valueOf(str(reply.get(0))), slot != null);
    }

    /**
     * The sets a slot record names, each freed with one ZREM: the tenant's set first, then the Spark pool, then
     * the record's group and account when they differ from the event's (record_usage frees the event's).
     * A record without {@code tenant} or {@code engine} frees no tenant set.
     */
    static List<String> releaseSets(Slot slot, MeterEvent e)
    {
        List<String> sets = new ArrayList<>(4);
        if (!slot.tenant().isEmpty() && !slot.engine().isEmpty()) {
            sets.add(tenantSetKey(slot.tenant(), slot.engine()));
        }
        if (!slot.pool().isEmpty()) {
            sets.add(poolSetKey(slot.pool()));
        }
        if (!slot.rg().isEmpty() && (!slot.rg().equals(e.resourceGroup()) || !slot.account().equals(e.account()))) {
            sets.add(rgSetKey(slot.rg()));
            sets.add(accountSetKey(slot.rg(), slot.account()));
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

    static String rgSetKey(String rg)
    {
        return "uqp:conc:rg_z:{" + rg + "}";
    }

    static String accountSetKey(String rg, String account)
    {
        return "uqp:conc:acct_z:{" + rg + "}:" + account;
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
        List<String> keys = new ArrayList<>(List.of(rgSetKey(rg), accountSetKey(rg, e.account())));
        if (meter) {
            keys.add(meteredKey(rg, e.queryId()));
            keys.add(rgUsageKey(rg, e.meter(), day));
            keys.add(accountUsageKey(rg, e.meter(), day));
        }
        return keys;
    }

    private Object eval(Script script, List<String> keys, List<String> args)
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
