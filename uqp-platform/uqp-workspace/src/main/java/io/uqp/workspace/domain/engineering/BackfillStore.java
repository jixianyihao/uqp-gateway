package io.uqp.workspace.domain.engineering;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;
import io.uqp.workspace.domain.governance.ApprovalStore;
import io.uqp.workspace.domain.governance.EtlRelease;
import io.uqp.workspace.support.JobAccess;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;
import org.jdbi.v3.core.transaction.TransactionIsolationLevel;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;

import static io.uqp.workspace.support.StoreSupport.newId;
import static io.uqp.workspace.support.StoreSupport.str;

/** One durable run per accepted day. No SQL, credentials or permissions are copied into the queue. */
public final class BackfillStore
{
    private final Jdbi db;

    public BackfillStore(Jdbi db)
    {
        this.db = db;
    }

    record Request(LocalDate from, LocalDate to, boolean failedOnly, String requestKey, List<String> readyDates)
    {
        static Request parse(JsonNode body, boolean preview)
        {
            if (body == null || !body.isObject() || body.size() != (preview ? 3 : 7)
                    || !body.path("failedOnly").isBoolean()) {
                throw invalid("请提供起止日期、仅失败标记，确认时还须提供预览版本和请求标识");
            }
            LocalDate from = JobBusinessDate.tryParse(body.path("from").textValue());
            LocalDate to = JobBusinessDate.tryParse(body.path("to").textValue());
            if (from == null || to == null || to.isBefore(from) || to.isAfter(from.plusDays(30))) {
                throw invalid("请使用 YYYY-MM-DD 格式，补跑起止日均包含在内，最多 31 天");
            }
            String key = null;
            var ready = new ArrayList<String>();
            if (!preview) {
                if (body.path("approvalId").asText("").isBlank() || !body.path("approvalId").isTextual()
                        || !body.path("payloadSha256").isTextual() || body.path("payloadSha256").asText().isBlank()) {
                    throw invalid("确认补跑必须携带预览时的发布版本");
                }
                String raw = body.path("requestKey").asText("");
                try {
                    key = UUID.fromString(raw).toString();
                    if (!key.equalsIgnoreCase(raw)) throw invalid("请求标识必须是标准 UUID");
                }
                catch (IllegalArgumentException ignored) {
                    throw invalid("请求标识必须是标准 UUID");
                }
                JsonNode dates = body.path("previewReadyDates");
                if (!dates.isArray() || dates.size() > 31) throw invalid("请提交预览中可补跑的日期列表");
                LocalDate previous = from.minusDays(1);
                for (JsonNode item : dates) {
                    LocalDate date = JobBusinessDate.tryParse(item.textValue());
                    if (date == null || !date.isAfter(previous) || date.isAfter(to)) {
                        throw invalid("可补跑日期须在本次范围内，按日期升序排列且不可重复");
                    }
                    ready.add(item.textValue());
                    previous = date;
                }
            }
            return new Request(from, to, body.get("failedOnly").booleanValue(), key, List.copyOf(ready));
        }

        void requireSameBatch(Map<String, Object> previous, JsonNode body)
        {
            var accepted = WorkspaceJson.MAPPER.<JsonNode>valueToTree(previous.get("days")).valueStream()
                    .filter(day -> day.has("runId")).map(day -> day.get("businessDate").textValue()).toList();
            if (!readyDates.equals(accepted) || !from.toString().equals(previous.get("from")) || !to.toString().equals(previous.get("to"))
                    || !Boolean.valueOf(failedOnly).equals(previous.get("failedOnly"))
                    || !body.get("approvalId").textValue().equals(previous.get("approvalId"))
                    || !body.get("payloadSha256").textValue().equals(previous.get("payloadSha256"))) {
                throw new WorkspaceApiException(409, "BACKFILL_REQUEST_CONFLICT", "该请求标识已用于另一批补跑，请重新预览");
            }
        }

        void requireUnchanged(List<String> current)
        {
            if (!readyDates.equals(current)) {
                throw new WorkspaceApiException(409, "BACKFILL_PREVIEW_CHANGED", "可补跑日期已变化，请重新预览后确认");
            }
        }
    }

    public Map<String, Object> submit(AuthenticatedUser user, Map<String, Object> prepared, EtlRelease release, JsonNode body, boolean preview)
    {
        String jobId = str(prepared.get("id"));
        return db.inTransaction(h -> {
            // Serialize replay lookup, per-day conflict checks and inserts with manual runs and ACL changes.
            var job = JobAccess.lockJob(h, user, jobId, JobAccess.Action.DISPATCH);
            Request request = Request.parse(body, preview);
            requireRelease(h, user, job, prepared, release);
            if (!preview) {
                if (!release.approvalId().equals(body.get("approvalId").textValue())
                        || !release.payloadSha256().equals(body.get("payloadSha256").textValue())) {
                    throw changed();
                }
                var replay = batches(h, user, jobId, request.requestKey());
                if (!replay.isEmpty()) {
                    var previous = replay.getFirst();
                    request.requireSameBatch(previous, body);
                    return previous;
                }
            }
            var batch = summary(jobId, release.approvalId(), release.payloadSha256(), release.timezone(),
                    request.from().toString(), request.to().toString(), request.failedOnly());
            var days = plan(h, user.tenant(), jobId, release.approvalId(), request);
            if (!preview) {
                request.requireUnchanged(days.entrySet().stream().filter(e -> "READY".equals(e.getValue().get("status")))
                        .map(Map.Entry::getKey).toList());
            }
            if (!preview && !request.readyDates().isEmpty()) {
                batch.put("batchId", newId("bf"));
                enqueue(h, user, job, release, request, batch, days);
            }
            batch.put("days", List.copyOf(days.values()));
            return batch;
        });
    }

    private static void requireRelease(Handle h, AuthenticatedUser user, Map<String, Object> job,
            Map<String, Object> prepared, EtlRelease release)
    {
        if (release == null || !release.gitManaged()) throw EtlRelease.approvalRequired();
        if (!user.tenant().equals(prepared.get("tenantId"))
                || !Objects.equals(job.get("project_id"), prepared.get("projectId"))
                || !release.approvalId().equals(job.get("approved_approval_id"))
                || !release.payloadSha256().equals(job.get("approved_payload_sha256"))
                || !release.approvalId().equals(prepared.get("approvedApprovalId"))
                || !release.payloadSha256().equals(prepared.get("approvedPayloadSha256"))) throw changed();
        String raw = h.createQuery("""
                        SELECT payload_json FROM ws_approval WHERE tenant=:t AND git_job_id=:job
                            AND id=:id AND payload_sha256=:sha AND kind='ETL_RELEASE' AND status='EXECUTED'
                        """).bind("t", user.tenant()).bind("job", job.get("id"))
                .bind("id", release.approvalId()).bind("sha", release.payloadSha256())
                .mapTo(String.class).findOne().orElseThrow(BackfillStore::changed);
        JsonNode payload = WorkspaceJson.tryParse(raw);
        if (payload == null || !ApprovalStore.sha256Hex(raw).equals(release.payloadSha256())
                || !user.tenant().equals(payload.path("tenant").textValue())
                || !job.get("id").equals(payload.path("jobId").textValue())
                || !str(job.get("project_id")).equals(payload.path("projectId").asText(""))
                || !str(job.get("service_principal_id")).equals(payload.path("servicePrincipalId").textValue())
                || !release.bundle().equals(payload.path("bundle").textValue())
                || !release.dagId().equals(payload.path("dagId").textValue())
                || !release.timezone().equals(payload.path("timezone").textValue())) throw changed();
        if (JobBusinessDate.offset(payload.path("tasks")) == null) {
            throw WorkspaceApiException.badRequest("INVALID_BUSINESS_DATE", "已发布版本未启用业务日期，无法按日期补跑");
        }
    }

    private static Map<String, Map<String, Object>> plan(Handle h, String tenant, String jobId, String approvalId, Request request)
    {
        // A live repair reserves its day, but no partial run determines the result of the whole day.
        var history = h.createQuery("""
                        WITH candidates AS (
                            SELECT id, status, started_at, CAST(task_results_json AS jsonb)->0 AS task
                            FROM ws_job_run WHERE tenant=:t AND job_id=:job
                              AND ((git_release_id=:approval AND trigger_type<>'REPAIR') OR status IN ('QUEUED', 'RUNNING'))
                        )
                        SELECT DISTINCT ON (task->>'businessDate') task->>'businessDate' AS day,
                            status, task->>'airflowState' AS state,
                            -- Old manual rejections were marked failed without any remote receipt.
                            (task->'error' IS NULL OR task->'bundleVersion' IS NOT NULL) AS verified
                        FROM candidates WHERE task->>'businessDate' BETWEEN :first AND :last
                        ORDER BY task->>'businessDate', (status IN ('QUEUED', 'RUNNING')) DESC, started_at DESC, id DESC
                        """).bind("t", tenant).bind("job", jobId).bind("approval", approvalId)
                .bind("first", request.from().toString()).bind("last", request.to().toString()).mapToMap().list();
        var days = new LinkedHashMap<String, Map<String, Object>>();
        request.from().datesUntil(request.to().plusDays(1)).forEach(date -> days.put(date.toString(),
                day(date.toString(), request.failedOnly() ? "NOT_FAILED" : "READY", null)));
        for (var row : history) {
            String date = str(row.get("day"));
            if (!days.containsKey(date)) continue;
            String status = str(row.get("status"));
            if ("QUEUED".equals(status) || "RUNNING".equals(status)) {
                days.put(date, day(date, "IN_PROGRESS", null));
            }
            else if ("FAILED".equals(status) && "failed".equals(row.get("state")) && Boolean.TRUE.equals(row.get("verified"))) {
                days.put(date, day(date, "READY", null));
            }
        }
        return days;
    }

    private static void enqueue(Handle h, AuthenticatedUser user, Map<String, Object> job, EtlRelease release,
            Request request, Map<String, Object> batch, Map<String, Map<String, Object>> days)
    {
        var skipped = new LinkedHashMap<String, String>();
        days.forEach((date, entry) -> {
            if (!"READY".equals(entry.get("status"))) skipped.put(date, str(entry.get("status")));
        });
        String jobId = str(job.get("id"));
        // submit() holds the job row lock. Allocate a strictly increasing batch key even when the
        // database clock repeats or moves backwards. Claiming a day can change its started_at.
        long queuedAt = h.createQuery("""
                        SELECT GREATEST(CAST(EXTRACT(EPOCH FROM clock_timestamp()) * 1000000 AS BIGINT),
                            MAX(CAST(CAST(task_results_json AS jsonb)->0->>'queuedAt' AS BIGINT)) + 1)
                        FROM ws_job_run
                        WHERE tenant=:tenant AND job_id=:job AND trigger_type='BACKFILL' AND git_release_id IS NOT NULL
                        """).bind("tenant", user.tenant()).bind("job", jobId).mapTo(Long.class).one();
        String runId = null;
        for (var entry : days.entrySet()) {
            if (skipped.containsKey(entry.getKey())) continue;
            runId = newId("run");
            var task = new LinkedHashMap<>(batch);
            task.put("scheduler", "AIRFLOW3");
            task.put("taskName", job.get("name"));
            task.put("status", "QUEUED");
            task.put("businessDate", entry.getKey());
            task.put("requestKey", request.requestKey());
            task.put("airflowDagId", release.dagId());
            task.put("airflowRunId", "uqp_" + runId);
            task.put("skipped", skipped);
            task.put("queuedAt", queuedAt);
            h.createUpdate("""
                            INSERT INTO ws_job_run (id, job_id, job_name, tenant, trigger_type, triggered_by,
                                status, started_at, task_results_json, git_release_id)
                            VALUES (:id,:job,:name,:t,'BACKFILL',:actor,'QUEUED',clock_timestamp(),:task,:release)
                            """).bind("id", runId).bind("job", jobId).bind("name", job.get("name"))
                    .bind("t", user.tenant()).bind("actor", user.account()).bind("release", release.approvalId())
                    .bind("task", WorkspaceJson.write(List.of(task))).execute();
            entry.setValue(day(entry.getKey(), "QUEUED", runId));
        }
        EngineeringStore.refreshSummary(h, user.tenant(), jobId, runId);
    }

    public List<Map<String, Object>> list(AuthenticatedUser user, String jobId)
    {
        return db.inTransaction(TransactionIsolationLevel.REPEATABLE_READ, h -> {
            JobAccess.requireJob(h, user, jobId, JobAccess.Action.VIEW);
            return batches(h, user, jobId, null);
        });
    }

    private static List<Map<String, Object>> batches(Handle h, AuthenticatedUser user, String jobId, String requestKey)
    {
        String filter = requestKey == null ? "" : "AND triggered_by=:actor AND CAST(task_results_json AS jsonb)->0->>'requestKey'=:key";
        var query = h.createQuery("""
                        WITH runs AS (
                            SELECT id, status, git_release_id, CAST(task_results_json AS jsonb)->0 AS task
                            FROM ws_job_run WHERE tenant=:t AND job_id=:job AND trigger_type='BACKFILL'
                                AND git_release_id IS NOT NULL %s
                        ), recent AS (
                            SELECT task->>'batchId' AS batch, MAX(CAST(task->>'queuedAt' AS BIGINT)) AS submitted
                            FROM runs GROUP BY task->>'batchId' ORDER BY submitted DESC NULLS LAST, batch DESC LIMIT 20
                        )
                        SELECT id, status, git_release_id, CAST(task AS text) AS metadata
                        FROM runs JOIN recent ON recent.batch=task->>'batchId'
                        ORDER BY submitted DESC NULLS LAST, batch DESC, task->>'businessDate'
                        """.formatted(filter)).bind("t", user.tenant()).bind("job", jobId);
        if (requestKey != null) query.bind("actor", user.account()).bind("key", requestKey);
        var batches = new LinkedHashMap<String, Map<String, Object>>();
        var byDay = new LinkedHashMap<String, Map<String, Map<String, Object>>>();
        for (var row : query.mapToMap().list()) {
            JsonNode task = WorkspaceJson.tryParse(str(row.get("metadata")));
            String id = task.path("batchId").asText();
            if (!batches.containsKey(id)) {
                var batch = summary(jobId, str(row.get("git_release_id")), task.path("payloadSha256").asText(),
                        task.path("timezone").asText(), task.path("from").asText(), task.path("to").asText(), task.path("failedOnly").asBoolean());
                batch.put("batchId", id);
                batches.put(id, batch);
                var days = new TreeMap<String, Map<String, Object>>();
                for (var skip : task.path("skipped").properties()) {
                    String status = skip.getValue().asText();
                    if (JobBusinessDate.tryParse(skip.getKey()) != null && ("NOT_FAILED".equals(status) || "IN_PROGRESS".equals(status))) {
                        days.put(skip.getKey(), day(skip.getKey(), status, null));
                    }
                }
                byDay.put(id, days);
            }
            String date = task.path("businessDate").asText();
            var result = day(date, str(row.get("status")), str(row.get("id")));
            String reason = task.path("airflowState").asText();
            if ("FAILED".equals(row.get("status")) && ("release_changed".equals(reason) || "dispatch_rejected".equals(reason))) {
                result = new LinkedHashMap<>(result);
                result.put("failureReason", reason);
            }
            byDay.get(id).put(date, result);
        }
        batches.forEach((id, batch) -> batch.put("days", List.copyOf(byDay.get(id).values())));
        return List.copyOf(batches.values());
    }

    private static Map<String, Object> summary(String jobId, String approvalId, String sha, String timezone, String from, String to, boolean failedOnly)
    {
        return new LinkedHashMap<>(Map.of("jobId", jobId, "approvalId", approvalId, "payloadSha256", sha,
                "timezone", timezone, "from", from, "to", to, "failedOnly", failedOnly, "parallelism", 1));
    }

    private static Map<String, Object> day(String date, String status, String runId)
    {
        return runId == null ? Map.of("businessDate", date, "status", status)
                : Map.of("businessDate", date, "status", status, "runId", runId);
    }

    private static WorkspaceApiException invalid(String message)
    {
        return WorkspaceApiException.badRequest("INVALID_BACKFILL", message);
    }

    private static WorkspaceApiException changed()
    {
        return new WorkspaceApiException(409, "BACKFILL_RELEASE_CHANGED", "已发布版本或项目已变更，请重新预览");
    }
}
