package io.uqp.redis;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import redis.clients.jedis.HostAndPort;

import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TestRedisClients
{
    @Test
    void standalonePreservesUriSettings()
    {
        var settings = RedisClients.settings("redis://:pass%3Aword@localhost:6381/3", Map.of(), 750);
        assertEquals(new HostAndPort("localhost", 6381), settings.endpoint());
        assertEquals(Set.of(), settings.sentinels());
        assertNull(settings.dataConfig().getUser());
        assertEquals("pass:word", settings.dataConfig().getPassword());
        assertEquals(3, settings.dataConfig().getDatabase());
        assertEquals(750, settings.dataConfig().getSocketTimeoutMillis());
        assertFalse(settings.dataConfig().isSsl());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sentinelAndDataUseSeparateCredentialsAndFollowTheUriTransport(boolean tls)
    {
        String scheme = tls ? "rediss" : "redis";
        var settings = RedisClients.settings(scheme + "://uqp-quota:d%40ta@writer:6379/4", Map.of(
                "UQP_REDIS_SENTINEL_NODES", " one:26379, [::1]:26380,one:26379",
                "UQP_REDIS_SENTINEL_USER", "uqp-discovery",
                "UQP_REDIS_SENTINEL_PASSWORD", "sentinel-password"), 2000);
        assertEquals(2, settings.sentinels().size());
        assertEquals("mymaster", settings.master());
        assertEquals("uqp-quota", settings.dataConfig().getUser());
        assertEquals("d@ta", settings.dataConfig().getPassword());
        assertEquals(4, settings.dataConfig().getDatabase());
        assertEquals("uqp-discovery", settings.sentinelConfig().getUser());
        assertEquals("sentinel-password", settings.sentinelConfig().getPassword());
        assertEquals(0, settings.sentinelConfig().getDatabase());
        assertEquals(tls, settings.dataConfig().isSsl());
        assertEquals(tls, settings.sentinelConfig().isSsl());
        if (tls) {
            assertEquals("HTTPS", settings.dataConfig().getSslParameters().getEndpointIdentificationAlgorithm());
            assertEquals("HTTPS", settings.sentinelConfig().getSslParameters().getEndpointIdentificationAlgorithm());
        }
    }

    @Test
    void rejectsInconsistentSentinelTransportAndMissingDiscoveryPassword()
    {
        String uri = "redis://uqp-quota:data-password@localhost:6379/0";
        String nodes = "s0:26379,s1:26379,s2:26379";
        var wrongTransport = assertThrows(IllegalArgumentException.class, () -> RedisClients.settings(uri,
                Map.of("UQP_REDIS_SENTINEL_NODES", nodes, "UQP_REDIS_CA_FILE", "unused.crt"), 250));
        assertEquals("UQP_REDIS_CA_FILE requires a rediss URI", wrongTransport.getMessage());
        var missingPassword = assertThrows(IllegalArgumentException.class, () -> RedisClients.settings(uri,
                Map.of("UQP_REDIS_SENTINEL_NODES", nodes, "UQP_REDIS_SENTINEL_USER", "uqp-discovery"), 250));
        assertEquals("A Sentinel ACL user requires UQP_REDIS_SENTINEL_PASSWORD", missingPassword.getMessage());
    }

    @Test
    void invalidEndpointsNeverEchoCredentials()
    {
        for (String input : new String[] {"one", "one:0", "one:65536", "one:26379,", "user:secret@one:26379", "one:26379/secret"}) {
            var failure = assertThrows(IllegalArgumentException.class, () -> RedisClients.settings(
                    "redis://localhost:6379", Map.of("UQP_REDIS_SENTINEL_NODES", input), 100));
            assertFalse(failure.toString().contains("secret"));
            assertNull(failure.getCause());
        }
        var failure = assertThrows(IllegalArgumentException.class, () -> RedisClients.settings("redis://secret@@host/abc", Map.of(), 100));
        assertFalse(failure.toString().contains("secret"));
        assertNull(failure.getCause());
    }
}
