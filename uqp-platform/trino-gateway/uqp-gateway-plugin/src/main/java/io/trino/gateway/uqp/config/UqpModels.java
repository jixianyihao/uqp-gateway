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

import io.trino.gateway.uqp.config.UqpConfig.TrinoRoutingSelectorMode;

import jakarta.annotation.Nullable;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class UqpModels
{
    private UqpModels() {}

    public enum AccountType
    {
        PERSON,
        SERVICE
    }

    public enum EngineType
    {
        TRINO,
        SPARK,
        MYSQL,
        CLICKHOUSE,
        DORIS
    }

    public enum SelectionStrategy
    {
        LEAST_LOAD,
        WEIGHTED,
        ROUND_ROBIN,
        RANDOM
    }

    /**
     * A catalog of a datasource; the permission name defaults to the catalog name.
     */
    public record CatalogMeta(String name, String permissionName) {}

    public record DataSourceMeta(
            String cid,
            String name,
            EngineType engine,
            List<CatalogMeta> catalogs,
            String adapterGroupAnalytic,
            String adapterGroupServing,
            String trinoClusterServing,
            boolean active) {}

    public record AdapterGroupMeta(
            String name,
            String groupSlug,
            String kind,
            String entry,
            String sparkPool,
            String statefulSet,
            String headlessService,
            int port,
            SelectionStrategy strategy,
            @Nullable String ownerTenant)
    {
        public AdapterGroupMeta(
                String name,
                String groupSlug,
                String kind,
                String entry,
                String sparkPool,
                String statefulSet,
                String headlessService,
                int port,
                SelectionStrategy strategy)
        {
            this(name, groupSlug, kind, entry, sparkPool, statefulSet, headlessService, port, strategy, null);
        }

        public boolean servesEntry(String expectedEntry)
        {
            return expectedEntry.equalsIgnoreCase(entry) && ("DB".equalsIgnoreCase(kind) || "SPARK".equalsIgnoreCase(kind));
        }

        public boolean supports(EngineType engine)
        {
            return switch (engine) {
                case SPARK -> "SPARK".equalsIgnoreCase(kind);
                case MYSQL, CLICKHOUSE, DORIS -> "DB".equalsIgnoreCase(kind);
                case TRINO -> false;
            };
        }
    }

    public record ServiceAccountMeta(
            String account,
            String tenant,
            String ownerType,
            String ownerId,
            String deptId,
            List<String> deptPath,
            String workload,
            boolean active) {}

    /**
     * A tenant ({@code uqp_tenant}, LLD 11.1). A quota is the most business-table queries the tenant may run at once on
     * that engine, whatever forwarding group or Spark pool they use; 0 runs none (it never means "no limit").
     */
    public record TenantMeta(String id, int trinoQuota, int sparkQuota, String vipTier)
    {
        /**
         * The tenant every account and resource group belongs to unless the console says otherwise; it always exists.
         */
        public static final String PUBLIC = "public";

        public TenantMeta(String id, int trinoQuota, int sparkQuota)
        {
            this(id, trinoQuota, sparkQuota, "NONE");
        }

        public TenantMeta
        {
            vipTier = (vipTier == null || vipTier.isBlank()) ? "NONE" : vipTier.trim().toUpperCase(java.util.Locale.ENGLISH);
        }
    }

    /**
     * A tenant's dedicated gateway endpoint ({@code uqp_tenant_gateway}).
     */
    public record TenantGatewayMeta(
            String tenant,
            String mode,
            String gatewayName,
            String endpointUrl)
    {
        public TenantGatewayMeta
        {
            tenant = tenant == null ? "" : tenant.trim();
            mode = mode == null ? "" : mode.trim();
            gatewayName = gatewayName == null ? "" : gatewayName.trim();
            endpointUrl = endpointUrl == null ? "" : endpointUrl.trim();
            if (tenant.isEmpty()) {
                throw new IllegalArgumentException("tenant is blank");
            }
            if (mode.isEmpty()) {
                throw new IllegalArgumentException("mode is blank");
            }
            if (endpointUrl.isEmpty()) {
                throw new IllegalArgumentException("endpointUrl is blank");
            }
        }
    }

    /**
     * Hot-reloaded Trino routing selector policy from {@code uqp_trino_routing_policy}.
     */
    public record TrinoRoutingPolicyMeta(
            TrinoRoutingSelectorMode mode,
            int canaryPercent,
            String externalUrl,
            int timeoutMs,
            boolean operatorConfigured)
    {
        public static final TrinoRoutingPolicyMeta DEFAULT = new TrinoRoutingPolicyMeta(TrinoRoutingSelectorMode.OFF, 0, "", 150, false);

        public TrinoRoutingPolicyMeta(
                TrinoRoutingSelectorMode mode,
                int canaryPercent,
                String externalUrl,
                int timeoutMs)
        {
            this(mode, canaryPercent, externalUrl, timeoutMs,
                    (mode != null && mode != TrinoRoutingSelectorMode.OFF) || (externalUrl != null && !externalUrl.isBlank()));
        }

        public TrinoRoutingPolicyMeta
        {
            mode = mode == null ? TrinoRoutingSelectorMode.OFF : mode;
            canaryPercent = Math.clamp(canaryPercent, 0, 100);
            externalUrl = externalUrl == null ? "" : externalUrl.trim();
            timeoutMs = Math.clamp(timeoutMs <= 0 ? 150 : timeoutMs, 10, 10_000);
        }
    }

    public enum TenantMemberKind
    {
        DEPT,
        PERSON
    }

    /**
     * The key of a {@code uqp_tenant_member} row: an HR department id as it appears on deptPath, or a person's account.
     */
    public record TenantMember(TenantMemberKind kind, String value) {}

    /**
     * The platform per-query ceiling ({@code uqp_query_ceiling}): the longest one Trino or Spark query may run, in
     * seconds; null when not set. The gateway sends the smaller of it and the resource group's value (LLD 2.5).
     */
    public record QueryCeiling(Integer trinoMaxRunTimeSec, Integer sparkMaxRunTimeSec)
    {
        public static final QueryCeiling NONE = new QueryCeiling(null, null);
    }

    public record ResourceGroupMeta(
            String name,
            String tenant,
            boolean isDefault,
            int maxConcurrency,
            int maxConcurrencyPerAccount,
            Long cpu1dMs,
            Long cpu7dMs,
            Long accountCpu1dMs,
            Long accountCpu7dMs,
            Long spark1dMs,
            Long spark7dMs,
            Long accountSpark1dMs,
            Long accountSpark7dMs,
            Integer trinoMaxRunTimeSec,
            Integer trinoMaxCpuTimeSec,
            Long trinoMaxScanBytes,
            Long trinoMaxMemoryBytes,
            Integer sparkMaxRunTimeSec,
            String trinoGroup,
            String sparkPool,
            @Nullable Integer trinoMaxConcurrency,
            @Nullable Integer trinoMaxConcurrencyPerAccount,
            @Nullable Integer sparkMaxConcurrency,
            @Nullable Integer sparkMaxConcurrencyPerAccount,
            @Nullable Integer dbMaxConcurrency,
            @Nullable Integer dbMaxConcurrencyPerAccount)
    {
        public ResourceGroupMeta(
                String name,
                String tenant,
                boolean isDefault,
                int maxConcurrency,
                int maxConcurrencyPerAccount,
                Long cpu1dMs,
                Long cpu7dMs,
                Long accountCpu1dMs,
                Long accountCpu7dMs,
                Long spark1dMs,
                Long spark7dMs,
                Long accountSpark1dMs,
                Long accountSpark7dMs,
                Integer trinoMaxRunTimeSec,
                Integer trinoMaxCpuTimeSec,
                Long trinoMaxScanBytes,
                Long trinoMaxMemoryBytes,
                Integer sparkMaxRunTimeSec,
                String trinoGroup,
                String sparkPool)
        {
            this(name, tenant, isDefault, maxConcurrency, maxConcurrencyPerAccount,
                    cpu1dMs, cpu7dMs, accountCpu1dMs, accountCpu7dMs,
                    spark1dMs, spark7dMs, accountSpark1dMs, accountSpark7dMs,
                    trinoMaxRunTimeSec, trinoMaxCpuTimeSec, trinoMaxScanBytes, trinoMaxMemoryBytes,
                    sparkMaxRunTimeSec, trinoGroup, sparkPool,
                    null, null, null, null, null, null);
        }

        public int maxConcurrencyFor(String engine)
        {
            if (engine == null) {
                return maxConcurrency;
            }
            return switch (engine) {
                case "trino" -> trinoMaxConcurrency != null ? trinoMaxConcurrency : maxConcurrency;
                case "spark" -> sparkMaxConcurrency != null ? sparkMaxConcurrency : maxConcurrency;
                case "db" -> dbMaxConcurrency != null ? dbMaxConcurrency : maxConcurrency;
                default -> maxConcurrency;
            };
        }

        public int maxConcurrencyPerAccountFor(String engine)
        {
            if (engine == null) {
                return maxConcurrencyPerAccount;
            }
            return switch (engine) {
                case "trino" -> trinoMaxConcurrencyPerAccount != null ? trinoMaxConcurrencyPerAccount : maxConcurrencyPerAccount;
                case "spark" -> sparkMaxConcurrencyPerAccount != null ? sparkMaxConcurrencyPerAccount : maxConcurrencyPerAccount;
                case "db" -> dbMaxConcurrencyPerAccount != null ? dbMaxConcurrencyPerAccount : maxConcurrencyPerAccount;
                default -> maxConcurrencyPerAccount;
            };
        }
    }

    public record RgRuleMeta(
            long id,
            int priority,
            String resourceGroup,
            List<String> accounts,
            List<String> dataRoles,
            List<String> depts,
            List<String> workloads,
            List<String> dataSources,
            List<String> timeWindows) {}

    public record QuotaOverrideMeta(
            String resourceGroup,
            String account,
            Integer maxConcurrency,
            Integer maxConcurrencyPerAccount,
            Long cpu1dMs,
            Long cpu7dMs,
            Long spark1dMs,
            Long spark7dMs,
            Instant expiresAt,
            @Nullable Integer trinoMaxConcurrency,
            @Nullable Integer trinoMaxConcurrencyPerAccount,
            @Nullable Integer sparkMaxConcurrency,
            @Nullable Integer sparkMaxConcurrencyPerAccount,
            @Nullable Integer dbMaxConcurrency,
            @Nullable Integer dbMaxConcurrencyPerAccount)
    {
        public QuotaOverrideMeta(
                String resourceGroup,
                String account,
                Integer maxConcurrency,
                Integer maxConcurrencyPerAccount,
                Long cpu1dMs,
                Long cpu7dMs,
                Long spark1dMs,
                Long spark7dMs,
                Instant expiresAt)
        {
            this(resourceGroup, account, maxConcurrency, maxConcurrencyPerAccount,
                    cpu1dMs, cpu7dMs, spark1dMs, spark7dMs, expiresAt,
                    null, null, null, null, null, null);
        }
    }

    public record TenantEngine(String tenant, EngineType engine) {}

    public record TenantAccount(TenantEngine scope, String account) {}

    public record ConcurrencyGrant(int extraSlots, Instant expiresAt) {}

    /** The protection survives grant expiry while already admitted queries may still hold overflow slots. */
    public record TenantConcurrencyPolicy(
            Map<TenantAccount, ConcurrencyGrant> grants,
            Map<TenantEngine, ConcurrencyGrant> sharedGrants,
            Set<TenantEngine> protectedScopes,
            boolean protectionLoaded)
    {
        public TenantConcurrencyPolicy(Map<TenantAccount, ConcurrencyGrant> grants, Set<TenantEngine> protectedScopes, boolean protectionLoaded)
        {
            this(grants, Map.of(), protectedScopes, protectionLoaded);
        }

        public static final TenantConcurrencyPolicy EMPTY = new TenantConcurrencyPolicy(Map.of(), Set.of(), true);
    }

    public record GuardRuleMeta(
            String tenant,
            String cid,
            String workload,
            int maxRunTimeSec,
            long maxRows,
            long maxBytes,
            int maxConcurrencyPerInstance)
    {
        public GuardRuleMeta
        {
            tenant = (tenant == null || tenant.isBlank()) ? "*" : tenant.trim();
        }

        public GuardRuleMeta(
                String cid,
                String workload,
                int maxRunTimeSec,
                long maxRows,
                long maxBytes,
                int maxConcurrencyPerInstance)
        {
            this("*", cid, workload, maxRunTimeSec, maxRows, maxBytes, maxConcurrencyPerInstance);
        }
    }

    /**
     * The analytic gateway's view of the config DB. {@code adapterCaps} is keyed by {@code <adapter group>:<cid>}.
     * {@code tenants} and {@code tenantMembers} are {@code uqp_tenant} and {@code uqp_tenant_member}; the allow-list
     * ({@code uqp_tenant_allow}) is checked by the console when it saves, so the gateway never reads it.
     */
    public record AnalyticSnapshot(
            Map<String, DataSourceMeta> dataSourcesByCid,
            Map<String, DataSourceMeta> dataSourcesByCatalog,
            Map<String, AdapterGroupMeta> adapterGroupsByName,
            Map<String, AdapterGroupMeta> adapterGroupsBySlug,
            Map<String, AdapterGroupMeta> adapterGroupsBySparkPool,
            Map<String, ServiceAccountMeta> serviceAccounts,
            Set<String> revokedJtis,
            Map<String, String> tokenLevelsByJti,
            Map<String, Instant> personRevokedBefore,
            Map<String, ResourceGroupMeta> resourceGroups,
            List<RgRuleMeta> rgRules,
            List<QuotaOverrideMeta> quotaOverrides,
            Map<String, Integer> sparkPoolMaxConcurrency,
            Map<String, Integer> adapterCaps,
            List<GuardRuleMeta> guardRules,
            List<String> allowedNetworksAnalytic,
            Map<String, TenantMeta> tenants,
            Map<TenantMember, String> tenantMembers,
            QueryCeiling queryCeiling,
            TenantConcurrencyPolicy tenantConcurrency,
            TrinoRoutingPolicyMeta trinoRoutingPolicy,
            Map<String, Set<String>> tenantAllowedTrinoGroups,
            Map<String, Set<String>> tenantAllowedSparkPools,
            Map<String, QueryCeiling> tenantQueryCeilings,
            boolean tenantAllowLoaded,
            Map<String, TenantGatewayMeta> dedicatedAnalyticGateways)
    {
        public AnalyticSnapshot
        {
            dedicatedAnalyticGateways = dedicatedAnalyticGateways == null ? Map.of() : Map.copyOf(dedicatedAnalyticGateways);
        }

        public AnalyticSnapshot(
                Map<String, DataSourceMeta> dataSourcesByCid,
                Map<String, DataSourceMeta> dataSourcesByCatalog,
                Map<String, AdapterGroupMeta> adapterGroupsByName,
                Map<String, AdapterGroupMeta> adapterGroupsBySlug,
                Map<String, AdapterGroupMeta> adapterGroupsBySparkPool,
                Map<String, ServiceAccountMeta> serviceAccounts,
                Set<String> revokedJtis,
                Map<String, String> tokenLevelsByJti,
                Map<String, Instant> personRevokedBefore,
                Map<String, ResourceGroupMeta> resourceGroups,
                List<RgRuleMeta> rgRules,
                List<QuotaOverrideMeta> quotaOverrides,
                Map<String, Integer> sparkPoolMaxConcurrency,
                Map<String, Integer> adapterCaps,
                List<GuardRuleMeta> guardRules,
                List<String> allowedNetworksAnalytic,
                Map<String, TenantMeta> tenants,
                Map<TenantMember, String> tenantMembers,
                QueryCeiling queryCeiling,
                TenantConcurrencyPolicy tenantConcurrency,
                TrinoRoutingPolicyMeta trinoRoutingPolicy,
                Map<String, Set<String>> tenantAllowedTrinoGroups,
                Map<String, Set<String>> tenantAllowedSparkPools,
                Map<String, QueryCeiling> tenantQueryCeilings,
                boolean tenantAllowLoaded)
        {
            this(dataSourcesByCid, dataSourcesByCatalog, adapterGroupsByName, adapterGroupsBySlug, adapterGroupsBySparkPool,
                    serviceAccounts, revokedJtis, tokenLevelsByJti, personRevokedBefore, resourceGroups, rgRules, quotaOverrides,
                    sparkPoolMaxConcurrency, adapterCaps, guardRules, allowedNetworksAnalytic, tenants, tenantMembers, queryCeiling,
                    tenantConcurrency, trinoRoutingPolicy, tenantAllowedTrinoGroups, tenantAllowedSparkPools, tenantQueryCeilings,
                    tenantAllowLoaded, Map.of());
        }

        public AnalyticSnapshot(
                Map<String, DataSourceMeta> dataSourcesByCid,
                Map<String, DataSourceMeta> dataSourcesByCatalog,
                Map<String, AdapterGroupMeta> adapterGroupsByName,
                Map<String, AdapterGroupMeta> adapterGroupsBySlug,
                Map<String, AdapterGroupMeta> adapterGroupsBySparkPool,
                Map<String, ServiceAccountMeta> serviceAccounts,
                Set<String> revokedJtis,
                Map<String, String> tokenLevelsByJti,
                Map<String, Instant> personRevokedBefore,
                Map<String, ResourceGroupMeta> resourceGroups,
                List<RgRuleMeta> rgRules,
                List<QuotaOverrideMeta> quotaOverrides,
                Map<String, Integer> sparkPoolMaxConcurrency,
                Map<String, Integer> adapterCaps,
                List<GuardRuleMeta> guardRules,
                List<String> allowedNetworksAnalytic,
                Map<String, TenantMeta> tenants,
                Map<TenantMember, String> tenantMembers,
                QueryCeiling queryCeiling,
                TenantConcurrencyPolicy tenantConcurrency,
                TrinoRoutingPolicyMeta trinoRoutingPolicy,
                Map<String, Set<String>> tenantAllowedTrinoGroups,
                Map<String, Set<String>> tenantAllowedSparkPools,
                Map<String, QueryCeiling> tenantQueryCeilings)
        {
            this(dataSourcesByCid, dataSourcesByCatalog, adapterGroupsByName, adapterGroupsBySlug, adapterGroupsBySparkPool,
                    serviceAccounts, revokedJtis, tokenLevelsByJti, personRevokedBefore, resourceGroups, rgRules, quotaOverrides,
                    sparkPoolMaxConcurrency, adapterCaps, guardRules, allowedNetworksAnalytic, tenants, tenantMembers, queryCeiling,
                    tenantConcurrency, trinoRoutingPolicy, tenantAllowedTrinoGroups, tenantAllowedSparkPools, tenantQueryCeilings, false);
        }
        public AnalyticSnapshot(
                Map<String, DataSourceMeta> dataSourcesByCid,
                Map<String, DataSourceMeta> dataSourcesByCatalog,
                Map<String, AdapterGroupMeta> adapterGroupsByName,
                Map<String, AdapterGroupMeta> adapterGroupsBySlug,
                Map<String, AdapterGroupMeta> adapterGroupsBySparkPool,
                Map<String, ServiceAccountMeta> serviceAccounts,
                Set<String> revokedJtis,
                Map<String, String> tokenLevelsByJti,
                Map<String, Instant> personRevokedBefore,
                Map<String, ResourceGroupMeta> resourceGroups,
                List<RgRuleMeta> rgRules,
                List<QuotaOverrideMeta> quotaOverrides,
                Map<String, Integer> sparkPoolMaxConcurrency,
                Map<String, Integer> adapterCaps,
                List<GuardRuleMeta> guardRules,
                List<String> allowedNetworksAnalytic,
                Map<String, TenantMeta> tenants,
                Map<TenantMember, String> tenantMembers,
                QueryCeiling queryCeiling,
                TenantConcurrencyPolicy tenantConcurrency,
                TrinoRoutingPolicyMeta trinoRoutingPolicy,
                Map<String, Set<String>> tenantAllowedTrinoGroups,
                Map<String, Set<String>> tenantAllowedSparkPools)
        {
            this(dataSourcesByCid, dataSourcesByCatalog, adapterGroupsByName, adapterGroupsBySlug, adapterGroupsBySparkPool,
                    serviceAccounts, revokedJtis, tokenLevelsByJti, personRevokedBefore, resourceGroups, rgRules, quotaOverrides,
                    sparkPoolMaxConcurrency, adapterCaps, guardRules, allowedNetworksAnalytic, tenants, tenantMembers, queryCeiling,
                    tenantConcurrency, trinoRoutingPolicy, tenantAllowedTrinoGroups, tenantAllowedSparkPools, Map.of());
        }

        public AnalyticSnapshot(
                Map<String, DataSourceMeta> dataSourcesByCid,
                Map<String, DataSourceMeta> dataSourcesByCatalog,
                Map<String, AdapterGroupMeta> adapterGroupsByName,
                Map<String, AdapterGroupMeta> adapterGroupsBySlug,
                Map<String, AdapterGroupMeta> adapterGroupsBySparkPool,
                Map<String, ServiceAccountMeta> serviceAccounts,
                Set<String> revokedJtis,
                Map<String, String> tokenLevelsByJti,
                Map<String, Instant> personRevokedBefore,
                Map<String, ResourceGroupMeta> resourceGroups,
                List<RgRuleMeta> rgRules,
                List<QuotaOverrideMeta> quotaOverrides,
                Map<String, Integer> sparkPoolMaxConcurrency,
                Map<String, Integer> adapterCaps,
                List<GuardRuleMeta> guardRules,
                List<String> allowedNetworksAnalytic,
                Map<String, TenantMeta> tenants,
                Map<TenantMember, String> tenantMembers,
                QueryCeiling queryCeiling,
                TenantConcurrencyPolicy tenantConcurrency,
                TrinoRoutingPolicyMeta trinoRoutingPolicy)
        {
            this(dataSourcesByCid, dataSourcesByCatalog, adapterGroupsByName, adapterGroupsBySlug, adapterGroupsBySparkPool,
                    serviceAccounts, revokedJtis, tokenLevelsByJti, personRevokedBefore, resourceGroups, rgRules, quotaOverrides,
                    sparkPoolMaxConcurrency, adapterCaps, guardRules, allowedNetworksAnalytic, tenants, tenantMembers, queryCeiling,
                    tenantConcurrency, trinoRoutingPolicy, Map.of(), Map.of(), Map.of());
        }

        public AnalyticSnapshot(
                Map<String, DataSourceMeta> dataSourcesByCid,
                Map<String, DataSourceMeta> dataSourcesByCatalog,
                Map<String, AdapterGroupMeta> adapterGroupsByName,
                Map<String, AdapterGroupMeta> adapterGroupsBySlug,
                Map<String, AdapterGroupMeta> adapterGroupsBySparkPool,
                Map<String, ServiceAccountMeta> serviceAccounts,
                Set<String> revokedJtis,
                Map<String, String> tokenLevelsByJti,
                Map<String, Instant> personRevokedBefore,
                Map<String, ResourceGroupMeta> resourceGroups,
                List<RgRuleMeta> rgRules,
                List<QuotaOverrideMeta> quotaOverrides,
                Map<String, Integer> sparkPoolMaxConcurrency,
                Map<String, Integer> adapterCaps,
                List<GuardRuleMeta> guardRules,
                List<String> allowedNetworksAnalytic,
                Map<String, TenantMeta> tenants,
                Map<TenantMember, String> tenantMembers,
                QueryCeiling queryCeiling,
                TenantConcurrencyPolicy tenantConcurrency)
        {
            this(dataSourcesByCid, dataSourcesByCatalog, adapterGroupsByName, adapterGroupsBySlug, adapterGroupsBySparkPool,
                    serviceAccounts, revokedJtis, tokenLevelsByJti, personRevokedBefore, resourceGroups, rgRules, quotaOverrides,
                    sparkPoolMaxConcurrency, adapterCaps, guardRules, allowedNetworksAnalytic, tenants, tenantMembers, queryCeiling,
                    tenantConcurrency, TrinoRoutingPolicyMeta.DEFAULT);
        }

        public AnalyticSnapshot(
                Map<String, DataSourceMeta> dataSourcesByCid,
                Map<String, DataSourceMeta> dataSourcesByCatalog,
                Map<String, AdapterGroupMeta> adapterGroupsByName,
                Map<String, AdapterGroupMeta> adapterGroupsBySlug,
                Map<String, AdapterGroupMeta> adapterGroupsBySparkPool,
                Map<String, ServiceAccountMeta> serviceAccounts,
                Set<String> revokedJtis,
                Map<String, String> tokenLevelsByJti,
                Map<String, Instant> personRevokedBefore,
                Map<String, ResourceGroupMeta> resourceGroups,
                List<RgRuleMeta> rgRules,
                List<QuotaOverrideMeta> quotaOverrides,
                Map<String, Integer> sparkPoolMaxConcurrency,
                Map<String, Integer> adapterCaps,
                List<GuardRuleMeta> guardRules,
                List<String> allowedNetworksAnalytic,
                Map<String, TenantMeta> tenants,
                Map<TenantMember, String> tenantMembers,
                QueryCeiling queryCeiling)
        {
            this(dataSourcesByCid, dataSourcesByCatalog, adapterGroupsByName, adapterGroupsBySlug, adapterGroupsBySparkPool,
                    serviceAccounts, revokedJtis, tokenLevelsByJti, personRevokedBefore, resourceGroups, rgRules, quotaOverrides,
                    sparkPoolMaxConcurrency, adapterCaps, guardRules, allowedNetworksAnalytic, tenants, tenantMembers, queryCeiling,
                    TenantConcurrencyPolicy.EMPTY, TrinoRoutingPolicyMeta.DEFAULT);
        }

        public static final AnalyticSnapshot EMPTY = new AnalyticSnapshot(
                Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(),
                Set.of(), Map.of(), Map.of(), Map.of(), List.of(), List.of(),
                Map.of(), Map.of(), List.of(), List.of(), Map.of(), Map.of(), QueryCeiling.NONE,
                new TenantConcurrencyPolicy(Map.of(), Set.of(), false), TrinoRoutingPolicyMeta.DEFAULT);

        public AnalyticSnapshot withTenantConcurrency(TenantConcurrencyPolicy policy)
        {
            return new AnalyticSnapshot(dataSourcesByCid, dataSourcesByCatalog, adapterGroupsByName, adapterGroupsBySlug, adapterGroupsBySparkPool,
                    serviceAccounts, revokedJtis, tokenLevelsByJti, personRevokedBefore, resourceGroups, rgRules, quotaOverrides,
                    sparkPoolMaxConcurrency, adapterCaps, guardRules, allowedNetworksAnalytic, tenants, tenantMembers, queryCeiling,
                    policy, trinoRoutingPolicy, tenantAllowedTrinoGroups, tenantAllowedSparkPools, tenantQueryCeilings, tenantAllowLoaded,
                    dedicatedAnalyticGateways);
        }
    }

    /**
     * A website data source: a Trino one runs on {@code trinoCluster} (with optional allowed {@code catalogs} boundary),
     * any other on an adapter of {@code adapterGroup}.
     */
    public record ServingDataSource(EngineType engine, String adapterGroup, String trinoCluster, Set<String> catalogs)
    {
        public ServingDataSource
        {
            catalogs = catalogs == null ? Set.of() : Set.copyOf(catalogs);
        }

        public ServingDataSource(EngineType engine, String adapterGroup, String trinoCluster)
        {
            this(engine, adapterGroup, trinoCluster, Set.of());
        }
    }

    /**
     * The (cid, SERVING) guard rule. A null cap is not sent, so the adapter applies its own default.
     */
    public record ServingGuardRule(int maxRunTimeSec, Long maxRows, Long maxBytes, Integer maxConcurrencyPerInstance) {}

    /**
     * A website service account as the console lists it (only ACTIVE SERVING accounts are listed).
     */
    public record ServingAccount(String status, String workload, String tenant)
    {
        public ServingAccount
        {
            tenant = (tenant == null || tenant.isBlank()) ? TenantMeta.PUBLIC : tenant.trim();
        }

        public ServingAccount(String status, String workload)
        {
            this(status, workload, TenantMeta.PUBLIC);
        }

        public boolean isActiveServing()
        {
            return "ACTIVE".equalsIgnoreCase(status) && "SERVING".equalsIgnoreCase(workload);
        }
    }

    /**
     * The website entry's configuration, as {@code GET /internal/v1/serving/snapshot} returns it (LLD 6.2).
     */
    public record ServingSnapshot(
            String version,
            List<String> allowedNetworks,
            Map<String, ServingAccount> serviceAccounts,
            Set<String> revokedJtis,
            Map<String, AdapterGroupMeta> adapterGroups,
            Map<String, String> trinoBackends,
            Map<String, ServingDataSource> datasources,
            Map<String, Set<String>> servingGrants,
            Map<String, ServingGuardRule> guardRules,
            Map<String, TenantGatewayMeta> dedicatedGateways)
    {
        public static final ServingSnapshot EMPTY = new ServingSnapshot(
                "empty", List.of(), Map.of(), Set.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of());

        public ServingSnapshot(
                String version,
                List<String> allowedNetworks,
                Map<String, ServingAccount> serviceAccounts,
                Set<String> revokedJtis,
                Map<String, AdapterGroupMeta> adapterGroups,
                Map<String, String> trinoBackends,
                Map<String, ServingDataSource> datasources,
                Map<String, Set<String>> servingGrants,
                Map<String, ServingGuardRule> guardRules)
        {
            this(version, allowedNetworks, serviceAccounts, revokedJtis, adapterGroups, trinoBackends, datasources, servingGrants, guardRules, Map.of());
        }

        public ServingSnapshot
        {
            // Never null, so no request can fail on a missing part
            version = version == null ? "" : version;
            allowedNetworks = allowedNetworks == null ? List.of() : List.copyOf(allowedNetworks);
            serviceAccounts = serviceAccounts == null ? Map.of() : Map.copyOf(serviceAccounts);
            revokedJtis = revokedJtis == null ? Set.of() : Set.copyOf(revokedJtis);
            adapterGroups = adapterGroups == null ? Map.of() : Map.copyOf(adapterGroups);
            trinoBackends = trinoBackends == null ? Map.of() : Map.copyOf(trinoBackends);
            datasources = datasources == null ? Map.of() : Map.copyOf(datasources);
            servingGrants = servingGrants == null ? Map.of() : Map.copyOf(servingGrants);
            guardRules = guardRules == null ? Map.of() : Map.copyOf(guardRules);
            dedicatedGateways = dedicatedGateways == null ? Map.of() : Map.copyOf(dedicatedGateways);
        }
    }

    public record AuthenticatedIdentity(
            String account,
            AccountType accountType,
            String workload,
            String level,
            String jti,
            String clientIp) {}

    public record EnterpriseIdentity(
            String account,
            AccountType accountType,
            String employeeId,
            List<String> deptPath,
            String ownerType,
            String ownerId,
            String workload,
            Set<String> dataRoles,
            Map<String, String> attributes) {}

    public record TableId(String permissionName, String schema, String table)
    {
        public String fullName()
        {
            return displayPart(permissionName) + "." + displayPart(schema) + "." + displayPart(table);
        }

        private static String displayPart(String part)
        {
            return part.contains(".") || part.contains("\"") ? "\"" + part.replace("\"", "\"\"") + "\"" : part;
        }
    }

    public record TableAccess(String permissionName, String schema, String table, boolean write)
    {
        public TableId tableId()
        {
            return new TableId(permissionName, schema, table);
        }
    }

    public record TableGrantResult(String fullName, boolean write, boolean allowed, List<String> grantedBy) {}

    public record AuthzDecision(boolean allowed, List<TableGrantResult> results, List<String> deniedTables) {}
}
