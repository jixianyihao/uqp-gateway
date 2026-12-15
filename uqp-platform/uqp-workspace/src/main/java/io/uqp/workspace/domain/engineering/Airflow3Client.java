package io.uqp.workspace.domain.engineering;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Airflow 3 public API v2. Only the configured service identity may access the scheduler. */
public final class Airflow3Client
{
    public record Dag(String dagId, String bundleName, String bundleVersion, boolean paused) {}

    public record Run(String dagId, String dagRunId, String state, String bundleVersion) {}

    public record ScheduledRun(String state, Instant startedAt, Instant intervalEnd, Instant finishedAt) {}

    private static final String RELEASE_TAG = "uqp-sha256:";
    private static final Set<String> RUN_STATES = Set.of("queued", "running", "success", "failed");
    private static final long MAX_SAFE_INTEGER = (1L << 53) - 1;
    private static final int PAGE_SIZE = 100;

    private final String dagsUrl;
    private final String bearerToken;
    private final HttpClient http;

    public Airflow3Client(String baseUrl, String bearerToken, HttpClient http)
    {
        this.dagsUrl = dagsUrl(baseUrl);
        this.bearerToken = bearerToken;
        this.http = http;
    }

    public boolean isEnabled()
    {
        return dagsUrl != null && bearerToken != null && bearerToken.matches("[A-Za-z0-9._~+/-]+=*")
                && http != null && http.followRedirects() == HttpClient.Redirect.NEVER
                && http.authenticator().isEmpty() && http.cookieHandler().isEmpty();
    }

    /** A paused DAG can still be verified. Only an explicit trigger requires it to be unpaused. */
    public Dag verifyDag(String dagId, String bundleName, String sha256)
    {
        validateDagId(dagId);
        if (bundleName == null || bundleName.isBlank() || sha256 == null || !sha256.matches("[0-9a-f]{64}")) {
            throw WorkspaceApiException.badRequest("AIRFLOW_INVALID_RELEASE", "请指定 Airflow bundle 名称和有效的 SHA-256 发布摘要");
        }
        HttpResponse<String> response = send(dagId, null);
        if (response.statusCode() == 404) {
            throw new WorkspaceApiException(409, "AIRFLOW_DAG_NOT_LOADED", "Airflow 尚未加载此 DAG");
        }
        JsonNode dag = WorkspaceJson.tryParse(response.body());
        if (response.statusCode() != 200 || dag == null || !dagId.equals(dag.path("dag_id").textValue())
                || !dag.path("is_paused").isBoolean() || !dag.path("is_stale").isBoolean()
                || !dag.path("has_import_errors").isBoolean()) {
            throw new WorkspaceApiException(502, "AIRFLOW_DAG_UNVERIFIED", "无法核实 Airflow DAG 信息（HTTP " + response.statusCode() + "）");
        }
        if (dag.path("is_stale").booleanValue() || dag.path("has_import_errors").booleanValue()) {
            throw new WorkspaceApiException(409, "AIRFLOW_DAG_UNAVAILABLE", "Airflow DAG 已失效或存在导入错误");
        }
        if (!bundleName.equals(dag.path("bundle_name").textValue()) || !matchesRelease(dag.path("tags"), dagId, sha256)) {
            throw new WorkspaceApiException(409, "AIRFLOW_RELEASE_MISMATCH", "Airflow 加载的 bundle 或发布摘要与指定版本不符");
        }
        return new Dag(dagId, bundleName, bundleVersion(dag), dag.path("is_paused").booleanValue());
    }

    public Run triggerDagRun(String dagId, String bundleName, String sha256, String dagRunId, Map<String, Object> conf)
    {
        validateRunId(dagRunId);
        Dag dag = verifyDag(dagId, bundleName, sha256);
        if (dag.paused()) {
            throw new WorkspaceApiException(409, "AIRFLOW_DAG_PAUSED", "Airflow DAG 已暂停，本次未提交");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("dag_run_id", dagRunId);
        body.put("logical_date", null); // Required, nullable in Airflow 3.0.
        body.put("conf", conf == null ? Map.of() : conf);
        HttpResponse<String> response;
        try {
            response = send(dagId + "/dagRuns", WorkspaceJson.write(body));
        }
        catch (WorkspaceApiException unavailable) {
            throw submissionUnknown();
        }
        if (response.statusCode() >= 500 || response.statusCode() == 408) throw submissionUnknown();
        if (response.statusCode() == 409) {
            throw new WorkspaceApiException(409, "AIRFLOW_RUN_CONFLICT", "Airflow 运行记录冲突，请核对已有运行");
        }
        return parseRun(response, dagId, dagRunId, dag);
    }

    public static String submissionFailureState(WorkspaceApiException failure)
    {
        // Only failures known to precede the POST are terminal. A conflict or lost response
        // must be reconciled by GitReleaseLedger against the original remote ID.
        return switch (failure.code()) {
            case "AIRFLOW_RELEASE_MISMATCH" -> "release_changed";
            case "AIRFLOW_DAG_PAUSED", "AIRFLOW_DAG_NOT_LOADED", "AIRFLOW_DAG_UNAVAILABLE",
                 "AIRFLOW_DAG_UNVERIFIED", "AIRFLOW_INVALID_DAG_ID", "AIRFLOW_INVALID_RUN_ID",
                 "AIRFLOW_INVALID_RELEASE", "AIRFLOW_NOT_CONFIGURED", "AIRFLOW_UNREACHABLE",
                 "AIRFLOW_INTERRUPTED" -> "dispatch_rejected";
            default -> "unknown";
        };
    }

    private static WorkspaceApiException submissionUnknown()
    {
        return new WorkspaceApiException(502, "AIRFLOW_SUBMISSION_UNKNOWN", "调度提交结果待确认，将按原运行 ID 查询，请勿再次提交");
    }

    public Run getDagRun(String dagId, String dagRunId)
    {
        validateDagId(dagId);
        validateRunId(dagRunId);
        return parseRun(send(dagId + "/dagRuns/" + dagRunId, null), dagId, dagRunId, null);
    }

    /** Airflow, not a caller-supplied run ID prefix, must attest the timetable and the deployed bundle. */
    public ScheduledRun getScheduledRun(String dagId, String bundle, String version, String sourceRunId)
    {
        validateDagId(dagId);
        validateRunId(sourceRunId);
        if (!sourceRunId.startsWith("scheduled__") || bundle == null || bundle.isBlank()
                || version == null || version.isBlank()) throw scheduledUnverified();

        var response = send(dagId + "/dagRuns/" + sourceRunId, null);
        var run = parseRun(response, dagId, sourceRunId, new Dag(dagId, bundle, version, false));
        JsonNode body = WorkspaceJson.tryParse(response.body());
        JsonNode conf = body.path("conf");
        JsonNode versions = body.path("dag_versions");
        Instant started = timestamp(body.path("start_date"));
        Instant intervalEnd = timestamp(body.path("data_interval_end"));
        if (!"scheduled".equals(body.path("run_type").textValue())
                || !"timetable".equals(body.path("triggered_by").textValue())
                || !(conf.isNull() || (conf.isObject() && conf.isEmpty()))
                || !versions.isArray() || versions.isEmpty() || started == null || intervalEnd == null) {
            throw scheduledUnverified();
        }
        for (JsonNode item : versions) {
            if (!version.equals(item.path("bundle_version").textValue())) throw scheduledUnverified();
        }
        return new ScheduledRun(run.state(), started, intervalEnd, timestamp(body.path("end_date")));
    }

    private static WorkspaceApiException scheduledUnverified()
    {
        return new WorkspaceApiException(409, "SCHEDULED_RUN_UNVERIFIED", "无法确认 Airflow 周期运行的来源、时间或发布版本");
    }

    /** Airflow 3 taskInstances supports "~" across runs. Never allow that wildcard for a run-scoped read. */
    public List<Map<String, Object>> taskTimeline(String dagId, String dagRunId, Instant origin, Set<String> taskKeys)
    {
        validateDagId(dagId);
        validateRunId(dagRunId);
        if ("~".equals(dagRunId) || taskKeys == null || taskKeys.stream().anyMatch(key -> !JobGraph.validKey(key))) {
            throw WorkspaceApiException.badRequest("AIRFLOW_INVALID_TIMELINE", "请指定有效的运行和发布节点");
        }
        if (taskKeys.isEmpty()) return List.of();
        Set<String> approved = Set.copyOf(taskKeys);
        Map<String, Map<String, Object>> timeline = new LinkedHashMap<>();
        String path = dagId + "/dagRuns/" + dagRunId + "/taskInstances?limit=" + PAGE_SIZE;
        int offset = 0;
        int total = -1;
        do {
            // All generated tasks have map_index=-1. The server's default order by map_index
            // therefore cannot provide stable pagination. Order by the instance ID instead.
            var response = send(path + "&offset=" + offset + "&order_by=id", null);
            JsonNode page = WorkspaceJson.tryParse(response.body());
            if (response.statusCode() != 200 || page == null || !page.path("task_instances").isArray()
                    || !page.path("total_entries").isIntegralNumber() || !page.get("total_entries").canConvertToInt()) {
                throw timelineUnverified();
            }
            JsonNode instances = page.get("task_instances");
            int count = page.get("total_entries").intValue();
            if (count < offset || (total != -1 && count != total) || instances.size() > PAGE_SIZE
                    || instances.size() > count - offset || (instances.isEmpty() && count > offset)) throw timelineUnverified();
            total = count;
            for (JsonNode task : instances) {
                if (!dagId.equals(task.path("dag_id").textValue()) || !dagRunId.equals(task.path("dag_run_id").textValue())) {
                    throw timelineUnverified();
                }
                String id = task.path("task_id").textValue();
                if (id == null || !id.startsWith("node_")) continue;
                String key = id.substring("node_".length());
                if (!approved.contains(key)) continue;
                JsonNode index = task.path("map_index");
                if (!index.isIntegralNumber() || !index.canConvertToInt() || index.intValue() != -1 || timeline.containsKey(key)) {
                    throw timelineUnverified();
                }
                timeline.put(key, timelineEntry(task, key, origin));
            }
            offset += instances.size();
        }
        while (offset < total);
        return List.copyOf(timeline.values());
    }

    private static WorkspaceApiException timelineUnverified()
    {
        return new WorkspaceApiException(502, "AIRFLOW_TIMELINE_UNVERIFIED", "无法核实 Airflow 节点时间线");
    }

    // Project scalars only. Airflow task responses can contain rendered SQL, hostnames and operator arguments.
    private static Map<String, Object> timelineEntry(JsonNode task, String key, Instant origin)
    {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("taskKey", key);
        entry.put("status", switch (task.path("state").asText("")) {
            case "success" -> "SUCCEEDED";
            case "failed" -> "FAILED";
            case "skipped", "upstream_failed", "removed" -> "SKIPPED";
            case "running", "restarting" -> "RUNNING";
            case "queued", "scheduled", "up_for_retry", "up_for_reschedule", "deferred" -> "QUEUED";
            default -> "UNKNOWN";
        });
        JsonNode tries = task.path("try_number");
        if (tries.isIntegralNumber() && tries.canConvertToLong() && tries.longValue() >= 0 && tries.longValue() <= MAX_SAFE_INTEGER) {
            entry.put("attempts", tries.longValue());
        }
        Instant start = timestamp(task.path("start_date"));
        Instant end = timestamp(task.path("end_date"));
        Long offset = elapsed(origin, start);
        Long queued = elapsed(timestamp(task.path("queued_when")), start);
        if (offset != null) entry.put("offsetMs", offset);
        if (queued != null) entry.put("queueMs", queued);
        Long measured = elapsed(start, end);
        JsonNode duration = task.path("duration");
        if (duration.isNull() || duration.isMissingNode()) {
            if (measured != null) entry.put("durationMs", measured);
        }
        else if (duration.isNumber() && (start == null || end == null || measured != null)) {
            double millis = duration.doubleValue() * 1000;
            // Airflow stores fractional seconds. Allow only sub-millisecond rounding differences.
            if (millis >= 0 && millis <= MAX_SAFE_INTEGER && (measured == null || Math.abs(measured - millis) <= 1)) {
                entry.put("durationMs", Math.round(millis));
            }
        }
        return Map.copyOf(entry);
    }

    private static Instant timestamp(JsonNode value)
    {
        if (!value.isTextual()) return null;
        try {
            return Instant.parse(value.textValue());
        }
        catch (DateTimeParseException ignored) {
            return null;
        }
    }

    private static Long elapsed(Instant start, Instant end)
    {
        if (start == null || end == null || end.isBefore(start)) return null;
        Duration elapsed = Duration.between(start, end);
        return elapsed.compareTo(Duration.ofMillis(MAX_SAFE_INTEGER)) <= 0 ? elapsed.toMillis() : null;
    }

    private static boolean matchesRelease(JsonNode tags, String dagId, String sha256)
    {
        if (!tags.isArray()) {
            return false;
        }
        boolean matched = false;
        for (JsonNode tag : tags) {
            String name = tag.path("name").textValue();
            if (name == null || (tag.has("dag_id") && !dagId.equals(tag.path("dag_id").textValue()))) {
                return false;
            }
            if (name.startsWith(RELEASE_TAG)) {
                if (matched || !name.equals(RELEASE_TAG + sha256)) {
                    return false;
                }
                matched = true;
            }
        }
        return matched;
    }

    private static Run parseRun(HttpResponse<String> response, String dagId, String dagRunId, Dag expected)
    {
        JsonNode run = WorkspaceJson.tryParse(response.body());
        if (response.statusCode() != 200 || run == null || !dagId.equals(run.path("dag_id").textValue())
                || !dagRunId.equals(run.path("dag_run_id").textValue()) || !RUN_STATES.contains(run.path("state").asText(""))) {
            throw new WorkspaceApiException(502, "AIRFLOW_RUN_UNVERIFIED",
                    "无法核实 Airflow 运行记录（HTTP " + response.statusCode() + "），请先核查调度器，避免重复提交");
        }
        String version = bundleVersion(run);
        // Airflow 3.0 cannot pin a bundle version in a trigger request. Detect changes without resubmitting.
        if (expected != null) {
            if (!expected.bundleVersion().isEmpty() && !expected.bundleVersion().equals(version)) {
                throw new WorkspaceApiException(502, "AIRFLOW_RUN_VERSION_MISMATCH", "Airflow 返回的运行版本与提交前不符，请核查运行，避免重复提交");
            }
            for (JsonNode entry : run.path("dag_versions")) {
                if (!dagId.equals(entry.path("dag_id").textValue()) || !expected.bundleName().equals(entry.path("bundle_name").textValue())) {
                    throw new WorkspaceApiException(502, "AIRFLOW_RUN_VERSION_MISMATCH", "Airflow 返回的运行所属 DAG 或 bundle 不符，请核查运行，避免重复提交");
                }
            }
        }
        return new Run(dagId, dagRunId, run.path("state").textValue(), version);
    }

    private static String bundleVersion(JsonNode node)
    {
        JsonNode version = node.path("bundle_version");
        if (!version.isMissingNode() && !version.isNull() && !version.isTextual()) {
            throw new WorkspaceApiException(502, "AIRFLOW_VERSION_UNVERIFIED", "无法核实 Airflow bundle 版本");
        }
        return version.asText("");
    }

    private HttpResponse<String> send(String path, String body)
    {
        if (!isEnabled()) {
            throw new WorkspaceApiException(503, "AIRFLOW_NOT_CONFIGURED", "请检查 Airflow 3 服务地址、服务令牌和 HTTP 客户端配置");
        }
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(dagsUrl + path))
                .timeout(Duration.ofSeconds(15))
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + bearerToken);
        if (body != null) {
            request.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        }
        try {
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new WorkspaceApiException(502, "AIRFLOW_INTERRUPTED", "Airflow 请求已中断，请核查调度器状态");
        }
        catch (IOException e) {
            throw new WorkspaceApiException(502, "AIRFLOW_UNREACHABLE", "Airflow 通信失败，请核查调度器状态");
        }
    }

    private static String dagsUrl(String baseUrl)
    {
        if (baseUrl == null || baseUrl.isBlank()) {
            return null;
        }
        try {
            URI uri = URI.create(baseUrl.strip());
            if (uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                    || !("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))) {
                return null;
            }
            String base = uri.toString().replaceFirst("/+$", "");
            return base + (base.endsWith("/api/v2") ? "/dags/" : "/api/v2/dags/");
        }
        catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static void validateDagId(String dagId)
    {
        if (dagId == null || !dagId.matches("[A-Za-z0-9_.-]{1,250}") || dagId.equals(".") || dagId.equals("..")) {
            throw WorkspaceApiException.badRequest("AIRFLOW_INVALID_DAG_ID", "Airflow DAG ID 无效");
        }
    }

    private static void validateRunId(String runId)
    {
        if (runId == null || !runId.matches("[A-Za-z0-9_.~:+-]{1,250}") || runId.equals(".") || runId.equals("..")) {
            throw WorkspaceApiException.badRequest("AIRFLOW_INVALID_RUN_ID", "Airflow 运行 ID 无效");
        }
    }
}
