package io.uqp.console.tenant;

import io.uqp.console.tenant.TrinoBackstopWriter.CurrentGroup;
import io.uqp.console.tenant.TrinoBackstopWriter.CurrentSelector;
import io.uqp.console.tenant.TrinoBackstopWriter.Plan;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** LLD 8.3: rows are updated in place by (environment, parent, name); the rest of the environment is removed. */
class TrinoBackstopPlanTest
{
    private static final TrinoBackstop.Tree TREE = TrinoBackstop.tree(TrinoBackstopTest.local());

    /** The tree uqp-mysql-setup (infra/08-mysql-setup.yaml) seeds for the local cluster. */
    private static List<CurrentGroup> seededGroups()
    {
        return new ArrayList<>(List.of(
                new CurrentGroup(1, "global", null, "560MB", 100, null, 16, "weighted", null, null, null, null, null),
                new CurrentGroup(2, "analytic", 1L, "420MB", 60, null, 12, "fair", 3, null, null, null, null),
                new CurrentGroup(3, "serving", 1L, "210MB", 20, null, 6, "fair", 2, null, null, null, null),
                new CurrentGroup(4, "other", 1L, "70MB", 10, null, 2, "fair", 1, null, null, null, null)));
    }

    private static List<CurrentSelector> seededSelectors()
    {
        return new ArrayList<>(List.of(
                new CurrentSelector(11, 2, 50, "[\"uqp.wl=ETL\"]", Map.of()),
                new CurrentSelector(12, 2, 40, "[\"uqp.wl=AGENT\"]", Map.of()),
                new CurrentSelector(13, 2, 30, "[\"uqp.wl=ADHOC\"]", Map.of()),
                new CurrentSelector(14, 3, 20, "[\"uqp.wl=SERVING\"]", Map.of()),
                new CurrentSelector(15, 4, 1, null, Map.of())));
    }

    @Test
    void theSeededTreeIsAlreadyInSync()
    {
        Plan plan = TrinoBackstopWriter.plan(seededGroups(), seededSelectors(), TREE);
        assertEquals(Map.of("global", 1L, "analytic", 2L, "serving", 3L, "other", 4L), plan.kept());
        assertTrue(plan.isEmpty(), "the console's numbers for 700 MB are exactly the seed: nothing to write");
    }

    @Test
    void changedNumbersAreUpdatedInPlace()
    {
        TrinoBackstop.Tree bigger = TrinoBackstop.tree(new TrinoBackstop.Cluster("trino-local-1", "uqp_local_trino", TrinoBackstop.suggested(1400)));
        Plan plan = TrinoBackstopWriter.plan(seededGroups(), seededSelectors(), bigger);
        assertEquals(4, plan.groupUpdates().size(), "every group's memory changed, ids kept");
        assertEquals(List.of(1L, 2L, 3L, 4L), plan.groupUpdates().stream().map(TrinoBackstopWriter.GroupWrite::id).sorted().toList());
        assertTrue(plan.groupInserts().isEmpty());
        assertTrue(plan.groupDeletes().isEmpty());
        assertTrue(plan.selectorUpdates().isEmpty(), "same tags and priorities: selectors untouched");
        assertTrue(plan.selectorInserts().isEmpty());
        assertTrue(plan.selectorDeletes().isEmpty());
    }

    @Test
    void handWrittenSpacingInTagsIsNotAChange()
    {
        List<CurrentSelector> spaced = seededSelectors();
        spaced.set(0, new CurrentSelector(11, 2, 50, "[ \"uqp.wl=ETL\" ]", Map.of()));
        assertTrue(TrinoBackstopWriter.plan(seededGroups(), spaced, TREE).isEmpty());
        assertTrue(TrinoBackstopWriter.sameTags(null, null));
        assertTrue(!TrinoBackstopWriter.sameTags("[\"a\"]", null));
    }

    @Test
    void theAnalyticPartsThreeSelectorsAreMatchedByTagsNotOrder()
    {
        List<CurrentSelector> shuffled = new ArrayList<>(List.of(
                new CurrentSelector(11, 2, 30, "[\"uqp.wl=ADHOC\"]", Map.of()),
                new CurrentSelector(12, 2, 50, "[\"uqp.wl=ETL\"]", Map.of()),
                new CurrentSelector(13, 2, 40, "[\"uqp.wl=AGENT\"]", Map.of()),
                new CurrentSelector(14, 3, 20, "[\"uqp.wl=SERVING\"]", Map.of()),
                new CurrentSelector(15, 4, 1, null, Map.of())));
        assertTrue(TrinoBackstopWriter.plan(seededGroups(), shuffled, TREE).isEmpty());
    }

    @Test
    void oldFivePartTreeIsTurnedIntoTheThreeParts()
    {
        List<CurrentGroup> old = new ArrayList<>(List.of(
                new CurrentGroup(1, "global", null, "80%", 100, null, 16, "weighted", null, null, null, null, null),
                new CurrentGroup(2, "etl", 1L, "60%", 40, null, 6, null, 3, null, null, null, null),
                new CurrentGroup(3, "agent", 1L, "40%", 40, null, 4, null, 2, null, null, null, null),
                new CurrentGroup(4, "adhoc", 1L, "50%", 40, null, 6, null, 3, null, null, null, null),
                new CurrentGroup(5, "serving", 1L, "30%", 20, null, 6, null, 2, null, null, null, null),
                new CurrentGroup(6, "other", 1L, "10%", 10, null, 2, null, 1, null, null, null, null)));
        List<CurrentSelector> selectors = List.of(
                new CurrentSelector(11, 2, 50, "[\"uqp.wl=ETL\"]", Map.of()),
                new CurrentSelector(12, 3, 40, "[\"uqp.wl=AGENT\"]", Map.of()),
                new CurrentSelector(13, 4, 30, "[\"uqp.wl=ADHOC\"]", Map.of()),
                new CurrentSelector(14, 5, 20, "[\"uqp.wl=SERVING\"]", Map.of()),
                new CurrentSelector(15, 6, 1, null, Map.of()));
        Plan plan = TrinoBackstopWriter.plan(old, selectors, TREE);
        assertEquals(Map.of("global", 1L, "serving", 5L, "other", 6L), plan.kept());
        assertEquals(List.of("analytic"), plan.groupInserts().stream().map(TrinoBackstop.Group::name).toList());
        assertEquals(List.of(2L, 3L, 4L), plan.groupDeletes(), "etl, agent and adhoc go");
        assertEquals(3, plan.selectorInserts().size(), "analytic's three selectors are new");
        assertEquals(List.of(11L, 12L, 13L), plan.selectorDeletes());
    }

    @Test
    void duplicatesAndForeignRowsAreRemovedChildrenFirst()
    {
        List<CurrentGroup> groups = seededGroups();
        groups.add(new CurrentGroup(7, "analytic", 1L, "1GB", 1, null, 1, "fair", 1, null, null, null, null));  // duplicate part
        groups.add(new CurrentGroup(8, "vip", 1L, "1GB", 1, null, 1, "fair", 1, null, null, null, null));       // not in the tree
        groups.add(new CurrentGroup(9, "deep", 8L, "1GB", 1, null, 1, "fair", null, null, null, null, null));   // under it
        groups.add(new CurrentGroup(10, "global", null, "1GB", 1, null, 1, "fair", null, null, null, null, null)); // second root
        List<CurrentSelector> selectors = seededSelectors();
        selectors.add(new CurrentSelector(16, 8, 99, "[\"vip\"]", Map.of()));
        selectors.add(new CurrentSelector(17, 2, 60, "[\"uqp.wl=ETL\"]", Map.of("user_regex", "bob")));  // a fourth selector of analytic
        selectors.add(new CurrentSelector(18, 1, 70, null, Map.of()));                                    // the root takes no query

        Plan plan = TrinoBackstopWriter.plan(groups, selectors, TREE);
        assertEquals(1L, plan.kept().get("global"), "the oldest root is kept");
        assertEquals(2L, plan.kept().get("analytic"), "the oldest analytic is kept");
        assertEquals(List.of(9L, 7L, 8L, 10L), plan.groupDeletes(), "deepest first, then by id");
        assertEquals(List.of(16L, 17L, 18L), plan.selectorDeletes());
        assertTrue(plan.groupUpdates().isEmpty());
        assertTrue(plan.groupInserts().isEmpty());
    }

    @Test
    void conditionsAddedByHandAreCleared()
    {
        List<CurrentSelector> selectors = seededSelectors();
        selectors.set(2, new CurrentSelector(13, 2, 30, "[\"uqp.wl=ADHOC\"]", Map.of("source_regex", "bi-.*")));
        Plan plan = TrinoBackstopWriter.plan(seededGroups(), selectors, TREE);
        assertEquals(1, plan.selectorUpdates().size());
        assertEquals(13L, plan.selectorUpdates().getFirst().id());
    }

    @Test
    void aNewEnvironmentGetsTheWholeTree()
    {
        Plan plan = TrinoBackstopWriter.plan(List.of(), List.of(), TREE);
        assertEquals(4, plan.groupInserts().size());
        assertEquals(5, plan.selectorInserts().size());
        assertTrue(plan.kept().isEmpty());
    }

    @Test
    void partsUnderAnotherRootAreReplaced()
    {
        // The parts hang under a root of another name: they are not this tree's, a new root and parts are written.
        List<CurrentGroup> groups = List.of(
                new CurrentGroup(1, "root", null, "80%", 100, null, 16, "weighted", null, null, null, null, null),
                new CurrentGroup(2, "analytic", 1L, "60%", 40, null, 6, null, 3, null, null, null, null));
        Plan plan = TrinoBackstopWriter.plan(groups, List.of(new CurrentSelector(11, 2, 50, "[\"uqp.wl=ETL\"]", Map.of())), TREE);
        assertEquals(4, plan.groupInserts().size());
        assertEquals(List.of(2L, 1L), plan.groupDeletes());
        assertEquals(List.of(11L), plan.selectorDeletes());
    }
}
