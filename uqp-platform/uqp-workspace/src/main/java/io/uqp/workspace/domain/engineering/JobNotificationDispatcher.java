package io.uqp.workspace.domain.engineering;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.domain.engineering.EngineeringStore.JobAlertTarget;
import io.uqp.workspace.store.WorkspaceStore;
import io.uqp.workspace.support.OutboundUrlGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Production SSRF-safe Webhook notification & SLA duration-threshold alert dispatcher for UQP Jobs.
 *
 * <p>Covers all three execution paths (Direct, Hosted Airflow 3, Enterprise Git Airflow 3) without ever leaking
 * SQL, table rows, personal tokens, or webhook query-string secrets into payloads, logs, or audit trails.
 */
public final class JobNotificationDispatcher implements AutoCloseable
{
    public static final String EVENT_STARTED = "JOB_RUN_STARTED";
    public static final String EVENT_SUCCEEDED = "JOB_RUN_SUCCEEDED";
    public static final String EVENT_FAILED = "JOB_RUN_FAILED";
    public static final String EVENT_DURATION_WARNING = "JOB_DURATION_WARNING";
    public static final String EVENT_TEST = "JOB_NOTIFICATION_TEST";

    private static final Logger log = LoggerFactory.getLogger(JobNotificationDispatcher.class);
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private final EngineeringStore engineeringStore;
    private final WorkspaceStore workspaceStore;
    private final HttpClient http;
    private final ExecutorService executor;

    public JobNotificationDispatcher(EngineeringStore engineeringStore, WorkspaceStore workspaceStore, HttpClient http)
    {
        this.engineeringStore = engineeringStore;
        this.workspaceStore = workspaceStore;
        this.http = http == null
                ? HttpClient.newBuilder().connectTimeout(TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build()
                : http;
        this.executor = new ThreadPoolExecutor(
                1, 4, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(256),
                Thread.ofPlatform().daemon().name("workspace-job-alerts-", 0).factory());
    }

    @Override
    public void close()
    {
        executor.shutdownNow();
    }

    /** Fires optional start notification asynchronously. Never throws into the caller's execution path. */
    public void onRunStarted(String tenant, String jobId, String runId, String triggerType, String scheduler)
    {
        JobAlertTarget target = loadTargetSafe(tenant, jobId);
        if (target == null || !flag(target.notifications(), "onStart")) {
            return;
        }
        String url = webhookUrl(target.notifications());
        if (url.isEmpty()) {
            return;
        }
        submitAsync(url, buildPayload(EVENT_STARTED, tenant, jobId, target.jobName(), runId,
                "RUNNING", triggerType, scheduler, 0L, target.durationThresholdSec()));
    }

    /** Fires terminal status notification (success/failure) and optional duration threshold warning asynchronously. */
    public void onRunTerminal(String tenant, String jobId, String runId, String finalStatus,
            String triggerType, String scheduler, long durationMs)
    {
        JobAlertTarget target = loadTargetSafe(tenant, jobId);
        if (target == null) {
            return;
        }
        String url = webhookUrl(target.notifications());
        if (url.isEmpty()) {
            return;
        }
        if ("FAILED".equals(finalStatus) && flag(target.notifications(), "onFailure")) {
            submitAsync(url, buildPayload(EVENT_FAILED, tenant, jobId, target.jobName(), runId,
                    finalStatus, triggerType, scheduler, durationMs, target.durationThresholdSec()));
        }
        else if ("SUCCEEDED".equals(finalStatus) && flag(target.notifications(), "onSuccess")) {
            submitAsync(url, buildPayload(EVENT_SUCCEEDED, tenant, jobId, target.jobName(), runId,
                    finalStatus, triggerType, scheduler, durationMs, target.durationThresholdSec()));
        }
        checkDurationThreshold(target, tenant, jobId, runId, finalStatus, triggerType, scheduler, durationMs);
    }

    /**
     * Checks whether a still-running job has crossed its configured SLA duration threshold.
     * Uses an atomic DB claim ({@code duration_warning_sent}) so multi-replica pods alert at most once per run.
     */
    public void checkRunningDurationWarning(String tenant, String jobId, String runId,
            String triggerType, String scheduler, long elapsedMs)
    {
        JobAlertTarget target = loadTargetSafe(tenant, jobId);
        if (target == null) {
            return;
        }
        checkDurationThreshold(target, tenant, jobId, runId, "RUNNING", triggerType, scheduler, elapsedMs);
    }

    /** Synchronous test dispatch for operator verification (returns HTTP status and redacted target host). */
    public Map<String, Object> sendTest(String tenant, String jobId, String actor, String clientIp)
    {
        JobAlertTarget target = engineeringStore.loadAlertTarget(tenant, jobId);
        if (target == null) {
            throw WorkspaceApiException.notFound("作业不存在或不属于当前租户");
        }
        String url = webhookUrl(target.notifications());
        if (url.isEmpty()) {
            throw WorkspaceApiException.badRequest("WEBHOOK_NOT_CONFIGURED", "请先配置并保存告警 Webhook URL 后再测试");
        }
        URI validated = OutboundUrlGuard.validate(url);
        Map<String, Object> payload = buildPayload(EVENT_TEST, tenant, jobId, target.jobName(), "test-probe",
                "TEST", "MANUAL", "WORKSPACE", 0L, target.durationThresholdSec());
        int statusCode = post(validated, payload);
        boolean ok = statusCode >= 200 && statusCode < 300;
        auditSafe(tenant, actor, ok ? "JOB_NOTIFICATION_TEST_OK" : "JOB_NOTIFICATION_TEST_FAILED", jobId, clientIp,
                Map.of("event", EVENT_TEST, "host", safeOrigin(validated), "httpStatus", statusCode));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("delivered", ok);
        out.put("httpStatus", statusCode);
        out.put("targetHost", safeOrigin(validated));
        out.put("event", EVENT_TEST);
        return out;
    }

    private void checkDurationThreshold(JobAlertTarget target, String tenant, String jobId, String runId,
            String status, String triggerType, String scheduler, long durationMs)
    {
        Integer thresholdSec = target.durationThresholdSec();
        if (thresholdSec == null || thresholdSec <= 0 || !flag(target.notifications(), "onDurationWarning")) {
            return;
        }
        if (durationMs < thresholdSec.longValue() * 1000L) {
            return;
        }
        String url = webhookUrl(target.notifications());
        if (url.isEmpty()) {
            return;
        }
        boolean claimed = false;
        try {
            claimed = engineeringStore.claimDurationWarning(tenant, jobId, runId);
        }
        catch (RuntimeException ignored) {
            return;
        }
        if (!claimed) {
            return;
        }
        submitAsync(url, buildPayload(EVENT_DURATION_WARNING, tenant, jobId, target.jobName(), runId,
                status, triggerType, scheduler, durationMs, thresholdSec));
    }

    private void submitAsync(String rawUrl, Map<String, Object> payload)
    {
        try {
            executor.execute(() -> deliver(rawUrl, payload));
        }
        catch (RejectedExecutionException full) {
            log.warn("Dropped job notification {} for job {} because alert queue is full",
                    payload.get("event"), payload.get("jobId"));
        }
    }

    private void deliver(String rawUrl, Map<String, Object> payload)
    {
        String tenant = String.valueOf(payload.getOrDefault("tenant", ""));
        String jobId = String.valueOf(payload.getOrDefault("jobId", ""));
        String event = String.valueOf(payload.getOrDefault("event", ""));
        String host = "unknown";
        try {
            URI validated = OutboundUrlGuard.validate(rawUrl);
            host = safeOrigin(validated);
            int code = post(validated, payload);
            boolean ok = code >= 200 && code < 300;
            auditSafe(tenant, "system", ok ? "JOB_NOTIFICATION_SENT" : "JOB_NOTIFICATION_FAILED", jobId, "",
                    Map.of("event", event, "runId", payload.get("runId"), "host", host, "httpStatus", code));
            if (!ok) {
                log.warn("Job notification {} for job {} returned HTTP {} from {}", event, jobId, code, host);
            }
        }
        catch (WorkspaceApiException blocked) {
            auditSafe(tenant, "system", "JOB_NOTIFICATION_BLOCKED", jobId, "",
                    Map.of("event", event, "runId", payload.get("runId"), "code", blocked.code()));
            log.warn("Job notification {} for job {} blocked ({})", event, jobId, blocked.code());
        }
        catch (RuntimeException err) {
            auditSafe(tenant, "system", "JOB_NOTIFICATION_FAILED", jobId, "",
                    Map.of("event", event, "runId", payload.get("runId"), "host", host, "error", err.getClass().getSimpleName()));
            log.warn("Job notification {} for job {} failed ({})", event, jobId, err.getClass().getSimpleName());
        }
    }

    private int post(URI uri, Map<String, Object> payload)
    {
        if (http.followRedirects() != HttpClient.Redirect.NEVER) {
            throw WorkspaceApiException.badRequest("SSRF_BLOCKED", "禁止跟随 Webhook 重定向");
        }
        try {
            HttpRequest req = HttpRequest.newBuilder(uri)
                    .timeout(TIMEOUT)
                    .header("Content-Type", "application/json; charset=utf-8")
                    .header("User-Agent", "UQP-Workspace-Alerts/1.0")
                    .POST(HttpRequest.BodyPublishers.ofString(WorkspaceJson.write(payload), StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return resp.statusCode();
        }
        catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new WorkspaceApiException(504, "WEBHOOK_INTERRUPTED", "Webhook 通知发送被中断");
        }
        catch (Exception ex) {
            throw new WorkspaceApiException(502, "WEBHOOK_DELIVERY_FAILED", "无法连接告警 Webhook 服务：" + ex.getClass().getSimpleName());
        }
    }

    static Map<String, Object> buildPayload(String event, String tenant, String jobId, String jobName, String runId,
            String status, String triggerType, String scheduler, long durationMs, Integer durationThresholdSec)
    {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("event", event);
        p.put("tenant", tenant);
        p.put("jobId", jobId);
        p.put("jobName", jobName == null ? "" : jobName);
        p.put("runId", runId);
        p.put("status", status);
        p.put("triggerType", triggerType == null ? "MANUAL" : triggerType);
        p.put("scheduler", scheduler == null ? "DIRECT" : scheduler);
        p.put("durationMs", Math.max(0L, durationMs));
        if (durationThresholdSec != null) {
            p.put("durationThresholdSec", durationThresholdSec);
        }
        // Provide a concise text summary compatible with common enterprise bots (DingTalk / Feishu / Slack)
        p.put("text", "[UQP 作业通知] " + event + " · 作业「" + (jobName == null ? jobId : jobName)
                + "」(" + jobId + ") 运行 " + runId + " 状态=" + status + "，耗时=" + Math.max(0L, durationMs) + "ms");
        p.put("timestamp", Instant.now().toString());
        return p;
    }

    private JobAlertTarget loadTargetSafe(String tenant, String jobId)
    {
        if (engineeringStore == null || tenant == null || jobId == null) {
            return null;
        }
        try {
            return engineeringStore.loadAlertTarget(tenant, jobId);
        }
        catch (RuntimeException err) {
            log.warn("Unable to load job notification settings for {} ({})", jobId, err.getClass().getSimpleName());
            return null;
        }
    }

    private void auditSafe(String tenant, String actor, String action, String jobId, String ip, Map<String, Object> detail)
    {
        if (workspaceStore == null) {
            return;
        }
        try {
            workspaceStore.audit(tenant, actor, action, "job", jobId, ip == null ? "" : ip, detail);
        }
        catch (RuntimeException ignored) {
            // Never let audit errors interrupt background alert delivery
        }
    }

    private static String webhookUrl(JsonNode notifications)
    {
        if (notifications == null || !notifications.isObject()) {
            return "";
        }
        return notifications.path("webhookUrl").asText("").trim();
    }

    private static boolean flag(JsonNode notifications, String field)
    {
        return notifications != null && notifications.isObject() && notifications.path(field).asBoolean(false);
    }

    private static String safeOrigin(URI uri)
    {
        int port = uri.getPort();
        return uri.getScheme() + "://" + uri.getHost() + (port > 0 ? ":" + port : "");
    }
}
