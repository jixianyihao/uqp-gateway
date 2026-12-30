package io.uqp.workspace.domain.engineering;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.domain.governance.ApprovalStore;
import io.uqp.workspace.domain.governance.EtlRelease;
import org.jdbi.v3.core.Handle;

import java.time.Instant;
import java.util.Map;

import static io.uqp.workspace.support.StoreSupport.str;
import static io.uqp.workspace.support.StoreSupport.toInstant;

/** Derive the status and log target from the historical approval, never from a draft or a caller's DAG. */
record HostedLogBinding(String runId, String dag, String source, Instant start, String intervalEnd, JsonNode manualConf)
{
    static final String UNAVAILABLE = "HOSTED_LOG_BINDING_UNAVAILABLE";

    static WorkspaceApiException invalid()
    {
        return new WorkspaceApiException(404, UNAVAILABLE, "无法核验该运行对应的 Airflow 日志");
    }

    static void bindManual(Map<String, Object> task, String id, EtlRelease release)
    {
        task.put("hosted", true);
        task.put("scheduler", "AIRFLOW");
        task.put("airflowDagId", release.dagId());
        task.put("airflowRunId", "uqp_" + id);
        task.put("approvalId", release.approvalId());
        task.put("payloadSha256", release.payloadSha256());
        task.put("servicePrincipalClientId", release.clientId());
    }

    static HostedLogBinding from(Handle h, Map<String, Object> row, JsonNode task, String shared)
    {
        String tenant = str(row.get("tenant"));
        String job = str(row.get("job_id"));
        String id = str(row.get("id"));
        String approval = task.path("approvalId").asText("");
        String sha = task.path("payloadSha256").asText("");
        String client = task.path("servicePrincipalClientId").asText("");
        String raw = h.createQuery("""
                        SELECT payload_json FROM ws_approval
                        WHERE tenant=:tenant AND id=:approval AND payload_sha256=:sha
                          AND status='EXECUTED' AND kind='ETL_RELEASE' AND git_job_id IS NULL
                        """).bind("tenant", tenant).bind("approval", approval).bind("sha", sha)
                .mapTo(String.class).findOne().orElseThrow(HostedLogBinding::invalid);
        JsonNode snapshot = WorkspaceJson.tryParse(raw);
        if (!ApprovalStore.sha256Hex(raw).equals(sha) || snapshot == null || snapshot.has("repositoryId")
                || !EtlRelease.VERSION.equals(snapshot.path("version").textValue())
                || !tenant.equals(snapshot.path("tenant").textValue()) || !job.equals(snapshot.path("jobId").textValue())
                || !shared.equals(snapshot.path("dagId").textValue()) || client.isBlank()
                || !client.equals(snapshot.path("servicePrincipalClientId").textValue())
                || snapshot.path("servicePrincipalId").asText("").isBlank()) throw invalid();
        String source = task.path("airflowRunId").asText("");
        if ("SCHEDULED".equals(row.get("trigger_type")) || "ASSET".equals(row.get("trigger_type"))
                || "BACKFILL".equals(row.get("trigger_type"))) {
            String dag = HostedRunSync.dagId(tenant, job, approval, sha);
            if (!"airflow".equals(row.get("triggered_by")) || !"AIRFLOW3".equals(task.path("scheduler").textValue())
                    || !dag.equals(task.path("airflowDagId").textValue())
                    || !id.equals(HostedRunSync.runId(tenant, job, dag, source))) throw invalid();
            return new HostedLogBinding(id, dag, source, toInstant(row.get("started_at")), task.path("intervalEnd").asText(""), null);
        }
        String targetDag;
        if (task.path("perJobHosted").booleanValue()) {
            targetDag = HostedRunSync.dagId(tenant, job, approval, sha);
            if (!"AIRFLOW3".equals(task.path("scheduler").textValue()) || !targetDag.equals(task.path("airflowDagId").textValue())
                    || !("uqp_" + id).equals(source)) throw invalid();
        }
        else {
            targetDag = shared;
            if (!"AIRFLOW".equals(task.path("scheduler").textValue()) || !shared.equals(task.path("airflowDagId").textValue())
                    || !("uqp_" + id).equals(source)) throw invalid();
        }
        var conf = WorkspaceJson.MAPPER.createObjectNode().put("tenant", tenant).put("jobId", job).put("runId", id)
                .put("approvalId", approval).put("payloadSha256", sha).put("servicePrincipalClientId", client)
                .put("servicePrincipalId", snapshot.path("servicePrincipalId").textValue());
        if (task.has("businessDate")) conf.set("businessDate", task.get("businessDate"));
        if (task.has("parameters") && task.get("parameters").isObject() && !task.get("parameters").isEmpty()) {
            conf.set("parameters", task.get("parameters"));
        }
        return new HostedLogBinding(id, targetDag, source, null, null, conf);
    }

    void verify(JsonNode remote)
    {
        if (manualConf == null) {
            var run = HostedRunSync.validate(dag, remote);
            if (run == null || !source.equals(run.source()) || !run.start().equals(start)) throw invalid();
            if ("BACKFILL".equals(run.triggerType())) {
                if (!intervalEnd.isBlank() && !run.intervalEnd().toString().equals(intervalEnd)) throw invalid();
            }
            else if (!run.intervalEnd().toString().equals(intervalEnd)) {
                throw invalid();
            }
        }
        else if (!"manual".equals(remote.path("run_type").textValue())
                || !"rest_api".equals(remote.path("triggered_by").textValue())
                || !manualConf.equals(remote.path("conf"))) throw invalid();
    }
}
