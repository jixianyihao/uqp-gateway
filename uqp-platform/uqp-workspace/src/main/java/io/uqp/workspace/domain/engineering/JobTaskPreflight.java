package io.uqp.workspace.domain.engineering;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.api.SavedQueryParameters;
import io.uqp.workspace.auth.WorkspaceAuth;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;
import io.uqp.workspace.domain.governance.GitDagFile;
import io.uqp.workspace.gateway.TrinoStatementBridge;
import io.uqp.workspace.store.WorkspaceStore;
import io.uqp.workspace.support.RouteSupport;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static io.uqp.workspace.support.StoreSupport.nonBlank;
import static io.uqp.workspace.support.StoreSupport.str;

/** Resolves saved queries and checks every task with the caller's credentials before submission. */
public final class JobTaskPreflight
{
    private final WorkspaceStore workspaceStore;
    private final WorkspaceAuth auth;
    private final TrinoStatementBridge bridge;
    private final AirflowClient airflow;
    private final SparkEtlClient sparkEtl;
    private final RunnerCredentials hosted;
    private final boolean localTrinoOnly;
    private final EngineeringStore engineeringStore;

    public JobTaskPreflight(WorkspaceStore workspaceStore, WorkspaceAuth auth, TrinoStatementBridge bridge,
            AirflowClient airflow, SparkEtlClient sparkEtl)
    {
        this(workspaceStore, auth, bridge, airflow, sparkEtl, null);
    }

    public JobTaskPreflight(WorkspaceStore workspaceStore, WorkspaceAuth auth, TrinoStatementBridge bridge,
            AirflowClient airflow, SparkEtlClient sparkEtl, EngineeringStore engineeringStore)
    {
        this(workspaceStore, auth, bridge, airflow, sparkEtl, engineeringStore, null, false);
    }

    public JobTaskPreflight(WorkspaceStore workspaceStore, WorkspaceAuth auth, TrinoStatementBridge bridge,
            AirflowClient airflow, SparkEtlClient sparkEtl, EngineeringStore engineeringStore,
            RunnerCredentials hosted, boolean localTrinoOnly)
    {
        this.engineeringStore = engineeringStore;
        this.workspaceStore = workspaceStore;
        this.auth = auth;
        this.bridge = bridge;
        this.airflow = airflow;
        this.sparkEtl = sparkEtl;
        this.hosted = hosted;
        this.localTrinoOnly = localTrinoOnly;
    }

    public boolean hostedDags()
    {
        return hosted != null;
    }

    /** Validate scheduler capabilities without asking for any personal grant at runtime. */
    public void requireHostedTarget(Map<String, Object> job, String client, List<Map<String, Object>> tasks)
    {
        if (!hostedDags()) return;
        if (releaseDagId().isBlank() || !hosted.configured(str(job.get("tenantId")), client)) {
            throw new WorkspaceApiException(503, "HOSTED_RUNNER_NOT_CONFIGURED", "当前租户的服务主体尚未绑定 Airflow 执行器");
        }
        GitDagFile.validateSchedule(str(job.get("scheduleCron")), str(job.get("timezone")));
        if (localTrinoOnly && tasks.stream().anyMatch(t -> !"TRINO".equals(t.get("engine")) || t.containsKey("quality"))) {
            throw WorkspaceApiException.badRequest("LOCAL_AIRFLOW_UNSUPPORTED_TASK",
                    "当前本地 Airflow 执行器支持 Trino SQL。Spark 和质量回调任务需配置企业执行器");
        }
    }

    boolean localTrinoOnly()
    {
        return localTrinoOnly;
    }

    /** Direct execution has no Airflow release binding. */
    public String releaseDagId()
    {
        return airflow != null && airflow.isEnabled() ? airflow.defaultDagId() : "";
    }

    public record CheckedTasks(List<Map<String, Object>> tasks, @JsonIgnore String ssoToken)
    {
        @Override
        public String toString()
        {
            return "CheckedTasks[count=" + tasks.size() + "]";
        }
    }

    public CheckedTasks check(AuthenticatedUser user, String clientIp, Map<String, Object> job, boolean gitMode)
    {
        JsonNode tasks = WorkspaceJson.MAPPER.valueToTree(job.get("tasks"));
        Map<String, String> parameters = JobParameters.fromMap(job.get("parameters"));
        List<Map<String, Object>> resolved = resolveJobTasks(user, job, tasks, parameters);
        String ssoToken = auth.requireUserSsoToken(user);
        preflightResolvedTasks(user, clientIp, str(job.get("id")), resolved, parameters, ssoToken, gitMode);
        // A flow can be edited or unshared while the gateway is checking its tables.
        if (tasks.path(0).has("qualitySource")) QualityBinding.verifyDraft(engineeringStore, user, tasks);
        return new CheckedTasks(resolved, ssoToken);
    }

    private List<Map<String, Object>> resolveJobTasks(AuthenticatedUser user, Map<String, Object> job, JsonNode tasksNode,
            Map<String, String> parameters)
    {
        if (tasksNode == null || !tasksNode.isArray() || tasksNode.isEmpty()) {
            throw WorkspaceApiException.badRequest("EMPTY_JOB_TASKS", "该作业尚未配置任何 SQL 任务节点");
        }
        JobGraph.parse(tasksNode);
        JobBusinessDate.offset(tasksNode);
        QualityBinding.verifyDraft(engineeringStore, user, tasksNode);
        List<Map<String, Object>> resolved = new ArrayList<>();
        int idx = 0;
        for (JsonNode t : tasksNode) {
            Map<String, Object> task = resolveTask(t, ++idx, qid ->
                    workspaceStore.getQuery(user.tenant(), user.account(), RouteSupport.isTenantAdmin(user), qid));
            if (QuerySchedule.matches(job)) {
                SavedQueryParameters.requireSchedulable(str(task.get("sql")));
            }
            resolved.add(task);
        }
        JobParameters.validateTasks(WorkspaceJson.MAPPER.valueToTree(resolved), parameters);
        return resolved;
    }

    /** Share the exact field precedence and defaults with review, without executing a preflight. */
    public static Map<String, Object> resolveTask(JsonNode t, int idx, Function<String, Map<String, Object>> loadQuery)
    {
        Integer offset = JobBusinessDate.readOffset(t);
        String sql = t.path("sql").asText("");
        if (offset == null) sql = sql.trim();
        String cid = t.path("cid").asText("").trim();
        String engine = nonBlank(t.path("engine").asText(""), "TRINO").toUpperCase();
        String catalog = t.path("catalog").asText("").trim();
        String schema = t.path("schema").asText("").trim();
        boolean readOnly = t.path("readOnly").asBoolean(true);
        String qid = t.path("queryId").asText("").trim();
        if (!qid.isEmpty()) {
            Map<String, Object> q = loadQuery.apply(qid);
            if (sql.isEmpty()) {
                sql = str(q.get("sql")).trim();
                if (cid.isEmpty()) cid = str(q.get("cid")).trim();
                if (catalog.isEmpty()) catalog = str(q.get("catalog")).trim();
                if (schema.isEmpty()) schema = str(q.get("schema")).trim();
                engine = nonBlank(str(q.get("engine")), engine).toUpperCase();
            }
        }
        if (sql.isEmpty() || (offset != null && sql.isBlank())) {
            throw WorkspaceApiException.badRequest("EMPTY_TASK_SQL", "第 " + idx + " 个任务节点缺少可执行 SQL");
        }
        Map<String, Object> rt = new LinkedHashMap<>();
        rt.put("name", nonBlank(t.path("name").asText(""), "任务-" + idx));
        rt.put("queryId", qid);
        rt.put("sql", sql);
        rt.put("cid", cid);
        rt.put("engine", engine);
        rt.put("catalog", catalog);
        rt.put("schema", schema);
        rt.put("readOnly", readOnly);
        // Keep the original node order and legacy release hashes intact.
        if (t.has("taskKey")) {
            rt.put("taskKey", t.get("taskKey").textValue());
            rt.put("dependsOn", t.path("dependsOn").valueStream().map(JsonNode::textValue).toList());
        }
        if (offset != null) rt.put("businessDateOffsetDays", offset);
        if (t.has("qualitySource")) rt.put("quality", QualityBinding.projection(t.get("qualitySource"), rt));
        return rt;
    }

    private void preflightResolvedTasks(
            AuthenticatedUser user,
            String clientIp,
            String jobId,
            List<Map<String, Object>> resolvedTasks,
            Map<String, String> parameters,
            String ssoToken,
            boolean gitMode)
    {
        boolean airflowEnabled = (airflow != null && airflow.isEnabled()) || gitMode;
        var caller = new TrinoStatementBridge.ResultReader(user.tenant(), user.account(), ssoToken, clientIp,
                user.identity().dedicatedEndpoint());
        for (int index = 0; index < resolvedTasks.size(); index++) {
            var task = resolvedTasks.get(index);
            String engine = str(task.get("engine"));
            String sql = str(task.get("sql"));
            // Only the permission probe receives concrete date/parameter values. Approval freezes the template.
            if (task.containsKey("businessDateOffsetDays")) {
                sql = JobBusinessDate.bind(sql, LocalDate.of(2000, 1, 1));
            }
            if (parameters != null && !parameters.isEmpty()) {
                sql = JobParameters.bind(sql, parameters);
            }
            String schema = str(task.get("schema"));
            boolean readOnly = Boolean.TRUE.equals(task.get("readOnly"));
            try {
                switch (engine) {
                    case "TRINO" -> bridge.checkTaskAccess(caller, str(task.get("cid")), str(task.get("catalog")), schema, sql, readOnly);
                    case "SPARK" -> {
                        if (sparkEtl == null || (!airflowEnabled && !sparkEtl.isEnabled())) {
                            throw new WorkspaceApiException(503, "SPARK_NOT_CONFIGURED", "未配置 Spark 任务通道");
                        }
                        if (user.identity().sparkQuota() <= 0) {
                            throw new WorkspaceApiException(403, "SPARK_QUOTA_ZERO",
                                    "租户 " + user.tenant() + " 的 Spark ETL 并发配额为 0，请联系管理员开通");
                        }
                        sparkEtl.checkTaskAccess(user.account(), sql, schema, readOnly, jobId,
                                (id, detail) -> workspaceStore.audit(user.tenant(), user.account(), "SPARK_AUTHZ", "job", id, clientIp, detail));
                    }
                    default -> throw WorkspaceApiException.badRequest("UNSUPPORTED_ENGINE", "无法检查该引擎的表权限");
                }
            }
            catch (WorkspaceApiException e) {
                workspaceStore.audit(user.tenant(), user.account(), "JOB_AUTHZ_DENIED", "job", jobId, clientIp,
                        Map.of("taskNumber", index + 1, "engine", engine, "code", e.code()));
                throw e;
            }
        }
    }
}
