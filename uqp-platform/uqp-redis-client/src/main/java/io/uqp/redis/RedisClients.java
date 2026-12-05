package io.uqp.redis;

import org.apache.commons.pool2.impl.GenericObjectPoolConfig;
import redis.clients.jedis.Connection;
import redis.clients.jedis.DefaultJedisClientConfig;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.JedisClientConfig;
import redis.clients.jedis.JedisPooled;
import redis.clients.jedis.JedisSentineled;
import redis.clients.jedis.UnifiedJedis;
import redis.clients.jedis.providers.ConnectionProvider;
import redis.clients.jedis.providers.PooledConnectionProvider;
import redis.clients.jedis.providers.SentineledConnectionProvider;
import redis.clients.jedis.util.JedisURIHelper;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

public final class RedisClients
{
    private RedisClients() {}

    public static UnifiedJedis open(String redisUri, GenericObjectPoolConfig<Connection> pool, int timeoutMs)
    {
        ConnectionProvider connections = openProvider(redisUri, pool, timeoutMs);
        if (connections instanceof SentineledConnectionProvider sentinel) {
            return new JedisSentineled(sentinel);
        }
        return new JedisPooled((PooledConnectionProvider) connections);
    }

    public static ConnectionProvider openProvider(String redisUri, GenericObjectPoolConfig<Connection> pool, int timeoutMs)
    {
        Settings settings = settings(redisUri, System.getenv(), timeoutMs);
        if (settings.sentinels().isEmpty()) {
            return new PooledConnectionProvider(settings.endpoint(), settings.dataConfig(), pool);
        }
        return new SentineledConnectionProvider(settings.master(), settings.dataConfig(), pool, settings.sentinels(), settings.sentinelConfig());
    }

    record Settings(HostAndPort endpoint, JedisClientConfig dataConfig, Set<HostAndPort> sentinels, String master, JedisClientConfig sentinelConfig) {}

    static Settings settings(String redisUri, Map<String, String> env, int timeoutMs)
    {
        URI uri;
        DefaultJedisClientConfig.Builder data = DefaultJedisClientConfig.builder().timeoutMillis(timeoutMs);
        try {
            uri = URI.create(redisUri);
            int db = JedisURIHelper.getDBIndex(uri);
            if (!("redis".equals(uri.getScheme()) || "rediss".equals(uri.getScheme())) || uri.getHost() == null ||
                    uri.getPort() == 0 || uri.getPort() > 65535 || db < 0) {
                throw new IllegalArgumentException();
            }
            data.user(JedisURIHelper.getUser(uri)).password(JedisURIHelper.getPassword(uri)).database(db)
                    .protocol(JedisURIHelper.getRedisProtocol(uri));
        }
        catch (RuntimeException e) {
            // Parser errors may include the original URI and its credentials.
            throw new IllegalArgumentException("Invalid UQP_REDIS_URI");
        }
        Set<HostAndPort> nodes = sentinelNodes(env.get("UQP_REDIS_SENTINEL_NODES"));
        String master = env.getOrDefault("UQP_REDIS_SENTINEL_MASTER", "mymaster").trim();
        String user = env.get("UQP_REDIS_SENTINEL_USER");
        String password = env.get("UQP_REDIS_SENTINEL_PASSWORD");
        if (!nodes.isEmpty() && user != null && !user.isEmpty() && (password == null || password.isEmpty())) {
            throw new IllegalArgumentException("A Sentinel ACL user requires UQP_REDIS_SENTINEL_PASSWORD");
        }
        DefaultJedisClientConfig.Builder sentinel = DefaultJedisClientConfig.builder().timeoutMillis(timeoutMs)
                .user(user == null || user.isEmpty() ? null : user).password(password == null || password.isEmpty() ? null : password);
        String caFile = env.getOrDefault("UQP_REDIS_CA_FILE", "").trim();
        if ("rediss".equals(uri.getScheme())) {
            SSLParameters parameters = new SSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            data.ssl(true).sslParameters(parameters);
            sentinel.ssl(true).sslParameters(parameters);
            if (!caFile.isEmpty()) {
                SSLSocketFactory factory = trustCertificates(caFile);
                data.sslSocketFactory(factory);
                sentinel.sslSocketFactory(factory);
            }
        }
        else if (!caFile.isEmpty()) {
            throw new IllegalArgumentException("UQP_REDIS_CA_FILE requires a rediss URI");
        }
        HostAndPort endpoint = new HostAndPort(uri.getHost(), uri.getPort() == -1 ? 6379 : uri.getPort());
        return new Settings(endpoint, data.build(), nodes, master.isEmpty() ? "mymaster" : master, sentinel.build());
    }

    private static Set<HostAndPort> sentinelNodes(String list)
    {
        if (list == null || list.isBlank()) {
            return Set.of();
        }
        Set<HostAndPort> nodes = new LinkedHashSet<>();
        for (String item : list.split(",", -1)) {
            try {
                URI uri = URI.create("redis://" + item.trim());
                if (uri.getHost() == null || uri.getPort() < 1 || uri.getPort() > 65535 || !uri.getRawPath().isEmpty() ||
                        uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
                    throw new IllegalArgumentException();
                }
                nodes.add(new HostAndPort(uri.getHost(), uri.getPort()));
            }
            catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("UQP_REDIS_SENTINEL_NODES requires comma-separated host:port endpoints");
            }
        }
        return Set.copyOf(nodes);
    }

    private static SSLSocketFactory trustCertificates(String file)
    {
        try (var input = Files.newInputStream(Path.of(file))) {
            var certificates = CertificateFactory.getInstance("X.509").generateCertificates(input);
            if (certificates.isEmpty()) {
                throw new IllegalArgumentException("UQP_REDIS_CA_FILE contains no certificates");
            }
            KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
            store.load(null, null);
            int i = 0;
            for (var cert : certificates) {
                store.setCertificateEntry("redis-ca-" + i++, cert);
            }
            TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trust.init(store);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, trust.getTrustManagers(), null);
            return context.getSocketFactory();
        }
        catch (GeneralSecurityException | IOException e) {
            throw new IllegalArgumentException("Unable to load Redis trust certificates from UQP_REDIS_CA_FILE");
        }
    }
}
