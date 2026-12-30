package io.uqp.console.policy;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The console's copy of the gateway's resource-group choice, used for 试算 and for showing effective limits.
 * It must give the same answer as {@code io.trino.gateway.uqp.policy.ResourceGroupMatcher} in uqp-gateway-plugin:
 * once the query's tenant is known, only that tenant's rules and groups take part ({@link #ofTenant}); rules in
 * priority order, then id (the gateway loads them {@code ORDER BY priority, id}); else the tenant's group marked
 * default (the first by name when several are); else no group, which the gateway rejects with 503
 * RESOURCE_GROUP_NOT_CONFIGURED. Raises are applied in id order, as the gateway loads them.
 */
public final class ResourceGroupMatcher
{
    /** Why a group was chosen. */
    public enum Reason
    {
        RULE,
        DEFAULT,
        /** No rule matched and no group is marked default: the gateway rejects the query. */
        NONE
    }

    /** The facts about the caller that rules look at (UqpModels.EnterpriseIdentity). */
    public record Identity(String account, String workload, Set<String> dataRoles, List<String> deptPath)
    {
        public Identity
        {
            dataRoles = Set.copyOf(dataRoles);
            deptPath = List.copyOf(deptPath);
        }
    }

    /** Limits after temporary raises, with the ids of the raises that were applied. */
    public record Applied(ResourceGroup effective, List<Long> overrideIds) {}

    /** {@code base} and {@code effective} are null when the reason is {@link Reason#NONE}. */
    public record Match(ResourceGroup base, ResourceGroup effective, Rule rule, Reason reason, List<Long> overridesApplied) {}

    private ResourceGroupMatcher() {}

    /** One tenant's part of the configuration: its groups, and the rules whose group is one of them. */
    public record TenantView(List<Rule> rules, Map<String, ResourceGroup> groups) {}

    public static TenantView ofTenant(String tenant, List<Rule> rules, Map<String, ResourceGroup> groups)
    {
        Map<String, ResourceGroup> own = new java.util.TreeMap<>();
        groups.forEach((name, g) -> {
            if (tenant != null && tenant.equals(g.tenant())) {
                own.put(name, g);
            }
        });
        return new TenantView(rules.stream().filter(r -> own.containsKey(r.resourceGroup())).toList(), own);
    }

    /**
     * Picks the resource group for one query: the first rule by priority whose conditions all hold and whose group
     * exists, else the group marked default, else none; then applies the temporary raises active at {@code at}.
     *
     * @param dataSource the cid of the query; null never matches a rule that lists data sources
     */
    public static Match match(
            List<Rule> rules,
            Map<String, ResourceGroup> groups,
            List<QuotaOverride> overrides,
            Identity identity,
            String dataSource,
            Instant at,
            ZoneOffset dayOffset)
    {
        LocalTime time = at.atOffset(dayOffset).toLocalTime();
        for (Rule rule : byPriority(rules)) {
            if (matchesRule(rule, identity, dataSource, time)) {
                ResourceGroup base = groups.get(rule.resourceGroup());
                if (base != null) {
                    Applied applied = applyOverrides(base, overrides, identity.account(), at);
                    return new Match(base, applied.effective(), rule, Reason.RULE, applied.overrideIds());
                }
                // A rule whose group no longer exists is skipped and the search goes on.
            }
        }
        Optional<ResourceGroup> marked = groups.values().stream()
                .filter(ResourceGroup::isDefault)
                .min(Comparator.comparing(ResourceGroup::name));
        if (marked.isEmpty()) {
            return new Match(null, null, null, Reason.NONE, List.of());
        }
        Applied applied = applyOverrides(marked.get(), overrides, identity.account(), at);
        return new Match(marked.get(), applied.effective(), null, Reason.DEFAULT, applied.overrideIds());
    }

    /** Rules in the order they are tried: priority ascending, then id. */
    public static List<Rule> byPriority(List<Rule> rules)
    {
        List<Rule> sorted = new ArrayList<>(rules);
        sorted.sort(Comparator.comparingInt(Rule::priority).thenComparingLong(Rule::id));
        return sorted;
    }

    /** Every non-empty field must hold. */
    public static boolean matchesRule(Rule rule, Identity id, String dataSource, LocalTime now)
    {
        if (!rule.accounts().isEmpty() && !rule.accounts().contains(id.account())) {
            return false;
        }
        if (!rule.workloads().isEmpty() && !rule.workloads().contains(id.workload())) {
            return false;
        }
        if (!rule.dataSources().isEmpty() && (dataSource == null || !rule.dataSources().contains(dataSource))) {
            return false;
        }
        if (!rule.dataRoles().isEmpty() && rule.dataRoles().stream().noneMatch(id.dataRoles()::contains)) {
            return false;
        }
        if (!rule.depts().isEmpty() && rule.depts().stream().noneMatch(id.deptPath()::contains)) {
            return false;
        }
        return rule.timeWindows().isEmpty() || matchesAnyWindow(now, rule.timeWindows());
    }

    /**
     * {@code HH:mm-HH:mm}, both ends inclusive, a start after the end wraps past midnight, malformed entries are skipped.
     */
    public static boolean matchesAnyWindow(LocalTime now, List<String> windows)
    {
        for (String w : windows) {
            String[] parts = w.split("-", 2);
            if (parts.length != 2) {
                continue;
            }
            try {
                LocalTime start = LocalTime.parse(parts[0].trim());
                LocalTime end = LocalTime.parse(parts[1].trim());
                if (!start.isAfter(end)) {
                    if (!now.isBefore(start) && !now.isAfter(end)) {
                        return true;
                    }
                }
                else if (!now.isBefore(start) || !now.isAfter(end)) {
                    return true;
                }
            }
            catch (RuntimeException ignored) {
                // Same as the gateway: a malformed window never matches.
            }
        }
        return false;
    }

    /**
     * Every raise of this group that has not expired and is for the whole group or for this account is
     * applied in turn, later ones winning. Concurrency values replace the group's caps even for an account's own
     * raise; CPU/Spark values replace the group limits when the raise is for the whole group and the per-account limits
     * when it is for one account. Per-query caps and routing are never changed.
     *
     * @param account the caller, or null to see the limits that apply to the whole group
     */
    public static Applied applyOverrides(ResourceGroup base, List<QuotaOverride> overrides, String account, Instant now)
    {
        List<QuotaOverride> ordered = new ArrayList<>(overrides);
        ordered.sort(Comparator.comparing((QuotaOverride ov) -> ov.account() != null).thenComparingLong(QuotaOverride::id));
        ResourceGroup curr = base;
        List<Long> applied = new ArrayList<>();
        for (QuotaOverride ov : ordered) {
            if (!ov.resourceGroup().equals(base.name()) || !ov.expiresAt().isAfter(now)) {
                continue;
            }
            if (ov.account() != null && !ov.account().equals(account)) {
                continue;
            }
            boolean group = ov.account() == null;
            curr = new ResourceGroup(
                    curr.name(),
                    curr.tenant(),
                    curr.isDefault(),
                    ov.maxConcurrency() != null ? ov.maxConcurrency() : curr.maxConcurrency(),
                    ov.maxConcurrencyPerAccount() != null ? ov.maxConcurrencyPerAccount() : curr.maxConcurrencyPerAccount(),
                    group && ov.cpu1dSec() != null ? ov.cpu1dSec() : curr.cpu1dSec(),
                    group && ov.cpu7dSec() != null ? ov.cpu7dSec() : curr.cpu7dSec(),
                    !group && ov.cpu1dSec() != null ? ov.cpu1dSec() : curr.accountCpu1dSec(),
                    !group && ov.cpu7dSec() != null ? ov.cpu7dSec() : curr.accountCpu7dSec(),
                    group && ov.spark1dSec() != null ? ov.spark1dSec() : curr.spark1dSec(),
                    group && ov.spark7dSec() != null ? ov.spark7dSec() : curr.spark7dSec(),
                    !group && ov.spark1dSec() != null ? ov.spark1dSec() : curr.accountSpark1dSec(),
                    !group && ov.spark7dSec() != null ? ov.spark7dSec() : curr.accountSpark7dSec(),
                    curr.trinoMaxRunTimeSec(),
                    curr.trinoMaxCpuTimeSec(),
                    curr.trinoMaxScanBytes(),
                    curr.trinoMaxMemoryBytes(),
                    curr.sparkMaxRunTimeSec(),
                    curr.trinoGroup(),
                    curr.sparkPool(),
                    resolveEngineCap(ov.trinoMaxConcurrency(), ov.maxConcurrency(), curr.trinoMaxConcurrency()),
                    resolveEngineCap(ov.trinoMaxConcurrencyPerAccount(), ov.maxConcurrencyPerAccount(), curr.trinoMaxConcurrencyPerAccount()),
                    resolveEngineCap(ov.sparkMaxConcurrency(), ov.maxConcurrency(), curr.sparkMaxConcurrency()),
                    resolveEngineCap(ov.sparkMaxConcurrencyPerAccount(), ov.maxConcurrencyPerAccount(), curr.sparkMaxConcurrencyPerAccount()),
                    resolveEngineCap(ov.dbMaxConcurrency(), ov.maxConcurrency(), curr.dbMaxConcurrency()),
                    resolveEngineCap(ov.dbMaxConcurrencyPerAccount(), ov.maxConcurrencyPerAccount(), curr.dbMaxConcurrencyPerAccount()));
            applied.add(ov.id());
        }
        return new Applied(curr, List.copyOf(applied));
    }

    private static Integer resolveEngineCap(Integer engineOverride, Integer legacyOverride, Integer currentEngine)
    {
        if (engineOverride != null) {
            return engineOverride;
        }
        if (legacyOverride != null) {
            return legacyOverride;
        }
        return currentEngine;
    }
}
