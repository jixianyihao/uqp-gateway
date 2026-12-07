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

import io.airlift.configuration.ConfigurationFactory;
import io.airlift.configuration.ConfigurationInspector;
import io.airlift.configuration.ConfigurationInspector.ConfigAttribute;
import io.trino.gateway.uqp.config.UqpConfig.Mode;
import io.trino.gateway.uqp.config.UqpConfig.TrinoRoutingSelectorMode;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static io.airlift.configuration.ConfigBinder.configBinder;
import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestUqpConfig
{
    @Test
    void defaults()
    {
        UqpConfig config = UqpConfig.fromProperties(Map.of());

        assertThat(config.mode()).isEqualTo(Mode.ANALYTIC);
        assertThat(config.ownerTenant()).isEmpty();
        assertThat(config.isDedicated()).isFalse();
        assertThat(config.ssoTimeout()).isEqualTo(Duration.ofSeconds(3));
        assertThat(config.ssoAudience()).isEqualTo("uqp-gateway");
        assertThat(config.personTokenTtl()).isEqualTo(Duration.ofHours(12));
        assertThat(config.authCacheSize()).isEqualTo(100_000);
        assertThat(config.serviceTokenKeyDir()).isEqualTo("/etc/uqp/console-keys");
        assertThat(config.trustedProxyCidrs()).isEmpty();
        assertThat(config.clientIpHeader()).isEqualTo("X-Real-IP");
        assertThat(config.configReloadInterval()).isEqualTo(Duration.ofSeconds(30));
        assertThat(config.redisTimeout()).isEqualTo(Duration.ofMillis(200));
        assertThat(config.redisRequireReplicaAck()).isFalse();
        assertThat(config.dayOffset()).isEqualTo(ZoneOffset.ofHours(8));
        assertThat(config.forwardSignKeyDir()).isEqualTo("/etc/uqp/sign");
        assertThat(config.forwardSignActiveKid()).isEqualTo("k1");
        assertThat(config.servingSnapshotSource()).isEqualTo("console");
        // LLD 1.3: the cache lives on the persistent volume, not in the container's /tmp
        assertThat(config.servingSnapshotCacheFile()).isEqualTo("/var/cache/uqp/serving-snapshot.json");
        assertThat(config.servingInternalTokenFile()).isEqualTo("/etc/uqp/internal-api/token");
        // The website's own JSON API is off unless enabled
        assertThat(config.servingHttpApiEnabled()).isFalse();
        assertThat(UqpConfig.fromProperties(Map.of("uqp.serving.http-api.enabled", "true")).servingHttpApiEnabled()).isTrue();
        assertThat(config.trinoRoutingSelectorMode()).isEqualTo(TrinoRoutingSelectorMode.OFF);
        assertThat(config.trinoRoutingSelectorCanaryPercent()).isEqualTo(0);
    }

    @Test
    void parsesTypedValues()
    {
        UqpConfig config = UqpConfig.fromProperties(Map.of(
                "uqp.mode", "serving",
                "uqp.config.reload-interval", "1.5s",
                "uqp.auth.person-token.ttl", "8h",
                "uqp.access.trusted-proxy-cidrs", " 10.0.0.0/8 , 192.168.1.0/24 ",
                "uqp.usage.day-offset", "+00:00",
                "uqp.redis.require-replica-ack", "true",
                "uqp.auth.cache-size", "500",
                "uqp.auth.sso.audience", "bi-gateway",
                "uqp.trino.routing-selector.mode", "canary",
                "uqp.trino.routing-selector.canary-percent", "25"));

        assertThat(config.mode()).isEqualTo(Mode.SERVING);
        assertThat(config.configReloadInterval()).isEqualTo(Duration.ofMillis(1500));
        assertThat(config.personTokenTtl()).isEqualTo(Duration.ofHours(8));
        assertThat(config.trustedProxyCidrs()).containsExactly("10.0.0.0/8", "192.168.1.0/24");
        assertThat(config.dayOffset()).isEqualTo(ZoneOffset.UTC);
        assertThat(config.redisRequireReplicaAck()).isTrue();
        assertThat(config.authCacheSize()).isEqualTo(500);
        assertThat(config.ssoAudience()).isEqualTo("bi-gateway");
        assertThat(config.trinoRoutingSelectorMode()).isEqualTo(TrinoRoutingSelectorMode.CANARY);
        assertThat(config.trinoRoutingSelectorCanaryPercent()).isEqualTo(25);
        assertThat(UqpConfig.fromProperties(Map.of("uqp.mode", "ANALYTIC")).mode()).isEqualTo(Mode.ANALYTIC);
        assertThat(UqpConfig.fromProperties(Map.of("uqp.trino.routing-selector.mode", "SHADOW")).trinoRoutingSelectorMode())
                .isEqualTo(TrinoRoutingSelectorMode.SHADOW);
        assertThat(UqpConfig.fromProperties(Map.of("uqp.trino.routing-selector.mode", "ACTIVE")).trinoRoutingSelectorMode())
                .isEqualTo(TrinoRoutingSelectorMode.ACTIVE);

        UqpConfig dedicated = UqpConfig.fromProperties(Map.of("uqp.owner-tenant", " bi_team-1 "));
        assertThat(dedicated.ownerTenant()).isEqualTo("bi_team-1");
        assertThat(dedicated.isDedicated()).isTrue();
        UqpConfig blankOwner = UqpConfig.fromProperties(Map.of("uqp.owner-tenant", "   "));
        assertThat(blankOwner.ownerTenant()).isEmpty();
        assertThat(blankOwner.isDedicated()).isFalse();
    }

    @Test
    void rejectsInvalidValues()
    {
        // A typo in the mode used to fall back silently to the analytic allowlist
        assertInvalid("uqp.mode", "servng");
        assertInvalid("uqp.auth.cache-size", "many");
        assertInvalid("uqp.auth.cache-size", "0");
        assertInvalid("uqp.auth.sso.timeout", "soon");
        assertInvalid("uqp.config.reload-interval", "10ms");
        assertInvalid("uqp.access.trusted-proxy-cidrs", "10.0.0.0/33");
        assertInvalid("uqp.access.trusted-proxy-cidrs", "relay.example.com");
        assertInvalid("uqp.usage.day-offset", "+25:00");
        assertInvalid("uqp.auth.sso.audience", " ");
        assertInvalid("uqp.forward-sign.active-kid", "");
        assertInvalid("uqp.serving.snapshot-source", "redis");
        assertInvalid("uqp.serving.http-api.enabled", "maybe");
        assertInvalid("uqp.redis.require-replica-ack", "maybe");
        assertInvalid("uqp.trino.routing-selector.mode", "unknown");
        assertInvalid("uqp.trino.routing-selector.canary-percent", "-1");
        assertInvalid("uqp.trino.routing-selector.canary-percent", "101");
        assertInvalid("uqp.owner-tenant", "public");
        assertInvalid("uqp.owner-tenant", " public ");
        assertInvalid("uqp.owner-tenant", "BI");
        assertInvalid("uqp.owner-tenant", "-bi");
        assertInvalid("uqp.owner-tenant", "_bi");
        assertInvalid("uqp.owner-tenant", "bi.team");
        assertInvalid("uqp.owner-tenant", "a".repeat(33));
    }

    @Test
    void acceptsTheDeployedGatewayConfigurations()
    {
        // uqp.* keys as written in deploy/k8s-local/apps/01-gateway-analytic.yaml and 02-gateway-serving.yaml
        UqpConfig analytic = UqpConfig.fromProperties(Map.ofEntries(
                entry("uqp.mode", "analytic"),
                entry("uqp.auth.sso.introspection-url", "http://uqp-mock-enterprise.uqp.svc.cluster.local:8091/sso/introspect"),
                entry("uqp.auth.sso.timeout", "3s"),
                entry("uqp.auth.person-token.ttl", "12h"),
                entry("uqp.auth.service-token.key-dir", "/etc/uqp/console-keys"),
                entry("uqp.access.trusted-proxy-cidrs", "10.0.0.0/8,172.16.0.0/12,192.168.0.0/16,127.0.0.1/32"),
                entry("uqp.access.client-ip-header", "X-Real-IP"),
                entry("uqp.identity.hr.url", "http://uqp-mock-enterprise.uqp.svc.cluster.local:8091/hr"),
                entry("uqp.identity.timeout", "3s"),
                entry("uqp.authz.url", "http://uqp-mock-enterprise.uqp.svc.cluster.local:8091/authz"),
                entry("uqp.authz.timeout", "3s"),
                entry("uqp.parser.url", "http://uqp-sql-parser.uqp.svc.cluster.local:8090"),
                entry("uqp.parser.timeout", "2s"),
                entry("uqp.config.reload-interval", "10s"),
                entry("uqp.adapter.dns-reload-interval", "5s"),
                entry("uqp.redis.uri", "redis://uqp-redis.uqp.svc.cluster.local:6379/0"),
                entry("uqp.redis.timeout", "200ms"),
                entry("uqp.usage.day-offset", "+08:00"),
                entry("uqp.default-trino-datasource", "10"),
                entry("uqp.forward-sign.key-dir", "/etc/uqp/sign"),
                entry("uqp.forward-sign.active-kid", "k1"),
                entry("uqp.kafka.bootstrap-servers", "uqp-kafka.uqp.svc.cluster.local:9092")));
        assertThat(analytic.mode()).isEqualTo(Mode.ANALYTIC);
        assertThat(analytic.trustedProxyCidrs()).hasSize(4);
        assertThat(analytic.configReloadInterval()).isEqualTo(Duration.ofSeconds(10));

        // As in 02-gateway-serving.yaml: HTTPS snapshot, cache on the PVC, the serving token, no trusted relays
        UqpConfig serving = UqpConfig.fromProperties(Map.ofEntries(
                entry("uqp.mode", "serving"),
                entry("uqp.auth.service-token.key-dir", "/etc/uqp/console-keys"),
                entry("uqp.config.reload-interval", "30s"),
                entry("uqp.adapter.dns-reload-interval", "5s"),
                entry("uqp.forward-sign.key-dir", "/etc/uqp/sign"),
                entry("uqp.forward-sign.active-kid", "k1"),
                entry("uqp.kafka.bootstrap-servers", "uqp-kafka.uqp.svc.cluster.local:9092"),
                entry("uqp.serving.snapshot-source", "console"),
                entry("uqp.serving.snapshot-url", "https://uqp-console.uqp.svc.cluster.local:8443/internal/v1/serving/snapshot"),
                entry("uqp.serving.snapshot-cache-file", "/var/cache/uqp/serving-snapshot.json"),
                entry("uqp.serving.snapshot-fallback-file", "/etc/uqp/seed/serving-snapshot.json"),
                entry("uqp.serving.internal-token-file", "/etc/uqp/internal-api/token"),
                entry("uqp.serving.query-id-hmac-key-file", "/etc/uqp/serving-hmac/key")));
        assertThat(serving.mode()).isEqualTo(Mode.SERVING);
        assertThat(serving.servingSnapshotFallbackFile()).isEqualTo("/etc/uqp/seed/serving-snapshot.json");
        assertThat(serving.trustedProxyCidrs()).isEmpty();
        assertThat(serving.servingHttpApiEnabled()).isFalse();
        assertThat(List.of(serving.ssoAudience(), serving.clientIpHeader())).containsExactly("uqp-gateway", "X-Real-IP");
    }

    @Test
    void theRedisPasswordIsNeverPrinted()
    {
        // Airlift's Bootstrap prints every property at start, as ConfigurationInspector reads them; the Redis URI holds
        // the password (LLD 3), so it must be shown as [REDACTED]
        String uri = "redis://default:s3cret-pw@uqp-redis.uqp.svc.cluster.local:6379/0";
        try (ConfigurationFactory factory = new ConfigurationFactory(Map.of("uqp.redis.uri", uri))) {
            factory.registerConfigurationClasses(binder -> configBinder(binder).bindConfig(UqpAirConfig.class));
            assertThat(factory.build(UqpAirConfig.class).getRedisUri()).isEqualTo(uri);
            List<ConfigAttribute> printed = new ConfigurationInspector().inspect(factory).stream()
                    .flatMap(configRecord -> configRecord.getAttributes().stream())
                    .filter(attribute -> attribute.getPropertyName().equals("uqp.redis.uri"))
                    .toList();
            assertThat(printed).singleElement().satisfies(attribute -> {
                assertThat(attribute.getCurrentValue()).isEqualTo("[REDACTED]");
                assertThat(attribute.toString()).doesNotContain("s3cret-pw");
            });
        }
    }

    private static void assertInvalid(String key, String value)
    {
        assertThatThrownBy(() -> UqpConfig.fromProperties(Map.of(key, value)))
                .as("%s=%s", key, value)
                .hasMessageContaining(key);
    }
}
