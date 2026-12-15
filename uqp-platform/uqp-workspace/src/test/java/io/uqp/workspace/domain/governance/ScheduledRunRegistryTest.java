package io.uqp.workspace.domain.governance;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.domain.engineering.EngineeringStore;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.postgresql.ds.PGSimpleDataSource;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfEnvironmentVariable(named = "UQP_WORKSPACE_TEST_PG_URL", matches = "jdbc:postgresql:.+")
class ScheduledRunRegistryTest
{
    private static final String SOURCE = "scheduled__2024-12-13T20:00:00+00:00";
    private static final String DAG = EtlRelease.gitDagId("terminal", "job");
    private static final String PATH = "/api/v2/dags/" + DAG;
    private final String schema = "ws_sched_" + UUID.randomUUID().toString().replace("-", "");
    private final HttpClient http = HttpClient.newHttpClient();
    private final List<String> seen = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private Jdbi db;
    private GitReleaseService git;
    private String sha;
    private volatile String run;
    private volatile Runnable onRead = () -> {};

    private ObjectNode scheduled()
    {
        return WorkspaceJson.MAPPER.createObjectNode().put("dag_id", DAG)
                .put("dag_run_id", SOURCE).put("run_type", "scheduled").put("triggered_by", "timetable")
                .put("state", "running").put("bundle_version", "v1").put("start_date", "2024-12-13T20:00:03Z")
                .put("data_interval_end", "2024-12-13T20:00:00Z").putNull("conf")
                .set("dag_versions", WorkspaceJson.MAPPER.valueToTree(List.of(
                        Map.of("dag_id", DAG, "bundle_name", "ops", "bundle_version", "v1"))));
    }

    @BeforeEach
    void start() throws Exception
    {
        var data = new PGSimpleDataSource();
        data.setUrl(System.getenv("UQP_WORKSPACE_TEST_PG_URL"));
        data.setUser(System.getenv().getOrDefault("UQP_WORKSPACE_TEST_PG_USER", System.getenv().getOrDefault("UQP_TEST_PG_USER", "postgres")));
        data.setPassword(System.getenv().getOrDefault("UQP_WORKSPACE_TEST_PG_PASSWORD", System.getenv().getOrDefault("UQP_TEST_PG_PASSWORD", "")));
        db = Jdbi.create(data);
        db.useHandle(h -> h.execute("CREATE SCHEMA " + schema));
        data.setCurrentSchema(schema);
        Flyway.configure().dataSource(data).schemas(schema).load().migrate();

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var config = WorkspaceJson.MAPPER.createObjectNode().put("airflowUrl", "http://127.0.0.1:" + server.getAddress().getPort());
        config.putArray("repositories").addObject().put("id", "telemetry").put("tenant", "terminal")
                .put("project", "ops").put("branch", "main").put("bundle", "ops").put("runnerDagId", "runner")
                .putArray("reviewers").add("reviewer");
        var payload = new LinkedHashMap<String, Object>();
        payload.put("version", EtlRelease.VERSION);
        payload.put("tenant", "terminal");
        payload.put("jobId", "job");
        payload.put("projectId", "");
        payload.put("servicePrincipalId", "svc");
        payload.put("servicePrincipalClientId", "client");
        payload.put("dagId", DAG);
        payload.put("scheduleCron", "0 4 * * *");
        payload.put("timezone", "Asia/Shanghai");
        payload.put("tasks", List.of(Map.of("sql", "SELECT DATE '${business_date}'", "businessDateOffsetDays", -1)));
        GitTarget.parse(config).get("telemetry").bind(payload, "");
        String snapshot = ApprovalStore.canonicalJson(payload);
        sha = ApprovalStore.sha256Hex(snapshot);
        db.useHandle(h -> {
            h.execute("""
                    INSERT INTO ws_principal (id,tenant,kind,oauth_sub,oauth_client_id,account)
                    VALUES ('svc','terminal','SERVICE_PRINCIPAL','worker','client','agent')
                    """);
            h.execute("""
                    INSERT INTO ws_job (id,tenant,owner,name,approved_approval_id,approved_payload_sha256,service_principal_id)
                    VALUES ('job','terminal','owner','维测日报','approved',?,'svc')
                    """, sha);
            h.execute("""
                    INSERT INTO ws_approval (id,tenant,kind,git_job_id,title,status,requester_account,payload_json,payload_sha256)
                    VALUES ('approved','terminal','ETL_RELEASE','job','维测日报','EXECUTED','owner',?,?)
                    """, snapshot, sha);
        });
        run = scheduled().toString();
        server.createContext("/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                seen.add(exchange.getRequestMethod() + " " + path);
                String result = "{}";
                if (path.equals(PATH)) {
                    result = WorkspaceJson.write(Map.of("dag_id", DAG, "is_paused", false, "is_stale", false,
                            "has_import_errors", false, "bundle_name", "ops", "bundle_version", "v1",
                            "tags", List.of(Map.of("name", "uqp-sha256:" + sha))));
                }
                if (path.equals(PATH + "/dagRuns/" + SOURCE)) {
                    onRead.run();
                    result = run;
                }
                byte[] bytes = result.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        git = new GitReleaseService(db, new PrincipalStore(db), null, new EngineeringStore(db), null, http,
                config.toString(), new GitReviewAdapter() {
                    public Review submit(String project, String branch, String source, String path, String file,
                            String title, List<String> reviewers, String requester) { throw new AssertionError(); }
                    public Decision inspect(String project, String branch, String source, String path, String file,
                            Review review, List<String> reviewers, String requester) { throw new AssertionError(); }
                }, "runner.test");
    }

    @AfterEach
    void stop()
    {
        if (git != null) git.close();
        if (server != null) server.stop(0);
        http.close();
        if (db != null) db.useHandle(h -> h.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE"));
    }

    private String register()
    {
        return git.registerScheduledRun("terminal", "job", "approved", sha, SOURCE, "client");
    }

    @Test
    void concurrentCallbacksRegisterOneBusinessDayAndReconcileTheRealRemoteId() throws Exception
    {
        var first = CompletableFuture.supplyAsync(this::register);
        var second = CompletableFuture.supplyAsync(this::register);
        String id = first.get(20, TimeUnit.SECONDS);
        assertEquals(id, second.get(20, TimeUnit.SECONDS));
        assertTrue(ScheduledRunRegistry.matches("terminal", "job", id, SOURCE));
        assertFalse(ScheduledRunRegistry.matches("other", "job", id, SOURCE));
        var row = db.withHandle(h -> h.createQuery("SELECT * FROM ws_job_run").mapToMap().one());
        assertEquals("SCHEDULED", row.get("trigger_type"));
        assertEquals("RUNNING", row.get("status"));
        var receipt = WorkspaceJson.tryParse((String) row.get("task_results_json")).path(0);
        assertEquals(SOURCE, receipt.path("airflowRunId").asText());
        assertEquals("2024-12-13", receipt.path("businessDate").asText());
        db.useHandle(h -> h.execute("UPDATE ws_job SET name='更新草稿'"));
        assertEquals(id, register());
        db.useHandle(h -> h.execute("UPDATE ws_job SET approved_approval_id=NULL"));
        run = scheduled().put("state", "success").toString();
        git.refresh();
        assertEquals("SUCCEEDED", db.withHandle(h -> h.createQuery("SELECT status FROM ws_job_run").mapTo(String.class).one()));
        assertEquals("GET " + PATH + "/dagRuns/" + SOURCE, seen.getLast());
        assertTrue(seen.stream().allMatch(call -> call.startsWith("GET ")));
    }

    @Test
    void finishCanArriveFirstButCannotFlipOrReopenTheRun()
    {
        run = scheduled().put("state", "failed").put("end_date", "2024-12-13T20:01:03Z").toString();
        String id = git.recordScheduledRun("terminal", "job", "approved", sha, SOURCE, "client");
        assertEquals(id, git.recordScheduledRun("terminal", "job", "approved", sha, SOURCE, "client"));
        var row = db.withHandle(h -> h.createQuery("SELECT status,duration_ms FROM ws_job_run").mapToMap().one());
        assertEquals("FAILED", row.get("status"));
        assertEquals(60000L, row.get("duration_ms"));
        assertThrows(WorkspaceApiException.class, this::register);
        run = scheduled().put("state", "success").put("end_date", "2024-12-13T20:01:03Z").toString();
        assertThrows(WorkspaceApiException.class, () -> git.recordScheduledRun("terminal", "job", "approved", sha, SOURCE, "client"));
        run = scheduled().toString();
        assertThrows(WorkspaceApiException.class, () -> git.recordScheduledRun("terminal", "job", "approved", sha, SOURCE, "client"));
    }

    @Test
    void laterNodesUseTheOriginalApprovalBundleAndActivePrincipalAfterRepublish()
    {
        String id = register();
        seen.clear();
        db.useHandle(h -> h.execute("""
                UPDATE ws_job SET approved_approval_id='next',approved_payload_sha256='different',service_principal_id=NULL
                """));
        assertEquals(id, register());
        assertEquals(List.of("GET " + PATH + "/dagRuns/" + SOURCE), seen);
        assertThrows(WorkspaceApiException.class, () -> git.registerScheduledRun(
                "terminal", "job", "approved", sha, SOURCE + "1", "client"));
        assertThrows(WorkspaceApiException.class, () -> git.registerScheduledRun(
                "terminal", "job", "approved", sha, SOURCE, "different"));
        assertThrows(WorkspaceApiException.class, () -> git.registerScheduledRun(
                "terminal", "job", "next", sha, SOURCE, "client"));
        assertEquals(1, seen.size());
        run = scheduled().put("bundle_version", "v2").toString();
        assertThrows(WorkspaceApiException.class, this::register);
        run = scheduled().put("start_date", "2024-12-13T20:00:04Z").toString();
        assertThrows(WorkspaceApiException.class, this::register);
        run = scheduled().toString();
        onRead = () -> db.useHandle(h -> h.execute("UPDATE ws_principal SET status='SUSPENDED' WHERE id='svc'"));
        assertThrows(WorkspaceApiException.class, this::register);
        assertEquals(1, db.withHandle(h -> h.createQuery("SELECT count(*) FROM ws_job_run").mapTo(int.class).one()).intValue());
    }

    @Test
    void refusesManualOrMismatchedRunsAndRechecksTheBindingAfterAirflow()
    {
        for (String source : List.of("uqp_run-123", "scheduled__../escape", "~")) {
            assertThrows(WorkspaceApiException.class,
                    () -> git.registerScheduledRun("terminal", "job", "approved", sha, source, "client"));
        }
        assertThrows(WorkspaceApiException.class, () -> git.registerScheduledRun("other", "job", "approved", sha, SOURCE, "client"));
        assertThrows(WorkspaceApiException.class, () -> git.registerScheduledRun("terminal", "job", "approved", sha, SOURCE, "wrong"));
        assertTrue(seen.isEmpty());
        for (ObjectNode invalid : List.of(scheduled().put("run_type", "manual"), scheduled().put("triggered_by", "rest_api"),
                scheduled().put("bundle_version", "v2"), scheduled().put("dag_run_id", SOURCE + "b"),
                scheduled().put("state", "failed"), scheduled().putNull("dag_versions"),
                scheduled().putNull("data_interval_end"), scheduled().putNull("start_date"),
                scheduled().<ObjectNode>set("conf", WorkspaceJson.MAPPER.createObjectNode().put("sql", "SELECT 1")),
                scheduled().<ObjectNode>set("dag_versions", WorkspaceJson.MAPPER.createArrayNode()))) {
            run = invalid.toString();
            assertThrows(WorkspaceApiException.class, this::register, invalid::toString);
        }
        run = scheduled().toString();
        onRead = () -> db.useHandle(h -> h.execute("UPDATE ws_principal SET status='SUSPENDED'"));
        assertThrows(WorkspaceApiException.class, this::register);
        assertEquals(0, db.withHandle(h -> h.createQuery("SELECT count(*) FROM ws_job_run").mapTo(int.class).one()).intValue());
    }
}
