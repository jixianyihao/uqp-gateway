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

import org.junit.jupiter.api.Test;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.JedisClientConfig;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.JedisPoolConfig;
import redis.clients.jedis.JedisSentinelPool;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mockConstruction;

class TestRedisPools
{
    @Test
    void sentinelReusesSinglePasswordFromUriOverPlaintext()
    {
        Map<String, String> env = Map.of(
                "UQP_REDIS_SENTINEL_NODES", "s0.example:26379, s1.example:26380, s0.example:26379",
                "UQP_REDIS_SENTINEL_MASTER", "mymaster");
        AtomicReference<List<?>> args = new AtomicReference<>();
        try (var ignored = mockConstruction(JedisSentinelPool.class, (pool, call) -> args.set(call.arguments()));
                var pool = RedisPools.create("redis://:p%40%2F%3A%2B@role.example:6379/7", new JedisPoolConfig(), 250, env)) {
            assertThat(pool).isInstanceOf(JedisSentinelPool.class);
            assertThat(args.get().get(0)).isEqualTo("mymaster");
            assertThat(args.get().get(1)).isEqualTo(Set.of(new HostAndPort("s0.example", 26379), new HostAndPort("s1.example", 26380)));
            JedisClientConfig data = (JedisClientConfig) args.get().get(3);
            JedisClientConfig sentinel = (JedisClientConfig) args.get().get(4);
            assertThat(data.isSsl()).isFalse();
            assertThat(data.getPassword()).isEqualTo("p@/:+");
            assertThat(data.getDatabase()).isEqualTo(7);
            assertThat(sentinel.isSsl()).isFalse();
            assertThat(sentinel.getUser()).isNull();
            assertThat(sentinel.getPassword()).isEqualTo("p@/:+");
            assertThat(sentinel.getDatabase()).isZero();
            assertThat(data.getConnectionTimeoutMillis()).isEqualTo(250);
            assertThat(sentinel.getConnectionTimeoutMillis()).isEqualTo(250);
        }
    }

    @Test
    void supportsDirectConnectionsAndOptionalPasswordlessSentinel()
    {
        try (var pool = RedisPools.create("redis://localhost:6379/2", new JedisPoolConfig(), 250, Map.of())) {
            assertThat(pool).isInstanceOf(JedisPool.class);
        }
        AtomicReference<List<?>> args = new AtomicReference<>();
        try (var ignored = mockConstruction(JedisSentinelPool.class, (pool, call) -> args.set(call.arguments()));
                var pool = RedisPools.create("redis://:data-secret@localhost:6379/0", new JedisPoolConfig(), 250,
                        Map.of("UQP_REDIS_SENTINEL_NODES", "[::1]:26379", "UQP_REDIS_SENTINEL_MASTER", "orders",
                                "UQP_REDIS_SENTINEL_PASSWORD", ""))) {
            assertThat(pool).isInstanceOf(JedisSentinelPool.class);
            assertThat(args.get().get(0)).isEqualTo("orders");
            JedisClientConfig sentinel = (JedisClientConfig) args.get().get(4);
            assertThat(sentinel.getUser()).isNull();
            assertThat(sentinel.getPassword()).isNull();
            assertThat(sentinel.isSsl()).isFalse();
        }
    }

    @Test
    void invalidConfigurationOrTlsSchemeDoesNotExposeCredentials()
    {
        for (String uri : List.of("rediss://:secret@localhost:6379/0", "redis://:secret%xx@localhost:6379",
                "redis://user:secret@localhost/no-port", "redis://secret@localhost:6379", "redis://:secret@localhost:6379/bad-db")) {
            assertThatThrownBy(() -> RedisPools.create(uri, new JedisPoolConfig(), 250, Map.of()))
                    .isInstanceOf(IllegalArgumentException.class).hasMessage("Invalid Redis URI").hasNoCause();
        }
        for (String nodes : List.of("s0", "user:secret@s0:26379", "s0:65536", "s0:26379,", "s0:26379/db")) {
            assertThatThrownBy(() -> RedisPools.create("redis://localhost:6379/0", new JedisPoolConfig(), 250, Map.of("UQP_REDIS_SENTINEL_NODES", nodes)))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageNotContaining("secret").hasNoCause();
        }
    }
}
