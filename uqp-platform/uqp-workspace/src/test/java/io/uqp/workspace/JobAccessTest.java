package io.uqp.workspace;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.javalin.Javalin;
import org.apache.commons.pool2.impl.GenericObjectPoolConfig;
import redis.clients.jedis.UnifiedJedis;
import io.uqp.workspace.auth.WorkspaceAuth;
import io.uqp.workspace.domain.ai.AiStore;
import io.uqp.workspace.domain.analytics.AnalyticsStore;
import io.uqp.workspace.domain.engineering.AirflowClient;
import io.uqp.workspace.domain.engineering.EngineeringRoutes;
import io.uqp.workspace.domain.engineering.EngineeringService;
import io.uqp.workspace.domain.engineering.EngineeringStore;
import io.uqp.workspace.domain.engineering.SparkEtlClient;
import io.uqp.workspace.gateway.TrinoStatementBridge;
import io.uqp.workspace.domain.hub.HubRoutes;
import io.uqp.workspace.domain.hub.HubService;
import io.uqp.workspace.domain.hub.HubStore;
import io.uqp.workspace.domain.ml.MlRoutes;
import io.uqp.workspace.domain.ml.MlService;
import io.uqp.workspace.domain.ml.MlStore;
import io.uqp.workspace.store.WorkspaceStore;
import io.uqp.workspace.support.OutboundUrlGuard;
import io.uqp.workspace.support.ResourceAclService;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGSimpleDataSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfEnvironmentVariable(named = "UQP_WORKSPACE_TEST_PG_URL", matches = "jdbc:postgresql:.+")
class JobAccessTest
{
    private static final String MEMBERS = "/job-projects/retail/members";
    private static final String RUN = "/runs/run-visible";
    private static final String LOGS = RUN + "/airflow-logs";
    private static final String DAG_RUN = "/api/v2/dags/shared/dagRuns/uqp_run-visible";
    private static final String PRIVATE = "{\"projectId\":null,\"entries\":[]}";
    private static final String SHARED = """
            {"projectId":null,"entries":[
              {"granteeKind":"USER","granteeId":"bob","permission":"VIEWER","actions":[]},
              {"granteeKind":"USER","granteeId":"writer","permission":"EDITOR","actions":[]},
              {"granteeKind":"USER","granteeId":"runner","permission":"EDITOR","actions":["RUN"]},
              {"granteeKind":"USER","granteeId":"reader","permission":"VIEWER","actions":["LOG"]},
              {"granteeKind":"USER","granteeId":"delegate","permission":"OWNER","actions":[]}
            ]}
            """;

    private final String schema = "ws_job_test_" + UUID.randomUUID().toString().replace("-", "");
    private final HttpClient http = HttpClient.newHttpClient();
    private final List<String> airflowCalls = new CopyOnWriteArrayList<>();
    private final List<String> checkedSql = new CopyOnWriteArrayList<>();
    private final List<String> sparkChecks = new CopyOnWriteArrayList<>();
    private final List<String> handoff = new CopyOnWriteArrayList<>();
    private final List<JsonNode> submissions = new CopyOnWriteArrayList<>();
    private TrinoStatementBridge bridge;
    private SparkEtlClient spark;
    private HttpServer upstream;
    private Javalin app;
    private WorkspaceAuth auth;
    private UnifiedJedis redis;
    private String signedRunner;
    private Jdbi db;
    private String job;
    private String acl;

    @BeforeEach
    void start(@TempDir Path temp, TestInfo test) throws Exception
    {
        PGSimpleDataSource data = new PGSimpleDataSource();
        data.setUrl(System.getenv("UQP_WORKSPACE_TEST_PG_URL"));
        data.setUser(System.getenv().getOrDefault("UQP_TEST_PG_USER", "postgres"));
        data.setPassword(System.getenv().getOrDefault("UQP_TEST_PG_PASSWORD", ""));
        Jdbi.create(data).useHandle(h -> h.execute("CREATE SCHEMA " + schema));
        db = Jdbi.create(data);
        data.setCurrentSchema(schema);
        Flyway.configure().dataSource(data).schemas(schema).target("3").load().migrate();
        db.useHandle(h -> h.execute("""
                INSERT INTO ws_acl(id, tenant, resource_kind, resource_id, grantee_kind, grantee_id, permission, granted_by)
                VALUES ('legacy-edit','sales','job','job-old','USER','writer','EDIT','alice'),
                       ('legacy-view','sales','job','job-old','USER','reader','VIEWER','alice'),
                       ('legacy-query','sales','query','q-old','USER','writer','EDIT','alice')
                """));
        Flyway.configure().dataSource(data).schemas(schema).load().migrate();

        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/internal/v1/workspace/identity/", ex -> {
            String path = ex.getRequestURI().getPath();
            String user = path.substring(path.lastIndexOf('/') + 1);
            reply(ex, 200, WorkspaceJson.write(Map.of("account", user, "tenant", user.equals("other") ? "hr" : "sales",
                    "sparkQuota", user.equals("zero_spark") ? 0 : 2,
                    "adminTenants", user.equals("lead") ? List.of("sales") : List.of(), "platformAdmin", user.equals("root"))));
        });
        upstream.createContext("/internal/v1/workspace/quota", ex -> reply(ex, 200, "{}"));
        upstream.createContext("/sso", ex -> reply(ex, 200, "{\"active\":true,\"sub\":\"runner\",\"aud\":\"uqp-gateway\"}"));
        upstream.createContext("/uqp/v1/authorize", ex -> {
            handoff.add("trino");
            String sql = WorkspaceJson.tryParse(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)).path("sql").asText();
            checkedSql.add(sql);
            if (!"Bearer fixture-runner".equals(ex.getRequestHeaders().getFirst("Authorization")) || sql.contains("restricted")) {
                reply(ex, 403, "{\"code\":\"TABLE_DENIED\"}");
            }
            else if (sql.contains("offline")) {
                reply(ex, 503, "{\"code\":\"AUTHZ_UNAVAILABLE\"}");
            }
            else {
                reply(ex, 200, WorkspaceJson.write(Map.of("allowed", true, "tenant", "sales",
                        "account", "runner", "fingerprint", "a".repeat(64))));
            }
        });
        upstream.createContext("/authz/accounts/runner/data-roles", ex -> reply(ex, 200, "{\"roles\":[\"reader\"]}"));
        upstream.createContext("/authz/table-grants", ex -> {
            handoff.add("spark");
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            sparkChecks.add(body);
            if (body.contains("offline")) {
                reply(ex, 503, "{}");
                return;
            }
            reply(ex, 200, """
                    {"grants":[{"permissionName":"spark","schema":"default","table":"orders","read":["reader"],"write":[]}]}
                    """);
        });
        upstream.createContext("/auth/token", ex -> reply(ex, 201, "{\"access_token\":\"shared-token\"}"));
        upstream.createContext("/api/v2/dags/", ex -> {
            if (!"Bearer shared-token".equals(ex.getRequestHeaders().getFirst("Authorization"))) {
                reply(ex, 401, "{}");
                return;
            }
            String path = ex.getRequestURI().getPath();
            airflowCalls.add(path);
            if (path.matches("/api/v2/dags/shared/dagRuns/uqp_run-[a-f0-9]{12}")) {
                handoff.add("status");
                String id = path.substring(path.lastIndexOf('/') + 1);
                reply(ex, 200, WorkspaceJson.write(Map.of("dag_id", "shared", "dag_run_id", id, "state", "success")));
                return;
            }
            switch (path) {
                case "/api/v2/dags/shared" -> reply(ex, 200, """
                        {"dag_id":"shared","is_paused":false,"is_stale":false,"has_import_errors":false,"scheduling_state":"active"}
                        """);
                case "/api/v2/dags/shared/dagRuns" -> {
                    JsonNode body = WorkspaceJson.tryParse(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                    handoff.add("submit");
                    submissions.add(body);
                    reply(ex, 200, WorkspaceJson.write(Map.of("dag_id", "shared", "dag_run_id", body.get("dag_run_id"), "state", "queued")));
                }
                case DAG_RUN -> reply(ex, 200, """
                        {"dag_id":"shared","dag_run_id":"uqp_run-visible","state":"failed"}
                        """);
                case DAG_RUN + "/taskInstances" -> reply(ex, 200, """
                        {"task_instances":[{"dag_id":"shared","dag_run_id":"uqp_run-visible","map_index":-1,
                            "task_id":"work","state":"failed","try_number":1}]}
                        """);
                case DAG_RUN + "/taskInstances/work/logs/1" -> reply(ex, 200, """
                        {"content":[{"event":"live-progress"},{"event":"Authorization: Bearer live-secret-token"}],"continuation_token":null}
                        """);
                default -> reply(ex, 404, "{}");
            }
        });
        upstream.start();
        String url = "http://127.0.0.1:" + upstream.getAddress().getPort();
        var console = new ConsoleInternalClient(url, Files.writeString(temp.resolve("token"), "fixture"), http);
        if (System.getenv("UQP_WORKSPACE_TEST_REDIS_URI") != null) {
            redis = WorkspaceApp.openRedis(System.getenv("UQP_WORKSPACE_TEST_REDIS_URI"), new GenericObjectPoolConfig<>(), 2000);
        }
        auth = new WorkspaceAuth(new byte[32], null, redis, console, url + "/sso", "uqp-gateway", http, Clock.systemUTC());
        var airflow = test.getTags().contains("direct") ? null :
                new AirflowClient(new WorkspaceConfig.AirflowConfig(url, "runner", "fixture", "shared", "https://airflow.invalid"), http);
        var workspace = new WorkspaceStore(db);
        var access = new ResourceAclService(db);
        var store = new EngineeringStore(db);
        bridge = new TrinoStatementBridge(url, Set.of(), http, db, 50, 90, temp);
        spark = new SparkEtlClient(WorkspaceConfig.SparkConnectConfig.DISABLED, url + "/authz", redis, http);
        var service = new EngineeringService(store, workspace, auth, bridge, airflow, spark, null);
        var hubStore = new HubStore(db);
        var ml = new MlStore(db);
        var hub = new HubService(hubStore, workspace, new AnalyticsStore(db), store, new AiStore(db), ml, auth, bridge, console);
        app = WorkspaceApp.createServer(auth, workspace, null, console, null, db, null, "", "",
                List.of(new EngineeringRoutes(auth, store, service)::register, new HubRoutes(auth, hubStore, hub)::register,
                        new MlRoutes(auth, ml, new MlService(ml, auth, bridge, http))::register),
                null, null, access, null, null, null).start("127.0.0.1", 0);

        String id = createJobAndRun("run-visible", 1);
        job = "/jobs/" + id;
        acl = "/acl/job/" + id;
    }

    @AfterEach
    void stop()
    {
        try {
            if (app != null) app.stop();
            if (bridge != null) bridge.shutdown();
            if (spark != null) spark.close();
            if (signedRunner != null) auth.logout(signedRunner);
            if (upstream != null) upstream.stop(0);
            if (redis != null) redis.close();
            http.close();
        }
        finally {
            if (db != null) db.useHandle(h -> h.execute("DROP SCHEMA " + schema + " CASCADE"));
        }
    }

    @Test
    void recentsAreRecordedOncePerAccountAndTenant() throws Exception
    {
        String entry = """
                {"kind":"table","refId":"lake.daily.orders","name":"%s","path":"lake.daily",
                 "tenantId":"hr","account":"bob"}
                """;
        request("alice", "POST", "/recents", entry.formatted("orders"), 204);
        request("alice", "POST", "/recents", entry.formatted("latest orders"), 204);
        var items = get("alice", "/recents").path("recents");
        assertEquals(1, items.size());
        assertEquals("sales", items.get(0).path("tenantId").asText());
        assertEquals("table", items.get(0).path("kind").asText());
        assertEquals("lake.daily.orders", items.get(0).path("refId").asText());
        assertEquals("latest orders", items.get(0).path("name").asText());
        assertEquals("lake.daily", items.get(0).path("path").asText());
        assertEquals(WorkspaceJson.MAPPER.createArrayNode(), get("bob", "/recents").path("recents"));
        assertEquals(WorkspaceJson.MAPPER.createArrayNode(), get("other", "/recents").path("recents"));
    }

    @Test
    void domainsAreSharedOnlyWithinTheCreatingTenant() throws Exception
    {
        String domain = """
                {"name":"Retail","description":"Order reporting","tenantId":"hr","owner":"bob"}
                """;
        var created = request("alice", "POST", "/domains", domain, 201);
        assertTrue(created.path("id").asText().startsWith("dom-"));
        assertEquals("sales", created.path("tenantId").asText());
        assertEquals("alice", created.path("owner").asText());
        assertEquals("Retail", created.path("name").asText());
        assertEquals("Order reporting", created.path("description").asText());
        assertEquals(created, get("bob", "/domains").at("/domains/0"));
        assertEquals(WorkspaceJson.MAPPER.createArrayNode(), get("other", "/domains").path("domains"));
    }

    @Test
    void marketplaceRetiresUnsupportedTemplatesWithoutRemovingPastInstalls() throws Exception
    {
        String listings = "/marketplace/listings";
        var store = new HubStore(db);
        var workspace = new WorkspaceStore(db);
        String oldId = (String) workspace.createQuery("sales", "alice", "旧巡检", "", "SHOW TABLES",
                null, "48", "c48", "uqp_biz", "MYSQL", List.of()).get("id");
        store.recordMarketplaceInstall("sales", "alice", "mkt-mysql-biz-health", oldId, "QUERY_PACK");
        String visible = get("alice", listings).path("listings").toString();
        assertTrue(visible.contains("mkt-trino-tpch-overview"));
        for (String id : List.of("mkt-spark-notebook", "mkt-mysql-biz-health")) {
            assertFalse(visible.contains(id));
            assertEquals("UNSUPPORTED_ENGINE", request("alice", "POST", listings + "/" + id + "/install", "{}", 400)
                    .path("code").asText());
        }
        for (var fields : List.of(
                Map.of("engine", "MYSQL"),
                Map.of("payload", Map.of("engine", "SPARK")),
                Map.of("payload", Map.of("defaultEngine", "SPARK")),
                Map.of("payload", Map.of("cells", List.of(Map.of("engine", "SPARK")))),
                Map.of("payload", Map.of("widgets", List.of(Map.of("engine", "DORIS")))))) {
            ObjectNode body = WorkspaceJson.MAPPER.valueToTree(fields);
            body.put("title", "不支持的引擎");
            assertEquals("UNSUPPORTED_ENGINE", request("alice", "POST", listings, body.toString(), 400).path("code").asText());
        }
        assertEquals(oldId, get("alice", "/marketplace/installs").at("/installs/0/installedAssetId").asText());
        assertEquals("MYSQL", workspace.getQuery("sales", "alice", false, oldId).get("engine"));
        assertEquals(1, store.getMarketplaceListing("sales", "mkt-mysql-biz-health").get("installCount"));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "UQP_WORKSPACE_TEST_REDIS_URI", matches = "redis.+")
    void marketplaceBindsExplicitCatalogsAndRetainsUntargetedQueryPacks() throws Exception
    {
        signedRunner = auth.encodeCookie(auth.loginWithSsoToken("fixture-runner").cookie());
        upstream.createContext("/uqp/v1/catalogs", ex -> reply(ex, 200, """
                [{"cid":"1","engine":"SPARK","catalog":"mysql"},
                 {"cid":"10","engine":"TRINO","catalog":"datalake"},
                 {"cid":"17","engine":"TRINO","catalog":"mysql"},
                 {"cid":"18","engine":"TRINO","catalog":"tpch"}]
                """));
        var mysql = installTemplate("QUERY_PACK", Map.of("catalog", "mysql", "sql", "SHOW TABLES"), 201);
        assertEquals("TRINO", mysql.at("/asset/engine").asText());
        assertEquals("17", mysql.at("/asset/cid").asText());
        assertEquals("mysql", mysql.at("/asset/catalog").asText());
        var legacy = installTemplate("QUERY_PACK", Map.of("sql", "SELECT 1"), 201);
        assertEquals("10", legacy.at("/asset/cid").asText());
        var notebook = installTemplate("NOTEBOOK_TEMPLATE", Map.of("defaultCatalog", "mysql",
                "cells", List.of(Map.of("content", "SHOW TABLES"), Map.of("catalog", "tpch", "content", "SELECT 1"))), 201);
        assertEquals("17", notebook.at("/asset/defaultCid").asText());
        assertEquals("17", notebook.at("/asset/cells/0/cid").asText());
        assertEquals("18", notebook.at("/asset/cells/1/cid").asText());
        var dash = request("runner", "POST", "/marketplace/listings/mkt-trino-bi-board/install", "{}", 201);
        assertEquals("18", dash.at("/asset/widgets/0/cid").asText());
        assertEquals("tpch", dash.at("/asset/widgets/0/catalog").asText());
        var builtin = request("runner", "POST", "/marketplace/listings/mkt-trino-tpch-overview/install", "{}", 201);
        assertEquals("18", builtin.at("/asset/cid").asText());
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "UQP_WORKSPACE_TEST_REDIS_URI", matches = "redis.+")
    void marketplaceRejectsUnresolvedTargetsBeforeCloningOrCountingInstalls() throws Exception
    {
        signedRunner = auth.encodeCookie(auth.loginWithSsoToken("fixture-runner").cookie());
        upstream.createContext("/uqp/v1/catalogs", ex -> reply(ex, 200, """
                [{"cid":"10","engine":"TRINO","catalog":"tpch"},{"cid":"10","engine":"TRINO","catalog":"datalake"},
                 {"cid":"17","engine":"TRINO","catalog":"mysql"}]
                """));
        assertEquals("INVALID_QUERY_TARGET", installTemplate("QUERY_PACK", Map.of("cid", "10", "catalog", "mysql"), 400)
                .path("code").asText());
        assertEquals("INVALID_QUERY_TARGET", installTemplate("NOTEBOOK_TEMPLATE",
                Map.of("catalog", "tpch", "defaultCatalog", "mysql"), 400).path("code").asText());
        assertEquals("AMBIGUOUS_QUERY_TARGET", installTemplate("QUERY_PACK", Map.of("cid", "10"), 400).path("code").asText());
        assertEquals("INVALID_QUERY_TARGET", installTemplate("DASHBOARD_TEMPLATE", Map.of("widgets",
                List.of(Map.of("catalog", "mysql"), Map.of("catalog", "missing"))), 400).path("code").asText());
        assertTrue(get("runner", "/marketplace/installs").path("installs").isEmpty());
        assertEquals(0, db.withHandle(h -> h.createQuery("""
                SELECT (SELECT COUNT(*) FROM ws_query WHERE owner='runner') +
                       (SELECT COUNT(*) FROM ws_dashboard WHERE owner='runner') +
                       (SELECT SUM(install_count) FROM ws_marketplace_listing WHERE tenant='sales')
                """).mapTo(Integer.class).one()).intValue());
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "UQP_WORKSPACE_TEST_REDIS_URI", matches = "redis.+")
    void marketplaceDoesNotGuessAfterCatalogLookupFailure() throws Exception
    {
        signedRunner = auth.encodeCookie(auth.loginWithSsoToken("fixture-runner").cookie());
        upstream.createContext("/uqp/v1/catalogs", ex -> reply(ex, 503, "{}"));
        request("runner", "POST", "/marketplace/listings/mkt-trino-tpch-overview/install", "{}", 503);
        assertTrue(get("runner", "/marketplace/installs").path("installs").isEmpty());
        assertEquals(0, new HubStore(db).getMarketplaceListing("sales", "mkt-trino-tpch-overview").get("installCount"));
    }

    private JsonNode installTemplate(String kind, Object payload, int expected) throws Exception
    {
        String path = "/marketplace/listings";
        var listing = request("runner", "POST", path,
                WorkspaceJson.write(Map.of("title", "测试模板", "assetKind", kind, "payload", payload)), 201);
        return request("runner", "POST", path + "/" + listing.path("id").asText() + "/install", "{}", expected);
    }

    @Test
    void modelRegistryPersistsOnlyTheSelectedVersionStageAndDeletesItsVersions() throws Exception
    {
        var created = request("alice", "POST", "/models", """
                {"name":"fixture-forecast","framework":"ONNX","artifactUri":"memory://fixture/v1"}
                """, 201);
        String id = created.path("id").asText();
        assertFalse(id.isBlank());
        String model = "/models/" + id;
        assertEquals("alice", created.path("owner").asText());
        assertEquals(1, created.path("latestVersion").asInt());
        assertEquals("DEVELOPMENT", created.at("/versions/0/stage").asText());
        assertEquals("memory://fixture/v1", get("alice", model).at("/versions/0/artifactUri").asText());
        request("other", "GET", model, null, 404);

        var updated = request("alice", "PUT", model, """
                {"description":"Test forecast","aliases":["candidate"]}
                """, 200);
        assertEquals("candidate", updated.at("/aliases/0").asText());
        var added = request("alice", "POST", model + "/versions", """
                {"artifactUri":"memory://fixture/v2","metrics":{"samples":42}}
                """, 201);
        assertEquals(2, added.path("latestVersion").asInt());
        assertEquals(2, added.path("versions").size());
        assertEquals(2, added.at("/versions/0/versionNum").asInt());
        assertEquals(42, added.at("/versions/0/metrics/samples").asInt());
        String stage = model + "/versions/" + added.at("/versions/0/id").asText() + "/stage";
        String promote = WorkspaceJson.write(Map.of("stage", "STAGING"));
        request("bob", "PUT", stage, promote, 403);
        assertEquals("STAGING", request("alice", "PUT", stage, promote, 200).at("/versions/0/stage").asText());
        var stored = get("alice", model);
        assertEquals("Test forecast", stored.path("description").asText());
        assertEquals("memory://fixture/v2", stored.at("/versions/0/artifactUri").asText());
        assertEquals("STAGING", stored.at("/versions/0/stage").asText());
        assertEquals(created.at("/versions/0"), stored.at("/versions/1"));

        request("alice", "DELETE", model, null, 204);
        request("alice", "GET", model, null, 404);
        assertEquals(0, db.withHandle(h -> h.createQuery("SELECT count(*) FROM ws_model_version WHERE model_id = :id")
                .bind("id", id).mapTo(Integer.class).one()).intValue());
    }

    @Test
    void privateByDefaultAndNoImplicitAccessForTenantAdministrators() throws Exception
    {
        for (String path : List.of("/jobs", job, "/runs", RUN, LOGS, acl, MEMBERS, "/compute/overview")) {
            request("", "GET", path, null, 401);
        }
        for (String user : List.of("bob", "lead", "other")) {
            assertHidden(user);
        }
        request("bob", "PUT", acl, "{\"owner\":\"bob\",\"projectId\":null,\"entries\":[]}", 404);
        JsonNode ownerJob = get("alice", job);
        assertActions(ownerJob, true, true);
        assertEquals("SELECT 'private-task-sql'", ownerJob.at("/tasks/0/sql").asText());
        assertPublicRun(get("alice", RUN), true, true);
        assertTrue(get("alice", acl).get("entries").isEmpty());
        assertTrue(airflowCalls.isEmpty());
    }

    @Test
    void grantsAreIndependentAndVisibilityIsFilteredBeforePagination() throws Exception
    {
        createJobAndRun("run-newer-private", 2);
        request("alice", "PUT", acl, SHARED, 200);
        JsonNode jobs = get("bob", "/jobs").get("jobs");
        assertEquals(1, jobs.size());
        for (JsonNode item : List.of(jobs.get(0), get("bob", job))) {
            assertEquals(job, "/jobs/" + item.get("id").asText());
            assertActions(item, false, false);
            assertEquals(WorkspaceJson.MAPPER.createArrayNode(), item.get("tasks"));
            assertFalse(item.toString().contains("private-task-sql"));
        }
        for (String path : List.of("/runs", "/runs?limit=1", "/runs?jobId=" + jobs.get(0).get("id").asText(), job + "/runs?limit=1", "/compute/overview")) {
            JsonNode runs = get("bob", path).get(path.equals("/compute/overview") ? "recentJobRuns" : "runs");
            assertEquals(1, runs.size(), path);
            assertPublicRun(runs.get(0), false, false);
        }
        assertPublicRun(get("bob", RUN), false, false);
        request("bob", "GET", "/runs/run-newer-private", null, 404);
        request("bob", "GET", "/runs/run-newer-private/timeline", null, 404);
        request("bob", "GET", acl, null, 403);
        request("bob", "PUT", acl, "{\"owner\":\"bob\",\"projectId\":null,\"entries\":[]}", 403);
        assertEquals(5, get("alice", acl).get("entries").size());
        request("bob", "PUT", job, "{\"name\":\"changed\"}", 403);
        request("bob", "POST", job + "/run", "{}", 403);
        request("writer", "POST", job + "/run", "{}", 403);
        assertActions(get("writer", job), false, false);
        assertActions(get("runner", job), true, false);
        assertActions(get("delegate", job), true, true);
        for (String user : List.of("bob", "writer", "runner")) {
            request(user, "GET", LOGS, null, 403);
        }
        assertTrue(airflowCalls.isEmpty());
        assertActions(get("reader", job), false, true);
        assertPublicRun(get("reader", RUN), false, true);
        assertRedactedLogs("reader");
        request("alice", "PUT", acl, PRIVATE, 200);
        assertHidden("reader");
        assertHidden("runner");
    }

    @Test
    void bindingRequiresMembershipAndRemovalAlsoAppliesToTheCreator() throws Exception
    {
        String share = """
                {"projectId":"retail","entries":[
                  {"granteeKind":"USER","granteeId":"bob","permission":"VIEWER","actions":["LOG"]},
                  {"granteeKind":"TENANT","granteeId":"sales","permission":"VIEWER","actions":[]}
                ]}
                """;
        String members = "{\"members\":[\"alice\",\"bob\",\"carol\"]}";
        request("alice", "PUT", MEMBERS, members, 403);
        request("lead", "PUT", MEMBERS, "{\"members\":[\"bob\"]}", 200);
        request("alice", "GET", MEMBERS, null, 403);
        request("alice", "PUT", acl, share, 403);
        request("root", "PUT", MEMBERS, members, 200);
        assertEquals(3, get("lead", MEMBERS).get("members").size());
        request("alice", "PUT", acl, "{\"projectId\":\"retail\",\"entries\":[]}", 200);
        assertHidden("carol");
        request("alice", "PUT", acl, share, 200);
        assertEquals("retail", get("alice", acl).get("projectId").asText());
        assertActions(get("carol", job), false, false);
        assertActions(get("bob", job), false, true);
        assertRedactedLogs("bob");
        assertHidden("lead");
        assertHidden("other");
        request("lead", "PUT", MEMBERS, "{\"members\":[\"alice\",\"carol\"]}", 200);
        assertHidden("bob");
        request("lead", "PUT", MEMBERS, "{\"members\":[\"carol\"]}", 200);
        assertHidden("alice");
    }

    @Test
    void legacyEditorKeepsRunButNoGrantGainsLogsOrCrossResourceAccess() throws Exception
    {
        db.useHandle(h -> h.execute("INSERT INTO ws_job(id,tenant,name,owner) VALUES ('job-old','sales','pre-upgrade job','alice')"));
        assertActions(get("writer", "/jobs/job-old"), true, false);
        assertActions(get("reader", "/jobs/job-old"), false, false);
        request("lead", "GET", "/jobs/job-old", null, 404);
        var migrated = db.withHandle(h -> h.createQuery("SELECT id FROM ws_acl WHERE job_run OR job_log").mapTo(String.class).list());
        assertEquals(List.of("legacy-edit"), migrated);
    }

    @Test
    void outdatedEditorsCannotRestoreRevokedGrants() throws Exception
    {
        String initial = get("lead", MEMBERS).get("revision").asText();
        assertEquals("0", initial);
        String members = "{\"revision\":\"0\",\"members\":[\"alice\",\"bob\"]}";
        JsonNode project = request("lead", "PUT", MEMBERS, members, 200);
        String grants = """
                {"projectId":"retail","entries":[{"granteeId":"bob","permission":"VIEWER","actions":["LOG"]}]}
                """;
        var original = request("alice", "PUT", acl, grants, 200);
        request("lead", "PUT", MEMBERS, WorkspaceJson.write(Map.of("members", List.of("alice"),
                "revision", project.get("revision").asText())), 200);
        request("root", "PUT", MEMBERS, members, 409);
        request("alice", "PUT", acl, original.toString(), 409);
        assertTrue(get("alice", acl).get("entries").isEmpty());
        assertHidden("bob");
        request("lead", "PUT", MEMBERS, "{\"members\":[\"alice\",\"bob\"]}", 200);
        assertHidden("bob");
        String current = get("alice", acl).toString();
        request("alice", "PUT", acl, grants, 200);
        request("alice", "PUT", acl, current, 409);
        assertActions(get("bob", job), false, true);
    }

    @Test
    void servingEndpointInvokesOnlyTheLocalFixtureAndKeepsLogPreviewsPrivate() throws Exception
    {
        String endpoints = "/serving/endpoints";
        String target = "http://127.0.0.1:" + upstream.getAddress().getPort() + "/fixture/predict";
        String credential = "Bearer serving-fixture-secret-token";
        String prediction = WorkspaceJson.write(Map.of("score", 87));
        var calls = new CopyOnWriteArrayList<JsonNode>();
        upstream.createContext("/fixture/predict", exchange -> {
            calls.add(WorkspaceJson.tryParse(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            boolean valid = "POST".equals(exchange.getRequestMethod())
                    && credential.equals(exchange.getRequestHeaders().getFirst("Authorization"));
            reply(exchange, valid ? 200 : 401, valid ? prediction : "{}");
        });
        String definition = WorkspaceJson.write(Map.of("name", "fixture-predict", "targetUrl", target, "authHeader", credential));
        assertEquals("SSRF_BLOCKED", request("alice", "POST", endpoints, definition, 400).path("code").asText());
        OutboundUrlGuard.configureAllowlist(Set.of("127.0.0.1"));
        try {
            JsonNode created = request("alice", "POST", endpoints, definition, 201);
            String id = created.get("id").asText();
            String path = endpoints + "/" + id;
            assertEquals("alice", created.path("owner").asText());
            assertEquals("sales", created.path("tenantId").asText());
            assertEquals("READY", created.path("status").asText());
            assertEquals(0, created.get("requestCount").asInt());
            assertTrue(created.path("hasAuthHeader").asBoolean());
            assertFalse(created.has("authHeader"));
            assertTrue(get("alice", path + "/logs").get("logs").isEmpty());
            request("alice", "PUT", "/acl/serving_endpoint/" + id, """
                    {"entries":[{"granteeId":"bob","permission":"VIEWER"}]}
                    """, 200);
            request("other", "GET", path + "/logs", null, 404);
            request("writer", "POST", path + "/invoke", "{}", 403);
            assertTrue(calls.isEmpty());

            JsonNode payload = WorkspaceJson.MAPPER.createObjectNode().put("feature", 42);
            JsonNode invoked = request("bob", "POST", path + "/invoke", WorkspaceJson.write(Map.of("payload", payload)), 200);
            assertEquals(List.of(payload), calls);
            assertEquals(200, invoked.path("statusCode").asInt());
            assertEquals(prediction, invoked.path("responseBody").asText());
            assertEquals(id, invoked.at("/endpoint/id").asText());
            assertEquals(1, invoked.at("/endpoint/requestCount").asInt());
            assertEquals("READY", invoked.at("/endpoint/status").asText());
            assertTrue(invoked.path("endpoint").hasNonNull("lastInvokedAt"));
            JsonNode logs = get("bob", path + "/logs?limit=1").get("logs");
            assertEquals(1, logs.size());
            JsonNode entry = logs.get(0);
            assertEquals(id, entry.path("endpointId").asText());
            assertEquals("bob", entry.path("account").asText());
            assertEquals(200, entry.path("statusCode").asInt());
            assertEquals(invoked.get("latencyMs"), entry.get("latencyMs"));
            assertEquals(payload, WorkspaceJson.tryParse(entry.path("requestPreview").asText()));
            assertEquals(prediction, entry.path("responsePreview").asText());
            JsonNode ownerView = get("alice", path + "/logs").at("/logs/0");
            assertEquals(entry.get("id"), ownerView.get("id"));
            assertEquals("[redacted]", ownerView.path("requestPreview").asText());
            assertEquals("[redacted]", ownerView.path("responsePreview").asText());

            request("bob", "DELETE", path, null, 403);
            request("alice", "DELETE", path, null, 204);
            assertTrue(get("alice", endpoints).get("endpoints").isEmpty());
            request("alice", "GET", path + "/logs", null, 404);
            int remaining = db.withHandle(h -> h.createQuery("SELECT count(*) FROM ws_serving_invoke_log WHERE endpoint_id = :id")
                    .bind("id", id).mapTo(Integer.class).one());
            assertEquals(0, remaining);
        }
        finally {
            OutboundUrlGuard.configureAllowlist(Set.of());
        }
    }

    @Test
    void editingAndDeletingUseRealOwnershipAndAclChangesAreAtomic() throws Exception
    {
        request("alice", "PUT", acl, SHARED, 200);
        for (String invalid : List.of("{}", "{\"entries\":false}",
                "{\"entries\":[{\"granteeId\":\"bob\",\"permission\":\"VIEWER\",\"actions\":[\"RUN\"]}]}",
                "{\"entries\":[{\"granteeId\":\"\",\"permission\":\"EDITOR\"}]}",
                "{\"entries\":[{\"granteeKind\":\"TENANT\",\"granteeId\":\"sales\",\"permission\":\"OWNER\"}]}")) {
            request("alice", "PUT", acl, invalid, 400);
        }
        request("alice", "PUT", acl, """
                {"entries":[{"granteeKind":"TENANT","granteeId":"hr","permission":"VIEWER"}]}
                """, 403);
        assertEquals(5, get("alice", acl).get("entries").size());
        JsonNode edited = request("writer", "PUT", job, "{\"name\":\"new name\",\"owner\":\"writer\"}", 200);
        assertEquals("alice", edited.path("owner").asText());
        assertEquals("new name", edited.path("name").asText());
        request("writer", "DELETE", job, null, 403);
        request("bob", "DELETE", job, null, 403);
        request("delegate", "DELETE", job, null, 204);
        request("alice", "GET", LOGS, null, 404);
        assertEquals(0, db.withHandle(h -> h.createQuery("SELECT count(*) FROM ws_acl WHERE resource_kind='job' AND resource_id<>'job-old'")
                .mapTo(int.class).one()).intValue());
    }

    @Test
    void deletingChecksOwnershipBeforeBlockingActiveRunsAndKeepsTheirGrants() throws Exception
    {
        request("alice", "PUT", acl, SHARED, 200);
        for (String state : List.of("QUEUED", "RUNNING")) {
            db.useHandle(h -> h.execute("UPDATE ws_job_run SET trigger_type=?,status=? WHERE id='run-visible'",
                    state.equals("QUEUED") ? "BACKFILL" : "MANUAL", state));
            request("other", "DELETE", job, null, 404);
            request("writer", "DELETE", job, null, 403);
            assertEquals("JOB_RUN_IN_PROGRESS", request("delegate", "DELETE", job, null, 409).path("code").asText());
            assertEquals(state, get("bob", RUN).path("status").asText());
            assertEquals(5, get("alice", acl).path("entries").size());
        }
        db.useHandle(h -> h.execute("UPDATE ws_job_run SET status='CANCELLED' WHERE id='run-visible'"));
        request("delegate", "DELETE", job, null, 204);
        request("alice", "GET", RUN, null, 404);
    }

    @Test
    void genericJobUpdatesHonorOptionalVersionAndRejectOversizedCron() throws Exception
    {
        String oversized = WorkspaceJson.write(Map.of("name", "过长", "scheduleCron", "1".repeat(65)));
        request("alice", "POST", "/jobs", oversized, 400);
        request("alice", "PUT", job, oversized, 400);
        request("alice", "PUT", job, "{\"expectedUpdatedAt\":\"invalid\"}", 400);
        String version = get("alice", job).get("updatedAt").asText();
        String change = WorkspaceJson.write(Map.of("name", "版本一", "expectedUpdatedAt", version));
        request("alice", "PUT", job, change, 200);
        request("alice", "PUT", job, "{\"name\":\"老客户端\"}", 200);
        assertEquals("JOB_CHANGED", request("alice", "PUT", job, change, 409).get("code").asText());
        assertEquals("老客户端", get("alice", job).get("name").asText());
    }

    @Test
    void querySchedulesHaveIndependentVersionsAndKeepRunHistory() throws Exception
    {
        var query = savedQuery("SELECT 1 -- ${ignored}");
        String id = query.get("id").asText();
        String path = "/queries/" + id + "/schedules";
        String create = schedule(query, "0 0 * * *", true);
        var first = request("alice", "POST", path, create, 201);
        var second = request("alice", "POST", path, schedule(query, "@hourly", false), 201);
        assertFalse(first.get("id").equals(second.get("id")));
        assertEquals(id, first.at("/tasks/0/queryId").asText());
        assertTrue(first.at("/tasks/0/readOnly").asBoolean());
        assertFalse(first.at("/tasks/0").has("sql"));
        assertEquals("SQL调度", first.at("/tags/0").asText());
        assertEquals(2, get("alice", path).get("jobs").size());
        assertEquals(WorkspaceJson.MAPPER.valueToTree(Map.of("queryIds", List.of(id))), get("alice", "/query-schedules"));
        String item = path + "/" + first.get("id").asText();
        var pause = schedule(first, "5 1 * * MON", false);
        var paused = request("alice", "PUT", item, pause, 200);
        assertFalse(paused.get("enabled").asBoolean());
        assertEquals("5 1 * * MON", paused.get("scheduleCron").asText());
        assertEquals(first.get("tasks"), paused.get("tasks"));
        assertEquals("SCHEDULE_CHANGED", request("alice", "PUT", item, pause, 409).get("code").asText());
        assertEquals(1, get("alice", "/query-schedules").get("queryIds").size());
        var resumed = request("alice", "PUT", item, schedule(paused, "@daily", true), 200);
        assertTrue(resumed.get("enabled").asBoolean());
        var removed = request("alice", "PUT", item, schedule(resumed, "", false), 200);
        request("alice", "PUT", item, schedule(removed, "@daily", true), 404);
        assertEquals(second.get("id"), get("alice", path).at("/jobs/0/id"));
        request("alice", "PUT", path + "/" + second.get("id").asText(), schedule(second, "", false), 200);
        assertTrue(get("alice", path).get("jobs").isEmpty());
        assertTrue(get("alice", "/query-schedules").get("queryIds").isEmpty());

        // Legacy jobs keep their inline SQL, retry policy and historical runs.
        var old = request("alice", "PUT", job, """
                {"tags":["SQL调度","legacy"],"scheduleCron":"@weekly","maxRetries":3,
                 "tasks":[{"queryId":"%s","sql":"SELECT 17"}]}
                """.formatted(id), 200);
        assertEquals(old.get("tasks"), get("alice", path).at("/jobs/0/tasks"));
        var retired = request("alice", "PUT", path + "/" + old.get("id").asText(), schedule(old, "", false), 200);
        assertEquals(old.get("tasks"), retired.get("tasks"));
        assertEquals(old.get("tags"), retired.get("tags"));
        assertEquals(3, retired.path("maxRetries").asInt());
        assertEquals("run-visible", get("alice", RUN).path("id").asText());
        assertTrue(airflowCalls.isEmpty());
    }

    @Test
    void querySchedulesRejectSqlOverridesUnboundParametersAndStaleOrForeignSources() throws Exception
    {
        var query = savedQuery("SELECT 1");
        String path = "/queries/" + query.get("id").asText() + "/schedules";
        String valid = schedule(query, "@daily", true);
        for (String invalid : List.of(valid.replace("@daily", "0 2 31 FEB *"), valid.replace("Asia/Shanghai", "GMT+8"),
                valid.replace("@daily", ""), valid.replace("expectedQueryUpdatedAt", "unexpected"),
                valid.replace("{", "{\"tasks\":[],"),
                valid.replace("{", "{\"sql\":\"SELECT 2\","))) {
            request("alice", "POST", path, invalid, 400);
        }
        for (String sql : List.of("SELECT ${limit}", "SELECT '${device}'")) {
            var parameterized = savedQuery(sql);
            var error = request("alice", "POST", "/queries/" + parameterized.get("id").asText() + "/schedules",
                    schedule(parameterized, "@daily", true), 400);
            assertEquals("INVALID_QUERY_PARAMETERS", error.get("code").asText());
        }
        request("alice", "POST", path, valid.replace(query.get("updatedAt").asText(), "2021-01-01T00:00:00Z"), 409);
        request("other", "POST", path, valid, 404);
        request("bob", "POST", path, valid, 403);
        request("bob", "GET", path, null, 403);
        assertTrue(get("alice", path).get("jobs").isEmpty());
        assertTrue(get("alice", "/query-schedules").get("queryIds").isEmpty());
        assertTrue(airflowCalls.isEmpty());
    }

    @Test
    void querySchedulesRequireBothJobEditAndReadableQueryWithoutAdoptingOtherJobs() throws Exception
    {
        var query = savedQuery("SELECT 1");
        String id = query.get("id").asText();
        String path = "/queries/" + id + "/schedules";
        String item = path + job.substring("/jobs".length());
        var noTag = request("alice", "PUT", job, """
                {"name":"定时调度","scheduleCron":"@daily","tasks":[{"queryId":"%s"}]}
                """.formatted(id), 200);
        request("alice", "PUT", item, schedule(noTag, "@weekly", false), 404);
        var multi = request("alice", "PUT", job, """
                {"tags":["SQL调度"],"tasks":[{"queryId":"%s"},{"sql":"SELECT 2"}]}
                """.formatted(id), 200);
        request("alice", "PUT", item, schedule(multi, "@weekly", false), 404);
        assertTrue(get("alice", path).get("jobs").isEmpty());
        var single = request("alice", "PUT", job, """
                {"tasks":[{"queryId":"%s","sql":"SELECT 77"}]}
                """.formatted(id), 200);
        var another = savedQuery("SELECT 2");
        request("alice", "PUT", "/queries/" + another.get("id").asText() + "/schedules/" + single.get("id").asText(),
                schedule(single, "@weekly", false), 404);
        request("alice", "PUT", acl, SHARED, 200);
        request("alice", "PUT", "/queries/" + id + "/acl", """
                {"entries":[{"granteeId":"writer","permission":"VIEW"},{"granteeId":"bob","permission":"VIEW"}]}
                """, 200);
        assertTrue(get("bob", path).get("jobs").isEmpty());
        assertTrue(get("bob", "/query-schedules").get("queryIds").isEmpty());
        request("bob", "PUT", item, schedule(single, "@monthly", false), 403);
        assertEquals(1, get("writer", path).get("jobs").size());
        assertEquals(id, get("writer", "/query-schedules").at("/queryIds/0").asText());
        request("alice", "PUT", "/queries/" + id + "/acl", "{\"entries\":[]}", 200);
        assertTrue(get("writer", "/query-schedules").get("queryIds").isEmpty());
        request("writer", "GET", path, null, 403);
        request("writer", "PUT", item, schedule(single, "@monthly", false), 403);
        assertEquals("@daily", get("alice", job).path("scheduleCron").asText());
    }

    private JsonNode savedQuery(String sql)
    {
        return WorkspaceJson.MAPPER.valueToTree(new WorkspaceStore(db).createQuery("sales", "alice", "维测统计", "", sql,
                null, "10", "tpch", "tiny", "TRINO", List.of()));
    }

    private static String schedule(JsonNode source, String cron, boolean enabled)
    {
        return WorkspaceJson.write(Map.of("name", "定时调度", "scheduleCron", cron, "timezone", "Asia/Shanghai", "enabled", enabled,
                source.has("tasks") ? "expectedUpdatedAt" : "expectedQueryUpdatedAt", source.get("updatedAt").asText()));
    }

    @Test
    void queryRevocationAlsoCoversEmbeddedSqlAndGenericAcl() throws Exception
    {
        var workspace = new WorkspaceStore(db);
        String id = (String) workspace.createQuery("sales", "alice", "private", "", "SELECT 61",
                null, "10", "tpch", "tiny", "TRINO", List.of()).get("id");
        String body = """
                {"tasks":[{"name":"linked","queryId":"%s","sql":"SELECT 61"}]}
                """.formatted(id);
        request("alice", "PUT", job, body, 200);
        request("alice", "PUT", acl, SHARED, 200);
        String queryAcl = "/acl/query/" + id;
        String grant = "{\"owner\":\"runner\",\"entries\":[{\"granteeId\":\"runner\",\"permission\":\"VIEWER\"}]}";
        request("runner", "PUT", queryAcl, grant, 403);
        request("runner", "GET", queryAcl, null, 403);
        request("alice", "PUT", queryAcl, grant, 200);
        assertEquals("SELECT 61", get("runner", job).at("/tasks/0/sql").asText());
        request("alice", "PUT", queryAcl, "{\"entries\":[]}", 200);
        JsonNode hidden = get("runner", job);
        assertActions(hidden, false, false);
        assertFalse(hidden.path("canEdit").asBoolean());
        assertTrue(hidden.path("tasks").isEmpty());
        assertFalse(get("runner", "/jobs").toString().contains("SELECT 61"));
        request("runner", "POST", job + "/run", "{}", 403);
        request("runner", "PUT", job, body, 403);
        request("alice", "DELETE", "/queries/" + id, null, 204);
        assertTrue(get("alice", job).path("tasks").isEmpty());
        request("alice", "PUT", job, """
                {"tasks":[{"name":"repaired","sql":"SELECT 62"}]}
                """, 200);
        assertEquals("SELECT 62", get("alice", job).at("/tasks/0/sql").asText());
        assertEquals(1, get("alice", "/runs").get("runs").size());
        assertTrue(airflowCalls.isEmpty());
    }

    @Test
    void mismatchedAirflowBindingsNeverReturnCachedLogsOrContactUpstream() throws Exception
    {
        for (String invalid : List.of(
                "{\"airflowRunId\":\"uqp_run-visible\",\"airflowDagId\":\"foreign\"}",
                "{\"airflowRunId\":\"uqp_run-someone-else\",\"airflowDagId\":\"shared\"}",
                "{\"airflowLog\":\"cached-progress\"}")) {
            db.useHandle(h -> h.execute("UPDATE ws_job_run SET task_results_json=? WHERE id='run-visible'", "[" + invalid + "]"));
            request("alice", "GET", LOGS, null, 404);
        }
        assertTrue(airflowCalls.isEmpty());
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "UQP_WORKSPACE_TEST_REDIS_URI", matches = "redis.+")
    void explicitRunCanSubmitButCannotFetchOrCacheTaskLogs() throws Exception
    {
        request("alice", "PUT", acl, SHARED, 200);
        signedRunner = auth.encodeCookie(auth.loginWithSsoToken("fixture-runner").cookie());
        JsonNode run = request("runner", "POST", job + "/run", "{}", 200);
        assertEquals("SUCCEEDED", run.path("status").asText(), run::toString);
        assertEquals(List.of("SELECT 'private-task-sql'"), checkedSql);
        assertActions(run, true, false);
        assertEquals(3, airflowCalls.size(), airflowCalls.toString());
        assertTrue(airflowCalls.get(2).endsWith("/dagRuns/uqp_" + run.get("id").asText()));
        assertFalse(run.toString().contains("airflowRunId"));
        request("runner", "GET", "/runs/" + run.get("id").asText() + "/airflow-logs", null, 403);
        assertEquals(3, airflowCalls.size());
        request("alice", "PUT", acl, PRIVATE, 200);
        request("runner", "GET", "/runs/" + run.get("id").asText(), null, 404);
    }

    @Test
    void invalidBusinessDateTemplatesCannotReplaceTheCurrentDefinition() throws Exception
    {
        JsonNode before = get("alice", job);
        String queryId = savedQuery("SELECT 1").path("id").asText();
        String sql = "SELECT DATE '${business_date}'";
        Map<String, Object> dated = Map.of("sql", sql, "businessDateOffsetDays", -1);
        for (var tasks : List.<List<Map<String, Object>>>of(
                List.of(Map.of("sql", sql, "businessDateOffsetDays", -32)),
                List.of(Map.of("sql", sql, "businessDateOffsetDays", 1)),
                List.of(Map.of("sql", sql, "businessDateOffsetDays", "-1")),
                List.of(Map.of("sql", sql, "businessDateOffsetDays", -0.5)),
                List.of(Map.of("sql", "SELECT 1", "businessDateOffsetDays", 0)),
                List.of(Map.of("sql", "SELECT '${business_date}'", "businessDateOffsetDays", 0)),
                List.of(Map.of("queryId", queryId, "sql", sql, "businessDateOffsetDays", 0)),
                List.of(dated, Map.of("sql", "SELECT 1")),
                List.of(dated, Map.of("sql", sql, "businessDateOffsetDays", 0)))) {
            String body = WorkspaceJson.write(Map.of("name", "业务日期无效", "tasks", tasks));
            assertEquals("INVALID_BUSINESS_DATE", request("alice", "PUT", job, body, 400).path("code").asText(), body);
        }
        assertEquals(before, get("alice", job));
        assertTrue(checkedSql.isEmpty());
        assertNoNewRun();
    }

    @Test
    @Tag("direct")
    @EnabledIfEnvironmentVariable(named = "UQP_WORKSPACE_TEST_REDIS_URI", matches = "redis.+")
    void manualBusinessDatePreservesPreflightAndBindsOnlyTheDirectExecutionCopy() throws Exception
    {
        List<String> executed = new CopyOnWriteArrayList<>();
        upstream.createContext("/v1/statement", ex -> {
            executed.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            reply(ex, 200, """
                    {"id":"q-day","columns":[{"name":"ok","type":"bigint"}],"data":[[1]],"stats":{"state":"FINISHED"}}
                    """);
        });
        signedRunner = auth.encodeCookie(auth.loginWithSsoToken("fixture-runner").cookie());
        request("alice", "PUT", acl, SHARED, 200);
        String run = job + "/run";
        String day = "2024-02-29";
        String override = WorkspaceJson.write(Map.of("businessDate", day));
        assertEquals("INVALID_BUSINESS_DATE", request("runner", "POST", run, override, 400).path("code").asText());
        assertTrue(checkedSql.isEmpty());
        String sql = "SELECT SUM(attempts) FROM datalake.terminal_ops.fold_fingerprint WHERE dt = DATE '${business_date}'";
        String template = WorkspaceJson.write(Map.of("tasks", List.of(
                Map.of("name", "尝试次数", "businessDateOffsetDays", -1, "sql", sql),
                Map.of("name", "完成", "businessDateOffsetDays", -1, "sql", "SELECT 1"))));
        request("alice", "PUT", job, template, 200);
        request("bob", "POST", run, override, 403);
        for (Object invalid : List.of("", "2023-02-29", "2024-2-29", "1899-12-31", "10000-01-01",
                "2024-02-29T00:00:00Z", "2024-02-29' OR 1=1 --", 20240229)) {
            String bad = WorkspaceJson.write(Map.of("businessDate", invalid));
            assertEquals("INVALID_BUSINESS_DATE", request("runner", "POST", run, bad, 400).path("code").asText(), bad);
        }
        assertTrue(checkedSql.isEmpty());
        assertTrue(executed.isEmpty());
        assertNoNewRun();

        // A date cannot turn a denied source into an authorized one, or skip authorization.
        request("alice", "PUT", job, template.replace("fold_fingerprint", "restricted"), 200);
        request("runner", "POST", run, override, 403);
        String bound = sql.replace("${business_date}", day);
        String probe = sql.replace("${business_date}", "2000-01-01");
        assertEquals(List.of(probe.replace("fold_fingerprint", "restricted")), checkedSql);
        assertTrue(executed.isEmpty());
        assertNoNewRun();

        checkedSql.clear();
        request("alice", "PUT", job, template, 200);
        var result = request("runner", "POST", run, override, 200);
        assertEquals("SUCCEEDED", result.path("status").asText(), result::toString);
        // The preflight uses the fixed probe date. The bridge authorizes the actual bound SQL at execution.
        assertEquals(List.of(probe, "SELECT 1", bound, "SELECT 1"), checkedSql);
        assertEquals(List.of(bound, "SELECT 1"), executed);
        assertTrue(airflowCalls.isEmpty());
        JsonNode history = get("runner", "/runs/" + result.path("id").asText());
        assertEquals(2, history.path("taskResults").size());
        for (JsonNode task : history.path("taskResults")) {
            assertEquals(day, task.path("businessDate").asText());
            assertFalse(task.has("sql"));
        }
        assertEquals(WorkspaceJson.tryParse(template).path("tasks"), get("alice", job).path("tasks"));
    }

    @Test
    void invalidDependencyGraphCannotCreateOrOverwriteAJobOrBypassEditAccess() throws Exception
    {
        String cycle = """
                {"name":"cycle","tasks":[
                  {"taskKey":"a","dependsOn":["b"],"sql":"SELECT 1"},
                  {"taskKey":"b","dependsOn":["a"],"sql":"SELECT 2"}]}
                """;
        request("alice", "PUT", acl, SHARED, 200);
        JsonNode before = get("alice", job);
        assertEquals("INVALID_JOB_GRAPH", request("alice", "POST", "/jobs", cycle, 400).path("code").asText());
        request("other", "PUT", job, cycle, 404);
        request("bob", "PUT", job, cycle, 403);
        assertEquals("INVALID_JOB_GRAPH", request("writer", "PUT", job, cycle, 400).path("code").asText());
        request("alice", "PUT", job, """
                {"tasks":[{"taskKey":"load","dependsOn":["removed"],"sql":"SELECT 3"}]}
                """, 400);
        assertEquals(1, get("alice", "/jobs").path("jobs").size());
        assertEquals(before, get("alice", job));
        assertTrue(checkedSql.isEmpty());
        assertNoNewRun();
    }

    @Test
    @Tag("direct")
    @EnabledIfEnvironmentVariable(named = "UQP_WORKSPACE_TEST_REDIS_URI", matches = "redis.+")
    void directGraphExecutesReadyBranchesAndSkipsOnlyDescendantsOfFailure() throws Exception
    {
        List<String> executed = new CopyOnWriteArrayList<>();
        upstream.createContext("/v1/statement", ex -> {
            String sql = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            executed.add(sql);
            if ("SELECT 'gate'".equals(sql)) {
                reply(ex, 200, """
                        {"id":"q-gate","error":{"errorName":"INVALID_DATA","message":"private-gate-failure"}}
                        """);
                return;
            }
            reply(ex, 200, """
                    {"id":"q-ok","columns":[{"name":"ok","type":"bigint"}],"data":[[1]],"stats":{"state":"FINISHED"}}
                    """);
        });
        signedRunner = auth.encodeCookie(auth.loginWithSsoToken("fixture-runner").cookie());
        request("alice", "PUT", acl, SHARED, 200);
        String graph = """
                {"tasks":[
                  {"taskKey":"report","dependsOn":["publish"],"sql":"SELECT 'report'"},
                  {"taskKey":"publish","dependsOn":["aggregate","gate"],"sql":"SELECT 'publish'"},
                  {"taskKey":"aggregate","dependsOn":["total","valid"],"sql":"SELECT 'aggregate'"},
                  {"taskKey":"gate","dependsOn":["source"],"sql":"SELECT 'gate'"},
                  {"taskKey":"total","dependsOn":["source"],"sql":"SELECT 'total'"},
                  {"taskKey":"valid","dependsOn":["source"],"sql":"SELECT 'valid'"},
                  {"taskKey":"source","dependsOn":[],"sql":"SELECT 'source'"}]}
                """;
        request("writer", "PUT", job, graph, 200);
        assertEquals(WorkspaceJson.tryParse(graph).path("tasks"), get("runner", job).path("tasks"));
        assertTrue(get("bob", job).path("tasks").isEmpty());
        request("writer", "POST", job + "/run", "{}", 403);
        assertTrue(checkedSql.isEmpty());

        var result = request("runner", "POST", job + "/run", "{}", 200);
        assertEquals("FAILED", result.path("status").asText());
        // Preflight still covers *all* submitted nodes, including ones the executor eventually skips.
        assertEquals(List.of("SELECT 'report'", "SELECT 'publish'", "SELECT 'aggregate'", "SELECT 'gate'",
                "SELECT 'total'", "SELECT 'valid'", "SELECT 'source'"), checkedSql.subList(0, 7));
        assertEquals(List.of("SELECT 'source'", "SELECT 'gate'", "SELECT 'total'", "SELECT 'valid'", "SELECT 'aggregate'"), executed);
        assertTrue(airflowCalls.isEmpty());
        assertEquals(WorkspaceJson.tryParse(graph).path("tasks"), get("alice", job).path("tasks"));

        String path = "/runs/" + result.path("id").asText();
        JsonNode run = get("bob", path);
        assertActions(run, false, false);
        assertFalse(run.toString().contains("private-gate-failure"));
        assertFalse(run.toString().contains("SELECT"));
        assertEquals(7, run.path("taskResults").size());
        assertTrue(get("bob", path + "/timeline").required("tasks").isEmpty());
        assertTrue(airflowCalls.isEmpty());
        long lastOffset = 0;
        for (JsonNode task : run.path("taskResults")) {
            if ("SKIPPED".equals(task.path("status").asText())) {
                assertFalse(task.has("offsetMs"));
                continue;
            }
            long offset = task.required("offsetMs").asLong(-1);
            assertTrue(offset >= lastOffset && offset <= run.required("durationMs").asLong());
            lastOffset = offset;
        }
        var keyed = WorkspaceJson.MAPPER.createObjectNode();
        for (JsonNode task : run.path("taskResults")) {
            keyed.set(task.path("taskKey").asText(), task);
        }
        for (String key : List.of("source", "total", "valid", "aggregate", "gate")) {
            assertEquals(key.equals("gate") ? "FAILED" : "SUCCEEDED", keyed.path(key).path("status").asText(), key);
            assertEquals(1, keyed.path(key).path("attempts").asInt(-1), key);
        }
        for (String key : List.of("publish", "report")) {
            assertEquals("SKIPPED", keyed.path(key).path("status").asText(), key);
            assertEquals(0, keyed.path(key).path("attempts").asInt(-1), key);
        }
        request("other", "GET", path, null, 404);
        request("bob", "GET", path + "/airflow-logs", null, 403);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "UQP_WORKSPACE_TEST_REDIS_URI", matches = "redis.+")
    void schedulerGetsOnlyPrecheckedTasksAndRunMetadataWithoutUserCredentials() throws Exception
    {
        request("alice", "PUT", acl, SHARED, 200);
        signedRunner = auth.encodeCookie(auth.loginWithSsoToken("fixture-runner").cookie());
        request("alice", "PUT", job, """
                {"tasks":[{"name":"load","engine":"SPARK","sql":"SELECT * FROM default.orders"},
                          {"name":"check","engine":"TRINO","sql":"SELECT * FROM sales.daily.orders"}]}
                """, 200);
        JsonNode run = request("runner", "POST", job + "/run", """
                {"account":"alice","tenant":"hr","runId":"other","workspaceUrl":"https://other.invalid",
                 "tasks":[{"sql":"SELECT * FROM sales.daily.restricted"}]}
                """, 200);
        assertEquals("SUCCEEDED", run.path("status").asText(), run::toString);
        assertEquals(List.of("spark", "trino", "submit", "status"), handoff);
        JsonNode submitted = submissions.getFirst();
        assertTrue(submitted.path("logical_date").isNull());
        JsonNode conf = submitted.path("conf");
        assertEquals("uqp_" + run.path("id").asText(), submitted.path("dag_run_id").asText());
        assertEquals(run.path("id"), conf.path("runId"));
        assertEquals(job.substring("/jobs/".length()), conf.path("jobId").asText());
        assertEquals("sales", conf.path("tenant").asText());
        assertEquals("runner", conf.path("account").asText());
        assertEquals(2, conf.path("tasks").size());
        assertEquals("SELECT * FROM default.orders", conf.at("/tasks/0/sql").asText());
        assertEquals(checkedSql.getFirst(), conf.at("/tasks/1/sql").asText());
        for (String field : List.of("sessionCookie", "bearerToken", "workspaceUrl", "runAs", "skipAuth")) {
            assertFalse(conf.has(field), field);
        }
        assertFalse(submitted.toString().contains("fixture-runner"));
        assertFalse(submitted.toString().contains(signedRunner));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "UQP_WORKSPACE_TEST_REDIS_URI", matches = "redis.+")
    void allNodesMustPassTableChecksBeforeAnyRunOrAirflowCall() throws Exception
    {
        request("alice", "PUT", acl, SHARED, 200);
        signedRunner = auth.encodeCookie(auth.loginWithSsoToken("fixture-runner").cookie());
        String first = "SELECT * FROM sales.daily.orders";
        for (String table : List.of("restricted", "offline")) {
            String second = "SELECT * FROM sales.daily." + table;
            checkedSql.clear();
            request("alice", "PUT", job, """
                    {"tasks":[{"name":"first","engine":"TRINO","sql":"%s"},
                              {"name":"second","engine":"TRINO","sql":"%s"}]}
                    """.formatted(first, second), 200);
            request("runner", "POST", job + "/run", "{}", table.equals("offline") ? 503 : 403);
            assertEquals(List.of(first, second), checkedSql);
            assertNoNewRun();
        }
        request("alice", "PUT", job, """
                {"tasks":[{"name":"write","engine":"SPARK","schema":"default",
                           "readOnly":false,"sql":"INSERT INTO default.orders SELECT 1"}]}
                """, 200);
        request("runner", "POST", job + "/run", "{}", 403);
        assertEquals(1, sparkChecks.size());
        assertEquals("orders", WorkspaceJson.tryParse(sparkChecks.getFirst()).at("/tables/0/table").asText());
        assertNoNewRun();
        request("alice", "PUT", job, """
                {"tasks":[{"name":"read","engine":"SPARK","sql":"SELECT * FROM default.offline"}]}
                """, 200);
        request("runner", "POST", job + "/run", "{}", 503);
        assertEquals(2, sparkChecks.size());
        assertNoNewRun();
    }

    private void assertNoNewRun()
    {
        assertTrue(airflowCalls.isEmpty(), airflowCalls::toString);
        assertEquals(List.of("run-visible"), db.withHandle(h -> h.createQuery("SELECT id FROM ws_job_run")
                .mapTo(String.class).list()));
    }

    private String createJobAndRun(String runId, int day) throws Exception
    {
        JsonNode created = request("alice", "POST", "/jobs", """
                {"name":"Job %d","tasks":[{"name":"work","sql":"SELECT 'private-task-sql'","engine":"TRINO"}]}
                """.formatted(day), 201);
        String id = created.get("id").asText();
        String results = WorkspaceJson.write(List.of(Map.of(
                "taskName", "work", "status", "FAILED", "scheduler", "AIRFLOW", "airflowDagId", "shared",
                "airflowRunId", "uqp_" + runId, "airflowUiUrl", "https://airflow.invalid/private",
                "airflowLog", "cached-progress\nAuthorization: Bearer cache-secret-token",
                "error", "SELECT 'private-task-error'", "sql", "SELECT 'private-task-sql'")));
        db.useHandle(h -> h.execute("""
                INSERT INTO ws_job_run (id, job_id, job_name, tenant, triggered_by, status, started_at, task_results_json, error_message)
                VALUES (?, ?, ?, 'sales', 'alice', 'FAILED', TIMESTAMPTZ '2026-01-01 00:00:00+00' + ? * INTERVAL '1 day', ?, ?)
                """, runId, id, created.get("name").asText(), day, results, "SELECT 'private-run-error'"));
        return id;
    }

    private void assertHidden(String user) throws Exception
    {
        assertTrue(get(user, "/jobs").get("jobs").isEmpty());
        assertTrue(get(user, "/runs").get("runs").isEmpty());
        assertTrue(get(user, "/compute/overview").get("recentJobRuns").isEmpty());
        for (String path : List.of(job, job + "/runs", RUN, LOGS, acl)) {
            request(user, "GET", path, null, 404);
        }
        assertTrue(airflowCalls.isEmpty(), airflowCalls.toString());
    }

    private static void assertActions(JsonNode item, boolean run, boolean logs)
    {
        assertEquals(WorkspaceJson.MAPPER.valueToTree(run), item.get("canRun"));
        assertEquals(WorkspaceJson.MAPPER.valueToTree(logs), item.get("canViewLogs"));
    }

    private static void assertPublicRun(JsonNode item, boolean run, boolean logs)
    {
        assertEquals("run-visible", item.get("id").asText());
        assertEquals("FAILED", item.get("status").asText());
        assertActions(item, run, logs);
        for (String hidden : List.of("private-task-sql", "private-task-error", "private-run-error", "airflow.invalid", "cached-progress", "live-progress")) {
            assertFalse(item.toString().contains(hidden), hidden);
        }
    }

    private void assertRedactedLogs(String user) throws Exception
    {
        JsonNode result = get(user, LOGS);
        assertTrue(result.path("cachedLog").asText().contains("cached-progress"));
        assertTrue(result.at("/taskInstances/0/log").asText().contains("live-progress"));
        assertTrue(airflowCalls.contains(DAG_RUN + "/taskInstances/work/logs/1"));
        airflowCalls.clear();
    }

    private JsonNode get(String user, String path) throws Exception
    {
        return request(user, "GET", path, null, 200);
    }

    private JsonNode request(String user, String method, String path, String body, int expected) throws Exception
    {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + "/ws/api/v1" + path))
                .header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (!user.isEmpty()) {
            Instant now = Instant.now();
            String cookie = auth.encodeCookie(new WorkspaceAuth.SessionCookie(user, "sid-" + user, now, now.plusSeconds(120)));
            if (user.equals("runner") && signedRunner != null) cookie = signedRunner;
            request.header("Cookie", WorkspaceAuth.COOKIE_NAME + "=" + cookie);
        }
        var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        String context = user + " " + method + " " + path;
        assertFalse(response.body().contains("secret-token"), context);
        if (expected >= 400) {
            assertFalse(response.body().contains("cached-progress") || response.body().contains("live-progress"), context);
        }
        assertEquals(expected, response.statusCode(), () -> context + " " + response.body());
        return WorkspaceJson.tryParse(response.body());
    }

    private static void reply(HttpExchange exchange, int status, String text) throws IOException
    {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (var out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
