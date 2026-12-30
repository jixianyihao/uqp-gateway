package io.uqp.workspace.domain.engineering;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.domain.governance.ApprovalStore;
import io.uqp.workspace.domain.governance.HostedRelease;
import org.jdbi.v3.core.Jdbi;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static io.uqp.workspace.support.StoreSupport.toInstant;

/** Discover timetable runs and reconcile hosted runs. This worker cannot trigger, resume or retry a DAG. */
public final class HostedRunSync implements AutoCloseable
{
    private static final Logger log = LoggerFactory.getLogger(HostedRunSync.class);
    private final Jdbi db;
    private final AirflowClient airflow;
    private final RunnerCredentials credentials;
    private final JobNotificationDispatcher notifier;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("workspace-hosted-runs").factory());

    HostedRunSync(Jdbi db, AirflowClient airflow, RunnerCredentials credentials)
    {
        this(db, airflow, credentials, null);
    }

    HostedRunSync(Jdbi db, AirflowClient airflow, RunnerCredentials credentials, JobNotificationDispatcher notifier)
    {
        this.db = db;
        this.airflow = airflow;
        this.credentials = credentials;
        this.notifier = notifier;
    }

    void start()
    {
        worker.scheduleWithFixedDelay(() -> safely(this::refresh), 10, 60, TimeUnit.SECONDS);
    }

    @Override
    public void close()
    {
        worker.shutdownNow();
    }

    private static void safely(Runnable read)
    {
        try {
            read.run();
        }
        catch (RuntimeException error) {
            // Neither a transient error nor an unverified response is a job failure.
            log.warn("Hosted run reconciliation deferred ({})", error.getClass().getSimpleName());
        }
    }

    static String dagId(String tenant, String job, String approval, String sha)
    {
        return "uqp_" + ApprovalStore.sha256Hex(tenant + "/" + job + "/" + approval + "/" + sha).substring(0, 32);
    }

    static String runId(String tenant, String job, String dag, String source)
    {
        return "run-" + ApprovalStore.sha256Hex(WorkspaceJson.write(List.of(tenant, job, dag, source))).substring(0, 36);
    }

    record Run(String dag, String source, String state, Instant start, Instant end, Instant intervalEnd, String triggerType)
    {
        String id(String tenant, String job)
        {
            return runId(tenant, job, dag, source);
        }

        String status()
        {
            return end == null ? "RUNNING" : "success".equals(state) ? "SUCCEEDED" : "FAILED";
        }

        long duration()
        {
            return end == null ? 0 : Duration.between(start, end).toMillis();
        }
    }

    static Run validate(String dag, JsonNode row)
    {
        String source = row.path("dag_run_id").asText("");
        String state = row.path("state").asText("");
        JsonNode conf = row.path("conf");
        boolean scheduledRun = source.matches("scheduled__[A-Za-z0-9_.~:+-]{1,239}")
                && "scheduled".equals(row.path("run_type").textValue())
                && "timetable".equals(row.path("triggered_by").textValue());
        boolean assetRun = source.matches("asset_triggered__[A-Za-z0-9_.~:+-]{1,239}")
                && "asset_triggered".equals(row.path("run_type").textValue())
                && "asset".equals(row.path("triggered_by").textValue());
        boolean backfillRun = source.matches("backfill__[A-Za-z0-9_.~:+-]{1,239}")
                && "backfill".equals(row.path("run_type").textValue());
        if (!dag.equals(row.path("dag_id").textValue()) || (!scheduledRun && !assetRun && !backfillRun)
                || (!backfillRun && !(conf.isNull() || conf.isObject() && conf.isEmpty()))
                || !List.of("running", "success", "failed").contains(state)) return null;
        try {
            Instant start = Instant.parse(row.path("start_date").asText(""));
            Instant interval;
            if (row.path("data_interval_end").isTextual()) {
                interval = Instant.parse(row.path("data_interval_end").asText(""));
            }
            else if (assetRun || backfillRun) {
                interval = row.path("logical_date").isTextual() ? Instant.parse(row.path("logical_date").asText("")) : start;
            }
            else {
                return null;
            }
            Instant end = row.path("end_date").isNull() ? null : Instant.parse(row.path("end_date").asText(""));
            if ((end == null) != "running".equals(state) || (end != null && end.isBefore(start))) return null;
            String trigger = assetRun ? "ASSET" : (backfillRun ? "BACKFILL" : "SCHEDULED");
            return new Run(dag, source, state, start, end, interval, trigger);
        }
        catch (DateTimeParseException invalid) {
            return null;
        }
    }

    /**
     * Ingests a real-time scalar lifecycle event pushed by {@code integrations/airflow/uqp_listener.py}.
     * Supports both UQP-managed per-job DAGs and tenant-bound external Airflow 3 DAGs, updating
     * {@code ws_job_run} idempotently and firing terminal Webhook notifications immediately.
     */
    static Map<String, Object> ingestListenerEvent(
            Jdbi db,
            JobNotificationDispatcher notifier,
            String tenant,
            String servicePrincipalClientId,
            String dagId,
            String dagRunId,
            String eventType,
            String runType,
            String state,
            String taskId,
            int tryNumber,
            double durationSec,
            Instant start,
            Instant end,
            Instant intervalEnd)
    {
        if (db == null || tenant == null || tenant.isBlank() || dagId == null || dagId.isBlank() || dagRunId == null || dagRunId.isBlank()) {
            return Map.of("accepted", false, "reason", "invalid_event");
        }
        String normalizedState = state == null ? "" : state.trim().toLowerCase();
        String runStatus = switch (normalizedState) {
            case "success" -> "SUCCEEDED";
            case "failed" -> "FAILED";
            case "queued", "running", "up_for_retry", "restarting" -> "RUNNING";
            default -> "";
        };
        if (runStatus.isEmpty()) {
            return Map.of("accepted", false, "reason", "ignored_state");
        }
        String triggerType = classifyTrigger(dagRunId, runType);
        Instant effectiveStart = start != null ? start : Instant.now();
        Instant effectiveEnd = ("SUCCEEDED".equals(runStatus) || "FAILED".equals(runStatus))
                ? (end != null ? end : Instant.now()) : null;
        long durationMs = effectiveEnd != null ? Math.max(0L, Duration.between(effectiveStart, effectiveEnd).toMillis()) : 0L;

        // Locate matching job in this tenant: either an external bound DAG or an approved managed DAG.
        var target = db.withHandle(h -> {
            var ext = h.createQuery("""
                            SELECT id, name, 'EXTERNAL' AS kind, approved_approval_id, approved_payload_sha256,
                                   '' AS sp_client
                            FROM ws_job
                            WHERE tenant = :t AND job_source = 'AIRFLOW_EXTERNAL' AND external_dag_id = :dag
                            """).bind("t", tenant).bind("dag", dagId).mapToMap().findOne();
            if (ext.isPresent()) return ext.get();
            var jobs = h.createQuery("""
                            SELECT j.id, j.name, 'HOSTED' AS kind, j.approved_approval_id, j.approved_payload_sha256,
                                   COALESCE(p.oauth_client_id, '') AS sp_client
                            FROM ws_job j
                            LEFT JOIN ws_principal p ON p.tenant = j.tenant AND p.id = j.service_principal_id
                            WHERE j.tenant = :t AND j.approved_approval_id IS NOT NULL AND j.approved_payload_sha256 IS NOT NULL
                            """).bind("t", tenant).mapToMap().list();
            for (var row : jobs) {
                String expected = dagId(tenant, String.valueOf(row.get("id")),
                        String.valueOf(row.get("approved_approval_id")),
                        String.valueOf(row.get("approved_payload_sha256")));
                if (dagId.equals(expected)) {
                    return row;
                }
            }
            return null;
        });
        if (target == null) {
            return Map.of("accepted", false, "reason", "unmatched_dag");
        }
        String jobId = String.valueOf(target.get("id"));
        String jobName = String.valueOf(target.get("name"));
        boolean isExternal = "EXTERNAL".equals(target.get("kind"));
        if (!isExternal) {
            String boundClient = String.valueOf(target.getOrDefault("sp_client", ""));
            if (servicePrincipalClientId == null || servicePrincipalClientId.isBlank() || !boundClient.equals(servicePrincipalClientId)) {
                return Map.of("accepted", false, "reason", "principal_mismatch");
            }
        }
        String localRunId = dagRunId.startsWith("uqp_run-")
                ? dagRunId.substring(4)
                : runId(tenant, jobId, dagId, dagRunId);

        if ("TASK_INSTANCE".equalsIgnoreCase(eventType)) {
            if (taskId == null || taskId.isBlank()) {
                return Map.of("accepted", false, "reason", "missing_task_id");
            }
            db.useTransaction(h -> {
                var existing = h.createQuery("SELECT task_results_json FROM ws_job_run WHERE tenant=:t AND job_id=:j AND id=:id FOR UPDATE")
                        .bind("t", tenant).bind("j", jobId).bind("id", localRunId)
                        .mapTo(String.class).findOne().orElse(null);
                if (existing == null) return;
                JsonNode arr = WorkspaceJson.tryParse(existing);
                List<Map<String, Object>> tasks = new ArrayList<>();
                boolean updatedTask = false;
                if (arr != null && arr.isArray()) {
                    for (JsonNode n : arr) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> m = WorkspaceJson.MAPPER.convertValue(n, LinkedHashMap.class);
                        if (taskId.equals(m.get("taskKey")) || taskId.equals(m.get("taskName"))) {
                            m.put("status", runStatus);
                            m.put("airflowState", normalizedState);
                            m.put("attempts", Math.max(1, tryNumber));
                            m.put("durationMs", Math.max(0L, Math.round(durationSec * 1000.0)));
                            updatedTask = true;
                        }
                        tasks.add(m);
                    }
                }
                if (!updatedTask) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("taskKey", taskId.startsWith("node_") ? taskId.substring(5) : taskId);
                    item.put("taskName", taskId);
                    item.put("scheduler", isExternal ? "AIRFLOW_EXTERNAL" : "AIRFLOW3");
                    item.put("airflowDagId", dagId);
                    item.put("airflowRunId", dagRunId);
                    item.put("airflowState", normalizedState);
                    item.put("status", runStatus);
                    item.put("attempts", Math.max(1, tryNumber));
                    item.put("durationMs", Math.max(0L, Math.round(durationSec * 1000.0)));
                    tasks.add(item);
                }
                h.createUpdate("UPDATE ws_job_run SET task_results_json=:tr WHERE tenant=:t AND job_id=:j AND id=:id")
                        .bind("tr", WorkspaceJson.write(tasks)).bind("t", tenant).bind("j", jobId).bind("id", localRunId).execute();
            });
            return Map.of("accepted", true, "runId", localRunId, "eventType", "TASK_INSTANCE");
        }

        boolean[] becameTerminal = {false};
        db.useTransaction(h -> {
            if (h.createQuery("SELECT id FROM ws_job WHERE tenant=:t AND id=:j FOR UPDATE")
                    .bind("t", tenant).bind("j", jobId).mapTo(String.class).findOne().isEmpty()) {
                return;
            }
            var prevRow = h.createQuery("SELECT status, task_results_json FROM ws_job_run WHERE tenant=:t AND job_id=:j AND id=:id")
                    .bind("t", tenant).bind("j", jobId).bind("id", localRunId).mapToMap().findOne().orElse(null);
            String prevStatus = prevRow == null ? null : String.valueOf(prevRow.get("status"));

            Map<String, Object> receipt = new LinkedHashMap<>();
            receipt.put("taskName", isExternal ? "外部 Airflow DAG"
                    : ("BACKFILL".equals(triggerType) ? "Airflow 原生补数"
                    : "ASSET".equals(triggerType) ? "Airflow 表更新触发"
                    : "MANUAL".equals(triggerType) ? "Airflow 手工运行" : "Airflow 定时运行"));
            receipt.put("scheduler", isExternal ? "AIRFLOW_EXTERNAL" : "AIRFLOW3");
            if (!isExternal) {
                receipt.put("hosted", true);
                if ("MANUAL".equals(triggerType)) {
                    receipt.put("perJobHosted", true);
                }
                receipt.put("approvalId", String.valueOf(target.get("approved_approval_id")));
                receipt.put("payloadSha256", String.valueOf(target.get("approved_payload_sha256")));
                receipt.put("servicePrincipalClientId", String.valueOf(target.get("sp_client")));
            }
            receipt.put("airflowDagId", dagId);
            receipt.put("airflowRunId", dagRunId);
            receipt.put("airflowState", normalizedState);
            receipt.put("status", runStatus);
            receipt.put("durationMs", durationMs);
            if (intervalEnd != null) {
                receipt.put("intervalEnd", intervalEnd.toString());
            }

            if (prevStatus == null) {
                h.createUpdate("""
                                INSERT INTO ws_job_run (id, tenant, job_id, job_name, trigger_type, triggered_by,
                                    status, started_at, finished_at, duration_ms, task_results_json)
                                VALUES (:id, :t, :j, :name, :trig, 'airflow', :st, :start, :finish, :dur, :tr)
                                ON CONFLICT (id) DO NOTHING
                                """)
                        .bind("id", localRunId).bind("t", tenant).bind("j", jobId).bind("name", jobName)
                        .bind("trig", triggerType).bind("st", runStatus)
                        .bind("start", effectiveStart.atOffset(ZoneOffset.UTC))
                        .bind("finish", effectiveEnd == null ? null : effectiveEnd.atOffset(ZoneOffset.UTC))
                        .bind("dur", durationMs).bind("tr", WorkspaceJson.write(List.of(receipt))).execute();
                EngineeringStore.refreshSummary(h, tenant, jobId, localRunId);
                becameTerminal[0] = effectiveEnd != null;
            }
            else if ("RUNNING".equals(prevStatus) && effectiveEnd != null) {
                // Preserve per-task entries and manual/perJobHosted/businessDate/parameters metadata recorded at start.
                List<Map<String, Object>> mergedTasks = new ArrayList<>();
                JsonNode existingArr = WorkspaceJson.tryParse(prevRow.get("task_results_json") == null ? "" : String.valueOf(prevRow.get("task_results_json")));
                if (existingArr != null && existingArr.isArray() && !existingArr.isEmpty()) {
                    for (int idx = 0; idx < existingArr.size(); idx++) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> existingItem = WorkspaceJson.MAPPER.convertValue(existingArr.get(idx), LinkedHashMap.class);
                        if (idx == 0) {
                            Map<String, Object> updatedHead = new LinkedHashMap<>(existingItem);
                            updatedHead.put("airflowState", normalizedState);
                            updatedHead.put("status", runStatus);
                            updatedHead.put("durationMs", durationMs);
                            if (intervalEnd != null && !updatedHead.containsKey("intervalEnd")) {
                                updatedHead.put("intervalEnd", intervalEnd.toString());
                            }
                            mergedTasks.add(updatedHead);
                        }
                        else {
                            mergedTasks.add(existingItem);
                        }
                    }
                }
                else {
                    mergedTasks.add(receipt);
                }
                int updated = h.createUpdate("""
                                UPDATE ws_job_run
                                SET status = :st, finished_at = :finish,
                                    duration_ms = GREATEST(duration_ms, :dur),
                                    task_results_json = :tr
                                WHERE tenant = :t AND job_id = :j AND id = :id AND status = 'RUNNING'
                                """)
                        .bind("st", runStatus).bind("finish", effectiveEnd.atOffset(ZoneOffset.UTC))
                        .bind("dur", durationMs).bind("tr", WorkspaceJson.write(mergedTasks))
                        .bind("t", tenant).bind("j", jobId).bind("id", localRunId).execute();
                if (updated == 1) {
                    EngineeringStore.refreshSummary(h, tenant, jobId, localRunId);
                    becameTerminal[0] = true;
                }
            }
        });
        if (becameTerminal[0] && notifier != null) {
            notifier.onRunTerminal(tenant, jobId, localRunId, runStatus, triggerType, isExternal ? "AIRFLOW_EXTERNAL" : "AIRFLOW3", durationMs);
        }
        return Map.of("accepted", true, "runId", localRunId, "status", runStatus, "eventType", "DAG_RUN");
    }

    private static String classifyTrigger(String dagRunId, String runType)
    {
        if (dagRunId.startsWith("backfill__") || "backfill".equalsIgnoreCase(runType)) return "BACKFILL";
        if (dagRunId.startsWith("asset_triggered__") || "asset_triggered".equalsIgnoreCase(runType)) return "ASSET";
        if (dagRunId.startsWith("scheduled__") || "scheduled".equalsIgnoreCase(runType)) return "SCHEDULED";
        return "MANUAL";
    }

    void refresh()
    {
        // A dispatched run may belong to a previous approval or a now-paused job.
        var pending = db.withHandle(h -> h.createQuery("""
                        SELECT id,tenant,job_id,trigger_type,triggered_by,started_at,task_results_json FROM ws_job_run
                        WHERE git_release_id IS NULL AND status='RUNNING' AND task_results_json LIKE '%"hosted"%'
                        """).mapToMap().list());
        for (var row : pending) safely(() -> finish(row));
        if (airflow.allowExternalDagBinding()) {
            var pendingExternalJobs = db.withHandle(h -> h.createQuery("""
                            SELECT DISTINCT j.tenant, j.id, j.name, j.external_dag_id
                            FROM ws_job j
                            JOIN ws_job_run r ON r.tenant = j.tenant AND r.job_id = j.id
                            WHERE j.job_source = 'AIRFLOW_EXTERNAL' AND j.external_dag_id IS NOT NULL AND r.status = 'RUNNING'
                            """).mapToMap().list());
            EngineeringStore extStore = new EngineeringStore(db);
            for (var extJob : pendingExternalJobs) {
                safely(() -> {
                    String t = String.valueOf(extJob.get("tenant"));
                    String jid = String.valueOf(extJob.get("id"));
                    String jname = String.valueOf(extJob.get("name"));
                    String extDag = String.valueOf(extJob.get("external_dag_id"));
                    extStore.syncExternalDagRuns(t, jid, jname, extDag, airflow.listExternalDagRuns(extDag, 30));
                });
            }
        }
        for (var scope : credentials.principals()) {
            var releases = EngineeringStore.hostedReleases(db, scope.tenant(), scope.client(), airflow.defaultDagId());
            for (var release : releases) {
                if (release.enabled() && (!release.scheduleCron().isBlank() || release.hasAssetTrigger())) {
                    safely(() -> discover(release));
                }
            }
        }
    }

    private void discover(HostedRelease release)
    {
        String tenant = release.tenant();
        String job = release.jobId();
        String dag = dagId(tenant, job, release.approvalId(), release.payloadSha256());
        // Overlap the two most recent pages so an outage or a skipped poll can heal on the next read.
        var runs = new ArrayList<Run>();
        for (int offset = 0; offset < 200; ) {
            var page = airflow.hostedRuns(dag, null, offset);
            var rows = page.get("dag_runs");
            if (rows.isEmpty() || rows.size() > 100) break;
            for (var row : rows) {
                var run = validate(dag, row);
                if (run != null) runs.add(run);
            }
            offset += rows.size();
            if (offset >= page.path("total_entries").asInt(offset)) break;
        }
        if (runs.isEmpty()) return;
        Integer shift = JobBusinessDate.offset(WorkspaceJson.MAPPER.valueToTree(release.tasks()));
        var newlyRecorded = new ArrayList<Run>();
        db.useTransaction(h -> {
            var known = h.createQuery("SELECT id FROM ws_job_run WHERE tenant=:t AND job_id=:j AND id IN (<ids>)")
                    .bind("t", tenant).bind("j", job)
                    .bindList("ids", runs.stream().map(r -> r.id(tenant, job)).toList())
                    .mapTo(String.class).collect(Collectors.toSet());
            runs.removeIf(run -> known.contains(run.id(tenant, job)));
            if (runs.isEmpty()) return;
            // Never trust a stale discovery if the job changed during the Airflow GET.
            var current = EngineeringStore.hostedReleases(h, tenant, release.servicePrincipalClientId(), release.dagId(), job);
            if (current.size() != 1 || !release.equals(current.getFirst())) return;
            for (Run run : runs) {
                Map<String, Object> task = new LinkedHashMap<>();
                task.put("taskName", "BACKFILL".equals(run.triggerType()) ? "Airflow 原生补数"
                        : ("ASSET".equals(run.triggerType()) ? "Airflow 表更新触发" : "Airflow 定时运行"));
                task.put("hosted", true);
                task.put("scheduler", "AIRFLOW3");
                task.put("status", run.status());
                task.put("approvalId", release.approvalId());
                task.put("payloadSha256", release.payloadSha256());
                task.put("servicePrincipalClientId", release.servicePrincipalClientId());
                task.put("airflowDagId", dag);
                task.put("airflowRunId", run.source());
                task.put("airflowState", run.state());
                task.put("intervalEnd", run.intervalEnd().toString());
                if (shift != null) task.put("businessDate",
                        run.intervalEnd().atZone(ZoneId.of(release.timezone())).toLocalDate().plusDays(shift).toString());
                String id = run.id(tenant, job);
                int created = h.createUpdate("""
                                INSERT INTO ws_job_run (id,tenant,job_id,job_name,trigger_type,triggered_by,
                                    status,started_at,finished_at,duration_ms,task_results_json)
                                SELECT :id,tenant,id,name,:trigger,'airflow',:state,:start,:finish,:duration,:receipt
                                FROM ws_job WHERE tenant=:tenant AND id=:job
                                ON CONFLICT (id) DO NOTHING
                                """)
                        .bind("tenant", tenant).bind("job", job).bind("id", id).bind("trigger", run.triggerType())
                        .bind("state", run.status())
                        .bind("start", run.start().atOffset(ZoneOffset.UTC))
                        .bind("finish", run.end() == null ? null : run.end().atOffset(ZoneOffset.UTC))
                        .bind("duration", run.duration()).bind("receipt", WorkspaceJson.write(List.of(task))).execute();
                if (created == 1) {
                    EngineeringStore.refreshSummary(h, tenant, job, id);
                    newlyRecorded.add(run);
                }
            }
        });
        if (notifier != null) {
            for (Run run : newlyRecorded) {
                String id = run.id(tenant, job);
                if (run.end() != null) {
                    notifier.onRunTerminal(tenant, job, id, run.status(), run.triggerType(), "AIRFLOW3", run.duration());
                }
                else if (run.start() != null) {
                    long elapsed = Math.max(0L, Duration.between(run.start(), Instant.now()).toMillis());
                    notifier.checkRunningDurationWarning(tenant, job, id, run.triggerType(), "AIRFLOW3", elapsed);
                }
            }
        }
    }

    private void finish(Map<String, Object> row)
    {
        String tenant = (String) row.get("tenant");
        String job = (String) row.get("job_id");
        String raw = (String) row.get("task_results_json");
        var tasks = WorkspaceJson.tryParse(raw);
        if (tasks == null || !tasks.isArray() || tasks.isEmpty() || !(tasks.get(0) instanceof ObjectNode task)) return;
        if (!task.path("hosted").booleanValue() || !"RUNNING".equals(task.path("status").textValue())
                || !credentials.configured(tenant, task.path("servicePrincipalClientId").textValue())) return;
        String shared = airflow.defaultDagId();
        var binding = db.withHandle(h -> HostedLogBinding.from(h, row, task, shared));
        var remote = airflow.hostedRun(binding);
        String state = (String) remote.get("state");
        Instant start = toInstant(row.get("started_at"));
        String runId = (String) row.get("id");
        String triggerType = (String) row.get("trigger_type");
        if (!"success".equals(state) && !"failed".equals(state)) {
            if (notifier != null && start != null) {
                long elapsed = Math.max(0L, Duration.between(start, Instant.now()).toMillis());
                notifier.checkRunningDurationWarning(tenant, job, runId, triggerType, "AIRFLOW3", elapsed);
            }
            return;
        }
        String status = "success".equals(state) ? "SUCCEEDED" : "FAILED";
        Instant end = Instant.parse((String) remote.get("endDate"));
        if (start == null || end.isBefore(start)) return;
        long duration = Duration.between(start, end).toMillis();
        task.put("status", status).put("airflowState", state).put("durationMs", duration);
        int updated = db.inTransaction(h -> {
            // Match EngineeringStore.updateActiveRun: a synchronous poll can finish this same run concurrently.
            if (h.createQuery("SELECT id FROM ws_job WHERE tenant=:tenant AND id=:job FOR UPDATE")
                    .bind("tenant", tenant).bind("job", job).mapTo(String.class).findOne().isEmpty()) return 0;
            if (!binding.equals(HostedLogBinding.from(h, row, task, shared))) return 0;
            int changed = h.createUpdate("""
                            UPDATE ws_job_run SET status=:state, finished_at=:finish, duration_ms=:elapsed, task_results_json=:receipt
                            WHERE id=:id AND tenant=:tenant AND job_id=:job AND status='RUNNING' AND started_at=:start
                              AND trigger_type=:trigger AND triggered_by=:actor AND git_release_id IS NULL AND task_results_json=:prior
                            """)
                    .bind("id", runId).bind("tenant", tenant).bind("job", job).bind("prior", raw)
                    .bind("trigger", triggerType).bind("actor", row.get("triggered_by"))
                    .bind("start", start.atOffset(ZoneOffset.UTC)).bind("finish", end.atOffset(ZoneOffset.UTC))
                    .bind("state", status).bind("elapsed", duration).bind("receipt", WorkspaceJson.write(tasks)).execute();
            if (changed == 1) EngineeringStore.refreshSummary(h, tenant, job, runId);
            return changed;
        });
        if (updated == 1 && notifier != null) {
            notifier.onRunTerminal(tenant, job, runId, status, triggerType, "AIRFLOW3", duration);
        }
    }
}
