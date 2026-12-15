package io.uqp.workspace.domain.governance;

import io.javalin.Javalin;
import io.javalin.json.JavalinJackson;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.domain.engineering.EtlRunnerRoutes;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.postgresql.ds.PGSimpleDataSource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HostedReleaseTest
{
    private static final String BODY = """
            {"tenant":"ops","servicePrincipalClientId":"report"}
            """;
    private static final String DAG = "shared_runner";
    private final String token = UUID.randomUUID().toString();
    private final HttpClient http = HttpClient.newHttpClient();
    private Javalin app;
    private GitReleaseService git;

    private void start(Jdbi db, String dag)
    {
        String config = WorkspaceJson.write(List.of(Map.of("tenant", "ops", "servicePrincipalClientId", "report",
                "tokenSha256", ApprovalStore.sha256Hex(token))));
        var runner = new EtlRunnerRoutes(null, db, () -> git, config, dag);
        app = Javalin.create(cfg -> {
            cfg.jsonMapper(new JavalinJackson(WorkspaceJson.MAPPER, false));
            cfg.routes.exception(WorkspaceApiException.class, (e, ctx) -> ctx.status(e.status()).json(e.body()));
            runner.register(cfg.routes);
        }).start("127.0.0.1", 0);
    }

    @AfterEach
    void stop()
    {
        if (app != null) app.stop();
        if (git != null) git.close();
        http.close();
    }

    private HttpResponse<String> request(String body, String... headers) throws Exception
    {
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port()
                + "/ws/api/v1/internal/etl/hosted/releases"))
                .header("Content-Type", "application/json").header("Authorization", "Bearer " + token);
        if (headers.length > 0) req.headers(headers);
        return http.send(req.POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void disabledUnlessExplicitlyConfiguredAndRestrictedToRunnerScope() throws Exception
    {
        start(null, "");
        assertEquals(503, request(BODY).statusCode());
        assertEquals(403, request(BODY.replace("ops", "other")).statusCode());
        assertEquals(403, request(BODY.replace("report", "other")).statusCode());
        assertEquals(403, request(BODY, "Cookie", "any=1").statusCode());
        assertEquals(400, request(BODY.replace("}", ",\"jobId\":\"j\"}")).statusCode());
        assertEquals(400, request(BODY.replace("}", ",\"tenant\":\"ops\"}")).statusCode());
    }

    @Test
    void gitConfigurationBlocksHostedExport() throws Exception
    {
        String config = """
                {"airflowUrl":"http://127.0.0.1:8080","repositories":[{"id":"sales","tenant":"ops","project":"42",
                 "branch":"main","bundle":"sales","runnerDagId":"shared","reviewers":["lead"]}]}
                """;
        git = new GitReleaseService(null, null, null, null, null, http, config, null, "fixture");
        start(null, DAG);
        assertEquals(503, request(BODY).statusCode());
    }

    private static Map<String, Object> job()
    {
        Map<String, Object> job = new LinkedHashMap<>();
        job.put("tenantId", "ops");
        job.put("id", "job");
        job.put("projectId", null);
        job.put("servicePrincipalId", "sp");
        job.put("approvedApprovalId", "approved");
        job.put("enabled", false);
        job.put("scheduleCron", "0 4 * * *");
        job.put("timezone", "Asia/Shanghai");
        job.put("maxRetries", 1);
        job.put("timeoutSec", 120);
        job.put("tasks", List.of(Map.of("queryId", "source")));
        return job;
    }

    private static String approve(Map<String, Object> job)
    {
        String raw = ApprovalStore.canonicalJson(EtlRelease.snapshot(job,
                Map.of("id", "sp", "oauthClientId", "report"), DAG, List.of(Map.of("sql", "SELECT 1"))));
        job.put("approvedPayloadSha256", ApprovalStore.sha256Hex(raw));
        return raw;
    }

    @Test
    void onlyVerifiedResolvedTasksWithValidScheduleCanBeHosted()
    {
        var job = job();
        String raw = approve(job);
        var release = HostedRelease.verify(job, raw, "report", DAG).orElseThrow();
        assertEquals(List.of(Map.of("sql", "SELECT 1")), release.tasks());
        assertFalse(release.enabled());
        assertTrue(HostedRelease.verify(job, raw + " ", "report", DAG).isEmpty());
        assertTrue(HostedRelease.verify(job, raw, "other", DAG).isEmpty());
        assertTrue(HostedRelease.verify(job, raw, "report", "other").isEmpty());
        job.put("scheduleCron", "0 5 * * *");
        assertTrue(HostedRelease.verify(job, raw, "report", DAG).isEmpty());
        job.put("scheduleCron", "*/0 * * * *");
        assertTrue(HostedRelease.verify(job, approve(job), "report", DAG).isEmpty());
        job.put("scheduleCron", "");
        job.put("timezone", "not-a-zone");
        assertTrue(HostedRelease.verify(job, approve(job), "report", DAG).isEmpty());
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "UQP_WORKSPACE_TEST_PG_URL", matches = "jdbc:postgresql:.+")
    void exportsOnlyTheCurrentExecutedReleaseOfAnActiveDistinctPrincipal() throws Exception
    {
        String schema = "hosted_" + UUID.randomUUID().toString().replace("-", "");
        var data = new PGSimpleDataSource();
        data.setUrl(System.getenv("UQP_WORKSPACE_TEST_PG_URL"));
        data.setUser(System.getenv().getOrDefault("UQP_WORKSPACE_TEST_PG_USER", System.getenv().getOrDefault("UQP_TEST_PG_USER", "postgres")));
        data.setPassword(System.getenv().getOrDefault("UQP_WORKSPACE_TEST_PG_PASSWORD", System.getenv().getOrDefault("UQP_TEST_PG_PASSWORD", "")));
        var db = Jdbi.create(data);
        db.useHandle(h -> h.execute("CREATE SCHEMA " + schema));
        try {
            data.setCurrentSchema(schema);
            Flyway.configure().dataSource(data).schemas(schema).load().migrate();
            start(db, DAG);
            var job = job();
            String raw = approve(job);
            String sha = ApprovalStore.sha256Hex(raw);
            db.useHandle(h -> {
                h.execute("""
                        INSERT INTO ws_principal (id,tenant,kind,oauth_sub,oauth_client_id,account)
                        VALUES ('sp','ops','SERVICE_PRINCIPAL','worker','report','svc')
                        """);
                h.execute("""
                        INSERT INTO ws_job (id,tenant,name,owner,enabled,schedule_cron,max_retries,timeout_sec,tasks_json,
                                            approved_approval_id,approved_payload_sha256,service_principal_id)
                        VALUES ('job','ops','日报','alice',false,'0 4 * * *',1,120,?,'approved',?,'sp')
                        """, WorkspaceJson.write(job.get("tasks")), sha);
                h.execute("INSERT INTO ws_job (id,tenant,name,owner) VALUES ('draft','ops','草稿','alice')");
                for (var id : List.of("approved", "history")) {
                    h.execute("""
                            INSERT INTO ws_approval (id,tenant,kind,title,status,requester_account,payload_json,payload_sha256)
                            VALUES (?,'ops','ETL_RELEASE','日报','EXECUTED','alice',?,?)
                            """, id, raw, sha);
                }
            });
            var response = request(BODY);
            assertEquals(200, response.statusCode());
            assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
            var items = WorkspaceJson.MAPPER.readTree(response.body()).path("releases");
            assertEquals(1, items.size());
            assertEquals(WorkspaceJson.MAPPER.valueToTree(HostedRelease.verify(job, raw, "report", DAG).orElseThrow()), items.get(0));
            assertFalse(response.body().contains("alice"));
            db.useHandle(h -> h.execute("UPDATE ws_job SET enabled=true WHERE id='job'"));
            assertTrue(WorkspaceJson.MAPPER.readTree(request(BODY).body()).at("/releases/0/enabled").asBoolean());
            for (String change : List.of(
                    "UPDATE ws_approval SET status='APPROVED' WHERE id='approved'",
                    "UPDATE ws_approval SET git_job_id='job' WHERE id='approved'",
                    "UPDATE ws_approval SET payload_json='{}' WHERE id='approved'",
                    "UPDATE ws_principal SET status='SUSPENDED'",
                    "UPDATE ws_principal SET oauth_client_id='other'",
                    "UPDATE ws_job SET tasks_json='[]' WHERE id='job'")) {
                db.useHandle(h -> h.execute(change));
                var rejected = request(BODY);
                assertEquals(200, rejected.statusCode());
                assertEquals("[]", WorkspaceJson.MAPPER.readTree(rejected.body()).path("releases").toString());
                db.useHandle(h -> {
                    h.execute("UPDATE ws_approval SET status='EXECUTED',git_job_id=NULL,payload_json=? WHERE id='approved'", raw);
                    h.execute("UPDATE ws_principal SET status='ACTIVE',oauth_client_id='report'");
                });
            }
        }
        finally {
            db.useHandle(h -> h.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE"));
        }
    }
}
