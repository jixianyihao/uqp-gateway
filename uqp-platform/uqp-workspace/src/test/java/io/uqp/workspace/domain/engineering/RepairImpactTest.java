package io.uqp.workspace.domain.engineering;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RepairImpactTest
{
    private static Map<String, List<String>> graph()
    {
        var graph = new LinkedHashMap<String, List<String>>();
        graph.put("source", List.of());
        graph.put("clean", List.of("source"));
        graph.put("check", List.of("source"));
        graph.put("stage", List.of("check"));
        graph.put("join", List.of("clean", "stage"));
        graph.put("daily", List.of("join"));
        graph.put("audit", List.of("source"));
        return Collections.unmodifiableMap(graph);
    }

    private static Map<String, Object> task(String key, String status)
    {
        return Map.of("taskKey", key, "status", status, "attempts", 1);
    }

    private static final List<Map<String, Object>> TASKS = List.of(
            task("daily", "SKIPPED"), task("join", "SKIPPED"), task("stage", "SKIPPED"),
            task("check", "FAILED"), task("audit", "FAILED"), task("clean", "FAILED"), task("source", "SUCCEEDED"));

    private static JsonNode select(String... keys)
    {
        return WorkspaceJson.MAPPER.valueToTree(Map.of("selectedKeys", keys));
    }

    @Test
    void includesIndirectBlockersButNeverUnrelatedFailuresOrTheirBranches()
    {
        assertEquals(Map.of(
                "selectedKeys", List.of("clean"),
                "effectiveKeys", List.of("clean", "join", "daily"),
                "blockers", List.of("check", "stage"),
                "outsideKeys", List.of("source", "check", "stage", "audit")),
                RepairImpact.preview(graph(), TASKS, select("clean")));
    }

    @Test
    void combinesSelectionsInPublishedOrderAndCountsSharedDescendantsOnce()
    {
        assertEquals(Map.of(
                "selectedKeys", List.of("clean", "check"),
                "effectiveKeys", List.of("clean", "check", "stage", "join", "daily"),
                "blockers", List.of(),
                "outsideKeys", List.of("source", "audit")),
                RepairImpact.preview(graph(), TASKS, select("check", "clean")));
        assertEquals(Map.of(
                "selectedKeys", List.of("audit"), "effectiveKeys", List.of("audit"), "blockers", List.of(),
                "outsideKeys", List.of("source", "clean", "check", "stage", "join", "daily")),
                RepairImpact.preview(graph(), TASKS, select("audit")));
    }

    @Test
    void validatesSelectionSyntaxWithoutAnyRunEvidence()
    {
        assertEquals(java.util.Set.of("clean", "check"), RepairImpact.validateBody(select("check", "clean")));
        for (JsonNode body : List.of(select(), select("bad key"), select("clean", "clean"),
                WorkspaceJson.tryParse("{\"selectedKeys\":[\"clean\"],\"force\":true}"))) {
            assertEquals(400, assertThrows(WorkspaceApiException.class, () -> RepairImpact.validateBody(body)).status());
        }
        assertEquals(400, assertThrows(WorkspaceApiException.class, () -> RepairImpact.validateBody(null)).status());
    }

    @Test
    void rejectsUnknownDuplicateSkippedOrSuccessfulSelectionsAndExtraFields()
    {
        for (JsonNode body : List.of(select(), select("clean", "clean"), select("absent"), select("source"),
                select("clean", "daily"), select(" clean"), select("a/b"), WorkspaceJson.MAPPER.createArrayNode(),
                WorkspaceJson.tryParse("{\"selectedKeys\":[1]}"), WorkspaceJson.tryParse("{\"selectedKeys\":[null]}"),
                WorkspaceJson.tryParse("{\"selectedKeys\":\"clean\"}"),
                WorkspaceJson.tryParse("{\"selectedKeys\":[\"clean\"],\"runId\":\"foreign\"}"))) {
            var error = assertThrows(WorkspaceApiException.class, () -> RepairImpact.preview(graph(), TASKS, body));
            assertEquals(400, error.status());
            assertEquals("INVALID_REPAIR_SELECTION", error.code());
        }
    }

    @Test
    void requiresOneTerminalStateForEveryNodeEvenOutsideTheSelection()
    {
        assertIncomplete(graph(), TASKS.subList(1, TASKS.size()));
        for (var invalid : List.<Map<String, Object>>of(task("audit", "UNKNOWN"), task("audit", "RUNNING"),
                task("audit", "QUEUED"), task("other", "FAILED"), task("clean", "FAILED"),
                Map.of("taskKey", "audit"), Map.of("status", "FAILED"))) {
            var tasks = new ArrayList<>(TASKS);
            tasks.set(4, invalid);
            assertIncomplete(graph(), tasks);
        }
    }

    @Test
    void rejectsBrokenGraphsOrSuccessContradictingAnUpstreamFailure()
    {
        for (var invalid : List.of(List.of("missing"), List.of("source", "source"), List.of("daily"), List.of("check"))) {
            var graph = new LinkedHashMap<>(graph());
            graph.put("check", invalid);
            assertIncomplete(graph, TASKS);
        }
        var tasks = new ArrayList<>(TASKS);
        tasks.set(0, task("daily", "SUCCEEDED"));
        var error = assertThrows(WorkspaceApiException.class, () -> RepairImpact.preview(graph(), tasks, select("clean")));
        assertEquals(409, error.status());
        assertEquals("REPAIR_STATE_CONFLICT", error.code());
    }

    private static void assertIncomplete(Map<String, List<String>> graph, List<Map<String, Object>> tasks)
    {
        var error = assertThrows(WorkspaceApiException.class, () -> RepairImpact.preview(graph, tasks, select("clean")));
        assertEquals(409, error.status());
        assertEquals("REPAIR_EVIDENCE_INCOMPLETE", error.code());
    }
}
