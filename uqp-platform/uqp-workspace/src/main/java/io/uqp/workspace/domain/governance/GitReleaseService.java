package io.uqp.workspace.domain.governance;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;
import io.uqp.workspace.domain.engineering.Airflow3Client;
import io.uqp.workspace.domain.engineering.EngineeringStore;
import io.uqp.workspace.domain.engineering.JobAssets;
import io.uqp.workspace.domain.engineering.JobGraph;
import io.uqp.workspace.domain.engineering.JobNotificationDispatcher;
import io.uqp.workspace.domain.engineering.JobParameters;
import io.uqp.workspace.store.WorkspaceStore;
import io.uqp.workspace.support.JobAccess;
import org.jdbi.v3.core.Jdbi;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.http.HttpClient;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static io.uqp.workspace.support.StoreSupport.newId;
import static io.uqp.workspace.support.StoreSupport.str;

/** Git owns review decisions. Airflow owns schedule execution and retry after the protected ref is merged. */
public final class GitReleaseService implements AutoCloseable
{
    public static final String REPAIR_PROTOCOL = "uqp-repair-v1";

    private static final Logger log = LoggerFactory.getLogger(GitReleaseService.class);
    private final PrincipalStore principals;
    private final ApprovalStore approvals;
    private final EngineeringStore jobs;
    private final WorkspaceStore audit;
    private final GitReleaseLedger ledger;
    private final GitBackfillDispatcher backfills;
    private final ScheduledRunRegistry schedules;
    private final Map<String, GitTarget> targets;
    private final GitReviewAdapter git;
    private final Airflow3Client airflow;
    private final JobNotificationDispatcher notifier;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("workspace-git-releases").factory());

    public GitReleaseService(Jdbi db, PrincipalStore principals, ApprovalStore approvals, EngineeringStore jobs,
            WorkspaceStore audit, HttpClient http, String jsonConfig, GitReviewAdapter adapter, String airflowToken)
    {
        this(db, principals, approvals, jobs, audit, http, jsonConfig, adapter, airflowToken, null);
    }

    public GitReleaseService(Jdbi db, PrincipalStore principals, ApprovalStore approvals, EngineeringStore jobs,
            WorkspaceStore audit, HttpClient http, String jsonConfig, GitReviewAdapter adapter, String airflowToken,
            JobNotificationDispatcher notifier)
    {
        this.principals = principals;
        this.approvals = approvals;
        this.jobs = jobs;
        this.audit = audit;
        this.notifier = notifier;
        this.ledger = new GitReleaseLedger(db);
        this.backfills = new GitBackfillDispatcher(db, jobs);
        JsonNode config = WorkspaceJson.tryParse(jsonConfig);
        if (config == null || !config.isObject()) throw new IllegalArgumentException("Invalid Git release configuration");
        targets = GitTarget.parse(config);
        git = adapter;
        airflow = new Airflow3Client(GitTarget.required(config, "airflowUrl"), airflowToken, http);
        if (!airflow.isEnabled()) throw new IllegalArgumentException("Airflow 3 service authentication required");
        schedules = new ScheduledRunRegistry(db, airflow);
    }

    public boolean connected()
    {
        return git != null;
    }

    public void start()
    {
        worker.scheduleWithFixedDelay(this::refresh, 10, 30, TimeUnit.SECONDS);
    }

    @Override
    public void close()
    {
        worker.shutdownNow();
    }

    private GitTarget target(String tenant, String id)
    {
        GitTarget t = targets.get(id);
        if (t == null || !t.tenant().equals(tenant)) throw WorkspaceApiException.notFound("未配置该租户的仓库");
        return t;
    }

    Map<String, Object> repositories(AuthenticatedUser user, String jobId)
    {
        if (jobId != null && !jobId.isBlank()) jobs.getJob(user, jobId, JobAccess.Action.VIEW);
        return Map.of("enabled", true, "connected", git != null, "repositories", targets.values().stream()
                        .filter(t -> t.tenant().equals(user.tenant())).map(GitTarget::view).toList(),
                "selected", jobId == null || jobId.isBlank() ? Map.of() : ledger.selected(user.tenant(), jobId));
    }

    Map<String, Object> submit(AuthenticatedUser user, String ip, String requesterId, String title, String reason,
            Map<String, Object> job, Map<String, Object> sp, List<Map<String, Object>> tasks, JsonNode request)
    {
        requireAdapter();
        GitTarget t = target(user.tenant(), request.path("repositoryId").asText(""));
        String jobId = str(job.get("id"));
        String folder = GitTarget.directory(request.path("directory").asText(""));
        String path = t.path(folder, jobId);
        for (GitTarget other : targets.values()) {
            if (other != t && other.project().equals(t.project()) && other.branch().equals(t.branch())
                    && other.root().length() >= t.root().length() && (other.root().isEmpty() || path.startsWith(other.root() + "/"))) {
                throw WorkspaceApiException.forbidden("GIT_DIRECTORY_ASSIGNED", "该目录另有绑定，请选择对应仓库和审核范围");
            }
        }
        if (reviewers(t, user.account()).isEmpty()) {
            throw WorkspaceApiException.forbidden("SELF_APPROVAL_DENIED", "该目录没有独立于申请人的审核人");
        }
        Map<String, Object> payload = EtlRelease.snapshot(job, sp, t.dagId(jobId), tasks);
        t.bind(payload, folder);
        // Opt in only at submission. Reconciliation must render older approvals byte for byte.
        if (JobGraph.parse(WorkspaceJson.MAPPER.valueToTree(tasks)).explicit()) {
            payload.put("repairProtocol", REPAIR_PROTOCOL);
        }
        String digest = ApprovalStore.sha256Hex(ApprovalStore.canonicalJson(payload));
        String id = newId("apr");
        GitDagFile.render(WorkspaceJson.MAPPER.valueToTree(payload), digest, id);
        ledger.create(user, requesterId, id, title, reason, payload, digest, job);
        audit.audit(user.tenant(), user.account(), "GIT_RELEASE_REQUEST", "approval", id, ip,
                Map.of("jobId", jobId, "repositoryId", t.id(), "path", path, "payloadSha256", digest));
        return sync(user, id);
    }

    private static List<String> reviewers(GitTarget target, String requester)
    {
        return target.reviewers().stream().filter(account -> !account.equalsIgnoreCase(requester)).toList();
    }

    Map<String, Object> sync(AuthenticatedUser user, String id)
    {
        requireAdapter();
        Map<String, Object> current = approvals.get(user, id);
        if (!WorkspaceJson.MAPPER.valueToTree(current.get("payload")).has("repositoryId")) {
            throw WorkspaceApiException.badRequest("NOT_GIT_RELEASE", "该申请未绑定 Git 仓库");
        }
        reconcile(user.tenant(), id, user);
        return approvals.get(user, id);
    }

    // A merged DAG activates its cron or asset trigger. Local draft approvals and manual-only DAGs
    // have no automatic trigger and do not use this production Git guard.
    static void requireEnabledSchedule(String cron, boolean enabled)
    {
        requireEnabledSchedule(cron, enabled, false);
    }

    static void requireEnabledSchedule(String cron, boolean enabled, boolean hasAssetTrigger)
    {
        if (!enabled && (!cron.isBlank() || hasAssetTrigger)) {
            throw new WorkspaceApiException(409, "SCHEDULE_PAUSED", "计划已停用，请先启用计划或移除自动触发配置后再提交 Git 发布");
        }
    }

    void requireAdapter()
    {
        if (git == null) {
            throw new WorkspaceApiException(503, "GIT_REVIEW_NOT_CONFIGURED", "企业 Git 审核尚未接入，未提交任何文件");
        }
    }

    /** Reconcile existing runs before claiming a backfill or repair. Never resubmit an ambiguous run. */
    public synchronized void refresh()
    {
        if (git == null) return;
        try {
            for (var row : ledger.pending()) {
                try {
                    reconcile(str(row.get("tenant")), str(row.get("id")), null);
                }
                catch (RuntimeException error) {
                    log.warn("Git release reconciliation failed for {} ({})", row.get("id"), error.getClass().getSimpleName());
                }
            }
            ledger.refreshRuns(airflow, jobs, notifier);
            backfills.dispatch(this);
        }
        catch (RuntimeException error) {
            log.warn("Git release refresh interrupted ({})", error.getClass().getSimpleName());
        }
    }

    private void reconcile(String tenant, String id, AuthenticatedUser actor)
    {
        GitReleaseLedger.Item item = ledger.claim(tenant, id);
        if (item == null) return;
        Map<String, Object> result = item.result();
        boolean submitting = !result.containsKey("reviewNumber");
        String previous = str(result.get("phase"));
        String phase;
        try {
            if (submitting) {
                if (actor == null || !actor.account().equals(item.requester())) {
                    throw WorkspaceApiException.forbidden("RELEASE_REQUESTER_REQUIRED", "仅原申请人可重试 Git 提交");
                }
                Map<String, Object> job = jobs.requirePublishableJob(actor, item.job());
                requireEnabledSchedule(item.payload().path("scheduleCron").asText(""), Boolean.TRUE.equals(job.get("enabled")),
                        JobAssets.parse(item.payload().get("triggerConfig")).hasAssetTrigger());
                // A retry may recover an already pushed branch. Resend only the frozen file, never a later draft.
                if (!str(job.get("projectId")).equals(item.payload().path("projectId").asText(""))) {
                    throw new WorkspaceApiException(409, "PROJECT_CHANGED", "发布期间项目已变更，请核对作业归属");
                }
            }
            result.remove("message");
            phase = advance(item);
        }
        catch (WorkspaceApiException error) {
            if (submitting && (error.status() == 403 || error.status() == 404)) {
                ledger.finish(item, previous);
                throw error;
            }
            phase = submitting ? "SUBMIT_FAILED" : str(result.get("phase"));
            result.put("message", error.code() + " · " + error.getMessage());
        }
        catch (RuntimeException error) {
            phase = submitting ? "SUBMIT_FAILED" : str(result.get("phase"));
            result.put("message", "暂时无法确认远端结果，请同步原单");
            log.warn("Git review {} failed ({})", id, error.getClass().getSimpleName());
        }
        ledger.finish(item, phase);
        if (!phase.equals(previous)) {
            audit.audit(tenant, actor == null ? "workspace" : actor.account(), "GIT_RELEASE_" + phase,
                    "approval", id, "", Map.of("jobId", item.job(), "payloadSha256", item.sha(),
                            "commitSha", str(result.get("commitSha")), "reviewer", str(result.get("reviewer"))));
        }
    }

    private String advance(GitReleaseLedger.Item item)
    {
        JsonNode p = item.payload();
        GitTarget t = verify(item.tenant(), item.job(), item.sha(), p, true);
        String branch = "uqp/" + item.id();
        String path = p.path("path").asText();
        String file = GitDagFile.render(p, item.sha(), item.id());
        Map<String, Object> out = item.result();
        List<String> reviewers = reviewers(t, item.requester());
        if (!out.containsKey("reviewNumber")) {
            var review = git.submit(t.project(), t.branch(), branch, path, file,
                    "UQP " + item.job() + " " + item.id(), reviewers, item.requester());
            if (review == null || review.commitSha() == null || !review.commitSha().matches("[a-f0-9]{40}|[a-f0-9]{64}")
                    || review.number() <= 0 || !review.url().startsWith("https://")) {
                throw new WorkspaceApiException(502, "GIT_REVIEW_UNVERIFIED", "无法核实审核单，请同步原单");
            }
            out.put("commitSha", review.commitSha());
            out.put("reviewNumber", review.number());
            out.put("reviewUrl", review.url());
            return "REVIEWING";
        }
        var review = new GitReviewAdapter.Review(str(out.get("commitSha")),
                ((Number) out.get("reviewNumber")).longValue(), str(out.get("reviewUrl")));
        var decision = git.inspect(t.project(), t.branch(), branch, path, file, review, reviewers, item.requester());
        if ("REVIEWING".equals(decision.state()) || "CLOSED".equals(decision.state())) return decision.state();
        if (!"MERGED".equals(decision.state()) || !reviewers.contains(decision.reviewer()) || decision.mergeSha() == null
                || !decision.mergeSha().matches("[a-f0-9]{40}|[a-f0-9]{64}")) {
            throw new WorkspaceApiException(409, "GIT_REVIEW_UNVERIFIED", "未核实独立审核人或合并提交");
        }
        out.put("mergeSha", decision.mergeSha());
        out.put("reviewer", decision.reviewer());
        out.put("phase", "WAITING_AIRFLOW");
        var dag = airflow.verifyDag(p.path("dagId").asText(), t.bundle(), item.sha());
        out.put("bundleVersion", dag.bundleVersion());
        out.put("paused", dag.paused());
        if (dag.paused()) out.put("message", "版本已加载，DAG 保持暂停");
        return "PUBLISHED";
    }

    private GitTarget verify(String tenant, String job, String sha, JsonNode p, boolean reviewing)
    {
        if (p == null || !job.equals(p.path("jobId").asText()) ||
                !sha.equals(ApprovalStore.sha256Hex(ApprovalStore.canonicalJson(p)))) {
            throw WorkspaceApiException.forbidden("PAYLOAD_MISMATCH", "发布版本校验失败");
        }
        GitTarget t = target(tenant, p.path("repositoryId").asText(""));
        t.check(p, reviewing);
        Map<String, Object> sp = principals.requireActiveServicePrincipal(tenant, p.path("servicePrincipalId").asText());
        if (!str(sp.get("oauthClientId")).equals(p.path("servicePrincipalClientId").asText())) {
            throw WorkspaceApiException.forbidden("SERVICE_PRINCIPAL_CHANGED", "服务主体绑定已变更");
        }
        return t;
    }

    EtlRelease release(Map<String, Object> job, String id, String digest, JsonNode payload)
    {
        GitTarget t = verify(str(job.get("tenantId")), str(job.get("id")), digest, payload, false);
        if (!str(job.get("projectId")).equals(payload.path("projectId").asText(""))) {
            throw WorkspaceApiException.forbidden("PROJECT_CHANGED", "已发布版本的项目已变化");
        }
        int maxConc = payload.has("maxConcurrentRuns") ? Math.max(1, Math.min(20, payload.path("maxConcurrentRuns").asInt(1))) : 1;
        Map<String, String> params = payload.has("parameters") ? JobParameters.normalize(payload.get("parameters")) : Map.of();
        JobAssets.Spec assets = payload.has("triggerConfig") ? JobAssets.parse(payload.get("triggerConfig")) : JobAssets.Spec.EMPTY;
        return new EtlRelease(id, digest, payload.path("servicePrincipalClientId").asText(),
                WorkspaceJson.MAPPER.convertValue(payload.get("tasks"), new com.fasterxml.jackson.core.type.TypeReference<>() {}),
                payload.path("dagId").asText(), t.bundle(), payload.path("timezone").asText(), maxConc, params, assets);
    }

    public String registerScheduledRun(String tenant, String jobId, String approvalId, String sha, String sourceRunId, String clientId)
    {
        requireAdapter();
        return schedules.register(this, tenant, jobId, approvalId, sha, sourceRunId, clientId, false);
    }

    public String recordScheduledRun(String tenant, String jobId, String approvalId, String sha, String sourceRunId, String clientId)
    {
        requireAdapter();
        return schedules.register(this, tenant, jobId, approvalId, sha, sourceRunId, clientId, true);
    }

    public List<Map<String, Object>> failedRunTimeline(String dagId, String dagRunId, String bundle, String version, java.time.Instant origin,
            java.util.Set<String> taskKeys)
    {
        if (!"failed".equals(airflow.getDagRun(dagId, dagRunId, bundle, version).state())) {
            throw new WorkspaceApiException(409, "JOB_REPAIR_UNAVAILABLE", "远端运行已不处于失败状态，请核对调度器");
        }
        return taskTimeline(dagId, dagRunId, origin, taskKeys);
    }

    public List<Map<String, Object>> taskTimeline(String dagId, String dagRunId, java.time.Instant origin,
            java.util.Set<String> taskKeys)
    {
        return airflow.taskTimeline(dagId, dagRunId, origin, taskKeys);
    }

    public Airflow3Client.Run trigger(EtlRelease release, String runId)
    {
        return trigger(release, runId, null);
    }

    public Airflow3Client.Run trigger(EtlRelease release, String runId, LocalDate businessDate)
    {
        return trigger(release, runId, businessDate, ignored -> {});
    }

    public Airflow3Client.Run trigger(EtlRelease release, String runId, LocalDate businessDate, Consumer<String> onPinned)
    {
        return trigger(release, runId, businessDate, Map.of(), onPinned);
    }

    public Airflow3Client.Run trigger(EtlRelease release, String runId, LocalDate businessDate,
            Map<String, String> parameters, Consumer<String> onPinned)
    {
        String externalId = "uqp_" + runId;
        Map<String, Object> conf = new LinkedHashMap<>();
        conf.put("approvalId", release.approvalId());
        conf.put("payloadSha256", release.payloadSha256());
        conf.put("runId", runId);
        if (businessDate != null) conf.put("businessDate", businessDate.toString());
        if (parameters != null && !parameters.isEmpty()) conf.put("parameters", parameters);
        var accepted = airflow.triggerDagRun(release.dagId(), release.bundle(), release.payloadSha256(), externalId, conf, version -> {
            ledger.pinRun(release, runId, version);
            onPinned.accept(version);
        });
        if (!List.of("queued", "running").contains(accepted.state())) return accepted;
        try {
            return airflow.getDagRun(release.dagId(), externalId, release.bundle(), accepted.bundleVersion());
        }
        catch (WorkspaceApiException unavailable) {
            // A confirmed submission remains in progress while the status endpoint is unavailable.
            return accepted;
        }
    }
}
