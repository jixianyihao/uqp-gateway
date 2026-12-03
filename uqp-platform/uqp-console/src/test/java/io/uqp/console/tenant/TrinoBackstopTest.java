package io.uqp.console.tenant;

import io.uqp.console.http.ApiException;
import io.uqp.console.http.Json;
import io.uqp.console.tenant.TrinoBackstop.Cluster;
import io.uqp.console.tenant.TrinoBackstop.ExistingGroup;
import io.uqp.console.tenant.TrinoBackstop.Group;
import io.uqp.console.tenant.TrinoBackstop.Numbers;
import io.uqp.console.tenant.TrinoBackstop.Part;
import io.uqp.console.tenant.TrinoBackstop.Selector;
import io.uqp.console.tenant.TrinoBackstop.Tree;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** LLD 8.3: the fixed whole-cluster tree per Trino environment (global → analytic/serving/other) and Trino 484's rules. */
class TrinoBackstopTest
{
    /** The local cluster: about 700 MB for queries, the numbers the deployment seeds. */
    static Cluster local()
    {
        return new Cluster("trino-local-1", "uqp_local_trino", TrinoBackstop.suggested(700));
    }

    @Test
    void theTreeIsGlobalWithAnalyticServingAndOther()
    {
        Tree tree = TrinoBackstop.tree(local());
        assertEquals("uqp_local_trino", tree.environment());
        assertEquals(List.of("global", "analytic", "serving", "other"), tree.groups().stream().map(Group::name).toList());
        Group root = tree.groups().getFirst();
        assertNull(root.parent());
        assertEquals("weighted", root.schedulingPolicy(), "its parts carry weights");
        assertNull(root.schedulingWeight());
        assertEquals("560MB", root.softMemoryLimit(), "memory is an absolute size, which Trino applies to a group in use");
        for (Group part : tree.groups().subList(1, 4)) {
            assertEquals("global", part.parent());
            assertEquals("fair", part.schedulingPolicy(), "the policy is always written");
            assertTrue(part.schedulingWeight() > 0);
            assertTrue(part.softMemoryLimit().endsWith("MB"));
        }
        Map<String, List<String>> tags = new HashMap<>();
        tree.selectors().forEach(s -> tags.computeIfAbsent(s.group(), _ -> new ArrayList<>()).add(s.clientTags()));
        assertEquals(List.of("[\"uqp.wl=ETL\"]", "[\"uqp.wl=AGENT\"]", "[\"uqp.wl=ADHOC\"]"), tags.get("analytic"),
                "jobs, agents and people share the analytic part; tenants split their load with resource groups instead");
        assertEquals(List.of("[\"uqp.wl=SERVING\"]"), tags.get("serving"));
        assertEquals(java.util.Collections.singletonList(null), tags.get("other"), "other takes every query the others do not");
        assertFalse(tags.containsKey("global"), "no query lands on the root itself");
        long otherPriority = tree.selectors().stream().filter(s -> s.group().equals("other")).findFirst().orElseThrow().priority();
        assertTrue(tree.selectors().stream().filter(s -> !s.group().equals("other")).allMatch(s -> s.priority() > otherPriority),
                "the catch-all is tried last");
        assertTrue(TrinoBackstop.problems(tree).isEmpty(), TrinoBackstop.problems(tree).toString());
    }

    @Test
    void suggestedNumbersFollowTheClusterMemoryAndMatchTheLocalSeed()
    {
        Map<Part, Numbers> s = TrinoBackstop.suggested(700);
        assertEquals(new Numbers(16, 100, 560, null), s.get(Part.GLOBAL));
        assertEquals(new Numbers(12, 60, 420, 3), s.get(Part.ANALYTIC));
        assertEquals(new Numbers(6, 20, 210, 2), s.get(Part.SERVING));
        assertEquals(new Numbers(2, 10, 70, 1), s.get(Part.OTHER));
        assertEquals(1, TrinoBackstop.suggested(1).get(Part.OTHER).memoryMb(), "never 0 MB");
    }

    @Test
    void theSeededTreeIsReadBackAsNumbersSoTheConsoleCanTakeItOver()
    {
        List<ExistingGroup> seeded = List.of(
                new ExistingGroup(1, "global", null, "560MB", 100, 16, null),
                new ExistingGroup(2, "analytic", 1L, "420MB", 60, 12, 3),
                new ExistingGroup(3, "serving", 1L, "210MB", 20, 6, 2),
                new ExistingGroup(4, "other", 1L, "70MB", 10, 2, 1));
        assertEquals(Optional.of(TrinoBackstop.suggested(700)), TrinoBackstop.numbersOf(seeded));
        assertEquals(Optional.of(512), TrinoBackstop.numbersOf(List.of(
                new ExistingGroup(1, "global", null, "0.5GB", 100, 16, null),
                new ExistingGroup(2, "analytic", 1L, "420MB", 60, 12, 3),
                new ExistingGroup(3, "serving", 1L, "210MB", 20, 6, 2),
                new ExistingGroup(4, "other", 1L, "70MB", 10, 2, 1))).map(m -> m.get(Part.GLOBAL).memoryMb()));

        List<ExistingGroup> percent = new ArrayList<>(seeded);
        percent.set(0, new ExistingGroup(1, "global", null, "80%", 100, 16, null));
        assertEquals(Optional.empty(), TrinoBackstop.numbersOf(percent), "a percentage cannot be taken over as an absolute size");
        List<ExistingGroup> oldShape = new ArrayList<>(seeded);
        oldShape.set(1, new ExistingGroup(2, "etl", 1L, "420MB", 60, 12, 3));
        assertEquals(Optional.empty(), TrinoBackstop.numbersOf(oldShape), "another shape is not taken over");
        assertEquals(Optional.empty(), TrinoBackstop.numbersOf(List.of()));
    }

    // ---------------------------------------------------------------- Trino's rules

    private static Tree with(Group... changed)
    {
        List<Group> groups = new ArrayList<>(TrinoBackstop.tree(local()).groups());
        for (Group g : changed) {
            groups.replaceAll(x -> x.name().equals(g.name()) && java.util.Objects.equals(x.parent(), g.parent()) ? g : x);
        }
        return new Tree("uqp_local_trino", groups, TrinoBackstop.tree(local()).selectors());
    }

    private static String one(Tree tree)
    {
        List<String> problems = TrinoBackstop.problems(tree);
        assertEquals(1, problems.size(), problems.toString());
        return problems.getFirst();
    }

    @Test
    void memoryMustBeASizeOrAPercentageTrinoCanRead()
    {
        for (String ok : new String[] {"120GB", "1.5TB", "512MB", "0B", "100%", "35.5%", " 10 GB ", "1EB"}) {
            assertTrue(TrinoBackstop.validMemory(ok), ok);
        }
        for (String bad : new String[] {"120gb", "120G", "120 GiB", "101%", "1000%", "-1GB", "GB", "", "10GB10", "9999999999PB", "99999999999999999999MB"}) {
            assertFalse(TrinoBackstop.validMemory(bad), bad);
        }
        assertTrue(one(with(new Group("analytic", "global", "60gb", 40, 6, "fair", 3))).contains("内存"));
    }

    @Test
    void anAbsoluteSizeIsTakenOverInWholeMbAsTrinoReadsIt()
    {
        assertEquals(OptionalInt.of(560), TrinoBackstop.memoryMb("560MB"));
        assertEquals(OptionalInt.of(512), TrinoBackstop.memoryMb("0.5GB"));
        assertEquals(OptionalInt.of(2048), TrinoBackstop.memoryMb(" 2 GB "));
        assertEquals(OptionalInt.of(1), TrinoBackstop.memoryMb("1024kB"), "any unit Trino reads");
        assertEquals(OptionalInt.of(TrinoBackstop.MAX_MEMORY_MB), TrinoBackstop.memoryMb("1PB"));
        for (String none : new String[] {"80%", "1.5MB", "512kB", "0MB", "2PB", "560mb", "560", "9999999999PB"}) {
            assertEquals(OptionalInt.empty(), TrinoBackstop.memoryMb(none), none);
        }
        assertEquals(OptionalInt.empty(), TrinoBackstop.memoryMb(null));
    }

    @Test
    void negativeLimitsAndUnknownPoliciesAreRefused()
    {
        assertTrue(one(with(new Group("analytic", "global", "1GB", -1, 6, "fair", 3))).contains("排队"));
        assertTrue(one(with(new Group("analytic", "global", "1GB", 1, -1, "fair", 3))).contains("并发"));
        assertTrue(one(with(new Group("analytic", "global", "1GB", 1, 1, "round_robin", 3))).contains("分配方式"));
        assertTrue(TrinoBackstop.problems(with(new Group("analytic", "global", "1GB", 1, 1, "QUERY_PRIORITY", null),
                new Group("global", null, "1GB", 1, 1, "fair", null),
                new Group("serving", "global", "1GB", 1, 1, "fair", null),
                new Group("other", "global", "1GB", 1, 1, "fair", null))).isEmpty(), "policies are case-insensitive");
        assertTrue(one(with(new Group("analytic", "global", "1GB", 1, 1, "fair", 0))).contains("权重"));
    }

    @Test
    void weightsFollowTheParentsPolicy()
    {
        // weighted: all parts or none of them carry a weight
        assertTrue(one(with(new Group("analytic", "global", "1GB", 1, 1, "fair", null))).contains("要么都设权重"));
        // fair: no part may carry one
        assertTrue(one(with(new Group("global", null, "1GB", 1, 16, "fair", null))).contains("必须按权重分配"));
    }

    @Test
    void namesAndStructureAreChecked()
    {
        Tree tree = TrinoBackstop.tree(local());
        List<Group> groups = new ArrayList<>(tree.groups());
        groups.add(new Group("analytic", "global", "1GB", 1, 1, "fair", 1));
        assertTrue(one(new Tree(tree.environment(), groups, tree.selectors())).contains("重复"));

        assertTrue(TrinoBackstop.problems(new Tree(tree.environment(), List.of(), List.of())).stream().anyMatch(p -> p.contains("没有根组")));
        assertTrue(TrinoBackstop.problems(new Tree(tree.environment(), tree.groups(), List.of())).stream().anyMatch(p -> p.contains("没有选择器")));
        List<Selector> selectors = new ArrayList<>(tree.selectors());
        selectors.add(new Selector("nowhere", 5, null));
        assertTrue(one(new Tree(tree.environment(), tree.groups(), selectors)).contains("nowhere"));
        List<Selector> badTags = new ArrayList<>(tree.selectors());
        badTags.add(new Selector("analytic", 5, "{\"uqp.wl\":\"ETL\"}"));
        assertTrue(one(new Tree(tree.environment(), tree.groups(), badTags)).contains("标签"));

        assertTrue(TrinoBackstop.problems(with(new Group("analytic", "global", "1GB", 1, 1, "fair", 3))).isEmpty());
        assertTrue(one(new Tree("Uqp-Local", tree.groups(), tree.selectors())).contains("environment"));
    }

    // ---------------------------------------------------------------- API input

    private static Map<Part, Numbers> parse(String json)
    {
        return TrinoBackstop.parseParts(Json.tryParse(json));
    }

    private static String allParts(String global, String part)
    {
        StringBuilder sb = new StringBuilder("{\"global\":").append(global);
        for (String p : new String[] {"analytic", "serving", "other"}) {
            sb.append(",\"").append(p).append("\":").append(part);
        }
        return sb.append('}').toString();
    }

    @Test
    void everyPartMustBeFilledWithWholeNumbers()
    {
        Map<Part, Numbers> ok = parse(allParts("{\"maxConcurrency\":16,\"maxQueued\":100,\"memoryMb\":560}",
                "{\"maxConcurrency\":0,\"maxQueued\":0,\"memoryMb\":1,\"weight\":1}"));
        assertEquals(new Numbers(16, 100, 560, null), ok.get(Part.GLOBAL));
        assertEquals(new Numbers(0, 0, 1, 1), ok.get(Part.OTHER), "a part may be closed (0)");

        ApiException rootZero = assertThrows(ApiException.class, () -> parse(allParts("{\"maxConcurrency\":0,\"maxQueued\":100,\"memoryMb\":560}",
                "{\"maxConcurrency\":1,\"maxQueued\":1,\"memoryMb\":1,\"weight\":1}")));
        assertEquals("parts.global.maxConcurrency", rootZero.field(), "the whole cluster takes at least one query");
        ApiException noWeight = assertThrows(ApiException.class, () -> parse(allParts("{\"maxConcurrency\":16,\"maxQueued\":100,\"memoryMb\":560}",
                "{\"maxConcurrency\":1,\"maxQueued\":1,\"memoryMb\":1}")));
        assertEquals("parts.analytic.weight", noWeight.field());
        ApiException noMemory = assertThrows(ApiException.class, () -> parse(allParts("{\"maxConcurrency\":16,\"maxQueued\":100,\"memoryMb\":0}",
                "{\"maxConcurrency\":1,\"maxQueued\":1,\"memoryMb\":1,\"weight\":1}")));
        assertEquals("parts.global.memoryMb", noMemory.field());
        assertEquals("parts.serving", assertThrows(ApiException.class, () -> parse("{\"global\":{\"maxConcurrency\":1,\"maxQueued\":1,\"memoryMb\":1},"
                + "\"analytic\":{\"maxConcurrency\":1,\"maxQueued\":1,\"memoryMb\":1,\"weight\":1}}")).field());
        assertEquals("parts.etl", assertThrows(ApiException.class, () -> parse("{\"etl\":{}}")).field(), "the old five-part names are gone");
        assertEquals("parts", assertThrows(ApiException.class, () -> TrinoBackstop.parseParts(null)).field());
    }

    @Test
    void environmentIsTrinosNodeEnvironment()
    {
        assertEquals("uqp_local_trino", TrinoBackstop.parseEnvironment("uqp_local_trino"));
        assertEquals("1prod", TrinoBackstop.parseEnvironment("1prod"));
        for (String bad : new String[] {"_x", "Prod", "prod-1", "prod.1", "prod 1"}) {
            assertEquals("environment", assertThrows(ApiException.class, () -> TrinoBackstop.parseEnvironment(bad), bad).field());
        }
    }

    @Test
    void partsJsonLeavesTheRootWithoutWeight()
    {
        Map<String, Object> json = TrinoBackstop.partsJson(TrinoBackstop.suggested(100));
        assertEquals(List.of("global", "analytic", "serving", "other"), List.copyOf(json.keySet()));
        assertFalse(((Map<?, ?>) json.get("global")).containsKey("weight"));
        assertTrue(((Map<?, ?>) json.get("analytic")).containsKey("weight"));
        assertEquals(4, TrinoBackstop.partList().size());
    }
}
