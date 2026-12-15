package io.uqp.workspace.domain.engineering;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import io.uqp.workspace.ConsoleInternalClient.IdentitySnapshot;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceConfig.AirflowConfig;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;
import io.uqp.workspace.domain.governance.ApprovalService;
import io.uqp.workspace.domain.governance.ApprovalStore;
import io.uqp.workspace.domain.governance.EtlRelease;
import io.uqp.workspace.domain.governance.PrincipalStore;
import io.uqp.workspace.store.WorkspaceStore;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.postgresql.ds.PGSimpleDataSource;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HostedRunSyncTest
{
    private static final String SOURCE = "scheduled__2026-12-07T20:00:00+00:00";

    private static ObjectNode event(String dag)
    {
        return WorkspaceJson.MAPPER.createObjectNode().put("dag_id", dag).put("dag_run_id", SOURCE)
                .put("run_type", "scheduled").put("triggered_by", "timetable").putNull("conf")
                .put("state", "running").put("start_date", "2026-12-07T20:00:03+00:00")
                .put("data_interval_end", "2026-12-07T20:00:00Z").putNull("end_date");
    }

    private static AuthenticatedUser owner(String tenant)
    {
        return account("alice", tenant);
    }

    private static AuthenticatedUser account(String actor, String tenant)
    {
        return new AuthenticatedUser(null, new IdentitySnapshot(actor, List.of(), tenant, tenant, "",
                1, 1, "", false, "", false, List.of(), List.of(), null, 60, ""));
    }

    @Test
    void requiresThePinnedTimetableIdentityAndPlausibleTimes()
    {
        String first = HostedRunSync.dagId("ops", "job", "approved", "a".repeat(64));
        String next = HostedRunSync.dagId("ops", "job", "updated", "a".repeat(64));
        assertEquals("uqp_" + ApprovalStore.sha256Hex("ops/job/approved/" + "a".repeat(64)).substring(0, 32), first);
        var run = HostedRunSync.validate(first, event(first));
        assertEquals(40, run.id("ops", "job").length());
        assertNotEquals(run.id("ops", "job"), HostedRunSync.validate(next, event(next)).id("ops", "job"));
        assertNotEquals(run.id("ops", "job"), run.id("other", "job"));
        assertNull(HostedRunSync.validate(next, event(first)));
        assertNull(HostedRunSync.validate(first, event(first).put("run_type", "manual")));
        assertNull(HostedRunSync.validate(first, event(first).put("triggered_by", "cli")));
        assertNull(HostedRunSync.validate(first, event(first).put("dag_run_id", "manual__1")));
        assertNull(HostedRunSync.validate(first, event(first).put("dag_run_id", "scheduled__/../x")));
        assertNull(HostedRunSync.validate(first, event(first).put("conf", "untrusted")));
        assertNull(HostedRunSync.validate(first, event(first).put("state", "success")));
        assertNull(HostedRunSync.validate(first, event(first).put("state", "failed").put("end_date", "2025-12-07T20:00:04Z")));
        assertNull(HostedRunSync.validate(first, event(first).put("data_interval_end", "invalid")));
    }

    private static String seed(Jdbi db, int timeout)
    {
        // Intentionally keep SQL first. The persisted draft and the resolved approval have different representations.
        var task = new LinkedHashMap<String, Object>();
        task.put("sql", "SELECT DATE '${business_date}'");
        task.put("businessDateOffsetDays", -1);
        var tasks = List.of(task);
        var job = new LinkedHashMap<String, Object>();
        job.put("id", "job");
        job.put("tenantId", "ops");
        job.put("projectId", null);
        job.put("timezone", "Asia/Shanghai");
        job.put("scheduleCron", "0 4 * * *");
        job.put("maxRetries", 0);
        job.put("timeoutSec", timeout);
        String tasksJson = WorkspaceJson.write(tasks);
        // EngineeringStore reads the original JSON tree. EtlRelease.snapshot uses resolved task maps.
        job.put("tasks", WorkspaceJson.tryParse(tasksJson));
        var payload = new LinkedHashMap<>(job);
        payload.put("tasks", tasks);
        payload.remove("id");
        payload.remove("tenantId");
        payload.put("tenant", "ops");
        payload.put("jobId", "job");
        payload.put("servicePrincipalId", "sp");
        payload.put("servicePrincipalClientId", "report");
        payload.put("dagId", "shared");
        payload.put("definitionSha256", EtlRelease.definitionHash(job));
        payload.put("version", EtlRelease.VERSION);
        var snapshot = ApprovalStore.canonicalJson(payload);
        String sha = ApprovalStore.sha256Hex(snapshot);
        db.useHandle(h -> {
            h.execute("""
                    INSERT INTO ws_principal (id,tenant,kind,oauth_sub,oauth_client_id,account)
                    VALUES ('sp','ops','SERVICE_PRINCIPAL','worker','report','svc')
                    """);
            h.execute("""
                    INSERT INTO ws_job (id,tenant,name,owner,schedule_cron,tasks_json,timeout_sec,
                                        approved_approval_id,approved_payload_sha256,service_principal_id)
                    VALUES ('job','ops','日报','alice','0 4 * * *',?,?,'approved',?,'sp')
                    """, tasksJson, timeout, sha);
            h.execute("""
                    INSERT INTO ws_approval (id,tenant,kind,title,status,requester_account,payload_json,payload_sha256)
                    VALUES ('approved','ops','ETL_RELEASE','日报','EXECUTED','alice',?,?)
                    """, snapshot, sha);
        });
        return HostedRunSync.dagId("ops", "job", "approved", sha);
    }

    private static PGSimpleDataSource dataSource()
    {
        var data = new PGSimpleDataSource();
        data.setUrl(System.getenv("UQP_WORKSPACE_TEST_PG_URL"));
        data.setUser(System.getenv().getOrDefault("UQP_WORKSPACE_TEST_PG_USER", System.getenv().getOrDefault("UQP_TEST_PG_USER", "postgres")));
        data.setPassword(System.getenv().getOrDefault("UQP_WORKSPACE_TEST_PG_PASSWORD", System.getenv().getOrDefault("UQP_TEST_PG_PASSWORD", "")));
        return data;
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "UQP_WORKSPACE_TEST_PG_URL", matches = "jdbc:postgresql:.+")
    void fullEditorSaveKeepsHostedApprovalUntilTheDefinitionChanges()
    {
        String schema = "hosted_save_" + UUID.randomUUID().toString().replace("-", "");
        var data = dataSource();
        var db = Jdbi.create(data);
        db.useHandle(h -> h.execute("CREATE SCHEMA " + schema));
        try {
            data.setCurrentSchema(schema);
            Flyway.configure().dataSource(data).schemas(schema).load().migrate();
            seed(db, 300);
            var store = new EngineeringStore(db);
            var user = owner("ops");
            var releases = EngineeringStore.hostedReleases(db, "ops", "report", "shared");
            assertEquals(1, releases.size());
            ObjectNode body = WorkspaceJson.MAPPER.valueToTree(store.requirePublishableJob(user, "job"));
            body.put("expectedUpdatedAt", body.get("updatedAt").asText());
            var unchanged = store.updateJob(user, "job", body);
            assertEquals("approved", unchanged.get("approvedApprovalId"));
            assertEquals(releases.getFirst().payloadSha256(), unchanged.get("approvedPayloadSha256"));

            // Reserializing the same task with a different object key order must keep the signed draft intact.
            body.put("expectedUpdatedAt", unchanged.get("updatedAt").toString()).put("description", "新说明");
            body.putArray("tasks").addObject().put("businessDateOffsetDays", -1).put("sql", "SELECT DATE '${business_date}'");
            var edited = store.updateJob(user, "job", body);
            assertEquals("新说明", edited.get("description"));
            assertEquals(releases, EngineeringStore.hostedReleases(db, "ops", "report", "shared"));

            body.put("expectedUpdatedAt", edited.get("updatedAt").toString());
            ((ObjectNode) body.at("/tasks/0")).put("sql", "SELECT DATE '${business_date}', 1");
            var changed = store.updateJob(user, "job", body);
            assertNull(changed.get("approvedApprovalId"));
            assertNull(changed.get("approvedPayloadSha256"));
            assertTrue(EngineeringStore.hostedReleases(db, "ops", "report", "shared").isEmpty());
        }
        finally {
            db.useHandle(h -> h.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE"));
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "UQP_WORKSPACE_TEST_PG_URL", matches = "jdbc:postgresql:.+")
    void timeoutsAndUnavailableReadsOnlyReconcileTheOriginalManualRun() throws Exception
    {
        String schema = "hosted_manual_" + UUID.randomUUID().toString().replace("-", "");
        var data = dataSource();
        var db = Jdbi.create(data);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        db.useHandle(h -> h.execute("CREATE SCHEMA " + schema));
        try (var http = HttpClient.newHttpClient()) {
            data.setCurrentSchema(schema);
            Flyway.configure().dataSource(data).schemas(schema).load().migrate();
            seed(db, 1);
            db.useHandle(h -> h.execute("UPDATE ws_job SET enabled=false"));
            String path = "/api/v2/dags/shared";
            var seen = new CopyOnWriteArrayList<String>();
            var remote = new AtomicReference<ObjectNode>();
            var mode = new AtomicReference<String>();
            server.createContext("/", ex -> {
                try (ex) {
                    String route = ex.getRequestURI().getPath();
                    seen.add(ex.getRequestMethod() + " " + route);
                    int status = 200;
                    String response;
                    if ("/auth/token".equals(route)) response = "{\"access_token\":\"test\"}";
                    else if (path.equals(route)) response = WorkspaceJson.write(Map.of("dag_id", "shared",
                            "is_paused", false, "is_stale", false, "has_import_errors", false));
                    else if ((path + "/dagRuns").equals(route)) {
                        var request = WorkspaceJson.MAPPER.readTree(ex.getRequestBody());
                        var run = event("shared").put("dag_run_id", request.path("dag_run_id").textValue())
                                .put("run_type", "manual").put("triggered_by", "rest_api").put("start_date", Instant.now().toString());
                        run.set("conf", request.get("conf"));
                        remote.set(run);
                        response = run.toString();
                        if ("rejected".equals(mode.get())) status = 403;
                    }
                    else {
                        if ("unavailable".equals(mode.get())) status = 503;
                        response = remote.get().toString();
                    }
                    byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
                    ex.sendResponseHeaders(status, bytes.length);
                    ex.getResponseBody().write(bytes);
                }
            });
            server.start();
            String url = "http://127.0.0.1:" + server.getAddress().getPort();
            var airflow = new AirflowClient(new AirflowConfig(url, "runner", "fixture", "shared", ""), http);
            var credentials = new RunnerCredentials(WorkspaceJson.write(List.of(Map.of("tenant", "ops",
                    "servicePrincipalClientId", "report", "tokenSha256", "a".repeat(64)))));
            var store = new EngineeringStore(db);
            var workspace = new WorkspaceStore(db);
            var principals = new PrincipalStore(db);
            var preflight = new JobTaskPreflight(workspace, null, null, airflow, null, store, credentials, false);
            var approvals = new ApprovalService(principals, new ApprovalStore(db), workspace, store, preflight,
                    null, null, null, http, null, "");
            var service = new EngineeringService(store, workspace, null, null, airflow, null, null, preflight, approvals, principals);
            var user = owner("ops");
            try (var sync = new HostedRunSync(db, airflow, credentials)) {
                for (String scenario : List.of("unavailable", "timeout", "rejected")) {
                    seen.clear();
                    mode.set(scenario);
                    var started = service.runJob(user, "127.0.0.1", "job", "MANUAL", LocalDate.of(2026, 12, 7));
                    var id = started.get("id").toString();
                    assertEquals(1, seen.stream().filter(s -> s.equals("POST " + path + "/dagRuns")).count());
                    if (scenario.equals("rejected")) {
                        assertEquals("FAILED", started.get("status"));
                        seen.clear();
                        sync.refresh();
                        assertTrue(seen.isEmpty());
                        continue;
                    }
                    assertEquals("RUNNING", started.get("status"));
                    String get = "GET " + path + "/dagRuns/uqp_" + id;
                    assertTrue(seen.contains(get));
                    seen.clear();
                    mode.set("ready");
                    var terminal = remote.get().deepCopy().put("end_date", Instant.now().plusSeconds(1).toString())
                            .put("state", scenario.equals("timeout") ? "failed" : "success");
                    var mismatch = terminal.deepCopy();
                    ((ObjectNode) mismatch.get("conf")).put("approvalId", "different");
                    remote.set(mismatch);
                    sync.refresh();
                    assertEquals("RUNNING", store.getJobRun(user, id).get("status"));
                    remote.set(terminal);
                    sync.refresh();
                    sync.refresh();
                    assertEquals(List.of(get, get), seen);
                    assertEquals(scenario.equals("timeout") ? "FAILED" : "SUCCEEDED", store.getJobRun(user, id).get("status"));
                }
            }
        }
        finally {
            server.stop(0);
            db.useHandle(h -> h.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE"));
        }
    }

    private static void assertLegacyLogAccess(Jdbi db, EngineeringStore store, EngineeringService service)
    {
        db.useHandle(h -> {
            h.execute("""
                    INSERT INTO ws_job_run (id,tenant,job_id,job_name,trigger_type,triggered_by,status,task_results_json)
                    VALUES ('run-legacy','ops','job','日报','MANUAL','alice','SUCCEEDED',
                            '[{"scheduler":"AIRFLOW","airflowRunId":"uqp_run-legacy","airflowDagId":"shared","airflowLog":"never-return-this"}]')
                    """);
            h.execute("""
                    INSERT INTO ws_acl (id,tenant,resource_kind,resource_id,grantee_kind,grantee_id,permission,granted_by,job_log)
                    VALUES ('legacy-view','ops','job','job','USER','viewer','VIEWER','alice',false)
                    """);
        });
        var legacy = store.getJobRun(owner("ops"), "run-legacy");
        assertEquals(true, legacy.get("canViewLogs"));
        assertEquals(true, legacy.get("hasAirflowLogs"));
        assertFalse(legacy.toString().contains("never-return-this"));
        var missing = assertThrows(WorkspaceApiException.class, () -> service.getRunAirflowLogs(owner("ops"), "run-legacy"));
        assertEquals(404, missing.status());
        assertEquals("HOSTED_LOG_BINDING_UNAVAILABLE", missing.code());
        var viewer = account("viewer", "ops");
        assertEquals(false, store.getJobRun(viewer, "run-legacy").get("canViewLogs"));
        var denied = assertThrows(WorkspaceApiException.class, () -> service.getRunAirflowLogs(viewer, "run-legacy"));
        assertEquals(403, denied.status());
        assertEquals("JOB_LOG_FORBIDDEN", denied.code());
        var hidden = assertThrows(WorkspaceApiException.class, () -> service.getRunAirflowLogs(owner("other"), "run-legacy"));
        assertEquals(404, hidden.status());
        assertEquals("NOT_FOUND", hidden.code());
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "UQP_WORKSPACE_TEST_PG_URL", matches = "jdbc:postgresql:.+")
    void mirrorsOnceAndFinishesOriginalVersionAfterRepublishWithoutTriggeringOrRewritingHistory() throws Exception
    {
        String schema = "hosted_sync_" + UUID.randomUUID().toString().replace("-", "");
        var data = dataSource();
        var db = Jdbi.create(data);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        db.useHandle(h -> h.execute("CREATE SCHEMA " + schema));
        try (var http = HttpClient.newHttpClient()) {
            data.setCurrentSchema(schema);
            Flyway.configure().dataSource(data).schemas(schema).load().migrate();
            String dag = seed(db, 300);
            String path = "/api/v2/dags/" + dag + "/dagRuns";
            var seen = new CopyOnWriteArrayList<String>();
            var event = new AtomicReference<>(event(dag));
            var afterRead = new AtomicReference<Runnable>();
            var afterLookup = new AtomicReference<Runnable>();
            server.createContext("/", ex -> {
                try (ex) {
                    String route = ex.getRequestURI().getPath();
                    seen.add(ex.getRequestMethod() + " " + route);
                    String response = "/auth/token".equals(route) ? "{\"access_token\":\"test\"}"
                            : path.equals(route) ? WorkspaceJson.write(Map.of("dag_runs", List.of(event.get(),
                                    event(dag).put("dag_run_id", "scheduled__other").put("run_type", "manual"))))
                            : route.endsWith("/taskInstances") ? WorkspaceJson.write(Map.of("task_instances", List.of(Map.of(
                                    "dag_id", event.get().get("dag_id"), "dag_run_id", event.get().get("dag_run_id"),
                                    "task_id", "execute", "map_index", -1, "try_number", 1))))
                            : route.endsWith("/logs/1") ? WorkspaceJson.write(Map.of("content", List.of("pipeline ok", "Authorization: Bearer private-token")))
                            : event.get().toString();
                    if (route.endsWith("/logs/1")) {
                        Runnable action = afterRead.getAndSet(null);
                        if (action != null) action.run();
                    }
                    if (route.endsWith("/dagRuns/uqp_run-m")) {
                        Runnable action = afterLookup.getAndSet(null);
                        if (action != null) action.run();
                    }
                    byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
                    ex.sendResponseHeaders(200, bytes.length);
                    ex.getResponseBody().write(bytes);
                }
            });
            server.start();
            String url = "http://127.0.0.1:" + server.getAddress().getPort();
            var airflow = new AirflowClient(new AirflowConfig(url, "runner", "fixture", "shared", ""), http);
            var credentials = new RunnerCredentials(WorkspaceJson.write(List.of(Map.of("tenant", "ops",
                    "servicePrincipalClientId", "report", "tokenSha256", "a".repeat(64)))));
            try (var sync = new HostedRunSync(db, airflow, credentials)) {
                sync.refresh();
                sync.refresh();
                var active = db.withHandle(h -> h.createQuery("SELECT * FROM ws_job_run").mapToMap().one());
                assertEquals("SCHEDULED", active.get("trigger_type"));
                assertEquals("RUNNING", active.get("status"));
                assertNull(active.get("git_release_id"));
                String details = active.get("task_results_json").toString();
                assertFalse(details.contains("SELECT"));
                assertEquals("2026-12-07", WorkspaceJson.tryParse(details).at("/0/businessDate").textValue());
                db.useHandle(h -> h.execute("UPDATE ws_job SET approved_approval_id=NULL, enabled=false"));
                event.set(event(dag).put("state", "success").put("end_date", "2026-12-07T20:00:11Z"));
                sync.refresh();
                event.set(event(dag).put("state", "failed").put("end_date", "2026-12-07T20:00:12Z"));
                sync.refresh();
                var result = db.withHandle(h -> h.createQuery("SELECT * FROM ws_job_run").mapToMap().one());
                assertEquals(active.get("id"), result.get("id"));
                assertEquals("SUCCEEDED", result.get("status"));
                assertEquals(8000L, result.get("duration_ms"));
                assertTrue(seen.contains("GET " + path + "/" + SOURCE));
                assertTrue(seen.stream().allMatch(s -> s.equals("POST /auth/token") || s.startsWith("GET " + path)));

                // Reading historic logs uses the original approval even after the schedule was removed.
                var store = new EngineeringStore(db);
                var preflight = new JobTaskPreflight(null, null, null, airflow, null, store, credentials, true);
                var service = new EngineeringService(store, null, null, null, airflow, null, null, preflight, null, null);
                String id = result.get("id").toString();
                assertEquals(true, store.getJobRun(owner("ops"), id).get("hasAirflowLogs"));
                seen.clear();
                assertThrows(WorkspaceApiException.class, () -> service.getRunAirflowLogs(owner("other"), id));
                assertLegacyLogAccess(db, store, service);
                assertTrue(seen.isEmpty());
                event.set(event(dag).put("state", "success").put("end_date", "2026-12-07T20:00:11Z"));
                var logs = service.getRunAirflowLogs(owner("ops"), id);
                assertEquals(dag, logs.get("dagId"));
                assertTrue(logs.toString().contains("pipeline ok"));
                assertFalse(logs.toString().contains("private-token"));
                assertTrue(seen.contains("GET " + path + "/" + SOURCE + "/taskInstances/execute/logs/1"));
                seen.clear();
                event.get().put("start_date", "2026-12-07T20:00:05Z");
                assertThrows(WorkspaceApiException.class, () -> service.getRunAirflowLogs(owner("ops"), id));
                assertEquals(List.of("GET " + path + "/" + SOURCE), seen);

                String sha = WorkspaceJson.tryParse(details).at("/0/payloadSha256").asText();
                var manual = WorkspaceJson.MAPPER.createObjectNode().put("hosted", true).put("scheduler", "AIRFLOW")
                        .put("airflowRunId", "uqp_run-m").put("airflowDagId", "shared").put("approvalId", "approved")
                        .put("payloadSha256", sha).put("servicePrincipalClientId", "report").put("businessDate", "2026-12-07");
                db.useHandle(h -> h.execute("""
                        INSERT INTO ws_job_run (id,tenant,job_id,job_name,trigger_type,triggered_by,status,task_results_json)
                        VALUES ('run-m','ops','job','日报','MANUAL','alice','SUCCEEDED',?)
                        """, WorkspaceJson.write(List.of(manual))));
                var conf = WorkspaceJson.MAPPER.createObjectNode().put("tenant", "ops").put("jobId", "job").put("runId", "run-m")
                        .put("approvalId", "approved").put("payloadSha256", sha).put("servicePrincipalClientId", "report")
                        .put("servicePrincipalId", "sp").put("businessDate", "2026-12-07");
                event.set(event("shared").put("dag_run_id", "uqp_run-m").put("run_type", "manual").put("triggered_by", "rest_api"));
                event.get().set("conf", conf);
                assertTrue(service.getRunAirflowLogs(owner("ops"), "run-m").toString().contains("pipeline ok"));
                for (String field : List.of("tenant", "jobId", "approvalId", "payloadSha256", "servicePrincipalId", "businessDate")) {
                    seen.clear();
                    event.get().set("conf", conf.deepCopy().put(field, "other"));
                    assertThrows(WorkspaceApiException.class, () -> service.getRunAirflowLogs(owner("ops"), "run-m"));
                    assertEquals(List.of("GET /api/v2/dags/shared/dagRuns/uqp_run-m"), seen);
                }
                // Losing access while validating a mismatched receipt still takes precedence over the binding error.
                afterLookup.set(() -> db.useHandle(h -> h.execute("UPDATE ws_job SET owner='bob'")));
                var hidden = assertThrows(WorkspaceApiException.class, () -> service.getRunAirflowLogs(owner("ops"), "run-m"));
                assertEquals("NOT_FOUND", hidden.code());
                assertNull(afterLookup.get());
                db.useHandle(h -> h.execute("UPDATE ws_job SET owner='alice'"));
                event.get().set("conf", conf);
                afterRead.set(() -> db.useHandle(h -> h.execute("UPDATE ws_job SET owner='bob'")));
                assertThrows(WorkspaceApiException.class, () -> service.getRunAirflowLogs(owner("ops"), "run-m"));
                assertNull(afterRead.get());
            }
        }
        finally {
            server.stop(0);
            db.useHandle(h -> h.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE"));
        }
    }
}
