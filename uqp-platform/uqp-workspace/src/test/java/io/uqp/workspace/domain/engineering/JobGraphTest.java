package io.uqp.workspace.domain.engineering;

import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JobGraphTest
{
    @Test
    void legacyDefinitionsStaySerialWithoutAddingFieldsToTheRelease()
    {
        assertEquals(List.of(), JobGraph.parse(WorkspaceJson.MAPPER.createArrayNode()).order());
        var tasks = WorkspaceJson.tryParse("""
                [{"name":"same","sql":"SELECT 1"},{"name":"same","sql":"SELECT 2"}]
                """);
        JobGraph graph = JobGraph.parse(tasks);
        assertFalse(graph.explicit());
        assertEquals(List.of(0, 1), graph.order());
        assertEquals(List.of(), graph.parents(0));
        assertEquals(List.of(graph.key(0)), graph.parents(1));
        var resolved = JobTaskPreflight.resolveTask(tasks.get(1), 2, id -> null);
        assertEquals(Set.of("name", "queryId", "sql", "cid", "engine", "catalog", "schema", "readOnly"), resolved.keySet());
    }

    @Test
    void forwardReferencesAndJoinsUseAuthorOrderToBreakTiesWithoutChangingSnapshots()
    {
        var tasks = WorkspaceJson.tryParse("""
                [{"taskKey":"merge","dependsOn":["right","left"],"queryId":"saved"},
                 {"taskKey":"left","dependsOn":["source"],"sql":"SELECT 1"},
                 {"taskKey":"source","dependsOn":[],"sql":"SELECT 2"},
                 {"taskKey":"right","dependsOn":["source"],"sql":"SELECT 3"},
                 {"taskKey":"independent","dependsOn":[],"sql":"SELECT 4"}]
                """);
        String before = tasks.toString();
        JobGraph graph = JobGraph.parse(tasks);
        assertTrue(graph.explicit());
        assertEquals(List.of(2, 1, 3, 0, 4), graph.order());
        assertEquals("merge", graph.key(0));
        assertEquals(List.of("right", "left"), graph.parents(0));
        assertEquals(List.of(), graph.parents(2));
        var resolved = JobTaskPreflight.resolveTask(tasks.get(0), 1, id -> Map.of("sql", "SELECT 5"));
        assertEquals("任务-1", resolved.get("name"));
        assertEquals("SELECT 5", resolved.get("sql"));
        assertEquals("merge", resolved.get("taskKey"));
        assertEquals(graph.parents(0), resolved.get("dependsOn"));
        assertEquals(List.of(), JobTaskPreflight.resolveTask(tasks.get(2), 3, id -> null).get("dependsOn"));
        assertEquals(before, tasks.toString());
    }

    @Test
    void rejectsPartialDuplicateInvalidAndCyclicGraphsBeforeLookingUpAnyQueries()
    {
        var preflight = new JobTaskPreflight(null, null, null, null, null, "");
        String root = """
                {"taskKey":"root","dependsOn":[],"queryId":"private"}
                """;
        for (String invalid : List.of(
                root,
                "{}",
                "{\"taskKey\":\"a\"}",
                "{\"dependsOn\":[]}",
                "{\"taskKey\":null,\"dependsOn\":[]}",
                "{\"taskKey\":\"a\",\"dependsOn\":\"root\"}",
                "{\"taskKey\":\"a\",\"dependsOn\":[null]}",
                "{\"taskKey\":\"a\",\"dependsOn\":[1]}",
                "{\"taskKey\":\"a\",\"dependsOn\":[\"a\"]}",
                "{\"taskKey\":\"a\",\"dependsOn\":[\"missing\"]}",
                "{\"taskKey\":\"a\",\"dependsOn\":[\"root\",\"root\"]}",
                """
                {"taskKey":"a","dependsOn":["root","b"]},{"taskKey":"b","dependsOn":["a"]}
                """)) {
            var tasks = WorkspaceJson.tryParse("[" + root + "," + invalid + "]");
            var error = assertThrows(WorkspaceApiException.class,
                    () -> preflight.check(null, "", Map.of("tasks", tasks), false), invalid);
            assertEquals(400, error.status());
            assertEquals("INVALID_JOB_GRAPH", error.code());
        }
    }

    @Test
    void taskKeysArePortableAndBounded()
    {
        String longest = "X9_" + "a".repeat(61);
        var tasks = WorkspaceJson.MAPPER.createArrayNode();
        var task = tasks.addObject().put("taskKey", longest);
        task.putArray("dependsOn");
        assertEquals(longest, JobGraph.parse(tasks).key(0));
        for (String invalid : List.of("", "1a", "_a", "a-b", "a ", "a\n", "中文", longest + "b")) {
            task.put("taskKey", invalid);
            assertThrows(WorkspaceApiException.class, () -> JobGraph.parse(tasks), invalid);
        }
    }
}
