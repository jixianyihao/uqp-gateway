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
import org.junit.jupiter.api.io.TempDir;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.JedisClientConfig;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.JedisPoolConfig;
import redis.clients.jedis.JedisSentinelPool;

import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.Base64;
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
    void discoversThroughIndependentSentinelCredentialsAndHonorsTheRoleUri(@TempDir Path temp)
            throws Exception
    {
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init((KeyStore) null);
        byte[] ca = ((X509TrustManager) trust.getTrustManagers()[0]).getAcceptedIssuers()[0].getEncoded();
        Path pem = temp.resolve("ca.crt");
        Files.writeString(pem, "-----BEGIN CERTIFICATE-----\n" + Base64.getMimeEncoder().encodeToString(ca) + "\n-----END CERTIFICATE-----\n");
        Map<String, String> env = Map.of(
                "UQP_REDIS_SENTINEL_NODES", "s0.example:26379, s1.example:26380, s0.example:26379",
                "UQP_REDIS_SENTINEL_USER", "sentinel-reader",
                "UQP_REDIS_SENTINEL_PASSWORD", "sentinel-only",
                "UQP_REDIS_CA_FILE", pem.toString());
        AtomicReference<List<?>> args = new AtomicReference<>();
        try (var ignored = mockConstruction(JedisSentinelPool.class, (pool, call) -> args.set(call.arguments()));
                var pool = RedisPools.create("rediss://owner:p%40%2F%3A%2B@role.example:6380/7", new JedisPoolConfig(), 250, env)) {
            assertThat(pool).isInstanceOf(JedisSentinelPool.class);
            assertThat(args.get().get(0)).isEqualTo("mymaster");
            assertThat(args.get().get(1)).isEqualTo(Set.of(new HostAndPort("s0.example", 26379), new HostAndPort("s1.example", 26380)));
            JedisClientConfig data = (JedisClientConfig) args.get().get(3);
            JedisClientConfig sentinel = (JedisClientConfig) args.get().get(4);
            assertThat(data.getUser()).isEqualTo("owner");
            assertThat(data.getPassword()).isEqualTo("p@/:+");
            assertThat(data.getDatabase()).isEqualTo(7);
            assertThat(sentinel.getUser()).isEqualTo("sentinel-reader");
            assertThat(sentinel.getPassword()).isEqualTo("sentinel-only");
            assertThat(sentinel.getDatabase()).isZero();
            for (JedisClientConfig config : List.of(data, sentinel)) {
                assertThat(config.isSsl()).isTrue();
                assertThat(config.getSslParameters().getEndpointIdentificationAlgorithm()).isEqualTo("HTTPS");
                assertThat(config.getConnectionTimeoutMillis()).isEqualTo(250);
                assertThat(config.getSocketTimeoutMillis()).isEqualTo(250);
            }
            assertThat(data.getSslSocketFactory()).isNotNull().isSameAs(sentinel.getSslSocketFactory());
        }
    }

    @Test
    void internalSentinelUsesIndependentAclCredentialsOverPlaintext()
    {
        Map<String, String> env = Map.of(
                "UQP_REDIS_SENTINEL_NODES", "s0:26379,s1:26379,s2:26379",
                "UQP_REDIS_SENTINEL_USER", "uqp-discovery",
                "UQP_REDIS_SENTINEL_PASSWORD", "discovery-password");
        AtomicReference<List<?>> args = new AtomicReference<>();
        try (var ignored = mockConstruction(JedisSentinelPool.class, (pool, call) -> args.set(call.arguments()));
                var pool = RedisPools.create("redis://uqp-quota:data-password@s0:6379/0", new JedisPoolConfig(), 250, env)) {
            assertThat(pool).isInstanceOf(JedisSentinelPool.class);
            JedisClientConfig data = (JedisClientConfig) args.get().get(3);
            JedisClientConfig sentinel = (JedisClientConfig) args.get().get(4);
            assertThat(data.isSsl()).isFalse();
            assertThat(data.getUser()).isEqualTo("uqp-quota");
            assertThat(data.getPassword()).isEqualTo("data-password");
            assertThat(sentinel.isSsl()).isFalse();
            assertThat(sentinel.getUser()).isEqualTo("uqp-discovery");
            assertThat(sentinel.getPassword()).isEqualTo("discovery-password");
        }
    }

    @Test
    void supportsDirectConnectionsAndOptionalSentinelAuthentication()
    {
        // A fixed URI has no Sentinel settings; keep its historical handling of a shared CA environment.
        try (var pool = RedisPools.create("redis://localhost:6379/2", new JedisPoolConfig(), 250, Map.of("UQP_REDIS_CA_FILE", "unused.crt"))) {
            assertThat(pool).isInstanceOf(JedisPool.class);
        }
        AtomicReference<List<?>> args = new AtomicReference<>();
        try (var ignored = mockConstruction(JedisSentinelPool.class, (pool, call) -> args.set(call.arguments()));
                var pool = RedisPools.create("redis://:data-secret@localhost:6379", new JedisPoolConfig(), 250,
                        Map.of("UQP_REDIS_SENTINEL_NODES", "[::1]:26379", "UQP_REDIS_SENTINEL_MASTER", "orders",
                                "UQP_REDIS_SENTINEL_USER", "", "UQP_REDIS_SENTINEL_PASSWORD", ""))) {
            assertThat(pool).isInstanceOf(JedisSentinelPool.class);
            assertThat(args.get().get(0)).isEqualTo("orders");
            JedisClientConfig sentinel = (JedisClientConfig) args.get().get(4);
            assertThat(sentinel.getUser()).isNull();
            assertThat(sentinel.getPassword()).isNull();
            assertThat(sentinel.isSsl()).isFalse();
        }
    }

    @Test
    void rejectsInconsistentSentinelTransportAndMissingDiscoveryPassword()
    {
        String uri = "redis://uqp-quota:data-password@localhost:6379/0";
        String nodes = "s0:26379,s1:26379,s2:26379";
        assertThatThrownBy(() -> RedisPools.create(uri, new JedisPoolConfig(), 250,
                Map.of("UQP_REDIS_SENTINEL_NODES", nodes, "UQP_REDIS_CA_FILE", "unused.crt")))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("UQP_REDIS_CA_FILE requires a rediss URI");
        assertThatThrownBy(() -> RedisPools.create(uri, new JedisPoolConfig(), 250,
                Map.of("UQP_REDIS_SENTINEL_NODES", nodes, "UQP_REDIS_SENTINEL_USER", "uqp-discovery")))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("A Sentinel ACL user requires UQP_REDIS_SENTINEL_PASSWORD");
    }

    @Test
    void invalidConfigurationDoesNotExposeCredentials(@TempDir Path temp)
            throws Exception
    {
        for (String uri : List.of("rediss://:secret%xx@localhost:6379", "redis://user:secret@localhost/no-port",
                "redis://secret@localhost:6379", "redis://:secret@localhost:6379/bad-db")) {
            assertThatThrownBy(() -> RedisPools.create(uri, new JedisPoolConfig(), 250, Map.of()))
                    .isInstanceOf(IllegalArgumentException.class).hasMessage("Invalid Redis role URI").hasNoCause();
        }
        for (String nodes : List.of("s0", "user:secret@s0:26379", "s0:65536", "s0:26379,", "s0:26379/db")) {
            assertThatThrownBy(() -> RedisPools.create("redis://localhost:6379", new JedisPoolConfig(), 250, Map.of("UQP_REDIS_SENTINEL_NODES", nodes)))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageNotContaining("secret").hasNoCause();
        }
        Path empty = Files.createFile(temp.resolve("empty.crt"));
        assertThatThrownBy(() -> RedisPools.create("rediss://localhost:6379/0", new JedisPoolConfig(), 250, Map.of("UQP_REDIS_CA_FILE", empty.toString())))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("UQP_REDIS_CA_FILE");
    }
}
