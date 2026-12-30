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
package io.trino.gateway.uqp.policy;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.trino.gateway.uqp.config.UqpModels.AnalyticSnapshot;
import io.trino.gateway.uqp.config.UqpModels.EnterpriseIdentity;
import io.trino.gateway.uqp.config.UqpModels.QuotaOverrideMeta;
import io.trino.gateway.uqp.config.UqpModels.ResourceGroupMeta;
import io.trino.gateway.uqp.config.UqpModels.RgRuleMeta;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Picks the resource group of a submission (LLD 3.1) within its tenant: the first matching rule of the tenant's groups
 * in priority order, else the tenant's default group. Another tenant's rules and default group never apply.
 */
public final class ResourceGroupMatcher
{
    public record MatchedResourceGroup(ResourceGroupMeta effectiveRg, Long matchedRuleId) {}

    private record TimeWindow(LocalTime start, LocalTime end)
    {
        boolean contains(LocalTime now)
        {
            return start.isAfter(end)
                    // Overnight window such as 22:00-06:00
                    ? !now.isBefore(start) || !now.isAfter(end)
                    : !now.isBefore(start) && !now.isAfter(end);
        }
    }

    private record CompiledRule(
            RgRuleMeta rule,
            ResourceGroupMeta baseRg,
            boolean hasTimeWindows,
            List<TimeWindow> parsedWindows) {}

    private record SnapshotIndex(
            Map<String, List<CompiledRule>> rulesByTenant,
            Map<String, ResourceGroupMeta> defaultByTenant,
            Map<String, List<QuotaOverrideMeta>> overridesByRg) {}

    // Weak keys use reference identity (==) in Caffeine, so each AnalyticSnapshot is indexed once and GC'd on reload.
    private static final Cache<AnalyticSnapshot, SnapshotIndex> SNAPSHOT_INDEX_CACHE = Caffeine.newBuilder()
            .weakKeys()
            .maximumSize(16)
            .build();

    private ResourceGroupMatcher() {}

    /**
     * The matched group with its active quota overrides applied; empty when no rule of the tenant matches and the tenant
     * has no default group, which callers reject instead of running without limits.
     */
    public static Optional<MatchedResourceGroup> match(
            AnalyticSnapshot snapshot,
            EnterpriseIdentity identity,
            String cid,
            String tenant,
            ZoneOffset dayOffset)
    {
        return match(snapshot, identity, cid, tenant, Instant.now(), dayOffset);
    }

    static Optional<MatchedResourceGroup> match(
            AnalyticSnapshot snapshot,
            EnterpriseIdentity identity,
            String cid,
            String tenant,
            Instant now,
            ZoneOffset dayOffset)
    {
        SnapshotIndex index = SNAPSHOT_INDEX_CACHE.get(snapshot, ResourceGroupMatcher::buildIndex);
        List<CompiledRule> tenantRules = index.rulesByTenant().get(tenant);
        if (tenantRules != null && !tenantRules.isEmpty()) {
            LocalTime nowTime = now.atOffset(dayOffset).toLocalTime();
            for (CompiledRule compiled : tenantRules) {
                if (matchesRule(compiled, identity, cid, nowTime)) {
                    ResourceGroupMeta effective = applyOverrides(compiled.baseRg(), index.overridesByRg().get(compiled.baseRg().name()), identity.account(), now);
                    return Optional.of(new MatchedResourceGroup(effective, compiled.rule().id()));
                }
            }
        }
        ResourceGroupMeta defaultRg = index.defaultByTenant().get(tenant);
        if (defaultRg == null) {
            return Optional.empty();
        }
        ResourceGroupMeta effective = applyOverrides(defaultRg, index.overridesByRg().get(defaultRg.name()), identity.account(), now);
        return Optional.of(new MatchedResourceGroup(effective, null));
    }

    private static SnapshotIndex buildIndex(AnalyticSnapshot snapshot)
    {
        Map<String, List<CompiledRule>> rulesByTenant = new HashMap<>();
        for (RgRuleMeta rule : snapshot.rgRules()) {
            ResourceGroupMeta base = snapshot.resourceGroups().get(rule.resourceGroup());
            if (base == null) {
                continue;
            }
            boolean hasWindows = !rule.timeWindows().isEmpty();
            List<TimeWindow> parsedWindows = hasWindows ? parseTimeWindows(rule.timeWindows()) : List.of();
            rulesByTenant.computeIfAbsent(base.tenant(), _ -> new ArrayList<>())
                    .add(new CompiledRule(rule, base, hasWindows, parsedWindows));
        }

        // Several defaults in one tenant are a config mistake (the store reports it); the first by name wins so every pod agrees
        Map<String, ResourceGroupMeta> defaultByTenant = new HashMap<>();
        for (ResourceGroupMeta rg : snapshot.resourceGroups().values()) {
            if (!rg.isDefault()) {
                continue;
            }
            ResourceGroupMeta existing = defaultByTenant.get(rg.tenant());
            if (existing == null || rg.name().compareTo(existing.name()) < 0) {
                defaultByTenant.put(rg.tenant(), rg);
            }
        }

        Map<String, List<QuotaOverrideMeta>> overridesByRg = snapshot.quotaOverrides().isEmpty() ? Map.of() : new HashMap<>();
        for (QuotaOverrideMeta ov : snapshot.quotaOverrides()) {
            overridesByRg.computeIfAbsent(ov.resourceGroup(), _ -> new ArrayList<>()).add(ov);
        }

        return new SnapshotIndex(rulesByTenant, defaultByTenant, overridesByRg);
    }

    private static List<TimeWindow> parseTimeWindows(List<String> windows)
    {
        List<TimeWindow> parsed = new ArrayList<>(windows.size());
        for (String w : windows) {
            try {
                int dash = w.indexOf('-');
                if (dash <= 0 || dash >= w.length() - 1) {
                    continue;
                }
                LocalTime start = LocalTime.parse(w.substring(0, dash).trim());
                LocalTime end = LocalTime.parse(w.substring(dash + 1).trim());
                parsed.add(new TimeWindow(start, end));
            }
            catch (RuntimeException _) {
                // The store drops rules with unreadable windows; a stray one never matches
            }
        }
        return parsed.isEmpty() ? List.of() : List.copyOf(parsed);
    }

    private static boolean matchesRule(CompiledRule compiled, EnterpriseIdentity id, String cid, LocalTime now)
    {
        RgRuleMeta rule = compiled.rule();
        if (!rule.accounts().isEmpty() && !rule.accounts().contains(id.account())) {
            return false;
        }
        if (!rule.workloads().isEmpty() && (id.workload() == null || !rule.workloads().contains(id.workload()))) {
            return false;
        }
        if (!rule.dataSources().isEmpty() && !rule.dataSources().contains(cid)) {
            return false;
        }
        if (!rule.dataRoles().isEmpty() && !containsAny(rule.dataRoles(), id.dataRoles())) {
            return false;
        }
        // A department rule covers its sub-departments: the identity's path from the root contains the rule's department
        if (!rule.depts().isEmpty() && !containsAny(rule.depts(), id.deptPath())) {
            return false;
        }
        if (!compiled.hasTimeWindows()) {
            return true;
        }
        for (TimeWindow tw : compiled.parsedWindows()) {
            if (tw.contains(now)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsAny(List<String> candidates, Set<String> target)
    {
        if (target.isEmpty()) {
            return false;
        }
        for (String candidate : candidates) {
            if (target.contains(candidate)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsAny(List<String> candidates, List<String> target)
    {
        if (target.isEmpty()) {
            return false;
        }
        for (String candidate : candidates) {
            if (target.contains(candidate)) {
                return true;
            }
        }
        return false;
    }

    private static ResourceGroupMeta applyOverrides(ResourceGroupMeta base, List<QuotaOverrideMeta> overrides, String account, Instant now)
    {
        if (overrides == null || overrides.isEmpty()) {
            return base;
        }
        List<QuotaOverrideMeta> ordered = new ArrayList<>(overrides.size());
        for (QuotaOverrideMeta ov : overrides) {
            if (ov.account() == null) {
                ordered.add(ov);
            }
        }
        for (QuotaOverrideMeta ov : overrides) {
            if (ov.account() != null) {
                ordered.add(ov);
            }
        }
        ResourceGroupMeta curr = base;
        for (QuotaOverrideMeta ov : ordered) {
            if (!ov.expiresAt().isAfter(now)) {
                continue;
            }
            if (ov.account() != null && !ov.account().equals(account)) {
                continue;
            }
            curr = new ResourceGroupMeta(
                    curr.name(),
                    curr.tenant(),
                    curr.isDefault(),
                    ov.maxConcurrency() != null ? ov.maxConcurrency() : curr.maxConcurrency(),
                    ov.maxConcurrencyPerAccount() != null ? ov.maxConcurrencyPerAccount() : curr.maxConcurrencyPerAccount(),
                    ov.account() == null && ov.cpu1dMs() != null ? ov.cpu1dMs() : curr.cpu1dMs(),
                    ov.account() == null && ov.cpu7dMs() != null ? ov.cpu7dMs() : curr.cpu7dMs(),
                    ov.account() != null && ov.cpu1dMs() != null ? ov.cpu1dMs() : curr.accountCpu1dMs(),
                    ov.account() != null && ov.cpu7dMs() != null ? ov.cpu7dMs() : curr.accountCpu7dMs(),
                    ov.account() == null && ov.spark1dMs() != null ? ov.spark1dMs() : curr.spark1dMs(),
                    ov.account() == null && ov.spark7dMs() != null ? ov.spark7dMs() : curr.spark7dMs(),
                    ov.account() != null && ov.spark1dMs() != null ? ov.spark1dMs() : curr.accountSpark1dMs(),
                    ov.account() != null && ov.spark7dMs() != null ? ov.spark7dMs() : curr.accountSpark7dMs(),
                    curr.trinoMaxRunTimeSec(),
                    curr.trinoMaxCpuTimeSec(),
                    curr.trinoMaxScanBytes(),
                    curr.trinoMaxMemoryBytes(),
                    curr.sparkMaxRunTimeSec(),
                    curr.trinoGroup(),
                    curr.sparkPool(),
                    overrideConcurrency(ov.trinoMaxConcurrency(), ov.maxConcurrency(), curr.trinoMaxConcurrency()),
                    overrideConcurrency(ov.trinoMaxConcurrencyPerAccount(), ov.maxConcurrencyPerAccount(), curr.trinoMaxConcurrencyPerAccount()),
                    overrideConcurrency(ov.sparkMaxConcurrency(), ov.maxConcurrency(), curr.sparkMaxConcurrency()),
                    overrideConcurrency(ov.sparkMaxConcurrencyPerAccount(), ov.maxConcurrencyPerAccount(), curr.sparkMaxConcurrencyPerAccount()),
                    overrideConcurrency(ov.dbMaxConcurrency(), ov.maxConcurrency(), curr.dbMaxConcurrency()),
                    overrideConcurrency(ov.dbMaxConcurrencyPerAccount(), ov.maxConcurrencyPerAccount(), curr.dbMaxConcurrencyPerAccount()));
        }
        return curr;
    }

    private static Integer overrideConcurrency(Integer engineOverride, Integer legacyOverride, Integer current)
    {
        if (engineOverride != null) {
            return engineOverride;
        }
        return legacyOverride != null ? legacyOverride : current;
    }
}
