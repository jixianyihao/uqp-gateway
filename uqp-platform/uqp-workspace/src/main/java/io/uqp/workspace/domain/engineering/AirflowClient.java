package io.uqp.workspace.domain.engineering;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceConfig.AirflowConfig;
import io.uqp.workspace.WorkspaceJson;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Shared runner client for the Apache Airflow 3.4.1 REST API.
 * Delegates all scheduled & orchestrated DAG runs, pause/unpause, task instance states, and real task logs
 * from {@code uqp-workspace} to Apache Airflow (isolated {@code uqp_airflow} metadata database).
 */
public final class AirflowClient
{
    private static final Duration TIMEOUT = Duration.ofSeconds(15);

    private final AirflowConfig config;
    private final HttpClient http;
    private String bearerHeader;

    public AirflowClient(AirflowConfig config, HttpClient http)
    {
        this.config = config == null ? AirflowConfig.DISABLED : config;
        this.http = http;
        if (this.config.enabled() && (http == null || http.followRedirects() != HttpClient.Redirect.NEVER
                || http.authenticator().isPresent() || http.cookieHandler().isPresent()
                || !safeUrl(this.config.url()) || (!publicUrl().isBlank() && !safeUrl(publicUrl()))
                || !validTaskId(defaultDagId()))) {
            throw new IllegalArgumentException("Invalid Airflow 3.4.1 shared runner endpoint, HTTP client or DAG");
        }
    }

    private static boolean safeUrl(String value)
    {
        try {
            URI uri = URI.create(value);
            return ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null && uri.getUserInfo() == null && uri.getQuery() == null && uri.getFragment() == null;
        }
        catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static boolean validTaskId(String id)
    {
        return id != null && id.matches("[a-zA-Z0-9_.-]{1,250}") && !".".equals(id) && !"..".equals(id);
    }

    private String dagPath(String dagId)
    {
        if (!defaultDagId().equals(dagId)) {
            throw WorkspaceApiException.forbidden("AIRFLOW_DAG_NOT_ALLOWED", "仅可访问已配置的 Airflow DAG");
        }
        return "/api/v2/dags/" + encode(dagId);
    }

    private String runPath(String dag, String runId)
    {
        if (runId == null || !runId.matches("[A-Za-z0-9_.:+-]{1,250}")
                || runId.equals(".") || runId.equals("..")) {
            throw WorkspaceApiException.badRequest("AIRFLOW_INVALID_RUN_ID", "Airflow 运行 ID 无效");
        }
        return dagPath(dag) + "/dagRuns/" + encode(runId);
    }

    public boolean isEnabled()
    {
        return config.enabled();
    }

    public boolean allowExternalDagBinding()
    {
        return isEnabled() && config.allowExternalDagBinding();
    }

    public static boolean isValidDagId(String id)
    {
        return validTaskId(id);
    }

    public boolean isInternalUqpDag(String dagId)
    {
        if (dagId == null || dagId.isBlank()) {
            return false;
        }
        return defaultDagId().equals(dagId) || dagId.matches("uqp_[0-9a-f]{32}");
    }

    private String externalDagPath(String dagId)
    {
        requireEnabled();
        if (!config.allowExternalDagBinding()) {
            throw WorkspaceApiException.forbidden("EXTERNAL_DAG_DISABLED", "当前环境未开启外部 Airflow DAG 纳管");
        }
        if (!validTaskId(dagId) || isInternalUqpDag(dagId)) {
            throw WorkspaceApiException.badRequest("INVALID_EXTERNAL_DAG_ID", "外部 Airflow DAG ID 无效或指向平台内部托管 DAG");
        }
        return "/api/v2/dags/" + encode(dagId);
    }

    private String managedPerJobDagPath(String dagId)
    {
        requireEnabled();
        if (dagId == null || !dagId.matches("uqp_[0-9a-f]{32}")) {
            throw WorkspaceApiException.badRequest("INVALID_HOSTED_DAG_ID", "无效的托管作业 DAG 标识");
        }
        return "/api/v2/dags/" + encode(dagId);
    }

    private String anyAllowedDagPath(String dagId)
    {
        if (dagId != null && dagId.matches("uqp_[0-9a-f]{32}")) {
            return managedPerJobDagPath(dagId);
        }
        return externalDagPath(dagId);
    }

    private static void validateRunIdValue(String runId)
    {
        if (runId == null || !runId.matches("[A-Za-z0-9_.~:+-]{1,250}")
                || runId.equals(".") || runId.equals("..")) {
            throw WorkspaceApiException.badRequest("AIRFLOW_INVALID_RUN_ID", "Airflow 运行 ID 无效");
        }
    }

    public String defaultDagId()
    {
        return config.defaultDagId() == null || config.defaultDagId().isBlank() ? "uqp_workspace_runner" : config.defaultDagId();
    }

    public String publicUrl()
    {
        return config.publicUrl() == null ? "" : config.publicUrl();
    }

    public Map<String, Object> status()
    {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", isEnabled());
        out.put("defaultDagId", defaultDagId());
        out.put("publicUrl", publicUrl());
        if (!isEnabled()) {
            out.put("healthy", false);
            out.put("message", "未配置 Apache Airflow 调度器地址");
            return out;
        }
        try {
            HttpResponse<String> resp = send("GET", "/api/v2/monitor/health", null, "application/json");
            JsonNode body = WorkspaceJson.tryParse(resp.body());
            String dbStatus = body != null ? body.path("metadatabase").path("status").asText("unknown") : "unknown";
            String schedStatus = body != null ? body.path("scheduler").path("status").asText("unknown") : "unknown";
            boolean healthy = resp.statusCode() == 200 && "healthy".equalsIgnoreCase(dbStatus) && "healthy".equalsIgnoreCase(schedStatus);
            out.put("healthy", healthy);
            out.put("metadatabase", dbStatus);
            out.put("scheduler", schedStatus);
            out.put("dagCount", listDags().size());
        }
        catch (Exception e) {
            out.put("healthy", false);
            out.put("error", "无法核实 Airflow 调度器状态");
        }
        return out;
    }

    public List<Map<String, Object>> listDags()
    {
        if (!isEnabled()) {
            return List.of();
        }
        JsonNode dag = readConfiguredDag();
        return List.of(Map.of(
                "dagId", defaultDagId(),
                "description", dag.path("description").asText(""),
                "isPaused", dag.path("is_paused").booleanValue(),
                "isActive", active(dag),
                "schedule", dag.path("timetable_summary").asText("按需触发")));
    }

    private static boolean active(JsonNode dag)
    {
        // A draining DAG can finish old work but cannot accept a new shared-runner request.
        return !dag.path("is_stale").booleanValue() && !dag.path("has_import_errors").booleanValue()
                && (!dag.has("scheduling_state") || "active".equals(dag.path("scheduling_state").textValue()));
    }

    private JsonNode readConfiguredDag()
    {
        HttpResponse<String> resp = send("GET", dagPath(defaultDagId()), null, "application/json");
        JsonNode dag = WorkspaceJson.tryParse(resp.body());
        if (resp.statusCode() != 200 || dag == null || !defaultDagId().equals(dag.path("dag_id").textValue())
                || !dag.path("is_paused").isBoolean()
                || !dag.path("is_stale").isBoolean() || !dag.path("has_import_errors").isBoolean()) {
            throw new WorkspaceApiException(502, "AIRFLOW_DAG_UNVERIFIED", "无法确认已配置的 Airflow DAG 状态");
        }
        return dag;
    }

    void setPaused(boolean paused)
    {
        requireEnabled();
        HttpResponse<String> resp = send("PATCH", dagPath(defaultDagId()),
                WorkspaceJson.write(Map.of("is_paused", paused)), "application/json");
        JsonNode dag = WorkspaceJson.tryParse(resp.body());
        if (resp.statusCode() != 200 || dag == null || !defaultDagId().equals(dag.path("dag_id").textValue())
                || !dag.path("is_paused").isBoolean() || dag.path("is_paused").booleanValue() != paused) {
            throw new WorkspaceApiException(502, "AIRFLOW_ERROR", "Airflow 未确认 DAG 状态变更，请核对实际状态");
        }
    }

    public Map<String, Object> triggerDagRun(String dagId, String dagRunId, Map<String, Object> conf)
    {
        return triggerDagRun(dagId, dagRunId, conf, false);
    }

    private Map<String, Object> triggerDagRun(String dagId, String dagRunId, Map<String, Object> conf, boolean hosted)
    {
        requireEnabled();
        String target = defaultDagId();
        if (!target.equals(dagId)) {
            throw WorkspaceApiException.forbidden("AIRFLOW_DAG_NOT_ALLOWED", "仅可触发已配置的 Airflow DAG");
        }
        // A submission must never change a shared scheduler's maintenance state.
        JsonNode dag = readConfiguredDag();
        if (dag.path("is_paused").booleanValue() || !active(dag)) {
            throw new WorkspaceApiException(409, "AIRFLOW_DAG_UNAVAILABLE", "Airflow DAG 已暂停或未启用，本次未提交");
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        if (dagRunId != null && !dagRunId.isBlank()) {
            payload.put("dag_run_id", dagRunId);
        }
        payload.put("logical_date", null); // Airflow 3.4.1 requires this field, and permits null for manual runs.
        payload.put("conf", conf == null ? Map.of() : conf);
        HttpResponse<String> resp;
        try {
            resp = send("POST", dagPath(target) + "/dagRuns", WorkspaceJson.write(payload), "application/json");
        }
        catch (WorkspaceApiException error) {
            if (hosted && ("AIRFLOW_UNREACHABLE".equals(error.code()) || "AIRFLOW_INTERRUPTED".equals(error.code()))) {
                return Map.of("state", "unknown");
            }
            throw error;
        }
        // A timeout, duplicate ID, or gateway error may follow an accepted POST. Only a verified GET may resolve it.
        if (hosted && (resp.statusCode() >= 500 || resp.statusCode() == 408 || resp.statusCode() == 409)) {
            return Map.of("state", "unknown");
        }
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new WorkspaceApiException(502, "AIRFLOW_TRIGGER_FAILED",
                    "触发 Airflow DAG [" + target + "] 失败（HTTP " + resp.statusCode() + "）");
        }
        return hosted ? Map.of("state", "unknown") : parseDagRun(target, dagRunId, WorkspaceJson.tryParse(resp.body()));
    }

    Map<String, Object> submitHosted(String dag, String source, Map<String, Object> conf, long timeoutMs)
    {
        var binding = new HostedLogBinding((String) conf.get("runId"), dag, source, null, null,
                WorkspaceJson.MAPPER.valueToTree(conf));
        var pending = triggerDagRun(dag, source, conf, true);
        try {
            return waitForState(() -> hostedRun(binding), timeoutMs);
        }
        catch (WorkspaceApiException unverified) {
            // Transfer polling to HostedRunSync. A GET failure is not an execution failure.
            return pending;
        }
    }

    public Map<String, Object> getDagRun(String dagId, String dagRunId)
    {
        requireEnabled();
        String target = (dagId == null || dagId.isBlank()) ? defaultDagId() : dagId.trim();
        HttpResponse<String> resp = send("GET", runPath(target, dagRunId),
                null, "application/json");
        if (resp.statusCode() != 200) {
            throw new WorkspaceApiException(502, "AIRFLOW_POLL_FAILED", "查询 Airflow DAG Run 失败（HTTP " + resp.statusCode() + "）");
        }
        return parseDagRun(target, dagRunId, WorkspaceJson.tryParse(resp.body()));
    }

    // Deliberately separate from dagPath(): only GET is allowed for a version-pinned timetable.
    JsonNode hostedRuns(String dagId, String scheduledRunId, int offset)
    {
        requireEnabled();
        String path = hostedPath(dagId, scheduledRunId, offset);
        var response = send("GET", path, null, "application/json");
        var body = response.statusCode() == 200 ? WorkspaceJson.tryParse(response.body()) : null;
        if (body == null || !body.isObject() || (scheduledRunId == null && !body.path("dag_runs").isArray())) {
            throw new WorkspaceApiException(502, "HOSTED_RUNS_UNAVAILABLE", "无法核实托管调度运行");
        }
        return body;
    }

    private static String hostedPath(String dagId, String scheduledRunId, int offset)
    {
        if (!dagId.matches("uqp_[0-9a-f]{32}") || offset < 0 ||
                (scheduledRunId != null && !scheduledRunId.matches("(?:scheduled|asset_triggered|backfill|manual|uqp_run-)__?[A-Za-z0-9_.~:+-]{1,239}")
                        && !scheduledRunId.matches("uqp_run-[A-Za-z0-9_-]{1,120}"))) {
            throw WorkspaceApiException.badRequest("INVALID_SCHEDULED_RUN", "无效的托管调度标识");
        }
        return "/api/v2/dags/" + dagId + "/dagRuns" + (scheduledRunId == null
                ? "?order_by=-start_date&limit=100&offset=" + offset : "/" + encode(scheduledRunId));
    }

    private String hostedPath(HostedLogBinding binding)
    {
        if (binding.dag().matches("uqp_[0-9a-f]{32}")) {
            return hostedPath(binding.dag(), binding.source(), 0);
        }
        return runPath(binding.dag(), binding.source());
    }

    Map<String, Object> hostedRun(HostedLogBinding binding)
    {
        requireEnabled();
        var response = send("GET", hostedPath(binding), null, "application/json");
        var body = response.statusCode() == 200 ? WorkspaceJson.tryParse(response.body()) : null;
        var run = parseDagRun(binding.dag(), binding.source(), body);
        binding.verify(body);
        return run;
    }

    Map<String, Object> hostedLogs(HostedLogBinding binding)
    {
        var run = hostedRun(binding);
        String path = hostedPath(binding);
        var tasks = taskInstances(path, binding.dag(), binding.source());
        for (var task : tasks) {
            int mapIdx = task.get("mapIndex") instanceof Number n ? n.intValue() : -1;
            try {
                task.put("log", taskLog(path, (String) task.get("taskId"), (Integer) task.get("tryNumber"), mapIdx));
            }
            catch (RuntimeException e) {
                task.put("log", "(日志拉取暂不可用：" + e.getMessage() + ")");
            }
        }
        return Map.of("runId", binding.runId(), "enabled", true, "dagId", binding.dag(),
                "dagRunId", binding.source(), "cachedLog", "", "state", run.get("state"),
                "airflowUiUrl", run.getOrDefault("airflowUiUrl", ""), "taskInstances", tasks);
    }

    public List<Map<String, Object>> listTaskInstances(String dagId, String dagRunId)
    {
        if (!isEnabled() || dagRunId == null || dagRunId.isBlank()) {
            return List.of();
        }
        String target = (dagId == null || dagId.isBlank()) ? defaultDagId() : dagId.trim();
        return taskInstances(runPath(target, dagRunId), target, dagRunId);
    }

    /* ==================== Self-Hosted Airflow 3.4.1: Per-Job Trigger, External DAGs & Native Backfills ==================== */

    /**
     * Triggers an existing per-job hosted DAG (registered by {@code uqp_dag_factory.py}) asynchronously.
     * Returns {@code null} when the per-job DAG has not been parsed by Airflow yet so callers can fall back cleanly.
     */
    public Map<String, Object> tryTriggerHostedPerJobDag(String dagId, String dagRunId, Map<String, Object> conf)
    {
        validateRunIdValue(dagRunId);
        String base = managedPerJobDagPath(dagId);
        HttpResponse<String> check;
        try {
            check = send("GET", base, null, "application/json");
        }
        catch (WorkspaceApiException error) {
            // Read-only existence probe failed before any POST; fall back to the configured shared DAG path.
            if ("AIRFLOW_UNREACHABLE".equals(error.code())) {
                return null;
            }
            throw error;
        }
        if (check.statusCode() == 404) {
            return null;
        }
        JsonNode dag = WorkspaceJson.tryParse(check.body());
        if (check.statusCode() != 200 || dag == null || !dagId.equals(dag.path("dag_id").textValue())) {
            return null;
        }
        if (dag.path("is_paused").booleanValue() || !active(dag)) {
            throw new WorkspaceApiException(409, "AIRFLOW_DAG_UNAVAILABLE", "托管 Airflow DAG 已暂停或未就绪，本次未提交");
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("dag_run_id", dagRunId);
        payload.put("logical_date", null);
        payload.put("conf", conf == null ? Map.of() : conf);
        HttpResponse<String> resp = send("POST", base + "/dagRuns", WorkspaceJson.write(payload), "application/json");
        if (resp.statusCode() == 409) {
            throw new WorkspaceApiException(409, "AIRFLOW_RUN_CONFLICT", "Airflow 运行记录已存在，请刷新核对");
        }
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new WorkspaceApiException(502, "AIRFLOW_TRIGGER_FAILED",
                    "触发托管 Airflow DAG [" + dagId + "] 失败（HTTP " + resp.statusCode() + "）");
        }
        return parseDagRun(dagId, dagRunId, WorkspaceJson.tryParse(resp.body()));
    }

    /** Discovers native external DAGs on the connected Airflow 3.4.1 instance (excluding internal UQP DAGs). */
    public List<Map<String, Object>> listExternalDags(String search, int limit)
    {
        requireEnabled();
        if (!config.allowExternalDagBinding()) {
            throw WorkspaceApiException.forbidden("EXTERNAL_DAG_DISABLED", "当前环境未开启外部 Airflow DAG 纳管");
        }
        int cap = Math.max(1, Math.min(limit, 200));
        StringBuilder path = new StringBuilder("/api/v2/dags?only_active=true&limit=").append(cap).append("&order_by=dag_id");
        if (search != null && !search.isBlank()) {
            String clean = search.trim();
            if (clean.length() > 100) clean = clean.substring(0, 100);
            path.append("&dag_id_pattern=").append(encode(clean));
        }
        HttpResponse<String> resp = send("GET", path.toString(), null, "application/json");
        JsonNode root = resp.statusCode() == 200 ? WorkspaceJson.tryParse(resp.body()) : null;
        if (root == null || !root.path("dags").isArray()) {
            throw new WorkspaceApiException(502, "AIRFLOW_DAGS_UNAVAILABLE", "无法读取 Airflow 3 DAG 列表（HTTP " + resp.statusCode() + "）");
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (JsonNode dag : root.get("dags")) {
            String dagId = dag.path("dag_id").asText("");
            if (dagId.isBlank() || isInternalUqpDag(dagId) || dag.path("is_stale").booleanValue()) {
                continue;
            }
            out.add(projectDagSummary(dag));
        }
        return out;
    }

    public Map<String, Object> getExternalDagDetail(String dagId)
    {
        String base = externalDagPath(dagId);
        HttpResponse<String> resp = send("GET", base, null, "application/json");
        if (resp.statusCode() == 404) {
            throw WorkspaceApiException.notFound("Airflow 中不存在 DAG：" + dagId);
        }
        JsonNode dag = resp.statusCode() == 200 ? WorkspaceJson.tryParse(resp.body()) : null;
        if (dag == null || !dagId.equals(dag.path("dag_id").textValue())) {
            throw new WorkspaceApiException(502, "AIRFLOW_DAG_UNVERIFIED", "无法核实外部 Airflow DAG [" + dagId + "]");
        }
        Map<String, Object> summary = projectDagSummary(dag);
        summary.put("tasks", listExternalDagTasks(dagId));
        return summary;
    }

    public List<Map<String, Object>> listExternalDagTasks(String dagId)
    {
        String base = externalDagPath(dagId);
        HttpResponse<String> resp = send("GET", base + "/tasks", null, "application/json");
        if (resp.statusCode() != 200) {
            return List.of();
        }
        JsonNode root = WorkspaceJson.tryParse(resp.body());
        if (root == null || !root.path("tasks").isArray()) {
            return List.of();
        }
        List<Map<String, Object>> tasks = new ArrayList<>();
        Map<String, List<String>> upstreamByTask = new LinkedHashMap<>();
        for (JsonNode t : root.get("tasks")) {
            String tid = t.path("task_id").asText("");
            if (tid.isBlank()) continue;
            upstreamByTask.putIfAbsent(tid, new ArrayList<>());
            if (t.path("downstream_task_ids").isArray()) {
                for (JsonNode ds : t.get("downstream_task_ids")) {
                    String downId = ds.asText("");
                    if (!downId.isBlank()) {
                        upstreamByTask.computeIfAbsent(downId, ignored -> new ArrayList<>()).add(tid);
                    }
                }
            }
        }
        for (JsonNode t : root.get("tasks")) {
            String tid = t.path("task_id").asText("");
            if (tid.isBlank()) continue;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("taskKey", tid);
            item.put("name", tid);
            item.put("operatorName", t.path("operator_name").asText(t.path("class_ref").path("class_name").asText("Operator")));
            item.put("triggerRule", t.path("trigger_rule").asText("all_success"));
            item.put("retries", t.path("retries").asInt(0));
            List<String> down = new ArrayList<>();
            if (t.path("downstream_task_ids").isArray()) {
                t.get("downstream_task_ids").forEach(n -> {
                    String v = n.asText("");
                    if (!v.isBlank()) down.add(v);
                });
            }
            item.put("downstreamTaskIds", down);
            item.put("dependsOn", upstreamByTask.getOrDefault(tid, List.of()));
            List<String> outlets = new ArrayList<>();
            if (t.path("outlets").isArray()) {
                t.get("outlets").forEach(o -> {
                    String uri = o.isTextual() ? o.textValue() : o.path("uri").asText("");
                    if (!uri.isBlank()) outlets.add(uri);
                });
            }
            if (!outlets.isEmpty()) item.put("outlets", outlets);
            tasks.add(item);
        }
        return tasks;
    }

    public List<Map<String, Object>> listExternalDagRuns(String dagId, int limit)
    {
        String base = externalDagPath(dagId);
        int cap = Math.max(1, Math.min(limit, 100));
        HttpResponse<String> resp = send("GET", base + "/dagRuns?order_by=-start_date&limit=" + cap, null, "application/json");
        JsonNode root = resp.statusCode() == 200 ? WorkspaceJson.tryParse(resp.body()) : null;
        if (root == null || !root.path("dag_runs").isArray()) {
            throw new WorkspaceApiException(502, "AIRFLOW_RUNS_UNAVAILABLE", "无法拉取外部 DAG 运行记录（HTTP " + resp.statusCode() + "）");
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (JsonNode row : root.get("dag_runs")) {
            String rid = row.path("dag_run_id").asText("");
            String state = row.path("state").asText("");
            if (rid.isBlank() || state.isBlank()) continue;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("dagId", dagId);
            item.put("dagRunId", rid);
            item.put("state", state);
            item.put("runType", row.path("run_type").asText("manual"));
            item.put("triggeredBy", row.path("triggered_by").asText(""));
            item.put("logicalDate", row.path("logical_date").asText(""));
            item.put("startDate", row.path("start_date").asText(""));
            item.put("endDate", row.path("end_date").asText(""));
            item.put("dataIntervalEnd", row.path("data_interval_end").asText(""));
            if (!publicUrl().isBlank()) {
                item.put("airflowUiUrl", publicUrl() + "/dags/" + encode(dagId) + "/runs/" + encode(rid));
            }
            out.add(item);
        }
        return out;
    }

    public Map<String, Object> triggerExternalDagRun(String dagId, String dagRunId, String logicalDateIso, Map<String, Object> conf)
    {
        validateRunIdValue(dagRunId);
        String base = externalDagPath(dagId);
        HttpResponse<String> check = send("GET", base, null, "application/json");
        JsonNode dag = check.statusCode() == 200 ? WorkspaceJson.tryParse(check.body()) : null;
        if (dag == null || !dagId.equals(dag.path("dag_id").textValue())) {
            throw new WorkspaceApiException(502, "AIRFLOW_DAG_UNVERIFIED", "无法核实外部 Airflow DAG 状态");
        }
        if (dag.path("is_paused").booleanValue() || !active(dag)) {
            throw new WorkspaceApiException(409, "AIRFLOW_DAG_UNAVAILABLE", "外部 Airflow DAG 已暂停或不可用，本次未提交");
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("dag_run_id", dagRunId);
        payload.put("logical_date", (logicalDateIso == null || logicalDateIso.isBlank()) ? null : logicalDateIso);
        payload.put("conf", conf == null ? Map.of() : conf);
        HttpResponse<String> resp = send("POST", base + "/dagRuns", WorkspaceJson.write(payload), "application/json");
        if (resp.statusCode() == 409) {
            throw new WorkspaceApiException(409, "AIRFLOW_RUN_CONFLICT", "Airflow 运行 ID 冲突，请刷新核对");
        }
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new WorkspaceApiException(502, "AIRFLOW_TRIGGER_FAILED",
                    "触发外部 Airflow DAG [" + dagId + "] 失败（HTTP " + resp.statusCode() + "）");
        }
        return parseDagRun(dagId, dagRunId, WorkspaceJson.tryParse(resp.body()));
    }

    public Map<String, Object> setManagedOrExternalDagPaused(String dagId, boolean paused)
    {
        String base = anyAllowedDagPath(dagId);
        HttpResponse<String> resp = send("PATCH", base, WorkspaceJson.write(Map.of("is_paused", paused)), "application/json");
        JsonNode dag = resp.statusCode() == 200 ? WorkspaceJson.tryParse(resp.body()) : null;
        if (dag == null || !dagId.equals(dag.path("dag_id").textValue())
                || !dag.path("is_paused").isBoolean() || dag.path("is_paused").booleanValue() != paused) {
            throw new WorkspaceApiException(502, "AIRFLOW_ERROR", "Airflow 未确认 DAG 暂停状态变更（HTTP " + resp.statusCode() + "）");
        }
        return Map.of("dagId", dagId, "isPaused", paused);
    }

    public List<Map<String, Object>> getAnyDagTaskInstances(String dagId, String dagRunId)
    {
        validateRunIdValue(dagRunId);
        String path = anyAllowedDagPath(dagId) + "/dagRuns/" + encode(dagRunId);
        return taskInstances(path, dagId, dagRunId);
    }

    public Map<String, Object> getAnyDagRunLogs(String runId, String dagId, String dagRunId)
    {
        validateRunIdValue(dagRunId);
        String path = anyAllowedDagPath(dagId) + "/dagRuns/" + encode(dagRunId);
        HttpResponse<String> resp = send("GET", path, null, "application/json");
        if (resp.statusCode() != 200) {
            throw new WorkspaceApiException(502, "AIRFLOW_POLL_FAILED", "查询 Airflow 运行状态失败（HTTP " + resp.statusCode() + "）");
        }
        Map<String, Object> run = parseDagRun(dagId, dagRunId, WorkspaceJson.tryParse(resp.body()));
        List<Map<String, Object>> tasks = taskInstances(path, dagId, dagRunId);
        for (Map<String, Object> task : tasks) {
            String tid = String.valueOf(task.get("taskId"));
            int tries = task.get("tryNumber") instanceof Number n ? n.intValue() : 1;
            int mapIdx = task.get("mapIndex") instanceof Number n ? n.intValue() : -1;
            try {
                task.put("log", taskLog(path, tid, tries, mapIdx));
            }
            catch (RuntimeException e) {
                task.put("log", "(日志拉取暂不可用：" + e.getMessage() + ")");
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("runId", runId);
        out.put("enabled", true);
        out.put("dagId", dagId);
        out.put("dagRunId", dagRunId);
        out.put("cachedLog", "");
        out.put("state", run.get("state"));
        out.put("airflowUiUrl", run.getOrDefault("airflowUiUrl", ""));
        out.put("taskInstances", tasks);
        return out;
    }

    /** Creates a native Airflow 3.4.1 backfill via {@code POST /api/v2/backfills}. */
    public Map<String, Object> createBackfill(
            String dagId,
            String fromDateIso,
            String toDateIso,
            String reprocessBehavior,
            int maxActiveRuns,
            boolean runBackwards,
            Map<String, Object> conf)
    {
        // Validates dagId is either a managed per-job DAG or an allowed external DAG.
        anyAllowedDagPath(dagId);
        if (!List.of("none", "failed", "completed").contains(reprocessBehavior)) {
            throw WorkspaceApiException.badRequest("INVALID_REPROCESS_BEHAVIOR", "重跑策略仅支持 none、failed 或 completed");
        }
        int safeConcurrency = Math.max(1, Math.min(maxActiveRuns, 5));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("dag_id", dagId);
        payload.put("from_date", fromDateIso);
        payload.put("to_date", toDateIso);
        payload.put("reprocess_behavior", reprocessBehavior);
        payload.put("max_active_runs", safeConcurrency);
        payload.put("run_backwards", runBackwards);
        payload.put("dag_run_conf", conf == null ? Map.of() : conf);
        HttpResponse<String> resp = send("POST", "/api/v2/backfills", WorkspaceJson.write(payload), "application/json");
        if (resp.statusCode() == 409) {
            throw new WorkspaceApiException(409, "AIRFLOW_BACKFILL_CONFLICT", "该 DAG 已存在冲突的进行中补数任务，请先等待或取消");
        }
        if (resp.statusCode() == 400 || resp.statusCode() == 422) {
            throw WorkspaceApiException.badRequest("AIRFLOW_BACKFILL_INVALID",
                    "Airflow 拒绝了补数参数（HTTP " + resp.statusCode() + "），请核对 DAG 定时表达式与日期范围");
        }
        JsonNode body = (resp.statusCode() >= 200 && resp.statusCode() < 300) ? WorkspaceJson.tryParse(resp.body()) : null;
        if (body == null || !body.path("id").isIntegralNumber()) {
            throw new WorkspaceApiException(502, "AIRFLOW_BACKFILL_FAILED",
                    "创建 Airflow 3 原生补数失败（HTTP " + resp.statusCode() + "）");
        }
        return parseBackfill(body);
    }

    public Map<String, Object> getBackfill(long backfillId)
    {
        requireEnabled();
        if (backfillId <= 0) {
            throw WorkspaceApiException.badRequest("INVALID_BACKFILL_ID", "无效的 Airflow 补数编号");
        }
        HttpResponse<String> resp = send("GET", "/api/v2/backfills/" + backfillId, null, "application/json");
        if (resp.statusCode() == 404) {
            throw WorkspaceApiException.notFound("Airflow 中未找到补数任务 #" + backfillId);
        }
        JsonNode body = resp.statusCode() == 200 ? WorkspaceJson.tryParse(resp.body()) : null;
        if (body == null || !body.path("id").isIntegralNumber()) {
            throw new WorkspaceApiException(502, "AIRFLOW_BACKFILL_UNAVAILABLE", "无法读取 Airflow 补数进度（HTTP " + resp.statusCode() + "）");
        }
        return parseBackfill(body);
    }

    public List<Map<String, Object>> listBackfills(String dagId, int limit)
    {
        anyAllowedDagPath(dagId);
        int cap = Math.max(1, Math.min(limit, 50));
        HttpResponse<String> resp = send("GET", "/api/v2/backfills?dag_id=" + encode(dagId) + "&limit=" + cap, null, "application/json");
        JsonNode root = resp.statusCode() == 200 ? WorkspaceJson.tryParse(resp.body()) : null;
        if (root == null || !root.path("backfills").isArray()) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (JsonNode node : root.get("backfills")) {
            if (dagId.equals(node.path("dag_id").asText(""))) {
                out.add(parseBackfill(node));
            }
        }
        return out;
    }

    public Map<String, Object> controlBackfill(long backfillId, String action)
    {
        requireEnabled();
        if (backfillId <= 0 || !List.of("pause", "unpause", "cancel").contains(action)) {
            throw WorkspaceApiException.badRequest("INVALID_BACKFILL_ACTION", "补数控制动作仅支持 pause、unpause 或 cancel");
        }
        HttpResponse<String> resp = send("PUT", "/api/v2/backfills/" + backfillId + "/" + action, "{}", "application/json");
        if (resp.statusCode() == 409) {
            throw new WorkspaceApiException(409, "AIRFLOW_BACKFILL_CONFLICT", "当前补数状态不允许执行 " + action);
        }
        JsonNode body = (resp.statusCode() >= 200 && resp.statusCode() < 300) ? WorkspaceJson.tryParse(resp.body()) : null;
        if (body == null || !body.path("id").isIntegralNumber()) {
            throw new WorkspaceApiException(502, "AIRFLOW_BACKFILL_FAILED",
                    "执行 Airflow 补数控制（" + action + "）失败（HTTP " + resp.statusCode() + "）");
        }
        return parseBackfill(body);
    }

    private Map<String, Object> projectDagSummary(JsonNode dag)
    {
        String dagId = dag.path("dag_id").asText("");
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("dagId", dagId);
        item.put("dagDisplayName", dag.path("dag_display_name").asText(dagId));
        item.put("description", dag.path("description").asText(""));
        item.put("isPaused", dag.path("is_paused").booleanValue());
        item.put("isActive", active(dag));
        item.put("hasImportErrors", dag.path("has_import_errors").booleanValue());
        item.put("schedule", dag.path("timetable_summary").asText(dag.path("timetable_description").asText("按需触发")));
        item.put("nextDagrunLogicalDate", dag.path("next_dagrun_logical_date").asText(""));
        item.put("maxActiveRuns", dag.path("max_active_runs").asInt(1));
        List<String> tags = new ArrayList<>();
        if (dag.path("tags").isArray()) {
            dag.get("tags").forEach(t -> {
                String v = t.isTextual() ? t.textValue() : t.path("name").asText("");
                if (!v.isBlank()) tags.add(v);
            });
        }
        item.put("tags", tags);
        List<String> owners = new ArrayList<>();
        if (dag.path("owners").isArray()) {
            dag.get("owners").forEach(o -> {
                String v = o.asText("");
                if (!v.isBlank()) owners.add(v);
            });
        }
        item.put("owners", owners);
        if (!publicUrl().isBlank()) {
            item.put("airflowUiUrl", publicUrl() + "/dags/" + encode(dagId));
        }
        return item;
    }

    private static Map<String, Object> parseBackfill(JsonNode node)
    {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("airflowBackfillId", node.path("id").asLong());
        out.put("dagId", node.path("dag_id").asText(""));
        out.put("fromDate", node.path("from_date").asText(""));
        out.put("toDate", node.path("to_date").asText(""));
        out.put("reprocessBehavior", node.path("reprocess_behavior").asText("none"));
        out.put("maxActiveRuns", node.path("max_active_runs").asInt(1));
        out.put("runBackwards", node.path("run_backwards").booleanValue());
        boolean paused = node.path("is_paused").booleanValue();
        String completedAt = node.path("completed_at").isNull() ? "" : node.path("completed_at").asText("");
        out.put("isPaused", paused);
        out.put("completedAt", completedAt);
        out.put("createdAt", node.path("created_at").asText(""));
        out.put("updatedAt", node.path("updated_at").asText(""));
        out.put("status", !completedAt.isBlank() ? "COMPLETED" : (paused ? "PAUSED" : "RUNNING"));
        return out;
    }

    private List<Map<String, Object>> taskInstances(String path, String target, String dagRunId)
    {
        HttpResponse<String> resp = send("GET", path + "/taskInstances",
                null, "application/json");
        if (resp.statusCode() != 200) {
            return List.of();
        }
        JsonNode root = WorkspaceJson.tryParse(resp.body());
        List<Map<String, Object>> out = new ArrayList<>();
        if (root != null && root.has("task_instances") && root.get("task_instances").isArray()) {
            for (JsonNode ti : root.get("task_instances")) {
                int mapIndex = ti.path("map_index").asInt(-1);
                if (!target.equals(ti.path("dag_id").textValue()) || !dagRunId.equals(ti.path("dag_run_id").textValue())
                        || !validTaskId(ti.path("task_id").textValue()) || mapIndex < -1) {
                    throw new WorkspaceApiException(502, "AIRFLOW_TASK_UNVERIFIED", "无法核实 Airflow 任务实例");
                }
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("taskId", ti.path("task_id").asText(""));
                if (mapIndex >= 0) {
                    item.put("mapIndex", mapIndex);
                }
                item.put("state", ti.path("state").asText("queued"));
                item.put("tryNumber", Math.max(1, ti.path("try_number").asInt(1)));
                item.put("durationSec", ti.path("duration").asDouble(0.0));
                item.put("startDate", ti.path("start_date").asText(""));
                item.put("endDate", ti.path("end_date").asText(""));
                out.add(item);
            }
        }
        return out;
    }

    public String getTaskLog(String dagId, String dagRunId, String taskId, int tryNumber)
    {
        if (!isEnabled() || dagRunId == null || dagRunId.isBlank()) {
            return "";
        }
        String target = (dagId == null || dagId.isBlank()) ? defaultDagId() : dagId.trim();
        return taskLog(runPath(target, dagRunId), taskId, tryNumber);
    }

    private String taskLog(String path, String taskId, int tryNumber)
    {
        return taskLog(path, taskId, tryNumber, -1);
    }

    private String taskLog(String path, String taskId, int tryNumber, int mapIndex)
    {
        int attempt = Math.max(1, tryNumber);
        if (!validTaskId(taskId)) {
            throw WorkspaceApiException.badRequest("AIRFLOW_INVALID_TASK_ID", "Airflow 任务 ID 无效");
        }
        String query = mapIndex >= 0 ? "?map_index=" + mapIndex : "";
        HttpResponse<String> resp = send("GET",
                path + "/taskInstances/" + encode(taskId) + "/logs/" + attempt + query,
                null, "application/json");
        if (resp.statusCode() != 200) {
            return "(Airflow 暂未生成日志，HTTP " + resp.statusCode() + ")";
        }
        // Airflow 3 returns structured events or plain lines. Discard continuation tokens and extra fields.
        JsonNode body = WorkspaceJson.tryParse(resp.body());
        if (body == null || !body.path("content").isArray()) return "";
        StringBuilder text = new StringBuilder();
        for (JsonNode item : body.get("content")) {
            String event = item.isTextual() ? item.textValue() : item.path("event").textValue();
            if (event == null) continue;
            if (!text.isEmpty()) text.append('\n');
            text.append(event, 0, Math.min(event.length(), 8001 - text.length()));
            if (text.length() >= 8000) break;
        }
        return JobLogRedactor.redact(text.toString());
    }

    /**
     * Polls an Airflow DAG Run until terminal state ({@code success} / {@code failed}) or timeout,
     * returning the DAG run state, task instances, and combined real Airflow task logs.
     */
    public Map<String, Object> waitForDagRun(String dagId, String dagRunId, long timeoutMs)
    {
        return waitForDagRun(dagId, dagRunId, timeoutMs, true);
    }

    private static Map<String, Object> waitForState(Supplier<Map<String, Object>> read, long timeoutMs)
    {
        long deadline = System.currentTimeMillis() + timeoutMs;
        Map<String, Object> run = read.get();
        while (System.currentTimeMillis() < deadline) {
            String state = String.valueOf(run.getOrDefault("state", "queued")).toLowerCase();
            if ("success".equals(state) || "failed".equals(state)) {
                break;
            }
            try {
                Thread.sleep(600);
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            run = read.get();
        }
        return run;
    }

    Map<String, Object> waitForDagRun(String dagId, String dagRunId, long timeoutMs, boolean includeLogs)
    {
        var run = waitForState(() -> getDagRun(dagId, dagRunId), Math.max(10_000L, timeoutMs));
        List<Map<String, Object>> tasks = List.of();
        if (includeLogs) {
            try {
                tasks = listTaskInstances(dagId, dagRunId);
                for (Map<String, Object> ti : tasks) {
                    String tid = String.valueOf(ti.get("taskId"));
                    int tries = ti.get("tryNumber") instanceof Number n ? n.intValue() : 1;
                    try {
                        ti.put("log", truncate(getTaskLog(dagId, dagRunId, tid, tries), 8000));
                    }
                    catch (RuntimeException e) {
                        ti.put("log", "(日志拉取暂不可用：" + e.getMessage() + ")");
                    }
                }
            }
            catch (RuntimeException ignored) {
                tasks = List.of();
            }
        }
        Map<String, Object> result = new LinkedHashMap<>(run);
        result.put("taskInstances", tasks);
        return result;
    }

    private Map<String, Object> parseDagRun(String dagId, String expectedRunId, JsonNode node)
    {
        String runId = node == null ? null : node.path("dag_run_id").textValue();
        if (runId == null || runId.isBlank()
                || (expectedRunId != null && !expectedRunId.isBlank() && !expectedRunId.equals(runId))
                || !dagId.equals(node.path("dag_id").textValue())
                || !List.of("queued", "running", "failed", "success").contains(node.path("state").asText(""))) {
            throw new WorkspaceApiException(502, "AIRFLOW_RUN_UNVERIFIED", "无法核实 Airflow 运行记录，请先核对调度器，避免重复提交");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dagId", dagId);
        out.put("dagRunId", runId);
        out.put("state", node.path("state").asText("queued"));
        out.put("startDate", node.path("start_date").asText(""));
        out.put("endDate", node.path("end_date").asText(""));
        if (!publicUrl().isBlank() && !String.valueOf(out.get("dagRunId")).isBlank()) {
            out.put("airflowUiUrl", publicUrl() + "/dags/" + encode(dagId) + "/runs/" + encode(runId));
        }
        return out;
    }

    private void requireEnabled()
    {
        if (!isEnabled()) {
            throw new WorkspaceApiException(503, "AIRFLOW_NOT_CONFIGURED", "未配置 Apache Airflow 调度服务");
        }
    }

    private HttpResponse<String> send(String method, String path, String jsonBody, String accept)
    {
        String header = bearer(null);
        HttpResponse<String> response = exchange(method, path, jsonBody, accept, header);
        // Only an explicit authentication rejection permits a retry. Never repeat an uncertain submission.
        if (response.statusCode() != 401) return response;
        return exchange(method, path, jsonBody, accept, bearer(header));
    }

    // An expired session may be seen by many polls at once. Only refresh the rejected credential.
    private synchronized String bearer(String rejected)
    {
        if (bearerHeader != null && !bearerHeader.equals(rejected)) return bearerHeader;
        bearerHeader = null;
        HttpResponse<String> response = exchange("POST", "/auth/token",
                WorkspaceJson.write(Map.of("username", config.user(), "password", config.password())), "application/json", null);
        // Authentication managers can return either 200 or 201 with the access token.
        JsonNode body = response.statusCode() == 200 || response.statusCode() == 201 ? WorkspaceJson.tryParse(response.body()) : null;
        String token = body == null ? null : body.path("access_token").textValue();
        if (token == null || token.length() > 16384 || !token.matches("[A-Za-z0-9._~+/-]+=*")) {
            throw new WorkspaceApiException(502, "AIRFLOW_AUTH_FAILED", "无法获取 Airflow 访问凭据，请检查调度器认证配置");
        }
        bearerHeader = "Bearer " + token;
        return bearerHeader;
    }

    private HttpResponse<String> exchange(String method, String path, String jsonBody, String accept, String authHeader)
    {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(config.url() + path))
                // Uvicorn rejects JDK h2c upgrade requests with a body before authentication.
                .version(HttpClient.Version.HTTP_1_1)
                .timeout(TIMEOUT)
                .header("Accept", accept);
        if (authHeader != null) {
            b.header("Authorization", authHeader);
        }
        if (jsonBody != null) {
            b.header("Content-Type", "application/json; charset=utf-8");
            b.method(method, HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
        }
        else {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        }
        try {
            return http.send(b.build(), HttpResponse.BodyHandlers.limiting(
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8), 4L * 1024 * 1024));
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new WorkspaceApiException(502, "AIRFLOW_INTERRUPTED", "请求 Apache Airflow 被中断");
        }
        catch (IOException e) {
            throw new WorkspaceApiException(502, "AIRFLOW_UNREACHABLE", "无法连接 Apache Airflow 调度器");
        }
    }

    private static String encode(String s)
    {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static String truncate(String s, int max)
    {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(s.length() - max);
    }
}
