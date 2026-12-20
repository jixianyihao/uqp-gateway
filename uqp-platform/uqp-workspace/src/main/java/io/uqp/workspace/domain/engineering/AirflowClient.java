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
                (scheduledRunId != null && !scheduledRunId.matches("(?:scheduled|asset_triggered)__[A-Za-z0-9_.~:+-]{1,239}"))) {
            throw WorkspaceApiException.badRequest("INVALID_SCHEDULED_RUN", "无效的托管调度标识");
        }
        return "/api/v2/dags/" + dagId + "/dagRuns" + (scheduledRunId == null
                ? "?order_by=-start_date&limit=100&offset=" + offset : "/" + encode(scheduledRunId));
    }

    private String hostedPath(HostedLogBinding binding)
    {
        return binding.manualConf() == null ? hostedPath(binding.dag(), binding.source(), 0)
                : runPath(binding.dag(), binding.source());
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
            task.put("log", taskLog(path, (String) task.get("taskId"), (Integer) task.get("tryNumber")));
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
                if (!target.equals(ti.path("dag_id").textValue()) || !dagRunId.equals(ti.path("dag_run_id").textValue())
                        || !validTaskId(ti.path("task_id").textValue()) || ti.path("map_index").asInt(0) != -1) {
                    throw new WorkspaceApiException(502, "AIRFLOW_TASK_UNVERIFIED", "无法核实 Airflow 任务实例");
                }
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("taskId", ti.path("task_id").asText(""));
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
        int attempt = Math.max(1, tryNumber);
        if (!validTaskId(taskId)) {
            throw WorkspaceApiException.badRequest("AIRFLOW_INVALID_TASK_ID", "Airflow 任务 ID 无效");
        }
        HttpResponse<String> resp = send("GET",
                path + "/taskInstances/" + encode(taskId) + "/logs/" + attempt,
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
            return http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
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
