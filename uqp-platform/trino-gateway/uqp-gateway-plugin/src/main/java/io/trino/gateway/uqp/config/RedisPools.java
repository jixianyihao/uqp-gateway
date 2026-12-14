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
package io.trino.gateway.uqp.config;

import redis.clients.jedis.DefaultJedisClientConfig;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisClientConfig;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.JedisPoolConfig;
import redis.clients.jedis.JedisSentinelPool;
import redis.clients.jedis.util.JedisURIHelper;
import redis.clients.jedis.util.Pool;

import java.net.URI;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Standard Jedis pool builder supporting direct plaintext {@code redis://} and Sentinel HA
 * with a single shared password (internal middleware uses network isolation, not Redis TLS/ACL).
 */
public final class RedisPools
{
    private RedisPools() {}

    public static Pool<Jedis> create(String roleUri, JedisPoolConfig limits, int timeoutMillis)
    {
        return create(roleUri, limits, timeoutMillis, System.getenv());
    }

    static Pool<Jedis> create(String roleUri, JedisPoolConfig limits, int timeoutMillis, Map<String, String> env)
    {
        URI uri;
        try {
            uri = URI.create(roleUri);
        }
        catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid Redis URI");
        }
        if (!JedisURIHelper.isValid(uri) || !JedisURIHelper.isRedisScheme(uri) || uri.getPort() < 1 || uri.getPort() > 65535) {
            throw new IllegalArgumentException("Invalid Redis URI");
        }
        String password;
        JedisClientConfig data;
        try {
            password = JedisURIHelper.getPassword(uri);
            data = DefaultJedisClientConfig.builder()
                    .timeoutMillis(timeoutMillis)
                    .user(JedisURIHelper.getUser(uri))
                    .password(password)
                    .database(JedisURIHelper.getDBIndex(uri))
                    .protocol(JedisURIHelper.getRedisProtocol(uri))
                    .build();
        }
        catch (RuntimeException e) {
            // URI parsing errors from Jedis can contain the original credentials.
            throw new IllegalArgumentException("Invalid Redis URI");
        }
        String nodes = env.getOrDefault("UQP_REDIS_SENTINEL_NODES", "").trim();
        if (nodes.isEmpty()) {
            return new JedisPool(limits, JedisURIHelper.getHostAndPort(uri), data);
        }
        String master = env.getOrDefault("UQP_REDIS_SENTINEL_MASTER", "").trim();
        // Single-password default: Sentinel reuses the URI password unless explicitly overridden (empty = passwordless Sentinel).
        String sentinelPass = env.containsKey("UQP_REDIS_SENTINEL_PASSWORD")
                ? emptyToNull(env.get("UQP_REDIS_SENTINEL_PASSWORD"))
                : emptyToNull(password);
        JedisClientConfig sentinel = DefaultJedisClientConfig.builder()
                .timeoutMillis(timeoutMillis)
                .password(sentinelPass)
                .build();
        return new JedisSentinelPool(master.isEmpty() ? "mymaster" : master, sentinelNodes(nodes), limits, data, sentinel);
    }

    private static String emptyToNull(String value)
    {
        return value == null || value.isEmpty() ? null : value;
    }

    private static Set<HostAndPort> sentinelNodes(String nodes)
    {
        Set<HostAndPort> addresses = new LinkedHashSet<>();
        try {
            for (String node : nodes.split(",", -1)) {
                URI uri = URI.create("redis://" + node.trim());
                if (uri.getHost() == null || uri.getPort() < 1 || uri.getPort() > 65535 ||
                        uri.getUserInfo() != null || !uri.getPath().isEmpty() || uri.getQuery() != null || uri.getFragment() != null) {
                    throw new IllegalArgumentException();
                }
                addresses.add(JedisURIHelper.getHostAndPort(uri));
            }
        }
        catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("UQP_REDIS_SENTINEL_NODES must contain comma-separated host:port addresses");
        }
        return addresses;
    }
}
