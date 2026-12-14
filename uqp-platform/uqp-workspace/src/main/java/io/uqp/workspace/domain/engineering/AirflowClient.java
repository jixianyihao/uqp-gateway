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
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Production REST API v1 client for Apache Airflow.
 * Delegates all scheduled & orchestrated DAG runs, pause/unpause, task instance states, and real task logs
 * from {@code uqp-workspace} to Apache Airflow (isolated {@code uqp_airflow} metadata database).
 */
public final class AirflowClient
{
    private static final Duration TIMEOUT = Duration.ofSeconds(15);

    private final AirflowConfig config;
    private final HttpClient http;
    private final String authHeader;

    public AirflowClient(AirflowConfig config, HttpClient http)
    {
        this.config = config == null ? AirflowConfig.DISABLED : config;
        this.http = http;
        if (this.config.user() != null && !this.config.user().isBlank()) {
            String raw = this.config.user() + ":" + (this.config.password() == null ? "" : this.config.password());
            this.authHeader = "Basic " + Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
        }
        else {
            this.authHeader = null;
        }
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
        return config.publicUrl();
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
            HttpResponse<String> resp = send("GET", "/health", null, "application/json");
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
            out.put("error", e.getMessage());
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
                "isActive", dag.path("is_active").booleanValue(),
                "schedule", dag.path("schedule_interval").path("value").asText("按需触发")));
    }

    private JsonNode readConfiguredDag()
    {
        HttpResponse<String> resp = send("GET", "/api/v1/dags/" + encode(defaultDagId()), null, "application/json");
        JsonNode dag = WorkspaceJson.tryParse(resp.body());
        if (resp.statusCode() != 200 || dag == null || !defaultDagId().equals(dag.path("dag_id").textValue())
                || !dag.path("is_active").isBoolean() || !dag.path("is_paused").isBoolean()) {
            throw new WorkspaceApiException(502, "AIRFLOW_DAG_UNVERIFIED", "无法确认已配置的 Airflow DAG 状态");
        }
        return dag;
    }

    void setPaused(boolean paused)
    {
        requireEnabled();
        HttpResponse<String> resp = send("PATCH", "/api/v1/dags/" + encode(defaultDagId()),
                WorkspaceJson.write(Map.of("is_paused", paused)), "application/json");
        JsonNode dag = WorkspaceJson.tryParse(resp.body());
        if (resp.statusCode() != 200 || dag == null || !defaultDagId().equals(dag.path("dag_id").textValue())
                || !dag.path("is_paused").isBoolean() || dag.path("is_paused").booleanValue() != paused) {
            throw new WorkspaceApiException(502, "AIRFLOW_ERROR", "Airflow 未确认 DAG 状态变更，请核对实际状态");
        }
    }

    public Map<String, Object> triggerDagRun(String dagId, String dagRunId, Map<String, Object> conf)
    {
        requireEnabled();
        String target = defaultDagId();
        if (!target.equals(dagId)) {
            throw WorkspaceApiException.forbidden("AIRFLOW_DAG_NOT_ALLOWED", "仅可触发已配置的 Airflow DAG");
        }
        // A submission must never change a shared scheduler's maintenance state.
        JsonNode dag = readConfiguredDag();
        if (dag.path("is_paused").booleanValue() || !dag.path("is_active").booleanValue()) {
            throw new WorkspaceApiException(409, "AIRFLOW_DAG_UNAVAILABLE", "Airflow DAG 已暂停或未启用，本次未提交");
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        if (dagRunId != null && !dagRunId.isBlank()) {
            payload.put("dag_run_id", dagRunId);
        }
        payload.put("conf", conf == null ? Map.of() : conf);
        HttpResponse<String> resp = send("POST", "/api/v1/dags/" + encode(target) + "/dagRuns",
                WorkspaceJson.write(payload), "application/json");
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new WorkspaceApiException(502, "AIRFLOW_TRIGGER_FAILED",
                    "触发 Airflow DAG [" + target + "] 失败（HTTP " + resp.statusCode() + "）");
        }
        return parseDagRun(target, dagRunId, WorkspaceJson.tryParse(resp.body()));
    }

    public Map<String, Object> getDagRun(String dagId, String dagRunId)
    {
        requireEnabled();
        String target = (dagId == null || dagId.isBlank()) ? defaultDagId() : dagId.trim();
        HttpResponse<String> resp = send("GET", "/api/v1/dags/" + encode(target) + "/dagRuns/" + encode(dagRunId),
                null, "application/json");
        if (resp.statusCode() != 200) {
            throw new WorkspaceApiException(502, "AIRFLOW_POLL_FAILED", "查询 Airflow DAG Run 失败（HTTP " + resp.statusCode() + "）");
        }
        return parseDagRun(target, dagRunId, WorkspaceJson.tryParse(resp.body()));
    }

    public List<Map<String, Object>> listTaskInstances(String dagId, String dagRunId)
    {
        if (!isEnabled() || dagRunId == null || dagRunId.isBlank()) {
            return List.of();
        }
        String target = (dagId == null || dagId.isBlank()) ? defaultDagId() : dagId.trim();
        HttpResponse<String> resp = send("GET", "/api/v1/dags/" + encode(target) + "/dagRuns/" + encode(dagRunId) + "/taskInstances",
                null, "application/json");
        if (resp.statusCode() != 200) {
            return List.of();
        }
        JsonNode root = WorkspaceJson.tryParse(resp.body());
        List<Map<String, Object>> out = new ArrayList<>();
        if (root != null && root.has("task_instances") && root.get("task_instances").isArray()) {
            for (JsonNode ti : root.get("task_instances")) {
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
        int attempt = Math.max(1, tryNumber);
        HttpResponse<String> resp = send("GET",
                "/api/v1/dags/" + encode(target) + "/dagRuns/" + encode(dagRunId) + "/taskInstances/" + encode(taskId) + "/logs/" + attempt,
                null, "text/plain");
        if (resp.statusCode() != 200) {
            return "(Airflow 暂未生成日志，HTTP " + resp.statusCode() + ")";
        }
        return JobLogRedactor.redact(resp.body());
    }

    /**
     * Polls an Airflow DAG Run until terminal state ({@code success} / {@code failed}) or timeout,
     * returning the DAG run state, task instances, and combined real Airflow task logs.
     */
    public Map<String, Object> waitForDagRun(String dagId, String dagRunId, long timeoutMs)
    {
        return waitForDagRun(dagId, dagRunId, timeoutMs, true);
    }

    Map<String, Object> waitForDagRun(String dagId, String dagRunId, long timeoutMs, boolean includeLogs)
    {
        long deadline = System.currentTimeMillis() + Math.max(10_000L, timeoutMs);
        Map<String, Object> run = getDagRun(dagId, dagRunId);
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
            run = getDagRun(dagId, dagRunId);
        }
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
                || (node.has("dag_id") && !dagId.equals(node.path("dag_id").textValue()))) {
            throw new WorkspaceApiException(502, "AIRFLOW_RUN_UNVERIFIED", "无法核实 Airflow 运行记录，请先核对调度器，避免重复提交");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dagId", dagId);
        out.put("dagRunId", runId);
        out.put("state", node.path("state").asText("queued"));
        out.put("startDate", node.path("start_date").asText(""));
        out.put("endDate", node.path("end_date").asText(""));
        if (!publicUrl().isBlank() && !String.valueOf(out.get("dagRunId")).isBlank()) {
            out.put("airflowUiUrl", publicUrl() + "/dags/" + encode(dagId) + "/grid?dag_run_id=" + encode(String.valueOf(out.get("dagRunId"))));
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
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(config.url() + path))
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
            throw new WorkspaceApiException(502, "AIRFLOW_UNREACHABLE", "无法连接 Apache Airflow 调度器：" + e.getMessage());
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
