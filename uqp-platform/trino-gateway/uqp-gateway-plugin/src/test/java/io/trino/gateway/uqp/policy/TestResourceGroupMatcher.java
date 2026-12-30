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

import io.trino.gateway.uqp.config.UqpModels.AccountType;
import io.trino.gateway.uqp.config.UqpModels.AnalyticSnapshot;
import io.trino.gateway.uqp.config.UqpModels.EnterpriseIdentity;
import io.trino.gateway.uqp.config.UqpModels.QueryCeiling;
import io.trino.gateway.uqp.config.UqpModels.QuotaOverrideMeta;
import io.trino.gateway.uqp.config.UqpModels.ResourceGroupMeta;
import io.trino.gateway.uqp.config.UqpModels.RgRuleMeta;
import io.trino.gateway.uqp.policy.ResourceGroupMatcher.MatchedResourceGroup;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static io.trino.gateway.uqp.config.UqpModels.TenantMeta.PUBLIC;
import static org.assertj.core.api.Assertions.assertThat;

class TestResourceGroupMatcher
{
    private static final ZoneOffset CST = ZoneOffset.ofHours(8);
    // 23:30 in +08:00
    private static final Instant NIGHT = Instant.parse("2026-12-01T15:30:00Z");
    // 10:00 in +08:00
    private static final Instant MORNING = Instant.parse("2026-12-02T02:00:00Z");

    private static final EnterpriseIdentity ALICE = new EnterpriseIdentity("alice", AccountType.PERSON, "E1", List.of("D0", "D1", "D12"), null, null, "ADHOC", Set.of("r_analyst"), Map.of());

    @Test
    void firstMatchingRuleInPriorityOrderWins()
    {
        List<RgRuleMeta> rules = List.of(
                rule(1, "rg_vip", List.of("vip_admin"), List.of(), List.of(), List.of(), List.of()),
                rule(2, "rg_dept", List.of(), List.of(), List.of("D1"), List.of(), List.of()),
                rule(3, "rg_role", List.of(), List.of("r_analyst"), List.of(), List.of(), List.of()));
        assertThat(match(snapshot(rules, List.of()), ALICE, MORNING).map(m -> m.effectiveRg().name())).hasValue("rg_dept");
        assertThat(match(snapshot(rules, List.of()), ALICE, MORNING).map(MatchedResourceGroup::matchedRuleId)).hasValue(2L);
    }

    @Test
    void timeWindowsIncludingOvernight()
    {
        List<RgRuleMeta> rules = List.of(rule(1, "rg_night", List.of(), List.of(), List.of(), List.of("ADHOC"), List.of("22:00-06:00")));
        assertThat(match(snapshot(rules, List.of()), ALICE, NIGHT).map(m -> m.effectiveRg().name())).hasValue("rg_night");
        assertThat(match(snapshot(rules, List.of()), ALICE, MORNING).map(m -> m.effectiveRg().name())).hasValue("rg_default");
    }

    @Test
    void withoutADefaultGroupNothingMatchesInsteadOfRunningUnlimited()
    {
        AnalyticSnapshot noDefault = snapshot(List.of(), List.of(), Map.of("rg_vip", group("rg_vip", PUBLIC, false)));
        assertThat(match(noDefault, ALICE, MORNING)).isEmpty();
        AnalyticSnapshot twoDefaults = snapshot(List.of(), List.of(), Map.of("rg_b", group("rg_b", PUBLIC, true), "rg_a", group("rg_a", PUBLIC, true)));
        assertThat(match(twoDefaults, ALICE, MORNING).map(m -> m.effectiveRg().name())).hasValue("rg_a");
    }

    @Test
    void onlyTheTenantsOwnRulesAndDefaultGroupApply()
    {
        // LLD 3.1 / 11.2: a rule belongs to the tenant of its group; another tenant's rule or default never matches
        Map<String, ResourceGroupMeta> groups = Map.of(
                "rg_default", group("rg_default", PUBLIC, true),
                "bi_default", group("bi_default", "bi", true),
                "bi_etl", group("bi_etl", "bi", false),
                "ops_vip", group("ops_vip", "ops", false));
        List<RgRuleMeta> rules = List.of(
                rule(1, "ops_vip", List.of("alice"), List.of(), List.of(), List.of(), List.of()),
                rule(2, "bi_etl", List.of(), List.of(), List.of(), List.of("ETL"), List.of()));
        AnalyticSnapshot snapshot = snapshot(rules, List.of(), groups);

        // alice is named by ops' rule, but she belongs to bi: bi's own rules, then bi's default
        assertThat(ResourceGroupMatcher.match(snapshot, ALICE, "10", "bi", MORNING, CST).map(m -> m.effectiveRg().name())).hasValue("bi_default");
        EnterpriseIdentity etl = new EnterpriseIdentity("svc_etl", AccountType.SERVICE, null, List.of(), null, null, "ETL", Set.of(), Map.of());
        assertThat(ResourceGroupMatcher.match(snapshot, etl, "10", "bi", MORNING, CST).map(m -> m.effectiveRg().name())).hasValue("bi_etl");
        // The same ETL account in the public tenant does not reach bi's group
        assertThat(ResourceGroupMatcher.match(snapshot, etl, "10", PUBLIC, MORNING, CST).map(m -> m.effectiveRg().name())).hasValue("rg_default");
        assertThat(ResourceGroupMatcher.match(snapshot, ALICE, "10", "ops", MORNING, CST).map(m -> m.effectiveRg().name())).hasValue("ops_vip");
        // ops has no default group, so an ops member no rule names gets nothing (the submission is refused)
        assertThat(ResourceGroupMatcher.match(snapshot, etl, "10", "ops", MORNING, CST)).isEmpty();
        // A tenant nobody configured has no groups at all
        assertThat(ResourceGroupMatcher.match(snapshot, ALICE, "10", "unknown", MORNING, CST)).isEmpty();
    }

    @Test
    void accountOverridesApplyOnlyToThatAccountAndUntilTheyExpire()
    {
        List<QuotaOverrideMeta> overrides = List.of(
                new QuotaOverrideMeta("rg_default", "alice", null, 9, 7_200_000L, null, null, null, MORNING.plusSeconds(600)),
                new QuotaOverrideMeta("rg_default", "bob", null, 1, null, null, null, null, MORNING.plusSeconds(600)),
                new QuotaOverrideMeta("rg_default", null, 99, null, null, null, null, null, MORNING.minusSeconds(1)));
        ResourceGroupMeta rg = match(snapshot(List.of(), overrides), ALICE, MORNING).orElseThrow().effectiveRg();
        assertThat(rg.maxConcurrencyPerAccount()).isEqualTo(9);
        assertThat(rg.accountCpu1dMs()).isEqualTo(7_200_000L);
        assertThat(rg.cpu1dMs()).isEqualTo(3_600_000L);
        assertThat(rg.maxConcurrency()).isEqualTo(10);
        // An override keeps the group's tenant
        assertThat(rg.tenant()).isEqualTo(PUBLIC);
    }

    @Test
    void perEngineOverridesApplySelectivelyAndLegacyOverridesFallbackToAllEngines()
    {
        ResourceGroupMeta base = new ResourceGroupMeta(
                "rg_default",
                PUBLIC,
                true,
                10,
                3,
                3_600_000L,
                null,
                1_200_000L,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                "adhoc",
                "pool-a",
                20,
                5,
                6,
                2,
                null,
                null);
        assertThat(base.maxConcurrencyFor("trino")).isEqualTo(20);
        assertThat(base.maxConcurrencyFor("spark")).isEqualTo(6);
        assertThat(base.maxConcurrencyFor("db")).isEqualTo(10);
        assertThat(base.maxConcurrencyPerAccountFor("trino")).isEqualTo(5);
        assertThat(base.maxConcurrencyPerAccountFor("spark")).isEqualTo(2);
        assertThat(base.maxConcurrencyPerAccountFor("db")).isEqualTo(3);

        // Engine-specific override updates only the targeted engine(s) and preserves unset per-engine values
        List<QuotaOverrideMeta> engineOnly = List.of(
                new QuotaOverrideMeta("rg_default", null, null, null, null, null, null, null, MORNING.plusSeconds(600),
                        30, null, null, 4, 15, 7));
        ResourceGroupMeta afterEngineOnly = match(snapshot(List.of(), engineOnly, Map.of("rg_default", base)), ALICE, MORNING).orElseThrow().effectiveRg();
        assertThat(afterEngineOnly.maxConcurrency()).isEqualTo(10);
        assertThat(afterEngineOnly.maxConcurrencyPerAccount()).isEqualTo(3);
        assertThat(afterEngineOnly.maxConcurrencyFor("trino")).isEqualTo(30);
        assertThat(afterEngineOnly.maxConcurrencyPerAccountFor("trino")).isEqualTo(5);
        assertThat(afterEngineOnly.maxConcurrencyFor("spark")).isEqualTo(6);
        assertThat(afterEngineOnly.maxConcurrencyPerAccountFor("spark")).isEqualTo(4);
        assertThat(afterEngineOnly.maxConcurrencyFor("db")).isEqualTo(15);
        assertThat(afterEngineOnly.maxConcurrencyPerAccountFor("db")).isEqualTo(7);

        // Legacy override without per-engine values applies to maxConcurrency and every engine
        List<QuotaOverrideMeta> legacyOnly = List.of(
                new QuotaOverrideMeta("rg_default", "alice", 50, 12, null, null, null, null, MORNING.plusSeconds(600)));
        ResourceGroupMeta afterLegacy = match(snapshot(List.of(), legacyOnly, Map.of("rg_default", base)), ALICE, MORNING).orElseThrow().effectiveRg();
        assertThat(afterLegacy.maxConcurrency()).isEqualTo(50);
        assertThat(afterLegacy.maxConcurrencyFor("trino")).isEqualTo(50);
        assertThat(afterLegacy.maxConcurrencyFor("spark")).isEqualTo(50);
        assertThat(afterLegacy.maxConcurrencyFor("db")).isEqualTo(50);
        assertThat(afterLegacy.maxConcurrencyPerAccount()).isEqualTo(12);
        assertThat(afterLegacy.maxConcurrencyPerAccountFor("trino")).isEqualTo(12);
        assertThat(afterLegacy.maxConcurrencyPerAccountFor("spark")).isEqualTo(12);
        assertThat(afterLegacy.maxConcurrencyPerAccountFor("db")).isEqualTo(12);

        // Combined override: engine-specific value wins for that engine, legacy applies to the others
        List<QuotaOverrideMeta> combined = List.of(
                new QuotaOverrideMeta("rg_default", null, 40, 8, null, null, null, null, MORNING.plusSeconds(600),
                        null, null, 9, null, null, null));
        ResourceGroupMeta afterCombined = match(snapshot(List.of(), combined, Map.of("rg_default", base)), ALICE, MORNING).orElseThrow().effectiveRg();
        assertThat(afterCombined.maxConcurrencyFor("trino")).isEqualTo(40);
        assertThat(afterCombined.maxConcurrencyFor("spark")).isEqualTo(9);
        assertThat(afterCombined.maxConcurrencyFor("db")).isEqualTo(40);
        assertThat(afterCombined.maxConcurrencyPerAccountFor("trino")).isEqualTo(8);
        assertThat(afterCombined.maxConcurrencyPerAccountFor("spark")).isEqualTo(8);
        assertThat(afterCombined.maxConcurrencyPerAccountFor("db")).isEqualTo(8);

        // A later group-wide override must not clobber an earlier account-specific override
        List<QuotaOverrideMeta> accountThenGroup = List.of(
                new QuotaOverrideMeta("rg_default", "alice", null, 11, null, null, null, null, MORNING.plusSeconds(600)),
                new QuotaOverrideMeta("rg_default", null, null, 2, null, null, null, null, MORNING.plusSeconds(600)));
        ResourceGroupMeta ordered = match(snapshot(List.of(), accountThenGroup, Map.of("rg_default", base)), ALICE, MORNING).orElseThrow().effectiveRg();
        assertThat(ordered.maxConcurrencyPerAccount()).isEqualTo(11);
    }

    private static Optional<MatchedResourceGroup> match(AnalyticSnapshot snapshot, EnterpriseIdentity identity, Instant now)
    {
        return ResourceGroupMatcher.match(snapshot, identity, "10", PUBLIC, now, CST);
    }

    private static RgRuleMeta rule(long id, String rg, List<String> accounts, List<String> roles, List<String> depts, List<String> workloads, List<String> windows)
    {
        return new RgRuleMeta(id, (int) id, rg, accounts, roles, depts, workloads, List.of(), windows);
    }

    private static ResourceGroupMeta group(String name, String tenant, boolean isDefault)
    {
        return new ResourceGroupMeta(
                name,
                tenant,
                isDefault,
                10,
                3,
                3_600_000L,
                null,
                1_200_000L,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                "adhoc",
                null);
    }

    private static AnalyticSnapshot snapshot(List<RgRuleMeta> rules, List<QuotaOverrideMeta> overrides)
    {
        return snapshot(rules, overrides, Map.of(
                "rg_default", group("rg_default", PUBLIC, true),
                "rg_vip", group("rg_vip", PUBLIC, false),
                "rg_dept", group("rg_dept", PUBLIC, false),
                "rg_role", group("rg_role", PUBLIC, false),
                "rg_night", group("rg_night", PUBLIC, false)));
    }

    private static AnalyticSnapshot snapshot(List<RgRuleMeta> rules, List<QuotaOverrideMeta> overrides, Map<String, ResourceGroupMeta> groups)
    {
        return new AnalyticSnapshot(
                Map.of(),
                Map.of(),
                Map.of(),
                Map.of(),
                Map.of(),
                Map.of(),
                Set.of(),
                Map.of(),
                Map.of(),
                groups,
                rules,
                overrides,
                Map.of(),
                Map.of(),
                List.of(),
                List.of(),
                Map.of(),
                Map.of(),
                QueryCeiling.NONE);
    }
}
