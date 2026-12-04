package io.uqp.adapter;

import org.apache.commons.pool2.impl.GenericObjectPoolConfig;
import redis.clients.jedis.Connection;
import redis.clients.jedis.JedisPooled;
import redis.clients.jedis.Pipeline;
import redis.clients.jedis.Response;
import redis.clients.jedis.params.SetParams;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** Short-lived directory of the Adapter process that owns the engine cursor for a query. */
final class QueryOwnerStore implements AutoCloseable
{
    static final String KEY_PREFIX = "uqp:adapter-owner:";
    static final int TTL_SECONDS = 600;
    static final String GROUP_SLUG = "[a-z0-9]{1,32}";
    static final Pattern QUERY_ID = Pattern.compile("[0-9]{8}_[0-9]{6}_[0-9]{5}_uqpa([a-f0-9]{32})[a-f0-9]{32}z(" + GROUP_SLUG + ")z");
    private static final int TIMEOUT_MS = 750;
    private static final int PIPELINE_SIZE = 128;
    // After a Redis restart, the live Adapter may recreate its own entry. A different owner is never overwritten.
    private static final String RENEW = """
            local owner = redis.call('GET', KEYS[1])
            if not owner or owner == ARGV[1] then
                return redis.call('SET', KEYS[1], ARGV[1], 'EX', ARGV[2])
            end
            return 0
            """;
    private final JedisPooled redis;

    QueryOwnerStore(String redisUri)
    {
        URI uri;
        try {
            uri = URI.create(redisUri);
        }
        catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid UQP_REDIS_URI");
        }
        if (!("redis".equals(uri.getScheme()) || "rediss".equals(uri.getScheme())) || uri.getHost() == null) {
            throw new IllegalArgumentException("UQP_REDIS_URI requires a redis or rediss endpoint");
        }
        GenericObjectPoolConfig<Connection> pool = new GenericObjectPoolConfig<>();
        pool.setMaxTotal(32);
        pool.setMaxWait(Duration.ofMillis(TIMEOUT_MS));
        redis = new JedisPooled(pool, uri, TIMEOUT_MS);
    }

    boolean claim(String queryId, String bootId)
    {
        return "OK".equals(redis.set(KEY_PREFIX + queryId, bootId, SetParams.setParams().nx().ex(TTL_SECONDS)));
    }

    /** Each command has one key, including when the Redis service shards by key. */
    void renew(Iterable<String> queryIds, String bootId)
    {
        var ids = queryIds.iterator();
        if (!ids.hasNext()) {
            return;
        }
        List<String> args = List.of(bootId, Integer.toString(TTL_SECONDS));
        try (Pipeline pipeline = redis.pipelined()) {
            List<Response<Object>> replies = new ArrayList<>(PIPELINE_SIZE);
            while (ids.hasNext()) {
                for (int i = 0; i < PIPELINE_SIZE && ids.hasNext(); i++) {
                    replies.add(pipeline.eval(RENEW, List.of(KEY_PREFIX + ids.next()), args));
                }
                pipeline.sync();
                // sync reads the replies; get surfaces server-side errors such as a rejected EVAL.
                replies.forEach(Response::get);
                replies.clear();
            }
        }
    }

    @Override
    public void close()
    {
        redis.close();
    }
}
