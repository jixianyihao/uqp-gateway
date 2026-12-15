package io.uqp.workspace.domain.governance;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static io.uqp.workspace.domain.governance.GitBackfillDispatcher.queuedDate;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class GitBackfillDispatcherTest
{
    private static final String ID = "run-fix-123456abcdef";

    private static ObjectNode release(boolean dated)
    {
        var payload = WorkspaceJson.MAPPER.createObjectNode().put("repairProtocol", "uqp-repair-v1");
        var task = payload.putArray("tasks").addObject().put("taskKey", "extract").put("sql", "SELECT 1");
        task.putArray("dependsOn");
        if (dated) task.put("businessDateOffsetDays", -7).put("sql", "SELECT DATE '${business_date}'");
        return payload;
    }

    @Test
    void repairRequiresAnExplicitOptedInGraphAndReservedId()
    {
        var task = WorkspaceJson.MAPPER.createObjectNode().put("sourceRunId", "run-original").put("repairProtocol", "uqp-repair-v1");
        assertNull(queuedDate("REPAIR", ID, release(false), task));
        for (String invalid : List.of("run-123456abcdef", "run-fix-123456ABCDEF", "run-fix-", ID + "0")) {
            assertThrows(WorkspaceApiException.class, () -> queuedDate("REPAIR", invalid, release(false), task));
        }
        var old = release(false);
        old.remove("repairProtocol");
        var serial = release(false);
        ((ObjectNode) serial.at("/tasks/0")).remove(List.of("taskKey", "dependsOn"));
        for (var unsupported : List.of(old, serial, release(false).put("repairProtocol", "uqp-repair-v2"))) {
            assertThrows(WorkspaceApiException.class, () -> queuedDate("REPAIR", ID, unsupported, task));
        }
    }

    @Test
    void usesOnlyTheFrozenBusinessDateAndCannotDowngradeToBackfill()
    {
        var dated = release(true);
        var task = WorkspaceJson.MAPPER.createObjectNode().put("businessDate", "2024-02-29").put("repairProtocol", "uqp-repair-v1");
        var day = LocalDate.of(2024, 2, 29);
        assertEquals(day, queuedDate("REPAIR", ID, dated, task));
        assertThrows(WorkspaceApiException.class, () -> queuedDate("REPAIR", ID, release(false), task));
        assertThrows(WorkspaceApiException.class, () -> queuedDate("REPAIR", ID, dated, task.deepCopy().putNull("businessDate")));
        assertThrows(WorkspaceApiException.class, () -> queuedDate("REPAIR", ID, dated, task.deepCopy().put("businessDate", "2024-02-30")));
        assertThrows(WorkspaceApiException.class, () -> queuedDate("REPAIR", ID, dated, task.deepCopy().putNull("repairProtocol")));
        assertThrows(WorkspaceApiException.class, () -> queuedDate("REPAIR", ID, dated, task.deepCopy().put("from", "2024-02-28")));
        task.remove("repairProtocol");
        assertThrows(WorkspaceApiException.class, () -> queuedDate("BACKFILL", ID, dated, task));
        assertThrows(WorkspaceApiException.class, () -> queuedDate("BACKFILL", "run-123456abcdef", dated,
                task.deepCopy().put("sourceRunId", "run-original")));
        task.put("from", "2024-02-28").put("to", "2024-02-29");
        dated.remove("repairProtocol");
        assertEquals(day, queuedDate("BACKFILL", "run-123456abcdef", dated, task));
        task.putObject("skipped").put("2024-02-29", "IN_PROGRESS");
        assertThrows(WorkspaceApiException.class, () -> queuedDate("BACKFILL", "run-123456abcdef", dated, task));
    }
}
