package io.uqp.workspace.domain.engineering;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;
import io.uqp.workspace.domain.governance.ApprovalStore;
import io.uqp.workspace.domain.governance.EtlRelease;
import io.uqp.workspace.domain.governance.ScheduledRunRegistry;
import io.uqp.workspace.support.JobAccess;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;
import org.jdbi.v3.core.transaction.TransactionIsolationLevel;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.uqp.workspace.support.StoreSupport.str;
import static io.uqp.workspace.support.StoreSupport.toInstant;

/** Production observations belong to a dispatched run and its frozen check, never a mutable draft. */
public final class QualityObservationStore
{
    private final Jdbi db;

    public QualityObservationStore(Jdbi db)
    {
        this.db = db;
    }

    public Map<String, Object> history(AuthenticatedUser user, String jobId, int limit)
    {
        if (!Set.of(10, 30, 100).contains(limit)) {
            throw WorkspaceApiException.badRequest("INVALID_QUALITY_LIMIT", "请选择最近 10、30 或 100 次运行");
        }
        return db.inTransaction(TransactionIsolationLevel.REPEATABLE_READ, h -> {
            var job = JobAccess.requireJob(h, user, jobId, JobAccess.Action.VIEW);
            boolean counts = Boolean.TRUE.equals(job.get("log_allowed"));
            // Limit runs before reading the one-to-many observations. Keep empty runs visible as gaps.
            var observations = new LinkedHashMap<String, List<Map<String, Object>>>();
            var runs = h.createQuery("""
                            SELECT id, started_at, trigger_type, status, task_results_json
                            FROM ws_job_run WHERE tenant=:tenant AND job_id=:job
                            ORDER BY started_at DESC, id DESC LIMIT :limit
                            """).bind("tenant", user.tenant()).bind("job", jobId).bind("limit", limit)
                    .mapToMap().map(row -> {
                        String id = str(row.get("id"));
                        Map<String, Object> run = new LinkedHashMap<>();
                        run.put("runId", id);
                        run.put("startedAt", toInstant(row.get("started_at")));
                        run.put("triggerType", row.get("trigger_type"));
                        run.put("status", row.get("status"));
                        var tasks = WorkspaceJson.tryParse(str(row.get("task_results_json")));
                        var date = tasks == null ? null : JobBusinessDate.tryParse(tasks.path(0).path("businessDate").textValue());
                        if (date != null) run.put("businessDate", date.toString());
                        observations.put(id, new ArrayList<>());
                        run.put("observations", observations.get(id));
                        return run;
                    }).list();
            if (!observations.isEmpty()) {
                String details = counts ? ", policy, outcome, input_count, invalid_count" : "";
                h.createQuery("""
                                SELECT run_id, task_key, rule_key, rule_sha256, attempt, recorded_at,
                                       outcome IN ('BLOCKED','UNAVAILABLE') AS blocked %s
                                FROM ws_quality_observation WHERE run_id IN (<runs>)
                                ORDER BY run_id, task_key, rule_key, attempt
                                """.formatted(details)).bindList("runs", observations.keySet())
                        .mapToMap().forEach(row -> {
                            Map<String, Object> entry = new LinkedHashMap<>();
                            entry.put("taskKey", row.get("task_key"));
                            entry.put("ruleKey", row.get("rule_key"));
                            entry.put("ruleSha256", row.get("rule_sha256"));
                            entry.put("attempt", row.get("attempt"));
                            entry.put("recordedAt", toInstant(row.get("recorded_at")));
                            entry.put("blocked", row.get("blocked"));
                            if (counts) {
                                entry.put("policy", row.get("policy"));
                                entry.put("outcome", row.get("outcome"));
                                if (row.get("input_count") != null) {
                                    entry.put("inputCount", str(row.get("input_count")));
                                    entry.put("invalidCount", str(row.get("invalid_count")));
                                }
                            }
                            observations.get(row.get("run_id")).add(entry);
                        });
            }
            return Map.of("jobId", jobId, "tenantId", user.tenant(), "canViewCounts", counts, "runs", runs);
        });
    }

    private record Target(String tenant, String jobId, String runId, String approvalId, String payloadSha256,
            String servicePrincipalClientId, String taskKey)
    {
        static Target parse(JsonNode body)
        {
            String task = text(body, "taskKey", 64);
            String sha = text(body, "payloadSha256", 64);
            if (!JobGraph.validKey(task) || !sha.matches("[a-f0-9]{64}")) throw invalid();
            return new Target(text(body, "tenant", 32), text(body, "jobId", 40), text(body, "runId", 40),
                    text(body, "approvalId", 64), sha, text(body, "servicePrincipalClientId", 128), task);
        }
    }

    record Receipt(Target target, String ruleKey, String ruleSha256, int attempt,
            String policy, String outcome, Long inputCount, Long invalidCount)
    {
        static Receipt parse(JsonNode body)
        {
            if (body == null || !body.isObject()) throw invalid();
            boolean counts = body.has("inputCount");
            if (counts != body.has("invalidCount") || body.size() != (counts ? 14 : 12)) throw invalid();
            Target target = Target.parse(body);
            String rule = text(body, "ruleKey", 40);
            String policy = text(body, "policy", 8);
            String outcome = text(body, "outcome", 12);
            String ruleSha = text(body, "ruleSha256", 64);
            JsonNode attempt = body.path("attempt");
            if (!JobGraph.validKey(rule) || !ruleSha.matches("[a-f0-9]{64}")
                    || !attempt.isIntegralNumber() || !attempt.canConvertToInt() || attempt.intValue() < 1
                    || !Set.of("KEEP", "DROP", "FAIL").contains(policy)) throw invalid();

            Long input = counts ? count(body, "inputCount") : null;
            Long failures = counts ? count(body, "invalidCount") : null;
            if (counts && failures > input) throw invalid();
            boolean valid = switch (outcome) {
                case "PASSED" -> counts && failures == 0;
                case "VIOLATIONS" -> counts && failures > 0 && !policy.equals("FAIL");
                case "BLOCKED" -> policy.equals("FAIL") && (!counts || failures > 0);
                case "UNAVAILABLE" -> !counts;
                default -> false;
            };
            if (!valid) throw invalid();
            return new Receipt(target, rule, ruleSha, attempt.intValue(), policy, outcome, input, failures);
        }

        private static long count(JsonNode body, String key)
        {
            String value = text(body, key, 19);
            if (!value.matches("0|[1-9][0-9]{0,18}")) throw invalid();
            try {
                return Long.parseLong(value);
            }
            catch (NumberFormatException overflow) {
                throw invalid();
            }
        }

    }

    private static String text(JsonNode body, String key, int max)
    {
        String value = body.path(key).textValue();
        if (value == null || value.isBlank() || value.length() > max || !value.equals(value.strip())
                || value.chars().anyMatch(Character::isISOControl)) throw invalid();
        return value;
    }

    private static WorkspaceApiException invalid()
    {
        return WorkspaceApiException.badRequest("INVALID_QUALITY_RECEIPT", "请核对质量回执字段、规则策略、执行结果和计数");
    }

    private record Verified(String principal, JsonNode task, int maxAttempts) {}

    /** The signed runner can resolve only its original quality node, never another node or the draft. */
    public JsonNode resolveTask(JsonNode body)
    {
        if (body == null || !body.isObject() || body.size() != 7) throw invalid();
        var target = Target.parse(body);
        return db.inTransaction(h -> verifyBinding(h, target).task);
    }

    private enum Write { CREATED, REPLAY, CONFLICT }

    /** Only the authenticated runner callback may call this method, after verifying its signed request. */
    public Map<String, Object> record(JsonNode body)
    {
        var r = Receipt.parse(body);
        var target = r.target;
        var result = db.inTransaction(h -> {
            var verified = verifyBinding(h, target);
            var quality = verified.task.path("quality");
            if (r.attempt > verified.maxAttempts || !r.ruleKey.equals(quality.path("ruleKey").textValue())
                    || !r.ruleSha256.equals(quality.path("ruleSha256").textValue())
                    || !r.policy.equals(quality.path("policy").textValue())) throw mismatch();
            int inserted = h.execute("""
                            INSERT INTO ws_quality_observation
                                (run_id, task_key, rule_key, attempt, rule_sha256, policy, outcome, input_count, invalid_count)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                            ON CONFLICT (run_id, task_key, rule_key, attempt) DO NOTHING
                            """, target.runId, target.taskKey, r.ruleKey, r.attempt, r.ruleSha256, r.policy, r.outcome,
                    r.inputCount, r.invalidCount);
            if (inserted == 1) return Write.CREATED;
            // PostgreSQL waits for an in-flight insert above. The next statement sees the winner.
            boolean same = h.createQuery("""
                            SELECT rule_sha256=:sha AND policy=:policy AND outcome=:outcome
                               AND input_count IS NOT DISTINCT FROM :input AND invalid_count IS NOT DISTINCT FROM :invalid
                            FROM ws_quality_observation
                            WHERE run_id=:run AND task_key=:task AND rule_key=:rule AND attempt=:attempt
                            """).bind("run", target.runId).bind("task", target.taskKey).bind("rule", r.ruleKey).bind("attempt", r.attempt)
                    .bind("sha", r.ruleSha256).bind("policy", r.policy).bind("outcome", r.outcome)
                    .bind("input", r.inputCount).bind("invalid", r.invalidCount).mapTo(Boolean.class).one();
            if (same) return Write.REPLAY;
            h.execute("""
                            INSERT INTO ws_audit_log (tenant, account, principal_id, approval_id, action, resource_kind, resource_id, detail_json)
                            SELECT tenant, account, id, ?, 'QUALITY_RECEIPT_CONFLICT', 'job_run', ?, ?
                            FROM ws_principal WHERE tenant=? AND id=?
                            """, target.approvalId, target.runId, WorkspaceJson.write(Map.of("jobId", target.jobId, "taskKey", target.taskKey,
                    "ruleKey", r.ruleKey, "attempt", r.attempt)), target.tenant, verified.principal);
            return Write.CONFLICT;
        });
        // Reject only after the conflict audit has committed. Never overwrite the original observation.
        if (result == Write.CONFLICT) {
            throw new WorkspaceApiException(409, "QUALITY_RECEIPT_CONFLICT", "本次尝试已收到不同的质量回执，已保留原记录");
        }
        return Map.of("created", result == Write.CREATED);
    }

    private static Verified verifyBinding(Handle h, Target r)
    {
        var run = h.createQuery("""
                        SELECT r.status, r.trigger_type, r.task_results_json, a.payload_json
                        FROM ws_job_run r JOIN ws_job j ON j.id=r.job_id AND j.tenant=r.tenant
                        JOIN ws_approval a ON a.id=r.git_release_id AND a.tenant=r.tenant AND a.git_job_id=r.job_id
                        WHERE r.tenant=:tenant AND r.job_id=:job AND r.id=:run
                          AND a.id=:approval AND a.payload_sha256=:sha AND a.kind='ETL_RELEASE' AND a.status='EXECUTED'
                        FOR SHARE OF r,a
                        """).bind("tenant", r.tenant).bind("job", r.jobId).bind("run", r.runId)
                .bind("approval", r.approvalId).bind("sha", r.payloadSha256).mapToMap().findOne()
                .orElseThrow(QualityObservationStore::mismatch);
        String raw = str(run.get("payload_json"));
        JsonNode release = WorkspaceJson.tryParse(raw);
        String dag = EtlRelease.gitDagId(r.tenant, r.jobId);
        if (release == null || !r.payloadSha256.equals(ApprovalStore.sha256Hex(raw))
                || !EtlRelease.VERSION.equals(release.path("version").textValue())
                || !r.tenant.equals(release.path("tenant").textValue()) || !r.jobId.equals(release.path("jobId").textValue())
                || !release.path("repositoryId").isTextual() || release.path("repositoryId").textValue().isBlank()
                || !dag.equals(release.path("dagId").textValue())) throw mismatch();
        String principal = release.path("servicePrincipalId").textValue();
        if (principal == null || !r.servicePrincipalClientId.equals(release.path("servicePrincipalClientId").textValue())
                || h.createQuery("""
                        SELECT id FROM ws_principal WHERE tenant=:tenant AND id=:principal
                            AND oauth_client_id=:client AND kind='SERVICE_PRINCIPAL' AND status='ACTIVE' FOR SHARE
                        """).bind("tenant", r.tenant).bind("principal", principal).bind("client", r.servicePrincipalClientId)
                .mapTo(String.class).findOne().isEmpty()) {
            throw WorkspaceApiException.forbidden("QUALITY_RECEIPT_FORBIDDEN", "当前执行身份与发布版本不符或已失效");
        }
        verifyDispatch(r, run, dag);
        if ("REPAIR".equals(run.get("trigger_type"))) {
            // Historical receipts remain retryable after termination. Only executed nodes may report.
            boolean included = h.createQuery("""
                            SELECT EXISTS (SELECT 1 FROM ws_job_repair
                                WHERE repair_run_id=:run AND jsonb_exists(effective_keys, :task))
                            """).bind("run", r.runId).bind("task", r.taskKey).mapTo(Boolean.class).one();
            if (!included) throw mismatch();
        }
        JsonNode retries = release.path("maxRetries");
        if (!retries.isIntegralNumber() || !retries.canConvertToInt() || retries.intValue() < 0 || retries.intValue() > 5) {
            throw mismatch();
        }
        return new Verified(principal, verifyRule(r, release), retries.intValue() + 1);
    }

    private static void verifyDispatch(Target r, Map<String, Object> run, String dag)
    {
        String status = str(run.get("status"));
        JsonNode results = WorkspaceJson.tryParse(str(run.get("task_results_json")));
        JsonNode task = results == null ? null : results.path(0);
        String state = task == null ? "" : task.path("airflowState").asText("");
        if ("QUEUED".equals(status) || ("RUNNING".equals(status) && (state.isBlank() || "unknown".equals(state)))) {
            throw new WorkspaceApiException(409, "QUALITY_RUN_NOT_READY", "尚未确认调度投递，请稍后重新回传质量结果");
        }
        boolean confirmed = switch (status) {
            case "RUNNING" -> "running".equals(state) || "queued".equals(state);
            case "SUCCEEDED" -> "success".equals(state);
            case "FAILED" -> "failed".equals(state) && (!task.has("error") || task.has("bundleVersion"));
            default -> false;
        };
        if (!confirmed || !results.isArray() || results.size() != 1 || !status.equals(task.path("status").textValue())
                || !"AIRFLOW3".equals(task.path("scheduler").textValue())
                || !r.approvalId.equals(task.path("approvalId").textValue())
                || !r.payloadSha256.equals(task.path("payloadSha256").textValue())
                || !dag.equals(task.path("airflowDagId").textValue())) throw mismatch();
        String sourceRun = task.path("airflowRunId").textValue();
        boolean matches = "SCHEDULED".equals(run.get("trigger_type"))
                ? ScheduledRunRegistry.matches(r.tenant, r.jobId, r.runId, sourceRun)
                : ("uqp_" + r.runId).equals(sourceRun);
        if (!matches) throw mismatch();
    }

    private static JsonNode verifyRule(Target r, JsonNode release)
    {
        JsonNode tasks = release.path("tasks");
        JobGraph graph;
        try {
            graph = JobGraph.parse(tasks);
        }
        catch (WorkspaceApiException invalid) {
            throw mismatch();
        }
        if (!graph.explicit()) throw mismatch();
        for (JsonNode task : tasks) {
            if (!r.taskKey.equals(task.path("taskKey").textValue())) continue;
            if (!QualityBinding.valid(task)) throw mismatch();
            return task;
        }
        throw mismatch();
    }

    private static WorkspaceApiException mismatch()
    {
        return new WorkspaceApiException(409, "QUALITY_BINDING_MISMATCH", "无法核实已投递运行、审批版本或质量规则");
    }
}
