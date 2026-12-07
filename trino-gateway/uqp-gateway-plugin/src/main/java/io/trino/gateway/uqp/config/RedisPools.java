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

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocketFactory;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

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
            throw new IllegalArgumentException("Invalid Redis role URI");
        }
        if (!JedisURIHelper.isValid(uri) || uri.getPort() < 1 || uri.getPort() > 65535 ||
                (!JedisURIHelper.isRedisScheme(uri) && !JedisURIHelper.isRedisSSLScheme(uri))) {
            throw new IllegalArgumentException("Invalid Redis role URI");
        }
        boolean tls = JedisURIHelper.isRedisSSLScheme(uri);
        String caFile = env.get("UQP_REDIS_CA_FILE");
        SSLSocketFactory socketFactory = tls ? readTrustBundle(caFile) : null;
        JedisClientConfig data;
        try {
            data = client(timeoutMillis, tls, socketFactory)
                    .user(JedisURIHelper.getUser(uri))
                    .password(JedisURIHelper.getPassword(uri))
                    .database(JedisURIHelper.getDBIndex(uri))
                    .protocol(JedisURIHelper.getRedisProtocol(uri))
                    .build();
        }
        catch (RuntimeException e) {
            // URI parsing errors from Jedis can contain the original credentials.
            throw new IllegalArgumentException("Invalid Redis role URI");
        }
        String nodes = env.getOrDefault("UQP_REDIS_SENTINEL_NODES", "").trim();
        if (nodes.isEmpty()) {
            return new JedisPool(limits, JedisURIHelper.getHostAndPort(uri), data);
        }
        if (!tls && caFile != null && !caFile.isBlank()) {
            throw new IllegalArgumentException("UQP_REDIS_CA_FILE requires a rediss URI");
        }
        String sentinelUser = credential(env.get("UQP_REDIS_SENTINEL_USER"));
        String sentinelPassword = credential(env.get("UQP_REDIS_SENTINEL_PASSWORD"));
        if (sentinelUser != null && sentinelPassword == null) {
            throw new IllegalArgumentException("A Sentinel ACL user requires UQP_REDIS_SENTINEL_PASSWORD");
        }
        String master = env.getOrDefault("UQP_REDIS_SENTINEL_MASTER", "").trim();
        JedisClientConfig sentinel = client(timeoutMillis, tls, socketFactory)
                .user(sentinelUser)
                .password(sentinelPassword)
                .build();
        return new JedisSentinelPool(master.isEmpty() ? "mymaster" : master, sentinelNodes(nodes), limits, data, sentinel);
    }

    private static String credential(String value)
    {
        return value == null || value.isEmpty() ? null : value;
    }

    private static DefaultJedisClientConfig.Builder client(int timeoutMillis, boolean tls, SSLSocketFactory socketFactory)
    {
        DefaultJedisClientConfig.Builder builder = DefaultJedisClientConfig.builder().timeoutMillis(timeoutMillis);
        if (tls) {
            SSLParameters parameters = new SSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            builder.ssl(true).sslParameters(parameters).sslSocketFactory(socketFactory);
        }
        return builder;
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

    private static SSLSocketFactory readTrustBundle(String caFile)
    {
        if (caFile == null || caFile.isBlank()) {
            return null;
        }
        try {
            return PemTrust.from(Path.of(caFile)).getSocketFactory();
        }
        catch (IOException | GeneralSecurityException e) {
            throw new IllegalArgumentException("Cannot load Redis TLS certificates from UQP_REDIS_CA_FILE", e);
        }
    }
}
