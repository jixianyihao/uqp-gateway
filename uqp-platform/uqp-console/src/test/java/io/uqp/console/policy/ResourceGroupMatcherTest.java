package io.uqp.console.policy;

import io.uqp.console.policy.ResourceGroupMatcher.Applied;
import io.uqp.console.policy.ResourceGroupMatcher.Identity;
import io.uqp.console.policy.ResourceGroupMatcher.Match;
import io.uqp.console.policy.ResourceGroupMatcher.Reason;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the console's matcher to the gateway's
 * trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/policy/ResourceGroupMatcher.java.
 */
class ResourceGroupMatcherTest
{
    private static final ZoneOffset CST = ZoneOffset.ofHours(8);
    /** 12:00 at +08:00. */
    private static final Instant NOON = Instant.parse("2026-12-01T04:00:00Z");

    private static ResourceGroup group(String name, boolean isDefault)
    {
        return new ResourceGroup(name, "public", isDefault, 10, 3,
                3600L, 14400L, 1200L, 4800L,
                3600L, 14400L, 1200L, 4800L,
                120, 60, 1L << 30, 1L << 29, 180, "adhoc", "pool-a");
    }

    private static Map<String, ResourceGroup> groups(ResourceGroup... gs)
    {
        Map<String, ResourceGroup> m = new LinkedHashMap<>();
        for (ResourceGroup g : gs) {
            m.put(g.name(), g);
        }
        return m;
    }

    private static Rule rule(long id, int priority, String group)
    {
        return new Rule(id, priority, group, List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
    }

    private static Rule rule(long id, int priority, String group, List<String> accounts, List<String> dataRoles,
            List<String> depts, List<String> workloads, List<String> dataSources, List<String> timeWindows)
    {
        return new Rule(id, priority, group, accounts, dataRoles, depts, workloads, dataSources, timeWindows);
    }

    private static Identity alice()
    {
        return new Identity("alice", "ADHOC", Set.of("r_analyst", "r_sales"), List.of("D0", "D_DATA", "D_BI"));
    }

    private static Identity identity(String account, String workload)
    {
        return new Identity(account, workload, Set.of(), List.of());
    }

    private static Match match(List<Rule> rules, Map<String, ResourceGroup> groups, List<QuotaOverride> overrides, Identity id, String cid, Instant at)
    {
        return ResourceGroupMatcher.match(rules, groups, overrides, id, cid, at, CST);
    }

    private static QuotaOverride override(long id, String group, String account, Integer mc, Integer mca, Long cpu1d, Long cpu7d, Long spark1d, Long spark7d, Instant expires)
    {
        return new QuotaOverride(id, group, account, mc, mca, cpu1d, cpu7d, spark1d, spark7d, expires);
    }

    // ------------------------------------------------------------------ choosing the group

    @Test
    void lowerPriorityNumberIsTriedFirst()
    {
        Map<String, ResourceGroup> gs = groups(group("rg_a", false), group("rg_b", false), group("rg_default", true));
        Match m = match(List.of(rule(1, 20, "rg_a"), rule(2, 10, "rg_b")), gs, List.of(), alice(), "10", NOON);
        assertEquals("rg_b", m.effective().name());
        assertEquals(2, m.rule().id());
        assertEquals(Reason.RULE, m.reason());
    }

    @Test
    void equalPrioritiesAreTriedInIdOrder()
    {
        // The gateway loads rules ORDER BY priority, id; the console tries them in the same order.
        Map<String, ResourceGroup> gs = groups(group("rg_a", false), group("rg_b", false));
        Match m = match(List.of(rule(7, 10, "rg_a"), rule(3, 10, "rg_b")), gs, List.of(), alice(), "10", NOON);
        assertEquals("rg_b", m.effective().name());
        assertEquals(List.of(3L, 7L), ResourceGroupMatcher.byPriority(List.of(rule(7, 10, "x"), rule(3, 10, "y"))).stream().map(Rule::id).toList());
    }

    @Test
    void ruleWhoseGroupIsMissingIsSkipped()
    {
        // The gateway keeps looking when a rule's group is missing.
        Map<String, ResourceGroup> gs = groups(group("rg_a", false), group("rg_default", true));
        Match m = match(List.of(rule(1, 1, "rg_gone"), rule(2, 2, "rg_a")), gs, List.of(), alice(), "10", NOON);
        assertEquals("rg_a", m.effective().name());
        assertEquals(2, m.rule().id());
    }

    @Test
    void noMatchingRuleUsesTheGroupMarkedDefault()
    {
        // No rule matched: the group marked default.
        Map<String, ResourceGroup> gs = groups(group("rg_vip", false), group("rg_default", true));
        Rule vipOnly = rule(1, 10, "rg_vip", List.of("vip_admin"), List.of(), List.of(), List.of(), List.of(), List.of());
        Match m = match(List.of(vipOnly), gs, List.of(), alice(), "10", NOON);
        assertEquals("rg_default", m.effective().name());
        assertNull(m.rule());
        assertEquals(Reason.DEFAULT, m.reason());
    }

    @Test
    void noRuleAndNoDefaultGroupMeansNoGroup()
    {
        // The gateway rejects such a query with 503 RESOURCE_GROUP_NOT_CONFIGURED; there is no built-in group any more.
        Match m = match(List.of(), groups(group("rg_a", false)), List.of(), alice(), "10", NOON);
        assertEquals(Reason.NONE, m.reason());
        assertNull(m.base());
        assertNull(m.effective());
        assertNull(m.rule());
        assertEquals(List.of(), m.overridesApplied());
    }

    @Test
    void severalDefaultGroupsUseTheFirstByName()
    {
        Match m = match(List.of(), groups(group("rg_z", true), group("rg_b", true)), List.of(), alice(), "10", NOON);
        assertEquals(Reason.DEFAULT, m.reason());
        assertEquals("rg_b", m.effective().name());
    }

    @Test
    void ruleWithNoConditionsMatchesEveryone()
    {
        Match m = match(List.of(rule(1, 5, "rg_a")), groups(group("rg_a", false)), List.of(), identity("svc_x", "ETL"), null, NOON);
        assertEquals("rg_a", m.effective().name());
    }

    // ------------------------------------------------------------------ conditions

    @Test
    void fieldsAreAndedAndValuesOred()
    {
        Rule r = rule(1, 1, "g", List.of("alice", "bob"), List.of(), List.of(), List.of("ADHOC"), List.of(), List.of());
        LocalTime t = LocalTime.NOON;
        assertTrue(ResourceGroupMatcher.matchesRule(r, identity("alice", "ADHOC"), "10", t));
        assertTrue(ResourceGroupMatcher.matchesRule(r, identity("bob", "ADHOC"), "10", t));
        assertFalse(ResourceGroupMatcher.matchesRule(r, identity("carol", "ADHOC"), "10", t));
        assertFalse(ResourceGroupMatcher.matchesRule(r, identity("alice", "ETL"), "10", t));
    }

    @Test
    void accountsAndWorkloadsCompareExactly()
    {
        LocalTime t = LocalTime.NOON;
        Rule upper = rule(1, 1, "g", List.of("Alice"), List.of(), List.of(), List.of(), List.of(), List.of());
        assertFalse(ResourceGroupMatcher.matchesRule(upper, identity("alice", "ADHOC"), "10", t));
        Rule lowerWorkload = rule(1, 1, "g", List.of(), List.of(), List.of(), List.of("adhoc"), List.of(), List.of());
        assertFalse(ResourceGroupMatcher.matchesRule(lowerWorkload, identity("alice", "ADHOC"), "10", t));
    }

    @Test
    void dataSourcesMatchTheCidAndAMissingCidNeverMatches()
    {
        LocalTime t = LocalTime.NOON;
        Rule r = rule(1, 1, "g", List.of(), List.of(), List.of(), List.of(), List.of("48", "49"), List.of());
        assertTrue(ResourceGroupMatcher.matchesRule(r, alice(), "48", t));
        assertFalse(ResourceGroupMatcher.matchesRule(r, alice(), "10", t));
        assertFalse(ResourceGroupMatcher.matchesRule(r, alice(), null, t));
    }

    @Test
    void dataRolesNeedAnyOverlap()
    {
        LocalTime t = LocalTime.NOON;
        assertTrue(ResourceGroupMatcher.matchesRule(
                rule(1, 1, "g", List.of(), List.of("r_admin", "r_sales"), List.of(), List.of(), List.of(), List.of()), alice(), "10", t));
        assertFalse(ResourceGroupMatcher.matchesRule(
                rule(1, 1, "g", List.of(), List.of("r_admin"), List.of(), List.of(), List.of(), List.of()), alice(), "10", t));
    }

    @Test
    void deptsMatchAnyWholeElementOfTheDeptPathNotAPrefix()
    {
        LocalTime t = LocalTime.NOON;
        // alice's path is D0 / D_DATA / D_BI: an ancestor department matches because it is an element of the path.
        assertTrue(ResourceGroupMatcher.matchesRule(
                rule(1, 1, "g", List.of(), List.of(), List.of("D_DATA"), List.of(), List.of(), List.of()), alice(), "10", t));
        assertFalse(ResourceGroupMatcher.matchesRule(
                rule(1, 1, "g", List.of(), List.of(), List.of("D_DAT"), List.of(), List.of(), List.of()), alice(), "10", t));
        assertFalse(ResourceGroupMatcher.matchesRule(
                rule(1, 1, "g", List.of(), List.of(), List.of("D_BI_SUB"), List.of(), List.of(), List.of()), alice(), "10", t));
    }

    // ------------------------------------------------------------------ time windows

    @Test
    void sameDayWindowIncludesBothEnds()
    {
        List<String> w = List.of("09:00-18:00");
        assertTrue(ResourceGroupMatcher.matchesAnyWindow(LocalTime.of(9, 0), w));
        assertTrue(ResourceGroupMatcher.matchesAnyWindow(LocalTime.of(12, 0), w));
        assertTrue(ResourceGroupMatcher.matchesAnyWindow(LocalTime.of(18, 0), w));
        assertFalse(ResourceGroupMatcher.matchesAnyWindow(LocalTime.of(8, 59, 59), w));
        assertFalse(ResourceGroupMatcher.matchesAnyWindow(LocalTime.of(18, 0, 1), w));
    }

    @Test
    void windowStartingAfterItsEndWrapsPastMidnight()
    {
        List<String> w = List.of("22:00-06:00");
        assertTrue(ResourceGroupMatcher.matchesAnyWindow(LocalTime.of(22, 0), w));
        assertTrue(ResourceGroupMatcher.matchesAnyWindow(LocalTime.of(23, 30), w));
        assertTrue(ResourceGroupMatcher.matchesAnyWindow(LocalTime.of(5, 59), w));
        assertTrue(ResourceGroupMatcher.matchesAnyWindow(LocalTime.of(6, 0), w));
        assertFalse(ResourceGroupMatcher.matchesAnyWindow(LocalTime.of(12, 0), w));
    }

    @Test
    void malformedWindowsAreSkipped()
    {
        assertTrue(ResourceGroupMatcher.matchesAnyWindow(LocalTime.of(12, 30), List.of("bad", "25:00-26:00", "9:00-10:00", "12:00-13:00")));
        assertFalse(ResourceGroupMatcher.matchesAnyWindow(LocalTime.of(12, 30), List.of("bad", "12:00")));
    }

    @Test
    void windowsAreReadInTheUsageDayOffset()
    {
        Rule morning = rule(1, 1, "rg_a", List.of(), List.of(), List.of(), List.of(), List.of(), List.of("09:00-10:00"));
        Map<String, ResourceGroup> gs = groups(group("rg_a", false), group("rg_default", true));
        Instant at = Instant.parse("2026-12-01T01:30:00Z"); // 09:30 at +08:00, 01:30 in UTC
        assertEquals("rg_a", ResourceGroupMatcher.match(List.of(morning), gs, List.of(), alice(), "10", at, CST).effective().name());
        assertEquals("rg_default", ResourceGroupMatcher.match(List.of(morning), gs, List.of(), alice(), "10", at, ZoneOffset.UTC).effective().name());
    }

    // ------------------------------------------------------------------ temporary raises

    private static final Instant LATER = NOON.plusSeconds(3600);

    @Test
    void wholeGroupRaiseReplacesGroupUsageLimits()
    {
        ResourceGroup base = group("rg_default", true);
        Applied a = ResourceGroupMatcher.applyOverrides(base,
                List.of(override(1, "rg_default", null, null, null, 7200L, null, 9000L, null, LATER)), null, NOON);
        assertEquals(7200L, a.effective().cpu1dSec());
        assertEquals(14400L, a.effective().cpu7dSec());
        assertEquals(9000L, a.effective().spark1dSec());
        // Per-account limits stay as they were.
        assertEquals(1200L, a.effective().accountCpu1dSec());
        assertEquals(1200L, a.effective().accountSpark1dSec());
        assertEquals(List.of(1L), a.overrideIds());
    }

    @Test
    void accountRaiseReplacesThatAccountsPerAccountLimitsOnly()
    {
        ResourceGroup base = group("rg_default", true);
        List<QuotaOverride> ovs = List.of(override(5, "rg_default", "alice", null, null, 9000L, 20000L, 600L, 700L, LATER));

        Applied forAlice = ResourceGroupMatcher.applyOverrides(base, ovs, "alice", NOON);
        assertEquals(9000L, forAlice.effective().accountCpu1dSec());
        assertEquals(20000L, forAlice.effective().accountCpu7dSec());
        assertEquals(600L, forAlice.effective().accountSpark1dSec());
        assertEquals(700L, forAlice.effective().accountSpark7dSec());
        assertEquals(3600L, forAlice.effective().cpu1dSec());
        assertEquals(List.of(5L), forAlice.overrideIds());

        assertEquals(base, ResourceGroupMatcher.applyOverrides(base, ovs, "bob", NOON).effective());
        assertEquals(base, ResourceGroupMatcher.applyOverrides(base, ovs, null, NOON).effective());
        assertTrue(ResourceGroupMatcher.applyOverrides(base, ovs, null, NOON).overrideIds().isEmpty());
    }

    @Test
    void concurrencyRaiseAppliesEvenWhenItIsForOneAccount()
    {
        // The gateway applies concurrency raises whatever the account.
        ResourceGroup base = group("rg_default", true);
        Applied a = ResourceGroupMatcher.applyOverrides(base,
                List.of(override(1, "rg_default", "alice", 30, 9, null, null, null, null, LATER)), "alice", NOON);
        assertEquals(30, a.effective().maxConcurrency());
        assertEquals(9, a.effective().maxConcurrencyPerAccount());
    }

    @Test
    void expiredRaisesAndOtherGroupsAreIgnored()
    {
        ResourceGroup base = group("rg_default", true);
        Applied a = ResourceGroupMatcher.applyOverrides(base, List.of(
                override(1, "rg_default", null, 99, null, null, null, null, null, NOON),
                override(2, "rg_vip", null, 98, null, null, null, null, null, LATER)), null, NOON);
        assertEquals(base, a.effective());
        assertTrue(a.overrideIds().isEmpty());
    }

    @Test
    void laterRaiseWinsAndNullValuesKeepTheCurrentOne()
    {
        ResourceGroup base = group("rg_default", true);
        // Given out of order on purpose: they are applied by id.
        Applied a = ResourceGroupMatcher.applyOverrides(base, List.of(
                override(2, "rg_default", null, null, null, 200L, null, null, null, LATER),
                override(1, "rg_default", null, 15, null, 100L, 500L, null, null, LATER)), null, NOON);
        assertEquals(200L, a.effective().cpu1dSec());
        assertEquals(500L, a.effective().cpu7dSec());
        assertEquals(15, a.effective().maxConcurrency());
        assertEquals(List.of(1L, 2L), a.overrideIds());
    }

    @Test
    void perQueryCapsAndRoutingAreNeverRaised()
    {
        ResourceGroup base = group("rg_default", true);
        ResourceGroup e = ResourceGroupMatcher.applyOverrides(base,
                List.of(override(1, "rg_default", null, 1, 1, 1L, 1L, 1L, 1L, LATER)), null, NOON).effective();
        assertEquals(base.trinoMaxRunTimeSec(), e.trinoMaxRunTimeSec());
        assertEquals(base.trinoMaxCpuTimeSec(), e.trinoMaxCpuTimeSec());
        assertEquals(base.trinoMaxScanBytes(), e.trinoMaxScanBytes());
        assertEquals(base.trinoMaxMemoryBytes(), e.trinoMaxMemoryBytes());
        assertEquals(base.sparkMaxRunTimeSec(), e.sparkMaxRunTimeSec());
        assertEquals(base.trinoGroup(), e.trinoGroup());
        assertEquals(base.sparkPool(), e.sparkPool());
        assertEquals(base.isDefault(), e.isDefault());
        assertSame(base.name(), e.name());
    }

    @Test
    void matchAppliesTheRaisesOfTheChosenGroupForTheCaller()
    {
        Map<String, ResourceGroup> gs = groups(group("rg_vip", false), group("rg_default", true));
        Rule vip = rule(1, 10, "rg_vip", List.of("vip_admin"), List.of(), List.of(), List.of(), List.of(), List.of());
        List<QuotaOverride> ovs = List.of(
                override(1, "rg_vip", "vip_admin", null, null, 50000L, null, null, null, LATER),
                override(2, "rg_default", null, null, null, 1L, null, null, null, LATER));
        Match m = match(List.of(vip), gs, ovs, identity("vip_admin", "ADHOC"), "10", NOON);
        assertEquals("rg_vip", m.effective().name());
        assertEquals(50000L, m.effective().accountCpu1dSec());
        assertEquals(List.of(1L), m.overridesApplied());
        assertEquals(group("rg_vip", false), m.base());
    }

    @Test
    void raisesNeverCreateAGroup()
    {
        Match m = match(List.of(), Map.of(), List.of(override(4, "default", null, 70, null, null, null, null, null, LATER)),
                alice(), "10", NOON);
        assertEquals(Reason.NONE, m.reason());
        assertNull(m.effective());
    }

    @Test
    void perEngineOverridesTargetIndividualEnginesWhileLegacyOverridesApplyToAll()
    {
        ResourceGroup base = new ResourceGroup("rg_bi", "bi", true, 20, 6,
                3600L, 14400L, 1200L, 4800L,
                3600L, 14400L, 1200L, 4800L,
                120, 60, 1L << 30, 1L << 29, 180, "adhoc", "pool-a",
                15, 5, 4, 2, 20, 6);

        // Per-engine override touches only Trino and Spark; DB remains at base.
        QuotaOverride perEngine = new QuotaOverride(1, "rg_bi", null, null, null,
                null, null, null, null, LATER,
                30, 10, 8, 3, null, null);
        ResourceGroup e1 = ResourceGroupMatcher.applyOverrides(base, List.of(perEngine), null, NOON).effective();
        assertEquals(30, e1.effectiveTrinoMaxConcurrency());
        assertEquals(10, e1.effectiveTrinoMaxConcurrencyPerAccount());
        assertEquals(8, e1.effectiveSparkMaxConcurrency());
        assertEquals(3, e1.effectiveSparkMaxConcurrencyPerAccount());
        assertEquals(20, e1.effectiveDbMaxConcurrency());
        assertEquals(6, e1.effectiveDbMaxConcurrencyPerAccount());

        // Legacy maxConcurrency override applies to every engine where the per-engine override is null.
        QuotaOverride legacy = new QuotaOverride(2, "rg_bi", null, 25, 9,
                null, null, null, null, LATER,
                null, null, 6, null, null, null);
        ResourceGroup e2 = ResourceGroupMatcher.applyOverrides(base, List.of(legacy), null, NOON).effective();
        assertEquals(25, e2.effectiveTrinoMaxConcurrency());
        assertEquals(9, e2.effectiveTrinoMaxConcurrencyPerAccount());
        assertEquals(6, e2.effectiveSparkMaxConcurrency(), "explicit per-engine override beats legacy in same record");
        assertEquals(9, e2.effectiveSparkMaxConcurrencyPerAccount());
        assertEquals(25, e2.effectiveDbMaxConcurrency());
        assertEquals(9, e2.effectiveDbMaxConcurrencyPerAccount());

        // Ordering: later override by id wins per engine; explicit 0 means unlimited.
        QuotaOverride laterDb = new QuotaOverride(3, "rg_bi", null, null, null,
                null, null, null, null, LATER,
                null, null, null, null, 0, 4);
        ResourceGroup e3 = ResourceGroupMatcher.applyOverrides(base, List.of(laterDb, legacy), null, NOON).effective();
        assertEquals(25, e3.effectiveTrinoMaxConcurrency());
        assertEquals(6, e3.effectiveSparkMaxConcurrency());
        assertEquals(0, e3.effectiveDbMaxConcurrency());
        assertEquals(4, e3.effectiveDbMaxConcurrencyPerAccount());
    }
}
