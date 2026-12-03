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

import io.trino.gateway.uqp.config.UqpModels.AnalyticSnapshot;
import io.trino.gateway.uqp.config.UqpModels.EnterpriseIdentity;
import io.trino.gateway.uqp.config.UqpModels.QuotaOverrideMeta;
import io.trino.gateway.uqp.config.UqpModels.ResourceGroupMeta;
import io.trino.gateway.uqp.config.UqpModels.RgRuleMeta;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * Picks the resource group of a submission (LLD 3.1) within its tenant: the first matching rule of the tenant's groups
 * in priority order, else the tenant's default group. Another tenant's rules and default group never apply.
 */
public final class ResourceGroupMatcher
{
    public record MatchedResourceGroup(ResourceGroupMeta effectiveRg, Long matchedRuleId) {}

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
        LocalTime nowTime = now.atOffset(dayOffset).toLocalTime();
        for (RgRuleMeta rule : snapshot.rgRules()) {
            ResourceGroupMeta base = snapshot.resourceGroups().get(rule.resourceGroup());
            // A rule belongs to the tenant of its resource group
            if (base != null && base.tenant().equals(tenant) && matchesRule(rule, identity, cid, nowTime)) {
                return Optional.of(new MatchedResourceGroup(applyOverrides(base, snapshot.quotaOverrides(), identity.account(), now), rule.id()));
            }
        }
        // Several defaults in one tenant are a config mistake (the store reports it); the first by name wins so every pod agrees
        return snapshot.resourceGroups().values().stream()
                .filter(rg -> rg.isDefault() && rg.tenant().equals(tenant))
                .min(Comparator.comparing(ResourceGroupMeta::name))
                .map(defaultRg -> new MatchedResourceGroup(applyOverrides(defaultRg, snapshot.quotaOverrides(), identity.account(), now), null));
    }

    private static boolean matchesRule(RgRuleMeta rule, EnterpriseIdentity id, String cid, LocalTime now)
    {
        if (!rule.accounts().isEmpty() && !rule.accounts().contains(id.account())) {
            return false;
        }
        if (!rule.workloads().isEmpty() && (id.workload() == null || !rule.workloads().contains(id.workload()))) {
            return false;
        }
        if (!rule.dataSources().isEmpty() && !rule.dataSources().contains(cid)) {
            return false;
        }
        if (!rule.dataRoles().isEmpty() && rule.dataRoles().stream().noneMatch(role -> id.dataRoles().contains(role))) {
            return false;
        }
        // A department rule covers its sub-departments: the identity's path from the root contains the rule's department
        if (!rule.depts().isEmpty() && rule.depts().stream().noneMatch(dept -> id.deptPath().contains(dept))) {
            return false;
        }
        return rule.timeWindows().isEmpty() || matchesAnyWindow(now, rule.timeWindows());
    }

    private static boolean matchesAnyWindow(LocalTime now, List<String> windows)
    {
        for (String w : windows) {
            try {
                String[] parts = w.split("-", 2);
                LocalTime start = LocalTime.parse(parts[0].trim());
                LocalTime end = LocalTime.parse(parts[1].trim());
                boolean inside = start.isAfter(end)
                        // Overnight window such as 22:00-06:00
                        ? !now.isBefore(start) || !now.isAfter(end)
                        : !now.isBefore(start) && !now.isAfter(end);
                if (inside) {
                    return true;
                }
            }
            catch (RuntimeException _) {
                // The store drops rules with unreadable windows; a stray one never matches
            }
        }
        return false;
    }

    private static ResourceGroupMeta applyOverrides(ResourceGroupMeta base, List<QuotaOverrideMeta> overrides, String account, Instant now)
    {
        ResourceGroupMeta curr = base;
        for (QuotaOverrideMeta ov : overrides) {
            if (!ov.resourceGroup().equals(base.name()) || !ov.expiresAt().isAfter(now)) {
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
                    curr.sparkPool());
        }
        return curr;
    }
}
