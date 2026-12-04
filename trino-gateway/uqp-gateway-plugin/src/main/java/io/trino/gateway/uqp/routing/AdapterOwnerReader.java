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
package io.trino.gateway.uqp.routing;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.airlift.log.Logger;
import io.trino.gateway.uqp.config.UqpConfig;
import jakarta.annotation.Nullable;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.JedisPoolConfig;

import java.net.URI;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

/** Reads immutable query-to-process registrations. Only trusted discovery supplies network addresses. */
class AdapterOwnerReader
        implements AutoCloseable
{
    private static final Logger log = Logger.get(AdapterOwnerReader.class);

    @Nullable
    private final JedisPool pool;
    private final Cache<String, String> confirmed = Caffeine.newBuilder()
            .maximumSize(50_000)
            .expireAfterWrite(Duration.ofSeconds(30))
            .build();
    private volatile long retryAtNanos = System.nanoTime();

    AdapterOwnerReader(UqpConfig config)
    {
        this(createPool(config));
    }

    AdapterOwnerReader(@Nullable JedisPool pool)
    {
        this.pool = pool;
    }

    @Nullable
    private static JedisPool createPool(UqpConfig config)
    {
        if (config.redisUri().isBlank()) {
            return null;
        }
        JedisPoolConfig limits = new JedisPoolConfig();
        limits.setMaxTotal(16);
        limits.setMaxIdle(8);
        limits.setBlockWhenExhausted(false);
        int timeoutMs = Math.toIntExact(config.redisTimeout().toMillis());
        return new JedisPool(limits, URI.create(config.redisUri()), timeoutMs, timeoutMs);
    }

    /** A missing registration or unavailable Redis permits fallback to the live process embedded in the ID. */
    @Nullable
    String registeredBoot(String queryId, String expectedBoot)
    {
        String cached = confirmed.getIfPresent(queryId);
        if (cached != null || pool == null || System.nanoTime() - retryAtNanos < 0) {
            return cached;
        }
        try (Jedis jedis = pool.getResource()) {
            String registered = jedis.get("uqp:adapter-owner:" + queryId);
            if (expectedBoot.equals(registered)) {
                confirmed.put(queryId, expectedBoot);
            }
            return registered;
        }
        catch (RuntimeException e) {
            retryAtNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            log.debug("Adapter owner registry unavailable; using live process discovery (%s)", e.getClass().getSimpleName());
            return null;
        }
    }

    @Override
    public void close()
    {
        if (pool != null) {
            pool.close();
        }
    }
}
