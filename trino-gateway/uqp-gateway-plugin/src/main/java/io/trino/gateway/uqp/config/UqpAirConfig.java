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

import com.google.common.base.Splitter;
import io.airlift.configuration.Config;
import io.airlift.configuration.ConfigSecuritySensitive;
import io.airlift.units.Duration;
import io.airlift.units.MinDuration;
import io.trino.gateway.uqp.auth.CidrMatcher;
import io.trino.gateway.uqp.config.UqpConfig.Mode;
import io.trino.gateway.uqp.config.UqpConfig.TrinoRoutingSelectorMode;
import io.trino.gateway.uqp.config.UqpModels.TenantMeta;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.time.DateTimeException;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import static java.util.concurrent.TimeUnit.HOURS;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;

/**
 * The only declaration of the {@code uqp.*} keys under {@code serverConfig:}: types, defaults and validation.
 * Airlift binds it at startup and rejects unknown or invalid values; {@link UqpConfig#from(UqpAirConfig)} reads it.
 */
public class UqpAirConfig
{
    private static final Splitter LIST_SPLITTER = Splitter.on(',').trimResults().omitEmptyStrings();
    private static final Pattern OWNER_TENANT_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,31}$");

    private Mode mode = Mode.ANALYTIC;
    private String ownerTenant = "";
    private String ssoIntrospectionUrl = "";
    private String ssoAudience = "uqp-gateway";
    private Duration ssoTimeout = new Duration(3, SECONDS);
    private Duration personTokenTtl = new Duration(12, HOURS);
    private long authCacheSize = 100_000;
    private String serviceTokenKeyDir = "/etc/uqp/console-keys";
    private String trustedProxyCidrs = "";
    private String clientIpHeader = "X-Real-IP";
    private String hrUrl = "";
    private Duration hrTimeout = new Duration(3, SECONDS);
    private long identityCacheSize = 100_000;
    private String authzUrl = "";
    private Duration authzTimeout = new Duration(3, SECONDS);
    private long authzCacheSize = 200_000;
    private String parserUrl = "";
    private Duration parserTimeout = new Duration(2, SECONDS);
    private int parseCacheMaxSqlChars = 32_768;
    private Duration configReloadInterval = new Duration(30, SECONDS);
    private Duration adapterDnsReloadInterval = new Duration(5, SECONDS);
    private String redisUri = "";
    private Duration redisTimeout = new Duration(200, MILLISECONDS);
    private boolean redisRequireReplicaAck;
    private String dayOffset = "+08:00";
    private String defaultTrinoDatasource = "10";
    private String forwardSignKeyDir = "/etc/uqp/sign";
    private String forwardSignActiveKid = "k1";
    private String kafkaBootstrapServers = "";
    private String kafkaClientConfigFile = "";
    private String servingSnapshotSource = "console";
    private String servingSnapshotUrl = "";
    // LLD 1.3: on the persistent volume, so a restart while the console is down keeps the last snapshot
    private String servingSnapshotCacheFile = "/var/cache/uqp/serving-snapshot.json";
    private String servingSnapshotFallbackFile = "";
    private String servingInternalTokenFile = "/etc/uqp/internal-api/token";
    private String servingHmacKeyFile = "/etc/uqp/serving-hmac/key";
    private boolean servingHttpApiEnabled;
    private boolean servingTrinoSingleCoordinatorRequired;
    private TrinoRoutingSelectorMode trinoRoutingSelectorMode = TrinoRoutingSelectorMode.OFF;
    private int trinoRoutingSelectorCanaryPercent;

    @NotNull
    public Mode getMode()
    {
        return mode;
    }

    @Config("uqp.mode")
    public UqpAirConfig setMode(Mode mode)
    {
        this.mode = mode;
        return this;
    }

    @NotNull
    public String getOwnerTenant()
    {
        return ownerTenant;
    }

    @Config("uqp.owner-tenant")
    public UqpAirConfig setOwnerTenant(String ownerTenant)
    {
        this.ownerTenant = ownerTenant;
        return this;
    }

    @AssertTrue(message = "uqp.owner-tenant must be empty or a valid non-public tenant ID")
    public boolean isOwnerTenantValid()
    {
        if (ownerTenant == null || ownerTenant.isBlank()) {
            return true;
        }
        String trimmed = ownerTenant.trim();
        return !TenantMeta.PUBLIC.equals(trimmed) && OWNER_TENANT_PATTERN.matcher(trimmed).matches();
    }

    @NotNull
    public String getSsoIntrospectionUrl()
    {
        return ssoIntrospectionUrl;
    }

    @Config("uqp.auth.sso.introspection-url")
    public UqpAirConfig setSsoIntrospectionUrl(String ssoIntrospectionUrl)
    {
        this.ssoIntrospectionUrl = ssoIntrospectionUrl;
        return this;
    }

    @NotBlank
    public String getSsoAudience()
    {
        return ssoAudience;
    }

    @Config("uqp.auth.sso.audience")
    public UqpAirConfig setSsoAudience(String ssoAudience)
    {
        this.ssoAudience = ssoAudience;
        return this;
    }

    @NotNull
    @MinDuration("1ms")
    public Duration getSsoTimeout()
    {
        return ssoTimeout;
    }

    @Config("uqp.auth.sso.timeout")
    public UqpAirConfig setSsoTimeout(Duration ssoTimeout)
    {
        this.ssoTimeout = ssoTimeout;
        return this;
    }

    @NotNull
    @MinDuration("1m")
    public Duration getPersonTokenTtl()
    {
        return personTokenTtl;
    }

    @Config("uqp.auth.person-token.ttl")
    public UqpAirConfig setPersonTokenTtl(Duration personTokenTtl)
    {
        this.personTokenTtl = personTokenTtl;
        return this;
    }

    @Min(1)
    public long getAuthCacheSize()
    {
        return authCacheSize;
    }

    @Config("uqp.auth.cache-size")
    public UqpAirConfig setAuthCacheSize(long authCacheSize)
    {
        this.authCacheSize = authCacheSize;
        return this;
    }

    @NotNull
    public String getServiceTokenKeyDir()
    {
        return serviceTokenKeyDir;
    }

    @Config("uqp.auth.service-token.key-dir")
    public UqpAirConfig setServiceTokenKeyDir(String serviceTokenKeyDir)
    {
        this.serviceTokenKeyDir = serviceTokenKeyDir;
        return this;
    }

    @NotNull
    public String getTrustedProxyCidrs()
    {
        return trustedProxyCidrs;
    }

    @Config("uqp.access.trusted-proxy-cidrs")
    public UqpAirConfig setTrustedProxyCidrs(String trustedProxyCidrs)
    {
        this.trustedProxyCidrs = trustedProxyCidrs;
        return this;
    }

    @AssertTrue(message = "uqp.access.trusted-proxy-cidrs must be a comma-separated list of CIDRs such as 10.0.0.0/8")
    public boolean isTrustedProxyCidrsValid()
    {
        return splitList(trustedProxyCidrs).stream().allMatch(CidrMatcher::isValidCidr);
    }

    static List<String> splitList(String value)
    {
        return value == null ? List.of() : LIST_SPLITTER.splitToList(value);
    }

    @NotBlank
    public String getClientIpHeader()
    {
        return clientIpHeader;
    }

    @Config("uqp.access.client-ip-header")
    public UqpAirConfig setClientIpHeader(String clientIpHeader)
    {
        this.clientIpHeader = clientIpHeader;
        return this;
    }

    @NotNull
    public String getHrUrl()
    {
        return hrUrl;
    }

    @Config("uqp.identity.hr.url")
    public UqpAirConfig setHrUrl(String hrUrl)
    {
        this.hrUrl = hrUrl;
        return this;
    }

    @NotNull
    @MinDuration("1ms")
    public Duration getHrTimeout()
    {
        return hrTimeout;
    }

    @Config("uqp.identity.timeout")
    public UqpAirConfig setHrTimeout(Duration hrTimeout)
    {
        this.hrTimeout = hrTimeout;
        return this;
    }

    @Min(1)
    public long getIdentityCacheSize()
    {
        return identityCacheSize;
    }

    @Config("uqp.identity.cache-size")
    public UqpAirConfig setIdentityCacheSize(long identityCacheSize)
    {
        this.identityCacheSize = identityCacheSize;
        return this;
    }

    @NotNull
    public String getAuthzUrl()
    {
        return authzUrl;
    }

    @Config("uqp.authz.url")
    public UqpAirConfig setAuthzUrl(String authzUrl)
    {
        this.authzUrl = authzUrl;
        return this;
    }

    @NotNull
    @MinDuration("1ms")
    public Duration getAuthzTimeout()
    {
        return authzTimeout;
    }

    @Config("uqp.authz.timeout")
    public UqpAirConfig setAuthzTimeout(Duration authzTimeout)
    {
        this.authzTimeout = authzTimeout;
        return this;
    }

    @Min(1)
    public long getAuthzCacheSize()
    {
        return authzCacheSize;
    }

    @Config("uqp.authz.cache-size")
    public UqpAirConfig setAuthzCacheSize(long authzCacheSize)
    {
        this.authzCacheSize = authzCacheSize;
        return this;
    }

    @NotNull
    public String getParserUrl()
    {
        return parserUrl;
    }

    @Config("uqp.parser.url")
    public UqpAirConfig setParserUrl(String parserUrl)
    {
        this.parserUrl = parserUrl;
        return this;
    }

    @NotNull
    @MinDuration("1ms")
    public Duration getParserTimeout()
    {
        return parserTimeout;
    }

    @Config("uqp.parser.timeout")
    public UqpAirConfig setParserTimeout(Duration parserTimeout)
    {
        this.parserTimeout = parserTimeout;
        return this;
    }

    @Min(1)
    public int getParseCacheMaxSqlChars()
    {
        return parseCacheMaxSqlChars;
    }

    @Config("uqp.parse-cache.max-sql-chars")
    public UqpAirConfig setParseCacheMaxSqlChars(int parseCacheMaxSqlChars)
    {
        this.parseCacheMaxSqlChars = parseCacheMaxSqlChars;
        return this;
    }

    @NotNull
    @MinDuration("1s")
    public Duration getConfigReloadInterval()
    {
        return configReloadInterval;
    }

    @Config("uqp.config.reload-interval")
    public UqpAirConfig setConfigReloadInterval(Duration configReloadInterval)
    {
        this.configReloadInterval = configReloadInterval;
        return this;
    }

    @NotNull
    @MinDuration("1s")
    public Duration getAdapterDnsReloadInterval()
    {
        return adapterDnsReloadInterval;
    }

    @Config("uqp.adapter.dns-reload-interval")
    public UqpAirConfig setAdapterDnsReloadInterval(Duration adapterDnsReloadInterval)
    {
        this.adapterDnsReloadInterval = adapterDnsReloadInterval;
        return this;
    }

    @NotNull
    public String getRedisUri()
    {
        return redisUri;
    }

    @Config("uqp.redis.uri")
    @ConfigSecuritySensitive
    public UqpAirConfig setRedisUri(String redisUri)
    {
        this.redisUri = redisUri;
        return this;
    }

    @NotNull
    @MinDuration("1ms")
    public Duration getRedisTimeout()
    {
        return redisTimeout;
    }

    @Config("uqp.redis.timeout")
    public UqpAirConfig setRedisTimeout(Duration redisTimeout)
    {
        this.redisTimeout = redisTimeout;
        return this;
    }

    public boolean isRedisRequireReplicaAck()
    {
        return redisRequireReplicaAck;
    }

    @Config("uqp.redis.require-replica-ack")
    public UqpAirConfig setRedisRequireReplicaAck(boolean redisRequireReplicaAck)
    {
        this.redisRequireReplicaAck = redisRequireReplicaAck;
        return this;
    }

    @NotNull
    public String getDayOffset()
    {
        return dayOffset;
    }

    @Config("uqp.usage.day-offset")
    public UqpAirConfig setDayOffset(String dayOffset)
    {
        this.dayOffset = dayOffset;
        return this;
    }

    @AssertTrue(message = "uqp.usage.day-offset must be a UTC offset such as +08:00")
    public boolean isDayOffsetValid()
    {
        if (dayOffset == null) {
            return true;
        }
        try {
            ZoneOffset.of(dayOffset.trim());
            return true;
        }
        catch (DateTimeException _) {
            return false;
        }
    }

    @NotNull
    public String getDefaultTrinoDatasource()
    {
        return defaultTrinoDatasource;
    }

    @Config("uqp.default-trino-datasource")
    public UqpAirConfig setDefaultTrinoDatasource(String defaultTrinoDatasource)
    {
        this.defaultTrinoDatasource = defaultTrinoDatasource;
        return this;
    }

    @NotNull
    public String getForwardSignKeyDir()
    {
        return forwardSignKeyDir;
    }

    @Config("uqp.forward-sign.key-dir")
    public UqpAirConfig setForwardSignKeyDir(String forwardSignKeyDir)
    {
        this.forwardSignKeyDir = forwardSignKeyDir;
        return this;
    }

    @NotBlank
    public String getForwardSignActiveKid()
    {
        return forwardSignActiveKid;
    }

    @Config("uqp.forward-sign.active-kid")
    public UqpAirConfig setForwardSignActiveKid(String forwardSignActiveKid)
    {
        this.forwardSignActiveKid = forwardSignActiveKid;
        return this;
    }

    @NotNull
    public String getKafkaBootstrapServers()
    {
        return kafkaBootstrapServers;
    }

    @Config("uqp.kafka.bootstrap-servers")
    public UqpAirConfig setKafkaBootstrapServers(String kafkaBootstrapServers)
    {
        this.kafkaBootstrapServers = kafkaBootstrapServers;
        return this;
    }

    @NotNull
    public String getKafkaClientConfigFile()
    {
        return kafkaClientConfigFile;
    }

    @Config("uqp.kafka.client-config-file")
    public UqpAirConfig setKafkaClientConfigFile(String kafkaClientConfigFile)
    {
        this.kafkaClientConfigFile = kafkaClientConfigFile;
        return this;
    }

    @NotNull
    public String getServingSnapshotSource()
    {
        return servingSnapshotSource;
    }

    @Config("uqp.serving.snapshot-source")
    public UqpAirConfig setServingSnapshotSource(String servingSnapshotSource)
    {
        this.servingSnapshotSource = servingSnapshotSource;
        return this;
    }

    @AssertTrue(message = "uqp.serving.snapshot-source must be console or file")
    public boolean isServingSnapshotSourceValid()
    {
        return servingSnapshotSource == null || Set.of("console", "file").contains(servingSnapshotSource.trim().toLowerCase(Locale.ENGLISH));
    }

    @NotNull
    public String getServingSnapshotUrl()
    {
        return servingSnapshotUrl;
    }

    @Config("uqp.serving.snapshot-url")
    public UqpAirConfig setServingSnapshotUrl(String servingSnapshotUrl)
    {
        this.servingSnapshotUrl = servingSnapshotUrl;
        return this;
    }

    @NotNull
    public String getServingSnapshotCacheFile()
    {
        return servingSnapshotCacheFile;
    }

    @Config("uqp.serving.snapshot-cache-file")
    public UqpAirConfig setServingSnapshotCacheFile(String servingSnapshotCacheFile)
    {
        this.servingSnapshotCacheFile = servingSnapshotCacheFile;
        return this;
    }

    @NotNull
    public String getServingSnapshotFallbackFile()
    {
        return servingSnapshotFallbackFile;
    }

    @Config("uqp.serving.snapshot-fallback-file")
    public UqpAirConfig setServingSnapshotFallbackFile(String servingSnapshotFallbackFile)
    {
        this.servingSnapshotFallbackFile = servingSnapshotFallbackFile;
        return this;
    }

    @NotNull
    public String getServingInternalTokenFile()
    {
        return servingInternalTokenFile;
    }

    @Config("uqp.serving.internal-token-file")
    public UqpAirConfig setServingInternalTokenFile(String servingInternalTokenFile)
    {
        this.servingInternalTokenFile = servingInternalTokenFile;
        return this;
    }

    @NotNull
    public String getServingHmacKeyFile()
    {
        return servingHmacKeyFile;
    }

    @Config("uqp.serving.query-id-hmac-key-file")
    public UqpAirConfig setServingHmacKeyFile(String servingHmacKeyFile)
    {
        this.servingHmacKeyFile = servingHmacKeyFile;
        return this;
    }

    public boolean isServingHttpApiEnabled()
    {
        return servingHttpApiEnabled;
    }

    /**
     * The website entry's own JSON API (/uqp/v1/query/**), off by default: the website uses the Trino protocol.
     */
    @Config("uqp.serving.http-api.enabled")
    public UqpAirConfig setServingHttpApiEnabled(boolean servingHttpApiEnabled)
    {
        this.servingHttpApiEnabled = servingHttpApiEnabled;
        return this;
    }

    public boolean isServingTrinoSingleCoordinatorRequired()
    {
        return servingTrinoSingleCoordinatorRequired;
    }

    @Config("uqp.serving.trino-protocol.require-single-coordinator")
    public UqpAirConfig setServingTrinoSingleCoordinatorRequired(boolean required)
    {
        this.servingTrinoSingleCoordinatorRequired = required;
        return this;
    }

    @NotNull
    public TrinoRoutingSelectorMode getTrinoRoutingSelectorMode()
    {
        return trinoRoutingSelectorMode;
    }

    /**
     * How analytic Trino submissions invoke Trino Gateway's native {@code RoutingGroupSelector}
     * (FILE rules or EXTERNAL routing service) behind UQP's tenant and session-limit guardrails.
     */
    @Config("uqp.trino.routing-selector.mode")
    public UqpAirConfig setTrinoRoutingSelectorMode(TrinoRoutingSelectorMode trinoRoutingSelectorMode)
    {
        this.trinoRoutingSelectorMode = trinoRoutingSelectorMode;
        return this;
    }

    @Min(0)
    @Max(100)
    public int getTrinoRoutingSelectorCanaryPercent()
    {
        return trinoRoutingSelectorCanaryPercent;
    }

    @Config("uqp.trino.routing-selector.canary-percent")
    public UqpAirConfig setTrinoRoutingSelectorCanaryPercent(int trinoRoutingSelectorCanaryPercent)
    {
        this.trinoRoutingSelectorCanaryPercent = trinoRoutingSelectorCanaryPercent;
        return this;
    }
}
