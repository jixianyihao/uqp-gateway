package io.uqp.workspace.domain.engineering;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class BackfillStoreTest
{
    private static final String FIRST = "2024-02-28";
    private static final String LAST = "2024-02-29";
    private static final String KEY = UUID.randomUUID().toString();
    private static final String SHA = "b".repeat(64);

    private static ObjectNode range()
    {
        return WorkspaceJson.MAPPER.createObjectNode().put("from", FIRST).put("to", LAST).put("failedOnly", true);
    }

    private static ObjectNode confirmation()
    {
        var body = range().put("requestKey", KEY).put("approvalId", "approval").put("payloadSha256", SHA);
        body.putArray("previewReadyDates").add(LAST);
        return body;
    }

    @Test
    void daysAreInclusiveAndOnlyKnownPreviewFieldsAreAllowed()
    {
        var preview = BackfillStore.Request.parse(range().put("from", "2024-01-30"), true);
        assertEquals(LocalDate.of(2024, 1, 30), preview.from());
        assertEquals(LocalDate.of(2024, 2, 29), preview.to());
        for (var body : List.of(range().put("from", "2024-01-29"), range().put("from", "2024-03-01"),
                range().put("to", "2023-02-29"), range().put("to", "2024-2-29"), range().put("failedOnly", 1),
                range().put("parallelism", 4), range().put("sql", "SELECT 1"), confirmation())) {
            var error = assertThrows(WorkspaceApiException.class, () -> BackfillStore.Request.parse(body, true));
            assertEquals(400, error.status());
            assertEquals("INVALID_BACKFILL", error.code());
        }
    }

    @Test
    void confirmationRequiresCanonicalUuidAndExactlyTheOrderedPreviewDays()
    {
        var confirmed = BackfillStore.Request.parse(confirmation().put("requestKey", KEY.toUpperCase(java.util.Locale.ROOT)), false);
        assertEquals(KEY, confirmed.requestKey());
        confirmed.requireUnchanged(List.of(LAST));
        for (List<String> changed : List.of(List.<String>of(), List.of(FIRST), List.of(FIRST, LAST))) {
            var error = assertThrows(WorkspaceApiException.class, () -> confirmed.requireUnchanged(changed));
            assertEquals(409, error.status());
            assertEquals("BACKFILL_PREVIEW_CHANGED", error.code());
        }
        for (var days : List.of(List.of(LAST, FIRST), List.of(FIRST, FIRST), List.of("2024-02-27"),
                List.of("2024-03-01"), List.of("2024-02-30"), List.of(20240229))) {
            var body = confirmation();
            body.set("previewReadyDates", WorkspaceJson.MAPPER.valueToTree(days));
            assertThrows(WorkspaceApiException.class, () -> BackfillStore.Request.parse(body, false));
        }
        for (var body : List.of(range(), confirmation().put("requestKey", "1-1-1-1-1"),
                confirmation().putNull("previewReadyDates"), confirmation().put("triggeredBy", "other"))) {
            assertThrows(WorkspaceApiException.class, () -> BackfillStore.Request.parse(body, false));
        }
    }

    @Test
    void replayComparesTheOriginalAcceptedDaysEvenWhenTheRunHasFinished()
    {
        Map<String, Object> batch = Map.of("from", FIRST, "to", LAST, "failedOnly", true,
                "approvalId", "approval", "payloadSha256", SHA, "days", List.of(
                        Map.of("businessDate", FIRST, "status", "NOT_FAILED"),
                        Map.of("businessDate", LAST, "status", "SUCCEEDED", "runId", "run")));
        BackfillStore.Request.parse(confirmation(), false).requireSameBatch(batch, confirmation());
        var expanded = confirmation();
        expanded.putArray("previewReadyDates").add(FIRST).add(LAST);
        for (var body : List.of(expanded, confirmation().put("failedOnly", false), confirmation().put("from", LAST),
                confirmation().put("approvalId", "other"), confirmation().put("payloadSha256", "a".repeat(64)))) {
            var request = BackfillStore.Request.parse(body, false);
            var error = assertThrows(WorkspaceApiException.class, () -> request.requireSameBatch(batch, body));
            assertEquals(409, error.status());
            assertEquals("BACKFILL_REQUEST_CONFLICT", error.code());
        }
    }
}
