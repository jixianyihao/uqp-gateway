package io.uqp.workspace.domain.engineering;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.uqp.workspace.ConsoleInternalClient.IdentitySnapshot;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;
import io.uqp.workspace.domain.engineering.EngineeringStore.TimelineBinding;
import io.uqp.workspace.domain.governance.ApprovalStore;
import io.uqp.workspace.domain.governance.EtlRelease;
import io.uqp.workspace.domain.governance.GitReleaseService;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.function.Executable;
import org.postgresql.ds.PGSimpleDataSource;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfEnvironmentVariable(named = "UQP_WORKSPACE_TEST_PG_URL", matches = "jdbc:postgresql:.+")
class RepairStoreTest
{
    private static final String SOURCE = "run-001122334455";
    private static final String DAG = EtlRelease.gitDagId("ops", "job");
    private static final String DAY = "2026-12-13";
    private static final String EVIDENCE = "c".repeat(64);
    private static final List<String> SELECTED = List.of("check");
    private static final List<String> EFFECTIVE = List.of("check", "summary");
    private static final List<String> INHERITED = List.of("extract");
    private final String schema = "ws_repair_" + UUID.randomUUID().toString().replace("-", "");
    private final AuthenticatedUser runner = user("runner", "ops");
    private final UUID request = UUID.randomUUID();
    private final ObjectNode payload = WorkspaceJson.MAPPER.createObjectNode();
    private final ObjectNode task = WorkspaceJson.MAPPER.createObjectNode();
    private Jdbi db;
    private EngineeringStore jobs;
    private RepairStore repairs;

    private static AuthenticatedUser user(String account, String tenant)
    {
        return new AuthenticatedUser(null, new IdentitySnapshot(account, List.of(), tenant, tenant, "",
                1, 1, "", false, "", false, List.of(), List.of(), null, 60, ""));
    }

    @BeforeEach
    void start()
    {
        var data = new PGSimpleDataSource();
        data.setUrl(System.getenv("UQP_WORKSPACE_TEST_PG_URL"));
        data.setUser(System.getenv().getOrDefault("UQP_WORKSPACE_TEST_PG_USER", System.getenv().getOrDefault("UQP_TEST_PG_USER", "postgres")));
        data.setPassword(System.getenv().getOrDefault("UQP_WORKSPACE_TEST_PG_PASSWORD", System.getenv().getOrDefault("UQP_TEST_PG_PASSWORD", "")));
        db = Jdbi.create(data);
        db.useHandle(h -> h.execute("CREATE SCHEMA " + schema));
        data.setCurrentSchema(schema);
        Flyway.configure().dataSource(data).schemas(schema).load().migrate();
        jobs = new EngineeringStore(db);
        repairs = jobs.repairs();
        db.useTransaction(h -> {
            h.execute("""
                    INSERT INTO ws_principal (id,tenant,kind,oauth_sub,oauth_client_id,account)
                    VALUES ('sp','ops','SERVICE_PRINCIPAL','sp:etl','etl','etl')
                    """);
            // A newer draft with an unreadable saved query must not invalidate the frozen production graph.
            h.execute("""
                    INSERT INTO ws_job (id,tenant,name,owner,approved_approval_id,service_principal_id,tasks_json)
                    VALUES ('job','ops','维测','alice','approval','sp','[{"queryId":"private"}]')
                    """);
            h.execute("""
                    INSERT INTO ws_acl (id,tenant,resource_kind,resource_id,grantee_kind,grantee_id,permission,granted_by,job_run)
                    VALUES ('grant','ops','job','job','USER','runner','EDITOR','alice',true)
                    """);
            h.execute("""
                    INSERT INTO ws_approval (id,tenant,kind,title,status,requester_account,payload_sha256,git_job_id)
                    VALUES ('approval','ops','ETL_RELEASE','维测','EXECUTED','alice',?,'job')
                    """, "0".repeat(64));
            h.execute("""
                    INSERT INTO ws_job_run (id,job_id,job_name,tenant,triggered_by,status,git_release_id)
                    VALUES (?,'job','维测','ops','alice','FAILED','approval')
                    """, SOURCE);
        });
        payload.put("version", EtlRelease.VERSION).put("tenant", "ops").put("jobId", "job").put("dagId", DAG)
                .put("repositoryId", "warehouse").put("bundle", "bundle").put("timezone", "UTC")
                .put("servicePrincipalId", "sp").put("servicePrincipalClientId", "etl")
                .put("repairProtocol", GitReleaseService.REPAIR_PROTOCOL);
        payload.set("tasks", WorkspaceJson.tryParse("""
                [{"taskKey":"summary","dependsOn":["check"],"businessDateOffsetDays":-1,"sql":"SELECT 1"},
                 {"taskKey":"check","dependsOn":["extract"],"businessDateOffsetDays":-1,"sql":"SELECT 2"},
                 {"taskKey":"extract","dependsOn":[],"businessDateOffsetDays":-1,"sql":"SELECT DATE '${business_date}'"},
                 {"taskKey":"other","dependsOn":[],"businessDateOffsetDays":-1,"sql":"SELECT 3"}]
                """));
        task.put("scheduler", "AIRFLOW3").put("airflowRunId", "uqp_" + SOURCE).put("airflowDagId", DAG)
                .put("bundleVersion", "commit-a")
                .put("approvalId", "approval").put("airflowState", "failed").put("status", "FAILED").put("businessDate", DAY);
        bindRelease();
    }

    private void bindRelease()
    {
        String json = ApprovalStore.canonicalJson(payload);
        String sha = ApprovalStore.sha256Hex(json);
        task.put("payloadSha256", sha);
        db.useTransaction(h -> {
            h.execute("UPDATE ws_approval SET payload_json=?, payload_sha256=?", json, sha);
            h.execute("UPDATE ws_job SET approved_payload_sha256=?", sha);
            h.execute("UPDATE ws_job_run SET task_results_json=? WHERE id=?", WorkspaceJson.write(List.of(task)), SOURCE);
        });
    }

    @AfterEach
    void cleanup()
    {
        if (db != null) db.useHandle(h -> h.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE"));
    }

    private Map<String, Object> enqueue(TimelineBinding binding, UUID key)
    {
        return repairs.enqueue(runner, "127.0.0.1", SOURCE, binding, key, SELECTED, EFFECTIVE, INHERITED, EVIDENCE);
    }

    private static void rejected(String code, Executable operation)
    {
        var failure = assertThrows(WorkspaceApiException.class, operation);
        assertEquals(code, failure.code());
        assertEquals(switch (code) {
            case "NOT_FOUND" -> 404;
            case "JOB_FORBIDDEN" -> 403;
            default -> 409;
        }, failure.status());
    }

    @Test
    void concurrentConfirmationsCommitOneLineageAndOneAuditAndReplayAfterPublication() throws Exception
    {
        TimelineBinding binding = jobs.repairBinding(runner, SOURCE);
        assertTrue(binding.repairEnabled());
        assertEquals(DAY, binding.businessDate());
        String preview = RepairStore.requestHash("ops", "runner", "job", SOURCE, "approval", binding.payloadSha256(),
                DAY, SELECTED, EFFECTIVE, INHERITED, EVIDENCE);
        assertNull(repairs.replay(runner, SOURCE, request, SELECTED, EFFECTIVE, preview));
        String id;
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var a = pool.submit(() -> enqueue(binding, request));
            var b = pool.submit(() -> enqueue(binding, request));
            var first = a.get(15, TimeUnit.SECONDS);
            var second = b.get(15, TimeUnit.SECONDS);
            assertEquals(Set.of(true, false), Set.of(first.get("created"), second.get("created")));
            assertEquals(first.get("runId"), second.get("runId"));
            id = (String) first.get("runId");
        }
        assertTrue(id.matches("run-fix-[a-f0-9]{12}"));
        var view = jobs.getJobRun(runner, id);
        assertEquals("QUEUED", view.get("status"));
        assertEquals("REPAIR", view.get("triggerType"));
        assertEquals(SOURCE, view.get("sourceRunId"));
        assertEquals(SELECTED, view.get("selectedKeys"));
        assertEquals(EFFECTIVE, view.get("effectiveKeys"));
        assertEquals(INHERITED, view.get("inheritedKeys"));
        assertEquals(List.of("other"), view.get("excludedKeys"));
        assertFalse(view.toString().contains(EVIDENCE));
        assertEquals("FAILED", jobs.getJobRun(runner, SOURCE).get("status"));
        assertEquals(id, db.withHandle(h -> h.createQuery("SELECT repair_run_id FROM ws_job_repair").mapTo(String.class).one()));
        assertEquals(id, db.withHandle(h -> h.createQuery("SELECT resource_id FROM ws_audit_log WHERE action='JOB_REPAIR'")
                .mapTo(String.class).one()));
        rejected("REPAIR_IN_PROGRESS", () -> enqueue(binding, UUID.randomUUID()));
        db.useHandle(h -> h.execute("UPDATE ws_job SET approved_approval_id='another'"));
        assertEquals(Map.of("runId", id, "sourceRunId", SOURCE, "created", false),
                repairs.replay(runner, SOURCE, request, SELECTED, EFFECTIVE, preview));
        rejected("JOB_REPAIR_UNAVAILABLE", () -> enqueue(binding, UUID.randomUUID()));
        rejected("REQUEST_ID_CONFLICT", () -> repairs.replay(runner, SOURCE, request, SELECTED, EFFECTIVE.reversed(), preview));
        rejected("REQUEST_ID_CONFLICT", () -> repairs.replay(runner, SOURCE, request, SELECTED, EFFECTIVE, EVIDENCE));
        rejected("REQUEST_ID_CONFLICT", () -> repairs.replay(user("alice", "ops"), SOURCE, request, SELECTED, EFFECTIVE, preview));
        rejected("NOT_FOUND", () -> repairs.replay(user("runner", "hr"), SOURCE, request, SELECTED, EFFECTIVE, preview));
        db.useHandle(h -> h.execute("UPDATE ws_acl SET job_run=false"));
        rejected("JOB_FORBIDDEN", () -> repairs.replay(runner, SOURCE, request, SELECTED, EFFECTIVE, preview));
        db.useHandle(h -> h.execute("DELETE FROM ws_acl"));
        rejected("NOT_FOUND", () -> repairs.replay(runner, SOURCE, request, SELECTED, EFFECTIVE, preview));
    }

    private String backfillStatus()
    {
        var release = new EtlRelease("approval", task.get("payloadSha256").textValue(), "etl", List.of(), DAG, "bundle", "UTC");
        JsonNode request = WorkspaceJson.MAPPER.valueToTree(Map.of("from", DAY, "to", DAY, "failedOnly", true));
        var result = jobs.backfills().submit(runner, jobs.prepareRun(runner, "job", true), release, request, true);
        return WorkspaceJson.MAPPER.<JsonNode>valueToTree(result).at("/days/0/status").asText();
    }

    @Test
    void repairsReserveTheirDateButPartialSuccessDoesNotCloseTheOriginalFailure()
    {
        var binding = jobs.repairBinding(runner, SOURCE);
        assertEquals("READY", backfillStatus());
        var receipt = enqueue(binding, request);
        assertEquals("IN_PROGRESS", backfillStatus());
        var job = jobs.prepareRun(runner, "job", true);
        rejected("JOB_DATE_IN_PROGRESS", () -> jobs.insertJobRunStart(runner, "job", job, "MANUAL", true,
                "approval", LocalDate.parse(DAY)));
        String id = (String) receipt.get("runId");
        db.useHandle(h -> h.execute("UPDATE ws_job_run SET status='RUNNING' WHERE id=?", id));
        jobs.finishGitJobRun("ops", "job", id, "approval", "success");
        assertEquals("READY", backfillStatus());
        jobs.insertJobRunStart(runner, "job", job, "MANUAL", true, "approval", LocalDate.parse(DAY));
        rejected("JOB_DATE_IN_PROGRESS", () -> enqueue(binding, UUID.randomUUID()));
    }

    @Test
    void undatedRepairsDoNotInventDatesOrAllowNestedRepairs()
    {
        payload.path("tasks").forEach(node -> {
            var item = (ObjectNode) node;
            item.remove("businessDateOffsetDays");
            item.put("sql", "SELECT 1");
        });
        task.remove("businessDate");
        bindRelease();
        var binding = jobs.repairBinding(runner, SOURCE);
        assertEquals("", binding.businessDate());
        String id = (String) enqueue(binding, request).get("runId");
        var meta = db.withHandle(h -> h.createQuery("SELECT task_results_json FROM ws_job_run WHERE id=:id")
                .bind("id", id).mapTo(String.class).one());
        assertFalse(WorkspaceJson.tryParse(meta).path(0).has("businessDate"));
        rejected("REPAIR_IN_PROGRESS", () -> jobs.insertJobRunStart(runner, "job", jobs.prepareRun(runner, "job", true),
                "MANUAL", true, "approval"));
        db.useHandle(h -> h.execute("UPDATE ws_job_run SET status='RUNNING' WHERE id=?", id));
        jobs.finishGitJobRun("ops", "job", id, "approval", "failed");
        assertEquals("FAILED", jobs.getJobRun(runner, id).get("status"));
        assertEquals("job", jobs.timelineBinding(runner, id).jobId());
        rejected("JOB_REPAIR_UNAVAILABLE", () -> jobs.repairBinding(runner, id));
    }

    @Test
    void repairRequiresTheOriginalVersionAndRechecksItBeforeEnqueue()
    {
        var binding = jobs.repairBinding(runner, SOURCE);
        assertEquals("bundle", binding.bundle());
        assertEquals("commit-a", binding.bundleVersion());
        task.remove("bundleVersion");
        bindRelease();
        assertEquals("job", jobs.timelineBinding(runner, SOURCE).jobId());
        rejected("JOB_REPAIR_UNAVAILABLE", () -> jobs.repairBinding(runner, SOURCE));
        task.put("bundleVersion", "commit-b");
        bindRelease();
        rejected("JOB_REPAIR_UNAVAILABLE", () -> enqueue(binding, request));
        assertTrue(db.withHandle(h -> h.createQuery("SELECT id FROM ws_job_run WHERE trigger_type='REPAIR'")
                .mapTo(String.class).list()).isEmpty());
    }

    @Test
    void lockedRecheckRejectsOldProtocolsDateDriftAndIncompleteScopes()
    {
        var binding = jobs.repairBinding(runner, SOURCE);
        rejected("JOB_REPAIR_UNAVAILABLE", () -> repairs.enqueue(runner, "", SOURCE, binding, request,
                SELECTED, SELECTED, INHERITED, EVIDENCE));
        rejected("JOB_REPAIR_UNAVAILABLE", () -> repairs.enqueue(runner, "", SOURCE, binding, request,
                SELECTED, EFFECTIVE, List.of(), EVIDENCE));
        task.put("businessDate", "2026-12-12");
        bindRelease();
        rejected("JOB_REPAIR_UNAVAILABLE", () -> enqueue(binding, request));
        task.remove("businessDate");
        bindRelease();
        rejected("JOB_REPAIR_UNAVAILABLE", () -> jobs.repairBinding(runner, SOURCE));
        task.put("businessDate", DAY);
        payload.remove("repairProtocol");
        bindRelease();
        var legacy = jobs.repairBinding(runner, SOURCE);
        assertFalse(legacy.repairEnabled());
        rejected("JOB_REPAIR_UNAVAILABLE", () -> enqueue(legacy, request));
        assertTrue(db.withHandle(h -> h.createQuery("SELECT id FROM ws_job_run WHERE trigger_type='REPAIR'")
                .mapTo(String.class).list()).isEmpty());
    }
}
