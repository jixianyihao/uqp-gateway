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

import java.time.Duration;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

/**
 * Runtime view of the {@code uqp.*} keys. Keys, defaults and validation live only in {@link UqpAirConfig}.
 */
public record UqpConfig(
        Mode mode,
        String ownerTenant,
        String ssoIntrospectionUrl,
        Duration ssoTimeout,
        String ssoAudience,
        Duration personTokenTtl,
        long authCacheSize,
        String serviceTokenKeyDir,
        List<String> trustedProxyCidrs,
        String clientIpHeader,
        String hrUrl,
        Duration hrTimeout,
        long identityCacheSize,
        String authzUrl,
        Duration authzTimeout,
        long authzCacheSize,
        String parserUrl,
        Duration parserTimeout,
        int parseCacheMaxSqlChars,
        Duration configReloadInterval,
        Duration adapterDnsReloadInterval,
        String redisUri,
        Duration redisTimeout,
        boolean redisRequireReplicaAck,
        ZoneOffset dayOffset,
        String defaultTrinoDatasource,
        String forwardSignKeyDir,
        String forwardSignActiveKid,
        String kafkaBootstrapServers,
        String kafkaClientConfigFile,
        String servingSnapshotSource,
        String servingSnapshotUrl,
        String servingSnapshotCacheFile,
        String servingSnapshotFallbackFile,
        String servingInternalTokenFile,
        String servingHmacKeyFile,
        boolean servingHttpApiEnabled,
        boolean servingTrinoSingleCoordinatorRequired,
        TrinoRoutingSelectorMode trinoRoutingSelectorMode,
        int trinoRoutingSelectorCanaryPercent,
        String gatewayInstanceId)
{
    public UqpConfig
    {
        ownerTenant = (ownerTenant == null || ownerTenant.isBlank()) ? "" : ownerTenant.trim();
    }

    public boolean isDedicated()
    {
        return ownerTenant != null && !ownerTenant.isEmpty();
    }

    public enum Mode
    {
        ANALYTIC,
        SERVING
    }

    public enum TrinoRoutingSelectorMode
    {
        OFF,
        SHADOW,
        CANARY,
        ACTIVE
    }

    public static UqpConfig from(UqpAirConfig c)
    {
        String podName = System.getenv("POD_NAME");
        return new UqpConfig(
                c.getMode(),
                c.getOwnerTenant() == null ? "" : c.getOwnerTenant().trim(),
                c.getSsoIntrospectionUrl().trim(),
                toJava(c.getSsoTimeout()),
                c.getSsoAudience().trim(),
                toJava(c.getPersonTokenTtl()),
                c.getAuthCacheSize(),
                c.getServiceTokenKeyDir().trim(),
                UqpAirConfig.splitList(c.getTrustedProxyCidrs()),
                c.getClientIpHeader().trim(),
                c.getHrUrl().trim(),
                toJava(c.getHrTimeout()),
                c.getIdentityCacheSize(),
                c.getAuthzUrl().trim(),
                toJava(c.getAuthzTimeout()),
                c.getAuthzCacheSize(),
                c.getParserUrl().trim(),
                toJava(c.getParserTimeout()),
                c.getParseCacheMaxSqlChars(),
                toJava(c.getConfigReloadInterval()),
                toJava(c.getAdapterDnsReloadInterval()),
                c.getRedisUri().trim(),
                toJava(c.getRedisTimeout()),
                c.isRedisRequireReplicaAck(),
                ZoneOffset.of(c.getDayOffset().trim()),
                c.getDefaultTrinoDatasource().trim(),
                c.getForwardSignKeyDir().trim(),
                c.getForwardSignActiveKid().trim(),
                c.getKafkaBootstrapServers().trim(),
                c.getKafkaClientConfigFile().trim(),
                c.getServingSnapshotSource().trim(),
                c.getServingSnapshotUrl().trim(),
                c.getServingSnapshotCacheFile().trim(),
                c.getServingSnapshotFallbackFile().trim(),
                c.getServingInternalTokenFile().trim(),
                c.getServingHmacKeyFile().trim(),
                c.isServingHttpApiEnabled(),
                c.isServingTrinoSingleCoordinatorRequired(),
                c.getTrinoRoutingSelectorMode(),
                c.getTrinoRoutingSelectorCanaryPercent(),
                podName == null || podName.isBlank() ? "uqp-gw-local" : podName);
    }

    /**
     * Builds the config from raw {@code serverConfig} properties with the server's defaults and validation (used by tests).
     */
    public static UqpConfig fromProperties(Map<String, String> properties)
    {
        try (ConfigurationFactory factory = new ConfigurationFactory(properties)) {
            return from(factory.build(UqpAirConfig.class));
        }
    }

    private static Duration toJava(io.airlift.units.Duration duration)
    {
        return Duration.ofMillis(duration.toMillis());
    }
}
